package com.shilapi.xcertplay.hud

import com.shilapi.xcertplay.hud.NavigationTestFrames.maneuver
import com.shilapi.xcertplay.hud.NavigationTestFrames.route
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class GeelyNavigationObservationTest {
    @Test fun `closing the worker with an end still queued saves the processed part once`() {
        val processing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val reports = CopyOnWriteArrayList<GeelyNavigationReport>()
        val observation = GeelyNavigationObservation(onReport = { reports.add(it) }) { message ->
            if (message.startsWith("geely navigation observation channel=") && "routeFrames=1 " in message) {
                processing.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            if ("observation closed" in message) closed.countDown()
        }
        try {
            val token = observation.beginChannel()
            assertTrue(observation.accept(token, route()))
            assertTrue(processing.await(3, TimeUnit.SECONDS))
            assertTrue(observation.accept(token, Iap2Frame(0x5201, NavigationTestFrames.tlv(1, 2))))
            observation.close()
            release.countDown()
            assertTrue(closed.await(3, TimeUnit.SECONDS))
            assertEquals("close", reports.single().reason)
            assertTrue(reports.single().lines.single().contains("frames=1 "))
        } finally {
            release.countDown()
            observation.close()
        }
    }

    @Test fun `disabled field capture cannot enqueue automatic reports`() {
        val closed = CountDownLatch(1)
        val reports = CopyOnWriteArrayList<GeelyNavigationReport>()
        val observation = GeelyNavigationObservation(captureFields = false, onReport = { reports.add(it) }) {
            if ("observation paused" in it) closed.countDown()
        }
        try {
            val token = observation.beginChannel()
            observation.accept(token, route())
            observation.accept(token, Iap2Frame(0x5201, NavigationTestFrames.tlv(1, 0)))
            observation.pause()
            assertTrue(closed.await(3, TimeUnit.SECONDS))
            assertTrue(reports.isEmpty())
        } finally {
            observation.close()
        }
    }

    @Test fun `field collection follows the real worker without changing HUD output`() {
        val logs = CopyOnWriteArrayList<String>()
        val samples = CountDownLatch(1)
        val output = CopyOnWriteArrayList<Map<String, Any>>()
        val observation = GeelyNavigationObservation { line ->
            if (line.startsWith("GEELY_NAV_FIELDS ")) {
                logs += line
                if ("msg=5201" in line && "31/2=60" in line) samples.countDown()
            }
        }
        observation.bindCandidateSink { _, frame -> frame?.let { output += it.candidateFields() } }
        try {
            val old = observation.beginChannel()
            val token = observation.beginChannel()
            val route = route(distance = 250)
            assertFalse(observation.accept(old, route))
            observation.accept(token, maneuver())
            observation.accept(token, Iap2Frame(route.messageId, route.payload +
                NavigationTestFrames.tlv(31, 0, 60)))
            assertTrue("No field summary: $logs", samples.await(4, TimeUnit.SECONDS))
            assertTrue(logs.none { "channel=$old " in it && "msg=" in it })
            assertTrue(output.isNotEmpty())
            assertTrue(output.all { it["SEG_REMAIN_DIS"] == 250 && it["ICON"] == 3 &&
                "LIMITED_SPEED" !in it && "CAMERA_SPEED" !in it })
        } finally {
            observation.close()
        }
    }

    @Test fun `channel replacement rejects queued candidates at the output boundary`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val candidates = CopyOnWriteArrayList<Long>()
        val observation = GeelyNavigationObservation { message ->
            if (message.contains("observe-only channel=1")) {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        observation.bindCandidateSink { channel, frame ->
            if (frame != null) { candidates += channel; delivered.countDown() }
        }
        try {
            val old = observation.beginChannel()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            observation.accept(old, maneuver())
            observation.accept(old, route())
            val current = observation.beginChannel()
            observation.accept(current, maneuver())
            observation.accept(current, route())
            release.countDown()
            assertTrue(delivered.await(3, TimeUnit.SECONDS))
            assertFalse(candidates.contains(old))
            assertTrue(candidates.all { it == current })
        } finally { release.countDown(); observation.close() }
    }

    @Test fun `slow diagnostics cannot block the phone receiver`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val observation = GeelyNavigationObservation { message ->
            if (message.contains("observe-only")) {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            if (message.contains("observation closed")) closed.countDown()
        }
        val caller = Executors.newSingleThreadExecutor()
        try {
            val token = observation.beginChannel()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertTrue(caller.submit<Boolean> { observation.accept(token, maneuver()) }.get(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            observation.close()
            caller.shutdownNow()
        }
        assertTrue(closed.await(3, TimeUnit.SECONDS))
    }

    @Test fun `queue overflow disables observation rather than dropping incremental state and continuing`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val disabled = CountDownLatch(1)
        val logs = CopyOnWriteArrayList<String>()
        val observation = GeelyNavigationObservation { message ->
            logs.add(message)
            if (message.contains("observe-only")) {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            if (message.contains("disabled-queue-or-decoder-failure")) disabled.countDown()
        }
        try {
            val token = observation.beginChannel()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            repeat(150) { observation.accept(token, route()) }
            release.countDown()
            assertTrue(disabled.await(3, TimeUnit.SECONDS))
            val replacement = observation.beginChannel()
            assertTrue(replacement > token)
            assertTrue(observation.accept(replacement, Iap2Frame(0x5001, byteArrayOf())))
            assertTrue(observation.accept(replacement, maneuver()))
            assertFalse(observation.accept(token, route()))
            assertFalse(logs.any { it.contains("status=candidate-only") })
        } finally {
            release.countDown()
            observation.close()
        }
    }

    @Test fun `old queued wireless run cannot replace a newer control channel`() {
        val candidate = CountDownLatch(1)
        val observation = GeelyNavigationObservation { message ->
            if (message.contains("status=candidate-only")) candidate.countDown()
        }
        try {
            val old = observation.beginChannel(connectionGeneration = 1)
            val current = observation.beginChannel(connectionGeneration = 2)
            assertEquals(-1L, observation.beginChannel(connectionGeneration = 1))
            assertFalse(observation.accept(old, route()))
            assertTrue(observation.accept(current, maneuver()))
            assertTrue(observation.accept(current, route()))
            assertTrue(candidate.await(3, TimeUnit.SECONDS))
        } finally { observation.close() }
    }
}
