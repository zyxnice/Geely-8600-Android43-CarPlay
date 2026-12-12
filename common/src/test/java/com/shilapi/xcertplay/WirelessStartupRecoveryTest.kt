package com.shilapi.xcertplay

import android.os.Looper
import com.shilapi.xcertplay.airplay.*
import com.shilapi.xcertplay.orchestration.*
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Exercise the real wireless listener on a paused clock, without opening a radio or socket. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class WirelessStartupRecoveryTest {
    private val statuses = mutableListOf<CarPlayStatus>()
    private lateinit var controller: CarPlayController
    private lateinit var callbacks: AirPlaySessionListener
    private lateinit var session: AirPlaySession

    private fun anotherSession() = AirPlaySession(
        Socket(),
        AirPlayConfig(
            deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
            sourceVersion = "1", main = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 720),
        ),
        AirPlayIdentity.generate(), PairingStore(), null, callbacks, object : AirPlayMediaHandler {},
    )

    @Before fun prepare() {
        val config = AirPlayConfig(deviceName = "test", deviceId = "02:00:00:00:00:02",
            btMac = "02:00:00:00:00:01", sourceVersion = "1",
            main = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 720))
        val identity = AirPlayIdentity.generate()
        val listener = object : AirPlaySessionListener {}
        val media = object : AirPlayMediaHandler {}
        controller = CarPlayController(RuntimeEnvironment.getApplication(),
            CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL, transport = CarPlayTransport.WIRELESS,
                useGeelyFactoryHotspot = true, wirelessHotspotMode = WirelessHotspotMode.MANUAL,
                identification = Iap2IdentificationConfig(name = "test", modelIdentifier = "test", manufacturer = "test",
                    serialNumber = "test", firmwareVersion = "1", hardwareVersion = "1", carPlayUsbInterfaceNumber = 3)),
            config, identity, PairingStore(), listener, media, { statuses.add(it) })
        val phase = controller.javaClass.getDeclaredField("phase").apply { isAccessible = true }
        phase.set(controller, requireNotNull(phase.type.enumConstants).single { it.toString() == "WIRELESS" })
        val gen = controller.javaClass.getDeclaredField("wirelessGeneration").apply { isAccessible = true }
        val generation = (gen.get(controller) as AtomicInteger).incrementAndGet()
        callbacks = controller.javaClass.getDeclaredMethod("wirelessSessionListener", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(controller, generation) as AirPlaySessionListener
        session = AirPlaySession(Socket(), config, identity, PairingStore(), null, callbacks, media)
    }

    @After fun cleanup() {
        controller.close()
        assertTrue(controller.awaitClosed(3_000))
    }

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    @Test fun unansweredAirPlayRequestBeforeHandoffGetsOneRecoverableFailure() {
        callbacks.onFirstControlRequest(session)
        advance(59_999)
        assertTrue(statuses.isEmpty())
        advance(2)
        assertTrue(statuses.filterIsInstance<CarPlayStatus.Failed>().single().startupStalled)
        assertTrue(controller.isStartupStalled())
        callbacks.onSessionActive(session)
        assertFalse(controller.isStartupStalled())
        callbacks.onVideoFrameRendered(session)
        advance(120_000)
        assertEquals(1, statuses.filterIsInstance<CarPlayStatus.Failed>().size)
    }

    @Test fun duplicateTrafficCannotExtendTheTimerButGenuineProgressCan() {
        callbacks.onControlSocketAccepted()
        advance(40_000)
        callbacks.onFirstControlRequest(session)
        advance(40_000)
        callbacks.onFirstControlRequest(session)
        assertTrue(statuses.isEmpty())
        advance(20_001)
        assertTrue(controller.isStartupStalled())
    }

    @Test fun closeCancelsPendingDeadlines() {
        callbacks.onControlSocketAccepted()
        controller.close()
        advance(60_001)
        assertTrue(statuses.isEmpty())
        assertFalse(controller.isStartupStalled())
    }

    @Test fun newRecordAfterDisplayedSessionGetsADistinctStartupWindow() {
        callbacks.onSessionActive(session)
        callbacks.onVideoFrameRendered(session)
        callbacks.onSessionEnded(session)
        val next = anotherSession()
        callbacks.onSessionActive(next)
        callbacks.onVideoFrameRendered(session)
        advance(60_001)
        assertTrue(controller.isStartupStalled())
        assertTrue(statuses.filterIsInstance<CarPlayStatus.Failed>().single().startupStalled)
    }

    @Test fun recoveredStartupDoesNotReplayAStaleFailureToANewHost() {
        callbacks.onFirstControlRequest(session)
        advance(60_001)
        assertTrue(controller.isStartupStalled())
        callbacks.onSessionActive(session)
        val replay = mutableListOf<CarPlayStatus>()
        controller.attachUi(object : AirPlaySessionListener {}) { replay.add(it) }
        advance(1)
        assertTrue(replay.isEmpty())
    }

    private fun prepareKeys(owner: AirPlaySession) {
        val verify = owner.javaClass.getDeclaredField("pairVerify").apply { isAccessible = true }.get(owner)
        verify.javaClass.getDeclaredField("sharedSecret").apply { isAccessible = true }.set(verify, ByteArray(32))
    }

    private val stream = mapOf("streamConnectionID" to 42L, "audioType" to "media", "audioFormat" to 0x8000L)

    private fun earlyFrame(replace: Boolean) {
        prepareKeys(session)
        lateinit var firstFrame: (String) -> Unit
        val engine = CarPlayMediaEngine(object : MediaSink {
            override fun setVideoDiagnosticHandler(type: Int, handler: (String) -> Unit) { firstFrame = handler }
        })
        try {
            assertNotNull(engine.onScreen(session, 110, stream))
            callbacks.onFirstControlRequest(session)
            firstFrame("first frame rendered")
            advance(62_001)
            assertFalse(controller.isStartupStalled())
            assertTrue(statuses.isEmpty())
            if (replace) {
                assertNotNull(engine.onScreen(session, 110, stream))
                advance(60_001)
                assertTrue(controller.isStartupStalled())
            }
            callbacks.onSessionActive(session)
            advance(60_001)
            assertEquals(replace, controller.isStartupStalled())
            if (!replace) assertTrue(statuses.isEmpty())
        } finally {
            engine.onSessionClosed(session)
        }
    }

    @Test fun mainBeforeRecordSurvivesTheStartupDeadline() = earlyFrame(replace = false)
    @Test fun replacedMainBeforeRecordStillNeedsItsOwnFrame() = earlyFrame(replace = true)

    private fun earlyTunnel(replace: Boolean) {
        val next = anotherSession()
        fun field(name: String) = controller.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(controller)
        val generation = (field("wirelessGeneration") as AtomicInteger).get()
        val epoch = field("tunnelEpoch") as AtomicInteger
        val ready = field("wirelessTunnelReady") as java.util.concurrent.atomic.AtomicBoolean
        val notify = controller.javaClass.declaredMethods.single { it.name == "receiveTunnelReady" }
            .apply { isAccessible = true }
        try {
            callbacks.onSessionActive(session)
            notify.invoke(controller, generation, epoch.incrementAndGet(), next)
            assertFalse(ready.get())
            if (replace) epoch.incrementAndGet()
            callbacks.onSessionActive(next)
            assertEquals(!replace, ready.get())
        } finally {
            next.close()
        }
    }

    @Test fun tunnelReadyBeforeReplacementRecordIsConsumed() = earlyTunnel(replace = false)
    @Test fun tunnelReplacedBeforeRecordCannotProveReadiness() = earlyTunnel(replace = true)

    @Test fun delayedTunnelAttachmentCannotEvictTheNewOwner() {
        val next = anotherSession()
        val engine = CarPlayMediaEngine(object : MediaSink {})
        val tunnel = mapOf("clientTypeUUID" to "E9459FD0-BCAD-4C45-820F-1E72447EF2F2", "seed" to 42L)
        var attachments = 0
        engine.setIapTunnelHandler {
            attachments++
            true
        }
        try {
            prepareKeys(session)
            prepareKeys(next)
            callbacks.onSessionActive(session)
            assertNotNull(engine.onDataStream(session, tunnel))
            callbacks.onSessionActive(next)
            assertNotNull(engine.onDataStream(next, tunnel))
            engine.onSetupResponseSent(next)
            assertEquals(1, attachments)
            assertNull(engine.onDataStream(session, tunnel))
            engine.onSetupResponseSent(session)
            assertEquals(1, attachments)
            assertSame(next, controller.currentAirPlaySession())
        } finally {
            engine.onSessionClosed(session)
            engine.onSessionClosed(next)
            next.close()
        }
    }

    @Test fun replacedOwnerCannotReclaimRunningStreamsOrRecord() {
        val next = anotherSession()
        val engine = CarPlayMediaEngine(object : MediaSink {})
        try {
            prepareKeys(session)
            prepareKeys(next)
            callbacks.onSessionActive(session)
            assertNotNull(engine.onScreen(next, 110, stream))
            callbacks.onSessionActive(next)
            assertNotNull(engine.onAudio(next, 102, stream))
            assertNull(engine.onScreen(session, 110, stream))
            assertNull(engine.onAudio(session, 102, stream))
            callbacks.onSessionActive(session)
            assertSame(next, controller.currentAirPlaySession())
            assertNotNull(engine.onFeedback(next))
        } finally {
            engine.onSessionClosed(session)
            engine.onSessionClosed(next)
            next.close()
        }
    }

    @Test fun renderedPictureDoesNotRequireOptionalTunnel() {
        callbacks.onSessionActive(session)
        callbacks.onVideoFrameRendered(session)
        advance(120_000)
        assertTrue(statuses.isEmpty())
        assertFalse(controller.isStartupStalled())
    }
}
