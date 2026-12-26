// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay.hud

import java.util.concurrent.atomic.AtomicReference

/** One route per mailbox. Late video jobs can only publish to their original route. */
internal class LimitVisualWindow(private val startNs: Long) {
    internal val result = AtomicReference<String?>()
    @Volatile internal var validUntilNs = Long.MIN_VALUE
    @Volatile var sawAvc = false
    @Volatile var sawIdr = false
    @Volatile var profile = -1
    enum class Stage { CONFIG, INPUT, OUTPUT, LAYOUT, MEMORY }
    var stage = Stage.CONFIG

    fun sampled(atNs: Long, decodeMs: Long, glyphs: List<String>) {
        val signs = glyphs.take(3).filter { SIGN.matches(it) }
        val count = signs.size
        result.set(("ns=$atNs decodeMs=$decodeMs signs=$count " + signs.joinToString(" ")).trimEnd())
    }

    fun unavailable(atNs: Long, stage: Stage) {
        result.set("ns=$atNs unavailable stage=$stage")
    }

    companion object {
        private val SIGN = Regex("""\d{1,3},\d{1,3},\d{1,2},[0-9a-f]{96}""")
        internal val current = AtomicReference<LimitVisualWindow?>()

        fun active(nowNs: Long): LimitVisualWindow? = current.get()?.takeIf {
            nowNs >= it.startNs && nowNs < it.validUntilNs
        }
    }
}

/** Navigation worker only. Values describe evidence, never a speed recommendation or HUD state. */
internal class GeelyLimitTrace(private val save: (GeelyNavigationReport) -> Unit) {
    private var channel = 0L
    private var origin = 0L
    private var epoch = 0L
    private var part = 0L
    private var route = 0L
    private var since = 0L
    private var window: LimitVisualWindow? = null
    private val lines = mutableListOf<String>()
    private var chars = 0
    private var omitted = 0
    private var frames = 0
    private var samples = 0
    private val early = mutableListOf<String>()
    private var earlyNs = 0L
    private var earlyDropped = 0

    fun discardEarly() {
        early.clear()
        earlyDropped = 0
    }

    private fun expireEarly(now: Long) {
        if (early.isNotEmpty() && now - earlyNs >= 5_000_000_000L) discardEarly()
    }

    fun begin(channel: Long, origin: Long, epoch: Long) {
        this.channel = channel
        this.origin = origin
        this.epoch = epoch
        route = 0
        part = 0
    }

    fun record(message: Int, data: ByteArray, now: Long) {
        val msg = message.toString(16)
        if (!Iap2RouteState.validTlvs(data)) {
            if (window != null) append("ns=$now malformed=$msg")
            return
        }
        expireEarly(now)
        if (message == 0x5201) {
            val active = window ?: LimitVisualWindow(now).also {
                route++
                since = now
                window = it
                LimitVisualWindow.current.set(it)
                // The first maneuver can precede the first route state and may never repeat.
                early.forEach(::append)
                omitted += earlyDropped
                discardEarly()
            }
            active.validUntilNs = now + 10_000_000_000L
        }
        if (window == null) {
            if (message != 0x5202) return
            if (early.isEmpty()) earlyNs = now
        } else frames++
        var count = 0
        Iap2RouteState.forEachTlv(data) { id, offset, length ->
            if (++count > 64) {
                if (window == null) earlyDropped++ else omitted++
                return@forEachTlv
            }
            val key = "ns=$now msg=$msg field=$id/$length"
            when {
                // Never copy text, street names, destinations or coordinates.
                message == 0x5202 && id == 2 -> textHints(key, data, offset, length)
                message == 0x5204 -> append("$key laneShape")
                message == 0x5201 && id == 1 && length == 1 ->
                    append("$key state=" + (data[offset].toInt() and 255))
                message == 0x5201 && id > 20 || message == 0x5202 && id > 10 -> {
                    val number = number(data, offset, length)
                    append(if (number != null) "$key rawNumber=$number" else "$key opaque")
                    if (number == null) textHints(key, data, offset, length)
                }
            }
        }
    }

    // Preserve zero and possible scaled values. The unit of a bare number is unknown.
    private fun number(data: ByteArray, offset: Int, length: Int): Int? {
        if (length != 1 && length != 2 && length != 4 && length != 8) return null
        var n = 0
        for (i in offset until offset + length) {
            n = n * 256 + (data[i].toInt() and 255)
            if (n > 2000) return null
        }
        return n
    }

    private fun textHints(key: String, data: ByteArray, offset: Int, length: Int) {
        if (length !in 4..512) return
        val text = String(data, offset, length, Charsets.UTF_8).substringBefore('\u0000')
        if (CAMERA.containsMatchIn(text)) append("$key cameraMention")
        for (match in LIMIT.findAll(text).take(3)) {
            val n = match.groupValues[2].toInt()
            if (n !in 5..160) continue
            val kind = when {
                CAMERA.containsMatchIn(match.groupValues[1]) -> "camera"
                match.groupValues[1].isNotEmpty() -> "road"
                else -> "unspecified"
            }
            val unit = when (match.groupValues[3].lowercase()) {
                "" -> "unknown"
                "mph" -> "mph"
                else -> "kmh"
            }
            append("$key hint=$kind value=$n unit=$unit")
        }
    }

    private fun drain(active: LimitVisualWindow) {
        active.result.getAndSet(null)?.let {
            samples++
            append("visual $it")
        }
    }

    fun tick(now: Long) {
        expireEarly(now)
        val active = window ?: return
        drain(active)
        if (chars >= 48 * 1024 || now - since >= 120_000_000_000L && frames > 0) {
            flush("checkpoint")
            since = now
        }
    }

    fun finish(reason: String) {
        discardEarly()
        val active = window ?: return
        LimitVisualWindow.current.compareAndSet(active, null)
        drain(active)
        flush(reason)
        window = null
    }

    private fun append(line: String) {
        if (window == null) {
            if (early.size < 32) early.add("$line early=1") else earlyDropped++
            return
        }
        if (chars + line.length + 1 > 64 * 1024) {
            omitted++
            return
        }
        lines.add(line)
        chars += line.length + 1
    }

    private fun flush(reason: String) {
        part++
        val header = "GEELY_LIMIT unverified channel=$channel startNs=$origin route=$route part=$part " +
            "frames=$frames samples=$samples avcSeen=" + (window?.sawAvc == true) +
            " idrSeen=" + (window?.sawIdr == true) + " avcProfile=" + window?.profile
        save(GeelyNavigationReport(epoch, "limit-$reason", omitted, listOf(header) + lines))
        chars = 0
        omitted = 0
        samples = 0
        frames = 0
        lines.clear()
    }

    private companion object {
        val CAMERA = Regex("电子眼|测速|摄像头|speed camera", RegexOption.IGNORE_CASE)
        val LIMIT = Regex(
            """(电子眼|区间测速|固定测速|测速|摄像头|speed camera|当前道路|本路段|道路|路段)?[，, ]{0,2}""" +
                """(?:限速|speed limit)[:： ]{0,3}([1-9][0-9]{0,2})\s*(km/h|kmh|公里/小时|公里每小时|mph)?""" +
                """(?![0-9.a-zA-Z米秒分])""", RegexOption.IGNORE_CASE,
        )
    }
}
