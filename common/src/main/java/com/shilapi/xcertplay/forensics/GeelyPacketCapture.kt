package com.shilapi.xcertplay.forensics

import java.io.File
import java.net.NetworkInterface

/**
 * Header-only capture managed by the app (S7). The root helper writes a two-segment pcap ring into
 * `forensics/capture/capture-<nonce>` (a store reservation sized 2 x segment + status + entries) and
 * keeps running only while [heartbeat] renews its lease (the runtime's dedicated heartbeat thread,
 * once per second); [stop] cancels the lease so the helper exits within ~250 ms.
 *
 * A start that cannot run (no hotspot interface yet, helper refused, bridge busy) is retried from the
 * heartbeat every [retryMillis] with a new nonce and directory; the previous capture directory of this
 * module is removed first (owned names only, links never followed).
 */
class GeelyPacketCapture(
    private val store: ForensicsStore,
    private val launcher: Launcher,
    private val segmentBytes: Long = defaultSegmentBytes(store.limitBytes),
    private val retryMillis: Long = 30_000L,
    private val lifetimeMillis: Long = 12L * 60 * 60 * 1000,
    private val interfaces: () -> List<String> = ::hotspotInterfaces,
    private val clock: () -> Long = System::currentTimeMillis,
) : ManagedCapture {
    /** Seam over the bridge (start + lease) so the lifecycle is host-testable. */
    interface Launcher {
        fun newNonce(): String
        fun lease(nonce: String): Lease
        /** Returns "LAUNCHED" or a failure text. */
        fun start(lease: Lease, interfaceName: String, segmentBytes: Long, lifetimeMillis: Long): String
    }

    interface Lease {
        fun renew()
        fun cancel()
    }

    private class Active(val nonce: String, val directory: File, val lease: Lease, val reservation: Reservation, val interfaceName: String)

    private val lock = Any()
    @Volatile private var active: Active? = null
    /** Ring of the most recent run; stays readable after the helper stopped, until the next start. */
    @Volatile private var lastRun: Active? = null
    @Volatile private var state = "NOT_STARTED"
    @Volatile private var stopped = false
    private var nextAttemptMs = 0L
    private var lastStatusCheckMs = 0L

    override fun status(): String {
        val current = active ?: return state
        return "$state iface=${current.interfaceName} segmentBytes=$segmentBytes helper=[${helperStatus(current.directory)}]"
    }

    override fun start() {
        synchronized(lock) { attempt() }
    }

    override fun heartbeat() {
        synchronized(lock) {
            if (stopped) return
            val current = active
            if (current == null) {
                if (clock() >= nextAttemptMs) attempt()
                return
            }
            runCatching { current.lease.renew() }.onFailure { end(current, "LEASE_FAILED:${it.javaClass.simpleName}") }
            val now = clock()
            if (now - lastStatusCheckMs >= 5_000L) {
                lastStatusCheckMs = now
                val helper = helperStatus(current.directory)
                // The helper rewrites status.txt each second; STOPPED means its loop ended (lease, lifetime, error).
                if (helper.startsWith("state=STOPPED")) end(current, "HELPER_STOPPED:" + field(helper, "reason"))
            }
        }
    }

    override fun stop() {
        synchronized(lock) {
            stopped = true
            active?.let { end(it, "STOPPED") }
        }
    }

    /** Whole current segments (diagnostic fallback); incidents use [freezeWindow]. */
    override fun freeze(): List<File> {
        val current = active ?: lastRun ?: return emptyList()
        return segments(current.directory)
    }

    override fun freezeWindow(fromWallMs: Long, maxBytes: Long): List<CaptureExtract>? {
        val current = active ?: lastRun ?: return null
        val rotationsBefore = field(helperStatus(current.directory), "rotations")
        val plan = PcapWindow.plan(segments(current.directory), fromWallMs, maxBytes)
        val extract = CaptureExtract(
            name = "capture-window.pcap",
            status = "${plan.status} records=${plan.records} bytes=${plan.bytes} iface=${current.interfaceName}",
            open = { plan.open() },
            postCheck = {
                val after = field(helperStatus(current.directory), "rotations")
                if (after != rotationsBefore) "ROTATED_DURING_COPY rotations_before=$rotationsBefore after=$after" else null
            },
        )
        val helperState = File(current.directory, "status.txt")
        return if (plan.header == null) listOf(extract.copy(open = { java.io.ByteArrayInputStream(ByteArray(0)) }))
        else listOf(extract) + listOfNotNull(helperState.takeIf { it.isFile }?.let { status ->
            CaptureExtract("capture-helper-status.txt", "OK", { status.inputStream() }, { null })
        })
    }

    private fun attempt() {
        if (stopped || active != null) return
        nextAttemptMs = clock() + retryMillis
        val candidates = runCatching { interfaces() }.getOrElse { emptyList() }
        val chosen = choose(candidates)
        if (chosen == null) {
            state = "UNAVAILABLE:no_hotspot_interface candidates=${candidates.joinToString(",")}"
            return
        }
        removeOwnStaleDirectories()
        val nonce = launcher.newNonce()
        val directory = File(store.capture, "capture-$nonce")
        val reservation = store.reserve(2 * segmentBytes + 8 * store.blockBytes + 4096, listOf(directory), "capture").reservation
        if (reservation == null) {
            state = "UNAVAILABLE:store_refused ${store.lastRefusal}"
            return
        }
        val lease = runCatching { launcher.lease(nonce) }.getOrElse {
            reservation.release()
            state = "ERROR:lease_${it.javaClass.simpleName}"
            return
        }
        val result = runCatching {
            reservation.mkdirs(directory)
            launcher.start(lease, chosen, segmentBytes, lifetimeMillis)
        }.getOrElse { "ERROR:${it.javaClass.simpleName}" }
        if (result != "LAUNCHED") {
            runCatching { lease.cancel() }
            reservation.release()
            FileSafety.deleteOwned(directory)
            state = "START_FAILED:$result"
            return
        }
        active = Active(nonce, directory, lease, reservation, chosen).also { lastRun = it }
        lastStatusCheckMs = clock()
        state = "RUNNING"
    }

    private fun end(current: Active, why: String) {
        runCatching { current.lease.cancel() }
        // The directory stays (counted by the store scan) until the next start removes it.
        current.reservation.release()
        active = null
        state = why
        nextAttemptMs = clock() + retryMillis
    }

    private fun removeOwnStaleDirectories() {
        store.capture.listFiles()?.filter { OwnedNames.capture.matches(it.name) && it.name != active?.directory?.name }
            ?.forEach { FileSafety.deleteOwned(it) }
        lastRun = null
    }

    private fun segments(directory: File): List<File> =
        listOf(File(directory, "ring-A.pcap"), File(directory, "ring-B.pcap"))
            .filter { it.isFile && !FileSafety.isSymlink(it) }

    private fun helperStatus(directory: File): String = runCatching {
        val file = File(directory, "status.txt")
        if (!file.isFile || FileSafety.isSymlink(file)) "MISSING" else file.readText().take(600).trim()
    }.getOrElse { "UNREADABLE:${it.javaClass.simpleName}" }

    companion object {
        private val PREFERENCE = listOf("ap", "softap", "swlan", "wlan")
        private val NAME = Regex("^(wlan|ap|softap|swlan)[0-9]{1,2}$")

        /** At 256 MiB: 24 MiB segments (two = 48 MiB, about 10 min of header-only CarPlay traffic). */
        fun defaultSegmentBytes(limitBytes: Long): Long = (limitBytes * 3 / 32).coerceIn(1L shl 20, 64L shl 20)

        internal fun choose(candidates: List<String>): String? {
            val valid = candidates.filter { NAME.matches(it) }
            for (prefix in PREFERENCE) valid.filter { it.startsWith(prefix) && it.removePrefix(prefix).all(Char::isDigit) }.minOrNull()?.let { return it }
            return null
        }

        internal fun field(status: String, key: String): String =
            status.split(' ').firstOrNull { it.startsWith("$key=") }?.substringAfter('=') ?: "MISSING"

        /** Up, non-loopback interfaces with an IPv4 address and a hotspot-style name. */
        fun hotspotInterfaces(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
                .filter { iface -> iface.inetAddresses.toList().any { it is java.net.Inet4Address } }
                .map { it.name }
                .filter { NAME.matches(it) }
        }.getOrDefault(emptyList())
    }
}

/** One stream to place in an incident (`<phase>/capture/<name>`), with a check run after the copy. */
data class CaptureExtract(
    val name: String,
    val status: String,
    val open: () -> java.io.InputStream,
    val postCheck: () -> String?,
)
