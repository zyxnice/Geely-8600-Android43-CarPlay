package com.shilapi.xcertplay.forensics

import android.content.Context
import android.os.StatFs
import android.util.Log
import com.shilapi.xcertplay.SessionLogFile
import com.shilapi.xcertplay.compat.RuntimeDiagnostics
import com.shilapi.xcertplay.airplay.AudioCaptureOutput
import com.shilapi.xcertplay.airplay.AudioCaptureOutputProvider
import android.os.Environment
import android.os.Looper
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.io.File
import java.util.concurrent.locks.LockSupport
import org.json.JSONObject

/** Supplies optional root-only backends (S6/S7); absent backends are reported, not faked. */
interface PrivilegedBackends {
    fun privileged(context: Context, store: ForensicsStore): PrivilegedEvidence?
    fun capture(context: Context, store: ForensicsStore): ManagedCapture?
    /** Liveness of an external writer by its token, without opening anything (a /proc read). null = unknown. */
    fun writerAlive(token: String): Boolean? = null
    /**
     * Called FIRST at setup, before any allocation: adopt leftovers of earlier processes (e.g. capture runs whose
     * writer may still run) as store debts. Returns log lines.
     */
    fun restoreDebts(context: Context, store: ForensicsStore): List<String> = emptyList()

    object None : PrivilegedBackends {
        override fun privileged(context: Context, store: ForensicsStore): PrivilegedEvidence? = null
        override fun capture(context: Context, store: ForensicsStore): ManagedCapture? = null
    }
}

/**
 * A packet capture whose lease is renewed by the runtime's dedicated [CaptureHeartbeat] thread (not
 * the incident worker), so a long freeze (stack/logcat/helper/copies) cannot starve the lease and end
 * the capture inside the fault window.
 */
interface ManagedCapture : PacketCapture {
    fun start()
    fun heartbeat()
    fun stop()
}

/**
 * Process-wide forensics runtime: one store, one hub installation, one watchdog, one worker thread.
 *
 * Generation ownership: at most ONE generation owns the store root and the hub at any time, from
 * the start of its setup until its worker has finished the final commit and teardown. [stop] never
 * waits: it marks the generation as stopping. A [start] while a generation is still stopping is
 * recorded as a single pending start, launched by the exiting worker itself after teardown, so a new
 * generation can never recover the old one's active `.tmp` bundle as a crash leftover, and an old
 * setup can never install its hub over a newer one (setup checks cancellation before each side
 * effect and installs the hub under the owner lock only while still running).
 * Everything is disabled when [RuntimeDiagnostics.enabled] is false (quiet builds).
 */
class ForensicsRuntime private constructor(
    private val appContext: Context,
    private val backends: PrivilegedBackends,
    val generation: Int,
) {
    @Volatile private var running = true
    @Volatile private var worker: Thread? = null
    @Volatile var startupStatus: String = "STARTING"; private set
    @Volatile var exited = false; private set
    private var installation: ForensicsHub.Installation? = null
    private var watchdog: ControlProgressWatchdog? = null
    private var recorder: IncidentRecorder? = null
    private var capture: ManagedCapture? = null
    private var blackBox: BlackBox? = null
    private var heartbeat: CaptureHeartbeat? = null
    private var capabilityReport = JSONObject()
    @Volatile private var externalOutputs: ExternalDiagnosticOutputs? = null
    private val diskRequests = ArrayBlockingQueue<() -> Unit>(32)
    @Volatile private var budgetState = "NOT_READY"
    @Volatile private var waitingForStorage = false
    @Volatile private var setupFailed = false
    @Volatile private var budgetSampleNs = 0L
    @Volatile private var budgetSampleWanted = false

    /** A generation-bound provider; a late setup can never borrow a newer generation's Store. */
    fun audioCaptureProvider(): AudioCaptureOutputProvider = AudioCaptureOutputProvider { directory, type, audioType, bytes, ready ->
        val request: () -> Unit = {
            var opened: AudioCaptureOutput? = null
            var delivered = false
            try {
                if (!running || startupStatus != "RUNNING") throw IOException("diagnostic_generation_not_ready:$startupStatus")
                opened = (externalOutputs ?: throw IOException("diagnostic_provider_unavailable")).openAudio(directory,type,audioType,bytes)
                if (!running) { opened.stream.close(); opened = null }
                delivered = true
                ready(opened)
            } catch (error: Throwable) {
                // Callback/header failures still close the registered writer, or leave visible debt.
                runCatching { opened?.stream?.close() }
                Log.w(TAG, "audio diagnostic refused generation=$generation reason=${error.message}")
                if (!delivered) runCatching { ready(null) }
            }
            // Reserve/floor checks already scan actual usage. The status text is sampled only when it is
            // asked for; do not add another full history scan for every optional audio setup.
        }
        if (!enqueueDiskRequest(request)) {
            Log.w(TAG, "audio diagnostic skipped generation=$generation reason=not_ready_stopping_or_queue_full")
            runCatching { ready(null) }
        } else worker?.let(LockSupport::unpark)
    }

    internal fun openReport(name: String, bytes: Long): AudioCaptureOutput = diskOutput { it.openReport(name, bytes) }

    /** No scans or close IO on UI. Timed-out requests remain owned and are closed on the disk worker. */
    private fun diskOutput(open: (ExternalDiagnosticOutputs) -> AudioCaptureOutput): AudioCaptureOutput {
        if (Looper.myLooper() == Looper.getMainLooper()) throw IOException("diagnostic_admission_requires_background_thread")
        if (!running || startupStatus != "RUNNING") throw DiagnosticSaveException(notReadyFailure(), "diagnostic_generation_not_ready:$startupStatus")
        val gate = Any()
        val done = CountDownLatch(1)
        var abandoned = false
        var result: AudioCaptureOutput? = null
        var failure: Throwable? = null
        val request: () -> Unit = {
            var opened: AudioCaptureOutput? = null
            try {
                if (!running || startupStatus != "RUNNING") throw DiagnosticSaveException(DiagnosticSaveFailure.TRY_LATER, "diagnostic_generation_stopping")
                synchronized(gate) { if (abandoned) throw DiagnosticSaveException(DiagnosticSaveFailure.BUSY, "diagnostic_request_expired") }
                opened = open(externalOutputs ?: throw DiagnosticSaveException(DiagnosticSaveFailure.TRY_LATER, "diagnostic_provider_unavailable"))
                val discard = synchronized(gate) { if (abandoned) true else { result = opened; false } }
                if (discard) opened.stream.close()
            } catch (error: Throwable) { synchronized(gate) { failure = error } }
            finally { refreshBudgetState(); done.countDown() }
        }
        if (!enqueueDiskRequest(request))
            throw DiagnosticSaveException(if (running) DiagnosticSaveFailure.BUSY else DiagnosticSaveFailure.TRY_LATER, "diagnostic_request_queue_full_or_stopping")
        worker?.let(LockSupport::unpark)
        try { done.await(2, TimeUnit.SECONDS) }
        catch (error: InterruptedException) {
            val delivered = synchronized(gate) { abandoned = true; result }
            // This caller is guaranteed to be a background report thread. Necessary close cannot
            // be submitted to the bounded business queue: it may already be full. If delivery has
            // not happened, the worker observes abandoned and closes its output instead.
            val failure = DiagnosticSaveException(DiagnosticSaveFailure.BUSY, "diagnostic_admission_interrupted", error)
            try { delivered?.stream?.close() }
            catch (closeError: Throwable) { Log.w(TAG, "interrupted report close unconfirmed; adapter retains debt generation=$generation", closeError) }
            finally { Thread.currentThread().interrupt() }
            throw failure
        }
        synchronized(gate) {
            result?.let { return it }
            abandoned = true
            // No answer within the wait: the one disk worker is occupied with other work (which, is not known).
            val kind = if (failure == null) DiagnosticSaveFailure.BUSY else DiagnosticSaveException.failureOf(failure)
            throw DiagnosticSaveException(kind, "diagnostic_admission_refused:${failure?.message ?: "worker_timeout"}", failure)
        }
    }

    /** This generation's own view of why it cannot admit a report yet. */
    private fun notReadyFailure(): DiagnosticSaveFailure = when {
        waitingForStorage -> DiagnosticSaveFailure.STORAGE_NOT_READY
        setupFailed -> DiagnosticSaveFailure.NOT_RUNNING
        else -> DiagnosticSaveFailure.TRY_LATER // still starting, or stopping
    }

    /** Memory-only queue gate pairs with worker exit so accepted callbacks cannot be stranded after drain. */
    private fun enqueueDiskRequest(request: () -> Unit): Boolean = synchronized(diskRequests) {
        running && startupStatus == "RUNNING" && diskRequests.offer(request)
    }

    private fun drainDiskRequests() { repeat(32) { (diskRequests.poll() ?: return).invoke() } }

    /**
     * The status TEXT of the budget (capability report only). It walks the forensics root and every producer
     * directory, so it runs on the worker and only on demand: once at start, after a report admission, and
     * when [capabilities] is read with a sample older than [BUDGET_SAMPLE_MIN_AGE_NANOS]. No timer.
     * Admission never reads it: every reserve and floor check scans for itself.
     */
    private fun refreshBudgetState() {
        val store = storeRef ?: return
        budgetSampleNs = System.nanoTime()
        budgetState = try {
            val charged = store.chargedBytes()
            "${if (charged > store.limitBytes) "EXISTING_OVER_LIMIT_NEW_GROWTH_BLOCKED" else "KNOWN_PATHS_BUDGETED"}:charged=$charged limit=${store.limitBytes} overLimit=${(charged-store.limitBytes).coerceAtLeast(0)} lastRefusal=${store.lastRefusal} producers=${store.producerReport()}"
        } catch (error: Exception) { "SCAN_UNKNOWN_NEW_GROWTH_BLOCKED:${error.message}" }
    }

    /** Memory-only front half, published synchronously at launch (see [prepareMemory]). */
    private val front = ForensicsFront()
    @Volatile private var frontDiscarded = false

    internal val installationForTest: ForensicsHub.Installation? get() = installation
    internal val recorderForTest: IncidentRecorder? get() = recorder
    @Volatile private var storeRef: ForensicsStore? = null
    internal val storeForTest: ForensicsStore? get() = storeRef

    private class Cancelled : RuntimeException("generation stopped during setup")

    /**
     * Synchronous, memory-only, under the owner lock: ring + deferred sink + hub installation + watchdog.
     * From this moment every control session gets a probe, whatever the store/backend setup still does.
     */
    private fun prepareMemory() {
        front.wakeup = { worker?.let(LockSupport::unpark) }
        val hub = ForensicsHub.install(front)
        installation = hub
        watchdog = ControlProgressWatchdog(probes = hub::openProbes, sink = front::onTrigger).also { it.start() }
    }

    /** A queued generation that will never run: remove its front (hub, watchdog) and count what it held. */
    private fun discardFront() {
        installation?.let { ForensicsHub.uninstall(it) }
        installation = null
        watchdog?.stop()
        val lost = front.discard()
        frontDiscarded = true
        startupStatus = "DISCARDED_BEFORE_SETUP;early_signals_dropped=$lost"
        exited = true
    }

    private fun launch() {
        val thread = Thread({ run() }, "diplay-forensics-$generation")
        thread.isDaemon = true
        thread.priority = Thread.MIN_PRIORITY
        worker = thread
        thread.start()
    }

    private fun checkRunning() {
        if (!running) throw Cancelled()
    }

    private fun run() {
        try {
            try {
                setUp()
            } catch (error: Throwable) {
                startupStatus = if (error is Cancelled) "CANCELLED_DURING_SETUP"
                else "FAILED:${error.javaClass.simpleName}:${error.message ?: ""}"
                waitingForStorage = false
                if (error !is Cancelled) { setupFailed = true; Log.w(TAG, "forensics runtime unavailable: $startupStatus") }
                return
            }
            val self = Thread.currentThread()
            val consumer = recorder!!
            while (running && worker === self) {
                try {
                    // Buffered fault facts take priority over optional output admissions/status scans.
                    front.drainTo(consumer::record, 4096)
                    drainDiskRequests()
                    externalOutputs?.releaseClosed() // closes on media threads leave the Store release to this thread
                    if (budgetSampleWanted) {
                        budgetSampleWanted = false
                        refreshBudgetState()
                    }
                    recorder?.tick()
                } catch (error: Throwable) {
                    Log.w(TAG, "forensics tick failed: ${error.javaClass.simpleName}")
                }
                LockSupport.parkNanos(this, TICK_NANOS)
            }
            // A stop can land before the tick that would have returned the promises of captures that are
            // already closed and confirmed. Return those now, so the last facts are not refused for space
            // that only finished files still held. Open or unconfirmed writers keep theirs (see revokeAll).
            runCatching { externalOutputs?.releaseClosed() }
            runCatching { front.drainTo(consumer::record) }
            runCatching { recorder?.shutdown("runtime_stopped") }
        } finally {
            synchronized(diskRequests) { running = false }
            externalOutputs?.stopAdmissions()
            tearDown()
            drainDiskRequests() // stopped requests are refused, not orphaned
            if (externalOutputs?.revokeAll() != false) {
                exited = true
                onGenerationExited(this)
            } else {
                running = false
                startupStatus = "STOPPING_EXTERNAL_CLOSE_UNCONFIRMED"
                // Keep active owner and reservations; no next generation may recover/borrow this root.
            }
        }
    }

    private fun setUp() {
        checkRunning()
        val filesDir = appContext.filesDir
        val root = File(filesDir, "forensics")
        val budget = ForensicsBudget.load(File(root, "config.properties"))
        val freeSpace = StatFsFreeSpace(filesDir)
        val logs = File(filesDir, "logs")
        val storage = awaitKnownStorage(filesDir, root, budget, freeSpace)
        val store = storage.store
        val external = storage.external
        store.initialize()
        storeRef = store
        checkRunning()
        val recovery = store.recoverAfterRestart()
        // Existing obligations FIRST (before the emergency log, black box, capture or any incident allocates):
        // unconfirmed helper/capture writers of an earlier app process become store debts, so every later
        // reservation of any category fails closed while they are outstanding.
        val reader = ProcNetReader()
        var privilegedRef: PrivilegedEvidence? = null
        val debts = HelperDebts(store, {
            privilegedRef ?: object : PrivilegedEvidence {
                override fun status() = "RESTORE_ONLY"
                override fun snapshot(outputDirectory: File, pid: Int, tids: List<Int>, maxBytes: Long, deadlineMillis: Long) = "UNAVAILABLE"
                override fun writerAlive(token: String) = backends.writerAlive(token)
            }
        }, { reader.bootId().value }, { android.os.SystemClock.elapsedRealtime() }, System::nanoTime)
        val debtLog = debts.restore() + runCatching { backends.restoreDebts(appContext, store) }.getOrElse { listOf("CAPTURE_DEBT_RESTORE_FAILED ${it.javaClass.simpleName}") }
        checkRunning()
        val emergency = EmergencyLog(store).also { it.initialize() }
        recovery.forEach { emergency.write(System.currentTimeMillis(), "STARTUP_RECOVERY $it") }
        debtLog.forEach { emergency.write(System.currentTimeMillis(), it) }
        checkRunning()
        val box = BlackBox(store).also { it.start() }
        blackBox = box
        val legacy = SessionLogFile.REPORT_NAMES.map { File(logs, it) } + File(logs, "wifi-disconnects.jsonl")
        val privileged = runCatching { backends.privileged(appContext, store) }.getOrNull()
        privilegedRef = privileged
        checkRunning()
        capture = runCatching { backends.capture(appContext, store) }.getOrNull()
        checkRunning()

        var createdWatchdog: ControlProgressWatchdog? = null
        lateinit var created: IncidentRecorder
        created = IncidentRecorder(
            store = store,
            emergency = emergency,
            blackBox = box,
            installationProvider = { installation },
            sampler = ControlTcpSampler(reader),
            legacyLogs = legacy,
            privileged = privileged,
            capture = capture,
            capabilities = { JSONObject(capabilityReport.toString()).put("watchdogRunning", createdWatchdog?.running == true)
                .put("droppedSignals", created.droppedSignals).put("generation", generation)
                .put("withheldHelperOutputs", created.withheldCount)
                .put("captureHeartbeat", heartbeat?.describe() ?: "NOT_RUNNING") },
            onJoinWindow = { waiting -> createdWatchdog?.let { if (waiting) it.noteWaitingForWifiJoin() else it.noteJoinWindowClosed() } },
            helperDebts = debts,
        )
        created.wakeup = { worker?.let(LockSupport::unpark) }
        recorder = created
        createdWatchdog = watchdog
        checkRunning()
        // Everything buffered since launch (sessions opened, triggers, events) reaches the recorder in order.
        // From now on the worker loop drains the front into the recorder (facts keep their original times).
        val captureStart = capture?.let { runCatching { it.start() }.exceptionOrNull() }
        if (capture != null && captureStart == null) heartbeat = CaptureHeartbeat(capture!!, generation).also { it.start() }

        capabilityReport = JSONObject()
            .put("acceptance", "host-tested only; on-car capability, performance and business acceptance not executed")
            .put("generation", generation)
            .put("storeLimitBytes", store.limitBytes)
            .put("storeFreeReserveBytes", store.freeReserveBytes)
            .put("storeConfig", budget.configNote)
            .put("storeBlockBytes", store.blockBytes)
            .put("storageWait", storage.waited)
            .put("legacyProducers", store.describe(store::producerReport))
            .put("restoredDebts", debtLog.joinToString(";"))
            .put("overLimitBytesAtStart", store.describe(store::overLimitBytes))
            .put("hardCapGuarantee", "API18_KNOWN_PATHS_ADMISSION_BUDGET;historical_excess_retained;MediaStore_SAF_outside_guarantee")
            .put("programAreaBytes", "${FileSafety.sizeOf(GeelyForensicsBackends.privateDirectory(filesDir), blockBytes = store.blockBytes)} (code; outside the diagnostic cap, floor-checked)")
            .put("recovery", recovery.joinToString(";"))
            .put("emergencyLog", emergency.status)
            .put("blackBox", box.status)
            .put("procNetTcp", reader.tcpRows().let { "${it.status}:${it.detail}" })
            .put("procNetCounters", reader.counters().let { "${it.status}:${it.detail}" })
            .put("bootId", reader.bootId().let { it.value ?: "${it.status}:${it.detail}" })
            .put("tcpInfoLibrary", TcpInfoNative.load().let { "${it.status}:${it.detail}" })
            .put("privileged", privileged?.status() ?: "UNAVAILABLE:no_backend")
            .put("earlySignalsPending", front.pending)
            .put("capture", when {
                capture == null -> "UNAVAILABLE:no_backend"
                captureStart != null -> "START_FAILED:${captureStart.javaClass.simpleName}"
                else -> capture!!.status()
            })
        externalOutputs = ExternalDiagnosticOutputs(store,
            listOf(File(filesDir, LegacyProducers.AUDIO_CAPTURE_DIRECTORY), File(external, LegacyProducers.AUDIO_CAPTURE_DIRECTORY)),
            storage.reportRoot, { target -> StatFsFreeSpace(target, strictBlock = true) },
            { target -> target.canWrite() && (target.absolutePath.startsWith(filesDir.absolutePath + File.separator) || target == filesDir || Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED) })
        refreshBudgetState()
        startupStatus = "RUNNING"
    }

    /** Budget inputs of one generation, fixed only after every producer scan of them succeeded. */
    private class KnownStorage(val store: ForensicsStore, val external: File, val reportRoot: File, val waited: String)

    /**
     * Nothing on disk starts before the external history is KNOWN. Until the shared volume is mounted and
     * every producer scans strictly, this generation keeps only its memory front (hub, watchdog, bounded
     * facts) and reports WAITING_STORAGE: no Store directory, debt restore, emergency log, black box,
     * helper, capture or heartbeat exists yet, so a retry has nothing of its own to tear down and the one
     * Store that is ever initialized is the one returned here. Unknown history is never charged as zero and
     * never bypassed by an internal-only budget; it only delays this generation's disk side.
     */
    private fun awaitKnownStorage(filesDir: File, root: File, budget: ForensicsBudget, freeSpace: FreeSpace): KnownStorage {
        val frameTrace = runCatching {
            com.shilapi.xcertplay.compat.RuntimeDiagnostics.enabled() &&
                com.shilapi.xcertplay.compat.GeelyMediaPerformance.load(appContext).stage == "B"
        }.getOrDefault(true) // unknown -> assume the producer may run (charge its bound)
        val startedNs = System.nanoTime()
        var delayNs = STORAGE_RETRY_MIN_NANOS
        var attempts = 0
        var lastReason = ""
        while (true) {
            checkRunning()
            attempts++
            try {
                // Early in boot the mount service may not answer at all; that is "not known yet", not a failure.
                val state = runCatching { Environment.getExternalStorageState() }.getOrNull()
                if (!LegacyProducers.scannable(state)) throw IOException("SCAN_UNKNOWN:storage_state:$state")
                // Only the root the platform itself reports is resolved (its own alias, e.g. /sdcard to the
                // mount point). Every link below that root is still refused by the scans and by admission.
                val reportRoot = Environment.getExternalStorageDirectory().canonicalFile
                // Capture and trace history live under the app directory of that volume. When the platform
                // cannot name it (null or a failing call) that history is unknown, not empty: wait as for
                // the root. The path is never guessed, and writers use this same platform answer.
                val external = try {
                    appContext.getExternalFilesDir(null)
                } catch (error: Exception) {
                    throw IOException("SCAN_UNKNOWN:external_files_dir:${error.javaClass.simpleName}")
                } ?: throw IOException("SCAN_UNKNOWN:external_files_dir:unavailable")
                // Existing diagnostic producers (files/logs, frame-trace, audio-captures, reports) are charged
                // at max(actual, normal bound) and never written or deleted here. The helper's program files
                // (dex, VM cache, leases) are code, outside the diagnostic cap, but checked against the floor.
                // A candidate Store is memory only until initialize(); a refused candidate leaves no trace.
                val store = ForensicsStore(root, budget, freeSpace, producers = LegacyProducers.of(filesDir, external, frameTrace, reportRoot,
                    reportRootState = { runCatching { Environment.getExternalStorageState() }.getOrNull() },
                    blockSizeForPath = { path ->
                        StatFsFreeSpace(if (path.exists()) path else path.parentFile ?: path, strictBlock = true).blockSize()
                    }))
                store.producerPromiseBytes() // the same strict scan every later reserve repeats
                val waitedMs = (System.nanoTime() - startedNs) / 1_000_000L
                if (attempts > 1) Log.i(TAG, "forensics storage known generation=$generation attempts=$attempts waitedMs=$waitedMs")
                waitingForStorage = false
                return KnownStorage(store, external, reportRoot,
                    "attempts=$attempts waitedMs=$waitedMs" + if (lastReason.isEmpty()) "" else " lastUnknown=$lastReason")
            } catch (error: IOException) {
                val reason = error.message ?: error.javaClass.simpleName
                if (reason != lastReason) Log.w(TAG, "forensics waiting for storage generation=$generation reason=$reason")
                lastReason = reason
                waitingForStorage = true
                startupStatus = "WAITING_STORAGE:$reason"
            }
            // Facts and stop() unpark this worker; neither may turn into an immediate rescan.
            val untilNs = System.nanoTime() + delayNs
            while (running) {
                val leftNs = untilNs - System.nanoTime()
                if (leftNs <= 0) break
                LockSupport.parkNanos(this, leftNs)
            }
            delayNs = minOf(delayNs * 2, STORAGE_RETRY_MAX_NANOS)
        }
    }

    private fun tearDown() {
        heartbeat?.stop()
        heartbeat = null
        installation?.let { ForensicsHub.uninstall(it) }
        installation = null
        val lost = front.discard()
        frontDiscarded = true
        if (recorder == null && lost > 0) startupStatus += ";early_signals_dropped=$lost"
        watchdog?.stop()
        runCatching { capture?.stop() }
        runCatching { blackBox?.stop() }
    }

    /** Snapshot of capability states for diagnostics export (worker-written, read anywhere). */
    fun capabilities(): JSONObject = JSONObject(capabilityReport.toString()).put("startup", startupStatus)
        .also {
            // Reading the status asks the worker for a fresh sample (never scans on the caller's thread);
            // this call returns the last one together with its age.
            if (storeRef != null && System.nanoTime() - budgetSampleNs >= BUDGET_SAMPLE_MIN_AGE_NANOS && !budgetSampleWanted) {
                budgetSampleWanted = true
                worker?.let(LockSupport::unpark)
            }
        }
        .put("budgetState", budgetState)
        .put("budgetSampleAgeMs", if (budgetSampleNs == 0L) -1L else (System.nanoTime() - budgetSampleNs) / 1_000_000L)
        .put("hardCapGuarantee", "API18_KNOWN_PATHS_CONTROLLED_NEW_GROWTH:$budgetState;MediaStore_SAF_outside_guarantee")
        .put("externalOutputs", externalOutputs?.describe() ?: "UNAVAILABLE")
        .put("earlySignalsPending", front.pending)
        .put("earlySignalsReplayed", front.drained)
        .put("earlySignalsDropped", front.dropped)
        .put("earlySignalsMaxDelayMs", front.maxReplayDelayMs)
        // Diagnostic read of a worker-owned count (an int field; a stale value is acceptable here).
        .put("withheldHelperOutputs", recorder?.withheldCount ?: 0)

    companion object {
        private const val TAG = "DiPlayForensics"
        private const val TICK_NANOS = 250_000_000L
        private const val BUDGET_SAMPLE_MIN_AGE_NANOS = 1_000_000_000L
        private const val STORAGE_RETRY_MIN_NANOS = 1_000_000_000L
        private const val STORAGE_RETRY_MAX_NANOS = 15_000_000_000L
        private val OWNER_LOCK = Any()
        private var active: ForensicsRuntime? = null
        private var pending: ForensicsRuntime? = null
        private var generations = 0

        /**
         * Starts the runtime once per process. Returns the running generation, or null when
         * diagnostics are compiled out or when a stopping generation still owns the store (the start
         * is then queued and launched by that generation's worker after its teardown).
         */
        @JvmStatic
        fun start(context: Context, backends: PrivilegedBackends = PrivilegedBackends.None): ForensicsRuntime? {
            if (!RuntimeDiagnostics.enabled()) return null
            synchronized(OWNER_LOCK) {
                val current = active
                if (current != null && current.running) return current
                if (current != null) {
                    // A is still finishing its store. B's memory front is published NOW (hub + watchdog), so a
                    // session accepted meanwhile belongs to B from its first read; B's disk worker starts after A
                    // exits. A's already-open probes keep routing their closes to A.
                    pending?.let { return it }
                    val queued = ForensicsRuntime(context.applicationContext, backends, ++generations)
                    queued.startupStatus = "QUEUED_FRONT_READY"
                    queued.prepareMemory()
                    pending = queued
                    return queued
                }
                return launchLocked(context.applicationContext, backends)
            }
        }

        /** Signals the current generation to commit and exit, and drops any pending start; never blocks. */
        @JvmStatic
        fun stop() {
            val stopping = synchronized(OWNER_LOCK) {
                pending?.let { it.running = false; it.discardFront() }
                pending = null
                active?.also { it.running = false; it.externalOutputs?.stopAdmissions() }
            } ?: return
            stopping.worker?.let(LockSupport::unpark)
        }

        /** The running generation, or null while none runs (including while one is stopping). */
        @JvmStatic
        fun current(): ForensicsRuntime? = synchronized(OWNER_LOCK) { active?.takeIf { it.running } }

        /** True while a generation (running or stopping) still owns the store root. */
        @JvmStatic
        fun ownerPresent(): Boolean = synchronized(OWNER_LOCK) { active != null }

        private fun launchLocked(context: Context, backends: PrivilegedBackends): ForensicsRuntime {
            val runtime = ForensicsRuntime(context, backends, ++generations)
            active = runtime
            runtime.prepareMemory()
            runtime.launch()
            return runtime
        }

        private fun onGenerationExited(runtime: ForensicsRuntime) {
            synchronized(OWNER_LOCK) {
                if (active !== runtime) return
                active = null
                val next = pending ?: return
                pending = null
                active = next
                next.startupStatus = "STARTING"
                next.launch() // its front (hub, watchdog, queued facts) has been live since start()
            }
        }
    }
}

/**
 * One daemon thread per runtime generation renewing the capture lease every [periodMillis],
 * independent of the incident worker. Stopping interrupts it and never waits. Failures are counted
 * and the last success time is reported, so a starved/failed lease is visible in incident metadata.
 */
class CaptureHeartbeat(private val capture: ManagedCapture, generation: Int, private val periodMillis: Long = 1_000L) {
    @Volatile private var thread: Thread? = null
    @Volatile var beats: Long = 0; private set
    @Volatile var failures: Long = 0; private set
    @Volatile var lastSuccessNs: Long = 0; private set
    @Volatile var lastFailure: String = ""; private set
    private val name = "diplay-forensics-heartbeat-$generation"

    fun start() {
        val created = Thread({ loop() }, name)
        created.isDaemon = true
        thread = created
        created.start()
    }

    fun stop() {
        val running = thread ?: return
        thread = null
        running.interrupt()
    }

    fun describe(): String =
        "beats=$beats failures=$failures lastSuccessAgeMs=" +
            (if (lastSuccessNs == 0L) "never" else ((System.nanoTime() - lastSuccessNs) / 1_000_000L).toString()) +
            (if (lastFailure.isEmpty()) "" else " lastFailure=$lastFailure")

    private fun loop() {
        val self = Thread.currentThread()
        while (thread === self) {
            try {
                capture.heartbeat()
                beats++
                lastSuccessNs = System.nanoTime()
            } catch (error: Throwable) {
                failures++
                lastFailure = error.javaClass.simpleName
            }
            try {
                Thread.sleep(periodMillis)
            } catch (_: InterruptedException) {
                return
            }
        }
    }
}

/** StatFs-backed free space; API 18 provides availableBytes/blockSizeLong. */
class StatFsFreeSpace(private val directory: File, private val strictBlock: Boolean = false) : FreeSpace {
    override fun availableBytes(): Long = try {
        StatFs(directory.path).availableBytes
    } catch (_: Throwable) {
        -1L
    }

    override fun blockSize(): Long = try {
        StatFs(directory.path).blockSizeLong
    } catch (_: Throwable) {
        if (strictBlock) -1L else FreeSpace.DEFAULT_BLOCK_BYTES
    }
}
