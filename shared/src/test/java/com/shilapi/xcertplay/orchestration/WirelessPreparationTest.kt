package com.shilapi.xcertplay.orchestration

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class WirelessPreparationTest {
    private val worker = Executors.newSingleThreadExecutor()

    @After fun stop() {
        worker.shutdownNow()
        assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS))
    }

    @Test fun deviceLookupOverlapsHotspotButTheResultRequiresBoth() {
        val entered = CountDownLatch(1)
        val ap = CountDownLatch(1)
        val result = prepareWireless(worker, { false }, {
            entered.countDown()
            check(ap.await(3, TimeUnit.SECONDS))
            "selected"
        }) {
            check(entered.await(3, TimeUnit.SECONDS))
            ap.countDown()
            "ready"
        }
        assertEquals("ready" to "selected", result)
    }

    @Test fun failedEarlyReadLeavesTheNormalSelectionPathAvailable() {
        val result = prepareWireless(worker, { false }, { throw SecurityException() }) { 42 }
        assertEquals(42, result.first)
        assertNull(result.second)
    }

    @Test fun aFailedHotspotInterruptsTheSpeculativeRead() {
        val entered = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        assertThrows(IOException::class.java) {
            prepareWireless(worker, { false }, {
                entered.countDown()
                try {
                    Thread.sleep(30_000)
                } finally {
                    stopped.countDown()
                }
            }) {
                check(entered.await(3, TimeUnit.SECONDS))
                throw IOException("hotspot unavailable")
            }
        }
        assertTrue(stopped.await(3, TimeUnit.SECONDS))
    }

    @Test fun cancelledGenerationNeverPublishesAnEarlyResult() {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean()
        assertThrows(IOException::class.java) {
            prepareWireless(worker, cancelled::get, { "old" }) { cancelled.set(true) }
        }
    }

    @Test fun occupiedWorkerCannotHoldUpAReadyHotspot() {
        val release = CountDownLatch(1)
        worker.submit { release.await(3, TimeUnit.SECONDS) }
        try {
            val result = prepareWireless(worker, { false }, { "late read" }) { "ready" }
            assertEquals("ready", result.first)
            assertNull(result.second)
        } finally {
            release.countDown()
        }
    }

    @Test fun noSpeculationIfTheWorkerRefusesAnotherJob() {
        worker.shutdown()
        val result = prepareWireless(worker, { false }, { "never" }) { "ready" }
        assertEquals("ready", result.first)
        assertNull(result.second)
    }
}
