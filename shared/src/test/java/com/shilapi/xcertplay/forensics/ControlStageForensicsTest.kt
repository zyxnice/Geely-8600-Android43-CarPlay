package com.shilapi.xcertplay.forensics

import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Drives the real AirPlaySession control loop over loopback TCP. Each stall is produced by a real
 * condition (no bytes, a truncated request, a blocking media handler, a peer that stops reading),
 * and the assertions read what the production probe and watchdog published.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ControlStageForensicsTest {
    private val triggers = CopyOnWriteArrayList<ForensicTrigger>()
    private val closedProbes = CopyOnWriteArrayList<ControlSessionProbe>()
    private val ended = CopyOnWriteArrayList<String>()
    private lateinit var installation: ForensicsHub.Installation
    private val cleanup = ArrayList<AutoCloseable>()
    private val thresholds = DetectorThresholds(
        progressStallNs = 300_000_000L,
        partialFrameNs = 300_000_000L,
        handlerNs = 300_000_000L,
        writeNs = 300_000_000L,
        processNs = 300_000_000L,
        setupStallNs = 300_000_000L,
    )

    @Before fun install() {
        installation = ForensicsHub.install(object : ForensicsSink {
            override fun onControlClosed(probe: ControlSessionProbe) { closedProbes += probe }
            override fun onSessionEnded(probe: ControlSessionProbe?, source: String?, reason: String?) {
                ended += "$source/$reason"
            }
        }, StageRing(1024))
    }

    @After fun uninstall() {
        cleanup.asReversed().forEach { runCatching { it.close() } }
        ForensicsHub.uninstall(installation)
    }

    @Test fun readWaitWithoutDataIsAControlProgressStall() {
        val (phone, _) = connect(object : AirPlayMediaHandler {})
        send(phone, request("RECORD * RTSP/1.0", 1))
        val probe = awaitProbe { it.state().active && it.state().handlersCompleted >= 1 }

        val trigger = awaitTrigger(TriggerKind.CONTROL_PROGRESS_STALL)
        val state = probe.state()
        assertEquals(ControlPhase.READ, state.phase)
        assertEquals(0L, state.partialBytes)
        assertTrue(kinds().none { it == TriggerKind.PARTIAL_FRAME_WAIT || it == TriggerKind.HANDLER_STALL })
        assertEquals(probe.serial, trigger.session)
        val stages = stages(probe)
        assertEquals("last stage must be the open read", ControlStage.READ_ENTER, stages.last())
        assertTrue(stages.contains(ControlStage.HANDLER_EXIT))
    }

    @Test fun truncatedRequestIsAPartialFrameWaitNotAReadStall() {
        val (phone, _) = connect(object : AirPlayMediaHandler {})
        send(phone, request("RECORD * RTSP/1.0", 1))
        awaitProbe { it.state().handlersCompleted >= 1 }
        // Header promises 10 body bytes; only 3 arrive.
        send(phone, "POST /feedback RTSP/1.0\r\nCSeq: 2\r\nContent-Length: 10\r\n\r\nabc".toByteArray())
        val probe = awaitProbe { it.state().partialBytes > 0 }

        awaitTrigger(TriggerKind.PARTIAL_FRAME_WAIT)
        val state = probe.state()
        assertTrue(state.partialBytes > 0)
        assertEquals(1L, state.handlersCompleted)
        assertFalse(kinds().contains(TriggerKind.CONTROL_PROGRESS_STALL))
        assertFalse(kinds().contains(TriggerKind.HANDLER_STALL))
        val parse = ringFor(probe).last { it.stage == ControlStage.PARSE }
        assertEquals("no complete message", 0L, parse.a)
        assertTrue("pending tail recorded", parse.b > 0)
    }

    @Test fun blockingHandlerIsAHandlerStallWithItsRequest() {
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val (phone, _) = connect(object : AirPlayMediaHandler {
            override fun onFeedback(session: AirPlaySession): Map<String, Any?>? {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
                return null
            }
        })
        try {
            send(phone, request("RECORD * RTSP/1.0", 1))
            send(phone, request("POST /feedback RTSP/1.0", 7))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val probe = awaitProbe { it.state().phase == ControlPhase.HANDLER }

            awaitTrigger(TriggerKind.HANDLER_STALL)
            val state = probe.state()
            assertEquals(7L, state.handlerCseq)
            assertEquals(RequestKind.FEEDBACK, state.handlerKind)
            assertFalse(kinds().contains(TriggerKind.CONTROL_PROGRESS_STALL))
            assertEquals(ControlStage.HANDLER_ENTER, stages(probe).last())
        } finally {
            release.countDown()
        }
    }

    @Test fun peerThatStopsReadingIsAWriteStall() {
        val (phone, server) = connect(object : AirPlayMediaHandler {
            // A large but legitimate response body; the peer never reads it.
            override fun onFeedback(session: AirPlaySession): Map<String, Any?> = mapOf("blob" to ByteArray(16 * 1024 * 1024))
        }, smallBuffers = true)
        send(phone, request("RECORD * RTSP/1.0", 1))
        send(phone, request("POST /feedback RTSP/1.0", 2))
        val probe = awaitProbe { it.state().phase == ControlPhase.WRITE || it.state().phase == ControlPhase.FLUSH }

        awaitTrigger(TriggerKind.WRITE_STALL)
        assertTrue(probe.state().phase == ControlPhase.WRITE || probe.state().phase == ControlPhase.FLUSH)
        val stages = stages(probe)
        assertTrue(stages.contains(ControlStage.HANDLER_EXIT))
        assertTrue(stages.last() == ControlStage.WRITE_ENTER || stages.last() == ControlStage.FLUSH_ENTER)
        assertFalse(kinds().contains(TriggerKind.HANDLER_STALL))
        server.close()
    }

    @Test fun peerEofClosesWithReasonAndEndsTheSession() {
        val (phone, _) = connect(object : AirPlayMediaHandler {})
        send(phone, request("RECORD * RTSP/1.0", 1))
        val probe = awaitProbe { it.state().handlersCompleted >= 1 }
        phone.shutdownOutput()

        awaitCondition { closedProbes.contains(probe) }
        val close = ringFor(probe).last { it.stage == ControlStage.CLOSE }
        assertEquals(CloseReason.PEER_EOF.toLong(), close.a)
        assertEquals("EOF is seen right after read returned -1", ControlPhase.PROCESS.toLong(), close.b)
        awaitCondition { ended.isNotEmpty() }
        assertEquals("CONTROL/PEER_EOF", ended.single())
        assertFalse(ForensicsHub.openProbes().contains(probe))
    }

    @Test fun localCloseDuringReadRecordsTheStageTheErrorCameFrom() {
        val (_, server) = connect(object : AirPlayMediaHandler {})
        val probe = awaitProbe { it.state().phase == ControlPhase.READ }
        server.close()

        awaitCondition { closedProbes.contains(probe) }
        val ring = ringFor(probe)
        val loopError = ring.lastOrNull { it.stage == ControlStage.LOOP_ERROR }
        assertNotNull("socket error recorded with its stage", loopError)
        assertEquals("error raised while blocked in read", ControlPhase.READ.toLong(), loopError!!.b)
        val close = ring.last { it.stage == ControlStage.CLOSE }
        assertEquals("locally requested close", CloseReason.LOCAL_CLOSE.toLong(), close.a)
        assertEquals("raw error class kept", ErrorCode.SOCKET_CLOSED.toLong(), close.c)
    }

    @Test fun remoteResetStaysAnIoError() {
        val (phone, _) = connect(object : AirPlayMediaHandler {})
        val probe = awaitProbe { it.state().phase == ControlPhase.READ }
        phone.setSoLinger(true, 0)
        phone.close() // RST

        awaitCondition { closedProbes.contains(probe) }
        val close = ringFor(probe).last { it.stage == ControlStage.CLOSE }
        assertEquals(CloseReason.IO_ERROR.toLong(), close.a)
        assertEquals(ErrorCode.RESET.toLong(), close.c)
    }

    // --- harness -----------------------------------------------------------------------------------

    private fun connect(media: AirPlayMediaHandler, smallBuffers: Boolean = false): Pair<Socket, AirPlaySession> {
        val loopback = InetAddress.getByName("127.0.0.1")
        val listener = ServerSocket(0, 1, loopback).also { cleanup += it }
        val phone = Socket().also { cleanup += it }
        if (smallBuffers) phone.receiveBufferSize = 4096
        phone.connect(listener.localSocketAddress)
        val accepted = listener.accept()
        if (smallBuffers) accepted.sendBufferSize = 4096
        val session = AirPlaySession(
            socket = accepted,
            config = AirPlayConfig(
                deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                sourceVersion = "1.0", main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
            ),
            identity = AirPlayIdentity.generate(),
            pairings = PairingStore(),
            mfi = null,
            listener = object : AirPlaySessionListener {},
            media = media,
        ).also { cleanup += it }
        session.start()
        val watchdog = ControlProgressWatchdog(sink = { triggers += it }, tickMillis = 50L, thresholds = thresholds)
        watchdog.start()
        cleanup += AutoCloseable { watchdog.stop() }
        return phone to session
    }

    private fun request(line: String, cseq: Int): ByteArray = "$line\r\nCSeq: $cseq\r\nContent-Length: 0\r\n\r\n".toByteArray()

    private fun send(phone: Socket, bytes: ByteArray) {
        val output: OutputStream = phone.getOutputStream()
        output.write(bytes)
        output.flush()
    }

    private fun awaitProbe(condition: (ControlSessionProbe) -> Boolean): ControlSessionProbe {
        var found: ControlSessionProbe? = null
        awaitCondition { found = ForensicsHub.openProbes().firstOrNull(condition); found != null }
        return found!!
    }

    private fun awaitTrigger(kind: TriggerKind): ForensicTrigger {
        awaitCondition { triggers.any { it.kind == kind } }
        return triggers.first { it.kind == kind }
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 8_000_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("condition not reached; triggers=${kinds()}")
            Thread.sleep(20)
        }
    }

    private fun kinds(): List<TriggerKind> = triggers.map { it.kind }

    private fun ringFor(probe: ControlSessionProbe): List<StageEvent> =
        installation.ring.snapshot().events.filter { it.session == probe.serial }

    private fun stages(probe: ControlSessionProbe): List<Int> = ringFor(probe).map { it.stage }
}
