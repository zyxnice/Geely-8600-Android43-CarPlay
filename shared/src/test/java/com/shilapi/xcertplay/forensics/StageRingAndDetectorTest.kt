package com.shilapi.xcertplay.forensics

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StageRingAndDetectorTest {
    @Test fun ringKeepsNewestEventsAndReportsWhatWasOverwritten() {
        val ring = StageRing(16)
        for (index in 0 until 40) ring.record(index.toLong(), 1, ControlStage.READ_RETURN, index.toLong())
        val snapshot = ring.snapshot()
        assertEquals((24L until 40L).toList(), snapshot.events.map { it.a })
        assertEquals(24L, snapshot.droppedBeforeWindow)
        assertEquals(40L, snapshot.writtenTotal)
        assertEquals((30L until 40L).toList(), ring.snapshot(sinceNs = 30L).events.map { it.timeNs })
    }

    @Test fun concurrentWritersNeverProduceMixedSlots() {
        val ring = StageRing(256)
        val writers = 4
        val perWriter = 50_000
        val start = CountDownLatch(1)
        val done = CountDownLatch(writers)
        repeat(writers) { writer ->
            Thread {
                start.await()
                for (index in 0 until perWriter) {
                    // a == b == c encodes (writer, index); any torn copy would break the equality.
                    val value = writer * 1_000_000L + index
                    ring.record(value, writer, ControlStage.PARSE, value, value, value)
                }
                done.countDown()
            }.start()
        }
        start.countDown()
        var checked = 0
        while (done.count > 0) {
            for (event in ring.snapshot().events) {
                assertTrue(event.a == event.b && event.b == event.c && event.c == event.timeNs)
                assertEquals(event.session.toLong(), event.a / 1_000_000L)
                checked++
            }
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertEquals(writers.toLong() * perWriter, ring.written)
        assertTrue(checked > 0)
    }

    @Test fun detectorIsEdgeTriggeredPerSessionAndKind() {
        val detector = StallDetector(DetectorThresholds(handlerNs = 100))
        val inHandler = state(phase = ControlPhase.HANDLER, phaseSince = 1_000)
        assertTrue(detector.evaluate(listOf(inHandler), 1_050).isEmpty())
        assertEquals(listOf(TriggerKind.HANDLER_STALL), detector.evaluate(listOf(inHandler), 1_200).map { it.kind })
        assertTrue("one trigger per episode", detector.evaluate(listOf(inHandler), 5_000).isEmpty())
        val cleared = state(phase = ControlPhase.READ, phaseSince = 5_000, lastHandlerExit = 5_000)
        assertTrue(detector.evaluate(listOf(cleared), 5_010).isEmpty())
        val again = state(phase = ControlPhase.HANDLER, phaseSince = 6_000)
        assertEquals(listOf(TriggerKind.HANDLER_STALL), detector.evaluate(listOf(again), 6_500).map { it.kind })
    }

    @Test fun progressStallRequiresActiveReadWithoutPartialData() {
        val detector = StallDetector(DetectorThresholds(progressStallNs = 100, partialFrameNs = 100))
        val idle = state(phase = ControlPhase.READ, phaseSince = 0, lastHandlerExit = 10, active = true)
        assertEquals(listOf(TriggerKind.CONTROL_PROGRESS_STALL), detector.evaluate(listOf(idle), 200).map { it.kind })
        val partial = state(phase = ControlPhase.READ, phaseSince = 0, lastHandlerExit = 10, active = true,
            partialBytes = 5, partialSince = 20, serial = 2)
        assertEquals(listOf(TriggerKind.PARTIAL_FRAME_WAIT), detector.evaluate(listOf(partial), 200).map { it.kind })
        val closed = state(phase = ControlPhase.READ, lastHandlerExit = 10, active = true, closed = 50, serial = 3)
        assertTrue(detector.evaluate(listOf(closed), 10_000).isEmpty())
    }

    @Test fun reconnectWithoutAcceptAndAcceptWithoutProgressAreDistinct() {
        val detector = StallDetector(DetectorThresholds(noAcceptNs = 100, setupStallNs = 100))
        val waiting = ConnectionView(waitingForJoinSinceNs = 1_000, lastAcceptNs = 0)
        assertEquals(listOf(TriggerKind.RECONNECT_NO_ACCEPT), detector.evaluate(emptyList(), 1_200, waiting).map { it.kind })

        val fresh = StallDetector(DetectorThresholds(noAcceptNs = 100, setupStallNs = 100))
        val acceptedButSilent = state(phase = ControlPhase.READ, opened = 1_050, active = false)
        val kinds = fresh.evaluate(listOf(acceptedButSilent), 1_200, waiting).map { it.kind }
        assertEquals("accepted after the join window opened", listOf(TriggerKind.RECONNECT_SETUP_STALL), kinds)
    }

    private fun state(
        phase: Int,
        phaseSince: Long = 0,
        lastHandlerExit: Long = 0,
        active: Boolean = false,
        partialBytes: Long = 0,
        partialSince: Long = 0,
        closed: Long = 0,
        opened: Long = 1,
        serial: Int = 1,
    ) = ProbeState(
        serial = serial, phase = phase, phaseSinceNs = phaseSince, partialBytes = partialBytes,
        partialSinceNs = partialSince, lastReadReturnNs = 0, totalReadBytes = 0, lastHandlerExitNs = lastHandlerExit,
        handlersCompleted = 0, handlerCseq = -1, handlerKind = RequestKind.OTHER, openedNs = opened, active = active,
        activeSinceNs = if (active) 1 else 0, closedNs = closed, closeReason = 0, eventWriteSinceNs = 0,
        localPort = 7000, remotePort = 50000, nativeTid = -1,
    )
}
