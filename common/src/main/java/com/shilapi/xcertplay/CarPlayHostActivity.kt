package com.shilapi.xcertplay

import com.shilapi.xcertplay.compat.RuntimeDiagnostics

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.shilapi.xcertplay.airplay.CarPlayMediaButton
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplaySettings
import com.shilapi.xcertplay.airplay.AirPlayPhysicalSizeBasis
import com.shilapi.xcertplay.airplay.AirPlayPhysicalSizeMm
import com.shilapi.xcertplay.airplay.CarPlayDisplayScale
import com.shilapi.xcertplay.airplay.CarPlayUiScale
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayIcon
import com.shilapi.xcertplay.airplay.CarPlayClusterDisplay
import com.shilapi.xcertplay.airplay.AirPlaySafeArea
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.airplay.SafeAreaRect
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.location.AndroidCarPlayLocationProvider
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.media.CarPlayTouchMapper
import com.shilapi.xcertplay.media.CarPlayVideoLayout
import com.shilapi.xcertplay.media.MainStreamObserver
import com.shilapi.xcertplay.network.CarPlayVpnService
import com.shilapi.xcertplay.compat.GeelyVpnConsentRecovery
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.ConnectionTimeline
import com.shilapi.xcertplay.orchestration.ManualHotspotBand
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.orchestration.isManualHotspotChannelCompatible
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.Iap2LocationProvider
import com.shilapi.xcertplay.transport.UsbDeviceId
import com.shilapi.xcertplay.transport.VehicleSpeedLocationProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal const val EXTRA_OFFER_TRANSPORT_SWITCH = "com.shilapi.xcertplay.OFFER_TRANSPORT_SWITCH"
/** Ask the home window to open the phone picker (switch-phone from the connecting view), which works
 * even when the transport is unchanged — unlike OFFER_TRANSPORT_SWITCH which no-ops on the same transport. */
internal const val EXTRA_CHOOSE_PHONE = "com.shilapi.xcertplay.CHOOSE_PHONE"
internal const val EXTRA_TRANSPORT_WIRELESS = "com.shilapi.xcertplay.TRANSPORT_WIRELESS"
internal const val EXTRA_BOOT_AUTO_CONNECT = "com.shilapi.xcertplay.BOOT_AUTO_CONNECT"
private const val STATE_STARTUP_AUTO_CONNECT_CONSUMED = "startup_auto_connect_consumed"
internal const val EXTRA_RETURN_TO_HOST = "com.shilapi.xcertplay.RETURN_TO_HOST"

/**
 * Full-screen CarPlay host. It renders decoded video through a [TextureView], forwards touch to
 * the active AirPlay session, and drives the complete wired or wireless bring-up through
 * [CarPlayController].
 *
 * Apple devices are discovered by vendor ID; CH341 uses the configured VID/PID below.
 */
class CarPlayHostActivity : ComponentActivity() {
    private data class SettingsBaseline(
        val safeAreaSize: DisplaySize?,
        val safeAreaRect: SafeAreaRect?,
        val customIconBytes: ByteArray?,
    )

    private var connectionPanel: View? = null
    private var connectionLogPanel: View? = null
    private var connectionActions: LinearLayout? = null
    private var connectionRail: DiPlayTransportRail? = null
    private var connectionRetryButton: Button? = null
    private var connectionStopButton: Button? = null
    private var connectionHotspotButton: Button? = null
    private var connectionSettingsButton: Button? = null
    private var connectionTitleView: TextView? = null
    private var connectionTransportView: ImageView? = null
    private var connectionTransportLabelView: TextView? = null
    private var connectionCompactReportButton: View? = null
    private var retryingConnection = false
    private var usbWaitingPanel: FrameLayout? = null
    private var showUsbWaitDetails = false

    /** Single-home-window primary connecting view: the SHARED home component (DiPlayConnectionView),
     * driven by the live CarPlayStatus, used for ALL pre-video connection states (ADR-0014). The rich
     * [connectionPanel] remains only as the opt-in advanced diagnostics view (showUsbWaitDetails). */
    private var connectingView: DiPlayConnectionView? = null
    private val homePhonePicker = DiPlayHomePhonePicker(
        this, { connectingView }, ::updateDebugOverlays, ::onHomePhoneSelected,
    )
    private val keyDiagnostics = ConnectionKeyDiagnostics()
    private var keyDiagnosticsView: TextView? = null
    private var connectionReportSaving = false
    private var connectionStageView: TextView? = null
    private var connectionGuidanceView: TextView? = null
    private var connectionElapsedView: TextView? = null
    private var connectionFailureView: TextView? = null
    private var connectionConfirmedStageView: TextView? = null
    private var connectionWifiRecoveryButton: View? = null
    private var latestLogButton: Button? = null
    private var reconnectAttempts = 0
    private lateinit var airPlayIdentity: AirPlayIdentity
    private var languagePreferenceAtCreate = AppLocale.SYSTEM

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    // CH341 USB\VID_1A86&PID_5512&REV_0304 is the deployment-supplied bridge identity.
    private fun createRuntimeConfig(): CarPlayRuntimeConfig = CarPlayRuntimeConfig(
        mfiTarget = MfiTarget.LOCAL,
        ch341Devices = if (mfiTarget == MfiTarget.USB_CH341) {
            listOf(UsbDeviceId(0x1a86, 0x5512))
        } else {
            emptyList()
        },
        // The CP latches its I2C address from the RST level at its own power-up, so the host must
        // not pulse RST before discovery. Driving D0 re-latches the part onto the alternate
        // address (0x10), where the accessory certificate is not readable. Leave RST at its
        // hardware pull (VCC -> 0x11) and let the scanner find the part with its certificate.
        // Set this back to 0 to restore the D0 pulse.
        ch341MfiResetGpio = null,
        linuxI2cPath = if (mfiTarget == MfiTarget.I2C) mfiI2cPath.trim() else null,
        remoteMfiServer = remoteMfiServer.trim().takeIf { it.isNotEmpty() },
        remoteMfiToken = remoteMfiToken.takeIf { it.isNotEmpty() },
        identification = Iap2IdentificationConfig(
            name = "DiPlay",
            modelIdentifier = normalizedModel(),
            manufacturer = normalizedManufacturer(),
            serialNumber = "DIPLAY-" + DiPlayBootstrap.deviceId(airPlayIdentity).replace(":", ""),
            firmwareVersion = "0.1.0",
            hardwareVersion = "1.0",
            carPlayUsbInterfaceNumber = 3,
            locationInformationEnabled = locationReportingEnabled,
            vehicleStatusEnabled = com.shilapi.xcertplay.hud.BydOutputSettings.batteryToIphone(this),
            chargingConnectors = com.shilapi.xcertplay.hud.BydOutputSettings.chargingConnectors(this),
            vehicleSpeedEnabled = locationReportingEnabled && com.shilapi.xcertplay.hud.BydOutputSettings.wheelSpeedToIphone(this),
        ),
        label = "DiPlay",
        hostName = "diplay-" + DiPlayBootstrap.deviceId(airPlayIdentity).replace(":", "").lowercase(),
        hostMac = DiPlayBootstrap.deviceId(airPlayIdentity).split(":").map { it.toInt(16).toByte() }.toByteArray(),
        wirelessBluetoothDeviceAddress = DiPlayPreferences.phoneAddress(this),
        transport = if (wirelessEnabled) CarPlayTransport.WIRELESS else CarPlayTransport.WIRED,
        wirelessHotspotMode = wirelessHotspotMode,
        useGeelyFactoryHotspot = usesGeelyFactoryHotspot(),
        manualHotspotSsid = manualHotspotSsid,
        manualHotspotPassphrase = manualHotspotPassphrase,
        manualHotspotBand = manualHotspotBand,
        manualHotspotChannel = manualHotspotChannel,
        manualHotspotSecurity = manualHotspotSecurity,
        locationReportingEnabled = locationReportingEnabled,
        anwLegacyConnectPolling = geelyBluetoothEnabled && anwLegacyConnectPolling(),
    )

    private val vpnConsent =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            awaitingVpnConsent = false
            if (result.resultCode == RESULT_OK) {
                vpnReady = CarPlayVpnService.prepare(this) == null
                if (vpnReady) {
                    GeelyVpnConsentRecovery.recordGranted(this)
                    maybeStartCarPlay()
                } else {
                    GeelyVpnConsentRecovery.recordDenied(this)
                    setStatus(getString(R.string.vpn_consent_was_denied))
                }
            } else {
                vpnReady = false
                GeelyVpnConsentRecovery.recordDenied(this)
                setStatus(getString(R.string.vpn_consent_was_denied))
            }
        }
    private val wirelessPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            awaitingWirelessPermissions = false
            wirelessPermissionsReady = hasRequiredWirelessPermissions()
            appendLog(
                if (wirelessPermissionsReady) {
                    "Wireless startup permissions granted"
                } else {
                    "Wireless startup permissions denied"
                },
            )
            updateHotspotStatusBlock()
            maybeStartCarPlay()
        }
    private val microphonePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            microphoneAvailable = granted
            microphonePermissionResolved = true
            appendLog(if (granted) "Microphone permission granted" else "Microphone permission denied")
            requestStartupPrerequisites()
        }
    private val locationPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            awaitingLocationPermission = false
            locationPermissionAvailable = hasFineLocationPermission()
            if (locationPermissionAvailable) {
                appendLog("Location permission granted")
            } else if (locationReportingEnabled) {
                locationReportingEnabled = false
                if (!menuOpen) {
                    AirPlayPersistence.saveLocationReportingEnabled(
                        this@CarPlayHostActivity,
                        false,
                    )
                }
                locationReportingSwitch?.isChecked = false
                val approximateOnly =
                    grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
                appendLog(
                    if (approximateOnly) {
                        "Precise location permission denied; location reporting disabled"
                    } else {
                        "Location permission denied; location reporting disabled"
                    },
                )
            }
            updateResolutionMenu()
            if (!menuOpen) requestStartupPrerequisites()
        }

    private val imagePicker =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) {
                externalActivityInProgress = false
                return@registerForActivityResult
            }
            imageCrop.launch(
                Intent(this, ImageCropActivity::class.java)
                    .setData(uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
        }
    private val imageCrop =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            externalActivityInProgress = false
            if (result.resultCode == RESULT_OK) {
                updateAirPlayIconPreview()
                appendLog("Custom AirPlay icon updated")
            }
        }

    private var videoView: TextureView? = null
    private var fpsOverlay: CarPlayFpsOverlay? = null
    private var showLiveFps = false
    private var gestureOverlay: View? = null
    private var settingsMenu: View? = null
    private var mfiTargetGroup: RadioGroup? = null
    private var mfiI2cFields: View? = null
    private var mfiRemoteFields: View? = null
    private var mfiErrorView: TextView? = null
    private var mfiI2cPathInput: EditText? = null
    private var remoteMfiServerInput: EditText? = null
    private var remoteMfiTokenInput: EditText? = null
    private var settingsBaseline: SettingsBaseline? = null
    private var locationReportingSwitch: Switch? = null
    private var statusView: TextView? = null
    private var statusScrollView: ScrollView? = null
    private var logScrollChangedListener: android.view.ViewTreeObserver.OnScrollChangedListener? = null
    private var logFollowLatest = true
    private var programmaticLogScroll = false
    private var logRefreshScheduled = false
    @Volatile private var hostUiDestroyed = false
    private var resolutionValueView: TextView? = null
    private var resolutionPreviewView: TextView? = null
    private var hotspotStatusView: TextView? = null
    private var manualHotspotFields: View? = null
    private var manualHotspotErrorView: TextView? = null
    private var iconPreviewView: ImageView? = null
    private var iconStatusView: TextView? = null
    private var safeAreaSummaryView: TextView? = null
    private var safeAreaEditor: View? = null
    private var safeAreaEditorView: SafeAreaEditorView? = null
    private var safeAreaEditSize: DisplaySize? = null
    private var safeAreaEditorActive = false
    private var externalActivityInProgress = false
    private var sink: AndroidMediaSink? = null
    private var controller: CarPlayController? = null
    private var currentSurface: Surface? = null
    private var currentSurfaceTexture: SurfaceTexture? = null
    private var clusterPresentation: ClusterMapPresentation? = null
    private var clusterSurface: Surface? = null
    private var clusterMonitor: DiLink51ClusterMonitor? = null
    private var detectedCluster = ClusterActivityState.Snapshot(null, false)
    // Keep one surface per layer alive, including while its map card is hidden.
    private val clusterLayers = mutableMapOf<Boolean, ClusterMapPresentation>()
    // Copies of stream 111 outside the dashboard (centre card, launcher maps) each get their own decoder.
    private val mirrorSink: (String, Surface?) -> Unit = { key, surface -> sink?.setMirrorSurface(SCREEN_TYPE_ALT, key, surface) }
    private val mirrorsChanged: () -> Unit = {
        updateClusterMapShown()
        if (MapMirrors.launcherShowsMap) CenterMapOverlay.hide()
    }
    // With Usage Access the card shows only over a home screen; null = not known (no monitor).
    private var homeMonitor: HomeScreenMonitor? = null
    private var homeScreenVisible: Boolean? = null
    private val hideIdleCenterMap = Runnable {
        if (SCREEN_TYPE_ALT !in activeScreenStreamTypes) CenterMapOverlay.hide()
    }
    private var activeDisplaySize: DisplaySize? = null
    private var pendingDisplaySize: DisplaySize? = null
    private var sessionDisplay: CarPlaySessionDisplay? = null
    private var lastVideoGeometryLog: String? = null
    private var touchOutsideContent = false
    private var displayScaleTenths = CarPlayDisplayScale.DEFAULT_TENTHS
    private var uiScalePercent = CarPlayUiScale.DEFAULT
    private var displayDiagnosticAttempt: String? = null
    private var hevcEnabled = true
    private var hevcSoftwareDecoderEnabled = false
    private var advancedAudioChannelMappingSupported = false
    private var advancedAudioChannelMapping = false
    private var geelyAudioRouting = false
    private var geelyNavigationAlert = false
    private var geelyBluetoothEnabled = false
    private var navigationStreamType = 14
    private var debugLogsEnabled = false
    private var autoStartOnBoot = false
    private var manufacturer = AirPlayPersistence.DEFAULT_MANUFACTURER
    private var model = AirPlayPersistence.DEFAULT_MODEL
    private var oemLabel = AirPlayPersistence.DEFAULT_OEM_LABEL
    private var fps = AirPlayDisplaySettings.DEFAULT_FPS
    private var widthPhysicalMm = AirPlayDisplaySettings.DEFAULT_WIDTH_PHYSICAL_MM
    private var physicalSizeBasis = AirPlayDisplaySettings.DEFAULT_PHYSICAL_SIZE_BASIS
    private var maximumDetectedWidthPixels = 0
    private var maximumDetectedHeightPixels = 0
    private var rightHandDrive = false
    private var hideTopBar = true
    private var hideBottomBar = true
    private var safeAreaDrawOutside = true
    private var locationReportingEnabled = false
    private var locationPermissionAvailable = false
    private var microphoneAvailable = false
    private var microphonePermissionResolved = false
    private var wirelessEnabled = false
    /** Prevents a second startup while an ordered transport change is shutting down. */
    @Volatile private var switchingTransport = false
    private var mfiTarget = MfiTarget.USB_CH341
    private var mfiI2cPath = AirPlayPersistence.DEFAULT_MFI_I2C_PATH
    private var remoteMfiServer = ""
    private var remoteMfiToken = ""
    private var wirelessPermissionsReady = false
    private var wirelessHotspotMode = WirelessHotspotMode.WIFI_P2P
    private var manualHotspotSsid = ""
    private var manualHotspotPassphrase = ""
    private var manualHotspotBand = ManualHotspotBand.AUTO
    private var manualHotspotChannel = 0
    private var manualHotspotSecurity = ManualHotspotSecurity.OPEN
    private var awaitingVpnConsent = false
    private var vpnConsentRecovery: GeelyVpnConsentRecovery? = null
    private var awaitingWirelessPermissions = false
    private var awaitingLocationPermission = false
    private var vpnReady = false
    private var hotspotStatus = HotspotStatus(state = "off")
    private var menuOpen = false
    // Persistent home (ADR-0015): true when the host is showing the idle home shell (launcher/boot entry
    // with no active connection). Startup policy or "打开连接" leaves idle; resume alone never does.
    private var homeIdle = false
    // Survives recreation so cancellation cannot be undone by a late/re-delivered boot request.
    private var startupAutoConnectConsumed = false
    // The user manually returned to the home while a session is alive/ready (Back / return-home). A real
    // MAIN frame is then necessary but NOT sufficient to reveal: the home stays until the user explicitly
    // continues (ADR-0015 R2). Cleared by continue/new-connect/disconnect.
    private var userHoldingHome = false
    private var activityResumed = false
    private var wheelInput: GeelyWheelInput<AirPlaySession>? = null
    // A deliberate settings sub-page may resume only the session for which it was opened.
    private var settingsPageSession: Long? = null
    private var currentConnectionStatus: CarPlayStatus? = null
    private var currentStageStartedAtMillis = 0L
    private var lastFailureMessage: String? = null
    private var lastFailureAdvice: String? = null
    private var lastConfirmedStage: String? = null
    private var darkMode = false
    private var lastConfiguration: Configuration? = null
    private var activeAirPlaySession: AirPlaySession? = null
    private val activeScreenStreamTypes = mutableSetOf<Int>()
    private var handshakeResetInProgress = false
    private var startAfterHandshakeReset = false
    private var restartGeneration = 0
    // The timing record of a connection that was requested but has no controller yet (main thread only).
    private var pendingTiming: ConnectionTimeline.Attempt? = null
    private var hostCreatedNs = 0L
    private var homeBuiltNs = 0L
    private var pendingReconnect: PendingReconnect? = null
    private val reconnectScheduled get() = pendingReconnect != null
    private var firstLossNs: Long? = null
    private var sessionLog: SessionLogFile? = null
    private var gestureSequenceActive = false
    private var gestureTracking = false
    private var gestureStartX = 0f
    private var gestureStartY = 0f
    private val shuttingDown = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaKeySink: AndroidMediaSink? = null
    private var onGeelyMediaFocusGained: (() -> Unit)? = null
    private val mediaKeyRecovery = GeelyMediaKeyRecovery(
        current = ::currentMediaSession,
        focused = { mediaKeySink === sink && sink?.hasGeelyMediaFocus == true },
        allowed = { sink?.allowsWheelMediaKey() == true },
        restore = { CarPlayMediaKeys.restoreGeelyMediaKeys(it) },
    )
    private val teardownExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val airPlayCommandExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val logLines = ArrayDeque<LogEntry>()
    private val expireOldLogLines = Runnable { refreshLogView(System.currentTimeMillis()) }
    private val refreshPendingLogView = Runnable {
        logRefreshScheduled = false
        if (!hostUiDestroyed) refreshLogView(System.currentTimeMillis())
    }
    private val showStageElapsedNotice = Runnable {
        if (hostUiDestroyed || currentConnectionStatus == null || currentStageStartedAtMillis == 0L) return@Runnable
        val elapsed = System.currentTimeMillis() - currentStageStartedAtMillis
        if (elapsed >= STAGE_STALL_NOTICE_MILLIS) {
            connectionElapsedView?.text = connectionUiText(
                "此阶段已持续超过 ${elapsed / 1000} 秒；当前尚未确认原因。请查看右侧最新日志。",
                "This stage has lasted ${elapsed / 1000}s; the cause is not confirmed. Check the latest log entries.",
            )
            connectionElapsedView?.visibility = View.VISIBLE
        }
    }
    // Some head units (e.g. BYD DiLink) update resources.configuration for day/night
    // without delivering onConfigurationChanged, so poll while the activity is visible.
    private val pollConfiguration = object : Runnable {
        override fun run() {
            refreshConfiguration()
            mediaKeyRecovery.retryIfPending()
            mainHandler.postDelayed(this, CONFIGURATION_POLL_INTERVAL_MILLIS)
        }
    }
    private val applyDisplaySize = Runnable {
        val size = pendingDisplaySize ?: return@Runnable
        pendingDisplaySize = null
        applyDisplaySize(size)
    }

    private val textureUpdateStats = TextureUpdateStats()
    private val textureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
            val existing = currentSurface
            val surface = if (
                existing != null &&
                currentSurfaceTexture === texture &&
                existing.isValid
            ) {
                existing
            } else {
                Surface(texture).also {
                    existing?.release()
                    currentSurface = it
                    currentSurfaceTexture = texture
                }
            }
            appendLog(if (existing === surface) "Texture surface reused" else "Texture surface created")
            attachSurface(surface)
            updateVideoLayout(width, height)
            scheduleDisplaySize(width, height)
        }

        override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
            updateVideoLayout(width, height)
            scheduleDisplaySize(width, height)
        }

        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
            if (currentSurfaceTexture !== texture) return true
            currentSurface?.let { surface ->
                sink?.clearSurface(SCREEN_TYPE_MAIN, surface)
                sink?.clearSurface(SCREEN_TYPE_ALT, surface)
                surface.release()
            }
            currentSurface = null
            currentSurfaceTexture = null
            appendLog("Texture surface destroyed")
            return true
        }

        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
            if (!RuntimeDiagnostics.enabled() || currentSurfaceTexture !== texture ||
                SCREEN_TYPE_MAIN !in activeScreenStreamTypes || sink?.mainVideoReady() != true) return
            // Every frame comes through here: mark() returns at once after the first one. No file I/O.
            markShown(ConnectionTimeline.Event.TEXTURE_FIRST_UPDATE)
            textureUpdateStats.update(restartGeneration, sink?.mainScreenSubmittedFrameCount() ?: return)?.let {
                Log.i(TAG, it)
                AsyncDiagnosticLog.append(sessionLog, it)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        hostCreatedNs = System.nanoTime()
        super.onCreate(savedInstanceState)
        startupAutoConnectConsumed = savedInstanceState?.getBoolean(STATE_STARTUP_AUTO_CONNECT_CONSUMED) ?: false
        NavigationWidgetUpdater.attach(applicationContext)
        CenterMapOverlay.requestShow = ::showCenterMap
        MapMirrors.sink = mirrorSink
        MapMirrors.onChanged = mirrorsChanged
        languagePreferenceAtCreate = AppLocale.preference(this)
        if (intent.action == "android.hardware.usb.action.USB_DEVICE_ATTACHED") {
            AirPlayPersistence.saveWirelessEnabled(this, false)
            intent.removeExtra(EXTRA_TRANSPORT_WIRELESS)
        }
        if (runCatching { DiPlayBootstrap.ensure(this) }.isFailure) {
            startActivity(Intent(this, DiPlayActivity::class.java))
            finish(); return
        }
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        initializeSessionLog()
        startForensics()
        lastConfiguration = Configuration(resources.configuration)
        darkMode = nightModeOrNull(resources.configuration.uiMode) ?: false
        advancedAudioChannelMappingSupported =
            resources.getBoolean(R.bool.config_advanced_audio_channel_mapping)
        airPlayIdentity = AirPlayPersistence.loadIdentity(this)
        loadPersistedSettings()
        locationPermissionAvailable = hasFineLocationPermission()
        setContentView(buildContentView())
        homeBuiltNs = System.nanoTime()
        applyFullscreenMode()
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (homePhonePicker.visible) {
                        homePhonePicker.cancel()
                    } else if (connectingView?.diagnosticsVisible == true) {
                        connectingView?.closeDiagnostics()   // B diagnostics pane: Back returns to the status
                    } else if (menuOpen) {
                        if (safeAreaEditorActive) closeSafeAreaEditor() else cancelSettingsEdits()
                    } else if (shouldRevealProjection()) {
                        // Projecting: Back returns to the persistent home IN-PLACE and KEEPS the session
                        // (manual home stays home; it will not auto-reveal until the user continues).
                        userHoldingHome = true
                        controller?.sendTouch(emptyList())
                        updateDebugOverlays()
                    } else {
                        // Already at the home (idle or held): leave to the car launcher without tearing the
                        // session down. The persistent home is reached again from the launcher/USB attach.
                        moveTaskToBack(true)
                    }
                }
            },
        )

        appendLog(
            "Host started; MFI target=${mfiTargetLabel(mfiTarget)}; " +
                "transport=${if (wirelessEnabled) "wireless" else "wired"}",
        )
        val reusedBackgroundSession = adoptBackgroundSession()
        microphoneAvailable =
            com.shilapi.xcertplay.compat.ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        microphonePermissionResolved = microphoneAvailable
        // Keep the same home while startup connects: connecting is independent of revealing projection.
        // The existing "connect when opened" preference applies to launcher and boot entries too; only
        // real MAIN readiness may hide the home/OEM bars. Restoring a cancelled home does not retry.
        val launchConnects = intent.action == "android.hardware.usb.action.USB_DEVICE_ATTACHED" ||
            intent.hasExtra(EXTRA_TRANSPORT_WIRELESS)
        if (reusedBackgroundSession) {
            startupAutoConnectConsumed = true
            intent.removeExtra(EXTRA_BOOT_AUTO_CONNECT)
            updateDebugOverlays()
        } else if (!launchConnects) {
            homeIdle = true
            updateDebugOverlays()
            if (savedInstanceState == null || intent.getBooleanExtra(EXTRA_BOOT_AUTO_CONNECT, false)) {
                autoConnectSavedPhoneOnStartup()
            }
        } else {
            startupAutoConnectConsumed = true
            intent.removeExtra(EXTRA_BOOT_AUTO_CONNECT)
            beginConnectionTiming(ConnectionTimeline.Trigger.LAUNCH_INTENT)
            if (microphonePermissionResolved) requestStartupPrerequisites()
            else microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /** Reuse the saved transport/selected phone, without a second controller or an automatic picker. */
    private fun autoConnectSavedPhoneOnStartup() {
        intent.removeExtra(EXTRA_BOOT_AUTO_CONNECT)
        if (startupAutoConnectConsumed || !DiPlayPreferences.autoConnect(this) || !homeIdle ||
            CarPlayBackgroundSession.hasSession() || CarPlayBackgroundSession.isStopping() ||
            handshakeResetInProgress || shuttingDown.get() || menuOpen ||
            settingsPageSession != null || homePhonePicker.visible) return
        val geelyBluetooth = AirPlayPersistence.loadGeelyBluetoothConnectionEnabled(this)
        if (wirelessEnabled && !DiPlayPreferences.phoneSelectedForTransport(this, geelyBluetooth)) {
            appendLog("Startup auto-connect skipped: no selected phone for the saved Bluetooth backend")
            return
        }
        appendLog("Startup auto-connect: saved ${if (wirelessEnabled) "Wi-Fi" else "USB"} transport")
        startConnection(wirelessEnabled, ConnectionTimeline.Trigger.AUTO_START)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_STARTUP_AUTO_CONNECT_CONSUMED, startupAutoConnectConsumed)
        super.onSaveInstanceState(outState)
    }

    private fun loadPersistedSettings() {
        displayScaleTenths = AirPlayPersistence.loadDisplayScaleTenths(this)
        // Size is now chosen only through CarPlaySize; ignore the canvas scale older builds stored.
        uiScalePercent = CarPlayUiScale.DEFAULT
        hevcEnabled = AirPlayPersistence.loadHevcEnabled(this)
        hevcSoftwareDecoderEnabled =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                AirPlayPersistence.loadHevcSoftwareDecoderEnabled(this)
        advancedAudioChannelMapping =
            advancedAudioChannelMappingSupported &&
                AirPlayPersistence.loadAdvancedAudioChannelMapping(this)
        geelyAudioRouting = AirPlayPersistence.loadGeelyAudioRouting(this)
        geelyNavigationAlert = AirPlayPersistence.loadGeelyNavigationAlert(this)
        geelyBluetoothEnabled = AirPlayPersistence.loadGeelyBluetoothConnectionEnabled(this)
        navigationStreamType = AirPlayPersistence.loadNavigationStreamType(this)
        debugLogsEnabled = AirPlayPersistence.loadDebugLogsEnabled(this)
        autoStartOnBoot = AirPlayPersistence.loadAutoStartOnBoot(this)
        manufacturer = AirPlayPersistence.loadManufacturer(this)
        model = AirPlayPersistence.loadModel(this)
        oemLabel = AirPlayPersistence.loadOemLabel(this)
        fps = AirPlayPersistence.loadFps(this)
        widthPhysicalMm = AirPlayPersistence.loadWidthPhysicalMm(this)
        physicalSizeBasis = AirPlayPersistence.loadPhysicalSizeBasis(this)
        AirPlayPersistence.loadMaximumDetectedDisplay(this).let { (width, height) ->
            maximumDetectedWidthPixels = width
            maximumDetectedHeightPixels = height
        }
        rightHandDrive = AirPlayPersistence.loadRightHandDrive(this)
        hideTopBar = AirPlayPersistence.loadHideTopBar(this)
        hideBottomBar = AirPlayPersistence.loadHideBottomBar(this)
        safeAreaDrawOutside = AirPlayPersistence.loadSafeAreaDrawOutside(this)
        locationReportingEnabled = AirPlayPersistence.loadLocationReportingEnabled(this)
        locationPermissionAvailable = hasFineLocationPermission()
        wirelessEnabled = AirPlayPersistence.loadWirelessEnabled(this)
        mfiTarget = AirPlayPersistence.loadMfiTarget(this)
        mfiI2cPath = AirPlayPersistence.loadMfiI2cPath(this)
        remoteMfiServer = AirPlayPersistence.loadRemoteMfiServer(this)
        remoteMfiToken = AirPlayPersistence.loadRemoteMfiToken(this)
        wirelessHotspotMode = AirPlayPersistence.loadWirelessHotspotMode(this)
        manualHotspotSsid = AirPlayPersistence.loadManualHotspotSsid(this)
        manualHotspotPassphrase = AirPlayPersistence.loadManualHotspotPassphrase(this)
        manualHotspotBand = AirPlayPersistence.loadManualHotspotBand(this)
        manualHotspotChannel = AirPlayPersistence.loadManualHotspotChannel(this)
        manualHotspotSecurity = AirPlayPersistence.loadManualHotspotSecurity(this)
        wirelessPermissionsReady = !wirelessEnabled || hasRequiredWirelessPermissions()
    }

    private fun requestStartupPrerequisites() {
        if (locationReportingEnabled && !locationPermissionAvailable) {
            requestLocationPermission()
            return
        }
        if (wirelessEnabled) {
            requestWirelessPermissions()
        } else {
            requestVpnConsent()
        }
    }

    private fun requestLocationPermission() {
        if (locationPermissionAvailable || awaitingLocationPermission) return
        awaitingLocationPermission = true
        locationPermission.launch(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ),
        )
    }

    private fun hasFineLocationPermission(): Boolean =
        com.shilapi.xcertplay.compat.ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestVpnConsent() {
        if (awaitingVpnConsent) return
        val consent = CarPlayVpnService.prepare(this)
        if (consent == null) {
            vpnReady = true
            GeelyVpnConsentRecovery.recordGranted(this)
            maybeStartCarPlay()
        } else if (GeelyVpnConsentRecovery.shouldRestore(this)) {
            awaitingVpnConsent = true
            val recovery = GeelyVpnConsentRecovery(applicationContext)
            vpnConsentRecovery = recovery
            appendLog("Restoring previously confirmed VPN trust after system boot")
            Thread({
                val restored = recovery.restore()
                mainHandler.post {
                    if (hostUiDestroyed || shuttingDown.get()) return@post
                    awaitingVpnConsent = false
                    vpnConsentRecovery = null
                    if (!wirelessEnabled) {
                        appendLog("VPN recovery confirmed=$restored; checking current system permission")
                        // Recheck the system, but never recursively start a failed restore attempt.
                        // A timed-out OEM call may already have committed: only the current system
                        // permission decides readiness; do not revoke a granted VPN to force a dialog.
                        val currentConsent = CarPlayVpnService.prepare(this)
                        if (currentConsent == null) {
                            vpnReady = true
                            GeelyVpnConsentRecovery.recordGranted(this)
                            maybeStartCarPlay()
                        } else {
                            vpnReady = false
                            awaitingVpnConsent = true
                            vpnConsent.launch(currentConsent)
                        }
                    }
                }
            }, "geely-vpn-consent").apply { isDaemon = true; start() }
        } else {
            vpnReady = false
            awaitingVpnConsent = true
            vpnConsent.launch(consent)
        }
    }

    private fun requestWirelessPermissions() {
        val permissions = requiredWirelessPermissions()
        if (permissions.all { com.shilapi.xcertplay.compat.ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) {
            wirelessPermissionsReady = true
            updateHotspotStatusBlock()
            maybeStartCarPlay()
            return
        }
        wirelessPermissionsReady = false
        updateHotspotStatusBlock()
        awaitingWirelessPermissions = true
        wirelessPermissions.launch(permissions.toTypedArray())
    }

    private fun hasRequiredWirelessPermissions(): Boolean =
        requiredWirelessPermissions().all {
            com.shilapi.xcertplay.compat.ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    /** Context.startForegroundService is API 26; Android 4.3 starts the service directly. */
    private fun startForegroundServiceCompat(intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun requiredWirelessPermissions(): List<String> = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> listOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.NEARBY_WIFI_DEVICES,
        )
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> listOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
        else -> listOf(
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (CarPlayBackgroundSession.pendingClose() != null) {
            startupAutoConnectConsumed = true
            updateDebugOverlays()
            return
        }
        setIntent(intent)
        val bootAutoConnect = intent.getBooleanExtra(EXTRA_BOOT_AUTO_CONNECT, false)
        // A re-delivered connect request (USB attach or an explicit transport intent, e.g. after the
        // phone picker) leaves the idle home and connects (ADR-0015).
        if (intent.action == "android.hardware.usb.action.USB_DEVICE_ATTACHED" ||
            intent.hasExtra(EXTRA_TRANSPORT_WIRELESS)) {
            startupAutoConnectConsumed = true
            homeIdle = false
            userHoldingHome = false
        }
        if (intent.action == "android.hardware.usb.action.USB_DEVICE_ATTACHED" && wirelessEnabled) {
            switchingTransport = true
            intent.removeExtra(EXTRA_TRANSPORT_WIRELESS)
            shutdown(false, "switching to USB") {
                AirPlayPersistence.saveWirelessEnabled(this, false)
                startActivity(
                    Intent(this, CarPlayHostActivity::class.java)
                        .putExtra(EXTRA_TRANSPORT_WIRELESS, false),
                )
            }
            finish()
            return
        }
        if (syncTransport()) return
        if (bootAutoConnect) autoConnectSavedPhoneOnStartup()
    }

    override fun onStart() {
        super.onStart()
        CarPlayBackgroundSession.observeClose(this) {
            runOnUiThread { if (!hostUiDestroyed) refreshTeardownHome() }
        }
        // Subscription must replay the existing process-wide close after Activity replacement.
        refreshTeardownHome()
        mainHandler.removeCallbacks(pollConfiguration)
        mainHandler.post(pollConfiguration)
        CenterMapOverlay.onDiPlayScreenShown()
        homeMonitor?.stop()
        homeScreenVisible = null
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        wheelInput = GeelyWheelInput.open(this, ::wheelSession, CarPlayMediaKeys::toggleFromWheel)
        homeShell?.header?.tabs?.select(true, animate = false)
        settingsPageSession?.let { originalSession ->
            if (originalSession != CarPlayBackgroundSession.sessionToken()) {
                userHoldingHome = true
                if (!CarPlayBackgroundSession.hasSession()) {
                    homeIdle = true
                    currentConnectionStatus = null
                }
            }
            settingsPageSession = null
        }
        if (syncTransport()) return
        val languagePreference = AppLocale.preference(this)
        if (Build.VERSION.SDK_INT < 33 && languagePreference != languagePreferenceAtCreate) {
            languagePreferenceAtCreate = languagePreference
            recreate()
            return
        }
        showLiveFps = AirPlayPersistence.loadShowFps(this)
        updateFpsOverlay()
        locationPermissionAvailable = hasFineLocationPermission()
        if (locationReportingEnabled && !locationPermissionAvailable && !menuOpen) {
            requestLocationPermission()
        }
        wirelessPermissionsReady = !wirelessEnabled || hasRequiredWirelessPermissions()
        advancedAudioChannelMapping =
            advancedAudioChannelMappingSupported &&
                AirPlayPersistence.loadAdvancedAudioChannelMapping(this)
        if (DiLink51ClusterLayout.automatic(this) && clusterMonitor == null) {
            clusterMonitor = DiLink51ClusterMonitor(this, ::onClusterActivityState).also { it.start() }
        } else if (!DiLink51ClusterLayout.automatic(this)) {
            clusterMonitor?.stop()
            clusterMonitor = null
        }
        ensureClusterPresentation()
        maybeStartCarPlay()
        updateDebugOverlays()
    }

    /** Adopt settings changed by the home screen before this reused host can start another session. */
    private fun syncTransport(): Boolean {
        if (CarPlayBackgroundSession.pendingClose() != null) { updateDebugOverlays(); return false }
        if (switchingTransport) return true
        val requested = intent?.takeIf { it.hasExtra(EXTRA_TRANSPORT_WIRELESS) }
            ?.getBooleanExtra(EXTRA_TRANSPORT_WIRELESS, wirelessEnabled)
            ?.also { intent.removeExtra(EXTRA_TRANSPORT_WIRELESS) }
            ?: AirPlayPersistence.loadWirelessEnabled(this)
        if (requested != wirelessEnabled) {
            switchingTransport = true
            AirPlayPersistence.saveWirelessEnabled(this, requested)
            val restart = { recreate() }
            if (CarPlayBackgroundSession.hasSession() || controller != null) {
                shutdown(terminateProcess = false, reason = "transport changed", completion = restart)
            } else {
                restart()
            }
            return true
        }
        if (reloadHotspotSettingsIfChanged()) {
            switchingTransport = true
            val restart = { recreate() }
            if (CarPlayBackgroundSession.hasSession() || controller != null) {
                shutdown(terminateProcess = false, reason = "wireless settings changed", completion = restart)
            } else {
                restart()
            }
            return true
        }
        if (reloadGeelyAudioSettingsIfChanged()) {
            switchingTransport = true
            val restart = { recreate() }
            if (CarPlayBackgroundSession.hasSession() || controller != null) {
                shutdown(terminateProcess = false, reason = "H52 audio routing changed", completion = restart)
            } else {
                restart()
            }
            return true
        }
        val geelyBluetoothChanged = reloadGeelyBluetoothConnectionSettingIfChanged()
        if (geelyBluetoothChanged && wirelessEnabled) {
            switchingTransport = true
            val restart = { recreate() }
            if (CarPlayBackgroundSession.hasSession() || controller != null) {
                shutdown(terminateProcess = false, reason = "H52 Bluetooth backend changed", completion = restart)
            } else {
                restart()
            }
            return true
        }
        return false
    }

    private fun reloadGeelyBluetoothConnectionSettingIfChanged(): Boolean {
        val enabled = AirPlayPersistence.loadGeelyBluetoothConnectionEnabled(this)
        if (enabled == geelyBluetoothEnabled) return false
        geelyBluetoothEnabled = enabled
        return true
    }

    private fun reloadGeelyAudioSettingsIfChanged(): Boolean {
        val routing = AirPlayPersistence.loadGeelyAudioRouting(this)
        val alert = AirPlayPersistence.loadGeelyNavigationAlert(this)
        if (routing == geelyAudioRouting && alert == geelyNavigationAlert) return false
        geelyAudioRouting = routing
        geelyNavigationAlert = alert
        return true
    }

    private fun reloadHotspotSettingsIfChanged(): Boolean {
        val mode = AirPlayPersistence.loadWirelessHotspotMode(this)
        val ssid = AirPlayPersistence.loadManualHotspotSsid(this)
        val passphrase = AirPlayPersistence.loadManualHotspotPassphrase(this)
        val band = AirPlayPersistence.loadManualHotspotBand(this)
        val channel = AirPlayPersistence.loadManualHotspotChannel(this)
        val security = AirPlayPersistence.loadManualHotspotSecurity(this)
        if (mode == wirelessHotspotMode && ssid == manualHotspotSsid &&
            passphrase == manualHotspotPassphrase && band == manualHotspotBand &&
            channel == manualHotspotChannel && security == manualHotspotSecurity
        ) return false
        wirelessHotspotMode = mode
        manualHotspotSsid = ssid
        manualHotspotPassphrase = passphrase
        manualHotspotBand = band
        manualHotspotChannel = channel
        manualHotspotSecurity = security
        return true
    }

    // Experimental: the CarPlay instrument-cluster stream on the BYD cluster projection display.
    private fun effectiveClusterTheme(): DiLink51ClusterLayout.Theme =
        if (DiLink51ClusterLayout.automatic(this)) detectedCluster.theme ?: DiLink51ClusterLayout.theme(this)
        else DiLink51ClusterLayout.theme(this)

    private fun onClusterActivityState(state: ClusterActivityState.Snapshot) {
        if (state != detectedCluster) appendLog("Cluster map: detected theme=${state.theme} mapVisible=${state.mapVisible}")
        detectedCluster = state
        if (!AirPlayPersistence.loadClusterMapEnabled(this)) { dismissClusterPresentation(); return }
        ensureClusterPresentation()
    }

    private fun ensureClusterPresentation() {
        if (!AirPlayPersistence.loadClusterMapEnabled(this)) {
            dismissClusterPresentation()
            return
        }
        val theme = effectiveClusterTheme()
        if (DiLink51ClusterLayout.supported()) {
            ensureDiLink51ClusterPresentation(theme)
            return
        }
        if (clusterPresentation != null) return
        val display = ClusterMapPresentation.findDisplay(this, theme) ?: run {
            appendLog("Cluster map: no cluster projection display among ${ClusterMapPresentation.describeDisplays(this)}")
            return
        }
        val presentation = ClusterMapPresentation(this, display, theme) { surface -> runOnUiThread { onClusterSurface(surface) } }
        // The system dismisses a presentation when its display goes away; allow a new one on resume.
        presentation.setOnDismissListener {
            if (clusterPresentation === presentation) {
                clusterPresentation = null
                com.shilapi.xcertplay.hud.BydNavigationOutputs.setClusterMapShown(false)
            }
        }
        try {
            presentation.show()
            clusterPresentation = presentation
            updateClusterMapShown()
            presentation.setStreamActive(SCREEN_TYPE_ALT in activeScreenStreamTypes)
            Log.i(ClusterMapPresentation.TAG, "cluster presentation shown display=${display.displayId} name=${display.name}")
            appendLog("Cluster map: presentation shown display=${display.displayId}")
        } catch (error: RuntimeException) {
            Log.w(ClusterMapPresentation.TAG, "cluster presentation failed", error)
            appendLog("Cluster map: presentation failed ${error.javaClass.simpleName}")
        }
    }

    private fun ensureDiLink51ClusterPresentation(theme: DiLink51ClusterLayout.Theme) {
        val fullMap = theme == DiLink51ClusterLayout.Theme.MAP
        val visible = !DiLink51ClusterLayout.automatic(this) || detectedCluster.mapVisible
        clusterLayers.filterKeys { it != fullMap }.values.forEach { it.setMapVisible(false) }
        var target = clusterLayers[fullMap]
        if (target == null) {
            val display = ClusterMapPresentation.findDisplay(this, theme) ?: return
            lateinit var presentation: ClusterMapPresentation
            presentation = ClusterMapPresentation(this, display, theme) { surface ->
                runOnUiThread {
                    if (clusterPresentation === presentation) onClusterSurface(surface)
                }
            }
            presentation.setOnDismissListener {
                if (clusterLayers[fullMap] === presentation) clusterLayers.remove(fullMap)
                if (clusterPresentation === presentation) clusterPresentation = null
            }
            try {
                presentation.setMapVisible(false)
                clusterPresentation = presentation
                clusterLayers[fullMap] = presentation
                presentation.show()
                appendLog("Cluster map: retained layer display=${display.displayId} fullMap=$fullMap")
                target = presentation
            } catch (error: RuntimeException) {
                clusterLayers.remove(fullMap)
                clusterPresentation = null
                appendLog("Cluster map: presentation failed ${error.javaClass.simpleName}")
                return
            }
        }
        clusterPresentation = target
        target.outputSurface?.let(::onClusterSurface)
        target.setStreamActive(SCREEN_TYPE_ALT in activeScreenStreamTypes)
        target.setMapVisible(visible)
    }

    private fun dismissClusterPresentation() {
        val presentations = (clusterLayers.values + listOfNotNull(clusterPresentation)).distinct()
        clusterLayers.clear()
        clusterPresentation = null
        clusterSurface?.let { sink?.clearSurface(SCREEN_TYPE_ALT, it) }
        clusterSurface = null
        presentations.forEach { runCatching { it.dismiss() } }
        com.shilapi.xcertplay.hud.BydNavigationOutputs.setClusterMapShown(false)
    }

    private fun onClusterSurface(surface: Surface?) {
        if (clusterSurface === surface) return
        // A direct handoff lets MediaCodec.setOutputSurface preserve its reference frames.
        // Clearing first would destroy the decoder and can leave stream 111 waiting for an IDR.
        if (!DiLink51ClusterLayout.supported() || surface == null) {
            clusterSurface?.let { old -> sink?.clearSurface(SCREEN_TYPE_ALT, old) }
        }
        clusterSurface = surface
        // Never fall back to the main surface: two decoders must not draw into one Surface.
        if (surface != null) sink?.setSurface(SCREEN_TYPE_ALT, surface)
    }

    private fun clusterDisplayConfig(): AirPlayDisplayConfig? {
        if (!AirPlayPersistence.loadClusterMapEnabled(this)) return null
        val theme = effectiveClusterTheme()
        val display = ClusterMapPresentation.findDisplay(this, theme) ?: return null
        val size = ClusterMapPresentation.sizeOf(display)
        if (size.x <= 0 || size.y <= 0) return null
        if (DiLink51ClusterLayout.supported()) {
            val plan = DiLink51ClusterLayout.plan(size.x, size.y, theme) ?: return null
            return DiLink51ClusterLayout.streamConfig().also {
                appendLog("Cluster map: fixed 1920x720 stream; layout=$theme viewport=$plan")
            }
        }
        return CarPlayClusterDisplay.config(
            size.x,
            size.y,
            AirPlayPersistence.loadClusterMapScalePercent(this),
            AirPlayPersistence.loadClusterMarkerHorizontalStep(this),
            AirPlayPersistence.loadClusterMarkerVerticalStep(this),
            AirPlayPersistence.loadClusterContent(this),
        ).also {
            appendLog("Cluster map: requesting ${it.widthPixels}x${it.heightPixels} on ${size.x}x${size.y} safeArea=${it.safeArea} url=${it.initialUrl}")
        }
    }

    // The steering-wheel voice key reaches the focused window; while CarPlay is on screen it opens Siri.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!CarPlayMediaButton.opensSiri(event.keyCode)) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_UP) {
            val sent = controller?.requestSiri() == true
            appendLog("Siri: voice key ${event.keyCode} sent=$sent")
        }
        return true
    }

    private fun currentMediaSession(): AirPlaySession? {
        if (shuttingDown.get() || !hasWindowFocus() || !CarPlayBackgroundSession.isOwner(this) ||
            !shouldRevealProjection()) return null
        return activeAirPlaySession?.takeIf { controller?.currentAirPlaySession() === it }
    }

    private fun wheelSession(): AirPlaySession? =
        currentMediaSession()?.takeIf { sink?.allowsWheelMediaKey() == true }

    private fun observeGeelyMediaFocus(visible: Boolean) {
        val session = if (visible &&
            com.shilapi.xcertplay.media.GeelyAudioCapabilities.defaultsToOemRouting(
                packageName, Build.VERSION.SDK_INT, Build.BOARD, Build.DISPLAY,
            )) currentMediaSession() else null
        val next = if (session != null) sink else null
        if (mediaKeySink === next && mediaKeyRecovery.isBoundTo(session)) return
        mediaKeySink?.let { previous ->
            // 新宿主可能已接管同一个仍在运行的 sink。
            if (previous.onGeelyMediaFocusGained === onGeelyMediaFocusGained) previous.onGeelyMediaFocusGained = null
        }
        mediaKeyRecovery.onProjection(null)
        mediaKeySink = next
        onGeelyMediaFocusGained = null
        if (next != null && session != null) {
            onGeelyMediaFocusGained = { mainHandler.post { mediaKeyRecovery.onFocusGained(session) } }
            next.onGeelyMediaFocusGained = onGeelyMediaFocusGained
            mediaKeyRecovery.onProjection(session)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            wheelInput?.invalidate()
            observeGeelyMediaFocus(false)
        }
        if (hasFocus) {
            refreshConfiguration()
            applyFullscreenMode()
        }
    }

    override fun onStop() {
        // The controller, USB/iAP2 link, and VPN attachment intentionally outlive the UI.
        mainHandler.removeCallbacks(pollConfiguration)
        if (!isChangingConfigurations && homePhonePicker.visible) homePhonePicker.cancel()
        super.onStop()
        if (!isFinishing && !isChangingConfigurations) CenterMapOverlay.scheduleShow()
    }

    override fun onPause() {
        activityResumed = false
        observeGeelyMediaFocus(false)
        wheelInput?.close()
        wheelInput = null
        showLiveFps = false
        updateFpsOverlay()
        super.onPause()
    }

    /** Shows the dashboard map as a card on the centre screen while DiPlay is in the background. */
    private fun showCenterMap() {
        if (isDestroyed || shuttingDown.get() || sink == null) return
        if (!AirPlayPersistence.loadCenterMapOverlay(this) || !AirPlayPersistence.loadClusterMapEnabled(this)) return
        if (!AirPlayPersistence.loadCenterMapFollowsDashboard(this)) return
        if (MapMirrors.launcherShowsMap) return // the launcher has the map on its own screen
        // Without the stream the card would stay black; it follows once the stream starts.
        if (SCREEN_TYPE_ALT !in activeScreenStreamTypes) return
        if (!CenterMapOverlay.permitted(this)) {
            appendLog("Centre map: no permission to draw over other apps")
            return
        }
        // Without Usage Access the card shows over any app, as before.
        if (HomeScreenMonitor.hasAccess(this)) {
            val monitor = homeMonitor ?: HomeScreenMonitor(this, ::onHomeScreenVisible).also { homeMonitor = it }
            if (!monitor.running) {
                monitor.start() // its first answer shows the card
                return
            }
            if (homeScreenVisible != true) {
                CenterMapOverlay.hide()
                return
            }
        }
        if (CenterMapOverlay.shown) return
        val shown = CenterMapOverlay.show(applicationContext, MapMirrors.STREAM_ASPECT, ::onCenterMapSurface) {
            startActivity(Intent(this, CarPlayHostActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        appendLog("Centre map: card ${if (shown) "shown" else "failed"} streamActive=${SCREEN_TYPE_ALT in activeScreenStreamTypes}")
    }

    private fun onHomeScreenVisible(visible: Boolean) {
        homeScreenVisible = visible
        appendLog("Centre map: home screen ${if (visible) "in front" else "not in front"}")
        if (!visible) CenterMapOverlay.hide() else if (!CenterMapOverlay.diPlayInFront()) showCenterMap()
    }

    private fun onCenterMapSurface(surface: Surface?) {
        MapMirrors.set(MapMirrors.CARD, surface)
        appendLog(if (surface != null) "Centre map: mirroring the dashboard stream" else "Centre map: mirror stopped")
    }

    // The dashboard map pause must not stop the stream while a copy of the map is on screen.
    private fun updateClusterMapShown() {
        com.shilapi.xcertplay.hud.BydNavigationOutputs.setClusterMapShown(clusterPresentation != null && !MapMirrors.any)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshConfiguration(newConfig)
        applyFullscreenMode()
        reflowConnectionActions()
        usbWaitingPanel?.removeAllViews()
        updateDebugOverlays()
        scrollLogsToBottom()
        videoView?.post {
            val view = videoView ?: return@post
            scheduleDisplaySize(view.width, view.height)
        }
    }

    override fun onDestroy() {
        observeGeelyMediaFocus(false)
        wheelInput?.close()
        wheelInput = null
        pendingTiming?.end(ConnectionTimeline.Outcome.SHUTDOWN)
        pendingTiming = null
        // Only a Host that is really closing ends the forensics generation (not a configuration change).
        if (isFinishing && !isChangingConfigurations) runCatching { com.shilapi.xcertplay.forensics.ForensicsRuntime.stop() }
        homePhonePicker.dispose()
        vpnConsentRecovery?.stop()
        clusterMonitor?.stop()
        mainHandler.removeCallbacks(hideIdleCenterMap)
        homeMonitor?.stop()
        CenterMapOverlay.hide()
        if (CenterMapOverlay.requestShow == (::showCenterMap)) CenterMapOverlay.requestShow = null
        if (MapMirrors.sink === mirrorSink) {
            MapMirrors.sink = null
            MapMirrors.setStreamActive(false)
        }
        if (MapMirrors.onChanged === mirrorsChanged) MapMirrors.onChanged = null
        dismissClusterPresentation()
        mainHandler.removeCallbacks(applyDisplaySize)
        mainHandler.removeCallbacks(expireOldLogLines)
        mainHandler.removeCallbacks(refreshPendingLogView)
        mainHandler.removeCallbacks(showStageElapsedNotice)
        hostUiDestroyed = true
        CarPlayBackgroundSession.observeClose(this, null)
        mainHandler.removeCallbacks(observeLateTeardown)
        statusScrollView?.let { scroll ->
            logScrollChangedListener?.let { listener ->
                if (scroll.viewTreeObserver.isAlive) scroll.viewTreeObserver.removeOnScrollChangedListener(listener)
            }
        }
        logScrollChangedListener = null
        mainHandler.removeCallbacks(pollConfiguration)
        currentSurface?.let { surface ->
            sink?.clearSurface(SCREEN_TYPE_MAIN, surface)
            sink?.clearSurface(SCREEN_TYPE_ALT, surface)
            surface.release()
        }
        currentSurface = null
        currentSurfaceTexture = null
        sessionLog?.append("Activity destroyed")
        // Closed by the timing writer, behind the timing lines still queued for this log; no wait here.
        ConnectionTimingLog.release(sessionLog)
        sessionLog = null
        super.onDestroy()
    }

    private fun buildContentView(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val video = TextureView(this).apply {
            isOpaque = false
            surfaceTextureListener = textureListener
        }
        val gestureLayer = View(this).apply {
            isClickable = true
            setOnTouchListener { view, event -> onHostTouch(view, event) }
        }
        com.shilapi.xcertplay.media.H52LegacySurface.install(this, root, video)
        root.addView(video, FrameLayout.LayoutParams(-1, -1))
        root.addView(gestureLayer, FrameLayout.LayoutParams(-1, -1))
        root.addView(buildCarPlayConnectionPanel(), FrameLayout.LayoutParams(-1, -1))
        usbWaitingPanel = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(DiPlayBackground)
        }.also { root.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        fpsOverlay = CarPlayFpsOverlay(this).also {
            // Keep the readout in the physical top right for both LTR and RTL layouts.
            root.addView(it, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.RIGHT).apply {
                topMargin = dp(12)
                rightMargin = dp(12)
            })
        }
        videoView = video
        gestureOverlay = gestureLayer
        updateDebugOverlays()
        return root
    }

    /** Shares the connection layout across screen sizes. The optional log gets its own wide column. */
    private fun buildCarPlayConnectionPanel(): View {
        val overlay = diPlayColumn().apply {
            setBackgroundColor(DiPlayBackground)
            isClickable = true
            contentDescription = "connection-panel"
        }
        overlay.addView(diPlayPageHeader(
            connectionSelected = true,
            settingsSelected = false,
            onConnection = { showDiPlayHome() },
            onSettings = ::openSettingsMenu,
            onCarHome = { startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)) },
        ))
        val wide = diPlayLayoutWidth() >= 860
        val body = diPlayRow().apply {
            val inset = dp(if (wide) 48 else 12)
            setPadding(inset, dp(22), inset, dp(28))
        }
        val rail = DiPlayTransportRail(this, true) { target ->
            switchHostTransport(target)   // in-host transport switch (ADR-0015 R3), no DiPlayActivity hop
        }.also { connectionRail = it }
        body.addView(rail, LinearLayout.LayoutParams(0, -1, .25f).apply { marginEnd = dp(24) })
        val card = diPlayColumn().apply {
            val inset = dp(if (wide) 32 else 14)
            setPadding(inset, inset, inset, inset)
            background = diPlayCard(DiPlaySurface, DiPlayBorder)
        }
        val details = diPlayColumn()
        val transport = diPlayLabel(connectionTransportLabel(), if (wide) 22f else 16f, DiPlayAccent, true)
        connectionTransportLabelView = transport
        details.addView(transport, LinearLayout.LayoutParams(-1, -2))
        val summary = diPlayColumn().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(12))
        }
        val hero = diPlayRow().apply { gravity = Gravity.CENTER_VERTICAL }
        val icon = diPlayIconTile(connectionTransportIcon(), if (wide) 28 else 12)
        connectionTransportView = icon
        val iconSize = dp(if (wide) 100 else 46)
        hero.addView(icon, LinearLayout.LayoutParams(iconSize, iconSize).apply {
            marginEnd = dp(if (wide) 27 else 12)
        })
        val copy = diPlayColumn()
        val title = diPlayLabel(getString(R.string.diplay_opening_carplay), if (wide) 49f else 28f, DiPlayText, true)
        if (Build.VERSION.SDK_INT >= 19) title.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        connectionTitleView = title
        copy.addView(title)
        val stage = diPlayLabel("", if (wide) 23f else 16f, DiPlayMuted)
        connectionStageView = stage
        copy.addView(stage, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val guidance = diPlayLabel(defaultConnectionGuidance(), if (wide) 23f else 16f, DiPlayMuted)
        connectionGuidanceView = guidance
        copy.addView(guidance, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })
        hero.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
        summary.addView(hero, LinearLayout.LayoutParams(-1, -2))

        val keyDetails = diPlayLabel(keyDiagnostics.summary(), 15f, DiPlayMuted).apply {
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
        keyDiagnosticsView = keyDetails
        summary.addView(keyDetails, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val warning = Color.rgb(243, 206, 139)
        val elapsed = diPlayLabel("", 15f, warning).apply { visibility = View.GONE }
        connectionElapsedView = elapsed
        summary.addView(elapsed, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val confirmed = diPlayLabel("", 15f, DiPlayMuted).apply { visibility = View.GONE }
        connectionConfirmedStageView = confirmed
        summary.addView(confirmed, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val failure = diPlayLabel("", 16f, Color.rgb(255, 192, 177)).apply {
            visibility = View.GONE
            background = diPlayCard(Color.rgb(56, 39, 46), Color.rgb(124, 77, 85))
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        connectionFailureView = failure
        summary.addView(failure, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        connectionWifiRecoveryButton = diPlayButton(getString(R.string.reset_carplay_wi_fi)) {
            showDiPlayHome("wireless-recovery")
        }.apply { visibility = View.GONE }.also {
            summary.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        }
        if (RuntimeDiagnostics.enabled()) {
            connectionCompactReportButton = diPlayButton(getString(R.string.save_diagnostic_report)) {
                saveConnectionReport()
            }.also {
                summary.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            }
        }
        details.addView(summary, LinearLayout.LayoutParams(-1, -2, 1f))
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(details, FrameLayout.LayoutParams(-1, -2))
        }
        card.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val actions = diPlayRow()
        val retry = diPlayButton(getString(R.string.diplay_retry_connection)) {
            retryFromHome()
        }
        connectionRetryButton = retry
        val stop = diPlayButton(getString(R.string.diplay_cancel_wait)) {
            if (!CarPlayBackgroundSession.isStopping()) CarPlayBackgroundSession.stop { clean -> if (clean) showHostHome() }
        }
        connectionStopButton = stop
        val hotspot = diPlayButton(getString(R.string.open_car_hotspot_settings), DiPlayButtonStyle.PRIMARY) {
            showDiPlayHome(if (hotspotRecovery() == HotspotRecovery.OPEN_SETTINGS) "car-hotspot-settings" else "connection")
        }
        connectionHotspotButton = hotspot
        val settings = diPlayButton(getString(R.string.settings), click = ::openSettingsMenu)
        connectionSettingsButton = settings
        listOf(hotspot, retry, stop, settings, diPlayButton(getString(R.string.back_to_diplay)) {
            showDiPlayHome()
        }).forEach {
            if (wide) {
                it.minimumHeight = dp(68)
                it.textSize = 23f
            }
            actions.addView(it)
        }
        connectionActions = actions
        card.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        body.addView(card, LinearLayout.LayoutParams(0, -1, if (RuntimeDiagnostics.enabled()) 1f else .75f))

        if (RuntimeDiagnostics.enabled()) {
            connectionLogPanel = buildConnectionLogPanel().also { logs ->
                body.addView(logs, LinearLayout.LayoutParams(0, -1, 1.25f).apply { marginStart = dp(16) })
            }
        }
        overlay.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        reflowConnectionActions()
        connectionPanel = overlay
        return overlay
    }

    private fun reflowConnectionActions() {
        val actions = connectionActions ?: return
        val showLogs = connectionLogPanel != null && isWideConnectionSurface()
        val actionWidth = diPlayLayoutWidth() * if (showLogs) (1f / 2.25f) else 1f
        val inline = actionWidth >= 460
        actions.orientation = if (inline) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        for (index in 0 until actions.childCount) {
            actions.getChildAt(index).layoutParams = if (inline) {
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(10) }
            } else {
                LinearLayout.LayoutParams(-1, -2).apply { if (index > 0) topMargin = dp(6) }
            }
        }
    }

    private fun connectionTransportIcon() = if (wirelessEnabled) R.drawable.ic_dp_connection else R.drawable.ic_dp_usb

    private fun connectionTransportLabel() = "${getString(R.string.carplay)} · ${if (wirelessEnabled) "Wi-Fi" else "USB"}"

    private fun defaultConnectionGuidance() = getString(
        if (wirelessEnabled) R.string.keep_your_iphone_nearby_with_bluetooth_and_wi_fi_on_allow
        else R.string.use_a_usb_data_cable_and_unlock_your_iphone_allow_trust_an,
    )

    private enum class HotspotRecovery { OPEN_SETTINGS, CONFIGURE, CONFIRM_OPEN }

    private fun hotspotRecovery(): HotspotRecovery? {
        if (!wirelessEnabled) return null
        val message = (currentConnectionStatus as? CarPlayStatus.Failed)?.message?.lowercase(Locale.US) ?: return null
        return when {
            ConnectionRecoveryAdvice.requiresHotspotConfirmation(message) -> HotspotRecovery.CONFIRM_OPEN
            "the car hotspot is off" in message -> HotspotRecovery.OPEN_SETTINGS
            "manualhotspotssid is required" in message || "manualhotspotpassphrase" in message ||
                "manual hotspot ssid does not match" in message -> HotspotRecovery.CONFIGURE
            else -> null
        }
    }

    private fun updateConnectionTitle() {
        val label = connectionTitleView ?: return
        val recovery = hotspotRecovery()
        val failed = currentConnectionStatus is CarPlayStatus.Failed && !reconnectScheduled
        val retrying = homeAttempt.number > 1
        val title = getString(when {
            recovery == HotspotRecovery.OPEN_SETTINGS -> R.string.diplay_car_hotspot_off
            recovery == HotspotRecovery.CONFIGURE -> R.string.diplay_configure_hotspot_title
            recovery == HotspotRecovery.CONFIRM_OPEN -> R.string.geely_hotspot_confirm_title
            failed -> R.string.diplay_connection_failed
            reconnectScheduled -> R.string.diplay_b_retry_pending
            retrying -> R.string.diplay_reopening_carplay
            else -> R.string.diplay_opening_carplay
        })
        if (label.text != title) label.text = title
        label.setTextColor(if (failed || recovery != null) Color.rgb(255, 201, 146) else DiPlayText)
        val waiting = !failed && recovery == null
        connectionRetryButton?.visibility = if (waiting) View.GONE else View.VISIBLE
        connectionStopButton?.let {
            val text = getString(if (retryingConnection || retrying) R.string.diplay_stop_reconnecting
                else R.string.diplay_cancel_wait)
            if (it.text != text) it.text = text
            it.visibility = if (waiting) View.VISIBLE else View.GONE
        }
        connectionHotspotButton?.let {
            val text = getString(when (recovery) {
                HotspotRecovery.CONFIGURE -> R.string.diplay_configure_hotspot
                HotspotRecovery.CONFIRM_OPEN -> R.string.open_connection_setup
                else -> R.string.open_car_hotspot_settings
            })
            if (it.text != text) it.text = text
            it.visibility = if (recovery != null) View.VISIBLE else View.GONE
        }
        connectionSettingsButton?.visibility = if (recovery == null) View.VISIBLE else View.GONE
        connectionStageView?.visibility =
            if (recovery != null || retrying) View.GONE else View.VISIBLE
        if (retrying && waiting) {
            connectionGuidanceView?.text = getString(if (wirelessEnabled) R.string.diplay_reconnect_wifi_hint
                else R.string.diplay_reconnect_usb_hint)
        }
    }

    private fun buildConnectionLogPanel(): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(20))
            setBackgroundColor(Color.argb(232, 7, 11, 17))
        }
        val logHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        logHeader.addView(TextView(this).apply {
            text = connectionUiText("实时连接日志", "Live connection log")
            textSize = 19f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.rgb(220, 231, 245))
            contentDescription = "connection-log-title"
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val latest = Button(this).apply {
            text = connectionUiText("回到最新", "Latest")
            isAllCaps = false
            textSize = 15f
            visibility = View.GONE
            contentDescription = "connection-log-latest"
            setOnClickListener {
                logFollowLatest = true
                updateLatestLogButton()
                scrollLogsToBottom(force = true)
            }
        }
        logHeader.addView(Button(this).apply {
            text = connectionUiText("保存诊断报告", "Save report")
            isAllCaps = false
            textSize = 16f
            contentDescription = "connection-save-report"
            setOnClickListener { saveConnectionReport() }
        }, LinearLayout.LayoutParams(-2, dp(48)))
        latestLogButton = latest
        logHeader.addView(latest, LinearLayout.LayoutParams(-2, dp(44)))
        panel.addView(logHeader, LinearLayout.LayoutParams(-1, -2))

        val logText = TextView(this).apply {
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.rgb(182, 207, 183))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            contentDescription = "connection-log"
            text = ""
        }
        val logs = ScrollView(this).apply {
            isFillViewport = true
            addView(logText, FrameLayout.LayoutParams(-1, -2))
            setBackgroundColor(Color.argb(80, 0, 0, 0))
        }
        statusView = logText
        statusScrollView = logs
        val scrollListener = android.view.ViewTreeObserver.OnScrollChangedListener {
            if (programmaticLogScroll || hostUiDestroyed) return@OnScrollChangedListener
            val child = logs.getChildAt(0) ?: return@OnScrollChangedListener
            val atBottom = logs.scrollY + logs.height >= child.height - dp(18)
            logFollowLatest = atBottom
            updateLatestLogButton()
        }
        logScrollChangedListener = scrollListener
        logs.viewTreeObserver.addOnScrollChangedListener(scrollListener)
        panel.addView(logs, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(12) })
        return panel
    }

    private fun buildSettingsMenu(): View {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
        }
        val panel = FrameLayout(this).apply {
            setBackgroundColor(MENU_BACKGROUND)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(48), dp(36), dp(48), dp(36))
        }
        content.addView(
            menuText(getString(R.string.carplay_settings), 32f, Color.WHITE, bold = true).apply {
                setPadding(dp(56), 0, 0, 0)
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        content.addView(
            settingsCategoryHeader(getString(R.string.connection)),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(32) },
        )

        content.addView(
            buildMfiTargetSection(),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14) },
        )

        val wirelessRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        wirelessRow.addView(
            menuText(getString(R.string.wireless_carplay_2), 20f, MENU_SECONDARY),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val wirelessSwitch = Switch(this).apply {
            isChecked = wirelessEnabled
            contentDescription = getString(R.string.wireless_carplay_transport)
            applyMenuSwitchTints()
            setOnCheckedChangeListener { _, checked ->
                if (wirelessEnabled == checked) return@setOnCheckedChangeListener
                wirelessEnabled = checked
                hotspotStatus = HotspotStatus(state = if (wirelessEnabled) getString(R.string.hotspot_state_stopped) else getString(R.string.hotspot_state_off))
                updateHotspotStatusBlock()
                appendLog(
                    "Wireless CarPlay ${if (wirelessEnabled) "enabled" else "disabled"}; " +
                        "applies when settings close",
                )
                requestStartupPrerequisites()
            }
        }
        wirelessRow.addView(
            wirelessSwitch,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        content.addView(
            wirelessRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(30) },
        )

        content.addView(
            buildHotspotModeSection(),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(30) },
        )

        content.addView(
            menuText(getString(R.string.hotspot_status), 20f, MENU_SECONDARY),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(18) },
        )
        val hotspotStatusView = menuText("", 16f, MENU_ACCENT)
        content.addView(
            hotspotStatusView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) },
        )

        content.addView(
            settingsCategoryHeader(getString(R.string.location)),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(36) },
        )
        content.addView(
            buildLocationReportingSection(),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) },
        )

        content.addView(
            settingsCategoryHeader(getString(R.string.startup)),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(36) },
        )
        content.addView(
            settingsSwitchRow(
                label = getString(R.string.auto_start_on_boot),
                checked = autoStartOnBoot,
                description = getString(R.string.start_carplay_automatically_after_device_boot),
            ) { checked ->
                autoStartOnBoot = checked
                appendLog("Boot auto-start ${if (checked) "enabled" else "disabled"}")
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) },
        )

        val geelyAudioCapabilities = com.shilapi.xcertplay.media.GeelyAudioCapabilities.detect()
        if (advancedAudioChannelMappingSupported || geelyAudioCapabilities != null) {
            content.addView(
                settingsCategoryHeader(getString(R.string.audio)),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(36) },
            )
            if (advancedAudioChannelMappingSupported) {
                content.addView(
                    settingsSwitchRow(
                        label = getString(R.string.advanced_audio_channel_mapping),
                        checked = advancedAudioChannelMapping,
                        description = getString(R.string.use_usage_content_type_routing_instead_of_stream_type),
                    ) { checked ->
                        advancedAudioChannelMapping = checked
                        appendLog(
                            "Advanced audio channel mapping ${if (checked) "enabled" else "disabled"}; " +
                                "applies when settings close",
                        )
                        updateResolutionMenu()
                    },
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(12) },
                )
            }
            if (geelyAudioCapabilities != null) {
                val options = buildList {
                    add(false to getString(R.string.geely_audio_generic))
                    add(true to getString(R.string.geely_audio_speech))
                }
                val profileOptions = if (geelyAudioCapabilities.navigationAlert != null) {
                    options + (true to getString(R.string.geely_audio_alert))
                } else {
                    options
                }
                val selectedProfile = when {
                    !geelyAudioRouting -> 0
                    geelyNavigationAlert && geelyAudioCapabilities.navigationAlert != null -> 2
                    else -> 1
                }
                content.addView(
                    settingsChoiceRow(
                        label = getString(R.string.geely_audio_profile),
                        options = profileOptions.mapIndexed { index, (_, label) -> index to label },
                        selected = selectedProfile,
                    ) { selected ->
                        geelyAudioRouting = selected != 0
                        geelyNavigationAlert = selected == 2
                        appendLog(
                            "H52 audio profile changed to ${if (selected == 0) "generic" else if (selected == 2) "speech + alert" else "media + navigation speech"}; applies when settings close",
                        )
                    },
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(12) },
                )
                content.addView(
                    menuText(getString(R.string.geely_audio_hint), 14f, MENU_SECONDARY),
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(6) },
                )
            }
        }

        content.addView(
            settingsCategoryHeader(getString(R.string.identity_appearance)),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(36) },
        )
        content.addView(
            buildIdentitySettingsSection(),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) },
        )
        content.addView(
            buildAirPlayIconSection(),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(26) },
        )
        content.addView(
            buildDrivingSideSection(),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(26) },
        )
        content.addView(
            settingsCategoryHeader(getString(R.string.display_video)),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(40) },
        )

        val resolutionHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        resolutionHeader.addView(
            menuText(getString(R.string.resolution), 20f, MENU_SECONDARY),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val resolutionValue = menuText(
            CarPlayDisplayScale.label(displayScaleTenths),
            28f,
            MENU_ACCENT,
            bold = true,
        )
        resolutionHeader.addView(
            resolutionValue,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        content.addView(
            resolutionHeader,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14) },
        )

        val seekBar = SeekBar(this).apply {
            max = CarPlayDisplayScale.MAX_TENTHS - CarPlayDisplayScale.MIN_TENTHS
            progress = displayScaleTenths - CarPlayDisplayScale.MIN_TENTHS
            applyMenuSeekBarTints()
            setOnSeekBarChangeListener(
                object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                        displayScaleTenths = CarPlayDisplayScale.sanitize(
                            CarPlayDisplayScale.MIN_TENTHS + progress,
                        )
                        updateResolutionMenu()
                    }

                    override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                    override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
                },
            )
        }
        content.addView(
            seekBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )

        val range = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        range.addView(
            menuText(getString(R.string.s_0_3x), 15f, MENU_SECONDARY),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        range.addView(
            menuText(getString(R.string.s_1_0x), 15f, MENU_SECONDARY),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        content.addView(
            range,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        content.addView(
            buildStepSliderSection(
                title = getString(R.string.frame_rate),
                values = (
                    AirPlayDisplaySettings.MIN_FPS..AirPlayDisplaySettings.MAX_FPS
                    step AirPlayDisplaySettings.FPS_STEP
                    ).toList(),
                selectedValue = fps,
                label = { "$it fps" },
                onValueChanged = { value ->
                    fps = value
                    updateResolutionMenu()
                },
            ),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(24) },
        )

        content.addView(
            settingsChoiceRow(
                label = getString(R.string.physical_size_basis),
                options = listOf(
                    AirPlayPhysicalSizeBasis.WIDTH to getString(R.string.widest_width),
                    AirPlayPhysicalSizeBasis.HEIGHT to getString(R.string.longest_height),
                ),
                selected = physicalSizeBasis,
            ) { value ->
                physicalSizeBasis = value
                updateResolutionMenu()
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(24) },
        )

        content.addView(
            buildStepSliderSection(
                title = getString(R.string.physical_length),
                values = (
                    AirPlayDisplaySettings.MIN_WIDTH_PHYSICAL_MM..
                        AirPlayDisplaySettings.MAX_WIDTH_PHYSICAL_MM
                    step AirPlayDisplaySettings.WIDTH_PHYSICAL_MM_STEP
                    ).toList(),
                selectedValue = widthPhysicalMm,
                label = { "$it mm" },
                onValueChanged = { value ->
                    widthPhysicalMm = value
                    updateResolutionMenu()
                },
            ),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(16) },
        )

        val hevcRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hevcRow.addView(
            menuText("HEVC (H.265)", 20f, MENU_SECONDARY),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val hevcSwitch = Switch(this).apply {
            isEnabled = com.shilapi.xcertplay.media.H52VideoCapabilities.supportsHevc()
            isChecked = hevcEnabled
            contentDescription = getString(R.string.hevc_h_265_video_transport)
            applyMenuSwitchTints()
            setOnCheckedChangeListener { _, checked ->
                if (hevcEnabled == checked) return@setOnCheckedChangeListener
                hevcEnabled = checked
                appendLog(
                    "HEVC (H.265) ${if (hevcEnabled) "enabled" else "disabled"}; " +
                        "applies when settings close",
                )
                updateResolutionMenu()
            }
        }
        hevcRow.addView(
            hevcSwitch,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        content.addView(
            hevcRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(30) },
        )

        val softwareHevcRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        softwareHevcRow.addView(
            menuText(getString(R.string.hevc_software_decoder), 20f, MENU_SECONDARY),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val softwareHevcSwitch = Switch(this).apply {
            isChecked = hevcSoftwareDecoderEnabled
            contentDescription = getString(R.string.use_software_hevc_decoder)
            applyMenuSwitchTints()
            setOnCheckedChangeListener { _, checked ->
                if (hevcSoftwareDecoderEnabled == checked) return@setOnCheckedChangeListener
                hevcSoftwareDecoderEnabled = checked
                appendLog(
                    "HEVC software decoder ${if (hevcSoftwareDecoderEnabled) "enabled" else "disabled"}; " +
                        "applies when settings close",
                )
                updateResolutionMenu()
            }
        }
        softwareHevcRow.addView(
            softwareHevcSwitch,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            content.addView(
                softwareHevcRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(16) },
            )
        }

        content.addView(
            buildSafeAreaSection(),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(30) },
        )

        content.addView(
            settingsCategoryHeader(getString(R.string.window)),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(40) },
        )
        content.addView(
            buildFullscreenSection(),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) },
        )

        content.addView(
            settingsCategoryHeader(getString(R.string.diagnostics)),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(40) },
        )
        content.addView(
            buildDebugLogsSection(),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) },
        )

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            content.addView(
                settingsCategoryHeader(getString(R.string.android_9_compatibility)),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(40) },
            )
            content.addView(
                menuText(
                    getString(R.string.settings_android9_compat),
                    16f,
                    MENU_SECONDARY,
                ),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(12) },
            )
        }

        val preview = menuText("", 17f, MENU_SECONDARY)
        content.addView(
            preview,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(30) },
        )

        val save = Button(this).apply {
            text = getString(R.string.save_and_reconnect)
            isAllCaps = false
            textSize = 17f
            setTextColor(MENU_BUTTON_TEXT)
            tintBackgroundCompat(MENU_ACCENT)
            minHeight = dp(52)
            setOnClickListener { saveSettingsAndReconnect() }
        }
        content.addView(
            save,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(46) },
        )

        val exitApplicationButton = Button(this).apply {
            text = getString(R.string.exit_application)
            isAllCaps = false
            textSize = 17f
            setTextColor(Color.WHITE)
            tintBackgroundCompat(MENU_DANGER)
            minHeight = dp(52)
            setOnClickListener { exitApplication() }
        }
        content.addView(
            exitApplicationButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) },
        )

        content.addView(Button(this).apply {
            text = getString(R.string.language_app_language)
            isAllCaps = false
            setOnClickListener { AppLocale.showPicker(this@CarPlayHostActivity) }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(
                content,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        panel.addView(
            scroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        panel.addView(
            Button(this).apply {
                text = "X"
                isAllCaps = false
                textSize = 22f
                setTextColor(Color.WHITE)
                tintBackgroundCompat(MENU_TRACK_OFF)
                contentDescription = getString(R.string.discard_changes_and_exit_settings)
                minWidth = 0
                minHeight = 0
                setPadding(0, 0, 0, 0)
                setOnClickListener { cancelSettingsEdits() }
            },
            FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.START).apply {
                leftMargin = dp(16)
                topMargin = dp(16)
            },
        )
        overlay.addView(
            panel,
            FrameLayout.LayoutParams(
                minOf(resources.displayMetrics.widthPixels, MAX_SETTINGS_MENU_WIDTH_PX),
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )
        overlay.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            val desiredWidth = minOf(view.width, MAX_SETTINGS_MENU_WIDTH_PX)
            val params = panel.layoutParams
            if (params.width != desiredWidth) {
                params.width = desiredWidth
                panel.layoutParams = params
            }
        }

        resolutionValueView = resolutionValue
        resolutionPreviewView = preview
        this.hotspotStatusView = hotspotStatusView
        updateHotspotStatusBlock()
        updateResolutionMenu()
        return overlay
    }

    private fun persistMenuSettings() {
        AirPlayPersistence.saveWirelessEnabled(this, wirelessEnabled)
        AirPlayPersistence.saveMfiTarget(this, mfiTarget)
        AirPlayPersistence.saveMfiI2cPath(this, mfiI2cPath)
        AirPlayPersistence.saveRemoteMfiServer(this, remoteMfiServer)
        AirPlayPersistence.saveRemoteMfiToken(this, remoteMfiToken)
        AirPlayPersistence.saveWirelessHotspotMode(this, wirelessHotspotMode)
        AirPlayPersistence.saveManualHotspotSsid(this, manualHotspotSsid)
        AirPlayPersistence.saveManualHotspotPassphrase(this, manualHotspotPassphrase)
        AirPlayPersistence.saveManualHotspotBand(this, manualHotspotBand)
        AirPlayPersistence.saveManualHotspotChannel(this, manualHotspotChannel)
        AirPlayPersistence.saveManualHotspotSecurity(this, manualHotspotSecurity)
        AirPlayPersistence.saveLocationReportingEnabled(this, locationReportingEnabled)
        AirPlayPersistence.saveAutoStartOnBoot(this, autoStartOnBoot)
        AirPlayPersistence.saveAdvancedAudioChannelMapping(this, advancedAudioChannelMapping)
        AirPlayPersistence.saveGeelyAudioRouting(this, geelyAudioRouting)
        AirPlayPersistence.saveGeelyNavigationAlert(this, geelyNavigationAlert)
        AirPlayPersistence.saveDisplayScaleTenths(this, displayScaleTenths)
        AirPlayPersistence.saveFps(this, fps)
        AirPlayPersistence.saveWidthPhysicalMm(this, widthPhysicalMm)
        AirPlayPersistence.savePhysicalSizeBasis(this, physicalSizeBasis)
        AirPlayPersistence.saveHevcEnabled(this, hevcEnabled)
        AirPlayPersistence.saveHevcSoftwareDecoderEnabled(this, hevcSoftwareDecoderEnabled)
        AirPlayPersistence.saveManufacturer(this, manufacturer)
        AirPlayPersistence.saveModel(this, model)
        AirPlayPersistence.saveOemLabel(this, oemLabel)
        AirPlayPersistence.saveDebugLogsEnabled(this, debugLogsEnabled)
        AirPlayPersistence.saveRightHandDrive(this, rightHandDrive)
        AirPlayPersistence.saveHideTopBar(this, hideTopBar)
        AirPlayPersistence.saveHideBottomBar(this, hideBottomBar)
        AirPlayPersistence.saveSafeAreaDrawOutside(this, safeAreaDrawOutside)
    }

    private fun captureSettingsBaseline(): SettingsBaseline {
        val safeAreaSize = currentActivitySize()
        val customIconBytes = try {
            AirPlayPersistence.loadCustomAirPlayIconFile(this)?.readBytes()
        } catch (error: Exception) {
            Log.w(TAG, "Could not read the current AirPlay icon for settings rollback", error)
            null
        }
        return SettingsBaseline(
            safeAreaSize = safeAreaSize,
            safeAreaRect = safeAreaSize?.let {
                AirPlayPersistence.loadSafeAreaRect(this, it.width, it.height)
            },
            customIconBytes = customIconBytes,
        )
    }

    private fun restoreSettingsBaseline() {
        val baseline = settingsBaseline ?: return
        loadPersistedSettings()
        baseline.safeAreaSize?.let { size ->
            baseline.safeAreaRect?.let { rect ->
                AirPlayPersistence.saveSafeAreaRect(
                    this,
                    size.width,
                    size.height,
                    rect,
                    commit = true,
                )
            } ?: AirPlayPersistence.clearSafeAreaRect(
                this,
                size.width,
                size.height,
                commit = true,
            )
        }
        try {
            baseline.customIconBytes?.let { bytes ->
                AirPlayPersistence.saveCustomAirPlayIcon(this, bytes)
            } ?: AirPlayPersistence.clearCustomAirPlayIcon(this)
        } catch (error: Exception) {
            Log.w(TAG, "Could not restore the previous AirPlay icon", error)
        }
        settingsBaseline = null
        locationPermissionAvailable = hasFineLocationPermission()
        hotspotStatus = HotspotStatus(state = if (wirelessEnabled) getString(R.string.hotspot_state_stopped) else getString(R.string.hotspot_state_off))
        syncMfiSettingsControls()
        updateManualHotspotFields()
        updateAirPlayIconPreview()
        updateSafeAreaSummary()
        updateHotspotStatusBlock()
        updateResolutionMenu()
        updateDebugOverlays()
        applyFullscreenMode()
        refreshDisplaySizeAfterLayout()
    }

    private fun buildMfiTargetSection(): View {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val targetChoice = settingsChoiceRow(
            label = getString(R.string.mfi_certificate_signing_target),
            options = listOf(
                MfiTarget.USB_CH341 to getString(R.string.usb_ch341),
                MfiTarget.I2C to getString(R.string.i2c),
                MfiTarget.REMOTE to getString(R.string.remote),
            ),
            selected = mfiTarget,
        ) { target ->
            if (mfiTarget == target) return@settingsChoiceRow
            mfiTarget = target
            updateMfiTargetFields()
            appendLog("MFI target: ${mfiTargetLabel(target)}; applies when settings close")
        }
        mfiTargetGroup = (targetChoice as ViewGroup).getChildAt(1) as RadioGroup
        section.addView(
            targetChoice,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        val i2cFields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                settingsInputRow(
                    getString(R.string.i2c_device),
                    mfiI2cPath,
                    onInputCreated = { mfiI2cPathInput = it },
                ) { value ->
                    mfiI2cPath = value
                    mfiErrorView?.visibility = View.GONE
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                menuText(getString(R.string.linux_device_path_for_example_dev_i2c_1), 14f, MENU_SECONDARY),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(4) },
            )
        }
        section.addView(
            i2cFields,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )
        mfiI2cFields = i2cFields

        val remoteFields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                settingsInputRow(
                    getString(R.string.server_address),
                    remoteMfiServer,
                    onInputCreated = { remoteMfiServerInput = it },
                ) { value ->
                    remoteMfiServer = value
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                settingsInputRow(
                    getString(R.string.token_optional),
                    remoteMfiToken,
                    password = true,
                    onInputCreated = { remoteMfiTokenInput = it },
                ) { value ->
                    remoteMfiToken = value
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(8) },
            )
            addView(
                menuText(
                    getString(R.string.settings_mfi_address_hint),
                    14f,
                    MENU_SECONDARY,
                ),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(4) },
            )
        }
        section.addView(
            remoteFields,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )
        mfiRemoteFields = remoteFields
        val error = menuText("", 14f, MENU_DANGER).apply {
            visibility = View.GONE
        }
        section.addView(
            error,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) },
        )
        mfiErrorView = error
        updateMfiTargetFields()
        return section
    }

    private fun updateMfiTargetFields() {
        mfiI2cFields?.visibility = if (mfiTarget == MfiTarget.I2C) View.VISIBLE else View.GONE
        mfiRemoteFields?.visibility = if (mfiTarget == MfiTarget.REMOTE) View.VISIBLE else View.GONE
        mfiErrorView?.visibility = View.GONE
    }

    private fun syncMfiSettingsControls() {
        mfiTargetGroup?.let { group ->
            val button = (0 until group.childCount)
                .map { group.getChildAt(it) }
                .filterIsInstance<RadioButton>()
                .firstOrNull { it.tag == mfiTarget }
            button?.let { group.check(it.id) }
        }
        if (mfiI2cPathInput?.text?.toString() != mfiI2cPath) {
            mfiI2cPathInput?.setText(mfiI2cPath)
        }
        if (remoteMfiServerInput?.text?.toString() != remoteMfiServer) {
            remoteMfiServerInput?.setText(remoteMfiServer)
        }
        if (remoteMfiTokenInput?.text?.toString() != remoteMfiToken) {
            remoteMfiTokenInput?.setText(remoteMfiToken)
        }
        updateMfiTargetFields()
    }

    private fun mfiTargetLabel(target: MfiTarget): String = when (target) {
        MfiTarget.LOCAL -> getString(R.string.local_offline)
        MfiTarget.USB_CH341 -> getString(R.string.usb_ch341)
        MfiTarget.I2C -> getString(R.string.i2c)
        MfiTarget.REMOTE -> getString(R.string.remote)
    }

    private fun buildIdentitySettingsSection(): View {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        section.addView(
            settingsInputRow(getString(R.string.manufacturer), manufacturer) { value ->
                manufacturer = value
                updateResolutionMenu()
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        section.addView(
            settingsInputRow(getString(R.string.model), model) { value ->
                model = value
                updateResolutionMenu()
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) },
        )
        section.addView(
            settingsInputRow(getString(R.string.oem_label), oemLabel) { value ->
                oemLabel = value
                updateResolutionMenu()
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) },
        )
        return section
    }

    private fun settingsCategoryHeader(title: String): TextView =
        menuText(title, 16f, MENU_ACCENT, bold = true)

    private fun buildLocationReportingSection(): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val row = LinearLayout(this@CarPlayHostActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(
                menuText(getString(R.string.report_location_to_iphone), 20f, MENU_SECONDARY),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            val switch = Switch(this@CarPlayHostActivity).apply {
                isChecked = locationReportingEnabled
                contentDescription = getString(R.string.report_android_location_to_the_iphone)
                applyMenuSwitchTints()
                setOnCheckedChangeListener { _, checked ->
                    onLocationReportingChanged(checked)
                }
            }
            locationReportingSwitch = switch
            row.addView(
                switch,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                menuText(
                    getString(R.string.sends_precise_android_location_as_carplay_gps_data_when_th),
                    14f,
                    MENU_SECONDARY,
                ),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(6) },
            )
        }

    private fun onLocationReportingChanged(checked: Boolean) {
        if (locationReportingEnabled == checked) return
        locationReportingEnabled = checked
        appendLog(
            "Location reporting ${if (locationReportingEnabled) "enabled" else "disabled"}; " +
                "applies when settings close",
        )
        updateResolutionMenu()
        if (locationReportingEnabled && !locationPermissionAvailable) {
            requestLocationPermission()
        }
    }

    private fun buildDebugLogsSection(): View =
        settingsSwitchRow(
            label = getString(R.string.debug_logs),
            checked = debugLogsEnabled,
            description = getString(R.string.show_on_screen_debug_logs),
        ) { checked ->
            debugLogsEnabled = checked
            appendLog("Debug logs ${if (debugLogsEnabled) "enabled" else "disabled"}")
            updateDebugOverlays()
        }

    private fun buildStepSliderSection(
        title: String,
        values: List<Int>,
        selectedValue: Int,
        label: (Int) -> String,
        onValueChanged: (Int) -> Unit,
    ): View {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            menuText(title, 20f, MENU_SECONDARY),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val selectedIndex = values.indexOf(selectedValue)
            .takeIf { it >= 0 }
            ?: 0
        val valueView = menuText(label(values[selectedIndex]), 22f, MENU_ACCENT, bold = true)
        header.addView(
            valueView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        section.addView(
            header,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        val seekBar = SeekBar(this).apply {
            max = (values.size - 1).coerceAtLeast(0)
            progress = selectedIndex
            applyMenuSeekBarTints()
            setOnSeekBarChangeListener(
                object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                        val value = values.getOrNull(progress) ?: return
                        valueView.text = label(value)
                        if (fromUser) onValueChanged(value)
                    }

                    override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                    override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
                },
            )
        }
        section.addView(
            seekBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )
        return section
    }

    private fun buildAirPlayIconSection(): View {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        section.addView(
            menuText(getString(R.string.airplay_icon), 20f, MENU_SECONDARY),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val preview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(MENU_TRACK_OFF)
            }
        }
        row.addView(
            preview,
            LinearLayout.LayoutParams(dp(72), dp(72)),
        )
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        actions.addView(
            Button(this).apply {
                text = getString(R.string.choose_image)
                isAllCaps = false
                setOnClickListener {
                    externalActivityInProgress = true
                    imagePicker.launch("image/*")
                }
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        actions.addView(
            Button(this).apply {
                text = getString(R.string.default_icon)
                isAllCaps = false
                setOnClickListener {
                    AirPlayPersistence.clearCustomAirPlayIcon(this@CarPlayHostActivity)
                    updateAirPlayIconPreview()
                }
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )
        row.addView(
            actions,
            LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { marginStart = dp(16) },
        )
        section.addView(
            row,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) },
        )
        val status = menuText("", 14f, MENU_SECONDARY)
        section.addView(
            status,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )
        iconPreviewView = preview
        iconStatusView = status
        updateAirPlayIconPreview()
        return section
    }

    private fun buildDrivingSideSection(): View {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        section.addView(
            menuText(getString(R.string.driving_side), 20f, MENU_SECONDARY),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        val group = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
        }
        val left = RadioButton(this).apply {
            id = View.generateViewId()
            text = getString(R.string.left_hand_drive)
            setTextColor(Color.WHITE)
            isChecked = !rightHandDrive
        }
        val right = RadioButton(this).apply {
            id = View.generateViewId()
            text = getString(R.string.right_hand_drive)
            setTextColor(Color.WHITE)
            isChecked = rightHandDrive
        }
        group.addView(left)
        group.addView(right)
        group.setOnCheckedChangeListener { _, checkedId ->
            rightHandDrive = checkedId == right.id
            updateResolutionMenu()
        }
        section.addView(
            group,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )
        return section
    }

    private fun buildFullscreenSection(): View {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        section.addView(
            menuText(getString(R.string.fullscreen), 20f, MENU_SECONDARY),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        section.addView(
            settingsSwitchRow(
                label = getString(R.string.hide_top_bar),
                checked = hideTopBar,
                description = getString(R.string.hide_the_status_bar),
            ) { checked ->
                hideTopBar = checked
                applyFullscreenMode()
                refreshDisplaySizeAfterLayout()
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) },
        )
        section.addView(
            settingsSwitchRow(
                label = getString(R.string.hide_bottom_bar),
                checked = hideBottomBar,
                description = getString(R.string.hide_the_navigation_bar),
            ) { checked ->
                hideBottomBar = checked
                applyFullscreenMode()
                refreshDisplaySizeAfterLayout()
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) },
        )
        return section
    }

    private fun buildSafeAreaSection(): View {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        section.addView(
            menuText(getString(R.string.safe_area), 20f, MENU_SECONDARY),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        val summary = menuText("", 15f, MENU_ACCENT)
        section.addView(
            summary,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) },
        )
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        buttons.addView(
            Button(this).apply {
                text = getString(R.string.set)
                isAllCaps = false
                setOnClickListener { openSafeAreaEditor() }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        buttons.addView(
            Button(this).apply {
                text = getString(R.string.reset)
                isAllCaps = false
                setOnClickListener { resetSafeAreaForCurrentSize() }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
            },
        )
        section.addView(
            buttons,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) },
        )
        section.addView(
            settingsSwitchRow(
                label = getString(R.string.draw_outside_safe_area),
                checked = safeAreaDrawOutside,
                description = getString(R.string.allow_carplay_ui_outside_the_safe_area),
            ) { checked ->
                safeAreaDrawOutside = checked
                updateResolutionMenu()
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) },
        )
        safeAreaSummaryView = summary
        updateSafeAreaSummary()
        return section
    }

    private fun buildSafeAreaEditor(): View {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
        }
        val editor = SafeAreaEditorView(this)
        overlay.addView(
            editor,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        overlay.addView(
            menuText(getString(R.string.safe_area), 24f, Color.WHITE, bold = true).apply {
                setPadding(dp(16), dp(12), dp(16), dp(8))
            },
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ),
        )
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(10), dp(16), dp(16))
        }
        controls.addView(
            Button(this).apply {
                text = getString(R.string.cancel)
                isAllCaps = false
                setOnClickListener { closeSafeAreaEditor() }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        controls.addView(
            Button(this).apply {
                text = getString(R.string.save)
                isAllCaps = false
                setOnClickListener { saveSafeAreaEditor() }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
            },
        )
        overlay.addView(
            controls,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ),
        )
        safeAreaEditorView = editor
        return overlay
    }

    private fun settingsInputRow(
        label: String,
        value: String,
        password: Boolean = false,
        numeric: Boolean = false,
        onInputCreated: ((EditText) -> Unit)? = null,
        onChanged: (String) -> Unit,
    ): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            menuText(label, 18f, MENU_SECONDARY).apply {
                gravity = Gravity.CENTER_VERTICAL
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        addView(
            EditText(this@CarPlayHostActivity).apply {
                setText(value)
                textSize = 18f
                setTextColor(Color.WHITE)
                setHintTextColor(MENU_SECONDARY)
                tintBackgroundCompat(MENU_ACCENT)
                minHeight = dp(48)
                isSingleLine = true
                inputType = when {
                    numeric -> InputType.TYPE_CLASS_NUMBER
                    password -> InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_VARIATION_PASSWORD or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
                addTextChangedListener(afterTextChanged(onChanged))
                onInputCreated?.invoke(this)
            },
            LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { marginStart = dp(12) },
        )
    }

    private fun settingsSwitchRow(
        label: String,
        checked: Boolean,
        description: String,
        onChanged: (Boolean) -> Unit,
    ): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            menuText(label, 18f, MENU_SECONDARY),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        addView(
            Switch(this@CarPlayHostActivity).apply {
                isChecked = checked
                contentDescription = description
                applyMenuSwitchTints()
                setOnCheckedChangeListener { _, value -> onChanged(value) }
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    private fun afterTextChanged(onChanged: (String) -> Unit): TextWatcher =
        object : TextWatcher {
            override fun beforeTextChanged(
                text: CharSequence?,
                start: Int,
                count: Int,
                after: Int,
            ) = Unit

            override fun onTextChanged(
                text: CharSequence?,
                start: Int,
                before: Int,
                count: Int,
            ) = Unit

            override fun afterTextChanged(text: Editable?) {
                onChanged(text?.toString().orEmpty())
            }
        }

    private fun buildHotspotModeSection(): View {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        section.addView(
            menuText(getString(R.string.wi_fi_session), 20f, MENU_SECONDARY),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        val group = RadioGroup(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val modes = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(WirelessHotspotMode.WIFI_P2P to getString(R.string.wi_fi_p2p_5_ghz))
            }
            add(WirelessHotspotMode.MANUAL to getString(R.string.built_in_car_hotspot))
        }
        var selectedId = View.NO_ID
        for ((mode, label) in modes) {
            val button = RadioButton(this).apply {
                id = View.generateViewId()
                text = label
                textSize = 18f
                setTextColor(MENU_SECONDARY)
                tintRadioCompat()
                tag = mode
                isChecked = wirelessHotspotMode == mode
            }
            if (wirelessHotspotMode == mode) selectedId = button.id
            group.addView(
                button,
                RadioGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        if (selectedId != View.NO_ID) group.check(selectedId)
        group.setOnCheckedChangeListener { radioGroup, checkedId ->
            val selected = radioGroup.findViewById<RadioButton>(checkedId)
                ?.tag as? WirelessHotspotMode
                ?: return@setOnCheckedChangeListener
            if (wirelessHotspotMode == selected) return@setOnCheckedChangeListener
            wirelessHotspotMode = selected
            hotspotStatus = HotspotStatus(state = if (wirelessEnabled) getString(R.string.hotspot_state_stopped) else getString(R.string.hotspot_state_off))
            updateHotspotStatusBlock()
            updateManualHotspotFields()
            appendLog(
                "Wi-Fi session mode: ${hotspotModeLabel(wirelessHotspotMode)}; " +
                    "applies when settings close",
            )
        }
        section.addView(
            group,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        val manualFields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        manualFields.addView(
            settingsInputRow(getString(R.string.hotspot_ssid), manualHotspotSsid) { value ->
                manualHotspotSsid = value
                manualHotspotErrorView?.visibility = View.GONE
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        manualFields.addView(
            settingsChoiceRow(
                label = getString(R.string.band),
                options = listOf(
                    ManualHotspotBand.AUTO to getString(R.string.auto),
                    ManualHotspotBand.GHZ_2_4 to getString(R.string.s_2_4_ghz),
                    ManualHotspotBand.GHZ_5 to getString(R.string.s_5_ghz),
                ),
                selected = manualHotspotBand,
            ) { value ->
                manualHotspotBand = value
                manualHotspotErrorView?.visibility = View.GONE
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) },
        )

        manualFields.addView(
            settingsInputRow(
                label = getString(R.string.channel_0_auto),
                value = manualHotspotChannel.toString(),
                numeric = true,
            ) { value ->
                manualHotspotChannel = value.toIntOrNull() ?: -1
                manualHotspotErrorView?.visibility = View.GONE
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) },
        )

        manualFields.addView(
            settingsInputRow(
                label = getString(R.string.hotspot_password),
                value = manualHotspotPassphrase,
                password = true,
            ) { value ->
                manualHotspotPassphrase = value
                manualHotspotErrorView?.visibility = View.GONE
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) },
        )

        manualFields.addView(
            settingsChoiceRow(
                label = getString(R.string.security),
                options = listOf(
                    ManualHotspotSecurity.OPEN to getString(R.string.open),
                    ManualHotspotSecurity.WPA2 to getString(R.string.wpa2),
                    ManualHotspotSecurity.WPA3_TRANSITION to getString(R.string.wpa3_transition),
                    ManualHotspotSecurity.WPA3 to getString(R.string.wpa3),
                ),
                selected = manualHotspotSecurity,
            ) { value ->
                manualHotspotSecurity = value
                manualHotspotErrorView?.visibility = View.GONE
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) },
        )

        val error = menuText("", 14f, Color.rgb(0xff, 0x7a, 0x7a)).apply {
            visibility = View.GONE
        }
        manualFields.addView(
            error,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )

        section.addView(
            manualFields,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )
        manualHotspotFields = manualFields
        manualHotspotErrorView = error
        updateManualHotspotFields()
        return section
    }

    private fun updateManualHotspotFields() {
        val visible = wirelessHotspotMode == WirelessHotspotMode.MANUAL
        manualHotspotFields?.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) manualHotspotErrorView?.visibility = View.GONE
    }

    private fun validateMfiSettings(): Boolean {
        val error = when {
            mfiTarget == MfiTarget.I2C && mfiI2cPath.isBlank() ->
                getString(R.string.i2c_device_path_is_required)
            mfiTarget == MfiTarget.REMOTE && remoteMfiServer.isBlank() ->
                getString(R.string.remote_server_address_is_required)
            mfiTarget == MfiTarget.REMOTE &&
                !remoteMfiServer.trim().startsWith("http://") &&
                !remoteMfiServer.trim().startsWith("https://") ->
                getString(R.string.remote_server_address_must_start_with_http_or_https)
            '\u0000' in mfiI2cPath -> getString(R.string.i2c_device_path_contains_u_0000)
            '\u0000' in remoteMfiServer -> getString(R.string.remote_server_address_contains_u_0000)
            '\u0000' in remoteMfiToken -> getString(R.string.remote_token_contains_u_0000)
            else -> null
        }
        mfiErrorView?.text = error.orEmpty()
        mfiErrorView?.visibility = if (error == null) View.GONE else View.VISIBLE
        return error == null
    }

    private fun usesGeelyFactoryHotspot(): Boolean =
        wirelessEnabled && wirelessHotspotMode == WirelessHotspotMode.MANUAL &&
            com.shilapi.xcertplay.network.GeelyFactoryHotspot.enabled(this)

    private fun validateManualHotspotSettings(): Boolean {
        if (wirelessHotspotMode != WirelessHotspotMode.MANUAL || usesGeelyFactoryHotspot()) return true
        val error = when {
            manualHotspotSsid.isBlank() -> getString(R.string.hotspot_ssid_is_required)
            manualHotspotSsid.encodeToByteArray().size > 32 ->
                getString(R.string.hotspot_ssid_must_be_at_most_32_utf_8_bytes)
            '\u0000' in manualHotspotSsid -> getString(R.string.hotspot_ssid_contains_u_0000)
            manualHotspotChannel !in 0..196 -> getString(R.string.channel_must_be_0_or_1_196)
            manualHotspotChannel != 0 &&
                !isManualHotspotChannelCompatible(manualHotspotBand, manualHotspotChannel) ->
                getString(R.string.channel_is_not_valid_for_the_selected_band)
            '\u0000' in manualHotspotPassphrase -> getString(R.string.hotspot_password_contains_u_0000)
            manualHotspotSecurity == ManualHotspotSecurity.OPEN &&
                manualHotspotPassphrase.isNotEmpty() ->
                getString(R.string.password_must_be_empty_when_security_is_open)
            manualHotspotSecurity != ManualHotspotSecurity.OPEN &&
                manualHotspotPassphrase.length !in 8..63 ->
                getString(R.string.wpa2_wpa3_password_must_be_8_63_characters)
            else -> null
        }
        manualHotspotErrorView?.text = error.orEmpty()
        manualHotspotErrorView?.visibility = if (error == null) View.GONE else View.VISIBLE
        return error == null
    }

    private fun hotspotModeLabel(mode: WirelessHotspotMode): String = when (mode) {
        WirelessHotspotMode.WIFI_P2P -> getString(R.string.wi_fi_p2p_5_ghz)
        WirelessHotspotMode.LOCAL_ONLY_HOTSPOT -> getString(R.string.localonlyhotspot)
        WirelessHotspotMode.MANUAL -> getString(R.string.manual_hotspot)
    }

    private fun menuText(
        text: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
    ): TextView = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        includeFontPadding = false
    }

    private fun updateHotspotStatus(status: CarPlayStatus) {
        if (!wirelessEnabled) return
        hotspotStatus = when (status) {
            CarPlayStatus.StartingHotspot -> HotspotStatus(state = getString(R.string.starting))
            is CarPlayStatus.HotspotReady -> HotspotStatus(
                state = getString(R.string.ready),
                ssid = status.ssid,
                band = status.band,
                channel = status.channel,
                backend = status.backend,
            )
            CarPlayStatus.WaitingForPairedIphone ->
                hotspotStatus.copy(state = getString(R.string.waiting_for_paired_iphone))
            CarPlayStatus.ConnectingBluetooth ->
                hotspotStatus.copy(state = getString(R.string.connecting_bluetooth))
            CarPlayStatus.RunningWireless ->
                hotspotStatus.copy(state = getString(R.string.running))
            CarPlayStatus.WirelessActive ->
                hotspotStatus.copy(state = getString(R.string.active))
            CarPlayStatus.AttachingNetwork ->
                hotspotStatus.copy(state = getString(R.string.starting_airplay_service))
            is CarPlayStatus.Failed -> hotspotStatus.copy(state = getString(R.string.error))
            else -> return
        }
        updateHotspotStatusBlock()
    }

    private fun updateHotspotStatusBlock() {
        if (!wirelessEnabled) {
            hotspotStatusView?.text = getString(R.string.wireless_hotspot_off)
            return
        }
        val status = hotspotStatus
        hotspotStatusView?.text = buildString {
            append(getString(R.string.hotspot_wireless_prefix)).append(status.state)
            status.ssid?.let { append(getString(R.string.hotspot_ssid_prefix)).append(it) }
            status.backend?.let { append(getString(R.string.hotspot_backend_prefix)).append(hotspotBackendLabel(it)) }
            status.band?.let { append(getString(R.string.hotspot_band_prefix)).append(hotspotBandLabel(it)) }
            status.channel?.let {
                append(getString(R.string.hotspot_channel_prefix)).append(if (it == 0) getString(R.string.auto_label) else it.toString())
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> settingsChoiceRow(
        label: String,
        options: List<Pair<T, String>>,
        selected: T,
        onSelected: (T) -> Unit,
    ): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(
            menuText(label, 18f, MENU_SECONDARY),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        val group = RadioGroup(this@CarPlayHostActivity).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        var selectedId = View.NO_ID
        for ((value, text) in options) {
            val button = RadioButton(this@CarPlayHostActivity).apply {
                id = View.generateViewId()
                this.text = text
                textSize = 17f
                setTextColor(MENU_SECONDARY)
                tintRadioCompat()
                tag = value
                isChecked = value == selected
            }
            if (value == selected) selectedId = button.id
            group.addView(
                button,
                RadioGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        if (selectedId != View.NO_ID) group.check(selectedId)
        group.setOnCheckedChangeListener { radioGroup, checkedId ->
            val value = radioGroup.findViewById<RadioButton>(checkedId)?.tag as? T ?: return@setOnCheckedChangeListener
            onSelected(value)
        }
        addView(
            group,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    private fun updateResolutionMenu() {
        resolutionValueView?.text = CarPlayDisplayScale.label(displayScaleTenths)
        val native = activeDisplaySize ?: currentActivitySize()
        val resolution = if (native == null) {
            getString(R.string.handshake_resolution_waiting_for_display)
        } else {
            val negotiated = CarPlayDisplayScale.apply(
                AirPlayDisplayConfig(
                    widthPixels = native.width,
                    heightPixels = native.height,
                    widthPhysicalMm = widthPhysicalMm,
                    fps = fps,
                ),
                displayScaleTenths,
            )
            "${getString(R.string.resolution_handshake_prefix)}${native.width} x ${native.height} -> " +
                "${negotiated.widthPixels} x ${negotiated.heightPixels}"
        }
        val transport = if (!hevcEnabled) {
            "H.264"
        } else {
            "HEVC (H.265, ${if (hevcSoftwareDecoderEnabled) "software" else "hardware"})"
        }
        val fullscreen = buildString {
            append(if (hideTopBar) getString(R.string.fullscreen_top_hidden) else getString(R.string.fullscreen_top_shown))
            append(", ")
            append(if (hideBottomBar) getString(R.string.fullscreen_bottom_hidden) else getString(R.string.fullscreen_bottom_shown))
        }
        resolutionPreviewView?.text = buildString {
            append(resolution).append('\n')
            append(getString(R.string.preview_identity)).append(normalizedManufacturer()).append(" / ")
                .append(normalizedModel()).append('\n')
            append(getString(R.string.preview_oem_label)).append(oemLabel.ifBlank { getString(R.string.preview_empty) }).append('\n')
            append(getString(R.string.preview_frame_rate)).append(fps).append(" fps\n")
            append(getString(R.string.preview_detected_maximum))
                .append(maximumDetectedWidthPixels).append(" x ")
                .append(maximumDetectedHeightPixels).append(" px\n")
            append(getString(R.string.preview_physical_reference))
                .append(
                    when (physicalSizeBasis) {
                        AirPlayPhysicalSizeBasis.WIDTH -> getString(R.string.basis_widest_width)
                        AirPlayPhysicalSizeBasis.HEIGHT -> getString(R.string.basis_longest_height)
                    },
                )
                .append(" = ").append(widthPhysicalMm).append(" mm\n")
            native?.let { size ->
                val physical = resolvePhysicalSize(size)
                append(getString(R.string.preview_carplay_physical_size))
                    .append(physical.widthMm).append(" x ")
                    .append(physical.heightMm).append(" mm\n")
            }
            append(getString(R.string.preview_driving_side)).append(if (rightHandDrive) getString(R.string.driving_side_right) else getString(R.string.driving_side_left)).append('\n')
            append(getString(R.string.preview_fullscreen)).append(fullscreen).append('\n')
            append(getString(R.string.preview_video_transport)).append(transport).append('\n')
            append(getString(R.string.preview_location_reporting))
                .append(if (locationReportingEnabled) getString(R.string.enabled_value) else getString(R.string.disabled_value))
                .append('\n')
            if (advancedAudioChannelMappingSupported) {
                append(getString(R.string.preview_audio_channel_mapping))
                    .append(if (advancedAudioChannelMapping) getString(R.string.mapping_aaos_buses) else getString(R.string.mapping_mobile_compatible))
                    .append('\n')
            }
            append(safeAreaSummary())
        }
    }

    private data class CanvasSupport(val supported: Boolean, val reason: String, val details: String)

    private fun largerCanvasSupport(display: AirPlayDisplayConfig): CanvasSupport = try {
        val mime = if (hevcEnabled) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        // Match MediaCodec.createDecoderByType's first suitable decoder; do not silently force
        // an enlarged stream through a software decoder on a slower head unit.
        val decoder = com.shilapi.xcertplay.media.CodecCompat.videoDecoderFor(mime)
        if (decoder == null) {
            CanvasSupport(false, "no_decoder", "Decoder capability mime=$mime result=no_decoder")
        } else {
            val hardware = if (Build.VERSION.SDK_INT >= 29) decoder.isHardwareAccelerated
                else !decoder.name.startsWith("OMX.google.") && !decoder.name.startsWith("c2.android.")
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
                CanvasSupport(
                    !hardware,
                    if (hardware) "capabilities_unavailable" else "software_decoder",
                    "Decoder capability query skipped mime=$mime hardware=$hardware reason=video_capabilities_need_api21",
                )
            } else {
                val video = decoder.getCapabilitiesForType(mime).videoCapabilities
                val sizeSupported = video?.isSizeSupported(display.widthPixels, display.heightPixels) == true
                val rateSupported = sizeSupported && video?.areSizeAndRateSupported(
                    display.widthPixels, display.heightPixels, display.fps.toDouble()) == true
                val reason = when {
                    !hardware -> "software_decoder"
                    hevcEnabled && hevcSoftwareDecoderEnabled -> "software_hevc_selected"
                    video == null -> "no_video_capabilities"
                    !sizeSupported -> "canvas_dimensions_unsupported"
                    !rateSupported -> "frame_rate_unsupported"
                    else -> "supported"
                }
                CanvasSupport(reason == "supported", reason,
                    "Decoder capability codec=${decoder.name} mime=$mime hardware=$hardware " +
                        "sizeSupported=$sizeSupported rateSupported=$rateSupported " +
                        "widths=${video?.supportedWidths} heights=${video?.supportedHeights} " +
                        "alignment=${video?.widthAlignment}x${video?.heightAlignment} " +
                        "fpsRange=${video?.supportedFrameRates} result=$reason")
            }
        }
    } catch (error: Exception) {
        CanvasSupport(false, "capability_query_${error.javaClass.simpleName}",
            "Decoder capability query failed error=${error.javaClass.simpleName}")
    }

    @Suppress("DEPRECATION")
    private fun projectionStartupSize(windowSize: DisplaySize): DisplaySize {
        // Home keeps OEM bars until MAIN readiness, but negotiating that temporary height would
        // restart a working transport as soon as the first picture hides the bars (590 -> 720 on H53).
        // Reserve the final full-screen canvas without changing the current window chrome. A narrow
        // camera/multi-window view retains its existing sizing; rotation and explicit bar preferences
        // still invalidate the session through displayLayoutChanged().
        if (Build.VERSION.SDK_INT >= 20 && !(hideTopBar && hideBottomBar)) return windowSize
        val real = android.graphics.Point()
        windowManager.defaultDisplay.getRealSize(real)
        return if (real.x == windowSize.width && real.y >= windowSize.height) {
            DisplaySize(real.x, real.y)
        } else {
            windowSize
        }
    }

    private fun createAirPlayConfig(windowSize: DisplaySize): AirPlayConfig {
        val size = projectionStartupSize(windowSize)
        if (!com.shilapi.xcertplay.media.H52VideoCapabilities.supportsHevc()) hevcEnabled = false
        val physical = resolvePhysicalSize(size)
        val baseDisplay = AirPlayDisplayConfig(
            widthPixels = size.width,
            heightPixels = size.height,
            widthPhysicalMm = physical.widthMm,
            heightPhysicalMm = physical.heightMm,
            fps = fps,
        )
        val resolutionDisplay = CarPlayDisplayScale.apply(baseDisplay, displayScaleTenths)
        val requestedPercent = uiScalePercent
        var scaledDisplay = CarPlayUiScale.apply(resolutionDisplay, uiScalePercent)
        val candidate = scaledDisplay
        val support = when {
            uiScalePercent >= CarPlayUiScale.DEFAULT -> CanvasSupport(true, "not_enlarging", "Decoder capability enlargement check not required")
            scaledDisplay === resolutionDisplay -> CanvasSupport(false, "canvas_4k_limit", "Decoder capability check skipped: canvas exceeds enlargement limit")
            else -> largerCanvasSupport(scaledDisplay)
        }
        if (!support.supported) {
            scaledDisplay = resolutionDisplay
            uiScalePercent = CarPlayUiScale.DEFAULT
            AirPlayPersistence.saveUiScalePercent(this, uiScalePercent)
            appendLog("Larger CarPlay canvas unavailable reason=${support.reason}; using Default icon and text size")
            runOnUiThread {
                android.widget.Toast.makeText(this,
                    getString(R.string.this_head_unit_cannot_use_the_smaller_size_at_this_resolut),
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
        appendLog("CarPlay size=${CarPlayUiScale.label(uiScalePercent)} canvas=${scaledDisplay.widthPixels}x${scaledDisplay.heightPixels}")
        val display = scaledDisplay.copy(
            safeArea = AirPlaySafeArea.toInsets(
                mapping = AirPlayPersistence.loadSafeAreaRect(this, size.width, size.height),
                activityWidthPixels = size.width,
                activityHeightPixels = size.height,
                displayWidthPixels = scaledDisplay.widthPixels,
                displayHeightPixels = scaledDisplay.heightPixels,
            ),
            safeAreaDrawOutside = safeAreaDrawOutside,
        )
        val requestSummary = "Display request selected=${CarPlayUiScale.label(requestedPercent)} percent=$requestedPercent " +
            "surface=${size.width}x${size.height} resolution=${displayScaleTenths * 10}% " +
            "base=${resolutionDisplay.widthPixels}x${resolutionDisplay.heightPixels} " +
            "candidate=${candidate.widthPixels}x${candidate.heightPixels} fps=$fps " +
            "codec=${if (hevcEnabled) "HEVC" else "H.264"} softwareHevc=$hevcSoftwareDecoderEnabled"
        val effectiveSummary = "Display effective percent=$uiScalePercent " +
            "canvas=${display.widthPixels}x${display.heightPixels} decision=${support.reason} " +
            "physical=${physical.widthMm}x${physical.heightMm}mm safeArea=${display.safeArea} " +
            "drawOutside=${display.safeAreaDrawOutside}"
        displayDiagnosticAttempt = DisplayDiagnosticSnapshot.begin(this, requestSummary, support.details, effectiveSummary)
        appendLog(requestSummary)
        appendLog(support.details)
        appendLog(effectiveSummary)
        return AirPlayConfig(
            deviceName = "DiPlay",
            deviceId = DiPlayBootstrap.deviceId(airPlayIdentity),
            btMac = DiPlayBluetooth.localAddress(this) ?: DiPlayBootstrap.deviceId(airPlayIdentity),
            sourceVersion = "950.7.1",
            main = display,
            cluster = clusterDisplayConfig(),
            rightHandDrive = rightHandDrive,
            hevc = hevcEnabled,
            microphone = microphoneAvailable,
            manufacturer = normalizedManufacturer(),
            model = normalizedModel(),
            oemLabel = oemLabel,
            icons = listOf(loadAirPlayIcon()),
            videoInCar = com.shilapi.xcertplay.hud.BydOutputSettings.videoWhileParked(this),
        )
    }

    private fun loadAirPlayIcon(): AirPlayIcon {
        val customBytes = try {
            AirPlayPersistence.loadCustomAirPlayIconFile(this)?.readBytes()
        } catch (_: Exception) {
            null
        }
        if (customBytes != null) {
            decodeAirPlayIcon(customBytes)?.let { return it }
            AirPlayPersistence.clearCustomAirPlayIcon(this)
        }
        return decodeAirPlayIcon(defaultAirPlayIconBytes())
            ?: throw IllegalStateException("Packaged AirPlay icon is invalid")
    }

    private fun decodeAirPlayIcon(encoded: ByteArray): AirPlayIcon? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(encoded, 0, encoded.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
            bounds.outWidth != bounds.outHeight
        ) {
            return null
        }
        return AirPlayIcon(bounds.outWidth, bounds.outHeight, encoded)
    }

    private fun defaultAirPlayIconBytes(): ByteArray =
        // Shown in CarPlay's app list as the "back to the car" button.
        resources.openRawResource(R.raw.ic_car_home).use { it.readBytes() }

    private fun updateAirPlayIconPreview() {
        val preview = iconPreviewView ?: return
        val custom = AirPlayPersistence.loadCustomAirPlayIconFile(this)
        var customBitmap: Bitmap? = null
        if (custom != null) {
            customBitmap = BitmapFactory.decodeFile(custom.absolutePath)
            if (customBitmap == null) {
                AirPlayPersistence.clearCustomAirPlayIcon(this)
            }
        }
        val bitmap = customBitmap ?: BitmapFactory.decodeResource(resources, R.raw.placeholder_icon)
        preview.setImageBitmap(bitmap)
        iconStatusView?.text =
            if (customBitmap != null) getString(R.string.custom_1_1_icon) else getString(R.string.default_placeholder_icon)
    }

    private fun currentActivitySize(): DisplaySize? {
        val view = videoView
        if (view != null && view.width > 0 && view.height > 0) {
            return DisplaySize(view.width, view.height)
        }
        return activeDisplaySize
    }

    private fun resolvePhysicalSize(size: DisplaySize): AirPlayPhysicalSizeMm =
        AirPlayDisplaySettings.resolvePhysicalSizeMm(
            currentWidthPixels = size.width,
            currentHeightPixels = size.height,
            maximumWidthPixels = maxOf(maximumDetectedWidthPixels, size.width),
            maximumHeightPixels = maxOf(maximumDetectedHeightPixels, size.height),
            referenceMillimeters = widthPhysicalMm,
            basis = physicalSizeBasis,
        )

    private fun safeAreaSummary(): String {
        val size = currentActivitySize() ?: return getString(R.string.safe_area_waiting_for_activity_size)
        val mapping = AirPlayPersistence.loadSafeAreaRect(this, size.width, size.height)
        return if (mapping == null) {
            "${getString(R.string.safe_area_full_screen_at)}${size.width} x ${size.height}"
        } else {
            getString(
                R.string.safe_area_mapping_summary,
                mapping.width, mapping.height, mapping.left, mapping.top, size.width, size.height,
            )
        }
    }

    private fun updateSafeAreaSummary() {
        safeAreaSummaryView?.text = safeAreaSummary()
    }

    private fun openSafeAreaEditor() {
        val size = currentActivitySize()
        if (size == null) {
            appendLog("Safe area editor is unavailable before display layout")
            return
        }
        val editorView = safeAreaEditorView ?: return
        val initial = AirPlayPersistence.loadSafeAreaRect(this, size.width, size.height)
            ?: AirPlaySafeArea.default(size.width, size.height)
        safeAreaEditSize = size
        safeAreaEditorActive = true
        // Keep the current activity size; changing system bars here would remap the safe area.
        settingsMenu?.visibility = View.GONE
        safeAreaEditor?.visibility = View.VISIBLE
        editorView.setRect(initial, size.width, size.height)
        appendLog(
            "Safe area editor opened for ${size.width}x${size.height}; " +
                "drag the four boundaries",
        )
    }

    private fun closeSafeAreaEditor() {
        if (!safeAreaEditorActive) return
        safeAreaEditorActive = false
        safeAreaEditSize = null
        safeAreaEditor?.visibility = View.GONE
        settingsMenu?.visibility = View.VISIBLE
        updateSafeAreaSummary()
        updateResolutionMenu()
        appendLog("Safe area editor closed")
    }

    private fun saveSafeAreaEditor() {
        val size = safeAreaEditSize ?: currentActivitySize() ?: return
        val rect = safeAreaEditorView?.currentRectForSource() ?: return
        AirPlayPersistence.saveSafeAreaRect(this, size.width, size.height, rect)
        appendLog(
            "Safe area saved for ${size.width}x${size.height}: " +
                "${rect.width}x${rect.height} at (${rect.left}, ${rect.top})",
        )
        closeSafeAreaEditor()
    }

    private fun resetSafeAreaForCurrentSize() {
        val size = currentActivitySize()
        if (size == null) {
            appendLog("Safe area reset is unavailable before display layout")
            return
        }
        AirPlayPersistence.clearSafeAreaRect(this, size.width, size.height)
        updateSafeAreaSummary()
        updateResolutionMenu()
        appendLog("Safe area reset to full screen for ${size.width}x${size.height}")
    }

    private fun refreshDisplaySizeAfterLayout() {
        videoView?.post {
            val view = videoView ?: return@post
            scheduleDisplaySize(view.width, view.height)
        }
    }

    private fun normalizedManufacturer(): String =
        manufacturer.trim().ifBlank { AirPlayPersistence.DEFAULT_MANUFACTURER }

    private fun normalizedModel(): String =
        model.trim().ifBlank { AirPlayPersistence.DEFAULT_MODEL }

    private fun createMediaSink(
        videoWidth: Int,
        videoHeight: Int,
        controllerGeneration: Int,
        performance: com.shilapi.xcertplay.compat.GeelyMediaOptions,
    ): AndroidMediaSink {
        // Capture this session's log: late decoder shutdown must not write into a new session.
        val diagnosticLog = sessionLog
        return AndroidMediaSink(
            performance = performance,
            surface = null,
            videoWidth = videoWidth,
            videoHeight = videoHeight,
            preferSoftwareHevcDecoder = hevcSoftwareDecoderEnabled,
            advancedAudioChannelMapping = advancedAudioChannelMapping,
            audioFocusEnabled = AirPlayPersistence.loadAudioFocusEnabled(this),
            mediaChannel = AirPlayPersistence.loadMediaAudioChannel(this),
            navigationChannel = AirPlayPersistence.loadNavigationAudioChannel(this),
            geelyAudioRouting = geelyAudioRouting,
            geelyNavigationAlert = geelyNavigationAlert,
            context = this,
            navigationStreamType = navigationStreamType,
            onScreenStreamActiveChanged = { type, active ->
                onScreenStreamStateChanged(controllerGeneration, type, active)
            },
            onMainVideoRendered = {
                // The sink OWNS main-stream readiness (per epoch). This listener only re-evaluates the
                // reveal on the UI thread; the generation guard rejects a superseded controller's late
                // callback, and the reveal reads sink.mainVideoReady() (current epoch) at that time.
                mainHandler.post {
                    if (restartGeneration == controllerGeneration && !isFinishing && !isDestroyed) {
                        updateDebugOverlays()
                    }
                }
            },
            mediaBufferMillis = AirPlayPersistence.loadMediaBufferMillis(this),
            h53WirelessAacEnabled = wirelessEnabled &&
                com.shilapi.xcertplay.network.GeelyFactoryHotspot.enabled(this),
            audibleAudioFeedback = audibleAudioFeedback(),
            pacedVideoOutput = pacedVideoOutput(),
            onAudioDiagnostic = { message ->
                if (!RuntimeDiagnostics.enabled()) return@AndroidMediaSink
                if (message.startsWith("AAC: ")) {
                    // Only the gated Wi-Fi AAC diagnostics use this prefix. Do not let
                    // session-file writes/rotation run on the audio renderer thread.
                    AsyncDiagnosticLog.appendAac(diagnosticLog, message)
                } else if (message.startsWith("Microphone: ")) {
                    AsyncDiagnosticLog.append(diagnosticLog, message)
                } else {
                    diagnosticLog?.append(formattedLogLine(message, System.currentTimeMillis()))
                }
            },
            onMediaAudioChanged = { active ->
                CarPlayMediaKeys.onMediaAudioChanged(active)
            },
        )
    }

    private fun createMediaEngine(sink: AndroidMediaSink): CarPlayMediaEngine =
        CarPlayMediaEngine(
            sink = sink,
            microphoneEnabled = microphoneAvailable,
            audioCaptureDirectory = audioCaptureDirectory(),
            audioCaptureOutputProvider = com.shilapi.xcertplay.forensics.ForensicsRuntime.current()?.audioCaptureProvider(),
        )

    private fun createSessionListener(controllerGeneration: Int): AirPlaySessionListener =
        object : AirPlaySessionListener {
            private val diagnosticLog = sessionLog

            override fun onDeviceInfo(session: AirPlaySession, info: com.shilapi.xcertplay.airplay.AirPlayDeviceInfo) {
                runOnUiThread {
                    if (controllerGeneration == restartGeneration && info.name.isNotBlank()) {
                        CarPlayBackgroundSession.updatePhoneName(this@CarPlayHostActivity, info.name)
                    }
                }
            }

            override fun onSessionActive(session: AirPlaySession) {
                runOnUiThread {
                    if (controllerGeneration != restartGeneration ||
                        !CarPlayBackgroundSession.isOwner(this@CarPlayHostActivity) ||
                        controller?.currentAirPlaySession() !== session) return@runOnUiThread
                    wheelInput?.invalidate()
                    activeAirPlaySession = session
                    CarPlayBackgroundSession.active = true
                    // Repeated RECORD from the same phone cannot repair its failed tunnel or listener.
                    if (pendingReconnect?.recovered() == false) return@runOnUiThread
                    if (reconnectScheduled) cancelReconnect()
                    reconnectAttempts = 0
                    retryingConnection = false
                    if (hostUiDestroyed) return@runOnUiThread
                    lastFailureMessage = null
                    lastFailureAdvice = null
                    currentConnectionStatus = null
                    currentStageStartedAtMillis = 0L
                    mainHandler.removeCallbacks(showStageElapsedNotice)
                    val activeTitle = connectionUiText(
                        "CarPlay 会话已建立",
                        "CarPlay session active",
                    )
                    connectionStageView?.text = activeTitle
                    connectionGuidanceView?.text = connectionUiText(
                        "会话已建立；主视频流出现后将切换为全屏 CarPlay。",
                        "The session is active; full-screen CarPlay appears when the main video stream starts.",
                    )
                    lastConfirmedStage = connectionUiText("CarPlay 会话已建立", "CarPlay session established")
                    connectionFailureView?.visibility = View.GONE
                    connectionConfirmedStageView?.text = connectionUiText(
                        "最近确认节点：${lastConfirmedStage}",
                        "Last confirmed milestone: ${lastConfirmedStage}",
                    )
                    connectionConfirmedStageView?.visibility = View.VISIBLE
                    syncAirPlayDarkMode()
                    updateDebugOverlays()
                    if (menuOpen) return@runOnUiThread
                    appendLog("AirPlay session active")
                }
            }

            override fun onSessionEnded(session: AirPlaySession) {
                runOnUiThread {
                    // The controller may have accepted another RECORD while this callback was queued.
                    // No active session also covers a failed handshake before the first RECORD.
                    if (controllerGeneration != restartGeneration ||
                        !CarPlayBackgroundSession.isOwner(this@CarPlayHostActivity) ||
                        controller?.currentAirPlaySession() != null) return@runOnUiThread
                    wheelInput?.invalidate()
                    activeAirPlaySession = null
                    CarPlayBackgroundSession.active = false
                    if (hostUiDestroyed || menuOpen) return@runOnUiThread
                    activeScreenStreamTypes.clear()
                    setConnectionStage(getString(R.string.carplay_session_ended_reconnecting))
                    appendLog("AirPlay session ended; reconnecting from scratch")
                    reconnectAfterLoss("AirPlay session ended", ReconnectCause.SESSION)
                }
            }

            override fun onTransportError(message: String) {
                runOnUiThread {
                    if (hostUiDestroyed || menuOpen || controllerGeneration != restartGeneration) {
                        return@runOnUiThread
                    }
                    activeScreenStreamTypes.clear()
                    renderConnectionStatus(CarPlayStatus.Failed(message), getString(R.string.transport_error_reconnecting))
                    appendLog("CarPlay transport error: $message; reconnecting from scratch")
                    reconnectAfterLoss("CarPlay transport error: $message", ReconnectCause.TRANSPORT)
                }
            }

            override fun onDebugLog(message: String) {
                if (!RuntimeDiagnostics.enabled()) return
                if (DiagnosticRedactor.redact(message) == null) return
                // Field samples belong to this controller's private log, even with the menu open.
                if (message.startsWith("GEELY_NAV_FIELDS ")) {
                    AsyncDiagnosticLog.append(diagnosticLog, message)
                    return
                }
                if (message.startsWith(CarPlayController.CONNECTION_DIAGNOSTIC_PREFIX + " ")) {
                    // Retain old-controller teardown evidence without accepting its UI/session state.
                    AsyncDiagnosticLog.append(diagnosticLog, message)
                    if (controllerGeneration == restartGeneration) {
                        runOnUiThread {
                            if (!hostUiDestroyed && !menuOpen && controllerGeneration == restartGeneration) {
                                appendUiLogOnly(message)
                            }
                        }
                    }
                    return
                }
                runOnUiThread {
                    if (hostUiDestroyed || controllerGeneration != restartGeneration) {
                        return@runOnUiThread
                    }
                    DisplayDiagnosticSnapshot.record(this@CarPlayHostActivity, displayDiagnosticAttempt, message)
                    if (menuOpen) return@runOnUiThread
                    if (message.startsWith(PROTOCOL_TRACE_PREFIX)) {
                        appendFileLog(message)
                    } else {
                        appendLog(message)
                    }
                }
            }
        }

    private fun createStatusReporter(
        controllerGeneration: Int,
    ): (CarPlayStatus) -> Unit = { status ->
        val update = Runnable {
            if (!hostUiDestroyed && !menuOpen && controllerGeneration == restartGeneration) {
                if (status is CarPlayStatus.Failed && status.tunnelCurrent?.invoke() == false) return@Runnable
                if (status is CarPlayStatus.Failed && status.startupStalled && !startupStillStalled()) return@Runnable
                updateHotspotStatus(status)
                val description = statusTitle(status)
                renderConnectionStatus(status, description)
                when (status) {
                    is CarPlayStatus.Failed -> if (status.wifiResetRequired) {
                        connectionWifiRecoveryButton?.visibility = View.VISIBLE
                    } else {
                        connectionWifiRecoveryButton?.visibility = View.GONE
                        if (hotspotRecovery() == null) {
                            val cause = when {
                                status.startupStalled -> ReconnectCause.STARTUP
                                status.tunnelLost -> ReconnectCause.TUNNEL
                                else -> ReconnectCause.TRANSPORT
                            }
                            reconnectAfterLoss(description, cause, status.tunnelCurrent)
                        }
                    }
                    else -> {
                        connectionWifiRecoveryButton?.visibility = View.GONE
                    }
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) update.run() else mainHandler.post(update)
    }

    private fun adoptBackgroundSession(): Boolean {
        val snapshot = CarPlayBackgroundSession.snapshot() ?: return false
        if (snapshot.controller.isClosed()) {
            CarPlayBackgroundSession.clear(snapshot.controller)
            return false
        }
        displayDiagnosticAttempt = DisplayDiagnosticSnapshot.currentAttempt(this)
        controller = snapshot.controller
        snapshot.controller.connectionAttempt?.let(homeAttempt::begin)
        sink = snapshot.sink
        // Adopt the running session's sink-owned readiness: retarget the listener to THIS Activity
        // (not the destroyed previous host) and read sink.mainVideoReady() for the reveal. No seeding
        // from a cumulative count.
        snapshot.sink.setMainVideoReadyListener {
            mainHandler.post { if (!isFinishing && !isDestroyed) updateDebugOverlays() }
        }
        sessionDisplay = snapshot.display
        MapMirrors.reapply()
        CarPlayBackgroundSession.store(snapshot.controller, snapshot.sink, snapshot.width, snapshot.height,
            this, snapshot.display, snapshot.target) { completion ->
            runOnUiThread {
                stopSessionInPlace(completion)
            }
        }
        if (snapshot.width > 0 && snapshot.height > 0) {
            activeDisplaySize = DisplaySize(snapshot.width, snapshot.height)
        }
        videoView?.let { updateVideoLayout(it.width, it.height) }
        val generation = restartGeneration
        snapshot.controller.attachUi(
            createSessionListener(generation),
            createStatusReporter(generation),
        )
        activeAirPlaySession = snapshot.controller.currentAirPlaySession()
        CarPlayBackgroundSession.active = activeAirPlaySession != null
        snapshot.sink.setScreenStreamActiveChangedListener { type, active ->
            onScreenStreamStateChanged(generation, type, active)
        }
        currentSurface?.let(::attachSurface)
        val serviceReused = snapshot.controller.hasActiveAirPlayAttachment()
        appendLog(
            if (serviceReused) {
                "Reusing existing background CarPlay service"
            } else {
                "Reusing existing background CarPlay session"
            },
        )
        setConnectionStage(
            if (serviceReused) {
                getString(R.string.carplay_service_already_running)
            } else {
                getString(R.string.carplay_session_already_running)
            },
        )
        updateDebugOverlays()
        return true
    }

    private fun startCarPlay(size: DisplaySize) {
        if (CarPlayBackgroundSession.hasSession() && !CarPlayBackgroundSession.isOwner(this)) return
        if (shuttingDown.get() || menuOpen || handshakeResetInProgress || controller != null) return
        val controllerGeneration = restartGeneration
        // A request made through a path that did not announce itself still gets a record, from here.
        val timing = pendingTiming?.takeIf { it.isOpen }
            ?: newConnectionTiming(ConnectionTimeline.Trigger.UNSPECIFIED)
        pendingTiming = null
        homeAttempt.begin(timing)
        val projectionSize = projectionStartupSize(size)
        val prepared = try {
            createRuntimeConfig() to createAirPlayConfig(projectionSize).copy(
                mediaPerformance = com.shilapi.xcertplay.compat.GeelyMediaPerformance.load(this),
            )
        } catch (error: IllegalArgumentException) {
            val failed = CarPlayStatus.Failed(error.message ?: "Invalid saved connection settings")
            renderConnectionStatus(failed, statusTitle(failed))
            appendLog("Connection settings validation failed: ${error.javaClass.simpleName}")
            timing.end(ConnectionTimeline.Outcome.FAILED, "settings_validation")
            appendLog(statusTitle(failed))
            return
        }
        val (config, airPlayConfig) = prepared
        appendLog("Performance: controller options=${airPlayConfig.mediaPerformance}")
        val locationProvider: Iap2LocationProvider? =
            when {
                !config.locationReportingEnabled -> null
                config.identification.vehicleSpeedEnabled -> VehicleSpeedLocationProvider(
                    AndroidCarPlayLocationProvider(this),
                    com.shilapi.xcertplay.hud.BydNavigationOutputs.wheelSpeed(applicationContext),
                )
                else -> AndroidCarPlayLocationProvider(this)
            }
        appendLog(
            "Starting CarPlay controller at ${size.width}x${size.height} -> " +
                "${airPlayConfig.main.widthPixels}x${airPlayConfig.main.heightPixels} " +
                "(${CarPlayDisplayScale.label(displayScaleTenths)}) " +
                "physical=${airPlayConfig.main.widthPhysicalMm}x" +
                "${airPlayConfig.main.heightPhysicalMm}mm " +
                "video=${if (airPlayConfig.hevc) "HEVC" else "H.264"} " +
                "decoder=${if (airPlayConfig.hevc && hevcSoftwareDecoderEnabled) "software" else "hardware"} " +
                "microphone=${airPlayConfig.microphone} " +
                "location=${if (config.locationReportingEnabled) "enabled" else "disabled"}" +
                "${if (config.identification.vehicleSpeedEnabled) "+wheel-speed" else ""} " +
                "mfi=${mfiTargetLabel(config.mfiTarget)}",
        )
        Log.i(
            TAG,
            "starting controller display=${size.width}x${size.height} " +
                "negotiated=${airPlayConfig.main.widthPixels}x${airPlayConfig.main.heightPixels} " +
                "scale=${CarPlayDisplayScale.label(displayScaleTenths)} " +
                "hevc=${airPlayConfig.hevc} " +
                "softwareHevc=${airPlayConfig.hevc && hevcSoftwareDecoderEnabled} " +
                "microphone=${airPlayConfig.microphone} " +
                "location=${config.locationReportingEnabled} " +
                "mfi=${config.mfiTarget}",
        )
        val renderer = createMediaSink(
            performance = airPlayConfig.mediaPerformance,
            videoWidth = airPlayConfig.main.widthPixels,
            videoHeight = airPlayConfig.main.heightPixels,
            controllerGeneration = controllerGeneration,
        )
        sink = renderer
        currentSurface?.let(::attachSurface)
        clusterSurface?.let { renderer.setSurface(SCREEN_TYPE_ALT, it) }
        MapMirrors.reapply()
        val media = createMediaEngine(renderer)
        val pairings = AirPlayPersistence.loadPairings(this) { id, key ->
            AirPlayPersistence.savePairing(this, id, key)
        }
        val appContext = applicationContext
        val next = CarPlayController(
            context = this,
            config = config,
            airPlayConfig = airPlayConfig,
            identity = airPlayIdentity,
            pairings = pairings,
            listener = createSessionListener(controllerGeneration),
            media = media,
            reportStatus = createStatusReporter(controllerGeneration),
            loadPairRecord = { AirPlayPersistence.loadLockdownRecord(this) },
            savePairRecord = { record -> AirPlayPersistence.saveLockdownRecord(this, record) },
            clearPairRecord = { AirPlayPersistence.clearLockdownRecord(this) },
            locationProvider = locationProvider,
            vehicleStatusProvider = if (com.shilapi.xcertplay.hud.BydOutputSettings.batteryToIphone(this)) {
                com.shilapi.xcertplay.hud.BydNavigationOutputs.batteryStatus(applicationContext)
            } else {
                null
            },
            geelyBluetoothEnabled = geelyBluetoothEnabled,
            onWirelessDisconnect = if (wirelessEnabled) {
                { event -> WirelessDisconnectReport.enqueue(appContext, event, renderer.mainScreenSubmittedFrameCount()) }
            } else null,
            connectionTiming = timing,
            initialMfi = DiPlayBootstrap.takeStartup(),
            onNavigationReport = { report -> NavigationReportAutoSave.enqueue(appContext, report) },
        )
        controller = next
        observeMainStream(renderer, next)
        CarPlayMediaKeys.attach(this, next)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && airPlayConfig.videoInCar) CarPlayVideo.attach(this, next)
        val display = CarPlaySessionDisplay(airPlayConfig.main.widthPixels, airPlayConfig.main.heightPixels,
            displayRotation(), hideTopBar, hideBottomBar, projectionSize.width, projectionSize.height)
        sessionDisplay = display
        videoView?.let { updateVideoLayout(it.width, it.height) }
        val target = CarPlayBackgroundSession.Target(
            wireless = wirelessEnabled,
            phoneAddress = config.wirelessBluetoothDeviceAddress.takeIf { wirelessEnabled },
            phoneName = DiPlayPreferences.phoneName(this).takeIf {
                wirelessEnabled && config.wirelessBluetoothDeviceAddress != null
            },
        )
        CarPlayBackgroundSession.store(next, renderer, size.width, size.height, this, display, target) { completion ->
            runOnUiThread {
                stopSessionInPlace(completion)
            }
        }
        try {
            startForegroundServiceCompat(Intent(this, DiPlaySessionService::class.java))
            next.start()
        } catch (error: RuntimeException) {
            appendLog("Connection could not start: ${error.javaClass.simpleName}")
            timing.end(ConnectionTimeline.Outcome.FAILED, error.javaClass.simpleName)
            shutdown(false, "foreground service could not start")
            setConnectionStage(getString(R.string.could_not_start_carplay_return_to_diplay_and_check_app_per))
        }
    }

    private fun refreshConfiguration(newConfig: Configuration = resources.configuration) {
        if (lastConfiguration == newConfig) return
        // resources.configuration is mutated in place, so keep a copy to compare against.
        lastConfiguration = Configuration(newConfig)
        val night = nightModeOrNull(newConfig.uiMode) ?: return
        if (night == darkMode) return
        darkMode = night
        appendLog("Head unit switched to ${if (night) "night" else "day"} mode")
        syncAirPlayDarkMode()
    }

    private fun syncAirPlayDarkMode() {
        val session = activeAirPlaySession ?: return
        val night = darkMode
        airPlayCommandExecutor.execute {
            try {
                val sent = session.setNightMode(night)
                Log.i(
                    TAG,
                    "AirPlay dark mode=${if (night) "dark" else "light"} eventChannelReady=$sent",
                )
            } catch (error: Throwable) {
                Log.w(TAG, "Could not send AirPlay dark mode update", error)
            }
        }
    }

    /**
     * True unless a marker file asks for the earlier behaviour (wireless AAC feedback reports the raw
     * playback head). The marker is not consumed: it holds for every session until it is removed, so the two
     * can be compared on the vehicle with the same package. Read once per session, off the media threads.
     */
    private fun audibleAudioFeedback(): Boolean {
        val rawHeadRequested = File(filesDir, AUDIO_RAW_HEAD_FEEDBACK_MARKER).isFile ||
            runCatching { getExternalFilesDir(null)?.let { File(it, AUDIO_RAW_HEAD_FEEDBACK_MARKER).isFile } }.getOrNull() == true
        if (rawHeadRequested) Log.i(TAG, "Wireless AAC feedback reports the raw playback head (comparison marker present)")
        return !rawHeadRequested
    }

    /**
     * The main screen shows the decoded picture just before the newest one of a pass while the display
     * queue is estimated empty. A marker file restores "newest only", the behaviour of 51, so the two can be
     * compared on the vehicle with the same package. Read once per session, off the media threads.
     */
    private fun pacedVideoOutput(): Boolean {
        val newestOnlyRequested = File(filesDir, VIDEO_NEWEST_OUTPUT_ONLY_MARKER).isFile ||
            runCatching { getExternalFilesDir(null)?.let { File(it, VIDEO_NEWEST_OUTPUT_ONLY_MARKER).isFile } }.getOrNull() == true
        if (newestOnlyRequested) Log.i(TAG, "Main video shows only the newest decoded picture of a pass (comparison marker present)")
        return !newestOnlyRequested
    }

    /**
     * The vendor Bluetooth backend (off unless chosen in settings) asks for the link state every quarter
     * second for the first two seconds of a connection. A marker file restores the earlier pace of one
     * second throughout, so the two can be compared with the same package. Read once per connection.
     */
    private fun anwLegacyConnectPolling(): Boolean {
        val everySecondRequested = File(filesDir, ANW_CONNECT_POLL_EVERY_SECOND_MARKER).isFile ||
            runCatching { getExternalFilesDir(null)?.let { File(it, ANW_CONNECT_POLL_EVERY_SECOND_MARKER).isFile } }.getOrNull() == true
        if (everySecondRequested) Log.i(TAG, "Vendor Bluetooth link state is asked once a second (comparison marker present)")
        return everySecondRequested
    }

    private fun audioCaptureDirectory(): File? {
        if (!RuntimeDiagnostics.enabled()) return null

        if (File(filesDir, AUDIO_CAPTURE_MARKER).isFile) {
            return File(filesDir, AUDIO_CAPTURE_DIRECTORY)
        }
        // H53 Wi-Fi diagnosis only: explicit one-session marker lets ADB retrieve the
        // existing bounded capture even on API18 ROMs whose run-as cannot open app data.
        // Consume the marker before enabling capture so a reconnect does not record again.
        if (!wirelessEnabled || !com.shilapi.xcertplay.network.GeelyFactoryHotspot.enabled(this)) return null
        val external = getExternalFilesDir(null) ?: return null
        val marker = File(external, AUDIO_CAPTURE_MARKER)
        if (!marker.isFile || !marker.delete()) return null
        val directory = File(external, AUDIO_CAPTURE_DIRECTORY)
        Log.i(TAG, "Wi-Fi one-session audio capture enabled; bounded to 512 packets per stream")
        return directory
    }

    private fun scheduleDisplaySize(width: Int, height: Int) {
        if (width <= 0 || height <= 0 || shuttingDown.get()) return
        val size = DisplaySize(width, height)
        if (size == pendingDisplaySize) return
        mainHandler.removeCallbacks(applyDisplaySize)
        if (size == activeDisplaySize && !displayLayoutChanged()) {
            pendingDisplaySize = null
            return
        }
        pendingDisplaySize = size
        // The H53 home and projection share one 1920x720 canvas. Keep the normal debounce for
        // camera windows, rotations, existing sessions and any unrecognised geometry.
        val initialFactorySize = activeDisplaySize == null && sessionDisplay == null &&
            controller == null && usesGeelyFactoryHotspot() && isFactoryStartupCanvas(size)
        mainHandler.postDelayed(applyDisplaySize, if (initialFactorySize) 0L else DISPLAY_CHANGE_DEBOUNCE_MILLIS)
    }

    private fun isFactoryStartupCanvas(size: DisplaySize): Boolean =
        size.width == 1920 && (size.height == 590 || size.height == 720) &&
            projectionStartupSize(size) == DisplaySize(1920, 720)

    private fun applyDisplaySize(size: DisplaySize) {
        val display = sessionDisplay
        val layoutChanged = displayLayoutChanged()
        if (shuttingDown.get() || (size == activeDisplaySize && !layoutChanged)) return
        val previous = activeDisplaySize
        activeDisplaySize = size
        pendingTiming?.mark(ConnectionTimeline.Event.DISPLAY_SIZE_READY)
        recordDetectedMaximum(size)
        updateResolutionMenu()
        if (previous == null) {
            appendLog("Display detected: ${size.width}x${size.height}")
            maybeStartCarPlay()
        } else if (menuOpen || handshakeResetInProgress) {
            appendLog(
                "Display updated while handshake is reset: " +
                    "${previous.width}x${previous.height} -> ${size.width}x${size.height}",
            )
        } else if (display != null && !layoutChanged &&
            size.width <= display.windowWidth && size.height <= display.windowHeight) {
            // Keep camera shrink/restore cycles within the original window connected. If the
            // session started in a camera window, growth beyond it needs a full-size canvas.
            val message = "Display changed ${previous.width}x${previous.height} -> ${size.width}x${size.height}; " +
                "keeping CarPlay session canvas=${display.width}x${display.height}"
            appendLog(message)
            Log.i(TAG, message)
            videoView?.let { updateVideoLayout(it.width, it.height) }
        } else {
            restartCarPlay(
                "Display changed ${previous.width}x${previous.height} -> ${size.width}x${size.height}",
                ConnectionTimeline.Trigger.DISPLAY_CHANGE,
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int = videoView?.display?.rotation ?: windowManager.defaultDisplay.rotation

    private fun displayLayoutChanged(): Boolean {
        val display = sessionDisplay ?: return false
        // A narrow window can become taller than it is wide without the screen rotating.
        return display.rotation != displayRotation() ||
            display.hideTopBar != hideTopBar || display.hideBottomBar != hideBottomBar
    }

    private fun contentRect(viewWidth: Int, viewHeight: Int): CarPlayVideoLayout {
        val display = sessionDisplay ?: return CarPlayVideoLayout(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        return CarPlayVideoLayout.fit(display.width, display.height, viewWidth, viewHeight)
    }

    private fun updateVideoLayout(viewWidth: Int, viewHeight: Int) {
        val view = videoView ?: return
        if (viewWidth <= 0 || viewHeight <= 0) return
        val content = contentRect(viewWidth, viewHeight)
        view.setTransform(Matrix().apply {
            setScale(content.width / viewWidth, content.height / viewHeight)
            postTranslate(content.left, content.top)
        })
        val display = sessionDisplay ?: return
        // Decoder crop is logged by the sink. These are the remaining canvas-to-view dimensions;
        // display metrics describe the Android window, not a verified physical panel resolution.
        val metrics = resources.displayMetrics
        val geometry = "Video geometry canvas=${display.width}x${display.height} " +
            "view=${viewWidth}x$viewHeight content=${content.width}x${content.height} " +
            "offset=${content.left},${content.top} " +
            "pixelScale=${content.width / display.width},${content.height / display.height} " +
            "windowMetrics=${metrics.widthPixels}x${metrics.heightPixels} " +
            "barsHidden=${display.hideTopBar},${display.hideBottomBar}"
        if (geometry != lastVideoGeometryLog) {
            lastVideoGeometryLog = geometry
            appendLog(geometry)
        }
    }

    private fun recordDetectedMaximum(size: DisplaySize) {
        val width = maxOf(maximumDetectedWidthPixels, size.width)
        val height = maxOf(maximumDetectedHeightPixels, size.height)
        if (width == maximumDetectedWidthPixels && height == maximumDetectedHeightPixels) return
        maximumDetectedWidthPixels = width
        maximumDetectedHeightPixels = height
        AirPlayPersistence.saveMaximumDetectedDisplay(this, width, height)
    }

    private fun maybeStartCarPlay() {
        if (CarPlayBackgroundSession.pendingClose() != null) return
        if (shuttingDown.get()) return
        // Persistent idle home (ADR-0015): never auto-start a connection while showing the idle home;
        // the user starts it with 打开连接 (startConnection clears homeIdle first).
        if (homeIdle && !CarPlayBackgroundSession.hasSession()) return
        if (CarPlayBackgroundSession.hasSession() && !CarPlayBackgroundSession.isOwner(this)) {
            if (!adoptBackgroundSession()) mainHandler.postDelayed({ maybeStartCarPlay() }, 500)
            return
        }
        if (controller == null && adoptBackgroundSession()) return
        val size = activeDisplaySize ?: return
        val transportReady = if (wirelessEnabled) wirelessPermissionsReady else vpnReady
        val locationReady = !locationReportingEnabled || locationPermissionAvailable
        if (
            !transportReady ||
            !locationReady ||
            !microphonePermissionResolved ||
            shuttingDown.get() ||
            menuOpen ||
            handshakeResetInProgress ||
            controller != null
        ) {
            return
        }
        startCarPlay(size)
    }

    // Higher priority failures keep the original deadline. A new RECORD cannot repair a dead listener.
    private enum class ReconnectCause { STARTUP, TUNNEL, SESSION, TRANSPORT }

    // A replacement RECORD can arrive while the previous picture is still held by the sink.
    private fun startupStillStalled(): Boolean = controller?.isStartupStalled() == true

    private inner class PendingReconnect(
        var reason: String,
        var cause: ReconnectCause,
        var tunnelCurrent: (() -> Boolean)?,
    ) : Runnable {
        private val generation = restartGeneration
        private val owner = controller
        private val attempt = owner?.connectionAttempt
        private val session = owner?.currentAirPlaySession()
        private val tunnel = owner?.tunnelGeneration()

        fun recovered(): Boolean {
            if (owner?.connectionAttempt !== attempt) return true
            val active = owner?.currentAirPlaySession()
            return when (cause) {
                ReconnectCause.TRANSPORT -> false
                ReconnectCause.SESSION -> active != null
                ReconnectCause.TUNNEL -> tunnelCurrent?.invoke() == false ||
                    tunnel != owner?.tunnelGeneration() || (active != null && active !== session)
                ReconnectCause.STARTUP -> !startupStillStalled() || (active != null && active !== session)
            }
        }

        override fun run() {
            if (pendingReconnect !== this) return
            pendingReconnect = null
            if (generation != restartGeneration || !CarPlayBackgroundSession.isOwner(this@CarPlayHostActivity) ||
                shuttingDown.get() || menuOpen || handshakeResetInProgress || owner !== controller) return
            if (recovered()) {
                cancelReconnect()
                reconnectAttempts = 0
                retryingConnection = false
                val failure = currentConnectionStatus as? CarPlayStatus.Failed
                if (failure?.startupStalled == true || failure?.tunnelLost == true) {
                    lastFailureMessage = null
                    lastFailureAdvice = null
                    currentConnectionStatus = lastProgressStatus
                    updateDebugOverlays()
                }
                updateConnectionTitle()
                refreshConnectingView()
                return
            }
            restartCarPlay("Reconnecting after $reason")
        }
    }

    private fun cancelReconnect() {
        pendingReconnect?.let { mainHandler.removeCallbacks(it) }
        pendingReconnect = null
        firstLossNs = null
    }

    private fun reconnectAfterLoss(reason: String, cause: ReconnectCause, tunnelCurrent: (() -> Boolean)? = null) {
        if (tunnelCurrent?.invoke() == false) return
        if (!CarPlayBackgroundSession.isOwner(this)) return
        if (shuttingDown.get() || menuOpen || handshakeResetInProgress) return
        if (pendingReconnect?.recovered() == true) {
            // A fresh failure can precede the old timer's final check (e.g. two tunnel replacements).
            cancelReconnect()
            reconnectAttempts = 0
        }
        pendingReconnect?.let { pending ->
            if (cause > pending.cause) {
                pending.reason = reason
                pending.cause = cause
                pending.tunnelCurrent = tunnelCurrent
            }
            return
        }
        if (firstLossNs == null) firstLossNs = System.nanoTime()
        val request = PendingReconnect(reason, cause, tunnelCurrent)
        pendingReconnect = request
        retryingConnection = true
        updateConnectionTitle()
        val delayMillis = if (WiredStartupRecovery.fastRetry(
                wired = !wirelessEnabled,
                mediaActive = activeAirPlaySession != null || activeScreenStreamTypes.isNotEmpty(),
                attempts = reconnectAttempts,
                reason = reason,
            )) {
            1_000L
        } else if (reason.contains("AirPlay iAP tunnel", ignoreCase = true)) {
            IAP_TUNNEL_RECONNECT_DELAY_MILLIS
        } else {
            (RECONNECT_DELAY_MILLIS * (1L shl reconnectAttempts.coerceAtMost(4))).coerceAtMost(30_000L)
        }
        reconnectAttempts += 1
        appendLog("$reason; retrying in ${delayMillis}ms")
        mainHandler.postDelayed(request, delayMillis)
        refreshConnectingView()
    }

    /** Full-stack fallback when an AirPlay-only reconnect is unavailable. */
    private fun retryFromHome() {
        if (controller != null) {
            restartCarPlay("User requested connection retry", ConnectionTimeline.Trigger.USER_RETRY)
            return
        }
        beginConnectionTiming(ConnectionTimeline.Trigger.USER_RETRY)
        retryingConnection = true
        // Both panels must see the new attempt before rendering the retry title.
        setConnectionStage(getString(R.string.getting_carplay_ready))
        maybeStartCarPlay()
    }

    private fun restartCarPlay(reason: String) = restartCarPlay(reason, ConnectionTimeline.Trigger.RETRY_AFTER_LOSS)

    private fun restartCarPlay(reason: String, trigger: ConnectionTimeline.Trigger) {
        if (!CarPlayBackgroundSession.isOwner(this)) return
        if (shuttingDown.get() || menuOpen || handshakeResetInProgress) return
        val size = activeDisplaySize ?: return
        // The record of the connection being torn down ends here (unless it already ended: shown, failed).
        controller?.connectionAttempt?.end(ConnectionTimeline.Outcome.RESTARTED)
        // The generation moves first: the new record is the next controller's and is opened with its number.
        val generation = ++restartGeneration
        beginConnectionTiming(trigger, replacingController = true)
        appendLog(reason)
        activeAirPlaySession = null
        activeScreenStreamTypes.clear()
        retryingConnection = true
        setConnectionStage(getString(R.string.getting_carplay_ready))
        Log.i(TAG, "$reason; rebuilding stack at ${size.width}x${size.height}")
        handshakeResetInProgress = true
        val oldController = controller
        val oldSink = sink
        CarPlayMediaKeys.detach(oldController)
        CarPlayBackgroundSession.clear(oldController, keepOwner = true)
        sessionDisplay = null
        val diagnosticLog = sessionLog
        val closing = beginPendingClose(oldController)
        teardownExecutor.execute {
            val started = System.nanoTime()
            oldController?.close()
            val completed = oldController?.awaitClosed(CONTROLLER_CLOSE_TIMEOUT_MILLIS) ?: true
            AsyncDiagnosticLog.append(
                diagnosticLog,
                "${CarPlayController.CONNECTION_DIAGNOSTIC_PREFIX} generation=$generation " +
                    "restart teardownWaitCompleted=$completed " +
                    "elapsedMs=${((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0)}",
            )
            oldSink?.close()
            runOnUiThread {
                if (!shuttingDown.get() && generation == restartGeneration) {
                    if (!completed) {
                        // Keep the restart gate closed: the previous USB owner may still be alive.
                        appendLog("Previous connection teardown is incomplete; reconnect paused")
                        pendingTiming?.end(ConnectionTimeline.Outcome.FAILED, "teardown_incomplete")
                        CarPlayBackgroundSession.blockClose(closing)
                        return@runOnUiThread
                    }
                    if (!CarPlayBackgroundSession.completeClose(closing)) return@runOnUiThread
                    controller = null
                    sink = null
                    handshakeResetInProgress = false
                    CarPlayBackgroundSession.completeStop(true)
                    if (closing.stopRequested || closing.wasBlocked) showHostHome() else startCarPlay(size)
                }
            }
        }
    }

    private fun showDiPlayHome(page: String = "home", offerTransport: Boolean? = null, choosePhone: Boolean = false) {
        wheelInput?.invalidate()
        if (page == "home" && offerTransport == null && !choosePhone) {
            if (CarPlayBackgroundSession.hasSession()) {
                userHoldingHome = true
                updateDebugOverlays()
            } else showHostHome()
            return
        }
        settingsPageSession = CarPlayBackgroundSession.sessionToken()
        controller?.sendTouch(emptyList())
        startActivity(Intent(this, DiPlayActivity::class.java)
            .putExtra("page", page)
            .putExtra(EXTRA_RETURN_TO_HOST, true)
            .apply { if (offerTransport != null) putExtra(EXTRA_OFFER_TRANSPORT_SWITCH, offerTransport) }
            .apply { if (choosePhone) putExtra(EXTRA_CHOOSE_PHONE, true) }
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
    }

    /** "打开连接" from the idle home: start the connection IN-PLACE (no new Activity). The right card then
     * runs the existing connect/unlock/failure/retry states and reveals full-screen only on a real MAIN
     * frame (ADR-0015 / ADR-0014). For wireless without a selected phone, open the real picker first. */
    private fun startConnection(wireless: Boolean) = startConnection(wireless, ConnectionTimeline.Trigger.USER)

    private fun startConnection(wireless: Boolean, trigger: ConnectionTimeline.Trigger) {
        if (CarPlayBackgroundSession.isStopping() || handshakeResetInProgress || shuttingDown.get()) return
        startupAutoConnectConsumed = true
        AirPlayPersistence.saveWirelessEnabled(this, wireless)
        wirelessEnabled = wireless
        wirelessPermissionsReady = !wirelessEnabled || hasRequiredWirelessPermissions()
        val useGeelyBt = AirPlayPersistence.loadGeelyBluetoothConnectionEnabled(this)
        if (wireless && !DiPlayPreferences.phoneSelectedForTransport(this, useGeelyBt)) {
            homePhonePicker.open(connectAfterSelection = true)
            return
        }
        beginConnectionTiming(trigger)
        homeIdle = false
        userHoldingHome = false
        retryingConnection = false
        lastProgressStatus = null
        updateDebugOverlays()
        if (microphonePermissionResolved) requestStartupPrerequisites()
        else microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    /** In-host transport (USB/Wi-Fi) switch from the home rail (ADR-0015 R3), no DiPlayActivity hop. While
     * idle it just re-renders the home with the chosen transport; with a live session it tears the session
     * down and recreates on the new transport (same single-owner path the EXTRA_TRANSPORT_WIRELESS intent
     * used). Phone selection remains in the right card; explicit settings return to this same host. */
    private fun switchHostTransport(target: Boolean) {
        if (CarPlayBackgroundSession.isStopping() || handshakeResetInProgress || shuttingDown.get()) return
        if (target == wirelessEnabled) return
        if (homePhonePicker.visible) homePhonePicker.cancel()
        AirPlayPersistence.saveWirelessEnabled(this, target)
        wirelessEnabled = target
        wirelessPermissionsReady = !wirelessEnabled || hasRequiredWirelessPermissions()
        if (CarPlayBackgroundSession.hasSession() || controller != null) {
            switchingTransport = true
            shutdown(terminateProcess = false, reason = "Switching transport") { recreate() }
        } else {
            updateDebugOverlays()
        }
    }

    /** Return to the persistent idle home IN-PLACE (no new Activity) after cancel/disconnect. The session
     * is already stopped by the caller; reset the transient connecting state and re-render the home. */
    private fun showHostHome() {
        cancelReconnect()
        pendingTiming?.end(ConnectionTimeline.Outcome.CANCELLED)
        pendingTiming = null
        homeAttempt.reset()
        homeIdle = true
        userHoldingHome = false
        retryingConnection = false
        currentConnectionStatus = null
        lastProgressStatus = null
        showUsbWaitDetails = false
        controller?.sendTouch(emptyList())
        updateDebugOverlays()
    }

    /**
     * Single coherent reveal policy (ADR-0015 R2), shared by BOTH the window chrome (applyFullscreenMode)
     * and the home-panel selection (updateDebugOverlays). The projection claims the screen ONLY when:
     *  - the CURRENT session has a real MAIN frame (sink.mainVideoReady(), per-epoch — a replaced session
     *    or a stale/late decoder cannot report ready, so it cannot reveal),
     *  - AND the settings menu is not open (editing settings must not hide/reveal the home or flip bars),
     *  - AND the user is not holding the home (manual return-home keeps the home even while ready),
     *  - AND this is not the idle home.
     *  - AND this Activity is resumed, with neither an inline phone picker, the 诊断说明 pane nor its
     *    settings sub-page open (closing the pane re-evaluates once, like closing settings).
     * A first MAIN frame is NECESSARY but not SUFFICIENT: it never overrides settings/manual-home. Closing
     * settings (menuOpen -> false) re-evaluates and reveals exactly once if the same session is still ready.
     */
    private fun shouldRevealProjection(): Boolean =
        CarPlayBackgroundSession.pendingClose() == null && activityResumed && !homeIdle && !menuOpen && settingsPageSession == null &&
            !homePhonePicker.visible && connectingView?.overlayOpen != true && !userHoldingHome &&
            sink?.mainVideoReady() == true

    /**
     * Stream and first-picture times go to the record that owns the stream: the controller's own retry
     * replaces the record, not the sink. Set once per sink and holds nothing of this Activity, so an
     * Activity that adopts the running session leaves it as it is.
     */
    private fun observeMainStream(renderer: AndroidMediaSink, owner: CarPlayController) {
        val streams = owner.mainStreamTiming
        renderer.setMainStreamObserver(object : MainStreamObserver {
            override fun onMainStreamBegin(epoch: Int) = streams.streamBegan(epoch)
            // On the decoder's thread, at the release of the picture; the reveal is a later UI-thread step.
            override fun onMainFirstPicture(epoch: Int, submittedNs: Long) = streams.firstPicture(epoch, submittedNs)
        })
    }

    /**
     * The record of the connection whose picture the sink has now: the owner of the sink's current main
     * stream, once that stream has rendered. Not the controller's current record, which its own retry
     * replaces while the previous stream is still being drawn.
     */
    private fun markShown(event: ConnectionTimeline.Event) {
        val epoch = sink?.readyMainStreamEpoch() ?: return
        controller?.mainStreamTiming?.viewEvent(epoch, event)
        if (!reconnectScheduled && controller?.connectionAttempt?.endedAs == ConnectionTimeline.Outcome.DISPLAYED) {
            firstLossNs = null
        }
    }

    /** Opens the timing record of a newly requested connection; whatever was still pending is replaced. */
    private fun beginConnectionTiming(trigger: ConnectionTimeline.Trigger, replacingController: Boolean = false) {
        // A request that arrives while a connection is already in flight does not start another one.
        if (controller != null && !replacingController) return
        if (trigger != ConnectionTimeline.Trigger.RETRY_AFTER_LOSS) cancelReconnect()
        pendingTiming?.end(ConnectionTimeline.Outcome.SUPERSEDED)
        pendingTiming = newConnectionTiming(trigger).also { attempt ->
            homeAttempt.begin(attempt)
            firstLossNs?.let(attempt::recordLossStart)
            if (trigger == ConnectionTimeline.Trigger.AUTO_START || trigger == ConnectionTimeline.Trigger.LAUNCH_INTENT) {
                val boot = intent?.getLongExtra(EXTRA_BOOT_RECEIVED_NS, 0L)?.takeIf { it > 0L }
                intent?.removeExtra(EXTRA_BOOT_RECEIVED_NS)
                attempt.recordStartup(boot, hostCreatedNs, homeBuiltNs)
            }
            if (activeDisplaySize != null) attempt.mark(ConnectionTimeline.Event.DISPLAY_SIZE_READY)
        }
    }

    private fun newConnectionTiming(trigger: ConnectionTimeline.Trigger): ConnectionTimeline.Attempt =
        ConnectionTimingLog.timeline.begin(trigger, if (wirelessEnabled) "wifi" else "usb", restartGeneration,
            controller?.connectionAttempt?.id)

    /** Selection changes reconnect only after the user requested a connection/switch, never on browsing. */
    private fun onHomePhoneSelected(connectAfterSelection: Boolean) {
        if (CarPlayBackgroundSession.isStopping() || handshakeResetInProgress || shuttingDown.get()) return
        DiPlayPreferences.phoneName(this)?.takeIf { it.isNotBlank() }?.let { name ->
            // app.js: 已选择 <name>, names longer than 14 characters end in an ellipsis
            homeToast(R.string.diplay_b_toast_selected, if (name.length > 14) name.take(14) + "…" else name)
        }
        if (!connectAfterSelection) return
        val target = CarPlayBackgroundSession.connectionTarget()
        if (target?.wireless == true && target.phoneAddress.equals(DiPlayPreferences.phoneAddress(this), true)) {
            userHoldingHome = false
            updateDebugOverlays()
        } else if (CarPlayBackgroundSession.hasSession() || controller != null) {
            intent.putExtra(EXTRA_TRANSPORT_WIRELESS, true)
            switchingTransport = true
            shutdown(terminateProcess = false, reason = "Switching iPhone") { recreate() }
        } else startConnection(true)
    }

    private fun openSettingsMenu() = showDiPlayHome("settings")

    private fun saveSettingsAndReconnect() {
        if (!menuOpen) return
        if (!validateMfiSettings()) return
        if (!validateManualHotspotSettings()) return
        val h52AudioChanged =
            AirPlayPersistence.loadGeelyAudioRouting(this) != geelyAudioRouting ||
                AirPlayPersistence.loadGeelyNavigationAlert(this) != geelyNavigationAlert
        persistMenuSettings()
        settingsBaseline = null
        finishSettingsMenu("Settings saved", restartForAudioChange = h52AudioChanged)
    }

    private fun cancelSettingsEdits() {
        if (!menuOpen) return
        restoreSettingsBaseline()
        finishSettingsMenu("Settings changes discarded")
    }

    private fun finishSettingsMenu(prefix: String, restartForAudioChange: Boolean = false) {
        if (!menuOpen) return
        menuOpen = false
        settingsMenu?.visibility = View.GONE
        gestureOverlay?.visibility = View.VISIBLE
        updateDebugOverlays()
        logLines.clear()
        appendLog(
            "$prefix; starting a fresh handshake at " +
                "${CarPlayDisplayScale.label(displayScaleTenths)} with " +
                (if (hevcEnabled) "HEVC (H.265)" else "H.264") +
                ", MFI ${mfiTargetLabel(mfiTarget)}" +
                ", Wi-Fi session ${hotspotModeLabel(wirelessHotspotMode)}",
        )
        if (restartForAudioChange && (CarPlayBackgroundSession.hasSession() || controller != null)) {
            switchingTransport = true
            shutdown(terminateProcess = false, reason = "H52 audio routing changed") { recreate() }
        } else if (handshakeResetInProgress) {
            startAfterHandshakeReset = true
        } else {
            maybeStartCarPlay()
        }
    }

    private fun exitApplication() {
        if (shuttingDown.get()) return
        restoreSettingsBaseline()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) finishAndRemoveTask() else finish()
        shutdown(terminateProcess = true, reason = "settings exit application")
    }

    private val teardownExitRequested = AtomicBoolean(false)
    private var observedTeardown: CarPlayBackgroundSession.PendingClose? = null
    private val observeLateTeardown = object : Runnable {
        override fun run() {
            val closing = CarPlayBackgroundSession.pendingClose() ?: return
            if (closing.controller?.awaitClosed(0) == true) closing.recheck()
            else if (closing.controller?.teardownFinished() == false && !hostUiDestroyed)
                mainHandler.postDelayed(this, 1_000)
        }
    }

    private fun refreshTeardownHome() {
        if (hostUiDestroyed) return
        val closing = CarPlayBackgroundSession.pendingClose()
        if (closing != null) {
            observedTeardown = closing
            mainHandler.removeCallbacks(observeLateTeardown)
            if (closing.phase == CarPlayBackgroundSession.ClosePhase.BLOCKED) {
                // The controller may already have finished before this Host registered. Only its
                // complete success is accepted; a final false / executor timeout remains blocked.
                if (closing.controller?.awaitClosed(0) == true) { closing.recheck(); return }
                if (closing.controller?.teardownFinished() == false)
                    mainHandler.postDelayed(observeLateTeardown, 1_000)
            }
            updateDebugOverlays()
        } else if (observedTeardown?.wasBlocked == true) {
            observedTeardown = null
            controller = null
            sink = null
            handshakeResetInProgress = false
            switchingTransport = false
            shuttingDown.set(false)
            showHostHome()
        } else if (observedTeardown?.let { it.owner !== this } == true) {
            // This Host was built while ANOTHER Host's ordinary close was still releasing, and that close
            // has now completed cleanly. Its continuation runs on the old Host and cannot redraw this one,
            // which would otherwise keep the buttonless "disconnecting" card. The gate is already released;
            // only the picture follows. After a requested disconnect this is the idle home, as on the old
            // Host: requests that arrived during the close were not carried out and are not revived.
            // The close is published before its stop batch has ended; until then the home would still be
            // computed as a session. The gate notifies again when the batch is finished.
            if (CarPlayBackgroundSession.isStopping()) return
            val finished = observedTeardown
            observedTeardown = null
            if (finished?.stopRequested == true) showHostHome() else updateDebugOverlays()
        }
    }

    private fun beginPendingClose(oldController: CarPlayController?): CarPlayBackgroundSession.PendingClose {
        lateinit var closing: CarPlayBackgroundSession.PendingClose
        closing = CarPlayBackgroundSession.beginClose(this, oldController) { recheckPendingClose(closing) }
        observedTeardown = closing
        return closing
    }

    /** Read-only confirmation of the exact old controller; no close retry and no new transport owner. */
    private fun recheckPendingClose(closing: CarPlayBackgroundSession.PendingClose) {
        if (!CarPlayBackgroundSession.claimRecheck(closing)) return
        // awaitClosed(0) is a non-blocking state observation. A previous four-second wait cannot starve it.
        val clean = closing.controller?.awaitClosed(0) ?: true
        if (clean) {
            if (CarPlayBackgroundSession.completeClose(closing)) {
                applicationContext.stopService(Intent(applicationContext, DiPlaySessionService::class.java))
                CarPlayBackgroundSession.completeStop(true)
                refreshTeardownHome()
            }
        } else CarPlayBackgroundSession.blockClose(closing)
    }

    private fun exitPausedDiPlay() {
        if (!teardownExitRequested.compareAndSet(false, true)) return
        appendLog("User requested DiPlay exit while previous connection cleanup is incomplete")
        startupAutoConnectConsumed = true
        // Do not assert that process exit proves helper/USB cleanup. The existing lease expiry is retained.
        finish()
        Thread({
            Process.killProcess(Process.myPid())
        }, "diplay-paused-exit").apply { isDaemon = true; start() }
    }

    private val shutdownWaiters = mutableListOf<() -> Unit>()
    private var shutdownClean = false

    /** A normal disconnect drains the old USB owner without destroying the persistent home or its workers. */
    private fun stopSessionInPlace(completion: (Boolean) -> Unit) {
        if (CarPlayBackgroundSession.pendingClose() != null) { completion(false); return }
        val generation = ++restartGeneration
        controller?.connectionAttempt?.end(ConnectionTimeline.Outcome.CANCELLED)
        pendingTiming?.end(ConnectionTimeline.Outcome.CANCELLED)
        pendingTiming = null
        homeIdle = true
        handshakeResetInProgress = true
        cancelReconnect()
        mainHandler.removeCallbacks(applyDisplaySize)
        val oldController = controller
        val oldSink = sink
        CarPlayMediaKeys.detach(oldController)
        CarPlayBackgroundSession.clear(oldController, keepOwner = true)
        controller = null
        sink = null
        sessionDisplay = null
        activeScreenStreamTypes.clear()
        activeAirPlaySession = null
        val closing = beginPendingClose(oldController)
        closing.stopRequested = true
        updateDebugOverlays()
        teardownExecutor.execute {
            oldController?.close()
            val clean = oldController?.awaitClosed(CONTROLLER_CLOSE_TIMEOUT_MILLIS) ?: true
            oldSink?.close()
            Log.i(TAG, "session disconnect complete clean=$clean generation=$generation")
            if (!clean) {
                // Preserve the process-wide stop gate: opening a new USB owner here would race the old one.
                mainHandler.post {
                    CarPlayBackgroundSession.blockClose(closing) { completion(false) }
                }
                return@execute
            }
            CarPlayBackgroundSession.completeClose(closing)
            applicationContext.stopService(Intent(applicationContext, DiPlaySessionService::class.java))
            mainHandler.post {
                completion(true)
                if (!hostUiDestroyed && generation == restartGeneration && !shuttingDown.get()) {
                    handshakeResetInProgress = false
                    showHostHome()
                }
            }
        }
    }

    private fun shutdown(terminateProcess: Boolean, reason: String, completion: () -> Unit = {}) {
        CarPlayBackgroundSession.pendingClose()?.let { closing ->
            if (terminateProcess) exitPausedDiPlay()
            else if (shuttingDown.get() && closing.phase == CarPlayBackgroundSession.ClosePhase.RELEASING)
                synchronized(shutdownWaiters) { shutdownWaiters.add(completion) }
            return
        }
        synchronized(shutdownWaiters) {
            if (shutdownClean) { mainHandler.post { completion() }; return }
            shutdownWaiters.add(completion)
            if (!shuttingDown.compareAndSet(false, true)) return
        }
        updateFpsOverlay()
        restartGeneration += 1
        cancelReconnect()
        controller?.connectionAttempt?.end(ConnectionTimeline.Outcome.SHUTDOWN)
        pendingTiming?.end(ConnectionTimeline.Outcome.SHUTDOWN)
        pendingTiming = null
        mainHandler.removeCallbacks(applyDisplaySize)
        val oldController = controller
        val oldSink = sink
        CarPlayMediaKeys.detach(oldController)
        // Drop the adoptable snapshot while retaining the process-local owner/stop gate.
        CarPlayBackgroundSession.clear(oldController, keepOwner = true)
        controller = null
        sink = null
        sessionDisplay = null
        Log.i(TAG, "shutdown reason=$reason terminateProcess=$terminateProcess")
        val closing = beginPendingClose(oldController)
        teardownExecutor.execute {
            oldController?.close()
            val clean = oldController?.awaitClosed(CONTROLLER_CLOSE_TIMEOUT_MILLIS) ?: true
            oldSink?.close()
            if (terminateProcess) {
                applicationContext.stopService(Intent(applicationContext, CarPlayVpnService::class.java))
            }
            Log.i(TAG, "shutdown complete clean=$clean")
            if (!clean && !terminateProcess) {
                // A completion such as recreate() would otherwise open another USB owner.
                synchronized(shutdownWaiters) { shutdownWaiters.clear() }
                mainHandler.post {
                    shuttingDown.set(false)
                    switchingTransport = false
                    handshakeResetInProgress = true
                    CarPlayBackgroundSession.blockClose(closing)
                }
                return@execute
            }
            airPlayCommandExecutor.shutdown()
            applicationContext.stopService(Intent(applicationContext, DiPlaySessionService::class.java))
            teardownExecutor.shutdown()
            if (clean) {
                mainHandler.post {
                    // Publish release and finish this batch on the UI thread together: no user event
                    // can install another owner between release and draining the old stop waiters.
                    if (!CarPlayBackgroundSession.completeClose(closing)) return@post
                    val completions = synchronized(shutdownWaiters) {
                        shutdownClean = true
                        shutdownWaiters.toList().also { shutdownWaiters.clear() }
                    }
                    completions.forEach { it() }
                    CarPlayBackgroundSession.completeStop(true)
                }
            }
            if (terminateProcess) Process.killProcess(Process.myPid())
        }
    }

    private fun attachSurface(surface: Surface) {
        sink?.setSurface(SCREEN_TYPE_MAIN, surface)
        if (AirPlayPersistence.loadClusterMapEnabled(this)) {
            clusterSurface?.let { sink?.setSurface(SCREEN_TYPE_ALT, it) }
        } else {
            sink?.setSurface(SCREEN_TYPE_ALT, surface)
        }
    }

    private fun onHostTouch(view: View, event: MotionEvent): Boolean {
        if (menuOpen) return true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gestureSequenceActive = false
                gestureTracking = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount == THREE_FINGER_COUNT && !gestureSequenceActive) {
                    gestureSequenceActive = true
                    gestureTracking = true
                    gestureStartX = pointerCentroid(event, horizontal = true)
                    gestureStartY = pointerCentroid(event, horizontal = false)
                    controller?.sendTouch(emptyList())
                    appendLog("Three-finger swipe tracking started")
                    return true
                }
            }
        }

        if (gestureSequenceActive) {
            if (!gestureTracking || event.pointerCount != THREE_FINGER_COUNT) {
                if (event.actionMasked == MotionEvent.ACTION_UP ||
                    event.actionMasked == MotionEvent.ACTION_CANCEL
                ) {
                    gestureSequenceActive = false
                    gestureTracking = false
                } else if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) {
                    gestureTracking = false
                }
                return true
            }
            if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                val deltaX = Math.abs(pointerCentroid(event, horizontal = true) - gestureStartX)
                val deltaY = pointerCentroid(event, horizontal = false) - gestureStartY
                if (
                    deltaY >= dp(THREE_FINGER_SWIPE_DISTANCE_DP) &&
                    deltaY >= deltaX * THREE_FINGER_SWIPE_DIRECTION_RATIO
                ) {
                    gestureSequenceActive = false
                    gestureTracking = false
                    openSettingsMenu()
                    return true
                }
            }
            return true
        }

        val content = contentRect(view.width, view.height)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            touchOutsideContent = !content.contains(event.x, event.y)
        }
        if (touchOutsideContent) {
            // Ignore the entire touch sequence when it starts in a letterbox bar.
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                touchOutsideContent = false
            }
            return true
        }
        val contacts = CarPlayTouchMapper.contacts(event, content)
        val queued = controller?.sendTouch(contacts, move = event.actionMasked == MotionEvent.ACTION_MOVE) ?: false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_POINTER_UP,
            MotionEvent.ACTION_CANCEL -> Log.i(
                TAG,
                "touch action=${motionEventName(event.actionMasked)} " +
                    "pointers=${event.pointerCount} queued=$queued",
            )
        }
        return true
    }

    private fun pointerCentroid(event: MotionEvent, horizontal: Boolean): Float {
        var total = 0f
        for (index in 0 until event.pointerCount) {
            total += if (horizontal) event.getX(index) else event.getY(index)
        }
        return total / event.pointerCount
    }

    private fun onScreenStreamStateChanged(generation: Int, type: Int, active: Boolean) {
        runOnUiThread {
            if (shuttingDown.get() || generation != restartGeneration) return@runOnUiThread
            if (active) {
                activeScreenStreamTypes.add(type)
                if (type == SCREEN_TYPE_MAIN) {
                    // A late MAIN callback from a previous wireless run shares this sink.
                    // Only its owning attempt has a recorded stream start.
                    (pendingTiming ?: controller?.connectionAttempt)?.let { attempt ->
                        homeAttempt.begin(attempt)
                        if (attempt.at(ConnectionTimeline.Event.MAIN_STREAM_BEGIN) != null) {
                            homeAttempt.mainStreamStarted()
                        }
                    }
                    retryingConnection = false
                }
            } else {
                activeScreenStreamTypes.remove(type)
            }
            if (type == SCREEN_TYPE_ALT) {
                Log.i(ClusterMapPresentation.TAG, "cluster stream active=$active")
                appendLog("Cluster map: stream active=$active")
                clusterPresentation?.setStreamActive(active)
                MapMirrors.setStreamActive(active)
                if (active) {
                    mainHandler.removeCallbacks(hideIdleCenterMap)
                    if (!CenterMapOverlay.shown) CenterMapOverlay.scheduleShow()
                } else {
                    mainHandler.postDelayed(hideIdleCenterMap, CENTER_MAP_IDLE_MILLIS)
                }
            }
            updateDebugOverlays()
        }
    }

    private fun setStatus(message: String) {
        runOnUiThread {
            setConnectionStage(message)
            appendLog(message)
        }
    }

    /** MotionEvent.actionToString is API 19; older units keep the raw action code. */
    private fun motionEventName(action: Int): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) MotionEvent.actionToString(action)
        else "action=$action"

    private fun setConnectionStage(message: String) {
        currentConnectionStatus = null
        currentStageStartedAtMillis = 0L
        mainHandler.removeCallbacks(showStageElapsedNotice)
        val safe = DiagnosticRedactor.redact(message)
        val visibleMessage = safe ?: connectionUiText("连接状态暂不可显示", "Connection status unavailable")
        connectionStageView?.text = visibleMessage
        connectionGuidanceView?.text = defaultConnectionGuidance()
        connectionElapsedView?.visibility = View.GONE
        updateDebugOverlays()
    }

    private fun renderConnectionStatus(status: CarPlayStatus, title: String) {
        if (status is CarPlayStatus.ConnectingControl) com.shilapi.xcertplay.media.H52WiredAudioGuard.start(this)
        if (status is CarPlayStatus.Failed || status is CarPlayStatus.ControlEnded || status is CarPlayStatus.WaitingForIphone || status is CarPlayStatus.DiscoveringIphone) {
            activeScreenStreamTypes.clear()
        }
        val changed = currentConnectionStatus != status
        currentConnectionStatus = status
        // A timer queued for an earlier transport error cannot resolve missing user consent.
        if (hotspotRecovery() == HotspotRecovery.CONFIRM_OPEN) {
            cancelReconnect()
            retryingConnection = false
            reconnectAttempts = 0
        }
        // An internal wireless retry can replace the attempt without replacing the controller.
        (pendingTiming ?: controller?.connectionAttempt)?.let(homeAttempt::begin)
        homeAttempt.advance(status, wirelessEnabled)
        if (status !is CarPlayStatus.Failed) lastProgressStatus = status
        connectionStageView?.text = title
        connectionGuidanceView?.text = guidanceFor(status)

        if (changed) {
            currentStageStartedAtMillis = System.currentTimeMillis()
            mainHandler.removeCallbacks(showStageElapsedNotice)
            connectionElapsedView?.visibility = View.GONE
            mainHandler.postDelayed(showStageElapsedNotice, STAGE_STALL_NOTICE_MILLIS)
            when (status) {
                is CarPlayStatus.Failed -> {
                    recordExplicitFailure(status)
                    appendLog("Connection failed: ${status.message}")
                }
                else -> {
                    if (isConfirmedConnectionMilestone(status)) {
                        lastConfirmedStage = title
                        connectionConfirmedStageView?.text = connectionUiText(
                            "最近确认节点：$title",
                            "Last confirmed milestone: $title",
                        )
                        connectionConfirmedStageView?.visibility = View.VISIBLE
                    }
                    appendLog(connectionUiText("阶段：$title", "Stage: $title"))
                }
            }
        }
        updateDebugOverlays()
    }

    private fun statusTitle(status: CarPlayStatus): String = when (status) {
        is CarPlayStatus.HotspotReady -> connectionUiText("无线热点已就绪", "Wireless hotspot is ready")
        is CarPlayStatus.Failed -> getString(
            R.string.status_failed,
            failureText(status),
        )
        else -> status.describe()
    }

    private fun failureText(status: CarPlayStatus.Failed): String {
        val message = status.message.lowercase(Locale.US)
        val knownReason = when {
            ConnectionRecoveryAdvice.requiresHotspotConfirmation(message) ->
                connectionUiText("无法自动开启热点", "Cannot start the hotspot automatically")
            message.contains("could not claim the ncm") ->
                connectionUiText("无法占用 iPhone USB 网络接口", "Cannot claim the iPhone USB network interface")
            message.contains("the car hotspot is off") ->
                connectionUiText("车机热点未开启", "Car hotspot is off")
            message.contains("h52 anw previous initialization") || message.contains("h52 anw spp initialization failed") ->
                connectionUiText("原厂蓝牙 SPP 初始化失败或尚未确认", "Factory SPP initialization failed or is unconfirmed")
            message.contains("h52 anw service") || message.contains("h52 anw binder unavailable") ->
                connectionUiText("无法访问原厂蓝牙服务", "Factory Bluetooth service is unavailable")
            message.contains("h52 factory bluetooth is not on") ->
                connectionUiText("原厂蓝牙未开启", "Factory Bluetooth is off")
            message.contains("h52 anw connect request rejected") || message.contains("h52 anw connection not confirmed") ->
                connectionUiText("原厂蓝牙数据通路未建立", "Factory Bluetooth data connection was not confirmed")
            message.contains("h52 anw spp link disconnected") ->
                connectionUiText("原厂蓝牙数据通路已断开", "Factory Bluetooth data connection was disconnected")
            message.contains("waiting for the manual hotspot") ->
                connectionUiText("未找到可用的热点网络接口", "No usable hotspot network interface was found")
            else -> null
        }
        if (knownReason != null) return knownReason
        if (status.message.startsWith("manualHotspotSsid is required")) {
            return connectionUiText("尚未配置车机热点名称", "Car hotspot name is not configured")
        }
        if (status.message.startsWith("Manual hotspot SSID does not match")) {
            return connectionUiText("保存的热点名称与车机配置不一致", "Saved hotspot name differs from the car configuration")
        }
        val mapped = AndroidBluetoothFailureCopy.forControllerMessage(this, status.message)
        if (mapped != null) return mapped
        return if (RuntimeDiagnostics.enabled()) {
            DiagnosticRedactor.redact(status.message) ?: getString(R.string.diplay_connection_failed)
        } else getString(R.string.diplay_connection_failed)
    }

    private fun recordExplicitFailure(status: CarPlayStatus.Failed) {
        val safe = failureText(status)
        lastFailureMessage = safe
        val advice = ConnectionRecoveryAdvice.forFailure(status.message, geelyBluetoothEnabled)
        lastFailureAdvice = connectionUiText(advice.chinese, advice.english)
        connectionFailureView?.text = failureCardText(safe, lastFailureAdvice.orEmpty())
    }

    private fun isConfirmedConnectionMilestone(status: CarPlayStatus): Boolean = when (status) {
        CarPlayStatus.MfiReady,
        is CarPlayStatus.HotspotReady,
        CarPlayStatus.BluetoothReady,
        CarPlayStatus.WirelessIdentified,
        CarPlayStatus.WirelessAuthenticated,
        CarPlayStatus.RunningWireless,
        CarPlayStatus.WirelessActive,
        CarPlayStatus.RunningControl -> true
        else -> false
    }

    private fun failureCardText(message: String, advice: String): String = connectionUiText(
        "最近一次失败：$message\n建议：$advice",
        "Most recent failure: $message\nNext step: $advice",
    )

    private fun guidanceFor(status: CarPlayStatus): String = when (status) {
        CarPlayStatus.DiscoveringMfi -> connectionUiText(
            "正在查找 MFi 认证设备。请保持当前连接。",
            "Looking for the MFi authentication device. Keep the current connection in place.",
        )
        CarPlayStatus.WaitingForMfi -> connectionUiText(
            "仍在等待 MFi 协处理器。请检查其连接与供电。",
            "Still waiting for the MFi coprocessor. Check its connection and power.",
        )
        CarPlayStatus.RequestingMfiPermission -> connectionUiText(
            "请在系统弹窗中允许访问 USB 设备。",
            "Allow access to the USB device in the system prompt.",
        )
        CarPlayStatus.MfiReady -> connectionUiText(
            "MFi 认证设备已就绪，正在继续连接流程。",
            "The MFi authentication device is ready. Connection setup is continuing.",
        )
        CarPlayStatus.StartingHotspot -> connectionUiText(
            "热点就绪后将继续连接 iPhone。",
            "Connection to your iPhone will continue when the hotspot is ready.",
        )
        is CarPlayStatus.HotspotReady -> connectionUiText(
            "热点已就绪，正在等待 iPhone 建立无线连接。",
            "The hotspot is ready; waiting for the iPhone to establish a wireless connection.",
        )
        CarPlayStatus.WaitingForPairedIphone -> connectionUiText(
            "请确认 iPhone 已与车机配对并处于附近。",
            "Confirm the iPhone is paired with the head unit and nearby.",
        )
        CarPlayStatus.ConnectingBluetooth -> connectionUiText(
            "正在建立蓝牙数据连接。若仍等待，请确认 iPhone 已开机且已配对。",
            "Establishing the Bluetooth data connection. If it keeps waiting, confirm the iPhone is on and paired.",
        )
        CarPlayStatus.BluetoothReady -> connectionUiText(
            "蓝牙数据通道已确认，正在打开 iAP2 连接。",
            "The Bluetooth byte transport is confirmed; opening the iAP2 connection.",
        )
        CarPlayStatus.WirelessIdentified -> connectionUiText(
            "iAP2 设备识别已通过，正在等待认证。",
            "iAP2 identification succeeded; waiting for authentication.",
        )
        CarPlayStatus.WirelessAuthenticated -> connectionUiText(
            "iAP2 认证已通过，正在继续无线配置。",
            "iAP2 authentication succeeded; continuing wireless setup.",
        )
        CarPlayStatus.WaitingForWifiJoin -> connectionUiText(
            "Wi-Fi 配置已发送；这不表示 iPhone 已加入热点。请查看后续日志。",
            "The Wi-Fi configuration was sent; this does not confirm the iPhone joined the hotspot. Check the next log entries.",
        )
        CarPlayStatus.RunningWireless -> connectionUiText(
            "无线控制链路已运行，正在等待媒体会话。",
            "The wireless control link is running; waiting for the media session.",
        )
        CarPlayStatus.WirelessActive -> connectionUiText(
            "无线 CarPlay 已确认活动，等待视频画面显示。",
            "Wireless CarPlay is confirmed active; waiting for video.",
        )
        CarPlayStatus.DiscoveringIphone -> connectionUiText(
            "正在查找通过 USB 连接的 iPhone。",
            "Looking for an iPhone connected over USB.",
        )
        CarPlayStatus.WaitingForIphone -> connectionUiText(
            "请用 USB 数据线连接并解锁 iPhone。",
            "Connect the iPhone with a USB data cable and unlock it.",
        )
        CarPlayStatus.RequestingIphonePermission -> connectionUiText(
            "请在系统弹窗中允许访问 iPhone USB 设备。",
            "Allow access to the iPhone USB device in the system prompt.",
        )
        CarPlayStatus.WaitingForReenumeration -> connectionUiText(
            "USB 设备正在重新枚举。保持数据线连接并等待下一阶段。",
            "The USB device is re-enumerating. Keep the cable connected and wait for the next stage.",
        )
        CarPlayStatus.SelectingConfiguration -> connectionUiText(
            "正在选择 iPhone USB 配置。请保持连接。",
            "Selecting the iPhone USB configuration. Keep it connected.",
        )
        CarPlayStatus.OpeningDataPaths -> connectionUiText(
            "请保持 USB 连接，等待数据通道打开。",
            "Keep the USB cable connected while the data paths open.",
        )
        CarPlayStatus.Pairing -> connectionUiText(
            "正在与 iPhone 配对。按 iPhone 上显示的信任提示操作。",
            "Pairing with the iPhone. Respond to any trust prompt shown on the phone.",
        )
        CarPlayStatus.ConnectingControl -> connectionUiText(
            "请保持 iPhone 解锁，等待控制连接建立。",
            "Keep the iPhone unlocked while the control connection opens.",
        )
        CarPlayStatus.AttachingNetwork -> connectionUiText(
            "控制连接已建立，正在准备网络通道。",
            "The control connection is ready; preparing the network path.",
        )
        CarPlayStatus.RunningControl -> connectionUiText(
            "正在建立 iPhone 的画面与声音连接。若数据通道未就绪或手机未建立连接，将自动重试。",
            "Connecting iPhone video and audio. A data-path or connection timeout will trigger a retry.",
        )
        CarPlayStatus.ControlEnded -> connectionUiText(
            "请保持 iPhone 在附近，等待 DiPlay 恢复连接。",
            "Keep the iPhone nearby while DiPlay restores the connection.",
        )
        is CarPlayStatus.Failed -> {
            when (hotspotRecovery()) {
                HotspotRecovery.OPEN_SETTINGS -> getString(R.string.diplay_car_hotspot_off_hint)
                HotspotRecovery.CONFIGURE -> getString(R.string.diplay_configure_hotspot_hint)
                HotspotRecovery.CONFIRM_OPEN, null -> {
                    val advice = ConnectionRecoveryAdvice.forFailure(status.message, geelyBluetoothEnabled)
                    connectionUiText(advice.chinese, advice.english)
                }
            }
        }
    }

    private fun connectionUiText(chinese: String, english: String): String =
        if (resources.configuration.locale?.language == "zh") chinese else english

    /**
     * Primary single-home-window connecting view: the approved B screen (top bar, USB/Wi-Fi tiles, status
     * panel, picker sheet) built once into [usbWaitingPanel] and refreshed in place from the live
     * [currentConnectionStatus], so connecting / unlock / failure / retry / cancel / phone selection never
     * leave this window. The projection is revealed only by the readiness gate (ADR-0014/0015).
     */
    private fun showConnectingPanel(panel: FrameLayout) {
        // Rebuild when first shown OR after a configuration change cleared the panel (removeAllViews),
        // so a rotation / width change never leaves an empty visible home panel.
        if (connectingView == null || panel.childCount == 0) {
            // A configuration change (day/night, size) rebuilds the view while the user may be reading 诊断说明:
            // carry the pane and its full text over, so it keeps holding the reveal and its close re-evaluates
            // once (as DiPlayActivity.render does). Without it the pane vanished and nothing revealed the ready
            // projection afterwards.
            val openDiagnostics = connectingView?.takeIf { it.diagnosticsVisible }
            val openDiagnosticsText = openDiagnostics?.diagnosticsFullText
            connectingView = null
            val header = diPlayPageHeader(
                connectionSelected = true,
                settingsSelected = false,
                onConnection = {},
                onSettings = ::openSettingsMenu,
                onCarHome = { startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)) },
            )
            val shell = DiPlayScreenShell(this, header)
            val view = DiPlayConnectionView(this) { wireless ->
                // The visible home rail must share the in-host switch/old-owner drain gate with diagnostics.
                switchHostTransport(wireless)
            }
            view.onDiagnosticsClosed = ::updateDebugOverlays
            shell.setContent(view)
            connectingView = view
            homeShell = shell
            panel.removeAllViews()
            panel.addView(shell, FrameLayout.LayoutParams(-1, -1))
            if (openDiagnostics != null) view.restoreDiagnostics(openDiagnosticsText)
            homePhonePicker.rebind()
        }
        refreshConnectingView()
    }

    private var homeShell: DiPlayScreenShell? = null

    /** Restore the raw diagnostic status when a scheduled retry is cancelled. */
    private var lastProgressStatus: CarPlayStatus? = null
    private val homeAttempt = DiPlayHomeAttempt()

    private fun homeToast(message: Int, vararg args: Any) {
        homeShell?.toast(getString(message, *args))
    }

    private fun cancelFromHome(@androidx.annotation.StringRes toastText: Int) {
        if (CarPlayBackgroundSession.isStopping()) return
        CarPlayBackgroundSession.stop { clean ->
            if (clean) { showHostHome(); homeToast(toastText) } else updateDebugOverlays()
        }
    }

    private fun selectedHomePhoneName(): String? {
        val useGeelyBt = AirPlayPersistence.loadGeelyBluetoothConnectionEnabled(this)
        if (!DiPlayPreferences.phoneSelectedForTransport(this, useGeelyBt)) return null
        return DiPlayPreferences.phoneName(this)?.takeIf { it.isNotBlank() }
    }

    /** Maps the real Host state onto the approved B states (UI derivation only; see DiPlayHomeProgress). */
    private fun refreshConnectingView() {
        val view = connectingView ?: return
        if (homePhonePicker.visible) return
        view.show(homeModel())
    }

    private fun homeModel(): DiPlayHomeModel {
        val status = currentConnectionStatus
        val wireless = CarPlayBackgroundSession.pendingClose()?.wireless ?: wirelessEnabled
        val phoneName = selectedHomePhoneName()
        val diagnostics = if (RuntimeDiagnostics.enabled()) DiPlayConnectionView.Action(R.string.diagnostics) {
            showUsbWaitDetails = true
            updateDebugOverlays()
        } else null
        // The selection is a wireless concept (USB uses whichever iPhone is plugged in), so USB has no row.
        fun phone(connectAfterSelection: Boolean) = if (!wireless) null
            else DiPlayHomeModel.Phone(phoneName) { homePhonePicker.open(connectAfterSelection) }
        // Persistent idle home (ADR-0015): no session and not mid-connect => the READY home, not the
        // connecting card. Connecting starts in-place via startConnection().
        CarPlayBackgroundSession.pendingClose()?.let { closing ->
            val blocked = closing.phase == CarPlayBackgroundSession.ClosePhase.BLOCKED
            return DiPlayHomeModel(
                state = if (blocked) DiPlayHomeState.FAILED else DiPlayHomeState.CONNECTING,
                wireless = wireless,
                status = getString(if (blocked) R.string.diplay_close_blocked else R.string.diplay_close_releasing),
                title = getString(if (blocked) R.string.diplay_close_blocked_title else R.string.diplay_close_releasing_title),
                body = getString(if (blocked) R.string.diplay_close_blocked_body else R.string.diplay_close_releasing_body),
                phone = null,
                actions = if (!blocked) emptyList() else listOf(
                    DiPlayConnectionView.Action(R.string.diplay_close_check, DiPlayButtonStyle.PRIMARY) { closing.recheck() },
                    DiPlayConnectionView.Action(R.string.diplay_close_exit) { exitPausedDiPlay() }),
                transportEnabled = false, diagnosticsExtra = diagnostics, teardownBlocked = blocked,
                diagnosticsBody = getString(if (blocked) R.string.diplay_close_diag_blocked else R.string.diplay_close_diag_releasing),
            )
        }
        val idleHome = homeIdle && !CarPlayBackgroundSession.hasSession() && status == null
        if (idleHome) {
            if (wireless && phoneName == null && homePhonePicker.knownEmpty) {
                return DiPlayHomeModel(
                    state = DiPlayHomeState.EMPTY, wireless = wireless,
                    status = getString(R.string.diplay_b_status_empty),
                    title = getString(R.string.diplay_b_title_empty),
                    body = getString(R.string.diplay_b_body_empty),
                    phone = null,
                    actions = listOf(DiPlayConnectionView.Action(R.string.diplay_b_add_phone, DiPlayButtonStyle.PRIMARY,
                        DiPlayGlyph.PLUS) { homePhonePicker.openPairing() }),
                    steps = DiPlayHomeProgress.pairing(),
                    stepLabels = listOf(getString(R.string.diplay_b_step_pair), getString(R.string.diplay_b_step_choose),
                        getString(R.string.diplay_b_step_carplay)),
                    diagnosticsExtra = diagnostics,
                )
            }
            return DiPlayHomeModel(
                state = DiPlayHomeState.IDLE, wireless = wireless,
                status = getString(R.string.diplay_disconnected),
                title = getString(R.string.diplay_b_title_idle),
                body = getString(if (wireless) R.string.diplay_b_body_idle_wifi else R.string.diplay_b_body_idle_usb),
                phone = phone(false),
                actions = listOf(DiPlayConnectionView.Action(R.string.diplay_connect_action, DiPlayButtonStyle.PRIMARY) {
                    startConnection(wirelessEnabled)
                }),
                diagnosticsExtra = diagnostics,
            )
        }
        val stopping = CarPlayBackgroundSession.isStopping()
        fun connecting(actions: List<DiPlayConnectionView.Action>): DiPlayHomeModel {
            val retrying = homeAttempt.number > 1
            val stage = homeAttempt.step
            val guidance = status?.let { guidanceFor(it) } ?: defaultConnectionGuidance()
            val actionable = status == CarPlayStatus.WaitingForMfi || status == CarPlayStatus.RequestingMfiPermission ||
                status == CarPlayStatus.WaitingForPairedIphone || status == CarPlayStatus.RequestingIphonePermission ||
                status == CarPlayStatus.WaitingForIphone
            return DiPlayHomeModel(
                state = DiPlayHomeState.CONNECTING, wireless = wireless,
                status = when {
                    reconnectScheduled -> getString(R.string.diplay_b_retry_pending)
                    retrying -> getString(R.string.diplay_b_attempt, homeAttempt.number)
                    stage == DiPlayHomeProgress.CARPLAY -> getString(R.string.diplay_b_step_carplay)
                    stage == DiPlayHomeProgress.LINK -> getString(
                        if (wireless) R.string.diplay_b_step_wireless else R.string.diplay_b_step_usb)
                    else -> getString(R.string.diplay_b_step_discover)
                },
                title = getString(when {
                    reconnectScheduled -> R.string.diplay_b_interrupted
                    retrying -> R.string.diplay_reopening_carplay
                    else -> R.string.diplay_b_title_connecting
                }),
                body = when {
                    reconnectScheduled -> getString(R.string.diplay_b_retry_help)
                    actionable -> guidance
                    stage == DiPlayHomeProgress.CARPLAY -> getString(R.string.diplay_b_wait_picture)
                    !wireless -> getString(R.string.diplay_b_wait_usb)
                    stage == DiPlayHomeProgress.LINK -> getString(R.string.diplay_b_wait_link)
                    else -> getString(R.string.diplay_b_wait_phone)
                },
                phone = phone(true), actions = actions,
                steps = homeAttempt.steps(if (reconnectScheduled) DiPlayStep.FAIL else DiPlayStep.ACTIVE),
                transportEnabled = false, diagnosticsExtra = diagnostics,
                diagnosticsBody = guidance.takeIf { status != null && !actionable },
            )
        }

        // Held connected home (ADR-0015 R2): the user manually returned home while a live session continues.
        // Offer to continue (reveal) or disconnect; a real MAIN frame alone does NOT auto-reveal here.
        val sessionActive = CarPlayBackgroundSession.hasSession() && !stopping
        if (userHoldingHome && sessionActive) {
            val ready = sink?.mainVideoReady() == true
            val actions = listOf(
                DiPlayConnectionView.Action(
                    if (ready) R.string.diplay_continue_carplay else R.string.diplay_continue_connection,
                    DiPlayButtonStyle.PRIMARY,
                ) { userHoldingHome = false; updateDebugOverlays() },
                DiPlayConnectionView.Action(R.string.disconnect, DiPlayButtonStyle.DISCONNECT) {
                    cancelFromHome(R.string.diplay_b_toast_disconnected)
                },
            )
            return if (ready) DiPlayHomeModel(
                state = DiPlayHomeState.CONNECTED, wireless = wireless,
                status = getString(R.string.carplay_connected),
                title = getString(R.string.diplay_b_title_connected),
                body = getString(if (wireless) R.string.diplay_via_wifi else R.string.diplay_via_usb),
                phone = phone(true), actions = actions, transportEnabled = false,
                diagnosticsExtra = diagnostics, showDiagnostics = false,
            ) else connecting(actions)
        }
        val cancel = DiPlayConnectionView.Action(R.string.diplay_cancel_wait, DiPlayButtonStyle.DISCONNECT) {
            cancelFromHome(R.string.diplay_b_toast_cancelled)
        }
        if (status is CarPlayStatus.Failed) {
            val recovery = hotspotRecovery()
            val actions = buildList {
                when (recovery) {
                    HotspotRecovery.OPEN_SETTINGS -> add(DiPlayConnectionView.Action(
                        R.string.open_car_hotspot_settings, DiPlayButtonStyle.PRIMARY,
                    ) { showDiPlayHome("car-hotspot-settings") })
                    HotspotRecovery.CONFIGURE -> add(DiPlayConnectionView.Action(
                        R.string.open_car_hotspot_settings, DiPlayButtonStyle.PRIMARY,
                    ) { showDiPlayHome("connection") })
                    HotspotRecovery.CONFIRM_OPEN -> add(DiPlayConnectionView.Action(
                        R.string.open_connection_setup, DiPlayButtonStyle.PRIMARY,
                    ) { showDiPlayHome("connection") })
                    null -> Unit
                }
                add(DiPlayConnectionView.Action(R.string.diplay_retry_connection,
                    if (recovery == null) DiPlayButtonStyle.PRIMARY else DiPlayButtonStyle.NORMAL, DiPlayGlyph.RETRY) {
                    retryFromHome()
                })
                add(cancel)
                // Open the real home phone picker (works even when transport is unchanged).
                if (wireless) add(DiPlayConnectionView.Action(R.string.diplay_switch_phone) { homePhonePicker.open(true) })
            }
            val reason = failureText(status)
            val advice = guidanceFor(status)
            return DiPlayHomeModel(
                state = DiPlayHomeState.FAILED, wireless = wireless,
                status = getString(
                    if (reconnectScheduled) R.string.diplay_b_retry_pending else R.string.diplay_b_status_failed
                ),
                title = getString(when (recovery) {
                    HotspotRecovery.OPEN_SETTINGS -> R.string.diplay_car_hotspot_off
                    HotspotRecovery.CONFIGURE -> R.string.diplay_configure_hotspot_title
                    HotspotRecovery.CONFIRM_OPEN -> R.string.geely_hotspot_confirm_title
                    null -> R.string.diplay_b_title_failed
                }),
                body = connectionUiText("$reason。$advice", "$reason. $advice"),
                phone = phone(true), actions = actions,
                steps = homeAttempt.steps(DiPlayStep.FAIL),
                transportEnabled = !stopping, diagnosticsExtra = diagnostics,
            )
        }
        if (status == CarPlayStatus.Pairing) {
            return DiPlayHomeModel(
                state = DiPlayHomeState.UNLOCK, wireless = wireless,
                status = getString(R.string.diplay_b_status_unlock),
                title = getString(R.string.diplay_b_title_unlock),
                body = getString(R.string.diplay_b_body_unlock),
                phone = phone(true), actions = listOf(cancel),
                steps = DiPlayHomeProgress.unlock(),
                transportEnabled = false, diagnosticsExtra = diagnostics,
            )
        }
        return connecting(listOf(cancel))
    }

    private fun updateDebugOverlays() {
        val wide = isWideConnectionSurface()
        updateConnectionTitle()
        connectionFailureView?.visibility = if (RuntimeDiagnostics.enabled() && lastFailureMessage != null &&
            currentConnectionStatus !is CarPlayStatus.Failed) View.VISIBLE else View.GONE
        connectionRail?.let { rail ->
            val showRail = diPlayLayoutWidth() >= 860 && connectionLogPanel == null
            rail.visibility = if (showRail) View.VISIBLE else View.GONE
            if (showRail) rail.show(wirelessEnabled)
        }
        connectionTransportLabelView?.let { label ->
            val updated = connectionTransportLabel()
            if (label.text != updated) {
                label.text = updated
                connectionTransportView?.setImageResource(connectionTransportIcon())
            }
        }
        val mainVideoActive = SCREEN_TYPE_MAIN in activeScreenStreamTypes
        updateFpsOverlay()
        // Single-home-window gate (ADR-0014): reveal the projection ONLY after the CURRENT main-screen
        // session actually rendered a usable frame this epoch. Stream-active alone (set at stream setup,
        // before any frame) and a stale cumulative count must NOT reveal; both layouts require MAIN.
        // Sink owns the honest readiness: CURRENT main stream epoch has rendered a usable picture.
        // Coherent reveal policy (ADR-0015 R2): a real MAIN frame reveals the projection ONLY when not in
        // settings / not holding the home / not idle (and only for the current per-epoch session). Shared
        // with applyFullscreenMode so the home panel and the OEM-bar chrome never disagree.
        val videoActive = shouldRevealProjection()
        applyFullscreenMode()
        // Primary connecting view = the SHARED DiPlayConnectionView, used for ALL pre-video states so
        // connecting / unlock wait / failure / retry stay in one home component with no separate page.
        // The rich bespoke connectionPanel is now only the opt-in advanced diagnostics view.
        val useWaitingPanel = !videoActive && !showUsbWaitDetails && (!shuttingDown.get() || CarPlayBackgroundSession.pendingClose() != null)
        val logsWereVisible = statusScrollView?.visibility == View.VISIBLE
        val connectionWasVisible = connectionPanel?.visibility == View.VISIBLE || usbWaitingPanel?.visibility == View.VISIBLE
        usbWaitingPanel?.let { panel ->
            panel.visibility = if (useWaitingPanel) View.VISIBLE else View.GONE
            if (useWaitingPanel) showConnectingPanel(panel)
        }
        connectionPanel?.visibility = if (!useWaitingPanel && !videoActive) View.VISIBLE else View.GONE
        connectionLogPanel?.visibility = if (wide) View.VISIBLE else View.GONE
        connectionCompactReportButton?.visibility = if (wide) View.GONE else View.VISIBLE
        // After the home panels were set hidden, not before: the moment the view state changed. The frame
        // that no longer draws them comes later and is not observed here. Repeats cost nothing.
        if (videoActive && connectionPanel?.visibility != View.VISIBLE && usbWaitingPanel?.visibility != View.VISIBLE) {
            markShown(ConnectionTimeline.Event.REVEALED)
        }
        if (connectionWasVisible && connectionPanel?.visibility != View.VISIBLE &&
            usbWaitingPanel?.visibility != View.VISIBLE) {
            Log.i("DiPlayUsbTiming", "event=main_connection_panel_hidden " +
                "elapsedNs=${android.os.SystemClock.elapsedRealtimeNanos()}")
        }
        statusScrollView?.visibility = if (!useWaitingPanel && wide && !mainVideoActive) View.VISIBLE else View.GONE
        // Hidden panels retain their model/file history without rebuilding text layouts.
        // Refresh once on reveal so a disconnect immediately shows current diagnostics.
        refreshKeyDiagnosticsView()
        if (!logsWereVisible && statusScrollView?.visibility == View.VISIBLE) {
            refreshLogView(System.currentTimeMillis())
        }
        updateLatestLogButton()
    }

    private fun updateFpsOverlay() {
        val source = sink.takeIf {
            showLiveFps && !shuttingDown.get() && !menuOpen && SCREEN_TYPE_MAIN in activeScreenStreamTypes
        }
        fpsOverlay?.showFrom(source)
    }

    private fun isWideConnectionSurface(): Boolean {
        val config = resources.configuration
        val widthDp = config.screenWidthDp
        val heightDp = config.screenHeightDp
        return widthDp >= WIDE_CONNECTION_MIN_WIDTH_DP && heightDp > 0 &&
            widthDp.toFloat() / heightDp.toFloat() >= WIDE_CONNECTION_MIN_ASPECT
    }

    private fun saveConnectionReport() {
        if (!RuntimeDiagnostics.enabled()) return

        if (connectionReportSaving) return
        connectionReportSaving = true
        val app = applicationContext
        val weak = java.lang.ref.WeakReference(this)
        val reportLog = sessionLog
        val visible = logLines.joinToString("\n") { it.text }
        val summary = keyDiagnostics.summary()
        val fileName = "DiPlay-诊断报告-" + SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date()) + ".txt"
        Thread({
            val result = runCatching {
                val report = buildString {
                    appendLine("DiPlay connection diagnostic report")
                    appendLine("Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}; build=${Build.DISPLAY}")
                    appendLine(summary)
                    appendLine("--- Current visible log snapshot ---")
                    appendLine(visible)
                    for (name in SessionLogFile.REPORT_NAMES) {
                        val file = File(app.filesDir, "logs/$name")
                        if (file.isFile) {
                            appendLine("--- $name ---")
                            file.useLines { lines -> lines.forEach { line -> DiagnosticRedactor.redact(line)?.let { appendLine(it) } } }
                        }
                    }
                }
                if (Build.VERSION.SDK_INT >= 29) DiagnosticExportStore.saveToDownloads(app.contentResolver, fileName, report)
                else DiagnosticExportStore.saveLegacy(app, fileName, report)
            }
            // Logged here, on the worker, before any window check: the page may be gone or rebuilt by the
            // time the save fails, and the original exception must not be lost with the dialog.
            result.exceptionOrNull()?.let { error ->
                DiagnosticExportStore.logFailure(TAG, "host", error)
                AsyncDiagnosticLog.append(reportLog, "Report not saved: " +
                    "${com.shilapi.xcertplay.forensics.DiagnosticSaveException.failureOf(error)} ${error.javaClass.simpleName}:${error.message}")
            }
            val activity = weak.get() ?: return@Thread
            activity.runOnUiThread {
                if (activity.hostUiDestroyed) return@runOnUiThread
                activity.connectionReportSaving = false
                val dialog = android.app.AlertDialog.Builder(activity).setPositiveButton(android.R.string.ok, null)
                val error = result.exceptionOrNull()
                if (error == null) {
                    dialog.setMessage(connectionUiText("报告已保存：", "Report saved: ") + result.getOrNull().toString())
                } else {
                    // The user gets the reason and the next step; the original exception is already logged.
                    dialog.setTitle(activity.getString(R.string.could_not_save_the_report))
                        .setMessage(activity.getString(DiagnosticExportStore.failureMessage(error)))
                }
                dialog.show()
            }
        }, "diplay-connection-report").apply { isDaemon = true; start() }
    }

    private fun appendLog(message: String) {
        if (!RuntimeDiagnostics.enabled()) return

        val safe = redactSingleLogLine(message) ?: return
        val now = System.currentTimeMillis()
        sessionLog?.append(formattedLogLine(safe, now))
        enqueueUiLogLine(safe, now)
    }

    private fun appendFileLog(message: String) {
        if (!RuntimeDiagnostics.enabled()) return

        val safe = redactSingleLogLine(message) ?: return
        sessionLog?.append(formattedLogLine(safe, System.currentTimeMillis()))
    }

    /** Adds a current-generation connection diagnostic already written to its async file log. */
    private fun appendUiLogOnly(message: String) {
        if (!RuntimeDiagnostics.enabled()) return

        val safe = redactSingleLogLine(message) ?: return
        enqueueUiLogLine(safe, System.currentTimeMillis())
    }

    private fun redactSingleLogLine(message: String): String? = DiagnosticRedactor.redact(message)
        ?.replace('\r', ' ')
        ?.replace('\n', ' ')

    private fun enqueueUiLogLine(message: String, timestampMillis: Long) {
        if (!RuntimeDiagnostics.enabled()) return

        if (hostUiDestroyed) return
        val update = Runnable {
            if (hostUiDestroyed) return@Runnable
            keyDiagnostics.update(message)
            refreshKeyDiagnosticsView()
            while (logLines.size >= MAX_VISIBLE_LOG_LINES) logLines.removeFirst()
            logLines.addLast(LogEntry(timestampMillis, formattedLogLine(message, timestampMillis)))
            if (!logRefreshScheduled) {
                logRefreshScheduled = true
                mainHandler.postDelayed(refreshPendingLogView, LOG_UI_REFRESH_INTERVAL_MILLIS)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) update.run() else mainHandler.post(update)
    }

    private fun formattedLogLine(message: String, nowMillis: Long): String =
        "${SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(nowMillis))}  $message"

    private fun refreshKeyDiagnosticsView() {
        if (connectionPanel?.visibility != View.VISIBLE) return
        keyDiagnosticsView?.apply {
            val summary = keyDiagnostics.summary()
            if (text.toString() != summary) text = summary
            visibility = if (summary.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    /**
     * Unattended forensics (ADR-0016): process-wide, idempotent, setup on its own worker thread.
     * Only with runtime diagnostics on the verified H53 build; never touches CarPlay behaviour.
     */
    private fun startForensics() {
        if (!RuntimeDiagnostics.enabled() || !com.shilapi.xcertplay.compat.GeelyForensicsBridge.platformSupported()) return
        runCatching {
            com.shilapi.xcertplay.forensics.ForensicsRuntime.start(
                applicationContext, com.shilapi.xcertplay.forensics.GeelyForensicsBackends(),
            )
        }.onFailure { Log.w(TAG, "Forensics runtime unavailable: ${it.javaClass.simpleName}") }
    }

    private fun initializeSessionLog() {
        if (!RuntimeDiagnostics.enabled()) return

        val logFile = File(File(filesDir, "logs"), "diplay.log")
        val activeLog = SessionLogFile(logFile)
        runCatching {
            activeLog.reset(
                "DiPlay log started " +
                    "${SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())} " +
                    "pid=${Process.myPid()} path=${logFile.absolutePath}",
            )
        }
        sessionLog = activeLog
        ConnectionTimingLog.attach(activeLog)
    }

    private fun refreshLogView(nowMillis: Long) {
        if (!RuntimeDiagnostics.enabled()) return

        val cutoff = nowMillis - LOG_RETENTION_MILLIS
        while (logLines.firstOrNull()?.timestampMillis?.let { it <= cutoff } == true) {
            logLines.removeFirst()
        }
        if (statusScrollView?.visibility == View.VISIBLE) {
            statusView?.text = logLines.joinToString("\n") { it.text }
            if (logFollowLatest) scrollLogsToBottom(force = true)
            updateLatestLogButton()
        }

        mainHandler.removeCallbacks(expireOldLogLines)
        logLines.firstOrNull()?.let { oldest ->
            val delay = (oldest.timestampMillis + LOG_RETENTION_MILLIS - nowMillis + 1L)
                .coerceAtLeast(1L)
            mainHandler.postDelayed(expireOldLogLines, delay)
        }
    }

    private fun scrollLogsToBottom(force: Boolean = false) {
        if (!force && !logFollowLatest) return
        statusScrollView?.post {
            if (hostUiDestroyed) return@post
            programmaticLogScroll = true
            statusScrollView?.fullScroll(View.FOCUS_DOWN)
            statusScrollView?.post {
                programmaticLogScroll = false
                updateLatestLogButton()
            }
        }
    }

    private fun updateLatestLogButton() {
        val button = latestLogButton ?: return
        val wideVisible = statusScrollView?.visibility == View.VISIBLE
        button.visibility = if (wideVisible) View.VISIBLE else View.GONE
        button.text = if (logFollowLatest) {
            connectionUiText("自动跟随中", "Following latest")
        } else {
            connectionUiText("回到最新", "Back to latest")
        }
    }

    private fun applyFullscreenMode() {
        // Only claim the whole screen (hide the OEM status / climate bars) once the CURRENT session has a
        // usable MAIN picture. Pre-ready (connecting/unlock/failure/retry) the host keeps the OEM bars so
        // it does not read as an early fullscreen takeover. Honest readiness = sink current-epoch MAIN
        // rendered frame (not stream-active/timer/cumulative count). See CarPlayWindowChrome / ADR-0014.
        val videoReady = shouldRevealProjection()
        observeGeelyMediaFocus(videoReady)
        if (!videoReady) wheelInput?.invalidate()
        if (Build.VERSION.SDK_INT < 20) {
            if (CarPlayWindowChrome.legacyFullscreen(videoReady)) {
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            } else {
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            }
            return
        }
        val hideTop = CarPlayWindowChrome.hideStatusBar(videoReady, hideTopBar)
        val hideBottom = CarPlayWindowChrome.hideNavigationBar(videoReady, hideBottomBar)
        WindowCompat.setDecorFitsSystemWindows(window, !(hideTop && hideBottom))
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (hideTop) {
            controller.hide(WindowInsetsCompat.Type.statusBars())
        } else {
            controller.show(WindowInsetsCompat.Type.statusBars())
        }
        if (hideBottom) {
            controller.hide(WindowInsetsCompat.Type.navigationBars())
        } else {
            controller.show(WindowInsetsCompat.Type.navigationBars())
        }
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    /** Switch labels are API 21; tint setters are API 23. */
    private fun Switch.applyMenuSwitchTints() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) showText = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(MENU_ACCENT, MENU_SECONDARY),
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(MENU_ACCENT_TRACK, MENU_TRACK_OFF),
            )
        }
    }

    /** SeekBar tint and split-track setters are API 21. */
    private fun SeekBar.applyMenuSeekBarTints() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return
        splitTrack = false
        progressTintList = ColorStateList.valueOf(MENU_ACCENT)
        thumbTintList = ColorStateList.valueOf(MENU_ACCENT)
    }

    private fun View.tintBackgroundCompat(color: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            backgroundTintList = ColorStateList.valueOf(color)
        }
    }

    private fun RadioButton.tintRadioCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            buttonTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(MENU_ACCENT, MENU_SECONDARY),
            )
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun CarPlayStatus.describe(): String = when (this) {
        CarPlayStatus.DiscoveringMfi -> getString(R.string.preparing_mfi_authentication)
        CarPlayStatus.WaitingForMfi -> getString(R.string.waiting_for_mfi_coprocessor)
        CarPlayStatus.RequestingMfiPermission -> getString(R.string.requesting_mfi_usb_permission)
        CarPlayStatus.MfiReady -> getString(R.string.mfi_authentication_ready)
        CarPlayStatus.StartingHotspot -> getString(R.string.starting_wireless_hotspot)
        is CarPlayStatus.HotspotReady -> connectionUiText("无线热点已就绪", "Wireless hotspot is ready")
        CarPlayStatus.WaitingForPairedIphone -> getString(R.string.waiting_for_paired_iphone)
        CarPlayStatus.ConnectingBluetooth -> getString(R.string.connecting_bluetooth)
        CarPlayStatus.BluetoothReady -> connectionUiText("蓝牙数据通道已就绪", "Bluetooth data transport is ready")
        CarPlayStatus.WirelessIdentified -> connectionUiText("iAP2 设备识别已通过", "iAP2 identification succeeded")
        CarPlayStatus.WirelessAuthenticated -> connectionUiText("iAP2 认证已通过", "iAP2 authentication succeeded")
        CarPlayStatus.WaitingForWifiJoin -> connectionUiText("已发送 Wi-Fi 配置，等待后续确认", "Wi-Fi configuration sent; awaiting confirmation")
        CarPlayStatus.RunningWireless -> getString(R.string.wireless_carplay_control_running)
        CarPlayStatus.WirelessActive -> getString(R.string.wireless_carplay_active)
        CarPlayStatus.DiscoveringIphone -> getString(R.string.discovering_iphone)
        CarPlayStatus.WaitingForIphone -> getString(R.string.waiting_for_iphone_over_usb)
        CarPlayStatus.RequestingIphonePermission -> getString(R.string.requesting_iphone_usb_permission)
        CarPlayStatus.WaitingForReenumeration -> getString(R.string.status_waiting_reenumeration)
        CarPlayStatus.SelectingConfiguration -> getString(R.string.selecting_carplay_configuration)
        CarPlayStatus.OpeningDataPaths -> getString(R.string.opening_usb_data_paths)
        CarPlayStatus.Pairing -> getString(R.string.pairing_with_iphone)
        CarPlayStatus.ConnectingControl -> getString(R.string.connecting_iap2_control)
        CarPlayStatus.AttachingNetwork ->
            if (wirelessEnabled) getString(R.string.starting_airplay_service) else getString(R.string.status_attaching_ncm)
        CarPlayStatus.RunningControl -> getString(R.string.carplay_control_running)
        CarPlayStatus.ControlEnded -> getString(R.string.carplay_control_window_ended)
        is CarPlayStatus.Failed -> getString(R.string.status_failed, failureText(this))
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val SCREEN_TYPE_MAIN = 110
        const val SCREEN_TYPE_ALT = 111
        private const val CENTER_MAP_IDLE_MILLIS = 3_000L // a reconnect is quicker; a session end is not
        const val LOG_RETENTION_MILLIS = 5 * 60_000L
        const val MAX_VISIBLE_LOG_LINES = 400
        const val LOG_UI_REFRESH_INTERVAL_MILLIS = 250L
        const val STAGE_STALL_NOTICE_MILLIS = 30_000L
        const val WIDE_CONNECTION_MIN_WIDTH_DP = 900
        const val WIDE_CONNECTION_MIN_ASPECT = 1.6f
        const val DISPLAY_CHANGE_DEBOUNCE_MILLIS = 500L
        const val CONFIGURATION_POLL_INTERVAL_MILLIS = 2_000L
        const val RECONNECT_DELAY_MILLIS = 2_000L
        const val IAP_TUNNEL_RECONNECT_DELAY_MILLIS = 15_000L
        const val CONTROLLER_CLOSE_TIMEOUT_MILLIS = 4_000L
        const val AUDIO_CAPTURE_MARKER = "audio-capture.enabled"
        const val AUDIO_CAPTURE_DIRECTORY = "audio-captures"
        const val AUDIO_RAW_HEAD_FEEDBACK_MARKER = "audio-raw-head-feedback.enabled"
        const val VIDEO_NEWEST_OUTPUT_ONLY_MARKER = "video-newest-output-only.enabled"
        const val ANW_CONNECT_POLL_EVERY_SECOND_MARKER = "anw-connect-poll-1s.enabled"
        const val PROTOCOL_TRACE_PREFIX = "TRACE "
        const val THREE_FINGER_COUNT = 3
        const val THREE_FINGER_SWIPE_DISTANCE_DP = 72
        const val THREE_FINGER_SWIPE_DIRECTION_RATIO = 1.15f
        const val MAX_SETTINGS_MENU_WIDTH_PX = 1200
        val MENU_BACKGROUND = Color.rgb(12, 16, 19)
        val MENU_SECONDARY = Color.rgb(170, 180, 190)
        val MENU_ACCENT = Color.rgb(127, 205, 154)
        val MENU_ACCENT_TRACK = Color.rgb(78, 143, 102)
        val MENU_TRACK_OFF = Color.rgb(64, 74, 80)
        val MENU_BUTTON_TEXT = Color.rgb(8, 17, 11)
        val MENU_DANGER = Color.rgb(190, 45, 45)
        val NO_VIDEO_BACKGROUND = Color.rgb(0x16, 0x16, 0x18)
    }

    private data class DisplaySize(val width: Int, val height: Int)
    private data class LogEntry(val timestampMillis: Long, val text: String)
private data class HotspotStatus(
        val state: String,
        val ssid: String? = null,
        val band: String? = null,
        val channel: Int? = null,
        val backend: String? = null,
    )
}

internal data class CarPlaySessionDisplay(
    val width: Int,
    val height: Int,
    val rotation: Int,
    val hideTopBar: Boolean,
    val hideBottomBar: Boolean,
    // Compare unscaled startup window dimensions, not the scaled video canvas.
    val windowWidth: Int,
    val windowHeight: Int,
)

/** Process-local hand-off for keeping the CarPlay session alive while no Activity is visible. */
internal object CarPlayBackgroundSession {
    @Volatile var active = false
    private var stopAction: ((((Boolean) -> Unit)) -> Unit)? = null
    private var stopping = false
    private var owner: Any? = null
    private var sessionSerial = 0L
    @Synchronized fun isOwner(candidate: Any): Boolean = owner === candidate
    @Synchronized fun hasSession(): Boolean = stopAction != null || stopping
    @Synchronized fun isStopping(): Boolean = stopping || pendingClose != null

    /** Monotonic identity of the CURRENT session (0 when none), so a deferred CarPlay entry armed for one
     * session is invalidated when the session is replaced before the entry fires (single-home-window). */
    @Synchronized fun sessionToken(): Long = if (hasSession()) sessionSerial else 0L

    data class Target(val wireless: Boolean, val phoneAddress: String?, val phoneName: String?)
    private var target: Target? = null
    @Synchronized fun connectionTarget(): Target? = target
    @Synchronized fun updatePhoneName(expectedOwner: Any, name: String) {
        if (owner === expectedOwner) target = target?.copy(phoneName = name)
    }

    enum class ClosePhase { RELEASING, BLOCKED }
    class PendingClose(val owner: Any, val controller: CarPlayController?, val wireless: Boolean?, val recheck: () -> Unit) {
        @Volatile var phase = ClosePhase.RELEASING
        @Volatile var stopRequested = false
        @Volatile var wasBlocked = false
    }
    private var pendingClose: PendingClose? = null
    private var observerOwner: Any? = null
    private var closeObserver: (() -> Unit)? = null
    @Synchronized fun pendingClose(): PendingClose? = pendingClose
    fun observeClose(owner: Any, observer: (() -> Unit)?) = synchronized(this) {
        if (observer != null) { observerOwner = owner; closeObserver = observer }
        else if (observerOwner === owner) { observerOwner = null; closeObserver = null }
    }
    private fun changed() { val callback = synchronized(this) { closeObserver }; callback?.invoke() }
    fun beginClose(owner: Any, controller: CarPlayController?, recheck: () -> Unit): PendingClose {
        val result = synchronized(this) {
            pendingClose ?: PendingClose(owner, controller, target?.wireless, recheck).also { pendingClose = it }
        }
        changed()
        return result
    }
    fun blockClose(close: PendingClose, failed: () -> Unit = {}) {
        synchronized(this) {
            if (pendingClose !== close) return
            close.phase = ClosePhase.BLOCKED
            close.wasBlocked = true
        }
        // Publish the blocked phase before callbacks so a reentrant stop also receives false.
        // End this failed batch BEFORE notifying observers: a just-finished controller may let
        // that notification synchronously recheck/return idle, but must never revive old intents.
        completeStop(false)
        failed()
        changed()
    }
    fun claimRecheck(close: PendingClose): Boolean {
        synchronized(this) {
            if (pendingClose !== close || close.phase != ClosePhase.BLOCKED) return false
            close.phase = ClosePhase.RELEASING
        }
        changed()
        return true
    }
    fun completeClose(close: PendingClose): Boolean {
        synchronized(this) {
            if (pendingClose !== close || close.controller?.awaitClosed(0) == false) return false
            pendingClose = null
        }
        releaseOwnerAfterClose(close.owner)
        changed()
        return true
    }

    private val stopWaiters = mutableListOf<(Boolean) -> Unit>()

    /** False finishes the wait without authorizing a new owner; callers must keep their UI paused. */
    fun stop(completion: (Boolean) -> Unit = {}) {
        var action: ((((Boolean) -> Unit)) -> Unit)? = null
        synchronized(this) {
            pendingClose?.let {
                it.stopRequested = true
                if (it.phase == ClosePhase.BLOCKED) { action = null }
                else { stopWaiters.add(completion); return }
            }
            if (pendingClose != null) action = null
            else {
                if (stopping) { stopWaiters.add(completion); return }
                action = stopAction
                if (action != null) { stopping = true; stopWaiters.add(completion) }
            }
        }
        val dispatch = action
        if (dispatch == null) { completion(pendingClose() == null); return }
        dispatch.invoke(::completeStop)
    }

    fun completeStop(clean: Boolean) {
        val callbacks = synchronized(this) {
            stopping = false
            stopWaiters.toList().also { stopWaiters.clear() }
        }
        callbacks.forEach { it(clean) }
        // A Host that only observes (built during another Host's close) learns here that the batch is over.
        // A failed batch is published by blockClose itself, after its own ordering; nothing is added there.
        if (clean) changed()
    }

    data class Snapshot(
        val controller: CarPlayController,
        val sink: AndroidMediaSink,
        val width: Int,
        val height: Int,
        val display: CarPlaySessionDisplay,
        val target: Target,
    )

    private var controller: CarPlayController? = null
    private var sink: AndroidMediaSink? = null
    private var width = 0
    private var height = 0
    private var display: CarPlaySessionDisplay? = null

    /** True iff the live session's sink reports the current main stream has rendered a usable frame.
     * Lets the home window defer/decide CarPlay entry on the same honest readiness the host uses. */
    @Synchronized
    fun videoReady(): Boolean = sink?.mainVideoReady() == true

    @Synchronized
    fun snapshot(): Snapshot? {
        val currentController = controller ?: return null
        val currentSink = sink ?: return null
        val currentDisplay = display ?: return null
        val currentTarget = target ?: return null
        return Snapshot(currentController, currentSink, width, height, currentDisplay, currentTarget)
    }

    @Synchronized
    fun store(controller: CarPlayController, sink: AndroidMediaSink, width: Int, height: Int,
        owner: Any, display: CarPlaySessionDisplay, target: Target, stop: ((Boolean) -> Unit) -> Unit) {
        this.stopAction = stop
        this.owner = owner
        this.sessionSerial++
        this.controller = controller
        this.sink = sink
        this.width = width
        this.height = height
        this.display = display
        this.target = target
    }

    @Synchronized
    fun clear(expected: CarPlayController? = null, keepOwner: Boolean = false) {
        if (expected != null && controller !== expected) return
        controller = null
        sink = null
        if (!keepOwner && pendingClose == null) {
            stopAction = null
            owner = null
            target = null
        }
        active = false
        width = 0
        height = 0
        display = null
    }

    /** Only a successfully drained owner may unblock a new Activity's connection attempt. */
    @Synchronized
    fun releaseOwnerAfterClose(expectedOwner: Any) {
        if (owner === expectedOwner) clear()
    }
}
