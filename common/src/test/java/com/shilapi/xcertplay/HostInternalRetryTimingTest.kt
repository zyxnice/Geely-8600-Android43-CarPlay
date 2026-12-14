package com.shilapi.xcertplay

import android.content.ComponentName
import android.content.Intent
import android.graphics.SurfaceTexture
import android.os.Looper
import android.view.TextureView
import android.view.View
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.compat.GeelyMediaOptions
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.ConnectionTimeline
import com.shilapi.xcertplay.orchestration.ConnectionTimeline.Event
import com.shilapi.xcertplay.orchestration.ConnectionTimeline.Outcome
import com.shilapi.xcertplay.orchestration.ConnectionTimeline.Trigger
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import java.io.File
import java.net.Socket
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * The controller's own wireless retry keeps the controller, the media engine and the sink; only the timing
 * record is replaced. The picture events of the next main stream must reach the new record, and nothing of
 * the previous stream may.
 *
 * Real CarPlayHostActivity, real AndroidMediaSink (through the host's createMediaSink and stream observer)
 * and a real CarPlayController whose own startWireless()/restartWireless() run; its bring-up worker is held,
 * so no hotspot, Bluetooth or network is touched. A stream is set up the way a session of a given run does
 * it: through that run's media handler, which here ends in the sink's own stream setup. Pictures are
 * produced by the sink's own per-epoch render callback. This checks the bookkeeping on a host JVM, not that
 * a head unit decoded or showed anything.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "zh-rCN-w1920dp-h590dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class HostInternalRetryTimingTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var lifecycle: ActivityController<CarPlayHostActivity>
    private lateinit var activity: CarPlayHostActivity
    private lateinit var sink: AndroidMediaSink
    private lateinit var controller: CarPlayController
    private lateinit var first: ConnectionTimeline.Attempt
    /** Whether the home was still shown at the moment each "revealed" line was written, in order. */
    private val homeShownAtReveal = mutableListOf<Boolean>()
    private val timeline = ConnectionTimeline(sink = { line ->
        if (line.contains(" event=revealed ")) homeShownAtReveal.add(homeShown)
        ConnectionTimingLog.emit(line)
    })
    /** Stands for the media engine: a main-screen setup that reaches the sink, as CarPlayMediaEngine's does. */
    private val media = object : AirPlayMediaHandler {
        override fun onScreen(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Int? {
            sink.onScreenStreamActive(type, true)
            return 7000
        }
    }
    private val session by lazy {
        AirPlaySession(Socket(), airPlayConfig, AirPlayIdentity.generate(), PairingStore(), null,
            object : AirPlaySessionListener {}, object : AirPlayMediaHandler {})
    }
    private val airPlayConfig = AirPlayConfig(deviceName = "test", deviceId = "02:00:00:00:00:02",
        btMac = "02:00:00:00:00:01", sourceVersion = "1", main = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 720))

    /** Holds the controller's bring-up work: a retry is requested and recorded, and never reaches a radio. */
    private class HeldExecutor : AbstractExecutorService() {
        @Volatile private var down = false
        override fun execute(command: Runnable) = Unit
        override fun shutdown() { down = true }
        override fun shutdownNow(): MutableList<Runnable> { down = true; return mutableListOf() }
        override fun isShutdown() = down
        override fun isTerminated() = down
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    private fun field(target: Any, name: String) = target.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun get(target: Any, name: String): Any? = field(target, name).get(target)
    private fun set(target: Any, name: String, value: Any?) = field(target, name).set(target, value)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun setBootstrapReady(ready: Boolean) =
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }.setBoolean(DiPlayBootstrap, ready)

    private fun stored(attempt: ConnectionTimeline.Attempt): List<String> {
        assertTrue(ConnectionTimingLog.awaitIdle(5_000))
        return File(activity.filesDir, "logs/diplay.log").readLines().filter { it.contains(" CONNECTION_TIMING attempt=${attempt.id} ") }
    }

    @Before fun setUp() {
        app.getSharedPreferences("diplay", 0).edit().clear().commit()
        AirPlayPersistence.saveGeelyBluetoothConnectionEnabled(app, false)
        CarPlayBackgroundSession.clear()
        shadowOf(app).declareComponentUnbindable(ComponentName(
            "com.ts.car.someip.service", "com.ts.car.someip.service.manager.SomeIpServerService"))
        setBootstrapReady(true)
        lifecycle = Robolectric.buildActivity(CarPlayHostActivity::class.java, Intent())
        activity = lifecycle.create().start().resume().visible().get()
        set(activity, "wirelessEnabled", true)
        set(activity, "homeIdle", false)
        set(activity, "currentConnectionStatus", CarPlayStatus.WaitingForIphone)

        first = timeline.begin(Trigger.USER, "wifi", 0)
        sink = activity.javaClass.getDeclaredMethod("createMediaSink",
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            GeelyMediaOptions::class.java).apply { isAccessible = true }
            .invoke(activity, 1920, 720, 0, GeelyMediaOptions()) as AndroidMediaSink
        controller = CarPlayController(activity,
            CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL, transport = CarPlayTransport.WIRELESS,
                useGeelyFactoryHotspot = true, wirelessHotspotMode = WirelessHotspotMode.MANUAL,
                identification = Iap2IdentificationConfig(name = "test", modelIdentifier = "test", manufacturer = "test",
                    serialNumber = "test", firmwareVersion = "1", hardwareVersion = "1", carPlayUsbInterfaceNumber = 3)),
            airPlayConfig, AirPlayIdentity.generate(), PairingStore(), object : AirPlaySessionListener {},
            media, {}, connectionTiming = first)
        (get(controller, "executor") as ExecutorService).shutdownNow()
        set(controller, "executor", HeldExecutor())
        activity.javaClass.getDeclaredMethod("observeMainStream", AndroidMediaSink::class.java, CarPlayController::class.java)
            .apply { isAccessible = true }.invoke(activity, sink, controller)
        set(activity, "sink", sink)
        set(activity, "controller", controller)
        // The first bring-up request: the controller is in its wireless phase, on its first run.
        controller.javaClass.getDeclaredMethod("startWireless").apply { isAccessible = true }.invoke(controller)
        set(activity, "currentSurfaceTexture", texture)
        refresh()
        assertTrue("connecting, before any picture: the home is shown", homeShown)
    }

    @After fun tearDown() {
        controller.close()
        assertTrue(controller.awaitClosed(2000))
        CarPlayBackgroundSession.pendingClose()?.let { assertTrue(CarPlayBackgroundSession.completeClose(it)) }
        set(activity, "controller", null)
        set(activity, "sink", null)
        idle()
        assertTrue(ConnectionTimingLog.awaitIdle(5_000))
        lifecycle.close()
        idle()
        sink.close()
        CarPlayBackgroundSession.active = false
        CarPlayBackgroundSession.clear()
        setBootstrapReady(false)
    }

    private val texture = SurfaceTexture(0)
    private val homeShown get() = (get(activity, "usbWaitingPanel") as View).visibility == View.VISIBLE

    /** What the sink's picture notification posts to the UI thread. */
    private fun refresh() {
        activity.javaClass.getDeclaredMethod("updateDebugOverlays").apply { isAccessible = true }.invoke(activity)
        idle()
    }

    /** The TextureView reporting that it took a new picture. */
    private fun textureUpdated() =
        (get(activity, "textureListener") as TextureView.SurfaceTextureListener).onSurfaceTextureUpdated(texture)

    private class Run(val generation: Int, val attempt: ConnectionTimeline.Attempt)
    private fun currentRun() =
        Run((get(controller, "wirelessGeneration") as java.util.concurrent.atomic.AtomicInteger).get(), controller.connectionAttempt!!)

    // Drive the real wireless and Host listeners. Hold teardown work so its request is observable
    // without starting a second controller, and release the real controller in tearDown.
    private fun withSessions(check: (AirPlaySessionListener, AirPlaySession) -> Unit) {
        val host = activity.javaClass.getDeclaredMethod("createSessionListener", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(activity, generation()) as AirPlaySessionListener
        set(controller, "uiListener", host)
        set(controller, "uiStatusReporter", statusReporter())
        val events = controller.javaClass.getDeclaredMethod("wirelessSessionListener", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(controller, currentRun().generation) as AirPlaySessionListener
        val size = activity.javaClass.declaredClasses.first { it.simpleName == "DisplaySize" }
            .declaredConstructors.first { it.parameterCount == 2 }.apply { isAccessible = true }.newInstance(1920, 590)
        set(activity, "activeDisplaySize", size)
        val original = get(activity, "teardownExecutor")
        set(activity, "teardownExecutor", HeldExecutor())
        CarPlayBackgroundSession.store(controller, sink, 1920, 590, activity,
            CarPlaySessionDisplay(1920, 720, 0, false, false, 1920, 590),
            CarPlayBackgroundSession.Target(true, null, null)) {}
        val next = AirPlaySession(Socket(), airPlayConfig, AirPlayIdentity.generate(), PairingStore(), null,
            object : AirPlaySessionListener {}, object : AirPlayMediaHandler {})
        try {
            check(events, next)
        } finally {
            set(activity, "teardownExecutor", original)
            session.close()
            next.close()
        }
    }

    private fun generation() = get(activity, "restartGeneration") as Int
    @Suppress("UNCHECKED_CAST")
    private fun statusReporter() = activity.javaClass.getDeclaredMethod("createStatusReporter", Int::class.javaPrimitiveType)
        .apply { isAccessible = true }.invoke(activity, generation()) as (CarPlayStatus) -> Unit
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    private fun assertRecovered(next: AirPlaySession) {
        val before = generation()
        advance(1999)
        assertEquals(before, generation())
        advance(2)
        assertEquals("old retry tore down a healthy session", before, generation())
        assertFalse(get(activity, "handshakeResetInProgress") as Boolean)
        assertSame(next, get(activity, "activeAirPlaySession"))
        assertTrue(CarPlayBackgroundSession.active)
        assertFalse(get(activity, "retryingConnection") as Boolean)
    }

    private fun assertOneRetry() {
        val before = generation()
        advance(1999)
        assertEquals(before, generation())
        advance(2)
        assertEquals(before + 1, generation())
        assertTrue(get(activity, "handshakeResetInProgress") as Boolean)
        assertEquals(1, get(activity, "reconnectAttempts"))
    }

    @Test fun lateEndOfOldSessionKeepsReplacementActive() = withSessions { events, next ->
        events.onSessionActive(session)
        events.onSessionActive(next)
        events.onSessionEnded(session)
        assertRecovered(next)
    }

    @Test fun newRecordDuringBackoffCancelsOldRetry() = withSessions { events, next ->
        events.onSessionActive(session)
        events.onSessionEnded(session)
        assertEquals("等待重试", progressModel().status)
        events.onSessionActive(next)
        assertRecovered(next)
        assertEquals("正在连接 iPhone", progressModel().title)
        assertFalse(progressModel().status.contains("尝试"))
    }

    @Test fun delayedUiCallbacksCannotOverwriteNewerRecord() = withSessions { events, next ->
        events.onSessionActive(session)
        events.onSessionActive(next)
        val host = get(controller, "uiListener") as AirPlaySessionListener
        host.onSessionActive(session)
        assertSame(next, get(activity, "activeAirPlaySession"))
        host.onSessionEnded(session)
        assertRecovered(next)
    }

    @Test fun retryRecordMeasuresRecoveryFromBeforeBackoff() = withSessions { events, _ ->
        events.onSessionActive(session)
        events.onSessionEnded(session)
        val afterLoss = System.nanoTime()
        assertOneRetry()
        val pending = get(activity, "pendingTiming") as ConnectionTimeline.Attempt
        assertEquals(Trigger.RETRY_AFTER_LOSS, pending.trigger)
        val start = get(pending, "lossStartNs") as Long?
        assertTrue("retry lost the time before backoff", start != null && start <= afterLoss)
    }

    @Test fun actualLossStillRetriesOnce() = withSessions { events, _ ->
        events.onSessionActive(session)
        events.onSessionEnded(session)
        events.onSessionEnded(session)
        assertFalse(CarPlayBackgroundSession.active)
        assertOneRetry()
    }

    @Test fun failureBeforeFirstRecordStillRetries() = withSessions { events, _ ->
        events.onSessionEnded(session)
        assertOneRetry()
    }

    @Test fun transportFailureOutlivesNewRecordEvenWithSessionRetryPending() = withSessions { events, next ->
        events.onSessionActive(session)
        events.onSessionEnded(session)
        events.onTransportError("listener failed")
        events.onSessionActive(next)
        assertOneRetry()
    }

    @Test fun newLossAfterRecoveryGetsItsOwnFullDelay() = withSessions { events, next ->
        events.onSessionActive(session)
        events.onSessionEnded(session)
        advance(1000)
        events.onSessionActive(next)
        events.onSessionEnded(next)
        assertOneRetry()
    }

    @Test fun lostTunnelIsSupersededByAnotherSession() = withSessions { events, next ->
        events.onSessionActive(session)
        statusReporter()(CarPlayStatus.Failed("Wireless iAP2 tunnel closed", tunnelLost = true))
        events.onSessionActive(next)
        assertRecovered(next)
    }

    @Test fun repeatedRecordOfOriginalSessionDoesNotRepairBrokenTunnel() = withSessions { events, _ ->
        events.onSessionActive(session)
        statusReporter()(CarPlayStatus.Failed("Wireless iAP2 tunnel closed", tunnelLost = true))
        events.onSessionActive(session)
        assertOneRetry()
    }

    @Test fun tunnelReplacedDuringUiDeliveryCannotStartARetry() = withSessions { events, _ ->
        events.onSessionActive(session)
        val ticket = get(controller, "tunnelEpoch") as java.util.concurrent.atomic.AtomicInteger
        val original = ticket.get()
        val host = statusReporter()
        val delivery: (CarPlayStatus) -> Unit = {
            ticket.incrementAndGet()
            host(it)
        }
        set(controller, "uiStatusReporter", delivery)
        controller.javaClass.declaredMethods.single { it.name == "reportTunnelLoss" }
            .apply { isAccessible = true }
            .invoke(controller, currentRun().generation, original, session, "Wireless iAP2 tunnel closed")
        advance(1)
        assertEquals(original + 1, ticket.get())
        assertRecovered(session)
    }

    @Test fun replacementTunnelOnSameSessionRevokesOldRetry() = withSessions { events, _ ->
        events.onSessionActive(session)
        statusReporter()(CarPlayStatus.Failed("Wireless iAP2 tunnel closed", tunnelLost = true))
        (get(controller, "tunnelEpoch") as java.util.concurrent.atomic.AtomicInteger).incrementAndGet()
        assertRecovered(session)
    }

    @Test fun mirrorAndOldDecoderCannotNotifyCurrentMainHandler() {
        val factory = sink.javaClass.getDeclaredMethod("newVideoDecoder", Int::class.javaPrimitiveType,
            android.view.Surface::class.java, String::class.java).apply { isAccessible = true }
        fun decoder(label: String?) = factory.invoke(sink, 110, null, label) as java.io.Closeable
        @Suppress("UNCHECKED_CAST")
        fun report(decoder: java.io.Closeable) = (get(decoder, "report") as (String) -> Unit)("first frame rendered")
        val current = mutableListOf<String>()
        sink.setVideoDiagnosticHandler(110) {}
        decoder(null).use { old ->
            sink.setVideoDiagnosticHandler(110) { current += it }
            report(old)
            decoder(" mirror=cluster").use(::report)
            assertTrue(current.toString(), current.isEmpty())
            decoder(null).use(::report)
            assertEquals(listOf("first frame rendered"), current)
        }
    }

    @Test fun startupStallAfterRecordWithoutPictureStillRetries() = withSessions { events, _ ->
        events.onSessionActive(session)
        val before = generation()
        advance(60_000)
        assertTrue(controller.isStartupStalled())
        assertEquals(before, generation())
        assertTrue(get(activity, "retryingConnection") as Boolean)
        advance(2001)
        assertEquals(before + 1, generation())
        assertTrue(get(activity, "handshakeResetInProgress") as Boolean)
    }

    @Test fun newControlRequestAfterStallRevokesRetry() = withSessions { events, _ ->
        events.onControlSocketAccepted()
        advance(60_000)
        assertTrue(controller.isStartupStalled())
        assertTrue(get(activity, "retryingConnection") as Boolean)
        val before = generation()
        events.onFirstControlRequest(session)
        advance(2001)
        assertFalse(controller.isStartupStalled())
        assertEquals(before, generation())
        assertFalse(get(activity, "retryingConnection") as Boolean)
    }

    /**
     * A session of [run] sets up the main stream, through the media handler the controller gave that run's
     * AirPlay service. Returns the render callback the stream's decoder holds (bound to the stream's epoch).
     */
    private fun mainStreamSetUp(run: Run): () -> Unit {
        val handler = controller.javaClass.getDeclaredMethod("wirelessMedia", Int::class.javaPrimitiveType,
            ConnectionTimeline.Attempt::class.java).apply { isAccessible = true }
            .invoke(controller, run.generation, run.attempt) as AirPlayMediaHandler
        assertEquals(7000, handler.onScreen(session, 110, emptyMap()))
        idle()
        @Suppress("UNCHECKED_CAST")
        return sink.javaClass.getDeclaredMethod("mainRenderCallback", Int::class.javaPrimitiveType, String::class.java)
            .apply { isAccessible = true }.invoke(sink, 110, null) as () -> Unit
    }

    /** The controller's own retry (what reconnectIphone() runs for Wi-Fi once MFi is open). */
    private fun internalRetry(): ConnectionTimeline.Attempt {
        val before = controller.connectionAttempt
        val generation = currentRun().generation
        controller.javaClass.getDeclaredMethod("restartWireless").apply { isAccessible = true }.invoke(controller)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        // The retry thread closes the (empty) wireless stack and requests the next bring-up.
        while (controller.connectionAttempt?.at(Event.HOTSPOT_BEGIN) == null && System.nanoTime() < deadline) Thread.sleep(5)
        val next = controller.connectionAttempt!!
        assertNotSame(before, next)
        assertNotNull("the retry reached its own bring-up request", next.at(Event.HOTSPOT_BEGIN))
        while (currentRun().generation < generation + 2 && System.nanoTime() < deadline) Thread.sleep(5)
        assertEquals("the retry's run has its own generation", generation + 2, currentRun().generation)
        idle()
        return next
    }

    private fun progressModel() = activity.javaClass.getDeclaredMethod("homeModel")
        .apply { isAccessible = true }.invoke(activity) as DiPlayHomeModel

    @Test fun wirelessSetupDoesNotGoBackToFindingThePhoneOrAnnounceARetry() {
        val report = statusReporter()
        val states = listOf(CarPlayStatus.StartingHotspot, CarPlayStatus.AttachingNetwork,
            CarPlayStatus.ConnectingBluetooth, CarPlayStatus.BluetoothReady, CarPlayStatus.RunningWireless,
            CarPlayStatus.WirelessIdentified, CarPlayStatus.WirelessAuthenticated, CarPlayStatus.WaitingForWifiJoin)
        val models = states.map {
            report(it)
            progressModel()
        }
        assertEquals(listOf(0, 0, 0, 1, 1, 1, 1, 1), models.map { it.steps!!.indexOf(DiPlayStep.ACTIVE) })
        assertEquals(1, models.map { it.title }.distinct().size)
        assertEquals(2, models.map { it.status }.distinct().size)
        assertEquals(2, models.map { it.body }.distinct().size)
        set(activity, "currentConnectionStatus", null) // RECORD clears the raw status
        assertEquals(models.last().steps, progressModel().steps)
        mainStreamSetUp(currentRun())
        report(CarPlayStatus.WaitingForWifiJoin)
        assertEquals(2, progressModel().steps!!.indexOf(DiPlayStep.ACTIVE))
        report(CarPlayStatus.Failed("connection lost"))
        assertEquals(2, progressModel().steps!!.indexOf(DiPlayStep.FAIL))
    }

    @Test fun openHotspotRequiresManualActionInsteadOfAutomaticRetries() = withSessions { _, _ ->
        statusReporter()(CarPlayStatus.Failed("connection lost"))
        assertNotNull(get(activity, "pendingReconnect"))
        statusReporter()(CarPlayStatus.Failed("Geely factory hotspot failed: OPEN_REQUIRES_CONFIRMATION"))
        assertNull(get(activity, "pendingReconnect"))
        val model = progressModel()
        assertEquals(DiPlayHomeState.FAILED, model.state)
        assertEquals(com.shilapi.xcertplay.host.R.string.open_connection_setup, model.actions.first().title)
        assertTrue(model.title.contains("确认"))
        assertTrue(model.body.orEmpty().contains("手动确认"))
        val before = generation()
        advance(31_000)
        assertEquals(before, generation())
    }

    @Test fun wiredPromptsRemainActionableAndKeepProtocolDetailsInDiagnostics() {
        set(activity, "wirelessEnabled", false)
        val report = statusReporter()
        report(CarPlayStatus.WaitingForReenumeration)
        assertTrue(progressModel().body.orEmpty().contains("USB 数据线"))
        assertTrue(progressModel().diagnosticsBody.orEmpty().contains("枚举"))
        report(CarPlayStatus.RequestingIphonePermission)
        assertTrue(progressModel().body.orEmpty().contains("允许"))
        report(CarPlayStatus.Pairing)
        assertEquals(DiPlayHomeState.UNLOCK, progressModel().state)
        report(CarPlayStatus.AttachingNetwork)
        assertEquals(1, progressModel().steps!!.indexOf(DiPlayStep.ACTIVE))
    }

    @Test fun heldHomeKeepsItsActionsAndUsesTheSameProgress() = withSessions { _, _ ->
        set(activity, "userHoldingHome", true)
        val report = statusReporter()
        report(CarPlayStatus.BluetoothReady)
        assertEquals("建立无线连接", progressModel().status)
        assertFalse(progressModel().body.orEmpty().contains("iAP2"))
        assertEquals(2, progressModel().actions.size)
        internalRetry()
        report(CarPlayStatus.StartingHotspot)
        assertEquals("第 2 次尝试", progressModel().status)
        assertEquals(2, progressModel().actions.size)
    }

    @Test fun onlyANewAttemptResetsTheProgressAndShowsItsNumber() {
        val report = statusReporter()
        report(CarPlayStatus.BluetoothReady)
        set(activity, "retryingConnection", true)
        assertEquals("正在连接 iPhone", progressModel().title)
        internalRetry()
        report(CarPlayStatus.StartingHotspot)
        repeat(2) {
            val model = progressModel()
            assertEquals("正在重新连接", model.title)
            assertEquals("第 2 次尝试", model.status)
            assertEquals(0, model.steps!!.indexOf(DiPlayStep.ACTIVE))
        }
        mainStreamSetUp(currentRun())
        assertEquals("第 2 次尝试", progressModel().status)
        assertEquals(2, progressModel().steps!!.indexOf(DiPlayStep.ACTIVE))
    }

    @Test fun afterAnInternalRetryThePreviousStreamsPictureDoesNotEndTheNewRecordAndTheNextStreamFillsIt() {
        val firstRun = currentRun()
        assertSame(first, firstRun.attempt)
        val oldRender = mainStreamSetUp(firstRun)
        oldRender()
        idle()
        refresh()
        textureUpdated()
        assertFalse(homeShown)
        assertEquals("positive control: the first connection was shown", Outcome.DISPLAYED, first.endedAs)
        assertNotNull(first.at(Event.MAIN_STREAM_BEGIN))
        assertNotNull(first.at(Event.MAIN_FIRST_FRAME))
        val firstLines = stored(first).size

        val retry = internalRetry()
        assertEquals(Trigger.INTERNAL_RETRY, retry.trigger)

        // The previous stream is still up in the sink: its picture is still what the view takes and shows.
        textureUpdated()
        refresh()
        oldRender()
        idle()
        assertTrue("the previous stream's picture must not end the retry's record", retry.isOpen)
        assertNull(retry.at(Event.TEXTURE_FIRST_UPDATE))
        assertNull(retry.at(Event.REVEALED))
        assertNull(retry.at(Event.MAIN_FIRST_FRAME))

        // The previous stream ends; the retry's own session sets up the next one.
        sink.onScreenStreamActive(110, false)
        idle()
        refresh()
        assertTrue("no current picture: the home is back", homeShown)
        val newRender = mainStreamSetUp(currentRun())
        assertNotNull("the retry's own stream begin is recorded", retry.at(Event.MAIN_STREAM_BEGIN))
        oldRender() // the superseded decoder reports late
        idle()
        refresh()
        textureUpdated()
        assertNull("a superseded decoder's picture is not the retry's first frame", retry.at(Event.MAIN_FIRST_FRAME))
        assertNull(retry.at(Event.TEXTURE_FIRST_UPDATE))
        assertTrue(homeShown)

        newRender()
        assertNotNull("the retry's own first picture is recorded", retry.at(Event.MAIN_FIRST_FRAME))
        idle()
        refresh()
        assertFalse(homeShown)
        assertNotNull(retry.at(Event.REVEALED))
        assertTrue("revealed, but the view has not taken the picture yet", retry.isOpen)
        textureUpdated()
        assertEquals(Outcome.DISPLAYED, retry.endedAs)

        val lines = stored(retry)
        val end = lines.single { it.contains(" summary=end ") }
        assertTrue(end, end.contains(" outcome=displayed ") && end.contains(" trigger=internal_retry ") &&
            end.contains(" parent=${first.id} ") && end.contains(" firstFrameMs=") && end.contains(" textureMs=") &&
            end.contains(" revealMs="))
        for (event in listOf("main_stream_begin", "main_first_frame", "texture_first_update", "revealed")) {
            assertEquals(event, 1, lines.count { it.contains(" event=$event ") })
        }
        assertTrue(lines.single { it.contains(" summary=spans ") }.contains("first_frame+"))
        assertEquals("nothing was added to the ended first record", firstLines, stored(first).size)
        assertEquals("each record's reveal was written with the home already hidden", listOf(false, false), homeShownAtReveal)
    }

    @Test fun aSupersededRunsLateStreamBelongsToNoRecord() {
        val firstRun = currentRun()
        val retry = internalRetry()

        // A session of the superseded run, not yet closed, still sets up a main stream and renders into it.
        val staleRender = mainStreamSetUp(firstRun)
        assertEquals(0, progressModel().steps!!.indexOf(DiPlayStep.ACTIVE))
        assertEquals("第 2 次尝试", progressModel().status)
        staleRender()
        idle()
        refresh()
        textureUpdated()
        assertFalse("the sink does show that picture", homeShown)
        assertTrue(retry.isOpen)
        for (event in listOf(Event.MAIN_STREAM_BEGIN, Event.MAIN_FIRST_FRAME, Event.TEXTURE_FIRST_UPDATE, Event.REVEALED)) {
            assertNull("${event.label} of a superseded run's stream is not the retry's", retry.at(event))
        }
        assertNull("nor the ended first record's", first.at(Event.MAIN_STREAM_BEGIN))
        assertEquals(Outcome.RESTARTED, first.endedAs)

        // The retry's own stream replaces it and is recorded in full.
        val render = mainStreamSetUp(currentRun())
        staleRender()
        assertNull(retry.at(Event.MAIN_FIRST_FRAME))
        render()
        idle()
        refresh()
        textureUpdated()
        assertEquals(Outcome.DISPLAYED, retry.endedAs)
        for (event in listOf(Event.MAIN_STREAM_BEGIN, Event.MAIN_FIRST_FRAME, Event.TEXTURE_FIRST_UPDATE, Event.REVEALED)) {
            assertNotNull(event.label, retry.at(event))
        }
    }
    /**
     * The real onDestroy with the timing writer held (inside another log's rotation): the record queued for
     * this Activity's log is written after the destroy, and the Activity's handle is closed behind it.
     */
    @Test fun destroyingTheHostKeepsTheTimingLinesStillQueuedForItsLog() {
        val hostLog = get(activity, "sessionLog") as SessionLogFile
        val folder = java.nio.file.Files.createTempDirectory("diplay-timing-host").toFile()
        val stuck = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.CountDownLatch(1)
        val blockerFile = File(folder, "diplay.log")
        blockerFile.writeBytes(ByteArray((SessionLogFile.MAX_BYTES + 1).toInt()) { 'x'.code.toByte() })
        val blocker = SessionLogFile(blockerFile) { from, to -> entered.countDown(); stuck.await(20, TimeUnit.SECONDS); from.renameTo(to) }
        try {
            assertTrue(ConnectionTimingLog.awaitIdle(5_000))
            ConnectionTimingLog.attach(blocker)
            ConnectionTimingLog.emit("CONNECTION_TIMING attempt=0 gen=0 event=request tMs=0")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            ConnectionTimingLog.attach(hostLog)

            val attempt = ConnectionTimingLog.timeline.begin(Trigger.USER, "wifi", 9)
            attempt.mark(Event.CONTROLLER_CREATED)
            assertTrue(attempt.end(Outcome.CANCELLED))
            controller.close()
            assertTrue(controller.awaitClosed(2000))
            set(activity, "controller", null)
            set(activity, "sink", null)
            idle()
            val logFile = File(activity.filesDir, "logs/diplay.log")
            lifecycle.pause().stop().destroy()
            idle()
            assertNull(get(activity, "sessionLog"))
            assertTrue("still queued behind the held writer", logFile.readLines().none { it.contains(" attempt=${attempt.id} ") })

            stuck.countDown()
            assertTrue(ConnectionTimingLog.awaitIdle(5_000))
            val lines = logFile.readLines().filter { it.contains(" CONNECTION_TIMING attempt=${attempt.id} ") }
            assertTrue(lines.toString(), lines.size >= 3 && lines.first().contains(" gen=9 event=request ") &&
                lines.any { it.contains(" event=ctl_created ") } && lines.any { it.contains(" summary=end outcome=cancelled ") })
            hostLog.append("12:00:00.000  late line of the destroyed Activity")
            assertFalse("the destroyed Activity's handle was closed behind its lines", logFile.readText().contains("late line"))
        } finally {
            stuck.countDown()
            blocker.close()
            folder.deleteRecursively()
        }
    }

    @Test fun earlyServiceBindingDoesNotAttachAndACloseRejectsLateCallbacks() {
        val type = com.shilapi.xcertplay.network.CarPlayVpnService::class.java
        val service = Robolectric.buildService(type).create()
        val instance = service.get()
        val binder = instance.onBind(Intent())
        val component = ComponentName(app, type)
        shadowOf(app).setComponentNameAndServiceForBindService(component, binder)
        try {
            val bind = controller.javaClass.getDeclaredMethod("bindVpn").apply { isAccessible = true }
            bind.invoke(controller)
            idle()
            assertSame(instance, get(controller, "vpnService"))
            assertNotNull(first.at(Event.SERVICE_BOUND))
            assertFalse(instance.isAttached())
            val callback = get(controller, "serviceConnection") as android.content.ServiceConnection
            controller.close()
            callback.onServiceConnected(component, binder)
            bind.invoke(controller)
            idle()
            assertNull(get(controller, "vpnService"))
            assertFalse(get(controller, "vpnBound") as Boolean)
            assertFalse(instance.isAttached())
        } finally {
            service.destroy()
        }
    }
}
