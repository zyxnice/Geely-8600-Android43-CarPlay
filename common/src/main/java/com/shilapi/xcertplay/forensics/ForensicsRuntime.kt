package com.shilapi.xcertplay.forensics

import android.content.Context
import android.os.StatFs
import android.util.Log
import com.shilapi.xcertplay.SessionLogFile
import com.shilapi.xcertplay.compat.RuntimeDiagnostics
import java.io.File
import java.util.concurrent.locks.LockSupport
import org.json.JSONObject

/** Supplies optional root-only backends (S6/S7); absent backends are reported, not faked. */
interface PrivilegedBackends {
    fun privileged(context: Context, store: ForensicsStore): PrivilegedEvidence?
    fun capture(context: Context, store: ForensicsStore): ManagedCapture?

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
    /** Memory-only front half, published synchronously at launch (see [prepareMemory]). */
    private val early = DeferredSink()

    internal val installationForTest: ForensicsHub.Installation? get() = installation
    internal val recorderForTest: IncidentRecorder? get() = recorder

    private class Cancelled : RuntimeException("generation stopped during setup")

    /**
     * Synchronous, memory-only, under the owner lock: ring + deferred sink + hub installation + watchdog.
     * From this moment every control session gets a probe, whatever the store/backend setup still does.
     */
    private fun prepareMemory() {
        val hub = ForensicsHub.install(early)
        installation = hub
        watchdog = ControlProgressWatchdog(probes = hub::openProbes, sink = early::onTrigger).also { it.start() }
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
                if (error !is Cancelled) Log.w(TAG, "forensics runtime unavailable: $startupStatus")
                return
            }
            val self = Thread.currentThread()
            while (running && worker === self) {
                try {
                    recorder?.tick()
                } catch (error: Throwable) {
                    Log.w(TAG, "forensics tick failed: ${error.javaClass.simpleName}")
                }
                LockSupport.parkNanos(this, TICK_NANOS)
            }
            runCatching { recorder?.shutdown("runtime_stopped") }
        } finally {
            tearDown()
            exited = true
            onGenerationExited(this)
        }
    }

    private fun setUp() {
        checkRunning()
        val filesDir = appContext.filesDir
        val root = File(filesDir, "forensics")
        val budget = ForensicsBudget.load(File(root, "config.properties"))
        val freeSpace = StatFsFreeSpace(filesDir)
        val logs = File(filesDir, "logs")
        // Existing diagnostic producers (files/logs, frame-trace, audio-captures) are charged at
        // max(actual, normal bound) and never written or deleted here. The helper's program files
        // (dex, VM cache, leases) are code, outside the diagnostic cap, but checked against the floor.
        val external = runCatching { appContext.getExternalFilesDir(null) }.getOrNull()
        val frameTrace = runCatching {
            com.shilapi.xcertplay.compat.RuntimeDiagnostics.enabled() &&
                com.shilapi.xcertplay.compat.GeelyMediaPerformance.load(appContext).stage == "B"
        }.getOrDefault(true) // unknown -> assume the producer may run (charge its bound)
        val store = ForensicsStore(root, budget, freeSpace, producers = LegacyProducers.of(filesDir, external, frameTrace))
        store.initialize()
        checkRunning()
        val recovery = store.recoverAfterRestart()
        val emergency = EmergencyLog(store).also { it.initialize() }
        recovery.forEach { emergency.write(System.currentTimeMillis(), "STARTUP_RECOVERY $it") }
        checkRunning()
        val box = BlackBox(store).also { it.start() }
        blackBox = box
        val legacy = SessionLogFile.REPORT_NAMES.map { File(logs, it) } + File(logs, "wifi-disconnects.jsonl")
        val privileged = runCatching { backends.privileged(appContext, store) }.getOrNull()
        checkRunning()
        capture = runCatching { backends.capture(appContext, store) }.getOrNull()
        checkRunning()

        var createdWatchdog: ControlProgressWatchdog? = null
        lateinit var created: IncidentRecorder
        val reader = ProcNetReader()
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
        )
        created.wakeup = { worker?.let(LockSupport::unpark) }
        recorder = created
        created.adoptLeftoverHelperOutputs()
        createdWatchdog = watchdog
        checkRunning()
        // Everything buffered since launch (sessions opened, triggers, events) reaches the recorder in order.
        early.attach(created)
        val captureStart = capture?.let { runCatching { it.start() }.exceptionOrNull() }
        if (capture != null && captureStart == null) heartbeat = CaptureHeartbeat(capture!!, generation).also { it.start() }

        capabilityReport = JSONObject()
            .put("acceptance", "host-tested only; on-car capability, performance and business acceptance not executed")
            .put("generation", generation)
            .put("storeLimitBytes", store.limitBytes)
            .put("storeFreeReserveBytes", store.freeReserveBytes)
            .put("storeConfig", budget.configNote)
            .put("storeBlockBytes", store.blockBytes)
            .put("legacyProducers", store.producerReport())
            // The total cap holds only while no legacy producer is unbounded (persistent private audio marker).
            .put("hardCapGuarantee", if (store.producerReport().contains("ENABLED_UNBOUNDED"))
                "NOT_GUARANTEED:private_audio_capture_marker_present (legacy producer without a cross-session cap; precondition: marker absent)"
            else "OK:all_known_producers_bounded")
            .put("programAreaBytes", "${FileSafety.sizeOf(GeelyForensicsBackends.privateDirectory(filesDir), blockBytes = store.blockBytes)} (code; outside the diagnostic cap, floor-checked)")
            .put("recovery", recovery.joinToString(";"))
            .put("emergencyLog", emergency.status)
            .put("blackBox", box.status)
            .put("procNetTcp", reader.tcpRows().let { "${it.status}:${it.detail}" })
            .put("procNetCounters", reader.counters().let { "${it.status}:${it.detail}" })
            .put("bootId", reader.bootId().let { it.value ?: "${it.status}:${it.detail}" })
            .put("tcpInfoLibrary", TcpInfoNative.load().let { "${it.status}:${it.detail}" })
            .put("privileged", privileged?.status() ?: "UNAVAILABLE:no_backend")
            .put("earlySignalsReplayed", early.replayed)
            .put("earlySignalsDropped", early.dropped)
            .put("capture", when {
                capture == null -> "UNAVAILABLE:no_backend"
                captureStart != null -> "START_FAILED:${captureStart.javaClass.simpleName}"
                else -> capture!!.status()
            })
        startupStatus = "RUNNING"
    }

    private fun tearDown() {
        heartbeat?.stop()
        heartbeat = null
        installation?.let { ForensicsHub.uninstall(it) }
        installation = null
        val lost = early.discard()
        if (recorder == null && lost > 0) startupStatus += ";early_signals_dropped=$lost"
        watchdog?.stop()
        runCatching { capture?.stop() }
        runCatching { blackBox?.stop() }
    }

    /** Snapshot of capability states for diagnostics export (worker-written, read anywhere). */
    fun capabilities(): JSONObject = JSONObject(capabilityReport.toString()).put("startup", startupStatus)
        // Diagnostic read of a worker-owned count (an int field; a stale value is acceptable here).
        .put("withheldHelperOutputs", recorder?.withheldCount ?: 0)

    companion object {
        private const val TAG = "DiPlayForensics"
        private const val TICK_NANOS = 250_000_000L
        private val OWNER_LOCK = Any()
        private var active: ForensicsRuntime? = null
        private var pending: Pair<Context, PrivilegedBackends>? = null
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
                    pending = context.applicationContext to backends
                    return null
                }
                return launchLocked(context.applicationContext, backends)
            }
        }

        /** Signals the current generation to commit and exit, and drops any pending start; never blocks. */
        @JvmStatic
        fun stop() {
            val stopping = synchronized(OWNER_LOCK) {
                pending = null
                active?.also { it.running = false }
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
                launchLocked(next.first, next.second)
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
class StatFsFreeSpace(private val directory: File) : FreeSpace {
    override fun availableBytes(): Long = try {
        StatFs(directory.path).availableBytes
    } catch (_: Throwable) {
        -1L
    }

    override fun blockSize(): Long = try {
        StatFs(directory.path).blockSizeLong
    } catch (_: Throwable) {
        FreeSpace.DEFAULT_BLOCK_BYTES
    }
}
