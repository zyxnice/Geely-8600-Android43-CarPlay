package com.shilapi.xcertplay.forensics

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** FINAL core review P1-2 (business never blocks on the diagnostic consumer) and P2-1 (original fact times). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ForensicsFrontTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun aBusinessCallReturnsWhileTheConsumerIsStuckInsideADrain() {
        val front = ForensicsFront(capacity = 8)
        front.onConnectionEvent("first")
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val consumer = Thread { front.drainTo({ inside.countDown(); release.await(10, TimeUnit.SECONDS) }) }
        consumer.start()
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        val business = Thread { front.onConnectionEvent("while the consumer is stuck") }
        val started = System.nanoTime()
        business.start()
        business.join(2_000)
        val waitedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("business thread state=${business.state}", !business.isAlive)
        assertTrue("returned in $waitedMs ms", waitedMs < 1_000)
        release.countDown()
        consumer.join(5_000)
    }

    @Test fun aFullFrontDropsAndCountsInsteadOfBlocking() {
        val front = ForensicsFront(capacity = 2)
        repeat(5) { front.onConnectionEvent("event $it") }
        assertEquals(2, front.pending)
        assertEquals(3L, front.dropped)
        val seen = ArrayList<String>()
        front.drainTo({ seen += (it as Fact.Connection).message })
        assertEquals(listOf("event 0", "event 1"), seen)
        assertEquals(0L, front.discard() - 3L)
    }

    /** A session end that happened at T but is handed on 5 s later opens its incident at T. */
    @Test fun replayedFactsKeepTheTimeTheyHappened() {
        var producerNow = 100_000_000_000L
        val front = ForensicsFront(monotonic = { producerNow }, wall = { 1_796_400_000_000L + producerNow / 1_000_000 })
        var recorderNow = producerNow
        val store = ForensicsStore(File(temporary.root, "forensics"), ForensicsBudget.of(64L shl 20), FreeSpace { 64L shl 30 }).also { it.initialize() }
        val recorder = IncidentRecorder(
            store = store, emergency = EmergencyLog(store).also { it.initialize() }, blackBox = BlackBox(store, 8 * 1024).also { it.start() },
            installationProvider = { null },
            sampler = ControlTcpSampler(ProcNetReader(temporary.newFolder()), TcpInfoProbe(descriptor = { null })),
            monotonic = { recorderNow }, wall = { 1_796_400_000_000L + recorderNow / 1_000_000 },
            logcat = CommandRunner { _, _ -> CommandResult("OK", ByteArray(0).inputStream()) },
        )
        val happenedAt = producerNow
        front.onSessionEnded(null, "control", "EOF")
        recorderNow += 5_000_000_000L // the consumer hands it on 5 s later
        front.drainTo(recorder::record)
        assertTrue(front.maxReplayDelayMs >= 0)
        recorder.tick()
        assertTrue(recorder.hasOpenIncident)
        recorder.shutdown("test")
        val bundle = store.incidents.listFiles()!!.single { OwnedNames.incident.matches(it.name) }
        val manifest = JSONObject(File(bundle, "manifest.json").readText())
        assertEquals("incident opened at the fact's own time", happenedAt, manifest.getLong("openedMonotonicNs"))
    }
}
