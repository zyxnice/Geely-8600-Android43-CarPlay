package com.shilapi.xcertplay.hud

import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import java.util.ArrayDeque

/** A detached snapshot of generated numeric summaries. Never includes arbitrary diagnostic text. */
class GeelyNavigationReport internal constructor(
    /** Estimated wall time of this channel's monotonic origin, in Unix milliseconds. */
    val channelStartMillis: Long,
    /** Route lifecycle event, or limit- prefixed event for separate unverified evidence segments. */
    val reason: String,
    /** Oldest summary lines evicted from this report, independent of the per-window omitted counts. */
    val droppedLines: Int,
    /** Field summaries or sanitized limit evidence in receipt order, without raw iAP2 data. */
    val lines: List<String>,
)

/**
 * Passive H53 road test. Owned by the navigation worker, never by the phone receiver.
 * No route model, raw payload or text is retained. Candidate numbers are unverified,
 * with no assumed speed unit. They must never feed vehicle output.
 */
internal class GeelyNavigationFields(
    private val emit: (String) -> Unit,
    private val onReport: ((GeelyNavigationReport) -> Unit)? = null,
) {
    private val route = Window("5201")
    private val maneuver = Window("5202")
    private var channel = 0L
    private var startedNs = 0L
    private var windowNs: Long? = null
    private var sequence = 0L
    private var channelStartMillis = 0L
    private val pages = ArrayDeque<String>()
    private var retainedChars = 0
    private var dropped = 0
    private var includeRoute = false
    internal var limits: GeelyLimitTrace? = null

    fun begin(channel: Long, startedNs: Long) {
        this.channel = channel
        this.startedNs = startedNs
        channelStartMillis = System.currentTimeMillis() - (System.nanoTime() - startedNs) / 1_000_000L
        sequence = 0
        limits?.begin(channel, startedNs, channelStartMillis)
        emit("GEELY_NAV_FIELDS channel=$channel event=ready startNs=$startedNs")
    }

    private fun publish(page: String, include: Boolean) {
        emit(page)
        if (onReport == null || !include) return
        // Keep references to the already generated ASCII pages, never the session log or phone frames.
        pages.addLast(page)
        retainedChars += page.length + 1
        while (retainedChars > MAX_REPORT_CHARS) {
            retainedChars -= pages.removeFirst().length + 1
            dropped++
        }
    }

    fun finish(reason: String, wasActive: Boolean) {
        limits?.finish(reason)
        // A periodic tick may already have drained the last window before a disconnect.
        flush(reason)
        val snapshot = if (wasActive && pages.isNotEmpty()) {
            GeelyNavigationReport(channelStartMillis, reason, dropped, pages.toList())
        } else null
        pages.clear()
        retainedChars = 0
        dropped = 0
        if (snapshot != null) onReport?.invoke(snapshot)
    }

    fun record(frame: Iap2Frame, receivedNs: Long, activeOrEnding: Boolean) {
        val window = when (frame.messageId) {
            Iap2RouteState.ROUTE_GUIDANCE_UPDATE -> route
            Iap2RouteState.ROUTE_GUIDANCE_MANEUVER_UPDATE -> maneuver
            else -> return
        }
        tick(receivedNs)
        if (window === route) {
            // End/arrival repeats while idle belong only to the private trace. Split before
            // the next active route so its samples cannot inherit an old value. Keep early 5202s.
            if (route.frames > 0 && includeRoute != activeOrEnding) flush("routeStart")
            includeRoute = activeOrEnding
        }
        if (windowNs == null) windowNs = receivedNs
        val atMs = (receivedNs - startedNs) / 1_000_000L
        window.frames++
        window.lastMs = atMs
        val data = frame.payload
        if (activeOrEnding || window === maneuver) {
            limits?.record(frame.messageId, data, receivedNs)
        } else {
            limits?.discardEarly()
        }
        if (!Iap2RouteState.validTlvs(data)) {
            window.malformed++
            return
        }
        Iap2RouteState.forEachTlv(data) { id, offset, length ->
            // Known text, times, distances, indices and maneuver codes get shape/count only.
            val known = if (window === route) {
                id == 1 || id == 3 || id in 5..7 || id == 10 || id == 13
            } else {
                id == 1 || id == 3 || id == 4 || id == 8
            }
            val sample = if (known) null else smallNumber(data, offset, length)
            window.add(id, length, sample, atMs)
        }
    }

    fun tick(nowNs: Long) {
        limits?.tick(nowNs)
        val first = windowNs ?: return
        if (nowNs - first >= 2_000_000_000L) flush("periodic")
    }

    fun flush(reason: String) {
        val first = windowNs ?: return
        val startMs = (first - startedNs) / 1_000_000L
        sequence++
        route.write(startMs, reason)
        maneuver.write(startMs, reason)
        windowNs = null
    }

    // Big-endian iAP2 integers only. Larger or non-scalar data stays opaque.
    private fun smallNumber(data: ByteArray, offset: Int, length: Int): Int? {
        if (length != 1 && length != 2 && length != 4) return null
        for (i in offset until offset + length - 1) if (data[i] != 0.toByte()) return null
        return data[offset + length - 1].toInt() and 0xff
    }

    private class Field {
        var count = 0
        var changes = 0
        var last: Int? = null
        val samples = StringBuilder()

        fun add(value: Int?, atMs: Long) {
            count++
            if (value == last) return
            if (count > 1) changes++
            last = value
            // Keep the time of each transition, even when both happen within one log interval.
            if (changes <= 3) {
                if (samples.isNotEmpty()) samples.append('>')
                samples.append(value?.toString() ?: "?").append('@').append(atMs)
            }
        }
    }

    private inner class Window(val message: String) {
        val fields = linkedMapOf<Long, Field>()
        var frames = 0
        var malformed = 0
        var omitted = 0
        var lastMs = 0L

        fun add(id: Int, length: Int, sample: Int?, atMs: Long) {
            val key = (id.toLong() shl 16) or length.toLong()
            val field = fields[key] ?: run {
                if (fields.size >= 32) {
                    omitted++
                    return
                }
                Field().also { fields[key] = it }
            }
            field.add(sample, atMs)
        }

        fun write(startMs: Long, reason: String) {
            if (frames == 0) return
            // The channel number restarts at one after a new controller is created. Retain the
            // session key even if the ready line rotated away or an old close arrives late.
            val prefix = "GEELY_NAV_FIELDS channel=$channel msg=$message startNs=$startedNs seq=$sequence " +
                "fromMs=$startMs toMs=$lastMs " +
                "frames=$frames malformed=$malformed omitted=$omitted reason=$reason"
            val parts = mutableListOf(StringBuilder())
            for ((key, field) in fields) {
                // Leave room for the private log timestamp and 700-character redaction limit.
                if (parts.last().length > 320) parts.add(StringBuilder())
                val part = parts.last()
                part.append(' ').append(key ushr 16).append('/').append(key and 65535L)
                if (field.samples.isNotEmpty()) part.append('=').append(field.samples)
                part.append('#').append(field.count).append('~').append(field.changes)
            }
            parts.forEachIndexed { index, part ->
                publish("$prefix part=${index + 1}/${parts.size}$part", this === maneuver || includeRoute)
            }
            fields.clear()
            frames = 0
            malformed = 0
            omitted = 0
        }
    }

    private companion object {
        const val MAX_REPORT_CHARS = 512 * 1024
    }
}
