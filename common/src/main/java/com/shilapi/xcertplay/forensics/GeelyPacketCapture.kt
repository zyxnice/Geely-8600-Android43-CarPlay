package com.shilapi.xcertplay.forensics

import java.io.File
import java.net.NetworkInterface

/**
 * Header-only, target-only capture managed by the app (S7). Each run writes numbered append-only pcap
 * segments into `forensics/capture/capture-<nonce>` under ONE store reservation that covers all live
 * segments, the pinned-segment headroom of a freeze and the status file.
 *
 * Lifecycle (driven by [heartbeat] on the runtime's dedicated heartbeat thread):
 * - STARTING: `LAUNCHED` only means the shell forked. The run is RUNNING only when the helper's
 *   nonce-tagged status.txt says `state=RUNNING`; FAILED/EXITED or no confirmation within
 *   [startConfirmMillis] ends it (with the helper's stage/errno).
 * - RUNNING: the lease is renewed every heartbeat; the helper status is checked every 5 s; a changed
 *   control port (listener fallback) retargets with a new run.
 * - STOPPING: the lease is cancelled, but the reservation and directory are KEPT until the writer is
 *   confirmed gone: a terminal status for this nonce and no live process carrying the nonce, or no such
 *   process at all. If liveness is unknown (/proc unreadable) only the terminal status or the helper's
 *   own lifetime backstop releases it. Leftover directories of earlier generations are adopted the same
 *   way (by the nonce in their name) - never deleted while their writer may run.
 */
class GeelyPacketCapture(
    private val store: ForensicsStore,
    private val launcher: Launcher,
    private val segmentBytes: Long = DEFAULT_SEGMENT_BYTES,
    private val maxSegments: Int = defaultSegments(store.limitBytes),
    private val retryMillis: Long = 30_000L,
    private val lifetimeMillis: Long = 12L * 60 * 60 * 1000,
    private val startConfirmMillis: Long = 10_000L,
    private val stopConfirmMillis: Long = 2_000L,
    private val interfaces: () -> List<String> = ::hotspotInterfaces,
    private val controlPort: () -> Int = { com.shilapi.xcertplay.forensics.ForensicsHub.controlListenerPort },
    /** Boot-relative ms (immune to wall-clock jumps; the lifetime fallback is measured in it). */
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    /** Kernel boot id, written into each run's claim. */
    private val bootId: () -> String? = { ProcNetReader().bootId().value },
    /** Capture runs of an earlier process already adopted as store debts (see [restoreLeftovers]). */
    leftovers: List<Leftover> = emptyList(),
) : ManagedCapture {
    /** A leftover run directory whose writer may still run, adopted as a store debt. */
    class Leftover(val nonce: String, val directory: File, val debt: Reservation)

    class Restored(val adopted: List<Leftover>, val log: List<String>)
    /** Seam over the bridge so the lifecycle is host-testable. */
    interface Launcher {
        fun newNonce(): String
        fun lease(nonce: String): Lease
        /** "LAUNCHED", "LAUNCH_UNCONFIRMED:<why>" (a writer may exist) or a text meaning nothing was launched. */
        fun start(lease: Lease, interfaceName: String, segmentBytes: Long, maxSegments: Int, controlPort: Int, lifetimeMillis: Long): String
        /** Is a process carrying [nonce] alive? null = unknown. */
        fun alive(nonce: String): Boolean?
    }

    interface Lease {
        fun renew()
        fun cancel()
    }

    private enum class Phase { STARTING, RUNNING, STOPPING }

    private class Run(
        val nonce: String,
        val directory: File,
        val lease: Lease?,
        val reservation: Reservation?,
        val interfaceName: String,
        val port: Int,
        val startedMs: Long,
    ) {
        var phase = Phase.STARTING
        var reason = ""
        var stoppingSinceMs = 0L
        /** Open export plans holding this run's segment descriptors (unlinked bytes stay allocated). */
        val pins = java.util.concurrent.atomic.AtomicInteger()
        /** The writer is confirmed gone (the reservation may still be held for an open export). */
        @Volatile var writerGone = false
        @Volatile var deleteWhenUnpinned = false
    }

    /** Deletes a run's directory - deferred while an export plan still holds its descriptors. */
    private fun deleteRunDirectory(run: Run) {
        if (run.pins.get() > 0) run.deleteWhenUnpinned = true else deleteRunFiles(run.directory)
    }

    private val lock = Any()
    private val runs = ArrayList<Run>()
    @Volatile private var current: Run? = null
    /** Directory of the newest run; readable after it stopped, until the next start removes it. */
    @Volatile private var lastRun: Run? = null
    @Volatile private var state = "NOT_STARTED"
    @Volatile private var stopped = false
    private var nextAttemptMs = 0L
    private var lastStatusCheckMs = 0L

    init {
        leftovers.forEach { leftover ->
            runs += Run(leftover.nonce, leftover.directory, null, leftover.debt, "unknown", 0, clock()).also {
                it.phase = Phase.STOPPING
                it.reason = "LEFTOVER_WRITER_MAY_RUN"
                it.stoppingSinceMs = clock()
            }
        }
    }

    val reservedRuns: Int get() = synchronized(lock) { runs.count { it.reservation != null && !it.reservation.released } }

    override fun status(): String {
        val run = current ?: return "$state unconfirmed_stopping=${synchronized(lock) { runs.size }}"
        return "$state iface=${run.interfaceName} port=${run.port} segmentBytes=$segmentBytes maxSegments=$maxSegments " +
            "helper=[${helperStatus(run.directory)}]"
    }

    override fun start() = synchronized(lock) { attempt() }

    override fun heartbeat() {
        synchronized(lock) {
            val now = clock()
            current?.let { run ->
                if (run.phase != Phase.STOPPING) runCatching { run.lease?.renew() }.onFailure { stopping(run, "lease_failed:${it.javaClass.simpleName}") }
                when (run.phase) {
                    Phase.STARTING -> {
                        val helper = parse(helperStatus(run.directory))
                        when {
                            helper["nonce"] == run.nonce && helper["state"] == "RUNNING" -> { run.phase = Phase.RUNNING; state = "RUNNING"; lastStatusCheckMs = now }
                            helper["nonce"] == run.nonce && helper["state"] in TERMINAL ->
                                stopping(run, "START_FAILED:stage=${helper["stage"]},errno=${helper["errno"]}")
                            now - run.startedMs > startConfirmMillis -> stopping(run, "START_UNCONFIRMED:no_running_status_within_${startConfirmMillis}ms")
                        }
                    }
                    Phase.RUNNING -> if (now - lastStatusCheckMs >= 5_000L) {
                        lastStatusCheckMs = now
                        val helper = parse(helperStatus(run.directory))
                        when {
                            helper["state"] in TERMINAL -> stopping(run, "HELPER_${helper["state"]}:${helper["stage"]}")
                            launcher.alive(run.nonce) == false -> stopping(run, "WRITER_GONE")
                            controlPort() != run.port -> { stopping(run, "RETARGET:port=${controlPort()}"); nextAttemptMs = now }
                        }
                    }
                    Phase.STOPPING -> Unit
                }
            }
            confirmStopped(now)
            if (!stopped && current == null && now >= nextAttemptMs) attempt()
        }
    }

    /** Cancels the run; waits a bounded time for confirmation; unconfirmed runs stay reserved. */
    override fun stop() {
        synchronized(lock) {
            stopped = true
            current?.let { stopping(it, "STOPPED") }
        }
        // A real-time bound (never the injectable clock, which may not advance).
        val end = System.nanoTime() + stopConfirmMillis * 1_000_000L
        while (System.nanoTime() < end) {
            synchronized(lock) { confirmStopped(clock()) }
            if (synchronized(lock) { runs.isEmpty() }) break
            Thread.sleep(50)
        }
    }

    /** Whole retained segments of the newest run (fallback only; incidents use [freezeWindow]). */
    override fun freeze(): List<File> {
        val run = current ?: lastRun ?: return emptyList()
        return run.directory.listFiles().orEmpty().filter { it.name.startsWith("seg-") && it.isFile && !FileSafety.isSymlink(it) }.sortedBy { it.name }
    }

    override fun freezeWindow(fromMicros: Long, maxBytes: Long): List<CaptureExtract>? {
        val run = current ?: lastRun ?: return null
        run.pins.incrementAndGet()
        val plan = runCatching { PcapWindow.planFrom(run.directory, fromMicros, maxBytes, pinLimit()) }
            .getOrElse { run.pins.decrementAndGet(); throw it }
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        val window = CaptureExtract(
            name = "capture-window.pcap",
            status = "${plan.status} records=${plan.records} bytes=${plan.bytes} iface=${run.interfaceName} port=${run.port} run=${run.phase}",
            open = { if (plan.header == null) java.io.ByteArrayInputStream(ByteArray(0)) else plan.open() },
            lastMicros = plan.lastMicros,
            close = {
                if (closed.compareAndSet(false, true)) {
                    plan.close()
                    if (run.pins.decrementAndGet() == 0 && run.deleteWhenUnpinned) synchronized(lock) { deleteRunFiles(run.directory) }
                }
            },
        )
        val helperState = File(run.directory, "status.txt")
        return listOf(window) + listOfNotNull(helperState.takeIf { it.isFile && !FileSafety.isSymlink(it) }?.let { status ->
            CaptureExtract("capture-helper-status.txt", "OK", { status.inputStream() }, null, {})
        })
    }

    private fun stopping(run: Run, why: String) {
        runCatching { run.lease?.cancel() }
        run.phase = Phase.STOPPING
        run.reason = why
        run.stoppingSinceMs = clock()
        if (current === run) current = null
        state = why
        nextAttemptMs = clock() + retryMillis
    }

    /** Releases runs whose writer is confirmed gone; deletes their directory unless it is the newest run's. */
    private fun confirmStopped(now: Long) {
        val done = runs.filter { run ->
            if (run.phase != Phase.STOPPING) return@filter false
            val alive = launcher.alive(run.nonce)
            val terminal = parse(helperStatus(run.directory))["state"] in TERMINAL
            if (!run.writerGone) run.writerGone = alive == false || (alive == null && (terminal || now - run.stoppingSinceMs > lifetimeMillis + 60_000L))
            // An export still holding descriptors keeps the (possibly unlinked) segments allocated.
            run.writerGone && run.pins.get() == 0
        }
        done.forEach { run ->
            run.reservation?.release()
            runs.remove(run)
            if (run !== lastRun) deleteRunDirectory(run)
        }
    }

    private fun attempt() {
        if (stopped || current != null) return
        val now = clock()
        adoptLeftovers(now)
        // Never stack runs: a new writer starts only after every earlier one is confirmed gone (capture is down
        // meanwhile; the state says so and incident windows show the gap).
        if (runs.any { it.phase == Phase.STOPPING && !it.writerGone }) {
            state = "WAITING_FOR_PREVIOUS_WRITER_EXIT:" + runs.filter { it.phase == Phase.STOPPING && !it.writerGone }.joinToString(",") { it.reason }
            return // re-checked every heartbeat: the new run starts as soon as the old writer is confirmed gone
        }
        nextAttemptMs = now + retryMillis
        val candidates = runCatching { interfaces() }.getOrElse { emptyList() }
        val chosen = choose(candidates)
        if (chosen == null) {
            state = "UNAVAILABLE:no_hotspot_interface candidates=${candidates.joinToString(",")}"
            return
        }
        val port = controlPort()
        val nonce = launcher.newNonce()
        val directory = File(store.capture, "capture-$nonce")
        val claimFile = claimFileFor(directory)
        val reservation = store.reserve(reservationBytes(), listOf(directory, claimFile), "capture").reservation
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
            // Durable run claim BEFORE the writer exists: a later app process sizes this run's debt from it,
            // never from its own (possibly smaller) configuration.
            reservation.outputStream(claimFile).use {
                it.write(CaptureClaim(bootId(), segmentBytes, maxSegments, writerMaxBytes(segmentBytes, maxSegments, store.blockBytes)).text().toByteArray())
            }
            launcher.start(lease, chosen, segmentBytes, maxSegments, port, lifetimeMillis)
        }.getOrElse { "ERROR:${it.javaClass.simpleName}" }
        val run = Run(nonce, directory, lease, reservation, chosen, port, now)
        when {
            result == "LAUNCHED" -> {
                // The previous run's directory is only removed once a new run exists and its writer is gone.
                lastRun?.takeIf { old -> old.directory != directory }?.let { deleteRunDirectory(it) } // deferred while pinned
                runs += run
                current = run
                lastRun = run
                state = "STARTING"
            }
            result.startsWith("LAUNCH_UNCONFIRMED") -> {
                runs += run
                stopping(run, "START_FAILED:$result")
            }
            else -> {
                runCatching { lease.cancel() }
                reservation.release()
                deleteRunFiles(directory)
                state = "START_FAILED:$result"
            }
        }
    }

    /** Capture directories of earlier generations: removed only when their writer is confirmed gone. */
    private fun adoptLeftovers(now: Long) {
        val known = runs.map { it.directory.name }.toSet() + listOfNotNull(lastRun?.directory?.name)
        store.capture.listFiles().orEmpty()
            .filter { OwnedNames.capture.matches(it.name) && it.name !in known && !FileSafety.isSymlink(it) }
            .forEach { directory ->
                val nonce = directory.name.removePrefix("capture-")
                when (launcher.alive(nonce)) {
                    false -> deleteRunFiles(directory)
                    else -> {
                        val hold = store.adoptDebt(leftoverDebtBytes(store, directory), listOf(directory, claimFileFor(directory)), "capture:leftover")
                        runs += Run(nonce, directory, null, hold, "unknown", 0, now).also {
                            it.phase = Phase.STOPPING
                            it.reason = "LEFTOVER_WRITER_MAY_RUN"
                            it.stoppingSinceMs = now
                        }
                    }
                }
            }
    }

    /** Most segments one export can pin (see [PcapWindow.planFrom]); the recorder runs one export at a time. */
    fun pinLimit(): Int = PcapWindow.pinLimit(CAPTURE_PHASE_MAX_BYTES, segmentBytes, maxSegments)

    /**
     * Live segments + the worst case of one export's pinned segments (each can be unlinked by rotation while
     * pinned and the current one can still grow to the limit) + status/entries.
     */
    fun reservationBytes(): Long =
        maxSegments * segmentBytes + pinLimit() * segmentBytes + (maxSegments + pinLimit() + 4) * store.blockBytes + 4096

    private fun helperStatus(directory: File): String = runCatching {
        val file = File(directory, "status.txt")
        if (!file.isFile || FileSafety.isSymlink(file)) "MISSING" else file.readText().take(1200).trim()
    }.getOrElse { "UNREADABLE:${it.javaClass.simpleName}" }

    companion object {
        private val PREFERENCE = listOf("ap", "softap", "swlan", "wlan")
        private val NAME = Regex("^(wlan|ap|softap|swlan)[0-9]{1,2}$")
        private val TERMINAL = setOf("EXITED", "FAILED")
        const val DEFAULT_SEGMENT_BYTES = 4L * 1024 * 1024

        /**
         * Startup, before any allocation: every `capture-<nonce>` directory whose writer is not confirmed gone
         * (liveness by nonce; UNKNOWN keeps it) is adopted as a debt sized for a default run; confirmed-gone
         * leftovers are removed.
         */
        fun restoreLeftovers(store: ForensicsStore, alive: (String) -> Boolean?): Restored {
            val log = ArrayList<String>()
            val adopted = ArrayList<Leftover>()
            val nonces = store.capture.listFiles().orEmpty().filter { !FileSafety.isSymlink(it) }.mapNotNull { file ->
                when {
                    OwnedNames.capture.matches(file.name) -> file.name.removePrefix("capture-")
                    OwnedNames.captureClaim.matches(file.name) -> file.name.removePrefix("capture-").removeSuffix(".claim")
                    else -> null
                }
            }.toSortedSet()
            for (nonce in nonces) {
                val directory = File(store.capture, "capture-$nonce")
                if (alive(nonce) == false) {
                    deleteRunFiles(directory)
                    log += "CAPTURE_LEFTOVER_REMOVED ${directory.name}"
                    continue
                }
                val bytes = leftoverDebtBytes(store, directory)
                adopted += Leftover(nonce, directory, store.adoptDebt(bytes, listOf(directory, claimFileFor(directory)), "capture:leftover"))
                log += "CAPTURE_LEFTOVER_ADOPTED_AS_DEBT ${directory.name} bytes=$bytes claim=${CaptureClaim.read(claimFileFor(directory))?.text()?.replace('\n', ' ') ?: "MISSING_OR_UNREADABLE(protocol_max)"}"
            }
            return Restored(adopted, log)
        }

        /** Live segments + segment metadata + status: the most one writer of this geometry can hold on disk. */
        fun writerMaxBytes(segmentBytes: Long, maxSegments: Int, block: Long): Long =
            maxSegments * segmentBytes + (maxSegments + 3) * block + 4096

        /**
         * Debt of a leftover run: max(its actual physical bytes, the maximum its writer may reach). The writer
         * maximum comes from the run's own durable claim; without a readable claim the PROTOCOL maximum
         * ([CAPTURE_PROTOCOL_MAX_LIVE_BYTES], the helper's own limit) is used - never this process's smaller
         * configuration. App-side pins are not added: they are descriptors of the dead app process.
         */
        fun leftoverDebtBytes(store: ForensicsStore, directory: File): Long {
            // The debt excludes both the directory and its claim from the scan: both belong to "actual".
            val actual = FileSafety.sizeOf(directory, blockBytes = store.blockBytes) +
                FileSafety.sizeOf(claimFileFor(directory), blockBytes = store.blockBytes)
            val claim = CaptureClaim.read(claimFileFor(directory))
            val writerMax = claim?.writerMaxBytes
                ?: (CAPTURE_PROTOCOL_MAX_LIVE_BYTES + (CAPTURE_PROTOCOL_MAX_SEGMENTS + 3) * store.blockBytes + 4096)
            return maxOf(actual, writerMax)
        }

        fun claimFileFor(directory: File) = File(directory.parentFile, directory.name + ".claim")

        private fun deleteRunFiles(directory: File) {
            FileSafety.deleteOwned(directory)
            claimFileFor(directory).delete()
        }

        /** Mirrors GeelyForensicsPolicy.MAX_CAPTURE_TOTAL_BYTES / Capture.MAX_SEGMENTS (the helper rejects more). */
        const val CAPTURE_PROTOCOL_MAX_LIVE_BYTES = 512L * 1024 * 1024
        const val CAPTURE_PROTOCOL_MAX_SEGMENTS = 64

        private object NoLauncher : Launcher {
            override fun newNonce() = error("restore only")
            override fun lease(nonce: String) = error("restore only")
            override fun start(lease: Lease, interfaceName: String, segmentBytes: Long, maxSegments: Int, controlPort: Int, lifetimeMillis: Long) = "NOT_LAUNCHED"
            override fun alive(nonce: String): Boolean? = null
        }

        /** Live segments: about 3/16 of the budget (48 MiB at 256 MiB = 12 x 4 MiB), 2..64 segments. */
        fun defaultSegments(limitBytes: Long): Int = (limitBytes * 3 / 16 / DEFAULT_SEGMENT_BYTES).toInt().coerceIn(2, 64)

        internal fun choose(candidates: List<String>): String? {
            val valid = candidates.filter { NAME.matches(it) }
            for (prefix in PREFERENCE) valid.filter { it.startsWith(prefix) && it.removePrefix(prefix).all(Char::isDigit) }.minOrNull()?.let { return it }
            return null
        }

        internal fun parse(status: String): Map<String, String> =
            status.split(' ', '\n').mapNotNull { token -> token.indexOf('=').takeIf { it > 0 }?.let { token.substring(0, it) to token.substring(it + 1) } }.toMap()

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

/**
 * One stream to place in an incident (`<phase>/capture/<name>`). [lastMicros] is the newest packet it
 * contains (coverage advances to it only after a successful copy); [close] releases pinned segments.
 */
class CaptureExtract(
    val name: String,
    val status: String,
    val open: () -> java.io.InputStream,
    val lastMicros: Long?,
    val close: () -> Unit,
)

/** Durable per-run claim written before the capture writer starts (see [GeelyPacketCapture.leftoverDebtBytes]). */
class CaptureClaim(val boot: String?, val segmentBytes: Long, val maxSegments: Int, val writerMaxBytes: Long) {
    fun text(): String = "boot=${boot ?: "UNKNOWN"}\nsegment_bytes=$segmentBytes\nmax_segments=$maxSegments\nwriter_max_bytes=$writerMaxBytes\n"

    companion object {
        /** null if missing, unreadable, too large or inconsistent (the caller then uses the protocol maximum). */
        fun read(file: File): CaptureClaim? = runCatching {
            if (!file.isFile || FileSafety.isSymlink(file) || file.length() > 1024) return null
            val fields = file.readLines().mapNotNull { line -> line.indexOf('=').takeIf { it > 0 }?.let { line.substring(0, it) to line.substring(it + 1) } }.toMap()
            val claim = CaptureClaim(fields["boot"]?.takeIf { it != "UNKNOWN" }, fields.getValue("segment_bytes").toLong(),
                fields.getValue("max_segments").toInt(), fields.getValue("writer_max_bytes").toLong())
            claim.takeIf { it.segmentBytes > 0 && it.maxSegments > 0 && it.writerMaxBytes >= it.segmentBytes * it.maxSegments }
        }.getOrNull()
    }
}
