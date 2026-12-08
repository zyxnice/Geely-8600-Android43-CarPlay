// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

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
import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The bounded write owner (P1 of the independent review of 4c510eb5) on the real cache class: held pixel bytes
 * (queued + running) never exceed its budget, the disk executor holds at most one task of it, a cancelled epoch's
 * queued writes are released at once, a write stalled inside one OS call is honestly still counted until that
 * call returns and then stops without leaving a file, a slow disk still completes the current epoch's writes,
 * and a rejecting executor neither runs the write on the caller nor keeps the pixels.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DiPlayGlassDiskWriterTest {
    private lateinit var root: File
    private val pool = Executors.newSingleThreadExecutor()

    @Before fun setUp() { root = Files.createTempDirectory("glass-writer").toFile() }
    @After fun tearDown() { pool.shutdownNow(); root.deleteRecursively() }

    private val side = 512                       // 512×512 ARGB = exactly 1 MiB of pixels per write
    private val mib = 1024L * 1024
    private fun px(seed: Int) = IntArray(side * side) { it xor seed }
    private fun entries() = root.walkTopDown().filter { it.isFile && it.name.endsWith(".px") }.toList()
    private fun tmps() = root.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.toList()
    private fun cache(ops: DiPlayGlassDiskCache.FileOps = DiPlayGlassDiskCache.FileOps()) =
        DiPlayGlassDiskCache(root, { "v" }, DiPlayGlassDiskCache.MAX_BYTES, ops)

    @Test fun aSaturatedQueueDropsInsteadOfRetainingAndHoldsOneExecutorTask() {
        val stalled = ArrayList<Runnable>()
        val writer = DiPlayGlassDiskWriter(cache(), { Executor { stalled += it } })
        assertEquals(5 * mib, writer.budgetBytes)
        val token = DiPlayGlassToken()
        val accepted = (0 until 8).count { writer.offer(token, 1920, 590, "k$it", side, side, px(it)) }
        assertEquals("only what fits the pending budget is retained", 5, accepted)
        assertEquals(3, writer.dropped)
        assertEquals(5 * mib, writer.heldBytes)
        assertEquals("one drain task on the executor, however many writes", 1, stalled.size)
        stalled.removeAt(0).run()
        assertEquals(5, entries().size)
        assertEquals(0L, writer.heldBytes)
        assertTrue("the next offer schedules a new drain", writer.offer(token, 1920, 590, "k9", side, side, px(9)))
        assertEquals(1, stalled.size)
    }

    @Test fun cancellingAnEpochReleasesItsQueuedPixelsAtOnce() {
        val stalled = ArrayList<Runnable>()
        val c = cache()
        val writer = DiPlayGlassDiskWriter(c, { Executor { stalled += it } })
        val old = DiPlayGlassToken()
        val current = DiPlayGlassToken()
        repeat(3) { writer.offer(old, 1920, 590, "old$it", side, side, px(it)) }
        writer.offer(current, 1920, 720, "new", side, side, px(7))
        assertEquals(4 * mib, writer.heldBytes)
        old.cancel(); writer.cancel(old)
        assertEquals("the released epoch's arrays are no longer held", 1 * mib, writer.heldBytes)
        assertFalse("a cancelled epoch cannot queue more", writer.offer(old, 1920, 590, "late", side, side, px(8)))
        stalled.single().run()
        assertEquals("the current epoch only", 1, entries().size)
        assertNotNull(c.read(1920, 720, "new", side, side))
        assertEquals(0L, writer.heldBytes)
    }

    @Test fun aWriteStalledInsideOneOsCallStaysCountedThenStopsWithoutAFile() {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val ops = object : DiPlayGlassDiskCache.FileOps() {
            override fun output(file: File): OutputStream = object : FilterOutputStream(super.output(file)) {
                var first = true
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (first) { first = false; entered.countDown(); unblock.await(20, TimeUnit.SECONDS) }   // a stalled disk
                    out.write(b, off, len)
                }
            }
        }
        val writer = DiPlayGlassDiskWriter(cache(ops), { pool })
        val token = DiPlayGlassToken()
        writer.offer(token, 1920, 590, "running", side, side, px(1))
        writer.offer(token, 1920, 590, "queued", side, side, px(2))
        assertTrue("positive premise: the first write is inside the blocked OS call", entered.await(20, TimeUnit.SECONDS))
        token.cancel(); writer.cancel(token)                               // release while the disk is stalled
        assertEquals("the queued array is released at once; the running one is honestly still held",
            1 * mib, writer.heldBytes)
        unblock.countDown()
        pool.submit {}.get(20, TimeUnit.SECONDS)
        assertEquals("it stopped at the next chunk: no entry", 0, entries().size)
        assertTrue("and no temporary file", tmps().isEmpty())
        assertEquals(0L, writer.heldBytes)
    }

    @Test fun aSlowDiskStillCompletesTheCurrentEpochsWrites() {
        val ops = object : DiPlayGlassDiskCache.FileOps() {
            override fun output(file: File): OutputStream = object : FilterOutputStream(super.output(file)) {
                override fun write(b: ByteArray, off: Int, len: Int) { Thread.sleep(1); out.write(b, off, len) }
            }
        }
        val c = cache(ops)
        val writer = DiPlayGlassDiskWriter(c, { pool })
        val token = DiPlayGlassToken()
        repeat(3) { assertTrue(writer.offer(token, 1920, 590, "k$it", side, side, px(it))) }
        pool.submit {}.get(60, TimeUnit.SECONDS)
        assertEquals(3, entries().size)
        assertNotNull(c.read(1920, 590, "k2", side, side))
        assertEquals(0L, writer.heldBytes)
    }

    @Test fun aRejectingExecutorKeepsNothingAndNeverRunsOnTheCaller() {
        pool.shutdown()
        val caller = Thread.currentThread()
        var ranOnCaller = false
        val ops = object : DiPlayGlassDiskCache.FileOps() {
            override fun output(file: File): OutputStream { ranOnCaller = Thread.currentThread() === caller; return super.output(file) }
        }
        val writer = DiPlayGlassDiskWriter(cache(ops), { pool })
        assertFalse(writer.offer(DiPlayGlassToken(), 1920, 590, "k", side, side, px(1)))
        assertEquals(0L, writer.heldBytes)
        assertFalse(ranOnCaller)
        assertTrue(entries().isEmpty())
    }
}
