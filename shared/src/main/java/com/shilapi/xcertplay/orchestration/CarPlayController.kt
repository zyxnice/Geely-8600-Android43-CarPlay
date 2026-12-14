package com.shilapi.xcertplay.orchestration

import com.shilapi.xcertplay.compat.RuntimeDiagnostics

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisconnectEvidence
import com.shilapi.xcertplay.airplay.AirPlayContact
import com.shilapi.xcertplay.airplay.AirPlayDeviceInfo
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.airplay.VideoInCar
import com.shilapi.xcertplay.compat.systemService
import com.shilapi.xcertplay.compat.appPrivateDir
import com.shilapi.xcertplay.hud.BydNavigationOutputs
import com.shilapi.xcertplay.hud.GeelyNavigationObservation
import com.shilapi.xcertplay.hud.GeelyNavigationReport
import com.shilapi.xcertplay.iap2.session.Iap2Session
import com.shilapi.xcertplay.mfi.Iap2MfiAuthenticationClient
import com.shilapi.xcertplay.mfi.MfiAuthenticationClient
import com.shilapi.xcertplay.mfi.RemoteMfiAuthenticationClient
import com.shilapi.xcertplay.orchestration.WirelessStartupWatch.Step
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.network.CarPlayBonjour
import com.shilapi.xcertplay.network.diagnosticSummary
import com.shilapi.xcertplay.transport.AnwConnectPolling
import com.shilapi.xcertplay.network.CarPlayVpnService
import com.shilapi.xcertplay.network.LocalOnlyHotspotManager
import com.shilapi.xcertplay.network.ManualHotspotManager
import com.shilapi.xcertplay.network.CarHotspotStartResult
import com.shilapi.xcertplay.network.CarHotspotTools
import com.shilapi.xcertplay.network.WifiP2pGroupManager
import com.shilapi.xcertplay.network.WirelessHotspotInfo
import com.shilapi.xcertplay.network.WirelessHotspotBackend
import com.shilapi.xcertplay.network.WirelessHotspotManager
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.BluetoothRfcommDuplexStream
import com.shilapi.xcertplay.transport.Ch341DeviceMatcher
import com.shilapi.xcertplay.transport.Ch341I2cTransport
import com.shilapi.xcertplay.transport.Ch341UsbHost
import com.shilapi.xcertplay.transport.Ch341UsbSession
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.Iap2LocationProvider
import com.shilapi.xcertplay.transport.Iap2LocationRequest
import com.shilapi.xcertplay.transport.Iap2UsbMuxHost
import com.shilapi.xcertplay.transport.Iap2UsbSession
import com.shilapi.xcertplay.transport.Iap2WiredCarPlayEndpoint
import com.shilapi.xcertplay.transport.Iap2WiredControlClient
import com.shilapi.xcertplay.transport.Iap2WiredControlTerminal
import com.shilapi.xcertplay.transport.Iap2WirelessCarPlayEndpoint
import com.shilapi.xcertplay.transport.Iap2WirelessControlClient
import com.shilapi.xcertplay.transport.Iap2WirelessControlTerminal
import com.shilapi.xcertplay.transport.Iap2WirelessIdentification
import com.shilapi.xcertplay.transport.I2cTransport
import com.shilapi.xcertplay.transport.I2cTransportException
import com.shilapi.xcertplay.transport.IphoneCarPlayConfiguration
import com.shilapi.xcertplay.transport.IphoneUsbException
import com.shilapi.xcertplay.transport.IphoneUsbHost
import com.shilapi.xcertplay.transport.IphoneUsbMatcher
import com.shilapi.xcertplay.transport.LinuxI2cTransport
import com.shilapi.xcertplay.transport.LockdownCarKitClient
import com.shilapi.xcertplay.transport.LockdownPairingClient
import com.shilapi.xcertplay.transport.LockdownPairRecord
import com.shilapi.xcertplay.transport.NcmFunctionDiscovery
import com.shilapi.xcertplay.transport.NcmUsbBridge
import com.shilapi.xcertplay.transport.GeelyKernelNcmLink
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.Inet6Address
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

sealed class CarPlayStatus {
    data object DiscoveringMfi : CarPlayStatus()
    data object WaitingForMfi : CarPlayStatus()
    data object RequestingMfiPermission : CarPlayStatus()
    data object MfiReady : CarPlayStatus()
    data object StartingHotspot : CarPlayStatus()
    data class HotspotReady(
        val ssid: String,
        val band: String,
        val channel: Int,
        val bssid: String,
        val address: String,
        val backend: String,
    ) : CarPlayStatus()
    data object WaitingForPairedIphone : CarPlayStatus()
    data object ConnectingBluetooth : CarPlayStatus()
    data object BluetoothReady : CarPlayStatus()
    data object WirelessIdentified : CarPlayStatus()
    data object WirelessAuthenticated : CarPlayStatus()
    data object WaitingForWifiJoin : CarPlayStatus()
    data object RunningWireless : CarPlayStatus()
    data object WirelessActive : CarPlayStatus()
    data object DiscoveringIphone : CarPlayStatus()
    data object WaitingForIphone : CarPlayStatus()
    data object RequestingIphonePermission : CarPlayStatus()
    data object WaitingForReenumeration : CarPlayStatus()
    data object SelectingConfiguration : CarPlayStatus()
    data object OpeningDataPaths : CarPlayStatus()
    data object Pairing : CarPlayStatus()
    data object ConnectingControl : CarPlayStatus()
    data object AttachingNetwork : CarPlayStatus()
    data object RunningControl : CarPlayStatus()
    data object ControlEnded : CarPlayStatus()
    data class Failed(
        val message: String,
        val wifiResetRequired: Boolean = false,
        /** A provisional wireless timeout. Recheck the current startup before scheduling or executing a retry. */
        val startupStalled: Boolean = false,
        /** A type-130 stream was lost. A replacement session supersedes this failure. */
        val tunnelLost: Boolean = false,
        /** Preserve the failure's original generation, RECORD and tunnel through deferred UI delivery. */
        val tunnelCurrent: (() -> Boolean)? = null,
    ) : CarPlayStatus()
}

internal fun isWirelessHandoffInProgress(
    handoffRequested: Boolean,
    tunnelActive: Boolean,
    sessionActive: Boolean,
): Boolean = handoffRequested || tunnelActive || sessionActive

/**
 * Wires the complete wired or wireless CarPlay path: MFi coprocessor discovery, iPhone bring-up,
 * iAP2 control, transport setup, and the AirPlay media/input sessions.
 *
 * All blocking USB/I2C work runs on one worker executor. Status callbacks are delivered on the
 * main thread. This class is the integration seam only and is not evidence of hardware operation.
 */
class CarPlayController(
    context: Context,
    private val config: CarPlayRuntimeConfig,
    private val airPlayConfig: AirPlayConfig,
    private val identity: AirPlayIdentity,
    private val pairings: PairingStore,
    listener: AirPlaySessionListener,
    private val media: AirPlayMediaHandler,
    reportStatus: (CarPlayStatus) -> Unit,
    private val loadPairRecord: () -> LockdownPairRecord? = { null },
    private val savePairRecord: (LockdownPairRecord) -> Unit = {},
    private val clearPairRecord: () -> Unit = {},
    private val locationProvider: Iap2LocationProvider? = null,
    private val vehicleStatusProvider: com.shilapi.xcertplay.transport.VehicleStatusProvider? = null,
    private val geelyBluetoothEnabled: Boolean = false,
    private val onWirelessDisconnect: ((WirelessDisconnectObservation) -> Unit)? = null,
    /** This connection's timing record; the host created it when the connection was requested. */
    connectionTiming: ConnectionTimeline.Attempt? = null,
    initialMfi: LocalMfiAuthenticationClient.Startup? = null,
    /** Application-scoped, enqueue only. A final route may outlive its Activity listener. */
    onNavigationReport: ((GeelyNavigationReport) -> Unit)? = null,
) : Closeable {
    private val geelyNavigation = GeelyNavigationObservation.create(context.applicationContext, ::debugLog, onNavigationReport)

    init {
        require(!config.locationReportingEnabled || locationProvider != null) {
            "A location provider is required when location reporting is enabled"
        }
        if (geelyNavigation == null) BydNavigationOutputs.start(context.applicationContext)
        BydNavigationOutputs.setClusterStreamControl(::applyClusterUi)
    }

    // Replaced only by this controller's own wireless restart, which is a new attempt of the same owner.
    @Volatile private var timing: ConnectionTimeline.Attempt? = connectionTiming
    private val startupMfi = java.util.concurrent.atomic.AtomicReference(initialMfi)

    /** The attempt this controller is working on now. Ended once it closes, fails or is shown. */
    val connectionAttempt: ConnectionTimeline.Attempt? get() = timing

    /**
     * Whose main-screen stream the sink is on. The host connects the sink's stream observer to it and reads
     * the owner of the stream being shown from it; [timedMedia] is what fixes the owner at each setup.
     */
    val mainStreamTiming = MainStreamTiming()

    // A wired controller has no retry of its own: its sessions' streams belong to its one attempt.
    private val wiredMedia: AirPlayMediaHandler = timedMedia { timing }

    private enum class Phase { IDLE, MFI, WIRELESS, IPHONE, REENUMERATION, DATAPATHS, CONTROL }

    /** Exactly one owner of the wired data plane; the kernel trial never falls back to USBFS. */
    private sealed class WiredNcmTransport : Closeable {
        abstract val hostMac: ByteArray?
        abstract fun isOutputReady(): Boolean

        class Usbfs(val pipe: NcmUsbBridge) : WiredNcmTransport() {
            override val hostMac: ByteArray? get() = pipe.hostMac
            override fun isOutputReady() = pipe.isOutputReady()
            override fun close() = pipe.close()
        }

        class Kernel(val link: GeelyKernelNcmLink) : WiredNcmTransport() {
            override val hostMac: ByteArray get() = link.hostMac
            override fun isOutputReady() = link.isOutputReady()
            override fun close() = link.close()
        }
    }

    private val appContext = context.applicationContext
    private val diagnosticAttempt = diagnosticAttempts.incrementAndGet()
    private val diagnosticStartedNs = System.nanoTime()
    // onStatus observations are serialized on main; these include UI scheduling delay, not just worker time.
    private var lastStatusObservedNs = diagnosticStartedNs
    private val diagnosticRun = AtomicInteger()
    private val usbManager = context.systemService(UsbManager::class.java, "usb")
        ?: error("USB service unavailable")
    private val bluetoothAdapter =
        appContext.systemService(BluetoothManager::class.java, "bluetooth")?.adapter
    private val iphoneHost = IphoneUsbHost(
        appContext,
        usbManager,
        if (config.iphoneDevices.isNotEmpty()) {
            IphoneUsbMatcher(config.iphoneDevices)
        } else {
            IphoneUsbMatcher.appleVendor()
        },
    )
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val touchExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val inputQueue = CarPlayInputQueue(touchExecutor,
        report = { Log.i(IphoneCarPlayConfiguration.TAG, it) })
    private val tunnelExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hostId = UUID.randomUUID().toString().uppercase(Locale.US)
    private val systemBuid = UUID.randomUUID().toString().uppercase(Locale.US)
    private val lifecycleLock = Any()
    @Volatile private var uiListener: AirPlaySessionListener? = listener
    @Volatile private var uiStatusReporter: ((CarPlayStatus) -> Unit)? = reportStatus
    private val permissionGrant = AtomicBoolean(false)
    private val availabilityPollGeneration = AtomicInteger(0)
    private var lastUsbDiscoverySummary: String? = null
    private var permissionPollGeneration = 0
    private var reenumerationAttempts = 0
    private var lastReportedStatus: CarPlayStatus? = null
    // Evaluated on the main thread, including when a replacement Host adopts the controller.
    private var lastStatusCurrent: () -> Boolean = { true }
    private val sessionEpoch = AtomicInteger()
    private var mfiResetLogged = false

    @Volatile private var closed = false
    @Volatile private var phase = Phase.IDLE
    @Volatile private var ch341Host: Ch341UsbHost? = null
    @Volatile private var mfiSession: MfiSession? = null
    @Volatile private var mux: Iap2UsbMuxHost? = null
    @Volatile private var csm: Iap2Session? = null
    @Volatile private var activeSession: AirPlaySession? = null

    fun currentAirPlaySession(): AirPlaySession? = activeSession
    private val clusterUiLock = Any()
    private var clusterUiStream: Pair<AirPlaySession, Int>? = null
    private var clusterUiShown = true
    private val playbackStatus = com.shilapi.xcertplay.media.CarPlayPlaybackStatus()

    /** Told when the iPhone starts or stops playing media; may run on any thread. */
    @Volatile var playbackListener: ((Boolean) -> Unit)? = null

    /** Told when retained iPhone now-playing metadata changes; may run on any thread. */
    @Volatile var nowPlayingListener: ((com.shilapi.xcertplay.media.CarPlayNowPlaying) -> Unit)? = null

    /** Told when an iAP2 Now Playing artwork transfer completes; may run on the link worker. */
    @Volatile var artworkListener: ((Int, ByteArray) -> Unit)? = null

    /** Video in car; set before [start] to offer it to the iPhone (with AirPlayConfig.videoInCar). */
    @Volatile var videoListener: CarPlayVideoListener? = null
    @Volatile private var videoGate: VideoInCarGate? = null

    /** Answers the iPhone on a video in car remote control session; a network write, any thread. */
    fun sendVideoMessage(streamId: Long, message: Map<String, Any?>): Boolean =
        activeSession?.sendRemoteControlMessage(streamId, message) ?: false

    @Volatile private var hotspot: WirelessHotspotManager? = null
    @Volatile private var bonjour: CarPlayBonjour? = null
    @Volatile private var bluetoothSocket: BluetoothSocket? = null
    @Volatile private var bluetoothStream: BlockingDuplexByteStream? = null
    @Volatile private var wirelessMediaGuard: com.shilapi.xcertplay.media.GeelyWifiMediaGuard? = null
    @Volatile private var wirelessTunnelChannel: Iap2Session? = null
    private val tunnelEpoch = AtomicInteger()
    fun tunnelGeneration(): Int = tunnelEpoch.get()

    private class ReadyTunnel(val ticket: Int, val owner: AirPlaySession)
    @Volatile private var earlyTunnel: ReadyTunnel? = null
    @Volatile private var earlyMain: AirPlaySession? = null

    private fun releaseTunnel(channel: Iap2Session) {
        synchronized(sessionListener) {
            synchronized(this) {
                if (wirelessTunnelChannel !== channel) return
                wirelessTunnelChannel = null
                earlyTunnel = null
                wirelessTunnelReady.set(false)
                wirelessConnectionProof.forgetAuthentication()
            }
        }
    }

    @Volatile private var wirelessIdentification: Iap2IdentificationConfig? = null
    @Volatile private var wirelessAirPlayEndpoint: Iap2WirelessCarPlayEndpoint? = null
    @Volatile private var wirelessLocationRequest = Iap2LocationRequest()
    @Volatile private var vpnService: CarPlayVpnService? = null
    @Volatile private var vpnBound = false
    private val wirelessHandoffRequested = AtomicBoolean(false)
    private val wirelessTunnelReady = AtomicBoolean(false)
    private val wirelessActiveReported = AtomicBoolean(false)
    private val wirelessGeneration = AtomicInteger(0)
    private val wirelessConnectionProof = WirelessConnectionProof<AirPlaySession>()
    private val startupWatch = WirelessStartupWatch(
        mainHandler, { generation -> config.useGeelyFactoryHotspot && !isStaleWirelessRun(generation) },
        earlyPicture = ::hasEarlyPicture,
    ) { stage ->
        if (isStartupStalled()) {
            connectionDiagnostic("startup stalled lastStep=$stage")
            onStatus(CarPlayStatus.Failed("Wireless startup stalled ($stage)", startupStalled = true))
        }
    }

    private fun hasEarlyPicture(): Boolean =
        activeSession == null && earlyMain?.let { it.acceptsStreams && it.hasMainPicture } == true

    fun isStartupStalled(): Boolean = startupWatch.stalled() && !hasEarlyPicture() &&
        !wirelessConnectionProof.hasRenderedFrame(wirelessGeneration.get())

    private val wirelessDisconnects = onWirelessDisconnect?.let { WirelessDisconnectTracker() }
    @Volatile private var wirelessHotspotSnapshot: WirelessHotspotSnapshot? = null

    private var permissionCloseable: Closeable? = null
    private var attachCloseable: Closeable? = null
    private var ch341PermissionCloseable: Closeable? = null
    @Volatile private var vpnLatch = CountDownLatch(1)
    private val teardownComplete = CountDownLatch(1)
    // A completed teardown proves both resource closure and bounded executor termination together.
    // A later isTerminated observation alone cannot validate an earlier resource snapshot.
    @Volatile private var teardownSucceeded = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            synchronized(this@CarPlayController) {
                if (closed || !vpnBound) return
                val service = (binder as CarPlayVpnService.LocalBinder).service
                // Both the fast read and the latch waiter must observe the binding timestamp first.
                if (config.transport == CarPlayTransport.WIRELESS) timing?.mark(ConnectionTimeline.Event.SERVICE_BOUND)
                vpnService = service
                vpnLatch.countDown()
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            synchronized(this@CarPlayController) {
                if (closed || !vpnBound) return
                vpnService = null
            }
            fail(IphoneUsbException.DeviceUnavailable("CarPlay VPN service disconnected"))
        }
    }

    private val sessionListener = object : AirPlaySessionListener {
        override fun onFirstControlRequest(session: AirPlaySession) {
            timing?.mark(ConnectionTimeline.Event.AIRPLAY_FIRST_REQUEST)
        }

        @Synchronized override fun onSessionActive(session: AirPlaySession) {
            timing?.mark(ConnectionTimeline.Event.AIRPLAY_RECORD)
            if (activeSession !== session) {
                sessionEpoch.incrementAndGet()
                if (geelyNavigation == null) BydNavigationOutputs.start(appContext)
                else geelyNavigation.resume()
                com.shilapi.xcertplay.glance.CarPlayGlance.setConnected(true)
                // The gear may have changed since /info.
                if (videoListener != null) session.setVideoPlaybackAllowed(VideoInCar.allowed)
            }
            activeSession = session
            debugLog(
                "AirPlay session active controller=${session.controllerId ?: "unknown"} " +
                    "peer=${session.host}",
            )
            uiListener?.onSessionActive(session)
        }

        @Synchronized override fun onSessionEnded(session: AirPlaySession) {
            // Another control connection can end after its replacement is already playing.
            // Keep notification of pre-RECORD failures when there is no active session.
            if (activeSession != null && activeSession !== session) return
            if (activeSession === session) {
                activeSession = null
                if (geelyNavigation == null) BydNavigationOutputs.endNow()
                else geelyNavigation.pause()
                com.shilapi.xcertplay.glance.CarPlayGlance.setConnected(false)
                videoListener?.onVideoSessionEnded()
                synchronized(playbackStatus) {
                    val wasPlaying = playbackStatus.playing
                    playbackStatus.clearAll()?.let { it to wasPlaying }
                }?.let { (cleared, wasPlaying) ->
                    nowPlayingListener?.invoke(cleared)
                    if (wasPlaying) playbackListener?.invoke(false)
                }
            }
            debugLog("AirPlay session ended peer=${session.host}")
            uiListener?.onSessionEnded(session)
        }

        override fun onTransportError(message: String) {
            debugLog("AirPlay transport error: $message")
            uiListener?.onTransportError(message)
        }

        override fun onDeviceInfo(session: AirPlaySession, info: AirPlayDeviceInfo) {
            debugLog(
                "AirPlay device info name=${info.name} deviceId=${info.deviceId} " +
                    "wifiMac=${info.wifiMac} model=${info.model}",
            )
            uiListener?.onDeviceInfo(session, info)
        }

        // The user tapped the car icon in CarPlay: show the head unit's own menu, like its Home button.
        // The session keeps running in the background, so returning to DiPlay resumes CarPlay.
        override fun onHostUiRequested(session: AirPlaySession) {
            debugLog("CarPlay requested the car UI; opening the head-unit home screen")
            runCatching {
                appContext.startActivity(
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.onFailure { debugLog("Car home screen could not open: ${it.javaClass.simpleName}") }
            uiListener?.onHostUiRequested(session)
        }

        override fun onRemoteControlMessage(session: AirPlaySession, streamId: Long, message: Map<String, Any?>) {
            if (activeSession === session) videoListener?.onVideoMessage(streamId, message)
        }

        override fun onVideoPlaybackUiRequested(session: AirPlaySession) {
            debugLog("CarPlay requested the car's video player")
            if (activeSession === session) videoListener?.onVideoUiRequested()
        }

        override fun onCommand(session: AirPlaySession, type: String, params: Map<String, Any?>) {
            debugLog(
                "AirPlay command type=$type params=${params.keys.sorted().joinToString(",")}",
            )
            if (
                config.transport == CarPlayTransport.WIRELESS &&
                !closed &&
                activeSession === session &&
                isBluetoothHandoffCommand(type) &&
                wirelessHandoffRequested.compareAndSet(false, true)
            ) {
                debugLog(
                    "wireless CarPlay Bluetooth handoff requested; " +
                        "waiting for tunnel iAP2 readiness",
                )
                armWirelessHandoffWatchdog(wirelessGeneration.get())
                maybeCompleteWirelessHandoff()
            }
            uiListener?.onCommand(session, type, params)
        }

        override fun onDebugLog(message: String) {
            debugLog(message)
        }
    }

    fun attachUi(
        listener: AirPlaySessionListener,
        reportStatus: (CarPlayStatus) -> Unit,
    ) {
        uiListener = listener
        uiStatusReporter = reportStatus
        mainHandler.post {
            if (!closed && uiListener === listener && lastStatusCurrent()) {
                lastReportedStatus?.let(reportStatus)
            }
        }
    }

    fun isClosed(): Boolean = closed

    fun hasActiveAirPlayAttachment(): Boolean = synchronized(lifecycleLock) {
        !closed && vpnService?.isAttached() == true
    }

    init {
        connectionTiming?.mark(ConnectionTimeline.Event.CONTROLLER_CREATED)
    }

    fun start() {
        synchronized(this) {
            if (closed) return
        }
        connectionDiagnostic("start transport=${config.transport}")
        timing?.mark(ConnectionTimeline.Event.CONTROLLER_STARTED)
        videoListener?.let { listener ->
            videoGate = VideoInCarGate(listener::readParked) { allowed ->
                val sent = activeSession?.setVideoPlaybackAllowed(allowed)
                debugLog("video in car allowed=$allowed sent=${sent ?: "no session"}")
                listener.onVideoAllowedChanged(allowed)
            }.also { it.start() }
        }
        if (config.transport == CarPlayTransport.WIRED) {
            permissionCloseable = iphoneHost.registerPermissionReceiver(::onIphonePermission)
            attachCloseable = iphoneHost.registerAttachReceiver(::onIphoneAttached)
        }
        startMfi()
    }

    /** Reopens the CH341/MFi path without restarting the app. */
    fun reconnectMfi() = synchronized(lifecycleLock) {
        if (closed) return
        closeMfiSession()
        startMfi()
    }

    /** Re-runs iPhone discovery/bring-up using the already-open MFi session. */
    fun reconnectIphone() = synchronized(lifecycleLock) {
        if (closed) return
        if (mfiSession == null) {
            startMfi()
        } else if (config.transport == CarPlayTransport.WIRELESS) {
            restartWireless()
        } else {
            startIphone()
        }
    }

    /**
     * Queues normalized contacts; true means admitted, not delivered. Only ACTION_MOVE callers
     * may set [move]; default preserves every report, including explicit empty-list releases.
     * The 8600 B/C candidate replaces pending moves, never contact transitions or commands.
     */
    fun sendTouch(contacts: List<AirPlayContact>, move: Boolean = false): Boolean {
        if (closed) return false
        val session = activeSession ?: return false
        return inputQueue.touch(session, contacts,
            move && session.mediaPerformance.stage in listOf("B", "C")) { queuedContacts ->
            !closed && activeSession === session && session.sendTouch(queuedContacts)
        }
    }

    /** Sends one CarPlay media-button press (an [com.shilapi.xcertplay.airplay.AirPlayHid] media index). */
    /** Opens Siri on the iPhone, as the car's voice button does in CarPlay. */
    fun requestSiri(): Boolean {
        if (closed) return false
        val session = activeSession ?: return false
        return inputQueue.command {
            if (!closed && activeSession === session) session.invokeSiri()
        }
    }

    /** Admission only. A stale queued probe is dropped rather than sent after a later reconnect. */
    fun requestPhoneNavigationProbe(id: String, kind: String, latitude: Double?, longitude: Double?,
                                    coordinateSystem: String?): Boolean {
        if (closed) return false
        val session = activeSession ?: return false
        com.shilapi.xcertplay.airplay.GeelyPhoneNavigationProbe.command(kind, latitude, longitude, coordinateSystem)
        val queuedAt = System.nanoTime()
        return inputQueue.command {
            if (!com.shilapi.xcertplay.airplay.GeelyPhoneNavigationProbe.maySend(
                    queuedAt, System.nanoTime(), !closed && activeSession === session)) {
                Log.i("GeelyPhoneProbe", "id=$id dropped=stale_session_or_queue")
            } else {
                val sent = session.sendPhoneNavigationProbe(id, kind, latitude, longitude, coordinateSystem)
                if (!sent) Log.i("GeelyPhoneProbe", "id=$id not_written")
            }
        }
    }

    /** 返回入队结果。可选的 canSend 在串行输入线程执行，检查延迟期间是否已失效。 */
    fun sendMediaButton(
        index: Int,
        expected: AirPlaySession? = null,
        canSend: () -> Boolean = { true },
    ): Boolean {
        if (closed) return false
        val session = activeSession ?: return false
        // 延迟确认的滚轮短按只能投递给按下时的会话。
        if (expected != null && expected !== session) return false
        return inputQueue.command {
            if (!closed && activeSession === session && canSend()) session.sendMedia(index)
        }
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        val teardownStarted = System.nanoTime()
        // The host ends the attempt first when it knows why (cancel, retry, shutdown); this is the fallback.
        timing?.end(ConnectionTimeline.Outcome.CLOSED)
        startupMfi.set(null)
        startupWatch.stop()
        connectionDiagnostic("teardown begin transport=${config.transport}")
        videoGate?.close()
        if (geelyNavigation == null) BydNavigationOutputs.endNow()
        else geelyNavigation.close()
        com.shilapi.xcertplay.glance.CarPlayGlance.setConnected(false)
        BydNavigationOutputs.clearClusterStreamControl(::applyClusterUi)
        closeReceivers()
        iphoneHost.stopRuntimeRecovery()
        availabilityPollGeneration.incrementAndGet()
        wirelessGeneration.incrementAndGet()
        permissionPollGeneration += 1
        inputQueue.close()
        touchExecutor.shutdownNow()
        tunnelExecutor.shutdownNow()
        val service = vpnService
        unbindVpn()
        Thread(
            {
                var resourcesClosed = true
                try {
                    if (config.transport == CarPlayTransport.WIRED) {
                        resourcesClosed = iphoneHost.awaitChargeGuardReleased() && resourcesClosed
                    }
                    if (config.transport == CarPlayTransport.WIRELESS) {
                        resourcesClosed = closeBestEffort("wireless stack") { closeWirelessStack(service) } && resourcesClosed
                    } else {
                        resourcesClosed = closeBestEffort("CSM") { csm?.close() } && resourcesClosed
                        csm = null
                    }
                    val muxClosed = closeBestEffort("USBMUX") { mux?.close() }
                    resourcesClosed = muxClosed && resourcesClosed
                    if (muxClosed) mux = null
                    if (config.transport == CarPlayTransport.WIRED) {
                        resourcesClosed = closeBestEffort("VPN/NCM") { service?.detach() } && resourcesClosed
                    }
                    resourcesClosed = closeBestEffort("MFi") { mfiSession?.close() } && resourcesClosed
                    mfiSession = null
                    wirelessIdentification = null
                    wirelessAirPlayEndpoint = null
                    resourcesClosed = closeBestEffort("location provider") { locationProvider?.close() } && resourcesClosed
                } finally {
                    executor.shutdownNow()
                    var executorTerminated = false
                    try {
                        executorTerminated = executor.awaitTermination(EXECUTOR_CLOSE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    teardownSucceeded = resourcesClosed && executorTerminated
                    connectionDiagnostic(
                        "teardown end elapsedMs=${elapsedMillis(teardownStarted)} " +
                            "executorTerminated=$executorTerminated clean=$teardownSucceeded",
                    )
                    teardownComplete.countDown()
                }
            },
            "xcertplay-controller-teardown",
        ).apply {
            isDaemon = true
            start()
        }
    }

    // Each new cluster stream starts with the map drawn (its initialURL); send only real changes.
    private fun applyClusterUi(shown: Boolean) = synchronized(clusterUiLock) {
        val session = activeSession ?: return@synchronized
        val stream = session.clusterStream.takeIf { it > 0 } ?: return@synchronized
        if (clusterUiStream != session to stream) {
            clusterUiStream = session to stream
            clusterUiShown = true
        }
        if (shown == clusterUiShown) return@synchronized
        if (session.setClusterUiShown(shown)) {
            clusterUiShown = shown
            debugLog("Cluster map: ${if (shown) "showUI, the cluster shows the map" else "stopUI, the cluster hides the map"}")
        }
    }

    /** Non-blocking observation for a paused home; false is not permission to reclaim an owner. */
    fun teardownFinished(): Boolean = teardownComplete.count == 0L

    /** Waits for USB, iAP2, MFi and VPN teardown; intended for a non-main lifecycle thread. */
    fun awaitClosed(timeoutMillis: Long): Boolean {
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }
        return try {
            teardownComplete.await(timeoutMillis, TimeUnit.MILLISECONDS) && teardownSucceeded
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    // Each control receiver owns a token; a replaced bootstrap/tunnel cannot revive an old route.
    private fun newRouteReceiver(wirelessRun: Int? = null): (com.shilapi.xcertplay.iap2.wire.Iap2Frame) -> Unit {
        if (geelyNavigation != null && (closed || wirelessRun?.let { it != wirelessGeneration.get() } == true)) return {}
        val channel = geelyNavigation?.beginChannel(wirelessRun ?: 0)
        return { frame ->
            if (geelyNavigation == null || (!closed && wirelessRun?.let { it != wirelessGeneration.get() } != true)) {
                onRouteFrame(frame, channel)
            }
        }
    }

    private fun onRouteFrame(frame: com.shilapi.xcertplay.iap2.wire.Iap2Frame, channel: Long?) {
        if (geelyNavigation != null) {
            if (channel == null || !geelyNavigation.accept(channel, frame)) return
        } else BydNavigationOutputs.onFrame(frame)
        com.shilapi.xcertplay.glance.CarPlayGlance.onFrame(frame)
        synchronized(playbackStatus) {
            val previousPlaying = playbackStatus.playing
            playbackStatus.acceptUpdate(frame)?.let { it to (it.playing != previousPlaying) }
        }?.let { (update, playingChanged) ->
            nowPlayingListener?.invoke(update)
            if (playingChanged) playbackListener?.invoke(update.playing)
        }
    }

    private fun onArtworkTransfer(transfer: com.shilapi.xcertplay.transport.Iap2ArtworkTransfer) {
        debugLog("iap2 artwork transfer id=0x${transfer.id.toString(16)} bytes=${transfer.bytes.size}")
        artworkListener?.invoke(transfer.id, transfer.bytes)
    }

    private fun startMfi() {
        availabilityPollGeneration.incrementAndGet()
        phase = Phase.MFI
        onStatus(CarPlayStatus.DiscoveringMfi)
        val offlineDirectory = java.io.File(appContext.appPrivateDir(), LocalMfiAuthenticationClient.DIRECTORY)
        if (offlineDirectory.exists()) {
            openLocalMfi(offlineDirectory)
            return
        }
        when (config.mfiTarget) {
            MfiTarget.LOCAL -> openLocalMfi(offlineDirectory)
            MfiTarget.USB_CH341 -> {
                debugLog("mfi discovery backend=CH341 devices=${config.ch341Devices}")
                val host = ch341Host ?: Ch341UsbHost(
                    appContext,
                    usbManager,
                    Ch341DeviceMatcher(config.ch341Devices),
                ).also {
                    ch341Host = it
                    ch341PermissionCloseable = it.registerPermissionReceiver(::onCh341Permission)
                }
                checkCh341Mfi(host)
            }
            MfiTarget.I2C -> {
                debugLog("mfi discovery backend=Linux I2C path=${config.linuxI2cPath}")
                openLinuxMfi()
            }
            MfiTarget.REMOTE -> {
                debugLog("mfi discovery backend=Remote server=${config.remoteMfiServer.orEmpty()}")
                openRemoteMfi()
            }
        }
    }

    private fun openLocalMfi(directory: java.io.File) {
        debugLog("mfi discovery backend=LocalOffline remoteFallback=disabled")
        executor.execute {
            try {
                val signatures = AtomicInteger(0)
                val onSignature: (Int) -> Unit = { size ->
                    debugLog("mfi local signature count=${signatures.incrementAndGet()} digestBytes=$size")
                }
                val startup = startupMfi.getAndSet(null)
                val reused = startup?.take(directory, onSignature)
                val client = reused ?: LocalMfiAuthenticationClient.load(directory, onSignature)
                if (startup != null) timing?.recordMfiStartup(startup.validationMillis, reused != null)
                if (closed || phase != Phase.MFI) return@execute
                mfiSession = MfiSession(client, null)
                debugLog("mfi local offline ready protocolMajor=${client.protocolMajor()} certificateBytes=${client.readCertificate().size}")
                onStatus(CarPlayStatus.MfiReady)
                startPhone()
            } catch (error: Throwable) {
                // A broken local identity must fail closed rather than silently use the helper.
                fail(error)
            }
        }
    }

    private fun openRemoteMfi() {
        executor.execute {
            try {
                val client = RemoteMfiAuthenticationClient(
                    serverAddress = checkNotNull(config.remoteMfiServer),
                    token = config.remoteMfiToken,
                )
                client.reset()
                val protocolMajor = client.protocolMajor()
                if (closed || phase != Phase.MFI) return@execute
                mfiSession = MfiSession(client, null)
                debugLog(
                    "mfi remote service ready server=${config.remoteMfiServer} " +
                        "protocolMajor=$protocolMajor",
                )
                onStatus(CarPlayStatus.MfiReady)
                startPhone()
            } catch (error: Throwable) {
                fail(error)
            }
        }
    }

    private fun checkCh341Mfi(host: Ch341UsbHost) {
        if (closed || phase != Phase.MFI) return
        val device = host.discover().firstOrNull()
        if (device == null) {
            waitForMfi()
        } else {
            availabilityPollGeneration.incrementAndGet()
            requestCh341Permission(device)
        }
    }

    private fun openLinuxMfi() {
        executor.execute {
            try {
                val transport = LinuxI2cTransport.open(config.linuxI2cPath!!)
                try {
                    mfiSession = MfiSession(MfiRuntime.scan(transport), transport)
                    debugLog("mfi Linux I2C coprocessor ready path=${config.linuxI2cPath}")
                    onStatus(CarPlayStatus.MfiReady)
                    startPhone()
                } catch (error: Throwable) {
                    transport.close()
                    throw error
                }
            } catch (error: MfiCoprocessorNotFoundException) {
                debugLog("mfi Linux discovery failed: ${error.message}")
                waitForMfi()
            } catch (error: Throwable) {
                fail(error)
            }
        }
    }

    private fun requestCh341Permission(device: UsbDevice) {
        try {
            when (val request = ch341Host!!.requestPermission(device)) {
                is Ch341UsbHost.PermissionRequest.AlreadyGranted -> {
                    permissionGrant.set(false)
                    onCh341Permission(Ch341UsbHost.PermissionResult.Granted(request.device))
                }
                is Ch341UsbHost.PermissionRequest.Requested -> {
                    permissionGrant.set(false)
                    onStatus(CarPlayStatus.RequestingMfiPermission)
                    pollCh341Permission(device)
                }
            }
        } catch (error: Throwable) {
            fail(error)
        }
    }

    private fun onCh341Permission(result: Ch341UsbHost.PermissionResult) {
        if (closed || phase != Phase.MFI) return
        when (result) {
            is Ch341UsbHost.PermissionResult.Granted -> {
                // The system broadcast and CarUsbHandler's direct grant can both observe success.
                if (!permissionGrant.compareAndSet(false, true)) return
                permissionPollGeneration++
                openCh341(result.device)
            }
            is Ch341UsbHost.PermissionResult.Denied -> {
                permissionGrant.set(true)
                onStatus(CarPlayStatus.Failed("CH341 USB permission was denied"))
            }
        }
    }

    /** Some car systems grant USB access through CarUsbHandler without delivering a broadcast. */
    private fun pollCh341Permission(device: UsbDevice) {
        val generation = ++permissionPollGeneration
        val deadlineNanos = System.nanoTime() + PERMISSION_POLL_TIMEOUT_MILLIS * 1_000_000L
        val check = object : Runnable {
            override fun run() {
                if (closed || phase != Phase.MFI || generation != permissionPollGeneration) return
                if (usbManager.hasPermission(device)) {
                    onCh341Permission(Ch341UsbHost.PermissionResult.Granted(device))
                    return
                }
                if (System.nanoTime() >= deadlineNanos) {
                    if (permissionGrant.compareAndSet(false, true)) {
                        onStatus(
                            CarPlayStatus.Failed(
                                "MFi USB permission was not granted; reconnect the CH341 to retry",
                            ),
                        )
                    }
                    return
                }
                mainHandler.postDelayed(this, PERMISSION_POLL_INTERVAL_MILLIS)
            }
        }
        mainHandler.postDelayed(check, PERMISSION_POLL_INTERVAL_MILLIS)
    }

    private fun openCh341(device: UsbDevice) {
        ch341Host!!.openAsync(device, executor) { result ->
            when (result) {
                is Ch341UsbHost.OpenResult.Connected -> {
                    val session: Ch341UsbSession = result.session
                    if (closed || phase != Phase.MFI) {
                        session.close()
                        return@openAsync
                    }
                    try {
                        val transport = Ch341I2cTransport(session)
                        config.ch341MfiResetGpio?.let { gpio ->
                            transport.pulseActiveLowReset(gpio)
                            if (!mfiResetLogged) {
                                mfiResetLogged = true
                                debugLog("mfi reset pulse gpio=D$gpio mode=low/high-z")
                            }
                        }
                        val client = MfiRuntime.scan(transport)
                        val probes = mfiCandidateAddresses
                            .associateWith { address -> probeMfiCandidate(transport, address) }
                        for ((address, probe) in probes) {
                            debugLog("mfi probe address=0x${address.toString(16)} ${probe.describe()}")
                        }
                        val selected = preferCertificateBearingAddress(client, transport, probes)
                        debugLog(
                            "mfi coprocessor address=0x${selected.address7Bit.toString(16)} " +
                                "protocolMajor=${selected.protocolMajor()}",
                        )
                        mfiSession = MfiSession(selected, session)
                        debugLog("mfi CH341 session ready")
                        onStatus(CarPlayStatus.MfiReady)
                        startPhone()
                    } catch (error: MfiCoprocessorNotFoundException) {
                        debugLog("mfi CH341 discovery failed: ${error.message}")
                        Log.w(IphoneCarPlayConfiguration.TAG, error.message ?: "MFi discovery failed")
                        session.close()
                        waitForMfi()
                    } catch (error: Throwable) {
                        session.close()
                        fail(error)
                    }
                }
                is Ch341UsbHost.OpenResult.Failed -> when (result.error) {
                    is I2cTransportException.DeviceUnavailable -> waitForMfi()
                    else -> fail(result.error)
                }
            }
        }
    }

    private val mfiCandidateAddresses = listOf(0x10, 0x11)
    private val maxMfiCertificateBytes = 1280

    private data class MfiCandidateProbe(
        val deviceVersion: Int?,
        val firmwareVersion: Int?,
        val protocolMajor: Int?,
        val accessoryCertificateLength: Int?,
        val appleCertificateLength: Int?,
        val failure: String?,
    ) {
        val hasAccessoryCertificate: Boolean
            get() = (accessoryCertificateLength ?: 0) in 1..1280

        fun describe(): String {
            if (failure != null) return failure
            return "deviceVersion=" + hex(deviceVersion) +
                " firmwareVersion=" + hex(firmwareVersion) +
                " protocolMajor=" + hex(protocolMajor) +
                " accessoryCertificateLength=" + accessoryCertificateLength +
                " appleCertificateLength=" + appleCertificateLength
        }

        private fun hex(value: Int?): String =
            if (value == null) "?" else "0x" + value.toString(16).padStart(2, '0')
    }

    private fun probeMfiCandidate(transport: I2cTransport, address7Bit: Int): MfiCandidateProbe = try {
        MfiCandidateProbe(
            deviceVersion = readMfiRegister(transport, address7Bit, 0x00, 1),
            firmwareVersion = readMfiRegister(transport, address7Bit, 0x01, 1),
            protocolMajor = readMfiRegister(transport, address7Bit, 0x02, 1),
            accessoryCertificateLength = readMfiRegister(transport, address7Bit, 0x30, 2),
            appleCertificateLength = readMfiRegister(transport, address7Bit, 0x50, 2),
            failure = null,
        )
    } catch (error: Throwable) {
        MfiCandidateProbe(
            deviceVersion = null,
            firmwareVersion = null,
            protocolMajor = null,
            accessoryCertificateLength = null,
            appleCertificateLength = null,
            failure = "failed: " + error.javaClass.simpleName + ": " + error.message,
        )
    }

    private fun readMfiRegister(
        transport: I2cTransport,
        address7Bit: Int,
        register: Int,
        length: Int,
    ): Int {
        transport.transaction(address7Bit, byteArrayOf(register.toByte()), 0)
        var value = 0
        for (byte in transport.transaction(address7Bit, ByteArray(0), length)) {
            value = (value shl 8) or (byte.toInt() and 0xff)
        }
        return value
    }

    private fun preferCertificateBearingAddress(
        client: MfiAuthenticationClient,
        transport: I2cTransport,
        probes: Map<Int, MfiCandidateProbe>,
    ): MfiAuthenticationClient {
        if (probes[client.address7Bit]?.hasAccessoryCertificate == true) return client
        val alternative = probes.entries.firstOrNull { (address, probe) ->
            address != client.address7Bit && probe.hasAccessoryCertificate
        } ?: return client
        debugLog(
            "mfi address override: 0x" + client.address7Bit.toString(16) +
                " has no accessory certificate; using 0x" + alternative.key.toString(16),
        )
        return MfiAuthenticationClient(transport, alternative.key)
    }

    private fun waitForMfi() {
        if (closed || phase != Phase.MFI) return
        onStatus(CarPlayStatus.WaitingForMfi)
        scheduleAvailabilityPoll(Phase.MFI) {
            when (config.mfiTarget) {
                MfiTarget.USB_CH341 -> ch341Host?.let(::checkCh341Mfi)
                MfiTarget.I2C -> openLinuxMfi()
                MfiTarget.REMOTE, MfiTarget.LOCAL -> Unit
            }
        }
    }

    private fun startPhone() {
        if (config.locationReportingEnabled) {
            val started = try {
                locationProvider?.start() == true
            } catch (error: Throwable) {
                Log.w(
                    IphoneCarPlayConfiguration.TAG,
                    "Could not prewarm the Android location provider",
                    error,
                )
                false
            }
            debugLog("location provider prewarmed=$started")
        }
        if (config.transport == CarPlayTransport.WIRELESS) {
            startWireless()
        } else {
            startIphone()
        }
    }

    private fun startWireless() {
        diagnosticRun.incrementAndGet()
        availabilityPollGeneration.incrementAndGet()
        phase = Phase.WIRELESS
        wirelessHandoffRequested.set(false)
        wirelessTunnelReady.set(false)
        wirelessActiveReported.set(false)
        onStatus(CarPlayStatus.StartingHotspot)
        val generation = wirelessGeneration.incrementAndGet()
        executor.execute {
            runWireless(generation)
        }
    }

    private fun restartWireless() {
        wirelessGeneration.incrementAndGet()
        timing = timing?.successor(ConnectionTimeline.Trigger.INTERNAL_RETRY)
        Thread(
            {
                closeWirelessStack()
                if (!closed) startWireless()
            },
            "xcertplay-wireless-restart",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun runWireless(generation: Int) {
        try {
            debugLog("wireless bring-up generation=$generation starting")
            closeWirelessStack()
            if (
                closed ||
                phase != Phase.WIRELESS ||
                generation != wirelessGeneration.get()
            ) {
                return
            }

            val mfi = mfiSession?.client
                ?: throw IOException("MFi coprocessor client is unavailable")
            val runTiming = timing.takeUnless { isStaleWirelessRun(generation) }
            // Binding creates no listener. Attach only after confirming the hotspot and selected phone.
            val parallel = config.useGeelyFactoryHotspot
            if (parallel) {
                runTiming?.mark(ConnectionTimeline.Event.SERVICE_BIND_BEGIN)
                bindVpn()
            }
            val selected = config.wirelessBluetoothDeviceAddress
            val lookup: (() -> BluetoothDevice?)? =
                if (parallel && !geelyBluetoothEnabled && selected != null) {
                    {
                        runTiming?.mark(ConnectionTimeline.Event.DEVICE_READ_BEGIN)
                        val found = bluetoothAdapter?.takeIf { it.isEnabled }?.bondedDevices
                            ?.firstOrNull { it.address.equals(selected, ignoreCase = true) }
                        if (!Thread.currentThread().isInterrupted && !isStaleWirelessRun(generation)) {
                            runTiming?.mark(ConnectionTimeline.Event.DEVICE_READ_END)
                        }
                        found
                    }
                } else null
            val (hotspotInfo, candidate) = prepareWireless(
                deviceLookupWorker, { isStaleWirelessRun(generation) }, lookup,
            ) {
                startWirelessHotspot(generation).also {
                    runTiming?.mark(ConnectionTimeline.Event.INTERFACE_READY)
                }
            }
            if (isStaleWirelessRun(generation)) {
                closeWirelessStack()
                return
            }
            if (wirelessDisconnects != null) wirelessHotspotSnapshot = WirelessHotspotSnapshot(hotspotInfo)
            val startedHotspot = hotspot
            wirelessConnectionProof.begin(generation) {
                if (!isStaleWirelessRun(generation)) startedHotspot?.onCarPlayConfirmed()
            }
            val hostAddress = hotspotInfo.hostAddress
                ?: throw IOException(
                    "Wireless hotspot did not provide a usable host address",
                )
            if (
                hostAddress is Inet6Address &&
                (!hostAddress.isLinkLocalAddress || hostAddress.scopeId == 0)
            ) {
                throw IOException(
                    "Wireless hotspot link-local IPv6 address is not scoped",
                )
            }
            val hostAddressText = hostAddressText(hostAddress)
            val deviceIdentifier = hotspotInfo.bssid
                ?.takeUnless { it.equals(ADAPTER_ADDRESS_PLACEHOLDER, ignoreCase = true) }
                ?: airPlayConfig.deviceId
            debugLog(
                "wireless hotspot backend=${hotspotInfo.backend.label} " +
                    "iface=${hotspotInfo.interfaceName ?: "unknown"} " +
                    "family=${if (hostAddress is Inet6Address) "IPv6" else "IPv4"} " +
                    "identitySource=${if (deviceIdentifier == hotspotInfo.bssid) "interface" else "saved"} " +
                    "host=$hostAddressText " +
                    "band=${hotspotInfo.bandLabel} channel=${hotspotInfo.channel} " +
                    "frequency=${hotspotInfo.frequencyMHz?.toString() ?: "unknown"}MHz",
            )
            onStatus(
                CarPlayStatus.HotspotReady(
                    ssid = hotspotInfo.ssid,
                    band = hotspotInfo.bandLabel,
                    channel = hotspotInfo.channel,
                    bssid = deviceIdentifier,
                    address = hostAddressText,
                    backend = hotspotInfo.backend.label,
                ),
            )
            onStatus(CarPlayStatus.WaitingForPairedIphone)

            val vendorBackend = if (geelyBluetoothEnabled) com.shilapi.xcertplay.transport.AnwBluetoothBackend(appContext) else null
            val adapter = if (vendorBackend == null) bluetoothAdapter
                ?: throw IOException("Bluetooth adapter is unavailable") else null
            if (adapter != null && !adapter.isEnabled) throw IOException("Bluetooth is not enabled")
            val device = adapter?.let {
                // A cached hit must still be paired. A miss or a stale hit gets a fresh normal lookup.
                candidate?.takeIf { phone -> phone.bondState == BluetoothDevice.BOND_BONDED }
                    ?: selectWirelessBluetoothDevice(it)
            }
            val vendorDevice = vendorBackend?.let { backend ->
                val paired = backend.pairedDevices()
                config.wirelessBluetoothDeviceAddress?.let { selected ->
                    paired.firstOrNull { it.address.equals(selected, ignoreCase = true) }
                        ?: throw IOException("Selected iPhone is not in the H52 factory paired list")
                } ?: paired.filter { it.name.contains("iPhone", ignoreCase = true) }.singleOrNull()
                    ?: paired.singleOrNull()
                    ?: throw IOException("Choose an iPhone from the H52 factory paired list first")
            }
            val targetAddress = vendorDevice?.address ?: device!!.address
            if (com.shilapi.xcertplay.media.GeelyWifiMediaGuard.supportsVehicle(
                    Build.VERSION.SDK_INT, Build.BOARD, Build.DISPLAY,
                )) {
                // Only the selected wireless phone is isolated; USB never enters this path.
                wirelessMediaGuard = com.shilapi.xcertplay.media.GeelyWifiMediaGuard(targetAddress) {
                    debugLog("Wi-Fi media: $it")
                    // Forensics: non-blocking enqueue (Bluetooth media restore correlation).
                    com.shilapi.xcertplay.forensics.ForensicsHub.mediaRouteEvent(it)
                }
            }
            val hostBluetoothMac = vendorBackend?.localAddress() ?: accessoryBluetoothMac(adapter!!)
            debugLog("wireless Bluetooth backend=${if (vendorBackend != null) "H52-ANW" else "Android"}")
            runTiming?.mark(ConnectionTimeline.Event.DEVICE_SELECTED)
            runTiming?.bluetoothBackend(if (vendorBackend != null) "H52-ANW" else "Android")
            val wirelessAirPlayConfig = airPlayConfig.copy(
                deviceId = deviceIdentifier,
                btMac = hostBluetoothMac,
            )

            onStatus(CarPlayStatus.AttachingNetwork)
            val service = awaitVpnService()
                ?: throw IOException("Could not bind the CarPlay AirPlay service")
            if (isStaleWirelessRun(generation)) return
            runTiming?.mark(ConnectionTimeline.Event.SERVICE_AVAILABLE)
            when (
                val result = service.attachWireless(
                    bindAddress = hostAddress,
                    config = wirelessAirPlayConfig,
                    identity = identity,
                    pairings = pairings,
                    mfi = mfi,
                    listener = wirelessSessionListener(generation),
                    media = wirelessMedia(generation, runTiming),
                )
            ) {
                CarPlayVpnService.AttachResult.Started -> Unit
                CarPlayVpnService.AttachResult.AlreadyStarted ->
                    throw IOException("Wireless AirPlay transport is already attached")
                is CarPlayVpnService.AttachResult.Failed ->
                    throw IOException(result.message)
            }
            val listenerPort = service.boundPort() ?: wirelessAirPlayConfig.port
            val advertisedAirPlayConfig = wirelessAirPlayConfig.copy(port = listenerPort)
            // Forensics capture target (a plain volatile write; no effect on the session).
            com.shilapi.xcertplay.forensics.ForensicsHub.controlListenerPort = listenerPort
            debugLog(
                "wireless AirPlay listener attached bind=$hostAddressText " +
                    "port=$listenerPort" +
                    (if (listenerPort != airPlayConfig.port) " (preferred ${airPlayConfig.port} in use)" else ""),
            )
            runTiming?.mark(ConnectionTimeline.Event.LISTENER_READY)
            if (isStaleWirelessRun(generation)) {
                closeWirelessStack(service)
                return
            }

            runTiming?.mark(ConnectionTimeline.Event.BONJOUR_BEGIN)
            val bonjourClient = CarPlayBonjour(
                context = appContext,
                config = advertisedAirPlayConfig,
                identity = identity,
                advertisedHost = hostAddress.hostAddress,
                // Bind discovery and its connect probe to the same AP/address family as AirPlay.
                // The car hotspot previously used system NSD, which could resolve another interface
                // or IPv6 while the listener/probe was bound to the AP's IPv4 address.
                useInterfaceMdns = true,
                onEvent = { event -> debugLog("wireless bonjour: ${event.diagnosticSummary()}") },
            )
            bonjour = bonjourClient
            bonjourClient.start()
            runTiming?.mark(ConnectionTimeline.Event.BONJOUR_STARTED)
            debugLog("wireless Bonjour services started mode=interface iface=${hotspotInfo.interfaceName ?: "unknown"}")
            if (isStaleWirelessRun(generation)) {
                closeWirelessStack()
                return
            }

            onStatus(CarPlayStatus.ConnectingBluetooth)
            debugLog("wireless Bluetooth connecting backend=${if (vendorBackend != null) "H52-ANW" else "Android"}")
            runTiming?.mark(ConnectionTimeline.Event.BT_BEGIN)
            val stream: BlockingDuplexByteStream = if (vendorBackend != null) {
                val bluetoothStarted = System.nanoTime()
                val polling = if (config.anwLegacyConnectPolling) AnwConnectPolling.EVERY_SECOND else AnwConnectPolling.EARLY_QUARTER_SECONDS
                try {
                    vendorBackend.connect(targetAddress, UUID.fromString(IAP2_IPHONE_UUID), onTrace = ::debugLog, polling = polling) {
                        isStaleWirelessRun(generation)
                    }.also {
                        bluetoothStream = it
                        connectionDiagnostic("Bluetooth connect completed elapsedMs=${elapsedMillis(bluetoothStarted)} backend=H52-ANW polling=${polling.label}")
                    }
                } catch (error: Throwable) {
                    connectionDiagnostic("Bluetooth connect failed elapsedMs=${elapsedMillis(bluetoothStarted)} backend=H52-ANW polling=${polling.label} failureClass=${diagnosticFailureClass(error)}")
                    throw error
                }
            } else {
                val standardDevice = device!!
                val socket = standardDevice.createRfcommSocketToServiceRecord(UUID.fromString(IAP2_IPHONE_UUID))
                    .also { bluetoothSocket = it }
                logBluetoothConnectionSnapshot(standardDevice, "before-connect")
                val bluetoothStarted = System.nanoTime()
                try {
                    connectBluetoothSocket(socket, standardDevice.address)
                    connectionDiagnostic("Bluetooth connect completed elapsedMs=${elapsedMillis(bluetoothStarted)}")
                } catch (error: Throwable) {
                    connectionDiagnostic("Bluetooth connect failed elapsedMs=${elapsedMillis(bluetoothStarted)} failureClass=${diagnosticFailureClass(error)}")
                    logBluetoothConnectionSnapshot(standardDevice, "after-failure")
                    throw error
                }
                BluetoothRfcommDuplexStream(socket).also { bluetoothStream = it }
            }
            if (isStaleWirelessRun(generation)) {
                closeWirelessStack()
                return
            }
            runTiming?.mark(ConnectionTimeline.Event.BT_CONNECTED)
            startupWatch.progress(generation, Step.BLUETOOTH)
            onStatus(CarPlayStatus.BluetoothReady)
            val channel = Iap2Session.openWireless(
                stream,
                traceContext = if (vendorBackend != null) "wireless-h52-anw" else "wireless-rfcomm",
                onTrace = ::debugLog,
                onArtwork = ::onArtworkTransfer,
            ).also { csm = it }
            debugLog("wireless iAP2 CSM channel opened over RFCOMM")
            runTiming?.mark(ConnectionTimeline.Event.IAP2_LINK)
            if (isStaleWirelessRun(generation)) {
                closeWirelessStack()
                return
            }
            val identification = config.identification.copy(
                wireless = Iap2WirelessIdentification(hostBluetoothMac, hotspotInfo.ssid),
            )
            val endpoint = Iap2WirelessCarPlayEndpoint(
                ssid = hotspotInfo.ssid,
                passphrase = hotspotInfo.passphrase,
                channel = hotspotInfo.channel,
                security = hotspotInfo.security,
                ipAddresses = listOf(hostAddressText),
                airPlayPort = listenerPort,
                deviceIdentifier = deviceIdentifier,
                publicKey = identity.publicKeyHex,
                sourceVersion = airPlayConfig.sourceVersion,
            )
            wirelessIdentification = identification
            wirelessAirPlayEndpoint = endpoint
            wirelessLocationRequest = Iap2LocationRequest()
            media.setIapTunnelHandler(::startWirelessTunnelControl)

            onStatus(CarPlayStatus.RunningWireless)
            debugLog("wireless Bluetooth iAP2 control starting")
            val result = Iap2WirelessControlClient(
                session = channel,
                mfi = Iap2MfiAuthenticationClient(mfi),
            ).run(
                identification = identification,
                endpoint = endpoint,
                timeoutMillis = controlLoopTimeoutMillis(),
                locationProvider = locationProvider,
                vehicleStatusProvider = vehicleStatusProvider,
                locationRequest = wirelessLocationRequest,
                onIncoming = newRouteReceiver(generation),
                onLinkReady = {
                    if (!isStaleWirelessRun(generation)) {
                        runTiming?.mark(ConnectionTimeline.Event.IAP2_READY)
                        startupWatch.progress(generation, Step.LINK)
                    }
                },
                onAvailability = { available -> startupWatch.availability(generation, available) },
                onWritten = { sent, queuedNs, writtenNs ->
                    if (!isStaleWirelessRun(generation)) {
                        runTiming?.writeCompleted(sent, queuedNs, writtenNs)
                        val start = sent == com.shilapi.xcertplay.transport.Iap2WirelessControlStage.CARPLAY_START_SENT
                        startupWatch.progress(generation, if (start) Step.START else Step.CONFIG)
                    }
                },
                onWriteFailed = { sent ->
                    if (!isStaleWirelessRun(generation)) runTiming?.writeFailed(sent)
                },
                onQueued = { sent, queuedNs ->
                    if (!isStaleWirelessRun(generation)) sent.timingEvent()?.let { runTiming?.markAt(it, queuedNs) }
                },
                onStage = { stage ->
                    if (!isStaleWirelessRun(generation) && !wirelessActiveReported.get()) {
                        when (stage) {
                            com.shilapi.xcertplay.transport.Iap2WirelessControlStage.IDENTIFIED -> {
                                startupWatch.progress(generation, Step.IDENTIFIED)
                                onStatus(CarPlayStatus.WirelessIdentified)
                            }
                            com.shilapi.xcertplay.transport.Iap2WirelessControlStage.AUTHENTICATED -> {
                                startupWatch.progress(generation, Step.AUTHENTICATED)
                                onStatus(CarPlayStatus.WirelessAuthenticated)
                            }
                            com.shilapi.xcertplay.transport.Iap2WirelessControlStage.WIFI_CONFIG_SENT,
                            com.shilapi.xcertplay.transport.Iap2WirelessControlStage.POST_TRANSPORT_WIFI_CONFIG_SENT ->
                                onStatus(CarPlayStatus.WaitingForWifiJoin)
                            else -> Unit
                        }
                    }
                },
                onProgress = ::debugLog,
            )
            if (isStaleWirelessRun(generation)) {
                closeWirelessStack()
                return
            }
            when (result.terminal) {
                Iap2WirelessControlTerminal.CHANNEL_CLOSED -> {
                    debugLog(
                        "wireless RFCOMM EOF: iap2State=${result.stage} " +
                            "wirelessCarPlayAvailable=${result.wirelessCarPlayAvailableSeen} " +
                            "transportIdentifier=${result.transportNotificationSeen} " +
                            "carPlayStartSessions=${result.carPlayStartSessionsSent} " +
                            "postTransportConfigs=${result.postTransportWiFiConfigurationsSent} " +
                            "handoffRequested=${wirelessHandoffRequested.get()} " +
                            "tunnelReady=${wirelessTunnelReady.get()} " +
                            "wirelessActive=${wirelessActiveReported.get()}",
                    )
                    if (!wirelessActiveReported.get()) {
                        val handoffInProgress = isWirelessHandoffInProgress(
                            handoffRequested = wirelessHandoffRequested.get(),
                            tunnelActive = wirelessTunnelChannel != null,
                            sessionActive = activeSession != null,
                        )
                        if (!handoffInProgress) {
                            throw IOException(
                                "Wireless CarPlay control channel closed before tunnel iAP2 ready",
                            )
                        }
                        debugLog(
                            "wireless Bluetooth bootstrap closed during handoff; " +
                                "keeping the Wi-Fi AirPlay tunnel alive",
                        )
                    }
                }
                Iap2WirelessControlTerminal.TIMED_OUT ->
                    if (!wirelessActiveReported.get() && !hasEarlyPicture() && !wirelessConnectionProof.hasRenderedFrame(generation)) {
                        if (config.useGeelyFactoryHotspot && activeSession == null) {
                            throw IOException("Wireless startup control timed out")
                        }
                        onStatus(CarPlayStatus.ControlEnded)
                    }
            }
        } catch (error: Throwable) {
            if (closed || generation != wirelessGeneration.get()) {
                // A cancelled prepare may have published its manager just after teardown took its snapshot.
                // The next generation runs on this same single-thread executor.
                val abandoned = hotspot
                hotspot = null
                if (abandoned != null) closeBestEffort("cancelled hotspot") { abandoned.close() }
                return
            }
            if ((wirelessActiveReported.get() || hasEarlyPicture() || wirelessConnectionProof.hasRenderedFrame(generation)) &&
                error !is Error) {
                debugLog("wireless RFCOMM control ended after tunnel handoff: ${error.message}")
            } else {
                startupWatch.stop()
                debugLog("wireless bring-up failed", error)
                closeWirelessStack()
                if (config.useGeelyFactoryHotspot) unbindVpn()
                if (error is Error) throw error
                fail(error)
            }
        }
    }

    private fun startWirelessTunnelControl(stream: BlockingDuplexByteStream): Boolean {
        val generation = wirelessGeneration.get()
        val owner = (stream as? com.shilapi.xcertplay.airplay.AirPlayIapTunnelStream)?.session ?: activeSession
        if (closed || config.transport != CarPlayTransport.WIRELESS) return false
        val identification = wirelessIdentification ?: return false
        val endpoint = wirelessAirPlayEndpoint ?: return false
        val mfi = mfiSession?.client ?: return false
        debugLog("wireless type-130 tunnel data stream accepted")
        val channel = try {
            Iap2Session.openTunnel(
                stream,
                traceContext = "wireless-tunnel",
                onTrace = ::debugLog,
                onArtwork = ::onArtworkTransfer,
            )
        } catch (error: Throwable) {
            debugLog("Could not open the tunneled iAP2 link", error)
            return false
        }
        // Serialize admission with RECORD. A new socket may SETUP before RECORD, but a
        // superseded socket must never evict the replacement's working tunnel.
        val admission = synchronized(sessionListener) {
            synchronized(this) {
                if (isStaleWirelessRun(generation) || owner?.acceptsStreams == false) null else {
                    val prior = wirelessTunnelChannel
                    earlyTunnel = null
                    wirelessTunnelReady.set(false)
                    wirelessConnectionProof.forgetAuthentication()
                    wirelessTunnelChannel = channel
                    tunnelEpoch.incrementAndGet() to prior
                }
            }
        }
        if (admission == null) {
            closeBestEffort("abandoned iAP2 link") { channel.close() }
            return false
        }
        val (ticket, prior) = admission
        // A second SETUP may replace a blocked reader on the single tunnel executor.
        if (prior != null) closeBestEffort("superseded iAP2 link") { prior.close() }
        fun current() = !isStaleWirelessRun(generation) && ticket == tunnelEpoch.get()
        fun ownerCurrent() = current() && owner?.acceptsStreams != false &&
            (owner == null || activeSession == null || activeSession === owner)
        fun lost(message: String) = reportTunnelLoss(generation, ticket, owner, message)
        debugLog("wireless iAP2 tunnel control starting")
        return try {
            tunnelExecutor.execute {
                try {
                    if (!current()) {
                        channel.close()
                        return@execute
                    }
                    val result = Iap2WirelessControlClient(
                        session = channel,
                        mfi = Iap2MfiAuthenticationClient(mfi),
                    ).run(
                        identification = identification,
                        endpoint = endpoint,
                        timeoutMillis = Iap2WirelessControlClient.NO_TIMEOUT_MILLIS,
                        locationProvider = locationProvider,
                        vehicleStatusProvider = vehicleStatusProvider,
                        // The iPhone asks for location only on the Bluetooth link (see Iap2LocationRequest).
                        locationRequest = wirelessLocationRequest,
                        continueLocationRequest = true,
                        onReady = { receiveTunnelReady(generation, ticket, owner) },
                        onIncoming = newRouteReceiver(generation),
                        onProgress = { message -> debugLog("iAP tunnel $message") },
                    )
                    if (!ownerCurrent()) return@execute
                    observeWirelessDisconnect(generation, null, AirPlayDisconnectEvidence(
                        AirPlayDisconnectEvidence.Source.IAP2_TUNNEL,
                        if (result.terminal == Iap2WirelessControlTerminal.TIMED_OUT) {
                            AirPlayDisconnectEvidence.Reason.TIMEOUT
                        } else AirPlayDisconnectEvidence.Reason.CHANNEL_CLOSED,
                    ))
                    when (result.terminal) {
                        Iap2WirelessControlTerminal.TIMED_OUT ->
                            onStatus(CarPlayStatus.ControlEnded)
                        Iap2WirelessControlTerminal.CHANNEL_CLOSED ->
                            lost("Wireless iAP2 tunnel closed")
                    }
                } catch (error: Throwable) {
                    if (ownerCurrent()) {
                        observeWirelessDisconnect(generation, null, AirPlayDisconnectEvidence.from(
                            AirPlayDisconnectEvidence.Source.IAP2_TUNNEL, error,
                        ))
                        debugLog("tunneled iAP2 control failed", error)
                        lost(error.message ?: error.javaClass.simpleName)
                    }
                } finally {
                    releaseTunnel(channel)
                }
            }
            true
        } catch (error: Throwable) {
            releaseTunnel(channel)
            closeBestEffort("tunneled iAP2 link") { channel.close() }
            debugLog("iAP2 tunnel executor rejected the link", error)
            false
        }
    }

    /**
     * The media handler as one run's sessions see it: a main-screen setup made through it belongs to the
     * attempt [owner] names at that moment (null: a superseded run, whose stream belongs to no record).
     * Everything else goes to the shared handler unchanged.
     */
    private fun timedMedia(owner: () -> ConnectionTimeline.Attempt?): AirPlayMediaHandler =
        object : AirPlayMediaHandler by media {
            override fun onScreen(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Int? =
                if (type == MAIN_SCREEN_STREAM_TYPE) {
                    mainStreamTiming.setup(owner()) { media.onScreen(session, type, stream) }
                } else {
                    media.onScreen(session, type, stream)
                }
        }

    private fun wirelessMedia(generation: Int, runTiming: ConnectionTimeline.Attempt?): AirPlayMediaHandler =
        timedMedia { runTiming.takeUnless { isStaleWirelessRun(generation) } }

    private fun wirelessSessionListener(generation: Int): AirPlaySessionListener =
        object : AirPlaySessionListener by sessionListener {
            // The record current when this run's listener was made; a later restart has its own.
            private val runTiming = timing

            override fun onControlSocketAccepted() {
                if (!isStaleWirelessRun(generation)) runTiming?.mark(ConnectionTimeline.Event.AIRPLAY_TCP)
                startupWatch.progress(generation, Step.TCP)
            }

            override fun onFirstControlRequest(session: AirPlaySession) {
                if (!isStaleWirelessRun(generation)) runTiming?.mark(ConnectionTimeline.Event.AIRPLAY_FIRST_REQUEST)
                startupWatch.progress(generation, Step.REQUEST)
            }

            override fun onSessionActive(session: AirPlaySession) {
                if (isStaleWirelessRun(generation)) return
                synchronized(sessionListener) {
                    if (isStaleWirelessRun(generation) || !session.acceptsStreams) return
                    if (activeSession !== session) {
                        activeSession?.retireStreams()
                        earlyMain = null
                        wirelessTunnelReady.set(false)
                        startupWatch.replacement(generation)
                    }
                    wirelessDisconnects?.activate(generation, session)
                    wirelessConnectionProof.activate(generation, session)
                    if (session.hasMainPicture) {
                        wirelessConnectionProof.rendered(generation, session)
                        startupWatch.rendered(generation)
                    }
                    wirelessMediaGuard?.activate(session)
                    sessionListener.onSessionActive(session)
                    val ready = earlyTunnel
                    if (ready != null && ready.owner === session) {
                        earlyTunnel = null
                        if (ready.ticket == tunnelEpoch.get()) onWirelessTunnelReady(generation)
                    }
                }
            }

            override fun onSessionEnded(session: AirPlaySession) {
                if (isStaleWirelessRun(generation)) return
                observeWirelessDisconnect(generation, session, AirPlayDisconnectEvidence(
                    AirPlayDisconnectEvidence.Source.SESSION, AirPlayDisconnectEvidence.Reason.UNSPECIFIED_CLOSE,
                ))
                wirelessDisconnects?.end(generation, session)
                synchronized(sessionListener) {
                    if (isStaleWirelessRun(generation)) return
                    if (earlyMain === session) earlyMain = null
                    if (earlyTunnel?.owner === session) earlyTunnel = null
                    if (activeSession === session) wirelessTunnelReady.set(false)
                    wirelessConnectionProof.end(generation, session)
                    wirelessMediaGuard?.end(session)
                    sessionListener.onSessionEnded(session)
                }
            }

            override fun onDisconnectObserved(session: AirPlaySession?, evidence: AirPlayDisconnectEvidence) {
                observeWirelessDisconnect(generation, session, evidence)
            }

            override fun onVideoFrameRendered(session: AirPlaySession) {
                synchronized(sessionListener) {
                    if (isStaleWirelessRun(generation) || !session.acceptsStreams) return
                    if (activeSession !== session) {
                        if (activeSession == null && session.hasMainPicture) earlyMain = session
                        return
                    }
                    wirelessConnectionProof.rendered(generation, session)
                    startupWatch.rendered(generation)
                }
            }

            // Passed on explicitly: without these the car's video player never opened over Wi-Fi.
            override fun onRemoteControlMessage(session: AirPlaySession, streamId: Long, message: Map<String, Any?>) =
                sessionListener.onRemoteControlMessage(session, streamId, message)

            override fun onVideoPlaybackUiRequested(session: AirPlaySession) =
                sessionListener.onVideoPlaybackUiRequested(session)
        }

    private fun observeWirelessDisconnect(
        generation: Int,
        session: AirPlaySession?,
        evidence: AirPlayDisconnectEvidence,
    ) {
        if (isStaleWirelessRun(generation)) return
        val publish = onWirelessDisconnect ?: return
        // The callback queues metadata only. Avoid Android service and disk calls in transport callbacks.
        runCatching {
            wirelessDisconnects?.observe(generation, session, evidence) { id, connectedAt ->
                val elapsed = android.os.SystemClock.elapsedRealtime()
                WirelessDisconnectObservation(
                    id, generation, System.currentTimeMillis(), elapsed, (elapsed - connectedAt).coerceAtLeast(0),
                    evidence, config.wirelessHotspotMode, config.useGeelyFactoryHotspot, wirelessHotspotSnapshot,
                    wirelessHandoffRequested.get(), wirelessTunnelReady.get(), wirelessActiveReported.get(),
                    bluetoothSocket != null || bluetoothStream != null,
                )
            }?.let(publish)
        }
    }

    private fun reportTunnelLoss(generation: Int, ticket: Int, owner: AirPlaySession?, message: String) {
        val recorded = sessionEpoch.get()
        val current = {
            !isStaleWirelessRun(generation) && ticket == tunnelEpoch.get() && recorded == sessionEpoch.get()
        }
        if (!current() || owner?.acceptsStreams == false ||
            (owner != null && activeSession != null && activeSession !== owner)) return
        reportIfCurrent(CarPlayStatus.Failed(message, tunnelLost = true, tunnelCurrent = current), current)
    }

    private fun receiveTunnelReady(generation: Int, ticket: Int, owner: AirPlaySession?) {
        synchronized(sessionListener) {
            if (isStaleWirelessRun(generation) || ticket != tunnelEpoch.get() || owner?.acceptsStreams == false) return
            if (owner != null && activeSession !== owner) {
                // SETUP can finish while the old session is still active. Only a matching
                // RECORD can use the proof, provided the same tunnel is still attached.
                earlyTunnel = ReadyTunnel(ticket, owner)
                return
            }
            onWirelessTunnelReady(generation)
        }
    }

    private fun onWirelessTunnelReady(generation: Int) {
        if (
            closed ||
            phase != Phase.WIRELESS ||
            generation != wirelessGeneration.get()
        ) {
            return
        }
        wirelessTunnelReady.set(true)
        timing?.mark(ConnectionTimeline.Event.IAP2_TUNNEL_READY)
        wirelessConnectionProof.authenticated(generation)
        startupWatch.progress(generation, Step.TUNNEL)
        debugLog(
            "wireless iAP2 tunnel ready; " +
                "handoffRequested=${wirelessHandoffRequested.get()}",
        )
        maybeCompleteWirelessHandoff()
    }

    private fun maybeCompleteWirelessHandoff() {
        if (!wirelessHandoffRequested.get() || !wirelessTunnelReady.get()) return
        if (!wirelessActiveReported.compareAndSet(false, true)) return
        val generation = wirelessGeneration.get()
        Thread(
            {
                if (
                    closed ||
                    phase != Phase.WIRELESS ||
                    generation != wirelessGeneration.get()
                ) {
                    return@Thread
                }
                debugLog("wireless handoff ready; closing Bluetooth bootstrap transport")
                closeBluetoothBootstrapTransport()
                onStatus(CarPlayStatus.WirelessActive)
            },
            "xcertplay-wireless-handoff",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun armWirelessHandoffWatchdog(generation: Int) {
        mainHandler.postDelayed(
            {
                if (
                    closed ||
                    phase != Phase.WIRELESS ||
                    generation != wirelessGeneration.get() ||
                    !wirelessHandoffRequested.get() ||
                    wirelessActiveReported.get()
                ) {
                    return@postDelayed
                }
                debugLog("wireless handoff timed out waiting for tunnel iAP2 readiness")
                Thread(
                    {
                        if (
                            closed ||
                            phase != Phase.WIRELESS ||
                            generation != wirelessGeneration.get() ||
                            wirelessActiveReported.get()
                        ) {
                            return@Thread
                        }
                        if (wirelessConnectionProof.hasRenderedFrame(generation)) {
                            // Some iPhones/firmware combinations establish video but never
                            // request the type-130 iAP2 tunnel. Do not tear down a proven live
                            // CarPlay session just because that optional control channel did not
                            // arrive; that teardown causes the visible reconnect loop.
                            debugLog(
                                "wireless handoff tunnel iAP2 unavailable after first video frame; " +
                                    "preserving the active CarPlay session",
                            )
                            onStatus(CarPlayStatus.WirelessActive)
                            return@Thread
                        }
                        // H53 uses the last-progress timer and rechecks ownership at retry time.
                        if (config.useGeelyFactoryHotspot) return@Thread
                        closeWirelessStack()
                        fail(IOException("Wireless CarPlay handoff timed out waiting for tunnel iAP2"))
                    },
                    "xcertplay-wireless-handoff-timeout",
                ).apply {
                    isDaemon = true
                    start()
                }
            },
            WIRELESS_HANDOFF_TIMEOUT_MILLIS,
        )
    }

    private fun closeBluetoothBootstrapTransport() {
        val activeCsm = csm
        csm = null
        if (activeCsm != null) closeBestEffort("wireless CSM") { activeCsm.close() }

        val activeStream = bluetoothStream
        bluetoothStream = null
        if (activeStream != null) closeBestEffort("wireless RFCOMM stream") { activeStream.close() }

        val activeSocket = bluetoothSocket
        bluetoothSocket = null
        if (activeSocket != null) closeBestEffort("wireless Bluetooth socket") { activeSocket.close() }
    }

    private fun startIphone() {
        diagnosticRun.incrementAndGet()
        availabilityPollGeneration.incrementAndGet()
        phase = Phase.IPHONE
        reenumerationAttempts = 0
        lastUsbDiscoverySummary = null
        debugLog(
            "wired discovery 8600KernelDiscovery=${iphoneHost.supportsKernelDiscovery()} " +
                "api=${android.os.Build.VERSION.SDK_INT} board=${android.os.Build.BOARD} " +
                "display=${android.os.Build.DISPLAY}",
        )
        onStatus(CarPlayStatus.DiscoveringIphone)
        checkIphoneAvailability()
    }

    private fun checkIphoneAvailability() {
        checkIphoneAvailability(Phase.IPHONE)
    }

    /** Sysfs descriptor reads belong on the existing USB worker, including re-enumeration polls. */
    private fun checkIphoneAvailability(expectedPhase: Phase) {
        if (closed || phase != expectedPhase) return
        val generation = availabilityPollGeneration.get()
        try {
            executor.execute {
                if (closed || phase != expectedPhase || generation != availabilityPollGeneration.get()) return@execute
                val discovered = runCatching {
                    // Only initial discovery owns role/charging preparation. Never reset during
                    // Apple re-enumeration or after USBMUX/NCM has claimed the device.
                    if (expectedPhase == Phase.IPHONE && !iphoneHost.prepareWiredDiscovery()) null
                    else iphoneHost.discover().firstOrNull().also { device ->
                        if (expectedPhase == Phase.IPHONE) iphoneHost.initialDiscoveryResult(device != null)
                    }
                }
                mainHandler.post {
                    if (closed || phase != expectedPhase || generation != availabilityPollGeneration.get()) return@post
                    val summary = iphoneHost.discoverySummary() + " runtime=" + iphoneHost.runtimeSummary()
                    if (summary != lastUsbDiscoverySummary) {
                        lastUsbDiscoverySummary = summary
                        debugLog("wired USB discovery $summary")
                    }
                    val error = discovered.exceptionOrNull()
                    if (error != null) {
                        fail(error)
                        return@post
                    }
                    val device = discovered.getOrNull()
                    if (device == null) {
                        onStatus(if (expectedPhase == Phase.REENUMERATION) CarPlayStatus.WaitingForReenumeration else CarPlayStatus.WaitingForIphone)
                        scheduleAvailabilityPoll(expectedPhase) { checkIphoneAvailability(expectedPhase) }
                    } else {
                        debugLog(
                            "wired iPhone discovered vid=0x${device.vendorId.toString(16)} " +
                                "pid=0x${device.productId.toString(16)} source=" +
                                if (iphoneHost.usesOemBridge(device)) "8600-oem-bridge" else "android-usb",
                        )
                        availabilityPollGeneration.incrementAndGet()
                        requestIphonePermission(device)
                    }
                }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            if (!closed) fail(error)
        }
    }

    private fun requestIphonePermission(device: UsbDevice) {
        mainHandler.post { doRequestIphonePermission(device) }
    }

    private fun doRequestIphonePermission(device: UsbDevice) {
        if (closed) return
        try {
            when (val request = iphoneHost.requestPermission(device)) {
                is IphoneUsbHost.PermissionRequest.AlreadyGranted -> {
                    debugLog("wired iPhone USB permission already granted")
                    permissionGrant.set(false)
                    onIphonePermission(IphoneUsbHost.PermissionResult.Granted(request.device))
                }
                is IphoneUsbHost.PermissionRequest.Requested -> {
                    debugLog("wired iPhone USB permission requested")
                    permissionGrant.set(false)
                    onStatus(CarPlayStatus.RequestingIphonePermission)
                    pollIphonePermission(device)
                }
                is IphoneUsbHost.PermissionRequest.OemBridgeRoute -> {
                    debugLog("wired iPhone using 8600 OEM USB bridge; Android USB permission unchanged")
                    permissionGrant.set(false)
                    onIphonePermission(IphoneUsbHost.PermissionResult.Granted(request.device))
                }
            }
        } catch (error: Throwable) {
            fail(error)
        }
    }

    private fun onIphonePermission(result: IphoneUsbHost.PermissionResult) {
        when (result) {
            is IphoneUsbHost.PermissionResult.Granted -> {
                // The system broadcast and the polling fallback can both observe the grant.
                if (!permissionGrant.compareAndSet(false, true)) return
                debugLog("wired iPhone USB access ready source=" + if (iphoneHost.usesOemBridge(result.device)) "8600-oem-bridge" else "android-usb")
                permissionPollGeneration++
                when (phase) {
                    Phase.REENUMERATION, Phase.IPHONE -> {
                        // API 18 exposes the active USB layout only after opening a connection;
                        // inspect it off the main thread and keep the same re-enumeration policy.
                        val inspectionPhase = phase
                        val inspectionGeneration = availabilityPollGeneration.get()
                        executor.execute {
                            val configurationReady = try {
                                iphoneHost.hasCarPlayConfiguration(result.device)
                            } catch (error: Exception) {
                                debugLog("USB configuration inspection failed: ${error.message}")
                                if (iphoneHost.usesOemBridge(result.device)) {
                                    mainHandler.post {
                                        if (!closed && phase == inspectionPhase && inspectionGeneration == availabilityPollGeneration.get()) fail(error)
                                    }
                                    return@execute
                                }
                                false
                            }
                            mainHandler.post {
                                if (closed || phase != inspectionPhase || inspectionGeneration != availabilityPollGeneration.get()) return@post
                                connectionDiagnostic(
                                    "USB configuration ready=$configurationReady " +
                                        "api=${android.os.Build.VERSION.SDK_INT} " +
                                        "reenumerationAttempts=$reenumerationAttempts " +
                                        "action=${when {
                                            configurationReady -> "reuse-descriptors"
                                            reenumerationAttempts < MAXIMUM_REENUMERATION_ATTEMPTS -> "request-transition"
                                            else -> "reject-missing-configuration"
                                        }}",
                                )
                                if (configurationReady) {
                                    openDataPaths(result.device)
                                } else if (reenumerationAttempts < MAXIMUM_REENUMERATION_ATTEMPTS) {
                                    beginReenumeration(result.device)
                                } else {
                                    fail(
                                        IphoneUsbException.Protocol(
                                            "iPhone did not expose a complete CarPlay USB configuration",
                                        ),
                                    )
                                }
                            }
                        }
                    }
                    else -> Unit
                }
            }
            is IphoneUsbHost.PermissionResult.Denied -> {
                permissionGrant.set(true)
                onStatus(CarPlayStatus.Failed("iPhone USB permission was denied"))
            }
        }
    }

    /** Some Android builds grant the dialog without delivering the permission broadcast. */
    private fun pollIphonePermission(device: UsbDevice) {
        val generation = ++permissionPollGeneration
        val deadlineNanos = System.nanoTime() + PERMISSION_POLL_TIMEOUT_MILLIS * 1_000_000L
        val check = object : Runnable {
            override fun run() {
                if (closed || generation != permissionPollGeneration) return
                if (iphoneHost.hasAccess(device)) {
                    onIphonePermission(IphoneUsbHost.PermissionResult.Granted(device))
                    return
                }
                if (System.nanoTime() >= deadlineNanos) {
                    if (permissionGrant.compareAndSet(false, true)) {
                        onStatus(
                            CarPlayStatus.Failed(
                                "iPhone USB permission was not granted; tap Reconnect iPhone to retry",
                            ),
                        )
                    }
                    return
                }
                mainHandler.postDelayed(this, PERMISSION_POLL_INTERVAL_MILLIS)
            }
        }
        mainHandler.postDelayed(check, PERMISSION_POLL_INTERVAL_MILLIS)
    }

    private fun beginReenumeration(device: UsbDevice) {
        phase = Phase.REENUMERATION
        reenumerationAttempts += 1
        connectionDiagnostic("USB transition requested count=$reenumerationAttempts")
        onStatus(CarPlayStatus.SelectingConfiguration)
        val generation = availabilityPollGeneration.get()
        iphoneHost.requestCarPlayReenumerationAsync(device, executor) { transition ->
            mainHandler.post {
                if (closed || phase != Phase.REENUMERATION || generation != availabilityPollGeneration.get()) return@post
                when (transition) {
                    IphoneUsbHost.TransitionResult.ReenumerationRequested -> {
                        onStatus(CarPlayStatus.WaitingForReenumeration)
                        // A framework-filtered phone has no attach broadcast after mode switching.
                        if (iphoneHost.supportsKernelDiscovery()) {
                            scheduleAvailabilityPoll(Phase.REENUMERATION) { checkIphoneAvailability(Phase.REENUMERATION) }
                        }
                    }
                    is IphoneUsbHost.TransitionResult.Failed -> fail(transition.error)
                }
            }
        }
    }

    private fun onIphoneAttached(device: UsbDevice) {
        when (phase) {
            Phase.REENUMERATION, Phase.IPHONE -> {
                availabilityPollGeneration.incrementAndGet()
                if (iphoneHost.supportsRuntimeRecovery()) checkIphoneAvailability(phase)
                else requestIphonePermission(device)
            }
            else -> Unit
        }
    }

    private fun scheduleAvailabilityPoll(phase: Phase, check: () -> Unit) {
        val generation = availabilityPollGeneration.get()
        mainHandler.postDelayed(
            {
                if (
                    !closed &&
                    this.phase == phase &&
                    generation == availabilityPollGeneration.get()
                ) {
                    check()
                }
            },
            DEVICE_AVAILABILITY_POLL_INTERVAL_MILLIS,
        )
    }

    private fun openDataPaths(device: UsbDevice) {
        phase = Phase.DATAPATHS
        debugLog("wired opening iPhone USB data paths")
        onStatus(CarPlayStatus.SelectingConfiguration)
        onStatus(CarPlayStatus.OpeningDataPaths)
        iphoneHost.openIap2UsbSessionAsync(device, executor) { result ->
            when (result) {
                is IphoneUsbHost.Iap2SessionResult.Connected -> {
                    try {
                        if (closed || phase != Phase.DATAPATHS) {
                            result.session.close()
                            return@openIap2UsbSessionAsync
                        }
                        // USBMUX has now selected configuration 6. Protect that exact
                        // enumeration before NCM opens, without blocking configuration selection.
                        iphoneHost.protectWiredSession(device) { error ->
                            mainHandler.post { if (!closed) fail(error) }
                        }
                        if (closed) {
                            iphoneHost.stopRuntimeRecovery()
                            result.session.close()
                            return@openIap2UsbSessionAsync
                        }
                        val ncm = openNcm(device)
                        runStack(result.session, ncm)
                    } catch (error: Throwable) {
                        result.session.close()
                        fail(error)
                    }
                }
                is IphoneUsbHost.Iap2SessionResult.Failed -> fail(result.error)
            }
        }
    }

    private fun openNcm(device: UsbDevice): WiredNcmTransport {
        val connection = iphoneHost.openConnection(device)
            ?: throw IphoneUsbException.DeviceUnavailable("Could not open the iPhone NCM connection")
        var bridgeOwnsConnection = false
        try {
            val layout = IphoneCarPlayConfiguration.readLayout(device, connection)
            val configuration = IphoneCarPlayConfiguration.find(device)
            val configurationId = configuration?.let(com.shilapi.xcertplay.compat.UsbCompat::configurationId)
                ?: layout.configurationId.takeIf { it > 0 }
                ?: throw IphoneUsbException.Protocol(
                    "iPhone exposes no active CarPlay USB configuration (layout=${layout.describe()})",
                )
            // USBMUX is already claimed on another fd. Never reset configuration here:
            // it can invalidate the existing session and kernel interface bookkeeping.
            val activeId = com.shilapi.xcertplay.transport.UsbDeviceLayoutReader.activeConfigurationId(connection)
            com.shilapi.xcertplay.transport.NcmConfigurationGuard.requireActive(activeId, configurationId)
            connectionDiagnostic("NCM configuration confirmed=$activeId action=keep-usbmux-configuration")
            val selectedLayout = IphoneCarPlayConfiguration.readLayout(device, connection)
            val function = if (configuration != null) {
                NcmFunctionDiscovery.find(configuration, selectedLayout)
            } else {
                NcmFunctionDiscovery.find(selectedLayout)
            } ?: throw IphoneUsbException.Protocol("iPhone configuration does not expose an NCM function")
            debugLog(
                "ncm config=$configurationId control=${function.control.id}/${function.controlAlternate}" +
                    " data=${function.data.id}/${function.dataAlternate}" +
                    " status=${function.statusIn?.address?.let { "0x${it.toString(16)}" } ?: "none"}" +
                    " in=0x${function.bulkIn.address.toString(16)} out=0x${function.bulkOut.address.toString(16)}",
            )
            if (GeelyKernelNcmLink.isEnabled(appContext)) {
                // Keep cdc_ncm bound to control/data. The temporary descriptor fd owns no interface.
                return WiredNcmTransport.Kernel(
                    GeelyKernelNcmLink.open(appContext, device, function, connection.rawDescriptors, ::connectionDiagnostic),
                )
            }
            return WiredNcmTransport.Usbfs(
                NcmUsbBridge.open(connection, function, ::debugLog).also { bridgeOwnsConnection = true },
            )
        } finally {
            if (!bridgeOwnsConnection) connection.close()
        }
    }

    private fun runStack(usbSession: Iap2UsbSession, ncm: WiredNcmTransport) {
        phase = Phase.CONTROL
        var ncmOwnedLocally = true
        try {
            if (closed) return
            val mux = Iap2UsbMuxHost.open(usbSession, onDiagnostic = ::connectionDiagnostic)
            this.mux = mux
            debugLog("wired USBMUX host opened")
            onStatus(CarPlayStatus.Pairing)
            val pairingClient = LockdownPairingClient(mux)
            val savedPairRecord = loadPairRecord()
            var pairRecord = savedPairRecord ?: pairNewRecord(pairingClient)
            debugLog(
                if (savedPairRecord != null) {
                    "wired using saved Lockdown pair record"
                } else {
                    "wired created a new Lockdown pair record"
                },
            )
            onStatus(CarPlayStatus.ConnectingControl)
            val carKitClient = LockdownCarKitClient(mux)
            // H52 production path: no phone syslog relay on the live USB transport.
            val carkit = try {
                carKitClient.open(pairRecord, config.label)
            } catch (error: Throwable) {
                val rejection = rejectedPairRecordError(error)
                if (savedPairRecord == null || rejection == null) throw error
                debugLog("saved Lockdown pair record rejected by Lockdown error=$rejection; clearing and pairing again")
                clearPairRecord()
                pairRecord = pairNewRecord(pairingClient)
                carKitClient.open(pairRecord, config.label)
            }
            debugLog("wired com.apple.carkit.service stream opened")
            // Lab transport diagnostics: packet headers only, never certificate or challenge data.
            fun wireSummary(bytes: ByteArray): String {
                if (bytes.size < 9 || bytes[0].toInt() and 0xff != 0xff ||
                    bytes[1].toInt() and 0xff != 0x5a) return "bytes=${bytes.size}"
                fun value(index: Int) = bytes[index].toInt() and 0xff
                return "bytes=${bytes.size} length=${(value(2) shl 8) or value(3)} " +
                    "flags=${value(4)} seq=${value(5)} ack=${value(6)} session=${value(7)}"
            }
            val tracedCarkit = object : com.shilapi.xcertplay.transport.BlockingDuplexByteStream {
                private val io = ConnectionIoDiagnostics(::connectionDiagnostic)
                override fun send(data: ByteArray) {
                    val started = System.nanoTime()
                    var result = ConnectionIoDiagnostics.Result.FAILED
                    try {
                        debugLog("wired link TX begin ${wireSummary(data)}")
                        // Bound each TLS write while diagnosing the stalled certificate transfer.
                        for (offset in data.indices step 256) {
                            carkit.send(data.copyOfRange(offset, minOf(offset + 256, data.size)))
                        }
                        debugLog("wired link TX completed bytes=${data.size}")
                        result = ConnectionIoDiagnostics.Result.COMPLETED
                    } finally {
                        io.record(ConnectionIoDiagnostics.Operation.WRITE, result, elapsedMillis(started))
                    }
                }
                override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
                    val started = System.nanoTime()
                    var result = ConnectionIoDiagnostics.Result.FAILED
                    try {
                        return carkit.recv(maxBytes, timeoutMillis).also { bytes ->
                            result = when {
                                bytes == null -> ConnectionIoDiagnostics.Result.TIMED_OUT
                                bytes.isEmpty() -> ConnectionIoDiagnostics.Result.ENDED
                                else -> ConnectionIoDiagnostics.Result.COMPLETED
                            }
                            if (bytes != null) debugLog("wired link RX ${wireSummary(bytes)}")
                        }
                    } finally {
                        io.record(ConnectionIoDiagnostics.Operation.READ, result, elapsedMillis(started))
                    }
                }
                override fun close() {
                    try { carkit.close() } finally { io.finish() }
                }
            }
            val csm = Iap2Session.open(
                tracedCarkit,
                traceContext = "wired",
                onTrace = ::debugLog,
                onArtwork = ::onArtworkTransfer,
            )
            this.csm = csm
            debugLog("wired iAP2 CSM channel opened")

            val ncmHostMac = ncm.hostMac ?: config.hostMac
            debugLog("ncm using hostMac=${ncmHostMac.macString()}")
            if (!attachWiredNetwork(ncm, ncmHostMac)) {
                throw IphoneUsbException.DeviceUnavailable("Could not attach the wired AirPlay transport")
            }
            ncmOwnedLocally = false
            debugLog("wired ${if (ncm is WiredNcmTransport.Kernel) "kernel NCM" else "NCM/VPN"} AirPlay transport attached")
            if (closed) {
                vpnService?.detach()
                return
            }

            val mfi = mfiSession?.client
                ?: throw IphoneUsbException.DeviceUnavailable("MFi coprocessor client is unavailable")
            val advertisedAddress = if (ncm is WiredNcmTransport.Kernel) {
                val bound = vpnService?.boundAddress()
                    ?: throw IphoneUsbException.DeviceUnavailable("Kernel USB AirPlay server has no bound address")
                hostAddressText(bound)
            } else config.linkLocal
            val endpoint = Iap2WiredCarPlayEndpoint(
                ipv6Addresses = listOf(advertisedAddress),
                airPlayPort = vpnService?.boundPort() ?: airPlayConfig.port,
                publicKey = identity.publicKeyHex,
                sourceVersion = airPlayConfig.sourceVersion,
                deviceIdentifier = ncmHostMac.macString(),
            )
            onStatus(CarPlayStatus.RunningControl)
            debugLog("wired iAP2 control starting")
            val attachedVpn = vpnService
            val attachedGeneration = attachedVpn?.startupGeneration()
            val result = Iap2WiredControlClient(csm, Iap2MfiAuthenticationClient(mfi)).run(
                identification = config.identification,
                endpoint = endpoint,
                availableCurrentMilliAmps = config.availableCurrentMilliAmps,
                timeoutMillis = controlLoopTimeoutMillis(),
                locationProvider = locationProvider,
                vehicleStatusProvider = vehicleStatusProvider,
                onIncoming = newRouteReceiver(),
                onProgress = { message -> debugLog("wired $message") },
                mediaStartupState = {
                    com.shilapi.xcertplay.transport.WiredMediaStartupState(
                        outputReady = ncm.isOutputReady(),
                        tcpAccepted = closed || attachedGeneration == null ||
                            attachedVpn.hasAcceptedConnection(attachedGeneration) != false,
                    )
                },
                expireMediaStartup = {
                    !closed && attachedGeneration != null &&
                        attachedVpn.expireStartupIfPending(attachedGeneration)
                },
            )
            if (result.terminal == Iap2WiredControlTerminal.NO_MEDIA_TCP) {
                // The attachment owner already atomically expired it and notified transport loss.
                return
            }
            onStatus(
                when (result.terminal) {
                    Iap2WiredControlTerminal.TIMED_OUT -> CarPlayStatus.ControlEnded
                    Iap2WiredControlTerminal.NO_MEDIA_TCP -> CarPlayStatus.ControlEnded
                    Iap2WiredControlTerminal.CHANNEL_CLOSED ->
                        CarPlayStatus.Failed("CarPlay control channel closed")
                },
            )
        } catch (error: Throwable) {
            debugLog("wired bring-up failed", error)
            if (!ncmOwnedLocally) vpnService?.detach()
            fail(error)
        } finally {
            if (ncmOwnedLocally) ncm.close()
        }
    }

    private fun pairNewRecord(client: LockdownPairingClient): LockdownPairRecord =
        client.pair(
            label = config.label,
            hostId = hostId,
            systemBuid = systemBuid,
            totalTimeoutMillis = PAIR_TIMEOUT_MILLIS,
            isCancelled = { closed },
        ).pairRecord.also(savePairRecord)

    private fun rejectedPairRecordError(error: Throwable): String? {
        var cause: Throwable? = error
        while (cause != null) {
            val message = cause.message.orEmpty()
            if (message.contains("InvalidPairRecord", ignoreCase = true)) return "InvalidPairRecord"
            if (message.contains("InvalidHostID", ignoreCase = true)) return "InvalidHostID"
            cause = cause.cause
        }
        return null
    }

    private fun isBluetoothHandoffCommand(type: String): Boolean =
        type.equals("disableBluetooth", ignoreCase = true) ||
            type.equals("disable-bluetooth", ignoreCase = true)

    private fun startWirelessHotspot(generation: Int): WirelessHotspotInfo {
        val hotspotMode = config.wirelessHotspotMode
        val factoryAp = if (config.useGeelyFactoryHotspot) {
            if (isStaleWirelessRun(generation)) throw IOException("Wireless hotspot start cancelled")
            timing?.mark(ConnectionTimeline.Event.FACTORY_AP_BEGIN)
            val startedAt = android.os.SystemClock.elapsedRealtime()
            val result = CarHotspotTools.startGeelyFactory(appContext) { isStaleWirelessRun(generation) }
            val elapsedMs = android.os.SystemClock.elapsedRealtime() - startedAt
            if (result !is CarHotspotStartResult.Failure && !isStaleWirelessRun(generation)) {
                timing?.mark(ConnectionTimeline.Event.FACTORY_AP_READY)
            }
            when (result) {
                is CarHotspotStartResult.AlreadyEnabled -> result.configuration.also {
                    Log.i("DiPlayGeelyWifi", "factory AP already enabled elapsedMs=$elapsedMs")
                }
                is CarHotspotStartResult.Enabled -> result.configuration.also {
                    Log.i("DiPlayGeelyWifi", "factory AP enabled elapsedMs=$elapsedMs")
                }
                is CarHotspotStartResult.Failure -> {
                    Log.w("DiPlayGeelyWifi", "factory AP failed reason=${result.reason} elapsedMs=$elapsedMs")
                    throw IOException("Geely factory hotspot failed: ${result.reason}")
                }
            }
        } else null
        if (isStaleWirelessRun(generation)) throw IOException("Wireless hotspot start cancelled")
        if (factoryAp == null && hotspotMode == WirelessHotspotMode.MANUAL &&
            com.shilapi.xcertplay.network.CarHotspotStatus.isEnabled(appContext) == false
        ) {
            throw IOException("The car hotspot is off. Turn it on in the car settings and connect again.")
        }
        val manager: WirelessHotspotManager = when (hotspotMode) {
            WirelessHotspotMode.WIFI_P2P -> WifiP2pGroupManager(appContext, ::debugLog)
            WirelessHotspotMode.LOCAL_ONLY_HOTSPOT -> LocalOnlyHotspotManager(appContext, ::debugLog)
            WirelessHotspotMode.MANUAL -> ManualHotspotManager(
                context = appContext,
                ssid = factoryAp?.ssid ?: config.manualHotspotSsid
                    ?: throw IOException("Manual hotspot SSID is not configured"),
                passphrase = factoryAp?.passphrase ?: config.manualHotspotPassphrase.orEmpty(),
                band = if (factoryAp != null) ManualHotspotBand.AUTO else config.manualHotspotBand,
                channel = if (factoryAp != null) 0 else config.manualHotspotChannel,
                security = factoryAp?.security ?: config.manualHotspotSecurity,
                onDiagnostic = ::debugLog,
                geelyFactoryAp = factoryAp != null,
            )
        }
        hotspot = manager
        val timeoutMillis = if (hotspotMode == WirelessHotspotMode.WIFI_P2P) {
            WIFI_P2P_START_TIMEOUT_MILLIS
        } else {
            HOTSPOT_START_TIMEOUT_MILLIS
        }
        return try {
            manager.start(timeoutMillis)
        } catch (failure: Exception) {
            if (hotspot === manager) hotspot = null
            closeBestEffort(hotspotMode.name) { manager.close() }
            if (isStaleWirelessRun(generation)) throw failure
            throw IOException(
                "Could not establish ${hotspotMode.name} hotspot: " +
                    (failure.message ?: failure.javaClass.simpleName),
                failure,
            )
        }
    }

    private fun isStaleWirelessRun(generation: Int): Boolean =
        closed || phase != Phase.WIRELESS || generation != wirelessGeneration.get()

    private fun selectWirelessBluetoothDevice(adapter: BluetoothAdapter): BluetoothDevice {
        val bonded = adapter.bondedDevices.orEmpty()
        config.wirelessBluetoothDeviceAddress?.let { selected ->
            return bonded.firstOrNull { it.address.equals(selected, ignoreCase = true) }
                ?: throw IOException("The selected iPhone is no longer paired. Choose it again in DiPlay.")
        }
        val iPhones = bonded.filter { device ->
            device.name?.contains("iPhone", ignoreCase = true) == true
        }
        val directlyConnectedIPhones = iPhones.filter(::isBluetoothDeviceConnected)
        Log.i(
            IphoneCarPlayConfiguration.TAG,
            "wireless Bluetooth bondedIPhones=${iPhones.size} " +
                "directlyConnected=${directlyConnectedIPhones.size}",
        )
        val connectedIPhones = if (directlyConnectedIPhones.isNotEmpty()) {
            directlyConnectedIPhones
        } else {
            val connectedAddresses = connectedBluetoothDevices(adapter).mapTo(mutableSetOf()) {
                it.address
            }
            iPhones.filter { it.address in connectedAddresses }
        }
        if (connectedIPhones.size == 1) return connectedIPhones.single()
        if (connectedIPhones.size > 1) {
            throw IOException(
                "Multiple connected iPhones found: " +
                    connectedIPhones.joinToString { "${it.name ?: "iPhone"} (${it.address})" },
            )
        }
        if (iPhones.size == 1) return iPhones.single()
        if (iPhones.size > 1) {
            throw IOException(
                "Multiple bonded iPhones found and none is currently connected; " +
                    "connect one iPhone and retry",
            )
        }
        if (bonded.size == 1) return bonded.single()
        throw IOException(
            "No unambiguous bonded iPhone found; pair one iPhone and retry",
        )
    }

    private fun connectBluetoothSocket(socket: BluetoothSocket, address: String) {
        val result = AtomicReference<Throwable?>()
        val connected = CountDownLatch(1)
        Thread(
            {
                try {
                    socket.connect()
                } catch (error: Throwable) {
                    result.set(error)
                } finally {
                    connected.countDown()
                }
            },
            "wireless-rfcomm-connect",
        ).apply {
            isDaemon = true
            start()
        }
        val completed = try {
            connected.await(RFCOMM_CONNECT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            runCatching { socket.close() }
            throw IOException("Interrupted while connecting RFCOMM to $address", error)
        }
        if (!completed) {
            debugLog(
                "wireless RFCOMM connect timed out after " +
                    "${RFCOMM_CONNECT_TIMEOUT_MILLIS}ms address=$address",
            )
            runCatching { socket.close() }
            throw IOException(
                "Timed out after ${RFCOMM_CONNECT_TIMEOUT_MILLIS}ms connecting RFCOMM to $address",
            )
        }
        when (val failure = result.get()) {
            null -> Unit
            is IOException -> throw failure
            else -> throw IOException("Could not connect RFCOMM to $address", failure)
        }
    }

    /** Reads cached service metadata only; it does not start/cancel discovery or require SCAN. */
    private fun logBluetoothConnectionSnapshot(device: BluetoothDevice, point: String) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                com.shilapi.xcertplay.compat.ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                connectionDiagnostic("Bluetooth snapshot point=$point unavailable reason=connect-permission")
                return
            }
            val uuids = device.uuids
            val service = UUID.fromString(IAP2_IPHONE_UUID)
            connectionDiagnostic(
                "Bluetooth snapshot point=$point enabled=${bluetoothAdapter?.isEnabled} " +
                    "bondState=${device.bondState} cachedServiceCount=${uuids?.size ?: "unknown"} " +
                    "cachedIap2Service=${uuids?.any { it.uuid == service } ?: "unknown"}",
            )
        } catch (error: RuntimeException) {
            connectionDiagnostic("Bluetooth snapshot point=$point unavailable failureClass=${diagnosticFailureClass(error)}")
        }
    }

    private fun closeWirelessStack(service: CarPlayVpnService? = vpnService) {
        wirelessDisconnects?.clear()
        wirelessHotspotSnapshot = null
        val mediaGuard = wirelessMediaGuard
        wirelessMediaGuard = null
        wirelessConnectionProof.clear()
        media.setIapTunnelHandler(null)
        val activeTunnel = synchronized(this) {
            tunnelEpoch.incrementAndGet()
            earlyTunnel = null
            earlyMain = null
            wirelessTunnelChannel.also { wirelessTunnelChannel = null }
        }
        if (activeTunnel != null) closeBestEffort("tunneled iAP2 link") { activeTunnel.close() }

        closeBluetoothBootstrapTransport()

        val activeBonjour = bonjour
        bonjour = null
        if (activeBonjour != null) closeBestEffort("Bonjour") { activeBonjour.close() }

        val activeHotspot = hotspot
        hotspot = null
        if (activeHotspot != null) closeBestEffort("wireless hotspot") { activeHotspot.close() }
        wirelessIdentification = null
        wirelessAirPlayEndpoint = null
        wirelessHandoffRequested.set(false)
        wirelessTunnelReady.set(false)
        wirelessActiveReported.set(false)

        if (service != null) closeBestEffort("AirPlay service") { service.detach() }
        if (mediaGuard != null) closeBestEffort("wireless Bluetooth media restoration") { mediaGuard.close() }
    }

    private fun isBluetoothDeviceConnected(device: BluetoothDevice): Boolean = try {
        val method = BluetoothDevice::class.java.getMethod("isConnected")
        method.invoke(device) as? Boolean == true
    } catch (error: Exception) {
        false
    } catch (error: RuntimeException) {
        Log.w(IphoneCarPlayConfiguration.TAG, "Could not read Bluetooth connection state", error)
        false
    }

    private fun connectedBluetoothDevices(adapter: BluetoothAdapter): Set<BluetoothDevice> =
        buildSet {
            addAll(connectedBluetoothDevices(adapter, BluetoothProfile.HEADSET, BluetoothHeadset::class.java))
            addAll(connectedBluetoothDevices(adapter, BluetoothProfile.A2DP, BluetoothA2dp::class.java))
        }

    private fun <T : BluetoothProfile> connectedBluetoothDevices(
        adapter: BluetoothAdapter,
        profile: Int,
        profileClass: Class<T>,
    ): Set<BluetoothDevice> {
        val latch = CountDownLatch(1)
        val devices = java.util.Collections.synchronizedSet(mutableSetOf<BluetoothDevice>())
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profileId: Int, proxy: BluetoothProfile) {
                try {
                    if (profileClass.isInstance(proxy)) {
                        devices.addAll(proxy.connectedDevices.orEmpty())
                    }
                } catch (error: SecurityException) {
                    Log.w(IphoneCarPlayConfiguration.TAG, "Could not read connected Bluetooth devices", error)
                } finally {
                    adapter.closeProfileProxy(profileId, proxy)
                    latch.countDown()
                }
            }

            override fun onServiceDisconnected(profileId: Int) {
                latch.countDown()
            }
        }
        if (!adapter.getProfileProxy(appContext, listener, profile)) return emptySet()
        if (!latch.await(3, TimeUnit.SECONDS)) {
            Log.w(IphoneCarPlayConfiguration.TAG, "Timed out reading Bluetooth profile $profile")
        }
        return synchronized(devices) { devices.toSet() }
    }

    @Suppress("DEPRECATION")
    private fun accessoryBluetoothMac(adapter: BluetoothAdapter): String {
        val address = try {
            adapter.address
        } catch (_: SecurityException) {
            null
        }
        val settingsAddress = try {
            Settings.Secure.getString(appContext.contentResolver, "bluetooth_address")
        } catch (_: SecurityException) {
            null
        }
        return listOfNotNull(address, settingsAddress)
            .firstOrNull {
                BLUETOOTH_ADDRESS.matches(it) &&
                    !it.equals(ADAPTER_ADDRESS_PLACEHOLDER, ignoreCase = true)
            }
            ?: airPlayConfig.btMac
    }

    private fun hostAddressText(address: InetAddress): String {
        val text = address.hostAddress?.substringBefore('%')
        if (text.isNullOrBlank()) {
            throw IOException("LocalOnlyHotspot host address is unavailable")
        }
        return text
    }

    private fun closeBestEffort(name: String, close: () -> Unit): Boolean {
        val started = System.nanoTime()
        var completed = false
        try {
            close()
            completed = true
        } catch (error: Throwable) {
            debugLog("$name teardown failed", error)
        } finally {
            connectionDiagnostic("teardown resource=$name completed=$completed elapsedMs=${elapsedMillis(started)}")
        }
        return completed
    }

    private fun controlLoopTimeoutMillis(): Long = when {
        config.transport == CarPlayTransport.WIRED -> Iap2WiredControlClient.NO_TIMEOUT_MILLIS
        config.locationReportingEnabled -> LOCATION_CONTROL_LOOP_TIMEOUT_MILLIS
        else -> CONTROL_LOOP_TIMEOUT_MILLIS
    }

    private fun attachWiredNetwork(ncm: WiredNcmTransport, hostMac: ByteArray): Boolean {
        onStatus(CarPlayStatus.AttachingNetwork)
        val service = awaitVpnService() ?: run {
            debugLog("wired VPN service bind failed")
            ncm.close()
            return false
        }
        debugLog("wired service bound; attaching ${if (ncm is WiredNcmTransport.Kernel) "kernel" else "VPN"} NCM transport")
        val result = try {
            when (ncm) {
                is WiredNcmTransport.Usbfs -> service.attach(
                    ncm = ncm.pipe, linkLocal = config.linkLocal, hostMac = hostMac,
                    config = airPlayConfig, identity = identity, pairings = pairings,
                    mfi = mfiSession?.client, listener = sessionListener, media = wiredMedia,
                )
                is WiredNcmTransport.Kernel -> service.attachKernelNcm(
                    link = ncm.link, bindAddress = ncm.link.awaitAddress({ closed }),
                    config = airPlayConfig, identity = identity, pairings = pairings,
                    mfi = mfiSession?.client, listener = sessionListener, media = wiredMedia,
                )
            }
        } catch (error: Throwable) {
            ncm.close()
            onStatus(CarPlayStatus.Failed(error.message ?: error.javaClass.simpleName))
            return false
        }
        return when (result) {
            CarPlayVpnService.AttachResult.Started -> {
                debugLog("wired VPN/NCM transport attach result=started")
                true
            }
            CarPlayVpnService.AttachResult.AlreadyStarted -> {
                debugLog("wired VPN/NCM transport attach result=already-started")
                ncm.close()
                false
            }
            is CarPlayVpnService.AttachResult.Failed -> {
                debugLog("wired VPN/NCM transport attach result=failed ${result.message}")
                ncm.close()
                onStatus(CarPlayStatus.Failed(result.message))
                false
            }
        }
    }

    private fun ByteArray.macString(): String =
        joinToString(":") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun awaitVpnService(): CarPlayVpnService? {
        vpnService?.let { return it }
        bindVpn()
        if (closed) return null
        return try {
            if (vpnLatch.await(VPN_CONNECT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) vpnService else null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    @Synchronized
    private fun bindVpn() {
        if (closed || vpnBound) return
        // A speculative bind rejected during boot may be retried at the normal attach point.
        vpnLatch = CountDownLatch(1)
        vpnBound = true
        try {
            val intent = Intent(appContext, CarPlayVpnService::class.java)
            if (!appContext.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)) {
                vpnBound = false
                vpnLatch.countDown()
            }
        } catch (_: Throwable) {
            vpnBound = false
            vpnLatch.countDown()
        }
    }

    @Synchronized
    private fun unbindVpn() {
        vpnLatch.countDown()
        if (!vpnBound) return
        vpnBound = false
        try {
            appContext.unbindService(serviceConnection)
        } catch (_: Exception) {
            // The service may have already been unbound.
        }
        vpnService = null
    }

    private fun closeReceivers() {
        listOfNotNull(permissionCloseable, attachCloseable, ch341PermissionCloseable).forEach {
            try {
                it.close()
            } catch (_: Exception) {
                // Receiver is already unregistered.
            }
        }
        permissionCloseable = null
        attachCloseable = null
        ch341PermissionCloseable = null
    }

    private fun closeMfiSession() {
        val session = mfiSession
        mfiSession = null
        if (session != null) {
            executor.execute {
                try {
                    session.close()
                } catch (_: Exception) {
                    // Best effort.
                }
            }
        }
    }

    private fun fail(error: Throwable) {
        if (closed) return
        timing?.end(ConnectionTimeline.Outcome.FAILED, diagnosticFailureClass(error))
        if (config.transport == CarPlayTransport.WIRED) iphoneHost.stopChargeGuard()
        onStatus(CarPlayStatus.Failed(error.message ?: error.javaClass.simpleName,
            generateSequence(error) { it.cause }.any { it is com.shilapi.xcertplay.network.P2pResetRequiredException }))
    }

    private fun debugLog(message: String) {
        if (!RuntimeDiagnostics.enabled()) return

        Log.i(IphoneCarPlayConfiguration.TAG, message)
        try {
            uiListener?.onDebugLog(message)
        } catch (error: Exception) {
            Log.w(IphoneCarPlayConfiguration.TAG, "debug log callback failed", error)
        }
    }

    private fun connectionDiagnostic(message: String) {
        if (!RuntimeDiagnostics.enabled()) return

        try {
            // The redactor reserves "PHONE " for private phone-side log captures.
            val diagnosticPhase = if (phase == Phase.IPHONE) "USB_DISCOVERY" else phase.name
            debugLog("$CONNECTION_DIAGNOSTIC_PREFIX attempt=$diagnosticAttempt run=${diagnosticRun.get()} phase=$diagnosticPhase controllerAgeMs=${elapsedMillis(diagnosticStartedNs)} $message")
            // Forensics: non-blocking enqueue (no-op when no runtime is installed).
            com.shilapi.xcertplay.forensics.ForensicsHub.connectionEvent("phase=$diagnosticPhase controllerAgeMs=${elapsedMillis(diagnosticStartedNs)} $message")
        } catch (_: Exception) {
            // Optional diagnostics must not change transport or shutdown behavior.
        }
    }

    private fun diagnosticFailureClass(error: Throwable): String =
        error.javaClass.simpleName.take(80).replace(Regex("[^A-Za-z0-9_$]"), "?")

    private fun elapsedMillis(startedNanos: Long): Long =
        ((System.nanoTime() - startedNanos) / 1_000_000L).coerceAtLeast(0)

    private fun debugLog(message: String, error: Throwable) {
        if (!RuntimeDiagnostics.enabled()) return

        Log.w(IphoneCarPlayConfiguration.TAG, message, error)
        try {
            uiListener?.onDebugLog(
                "$message: ${error.message ?: error.javaClass.simpleName}",
            )
        } catch (callbackError: Exception) {
            Log.w(IphoneCarPlayConfiguration.TAG, "debug log callback failed", callbackError)
        }
    }

    private fun onStatus(status: CarPlayStatus) = reportIfCurrent(status) { true }

    private fun reportIfCurrent(status: CarPlayStatus, current: () -> Boolean) {
        if (closed) return
        // Recorded here, on the reporting thread: the main-thread observation below includes UI queueing.
        status.timingEvent()?.let { timing?.mark(it) }
        if (status is CarPlayStatus.Failed && !status.startupStalled && !status.tunnelLost) {
            timing?.end(ConnectionTimeline.Outcome.FAILED, "status")
        }
        mainHandler.post {
            if (status is CarPlayStatus.Failed && status.startupStalled && !isStartupStalled()) return@post
            val provisional = status is CarPlayStatus.Failed && (status.startupStalled || status.tunnelLost)
            if (!closed && current() && (provisional || status != lastReportedStatus)) {
                lastReportedStatus = status
                lastStatusCurrent = if (status is CarPlayStatus.Failed && status.startupStalled) {
                    ::isStartupStalled
                } else current
                val observedAtNs = System.nanoTime()
                val previousStageMs = ((observedAtNs - lastStatusObservedNs) / 1_000_000L).coerceAtLeast(0)
                lastStatusObservedNs = observedAtNs
                connectionDiagnostic("stage=${status.javaClass.simpleName} previousStageObservedMs=$previousStageMs")
                uiListener?.onDebugLog(status.debugLogMessage())
                uiStatusReporter?.invoke(status)
            }
        }
    }

    private fun CarPlayStatus.debugLogMessage(): String = when (this) {
        CarPlayStatus.DiscoveringMfi ->
            "STEP mfi/start: preparing the configured MFi authentication provider"
        CarPlayStatus.WaitingForMfi ->
            "STEP mfi/wait: MFi coprocessor not present; polling"
        CarPlayStatus.RequestingMfiPermission ->
            "STEP mfi/permission: requesting CH341 USB access"
        CarPlayStatus.MfiReady ->
            "STEP mfi/ready: MFi authentication provider is ready"
        CarPlayStatus.StartingHotspot ->
            "STEP wifi/ap: starting the wireless CarPlay access point"
        is CarPlayStatus.HotspotReady ->
            "STEP wifi/ap-ready: backend=$backend ssid=$ssid band=$band " +
                "channel=$channel bssid=$bssid address=$address"
        CarPlayStatus.WaitingForPairedIphone ->
            "STEP bt/select: waiting for a paired or connected iPhone"
        CarPlayStatus.ConnectingBluetooth ->
            "STEP bt/rfcomm: connecting to the iPhone iAP2 RFCOMM service"
        CarPlayStatus.BluetoothReady -> "STEP bt/ready: Bluetooth byte transport confirmed; opening iAP2 link"
        CarPlayStatus.WirelessIdentified -> "STEP iap2/identified: identification accepted; waiting for authentication"
        CarPlayStatus.WirelessAuthenticated -> "STEP iap2/authenticated: authentication accepted"
        CarPlayStatus.WaitingForWifiJoin -> "STEP wifi/config-queued: configuration queued; Wi-Fi join and AirPlay session not yet confirmed"
        CarPlayStatus.RunningWireless ->
            "STEP iap2/wireless: Bluetooth control loop running"
        CarPlayStatus.WirelessActive ->
            "STEP handoff/complete: tunnel iAP2 ready; Bluetooth bootstrap released"
        CarPlayStatus.DiscoveringIphone ->
            "STEP usb/discover: searching for an iPhone USB device"
        CarPlayStatus.WaitingForIphone ->
            "STEP usb/wait: iPhone USB device not present; polling"
        CarPlayStatus.RequestingIphonePermission ->
            "STEP usb/permission: requesting USB access to the iPhone"
        CarPlayStatus.WaitingForReenumeration ->
            "STEP usb/reenum: waiting for the CarPlay USB configuration"
        CarPlayStatus.SelectingConfiguration ->
            "STEP usb/config: selecting the iPhone CarPlay configuration"
        CarPlayStatus.OpeningDataPaths ->
            "STEP usb/data: opening iAP2 and NCM USB data paths"
        CarPlayStatus.Pairing ->
            "STEP lockdown/pair: loading or creating the pairing record"
        CarPlayStatus.ConnectingControl ->
            "STEP lockdown/carkit: opening com.apple.carkit.service"
        CarPlayStatus.AttachingNetwork ->
            "STEP network/attach: attaching the AirPlay network transport"
        CarPlayStatus.RunningControl ->
            "STEP iap2/wired: wired iAP2 control loop running"
        CarPlayStatus.ControlEnded ->
            "STEP control/end: the control window ended"
        is CarPlayStatus.Failed ->
            "ERROR $message"
    }

    companion object {
        const val CONNECTION_DIAGNOSTIC_PREFIX = "CONNECTION_DIAGNOSTIC"
        private val diagnosticAttempts = AtomicInteger()
        private const val IAP2_IPHONE_UUID = "00000000-deca-fade-deca-deafdecacafe"
        private const val MAIN_SCREEN_STREAM_TYPE = 110
        private const val HOTSPOT_START_TIMEOUT_MILLIS = 60_000L
        private const val WIFI_P2P_START_TIMEOUT_MILLIS = 20_000L
        private const val PAIR_TIMEOUT_MILLIS = 5 * 60_000L
        private const val VPN_CONNECT_TIMEOUT_MILLIS = 10_000L
        private const val CONTROL_LOOP_TIMEOUT_MILLIS = 5 * 60_000L
        private const val LOCATION_CONTROL_LOOP_TIMEOUT_MILLIS = 24 * 60 * 60 * 1_000L
        private const val PERMISSION_POLL_INTERVAL_MILLIS = 500L
        private const val PERMISSION_POLL_TIMEOUT_MILLIS = 120_000L
        private const val DEVICE_AVAILABILITY_POLL_INTERVAL_MILLIS = 2_000L
        private const val WIRELESS_HANDOFF_TIMEOUT_MILLIS = 45_000L
        private const val RFCOMM_CONNECT_TIMEOUT_MILLIS = 15_000L
        private const val MAXIMUM_REENUMERATION_ATTEMPTS = 2
        private const val EXECUTOR_CLOSE_TIMEOUT_MILLIS = 2_000L
        private const val ADAPTER_ADDRESS_PLACEHOLDER = "02:00:00:00:00:00"
        private val BLUETOOTH_ADDRESS = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")
    }
}
