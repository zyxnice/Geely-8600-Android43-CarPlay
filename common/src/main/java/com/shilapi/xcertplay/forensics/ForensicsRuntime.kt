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

/** A packet capture with a lifecycle driven by the runtime worker (heartbeat on each tick). */
interface ManagedCapture : PacketCapture {
    fun start()
    fun heartbeat()
    fun stop()
}

/**
 * Process-wide forensics runtime: one store, one hub installation, one watchdog, one worker thread.
 *
 * [start] is idempotent and cheap on the caller (setup runs on the worker thread). [stop] only
 * signals: the worker commits any open incident and exits on its own; callers never wait on it.
 * Everything is disabled when [RuntimeDiagnostics.enabled] is false (quiet builds).
 */
class ForensicsRuntime private constructor(
    private val appContext: Context,
    private val backends: PrivilegedBackends,
) {
    @Volatile private var running = true
    @Volatile private var worker: Thread? = null
    @Volatile var startupStatus: String = "STARTING"; private set
    private var installation: ForensicsHub.Installation? = null
    private var watchdog: ControlProgressWatchdog? = null
    private var recorder: IncidentRecorder? = null
    private var capture: ManagedCapture? = null
    private var capabilityReport = JSONObject()

    private fun launch() {
        val thread = Thread({ run() }, "diplay-forensics")
        thread.isDaemon = true
        thread.priority = Thread.MIN_PRIORITY
        worker = thread
        thread.start()
    }

    private fun run() {
        try {
            setUp()
        } catch (error: Throwable) {
            startupStatus = "FAILED:${error.javaClass.simpleName}:${error.message ?: ""}"
            Log.w(TAG, "forensics runtime unavailable: $startupStatus")
            tearDown()
            return
        }
        val self = Thread.currentThread()
        while (running && worker === self) {
            try {
                recorder?.tick()
                capture?.heartbeat()
            } catch (error: Throwable) {
                Log.w(TAG, "forensics tick failed: ${error.javaClass.simpleName}")
            }
            LockSupport.parkNanos(this, TICK_NANOS)
        }
        runCatching { recorder?.shutdown("runtime_stopped") }
        tearDown()
    }

    private fun setUp() {
        val filesDir = appContext.filesDir
        val root = File(filesDir, "forensics")
        val budget = ForensicsBudget.load(File(root, "config.properties"))
        val freeSpace = StatFsFreeSpace(filesDir)
        val logs = File(filesDir, "logs")
        val store = ForensicsStore(root, budget, freeSpace, listOf(logs))
        store.initialize()
        val recovery = store.recoverAfterRestart()
        val emergency = EmergencyLog(store).also { it.initialize() }
        recovery.forEach { emergency.write(System.currentTimeMillis(), "STARTUP_RECOVERY $it") }
        val blackBox = BlackBox(store).also { it.start() }
        val legacy = SessionLogFile.REPORT_NAMES.map { File(logs, it) } + File(logs, "wifi-disconnects.jsonl")
        val privileged = runCatching { backends.privileged(appContext, store) }.getOrNull()
        capture = runCatching { backends.capture(appContext, store) }.getOrNull()

        var createdWatchdog: ControlProgressWatchdog? = null
        lateinit var created: IncidentRecorder
        val reader = ProcNetReader()
        created = IncidentRecorder(
            store = store,
            emergency = emergency,
            blackBox = blackBox,
            installationProvider = { installation },
            sampler = ControlTcpSampler(reader),
            legacyLogs = legacy,
            privileged = privileged,
            capture = capture,
            capabilities = { JSONObject(capabilityReport.toString()).put("watchdogRunning", createdWatchdog?.running == true)
                .put("droppedSignals", created.droppedSignals) },
            onJoinWindow = { waiting -> createdWatchdog?.let { if (waiting) it.noteWaitingForWifiJoin() else it.noteJoinWindowClosed() } },
        )
        created.wakeup = { worker?.let(LockSupport::unpark) }
        recorder = created
        val hub = ForensicsHub.install(created)
        installation = hub
        createdWatchdog = ControlProgressWatchdog(probes = hub::openProbes, sink = created::onTrigger)
        watchdog = createdWatchdog
        createdWatchdog.start()
        runCatching { capture?.start() }

        capabilityReport = JSONObject()
            .put("acceptance", "host-tested only; on-car capability, performance and business acceptance not executed")
            .put("storeLimitBytes", store.limitBytes)
            .put("storeFreeReserveBytes", store.freeReserveBytes)
            .put("storeConfig", budget.configNote)
            .put("storeBlockBytes", store.blockBytes)
            .put("recovery", recovery.joinToString(";"))
            .put("emergencyLog", emergency.status)
            .put("blackBox", blackBox.status)
            .put("procNetTcp", reader.tcpRows().let { "${it.status}:${it.detail}" })
            .put("procNetCounters", reader.counters().let { "${it.status}:${it.detail}" })
            .put("bootId", reader.bootId().let { it.value ?: "${it.status}:${it.detail}" })
            .put("tcpInfoLibrary", TcpInfoNative.load().let { "${it.status}:${it.detail}" })
            .put("privileged", privileged?.status() ?: "UNAVAILABLE:no_backend")
            .put("capture", capture?.status() ?: "UNAVAILABLE:no_backend")
        startupStatus = "RUNNING"
    }

    private fun tearDown() {
        installation?.let { ForensicsHub.uninstall(it) }
        installation = null
        watchdog?.stop()
        runCatching { capture?.stop() }
    }

    /** Snapshot of capability states for diagnostics export (worker-written, read anywhere). */
    fun capabilities(): JSONObject = JSONObject(capabilityReport.toString()).put("startup", startupStatus)

    companion object {
        private const val TAG = "DiPlayForensics"
        private const val TICK_NANOS = 250_000_000L
        @Volatile private var instance: ForensicsRuntime? = null

        /** Starts the runtime once per process; returns null when diagnostics are compiled out. */
        @JvmStatic
        @Synchronized
        fun start(context: Context, backends: PrivilegedBackends = PrivilegedBackends.None): ForensicsRuntime? {
            if (!RuntimeDiagnostics.enabled()) return null
            instance?.let { return it }
            val runtime = ForensicsRuntime(context.applicationContext, backends)
            instance = runtime
            runtime.launch()
            return runtime
        }

        /** Signals the worker to commit and exit; never blocks the caller. */
        @JvmStatic
        @Synchronized
        fun stop() {
            val runtime = instance ?: return
            instance = null
            runtime.running = false
            runtime.worker?.let(LockSupport::unpark)
        }

        @JvmStatic
        fun current(): ForensicsRuntime? = instance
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
