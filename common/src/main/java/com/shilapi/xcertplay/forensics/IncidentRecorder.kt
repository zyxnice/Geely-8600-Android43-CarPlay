package com.shilapi.xcertplay.forensics

import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/** Root-only evidence (S6 helper). Implementations must bound their own time. */
interface PrivilegedEvidence {
    /** Capability text for the report, e.g. "OK", "UNAVAILABLE:not_h53", "DENIED:oem_bridge". */
    fun status(): String

    /**
     * Writes root-only evidence for [tids] of [pid] into [outputDirectory] (inside the store, owned
     * by an open reservation of [maxBytes]). Returns a status line; never throws.
     */
    fun snapshot(outputDirectory: File, pid: Int, tids: List<Int>, maxBytes: Long, deadlineMillis: Long): String

    /**
     * True once no external writer started by [snapshot] can still be running (the process-wide OEM
     * call returned, i.e. the helper process exited). Output of a call that returned
     * `TIMEOUT:writer_unconfirmed` stays withheld (and reserved) until this is true.
     */
    fun writerIdle(): Boolean = true

    /**
     * Is a helper process whose command line carries [token] (the output directory name) alive?
     * null = unknown. Unlike [writerIdle] this survives an app-process restart (it reads /proc).
     */
    fun writerAlive(token: String): Boolean? = null
}

/** Header-only packet ring (S7). Implementations must bound their own time. */
interface PacketCapture {
    fun status(): String
    /** Files of the current ring (oldest first) to copy into an incident. */
    fun freeze(): List<File>
    /**
     * Optional time-window export: records at or after [fromWallMs], at most [maxBytes] (oldest dropped
     * first). null = not supported, the recorder then copies [freeze] files whole.
     */
    fun freezeWindow(fromMicros: Long, maxBytes: Long): List<CaptureExtract>? = null
}

/** Runs a fixed command with a deadline, returning its raw stdout (S5 uses `logcat -d`). */
fun interface CommandRunner {
    fun run(command: List<String>, timeoutMillis: Long): CommandResult
}

class CommandResult(val status: String, val output: InputStream?)

/** Tunables (initial values; adjustable after on-car measurement). */
data class RecorderSettings(
    val sampleIntervalNs: Long = 1_000_000_000L,
    val blackBoxFlushNs: Long = 10_000_000_000L,
    val preWindowNs: Long = 120_000_000_000L,
    val postStableNs: Long = 60_000_000_000L,
    val maxIncidentNs: Long = 5 * 60_000_000_000L,
    val cooldownNs: Long = 15 * 60_000_000_000L,
    val maxIncidentsPerDay: Int = 12,
    val incidentBudgetBytes: Long = 24L * 1024 * 1024,
    val minimalBudgetBytes: Long = 1024L * 1024,
    val mediaGapMs: Long = 1_500L,
    val queueCapacity: Int = 512,
    /** >= (preWindow + maxIncident) / (sampleInterval / 2): the final freeze's whole window at incident rate. */
    val sampleHistory: Int = 1000,
    val logcatTimeoutMs: Long = 3_000L,
    val helperDeadlineMs: Long = 5_000L,
    /** At stop, how long to wait for an unconfirmed helper writer before leaving its output withheld. */
    val withheldShutdownWaitNs: Long = 12_000_000_000L,
    val stackTimeoutMs: Long = 500L,
    val maxIncidentsKept: Int = 20,
)

/**
 * Turns forensic signals into incident bundles. Business threads only call the [ForensicsSink]
 * methods, which append to a lock-free bounded queue and return; everything else runs on the single
 * worker thread ([processPending] / [tick]), including all storage, sampling and helper work.
 *
 * Incident lifecycle: first trigger → open bundle and freeze the pre-window at once (so a crash or
 * power loss still leaves a recoverable `.incomplete` bundle) → keep sampling during the post-window,
 * covering reconnect attempts → close when a newer control session has been active for
 * [RecorderSettings.postStableNs], or after [RecorderSettings.maxIncidentNs] → final freeze →
 * atomic commit. Later triggers while open are appended to the same incident.
 */
class IncidentRecorder(
    private val store: ForensicsStore,
    private val emergency: EmergencyLog,
    private val blackBox: BlackBox,
    private val installationProvider: () -> ForensicsHub.Installation?,
    private val sampler: ControlTcpSampler,
    private val settings: RecorderSettings = RecorderSettings(),
    private val monotonic: () -> Long = System::nanoTime,
    private val wall: () -> Long = System::currentTimeMillis,
    private val logcat: CommandRunner = ProcessCommandRunner,
    private val legacyLogs: List<File> = emptyList(),
    private val privileged: PrivilegedEvidence? = null,
    private val capture: PacketCapture? = null,
    private val capabilities: () -> JSONObject = { JSONObject() },
    private val onJoinWindow: (waiting: Boolean) -> Unit = {},
    /** Bounded stack capture (shared live-thread cap in [ThreadSnapshot]); injectable for tests. */
    private val stackCapture: (Thread?, Long) -> Evidence<String> = { thread, millis -> ThreadSnapshot.javaStack(thread, millis) },
    /** Kernel boot id (claims of a previous boot belong to dead writers). */
    private val bootId: () -> String? = { ProcNetReader().bootId().value },
    /** Boot-relative milliseconds, the helper's own deadline domain (survives app restarts and wall jumps). */
    private val elapsed: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) : ForensicsSink {
    private class Signal(val atNs: Long, val wallMs: Long, val kind: String, val text: String, val trigger: ForensicTrigger?)

    private val queue = ConcurrentLinkedQueue<Signal>()
    private val queued = AtomicInteger()
    private val dropped = AtomicLong()
    @Volatile var wakeup: (() -> Unit)? = null

    // Worker-thread state below.
    private val samples = TimedHistory(settings.sampleHistory)
    /** Nothing before this was recorded by this generation (a window reaching further back has a gap). */
    private val recordingStartedNs = monotonic()
    private val events = TimedHistory(SIGNAL_HISTORY)
    private val lastTrigger = HashMap<TriggerKind, Long>()
    private var lastSampleNs = Long.MIN_VALUE
    private var lastFlushNs = Long.MIN_VALUE
    private var lastFlushedSequence = -1L
    private var lastMediaRestoreNs = 0L
    private var open: OpenIncident? = null
    private var serial = 0
    /** Helper outputs whose writer exit is not yet confirmed (outside any bundle, still reserved). */
    /**
     * An external helper output whose writer is not confirmed gone. [claim] is the persisted record written
     * BEFORE the helper was started (boot id, elapsed-realtime deadline, maximum size), so a restarted app
     * process can still decide. [hold] is null only if the promise could not be re-reserved after a restart:
     * then no new incident is opened until it is released.
     */
    private class Withheld(val directory: File, val claimFile: File, val hold: Reservation?, val phase: String,
                           val inProcess: Boolean, val notBeforeNs: Long, val claim: HelperClaim?)
    private val withheldLock = Any()
    private val withheld = ArrayList<Withheld>()
    val withheldCount: Int get() = synchronized(withheldLock) { withheld.size }
    var committedCount = 0; private set
    var incompleteCount = 0; private set
    var skippedCount = 0; private set

    private inner class OpenIncident(
        val bundle: IncidentBundle,
        val firstTrigger: ForensicTrigger,
        val openedNs: Long,
        val openedWallMs: Long,
    ) {
        val triggers = JSONArray()
        var priority = IncidentPriority.RECOVERED_EARLY
        var maxSessionSerialAtOpen = 0
        val annotations = LinkedHashSet<String>()
        /** Wall time up to which capture records were already exported by the early freeze. */
        var captureCoveredUntilMicros = Long.MIN_VALUE
        /** The pre-window start first requested (reused while nothing was saved yet). */
        var captureRequestedFromMicros = Long.MIN_VALUE
    }

    val droppedSignals: Long get() = dropped.get()
    val hasOpenIncident: Boolean get() = open != null

    // ---- ForensicsSink: business threads, enqueue only ------------------------------------------

    override fun onTrigger(trigger: ForensicTrigger) = enqueue("trigger", trigger.detail, trigger)

    override fun onMediaWindow(label: String, readMaxMs: Long, interArrivalMaxMs: Long, ended: Boolean) {
        val worst = maxOf(readMaxMs, interArrivalMaxMs)
        if (worst >= settings.mediaGapMs) {
            enqueue("media", "label=$label readMaxMs=$readMaxMs interArrivalMaxMs=$interArrivalMaxMs ended=$ended",
                ForensicTrigger(TriggerKind.MEDIA_GAP, monotonic(), -1, "label=$label readMaxMs=$readMaxMs interArrivalMaxMs=$interArrivalMaxMs"))
        }
    }

    override fun onConnectionEvent(message: String) = enqueue("connection", message, null)

    override fun onMediaRouteEvent(message: String) = enqueue("media_route", message, null)

    override fun onControlOpened(probe: ControlSessionProbe) = enqueue("control_open", "session=${probe.serial}", null)

    override fun onControlClosed(probe: ControlSessionProbe) =
        enqueue("control_close", "session=${probe.serial} reason=${CloseReason.name(probe.closeReason)}", null)

    override fun onSessionEnded(probe: ControlSessionProbe?, source: String?, reason: String?) {
        val detail = "session=${probe?.serial ?: -1} source=${source ?: "none"} reason=${reason ?: "none"}"
        enqueue("session_end", detail, ForensicTrigger(TriggerKind.SESSION_END, monotonic(), probe?.serial ?: -1, detail))
    }

    private fun enqueue(kind: String, text: String, trigger: ForensicTrigger?) {
        if (queued.incrementAndGet() > settings.queueCapacity) {
            queued.decrementAndGet()
            dropped.incrementAndGet()
            return
        }
        queue.add(Signal(monotonic(), wall(), kind, text.take(400), trigger))
        wakeup?.invoke()
    }

    // ---- worker thread ---------------------------------------------------------------------------

    /** Drains queued signals. Worker thread only. */
    fun processPending() {
        while (true) {
            val signal = queue.poll() ?: return
            queued.decrementAndGet()
            events.add(signal.atNs, "${signal.atNs},${signal.wallMs},${signal.kind},${signal.text.replace(',', ';')}")
            when (signal.kind) {
                "connection" -> handleConnectionStage(signal.text)
                "control_open" -> onJoinWindow(false)
                "media_route" -> if (signal.text.contains("restoration")) lastMediaRestoreNs = signal.atNs
            }
            signal.trigger?.let { handleTrigger(it, signal) }
        }
    }

    /**
     * Controller stage text is `stage=<name>` where <name> is either `WaitingForWifiJoin` (JVM
     * simpleName) or `CarPlayStatus$WaitingForWifiJoin` (seen in the car's diplay.log on API 18).
     * WaitingForWifiJoin opens the join-wait window; a terminal or successful stage, or a teardown,
     * closes it so a cancelled/failed attempt cannot leave a stale window behind.
     */
    private fun handleConnectionStage(text: String) {
        if (text.contains("teardown begin")) onJoinWindow(false)
        val stage = STAGE.find(text)?.groupValues?.get(1) ?: return
        when (stage) {
            "WaitingForWifiJoin" -> onJoinWindow(true)
            "WirelessActive", "ControlEnded", "RunningControl" -> onJoinWindow(false)
            "Failed" -> {
                onJoinWindow(false)
                open?.annotations?.add("attempt_failed")
            }
        }
    }

    /** Periodic work: sampling, black-box flush, incident close. Worker thread only. */
    fun tick() {
        val now = monotonic()
        processPending()
        releaseWithheld()
        if (lastSampleNs == Long.MIN_VALUE || now - lastSampleNs >= sampleInterval()) {
            lastSampleNs = now
            sampleOnce(now)
        }
        if (lastFlushNs == Long.MIN_VALUE || now - lastFlushNs >= settings.blackBoxFlushNs) {
            lastFlushNs = now
            flushBlackBox()
        }
        open?.let { incident -> if (shouldClose(incident, now)) close(incident, "post_window_complete") }
    }

    /** Commits an open incident (runtime stop). Worker thread only. */
    fun shutdown(reason: String) {
        processPending()
        open?.let { close(it, reason) }
        // Bounded wait for unconfirmed writers (the helper hard-halts at its own deadline <= 10 s).
        val end = monotonic() + settings.withheldShutdownWaitNs
        while (withheldCount > 0 && monotonic() < end) {
            releaseWithheld()
            if (withheldCount > 0) Thread.sleep(50)
        }
        synchronized(withheldLock) { withheld.toList() }.forEach { emergency.write(wall(), "HELPER_OUTPUT_STILL_UNCONFIRMED_AT_STOP ${it.directory.name}") }
        flushBlackBox()
    }

    private fun sampleInterval() = if (open != null) settings.sampleIntervalNs / 2 else settings.sampleIntervalNs

    private fun sampleOnce(now: Long) {
        val probes = installationProvider()?.openProbes().orEmpty()
        val sample = runCatching { sampler.sample(probes, now) }.getOrNull() ?: return
        val line = buildString {
            append("t=").append(now).append(" wall=").append(wall())
            append(" tcp=").append(sample.tcpStatus)
            sample.tcpRows.forEach { append(" | row ").append(it) }
            sample.tcpInfoStatus.forEach { append(" | ").append(it) }
            sample.tcpInfoRows.forEach { append(" | info ").append(it) }
            append(" | counters=").append(sample.counterStatus)
            sample.counterDeltas.forEach { (key, value) -> append(' ').append(key).append('=').append(value) }
            sample.threadStates.forEach { append(" | ").append(it) }
            probes.forEach { append(" | probe ").append(it.state().describe(now)) }
        }
        samples.add(now, line)
        sample.triggers.forEach { handleTrigger(it, Signal(now, wall(), "trigger", it.detail, it)) }
    }

    private fun flushBlackBox() {
        val ring = installationProvider()?.ring ?: return
        val snapshot = ring.snapshot()
        val fresh = snapshot.events.filter { it.sequence > lastFlushedSequence }
        if (fresh.isNotEmpty()) lastFlushedSequence = fresh.last().sequence
        val lines = fresh.map { "stage," + it.csv() } + samples.lines().takeLast(10).map { "sample,$it" }
        blackBox.append(lines)
    }

    private fun handleTrigger(trigger: ForensicTrigger, signal: Signal) {
        val now = signal.atNs
        val current = open
        if (current != null) {
            current.triggers.put(triggerJson(trigger, signal))
            raisePriority(current, trigger)
            if (lastMediaRestoreNs != 0L && now - lastMediaRestoreNs <= 60_000_000_000L &&
                (trigger.kind == TriggerKind.MEDIA_GAP || trigger.kind.name.startsWith("RECONNECT"))
            ) current.annotations.add("after_bluetooth_media_restore")
            return
        }
        if (trigger.kind != TriggerKind.SESSION_END) {
            val last = lastTrigger[trigger.kind]
            if (last != null && now - last < settings.cooldownNs) {
                events.add(now, "$now,${signal.wallMs},cooldown_suppressed,${trigger.kind}")
                return
            }
        }
        lastTrigger[trigger.kind] = now
        if (incidentsInLastDay(signal.wallMs) >= settings.maxIncidentsPerDay) {
            skippedCount++
            emergency.write(signal.wallMs, "SKIPPED_DAILY_CAP trigger=${trigger.kind}")
            return
        }
        openIncident(trigger, signal)
    }

    private fun openIncident(trigger: ForensicTrigger, signal: Signal) {
        if (expansionBlocked) {
            skippedCount++
            emergency.write(signal.wallMs, "SKIPPED_UNRESERVED_LEFTOVER_WRITER trigger=${trigger.kind}")
            return
        }
        store.enforceCount(settings.maxIncidentsKept)
        val budget = minOf(settings.incidentBudgetBytes, store.limitBytes / 4)
        val bundle = IncidentBundle.open(store, signal.wallMs, ++serial, budget)
            ?: IncidentBundle.open(store, signal.wallMs, serial, settings.minimalBudgetBytes)
        if (bundle == null) {
            skippedCount++
            emergency.write(signal.wallMs, "SKIPPED_NO_SPACE trigger=${trigger.kind} refusal=${store.lastRefusal}")
            return
        }
        val incident = OpenIncident(bundle, trigger, signal.atNs, signal.wallMs)
        incident.triggers.put(triggerJson(trigger, signal))
        raisePriority(incident, trigger)
        incident.maxSessionSerialAtOpen = installationProvider()?.openProbes()?.maxOfOrNull { it.serial } ?: 0
        if (budget != bundle.remainingBytes + bundle.usedBytes) incident.annotations.add("reduced_budget:${store.lastRefusal}")
        open = incident
        freeze(incident, "early", signal.atNs - settings.preWindowNs)
    }

    private fun shouldClose(incident: OpenIncident, now: Long): Boolean {
        if (now - incident.openedNs >= settings.maxIncidentNs) return true
        val probes = installationProvider()?.openProbes().orEmpty()
        return probes.any { it.serial > incident.maxSessionSerialAtOpen && it.state().active && now - it.state().activeSinceNs >= settings.postStableNs }
    }

    private fun close(incident: OpenIncident, reason: String) {
        freeze(incident, "final", incident.openedNs - settings.preWindowNs)
        val metadata = metadata(incident).put("closeReason", reason)
        when (val result = incident.bundle.commit(metadata, incident.priority)) {
            is IncidentBundle.CommitResult.Committed -> committedCount++
            is IncidentBundle.CommitResult.Incomplete -> {
                incompleteCount++
                emergency.write(wall(), "INCIDENT_NOT_COMMITTED ${incident.bundle.name} reason=${result.reason} at=${result.directory?.name ?: "none"}")
            }
        }
        open = null
    }

    /** Deletes withheld helper outputs once their writer is confirmed gone, then releases their budget. */
    private fun releaseWithheld() {
        val ready = synchronized(withheldLock) { withheld.filter { writerGone(it) } }
        ready.forEach {
            FileSafety.deleteOwned(it.directory)
            it.claimFile.delete()
            it.hold?.release()
            emergency.write(wall(), "HELPER_OUTPUT_RELEASED_AFTER_WRITER_EXIT ${it.directory.name} phase=${it.phase}")
        }
        synchronized(withheldLock) { withheld.removeAll(ready) }
    }

    /**
     * Evidence that the writer of [w] cannot write any more:
     * - /proc has no process carrying its token (works across app restarts);
     * - in this process: the OEM call returned (and, after a transport failure, the hard deadline passed);
     * - its claim is from another boot (a reboot killed it);
     * - liveness unknown, same boot: the helper's own hard deadline (elapsed realtime) has passed.
     * The app's in-memory flight state is NEVER used for writers of an earlier app process.
     */
    private fun writerGone(w: Withheld): Boolean {
        val alive = privileged?.writerAlive(w.directory.name)
        if (alive == false) return true
        if (w.inProcess && privileged?.writerIdle() == true && monotonic() >= w.notBeforeNs) return true
        if (w.inProcess) return false
        val claim = w.claim ?: return false
        val boot = bootId()
        if (claim.boot != null && boot != null && claim.boot != boot) return true
        return alive == null && claim.boot != null && claim.boot == boot && elapsed() > claim.deadlineElapsedMs
    }

    /**
     * Startup: helper outputs and claims left by an earlier app process. Each is re-reserved at its claimed
     * maximum BEFORE any new allocation and withheld until [writerGone]; if the promise cannot be
     * re-reserved, no new incident opens until it is released (expansion stops, nothing is deleted early).
     */
    fun adoptLeftoverHelperOutputs() {
        val entries = store.helperOut.listFiles().orEmpty().filter { !FileSafety.isSymlink(it) }
        val tokens = entries.mapNotNull { file ->
            when {
                OwnedNames.helperOutput.matches(file.name) -> file.name
                OwnedNames.helperClaim.matches(file.name) -> file.name.removeSuffix(".claim")
                else -> null
            }
        }.toSortedSet()
        for (token in tokens) {
            val directory = File(store.helperOut, token)
            val claimFile = File(store.helperOut, "$token.claim")
            val claim = HelperClaim.read(claimFile)
            val candidate = Withheld(directory, claimFile, null, "leftover", false, 0L, claim)
            if (writerGone(candidate)) {
                FileSafety.deleteOwned(directory)
                claimFile.delete()
                emergency.write(wall(), "HELPER_OUTPUT_LEFTOVER_REMOVED $token claim=${claim?.text()?.replace('\n', ' ') ?: "none"}")
                continue
            }
            val maxBytes = (claim?.maxBytes ?: HELPER_MAX_BYTES) + ((claim?.maxFiles ?: HELPER_MAX_FILES) + 2) * store.blockBytes
            val hold = store.reserve(maxBytes, listOf(directory, claimFile), "helper:leftover", evictable = false).reservation
            if (hold == null) emergency.write(wall(), "HELPER_OUTPUT_LEFTOVER_UNRESERVED $token refusal=${store.lastRefusal}; expansion stopped")
            synchronized(withheldLock) { withheld += Withheld(directory, claimFile, hold, "leftover", false, 0L, claim) }
        }
    }

    /** True while a leftover writer's promise could not be reserved: no new incidents (no expansion). */
    private val expansionBlocked: Boolean get() = synchronized(withheldLock) { withheld.any { it.hold == null } }

    private fun randomHex(): String {
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** Freeze one phase of the incident. All copies are raw; failures are recorded, never hidden. */
    private fun freeze(incident: OpenIncident, phase: String, sinceNs: Long) {
        val bundle = incident.bundle
        val now = monotonic()
        val installation = installationProvider()
        val ring = installation?.ring?.snapshot(sinceNs)
        bundle.writeText("$phase/control-stages.csv", buildString {
            append(StageEvent.CSV_HEADER).append('\n')
            if (ring == null) append("# hub not installed\n") else {
                append("# window_since_ns=$sinceNs covered=${ring.windowCovered} oldest_retained_ns=${ring.oldestRetainedNs ?: "UNKNOWN"}")
                append(if (ring.windowCovered) "\n" else " GAP: events between window start and oldest_retained_ns were overwritten\n")
                append("# droppedBeforeWindow=${ring.droppedBeforeWindow} unreadableSlots=${ring.unreadableSlots} ")
                append("droppedByContention=${ring.droppedByContention} writtenTotal=${ring.writtenTotal}\n")
                ring.events.forEach { append(it.csv()).append('\n') }
            }
        })
        bundle.writeText("$phase/samples.txt", samples.coverage(sinceNs) + "\n" + samples.lines().joinToString("\n", postfix = "\n"))
        bundle.writeText("$phase/signals.csv", events.coverage(sinceNs) + "\nmonotonic_ns,wall_ms,kind,text\n" +
            events.lines().joinToString("\n", postfix = "\n"))
        listOf("control-stages" to (ring?.windowCovered ?: false), "samples" to samples.covers(sinceNs), "signals" to events.covers(sinceNs))
            .filterNot { it.second }.forEach { bundle.note("$phase/${it.first}", "WINDOW_GAP", "history did not reach window start $sinceNs") }
        if (recordingStartedNs > sinceNs) bundle.note("$phase/window", "WINDOW_BEFORE_RECORDING_START",
            "recording_started_ns=$recordingStartedNs window_since_ns=$sinceNs missing_ms=${(recordingStartedNs - sinceNs) / 1_000_000}")
        val probes = installation?.openProbes().orEmpty()
        bundle.writeText("$phase/probes.txt", probes.joinToString("\n", postfix = "\n") { probe ->
            val clock = probe.phoneClock()
            probe.state().describe(now) + " phoneClock=" +
                (clock?.let { "synced=${it.synced} offsetNs=${it.offsetNs} rttNs=${it.rttNs}" } ?: "MISSING")
        })
        val stacks = probes.joinToString("\n") { probe ->
            val stack = stackCapture(probe.controlThread(), settings.stackTimeoutMs)
            "session=${probe.serial} status=${stack.status} ${stack.detail}\n${stack.value ?: ""}"
        }
        bundle.writeText("$phase/control-thread-stacks.txt", stacks.ifEmpty { "no open control sessions\n" })

        val logcatResult = runCatching { logcat.run(listOf("logcat", "-d", "-v", "threadtime"), settings.logcatTimeoutMs) }
            .getOrElse { CommandResult("ERROR:${it.javaClass.simpleName}", null) }
        val output = logcatResult.output
        if (output != null) output.use { bundle.copyStream("$phase/logcat-own.txt", it, logcatResult.status) }
        else bundle.note("$phase/logcat-own.txt", logcatResult.status, "no_output")

        legacyLogs.forEach { bundle.copyRaw("$phase/logs/${it.name}", it) }
        blackBox.segments().forEach { bundle.copyRaw("$phase/blackbox/${it.name}", it) }
        if (phase == "early") store.lastboot.listFiles()?.filter { OwnedNames.segment.matches(it.name) }
            ?.forEach { bundle.copyRaw("lastboot/${it.name}", it) }

        val helper = privileged
        if (helper == null) bundle.note("$phase/helper", "UNAVAILABLE", "no_privileged_backend")
        else {
            val budget = minOf(bundle.remainingBytes / 3, HELPER_MAX_BYTES)
            // The helper writes ONLY into a fresh store area reserved here, never into the bundle.
            val token = "out-" + randomHex()
            val out = File(store.helperOut, token)
            val claimFile = File(store.helperOut, "$token.claim")
            val hold = store.reserve(budget + (HELPER_MAX_FILES + 2) * store.blockBytes, listOf(out, claimFile), "helper:$phase").reservation
            if (hold == null) bundle.note("$phase/helper", "TRUNCATED_QUOTA", "helper_reservation_refused:${store.lastRefusal}")
            else {
                // Persist the claim first (fsync'd): a restarted app process must not take a missing in-memory
                // flight for "the writer stopped". Deadline in the helper's own elapsed-realtime domain.
                val claim = HelperClaim(bootId(), elapsed() + GeelyHelperLimits.WINDOW_CEILING_MS + 2_000L, budget, HELPER_MAX_FILES)
                val prepared = runCatching {
                    hold.outputStream(claimFile).use { it.write(claim.text().toByteArray()) }
                    hold.mkdirs(out)
                }
                val status = if (prepared.isFailure) "ERROR:prepare_${prepared.exceptionOrNull()!!.javaClass.simpleName}" else runCatching {
                    helper.snapshot(out, myPid(), probes.map { it.state().nativeTid }.filter { it >= 0 }, budget, settings.helperDeadlineMs)
                }.getOrElse { "ERROR:${it.javaClass.simpleName}" }
                bundle.note("$phase/helper", if (status.startsWith("OK")) "OK" else "DEGRADED", status)
                val unconfirmed = status == "TIMEOUT:writer_unconfirmed"
                val transportFailed = status.startsWith("ERROR:transport_")
                if (unconfirmed || transportFailed) {
                    // Exit not confirmed: the directory may still change. Keep it OUT of the bundle and keep
                    // its reservation until the writer is observed gone (flight ended) and, after a transport
                    // failure, also until the helper's own hard deadline has passed.
                    val notBefore = if (transportFailed) monotonic() + (settings.helperDeadlineMs + 2_000L) * 1_000_000L else 0L
                    synchronized(withheldLock) { withheld += Withheld(out, claimFile, hold, phase, true, notBefore, claim) }
                    bundle.note("$phase/helper", "WITHHELD_UNCONFIRMED_WRITER", "kept_outside_bundle=${out.name}")
                } else {
                    bundle.adoptExternalDirectory("$phase/helper", out, budget, HELPER_MAX_FILES)
                    if (out.exists()) FileSafety.deleteOwned(out)
                    claimFile.delete()
                    hold.release()
                }
            }
        }
        val packets = capture
        val window = packets?.let { source ->
            // early: the pre-window before the trigger; final: only what was not yet SAVED (the watermark moves
            // only after a successful copy, to the newest packet actually exported).
            if (incident.captureRequestedFromMicros == Long.MIN_VALUE)
                incident.captureRequestedFromMicros = (wall() - (now - sinceNs) / 1_000_000) * 1000
            val covered = incident.captureCoveredUntilMicros
            val from = if (covered == Long.MIN_VALUE) incident.captureRequestedFromMicros else covered
            val limit = minOf(bundle.remainingBytes / 2, CAPTURE_PHASE_MAX_BYTES)
            runCatching { source.freezeWindow(from, limit) }.getOrElse {
                bundle.note("$phase/capture", "ERROR", "freezeWindow:${it.javaClass.simpleName}:${it.message ?: ""}")
                emptyList()
            }
        }
        if (packets == null) bundle.note("$phase/capture", "UNAVAILABLE", "no_capture_backend")
        else if (window != null) {
            if (window.isEmpty()) bundle.note("$phase/capture", "EMPTY", packets.status())
            window.forEach { extract ->
                val relative = "$phase/capture/${extract.name}"
                try {
                    val copied = runCatching { extract.open().use { bundle.copyStream(relative, it, extract.status) } }
                        .getOrElse { bundle.note(relative, "READ_ERROR", "${it.javaClass.simpleName}:${it.message ?: ""}"); "READ_ERROR" }
                    val last = extract.lastMicros
                    if ((copied == "OK" || copied.startsWith("OK_NOT_SYNCED")) && last != null) {
                        incident.captureCoveredUntilMicros = maxOf(incident.captureCoveredUntilMicros, last + 1)
                    } else if (extract.name == "capture-window.pcap") {
                        bundle.note(relative, "WINDOW_GAP", "not_saved copy=$copied last=${last ?: "NONE"}; coverage not advanced")
                    }
                    if (extract.status.contains("GAP:")) bundle.note(relative, "WINDOW_GAP", extract.status.substringAfter("GAP:").take(200))
                } finally {
                    runCatching { extract.close() }
                }
            }
        } else {
            val frozen = runCatching { packets.freeze() }
            frozen.exceptionOrNull()?.let { bundle.note("$phase/capture", "ERROR", "freeze:${it.javaClass.simpleName}:${it.message ?: ""}") }
            val files = frozen.getOrNull().orEmpty()
            if (frozen.isSuccess && files.isEmpty()) bundle.note("$phase/capture", "EMPTY", packets.status())
            files.forEach { bundle.copyRaw("$phase/capture/${it.name}", it) }
        }

        bundle.writeText("$phase/capabilities.json", capabilities().put("capture", capture?.status() ?: "UNAVAILABLE")
            .put("privileged", privileged?.status() ?: "UNAVAILABLE")
            .put("stackCapturesLive", ThreadSnapshot.liveCaptures)
            .put("stackCaptureMaxLive", ThreadSnapshot.MAX_LIVE_CAPTURES).toString(2))
    }

    private fun metadata(incident: OpenIncident): JSONObject = JSONObject()
        .put("schema", 1)
        .put("firstTrigger", incident.firstTrigger.kind.name)
        .put("openedMonotonicNs", incident.openedNs)
        .put("openedWallMs", incident.openedWallMs)
        .put("closedMonotonicNs", monotonic())
        .put("closedWallMs", wall())
        .put("triggers", incident.triggers)
        .put("annotations", JSONArray(incident.annotations.toList()))
        .put("droppedSignals", dropped.get())
        .put("committedBefore", committedCount)
        .put("incompleteBefore", incompleteCount)
        .put("blackBox", blackBox.status)
        .put("blackBoxDroppedLines", blackBox.droppedLines)
        .put("emergencyLog", emergency.status)
        .put("storeLimitBytes", store.limitBytes)
        .put("storeFreeReserveBytes", store.freeReserveBytes)
        .put("storeConfig", store.configNote)
        .put("storeChargedBytes", store.chargedBytes())
        .put("clock", JSONObject().put("monotonicNs", monotonic()).put("wallMs", wall()))

    private fun triggerJson(trigger: ForensicTrigger, signal: Signal) = JSONObject()
        .put("kind", trigger.kind.name).put("monotonicNs", trigger.atNs).put("wallMs", signal.wallMs)
        .put("session", trigger.session).put("detail", trigger.detail)

    private fun raisePriority(incident: OpenIncident, trigger: ForensicTrigger) {
        val priority = when (trigger.kind) {
            TriggerKind.SESSION_END -> IncidentPriority.DISCONNECT
            TriggerKind.RECONNECT_NO_ACCEPT, TriggerKind.RECONNECT_SETUP_STALL -> IncidentPriority.RECONNECT_FAILURE
            else -> IncidentPriority.RECOVERED_EARLY
        }
        if (priority > incident.priority) incident.priority = priority
    }

    private fun incidentsInLastDay(nowWallMs: Long): Int {
        val names = store.incidents.list().orEmpty()
        return names.count { name ->
            val match = Regex("^incident-([0-9]{13})-").find(name) ?: return@count false
            nowWallMs - match.groupValues[1].toLong() < TimeUnit.DAYS.toMillis(1)
        }
    }

    /** Bounded history that knows what it evicted, so a window can be reported as complete or gapped. */
    private class TimedHistory(private val limit: Int) {
        private val times = ArrayDeque<Long>()
        private val entries = ArrayDeque<String>()
        var evicted = 0L; private set
        private var newestEvictedNs = Long.MIN_VALUE

        fun add(timeNs: Long, line: String) {
            times.addLast(timeNs); entries.addLast(line)
            while (entries.size > limit) {
                newestEvictedNs = maxOf(newestEvictedNs, times.removeFirst())
                entries.removeFirst()
                evicted++
            }
        }

        fun lines(): List<String> = entries.toList()

        /** Nothing at or after [sinceNs] was evicted. */
        fun covers(sinceNs: Long): Boolean = evicted == 0L || newestEvictedNs < sinceNs

        fun coverage(sinceNs: Long): String = "# window_since_ns=$sinceNs covered=${covers(sinceNs)} evicted=$evicted " +
            "oldest_retained_ns=${times.firstOrNull() ?: "NONE"} newest_evicted_ns=${if (evicted == 0L) "NONE" else newestEvictedNs}"
    }

    private fun myPid(): Int = try {
        android.os.Process.myPid()
    } catch (_: Throwable) {
        -1
    }
}

private val STAGE = Regex("stage=(?:CarPlayStatus\\$)?([A-Za-z]+)")

/** Caps given to the root helper; it must not write more bytes/files than these. */
const val HELPER_MAX_BYTES = 4L * 1024 * 1024
/** Recent queued signals kept for the incident's signals.csv. */
const val SIGNAL_HISTORY = 2000
/** Upper bound of header-only pcap exported per freeze phase (also at most half the bundle's remainder). */
const val CAPTURE_PHASE_MAX_BYTES = 12L * 1024 * 1024
const val HELPER_MAX_FILES = 32

/**
 * `ProcessBuilder` with ONE monotonic deadline covering stdout reading and process exit, plus a
 * bounded cleanup ([CLEANUP_BUDGET_MS]) after it. API 18 has no `waitFor(timeout)`, so exit is polled
 * with `exitValue()`; `waitFor()` is never called. Output is buffered up to [LIMIT_BYTES]; a reader
 * error is reported in the status instead of being mistaken for success.
 */
object ProcessCommandRunner : CommandRunner {
    private const val LIMIT_BYTES = 4 * 1024 * 1024
    const val CLEANUP_BUDGET_MS = 500L
    private const val POLL_MS = 10L

    override fun run(command: List<String>, timeoutMillis: Long): CommandResult {
        val deadline = System.nanoTime() + timeoutMillis.coerceAtLeast(1) * 1_000_000L
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (error: java.io.IOException) {
            return CommandResult("MISSING:${error.javaClass.simpleName}", null)
        } catch (error: SecurityException) {
            return CommandResult("DENIED:security", null)
        }
        val buffer = java.io.ByteArrayOutputStream()
        val readerError = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val reader = Thread {
            try {
                process.inputStream.use { input ->
                    val chunk = ByteArray(16 * 1024)
                    while (true) {
                        val count = input.read(chunk)
                        if (count < 0) break
                        synchronized(buffer) {
                            val room = LIMIT_BYTES - buffer.size()
                            if (room > 0) buffer.write(chunk, 0, minOf(count, room))
                        }
                    }
                }
            } catch (error: Throwable) {
                readerError.set(error.javaClass.simpleName)
            }
        }.apply { isDaemon = true; start() }

        var exit: Int? = null
        while (System.nanoTime() < deadline) {
            if (exit == null) exit = exitCodeOrNull(process)
            if (exit != null && !reader.isAlive) break
            sleepQuietly(POLL_MS)
        }
        val completed = exit != null && !reader.isAlive
        if (!completed) {
            runCatching { process.destroy() }
            runCatching { process.inputStream.close() }
            val cleanupDeadline = System.nanoTime() + CLEANUP_BUDGET_MS * 1_000_000L
            while (System.nanoTime() < cleanupDeadline && (exitCodeOrNull(process) == null || reader.isAlive)) sleepQuietly(POLL_MS)
        }
        val bytes = synchronized(buffer) { buffer.toByteArray() }
        val status = when {
            !completed -> "TIMEOUT:partial_bytes=${bytes.size}" +
                (if (exitCodeOrNull(process) == null) ":child_not_confirmed_exited" else "") +
                (if (reader.isAlive) ":reader_abandoned" else "")
            readerError.get() != null -> "READ_ERROR:${readerError.get()}"
            bytes.size >= LIMIT_BYTES -> "TRUNCATED_LIMIT"
            exit != 0 -> "EXIT_$exit"
            else -> "OK"
        }
        return CommandResult(status, bytes.inputStream())
    }

    private fun exitCodeOrNull(process: Process): Int? = try {
        process.exitValue()
    } catch (_: IllegalThreadStateException) {
        null
    }

    private fun sleepQuietly(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}

/** Persisted before an external helper starts; read by a later app process (same file format both ways). */
class HelperClaim(val boot: String?, val deadlineElapsedMs: Long, val maxBytes: Long, val maxFiles: Int) {
    fun text(): String = "boot=${boot ?: "UNKNOWN"}\ndeadline_elapsed_ms=$deadlineElapsedMs\nmax_bytes=$maxBytes\nmax_files=$maxFiles\n"

    companion object {
        fun read(file: File): HelperClaim? = runCatching {
            if (!file.isFile || FileSafety.isSymlink(file) || file.length() > 1024) return null
            val fields = file.readLines().mapNotNull { line -> line.indexOf('=').takeIf { it > 0 }?.let { line.substring(0, it) to line.substring(it + 1) } }.toMap()
            HelperClaim(fields["boot"]?.takeIf { it != "UNKNOWN" }, fields.getValue("deadline_elapsed_ms").toLong(),
                fields.getValue("max_bytes").toLong(), fields.getValue("max_files").toInt())
        }.getOrNull()
    }
}

/** Upper bounds shared with the shared-module helper protocol (GeelyForensicsPolicy). */
object GeelyHelperLimits {
    /** The helper's deadline window is clamped to at most 10 s (GeelyForensicsPolicy.MAX_WINDOW_MS). */
    const val WINDOW_CEILING_MS = 10_000L
}
