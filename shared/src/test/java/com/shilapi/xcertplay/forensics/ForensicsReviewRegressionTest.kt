package com.shilapi.xcertplay.forensics

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regressions for the independent S1/S2 review (INDEPENDENT-CODE-REVIEW-S1-S2.md). Ring and watchdog
 * cases force the exact interleavings deterministically; the stress case reproduces the reviewer's
 * original counter-example harness. Isolated-component host tests: not Robolectric/API18/vehicle.
 */
class ForensicsReviewRegressionTest {
    // --- P1: ring slot ownership ------------------------------------------------------------------

    @Test fun lappedWriterCannotOverwriteANewerGeneration() {
        val ring = StageRing(16)
        val paused = CountDownLatch(1)
        val resume = CountDownLatch(1)
        ring.testHook = { point, sequence ->
            if (point == StageRing.HOOK_CLAIMED && sequence == 0L) { paused.countDown(); resume.await(5, TimeUnit.SECONDS) }
        }
        val writerA = Thread { ring.record(-1, 99, ControlStage.PARSE, -1, -1, -1) }.apply { start() }
        assertTrue(paused.await(5, TimeUnit.SECONDS))
        ring.testHook = null
        for (index in 1..16) ring.record(index.toLong(), 1, ControlStage.PARSE, index.toLong(), index.toLong(), index.toLong())
        resume.countDown()
        writerA.join(5_000)

        val events = ring.snapshot().events
        assertEquals((1L..16L).toList(), events.map { it.sequence })
        events.forEach { assertConsistent(it) }
        assertEquals("the lapped writer dropped instead of overwriting", 1L, ring.droppedByContention)
    }

    @Test fun busySlotIsNeverFilledByASecondWriter() {
        val ring = StageRing(16)
        val paused = CountDownLatch(1)
        val resume = CountDownLatch(1)
        ring.testHook = { point, sequence ->
            if (point == StageRing.HOOK_OWNED && sequence == 0L) { paused.countDown(); resume.await(5, TimeUnit.SECONDS) }
        }
        val writerA = Thread { ring.record(0, 7, ControlStage.PARSE, 0, 0, 0) }.apply { start() }
        assertTrue(paused.await(5, TimeUnit.SECONDS))
        ring.testHook = null
        // Sequence 16 maps to the slot A is filling; it must drop, not interleave with A.
        for (index in 1..16) ring.record(index.toLong(), 1, ControlStage.PARSE, index.toLong(), index.toLong(), index.toLong())
        val during = ring.snapshot()
        assertTrue(during.events.none { it.sequence == 16L })
        during.events.forEach { assertConsistent(it) }
        assertEquals(1L, during.droppedByContention)
        resume.countDown()
        writerA.join(5_000)
        ring.snapshot().events.forEach { assertConsistent(it) }
    }

    @Test fun reviewerStressHarnessFindsNoMixedSlot() {
        val ring = StageRing(16)
        val writers = 8
        val start = CountDownLatch(1)
        val done = CountDownLatch(writers)
        val mixed = AtomicBoolean(false)
        repeat(writers) { writer ->
            Thread {
                start.await()
                for (index in 0 until 200_000) {
                    val value = writer * 1_000_000L + index
                    ring.record(value, writer, ControlStage.PARSE, value, value, value)
                }
                done.countDown()
            }.start()
        }
        start.countDown()
        var checked = 0L
        while (done.count > 0) {
            for (event in ring.snapshot().events) {
                checked++
                if (!consistent(event)) mixed.set(true)
            }
        }
        assertTrue(done.await(30, TimeUnit.SECONDS))
        assertFalse("a mixed slot was accepted as a valid event", mixed.get())
        assertTrue(checked > 0)
        assertEquals(writers * 200_000L, ring.written)
    }

    // --- P1: watchdog owner published before start --------------------------------------------------

    @Test fun watchdogSurvivesALoopThatRunsBeforeStartReturns() {
        val loopRanBeforeReturn = AtomicBoolean(false)
        val watchdog = ControlProgressWatchdog(
            probes = { emptyList() },
            sink = {},
            tickMillis = 10L,
            threadFactory = { runnable, name ->
                object : Thread(runnable, name) {
                    override fun start() {
                        super.start()
                        // Let the new thread run its owner check (and several ticks) before start()
                        // returns, the interleaving that made the old code exit immediately.
                        join(300)
                        loopRanBeforeReturn.set(true)
                    }
                }
            },
        )
        watchdog.start()
        try {
            assertTrue(loopRanBeforeReturn.get())
            assertTrue("owner thread must still be running", watchdog.running)
            assertTrue(watchdog.ticks > 0)
        } finally {
            watchdog.stop()
        }
    }

    @Test fun watchdogStopAndRestartStartsANewOwner() {
        val watchdog = ControlProgressWatchdog(probes = { emptyList() }, sink = {}, tickMillis = 5L)
        watchdog.start()
        watchdog.stop()
        watchdog.start()
        try {
            val deadline = System.nanoTime() + 2_000_000_000L
            val before = watchdog.ticks
            while (watchdog.ticks == before && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue(watchdog.running)
            assertTrue(watchdog.ticks > before)
        } finally {
            watchdog.stop()
        }
    }

    // --- P2: installation ownership -------------------------------------------------------------

    @Test fun staleSessionCloseGoesToItsOwnInstallationOnly() {
        val closedA = AtomicInteger()
        val closedB = AtomicInteger()
        val endedB = AtomicInteger()
        val a = ForensicsHub.install(object : ForensicsSink {
            override fun onControlClosed(probe: ControlSessionProbe) { closedA.incrementAndGet() }
        }, StageRing(16))
        val probe = ForensicsHub.openControl(null)!!
        ForensicsHub.uninstall(a)
        val b = ForensicsHub.install(object : ForensicsSink {
            override fun onControlClosed(probe: ControlSessionProbe) { closedB.incrementAndGet() }
            override fun onSessionEnded(probe: ControlSessionProbe?, source: String?, reason: String?) { endedB.incrementAndGet() }
        }, StageRing(16))
        try {
            ForensicsHub.closeControl(probe, CloseReason.LOCAL_CLOSE)
            ForensicsHub.sessionEnded(probe, "CONTROL", "PEER_EOF")
            assertEquals(0, closedB.get())
            assertEquals(0, endedB.get())
            assertEquals(1, closedA.get())
            assertTrue(a.ring.snapshot().events.any { it.stage == ControlStage.CLOSE })
            assertTrue(b.ring.snapshot().events.none { it.stage == ControlStage.CLOSE })
        } finally {
            ForensicsHub.uninstall(b)
        }
    }

    @Test fun staleUninstallCannotClearANewerInstallation() {
        val a = ForensicsHub.install(object : ForensicsSink {}, StageRing(16))
        val b = ForensicsHub.install(object : ForensicsSink {}, StageRing(16))
        try {
            val probe = ForensicsHub.openControl(null)!!
            ForensicsHub.uninstall(a)
            assertSame(b, ForensicsHub.current())
            assertEquals(listOf(probe), ForensicsHub.openProbes())
            assertTrue(a.openProbes().isEmpty())
        } finally {
            ForensicsHub.uninstall(b)
        }
        assertNull(ForensicsHub.current())
    }

    // --- P2: partial-frame age is not reset by trickle -------------------------------------------

    @Test fun trickledEncryptedRequestKeepsItsFirstArrivalAge() {
        var now = 1_000_000_000L
        val probe = ControlSessionProbe(10, StageRing(16), { now }, null)
        probe.opened(-1, -1, -1)
        probe.readReturn(10); probe.decrypted(10, 0); probe.parsed(0, 100, 0); probe.readEnter()
        val first = probe.partialSinceNs
        now += 1_000_000_000L
        probe.readReturn(10); probe.decrypted(10, 0); probe.parsed(0, 110, 0); probe.readEnter()
        now += 1_000_000_000L
        assertEquals(first, probe.partialSinceNs)
        assertEquals(listOf(TriggerKind.PARTIAL_FRAME_WAIT), StallDetector().evaluate(listOf(probe.state()), now).map { it.kind })
    }

    @Test fun cipherTailAgeAndRtspTailAgeAreTrackedSeparately() {
        var now = 100L
        val probe = ControlSessionProbe(11, StageRing(16), { now }, null)
        probe.opened(-1, -1, -1)
        probe.decrypted(0, 5); probe.parsed(0, 0, 5)
        assertEquals(100L, probe.partialSinceNs)
        now = 200L
        probe.decrypted(0, 9); probe.parsed(0, 0, 9)
        assertEquals("same unfinished frame keeps its start", 100L, probe.partialSinceNs)
        now = 300L
        // The frame completes into an unfinished RTSP request; a new frame tail starts now.
        probe.decrypted(40, 3); probe.parsed(0, 40, 3)
        assertEquals(300L, probe.partialSinceNs)
        now = 400L
        probe.decrypted(20, 0); probe.parsed(0, 60, 0)
        assertEquals("RTSP request started at 300 is still incomplete", 300L, probe.partialSinceNs)
        now = 500L
        probe.decrypted(10, 0); probe.parsed(1, 0, 0)
        assertEquals(0L, probe.partialSinceNs)
        assertEquals(0L, probe.partialBytes)
    }

    private fun consistent(event: StageEvent) =
        event.a == event.b && event.b == event.c && event.c == event.timeNs && event.session.toLong() == event.a / 1_000_000L

    private fun assertConsistent(event: StageEvent) {
        assertTrue("mixed slot $event", event.a == event.b && event.b == event.c && event.c == event.timeNs)
    }
}
