// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Independent review R2 (head f699dea6): a cancel that happens while the LAST OS write call or the closing
 * flush is in progress must be observed when that call returns — the temporary file is deleted and the entry is
 * not committed. The call itself is not interrupted (an OS write cannot be); the check runs after it returns.
 * Real cache and writer classes; the cancel is triggered inside the real underlying stream through FileOps.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DiPlayGlassDiskLastIoCancelTest {
    private lateinit var root: File

    @Before fun setUp() { root = Files.createTempDirectory("glass-last-io").toFile() }
    @After fun tearDown() { root.deleteRecursively() }

    private fun entries() = root.walkTopDown().filter { it.isFile && it.name.endsWith(".px") }.toList()
    private fun tmps() = root.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.toList()

    /**
     * Runs [onLast] inside the underlying stream: when [inClose], during close() (the BufferedOutputStream's
     * final flush reaches the file there); otherwise during the write call that completes the file's [size].
     */
    private inner class CancelAtEnd(private val size: () -> Long, private val inClose: Boolean, private val onLast: () -> Unit) :
        DiPlayGlassDiskCache.FileOps() {
        val fired = AtomicBoolean(false)
        override fun output(file: File): OutputStream = object : FilterOutputStream(super.output(file)) {
            var written = 0L
            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)            // the OS call completes, then the cancel has happened meanwhile
                written += len
                if (!inClose && written == size() && fired.compareAndSet(false, true)) onLast()
            }
            override fun close() {
                super.close()                     // flushes the buffered tail into the file
                if (inClose && fired.compareAndSet(false, true)) onLast()
            }
        }
    }

    private fun entrySize(key: String, w: Int, h: Int) = 4L + 4 + 2 + key.length + 4 + 4 + 4 + 8 + w * h * 4L

    @Test fun aCancelDuringTheCloseFlushOfASmallEntryIsNotCommitted() {
        val cancelled = AtomicBoolean(false)
        val ops = CancelAtEnd({ 0 }, inClose = true) { cancelled.set(true) }
        val c = DiPlayGlassDiskCache(root, { "v" }, DiPlayGlassDiskCache.MAX_BYTES, ops)
        val ok = c.write(1920, 590, "small", 8, 8, IntArray(64) { it }) { cancelled.get() }
        assertTrue("positive premise: the cancel happened inside close/flush", ops.fired.get() && cancelled.get())
        assertFalse("not committed", ok)
        assertTrue(entries().isEmpty())
        assertTrue(tmps().isEmpty())
    }

    @Test fun aCancelDuringTheLastWriteCallOfALargeEntryIsNotCommitted() {
        val w = 512; val h = 512                    // 16 chunks; the last one is written straight through
        val cancelled = AtomicBoolean(false)
        val ops = CancelAtEnd({ entrySize("large", w, h) }, inClose = false) { cancelled.set(true) }
        val c = DiPlayGlassDiskCache(root, { "v" }, DiPlayGlassDiskCache.MAX_BYTES, ops)
        val ok = c.write(1920, 590, "large", w, h, IntArray(w * h) { it }) { cancelled.get() }
        assertTrue("positive premise: the cancel happened in the call that completed the file", ops.fired.get())
        assertFalse("not committed", ok)
        assertTrue(entries().isEmpty())
        assertTrue(tmps().isEmpty())
    }

    @Test fun theWriterReleasesItsBudgetAndTheNextEpochStillWrites() {
        val stalled = ArrayList<Runnable>()
        lateinit var old: DiPlayGlassToken
        val ops = CancelAtEnd({ 0 }, inClose = true) { old.cancel() }     // release lands in the closing flush
        val c = DiPlayGlassDiskCache(root, { "v" }, DiPlayGlassDiskCache.MAX_BYTES, ops)
        val writer = DiPlayGlassDiskWriter(c, { Executor { stalled += it } })
        old = DiPlayGlassToken()
        assertTrue(writer.offer(old, 1920, 590, "small", 8, 8, IntArray(64) { it }))
        stalled.removeAt(0).run()
        assertTrue(ops.fired.get() && old.cancelled)
        assertTrue("the released epoch's entry is not committed", entries().isEmpty())
        assertTrue(tmps().isEmpty())
        assertEquals("its array is released once the call returned", 0L, writer.heldBytes)

        val current = DiPlayGlassToken()                                   // the next epoch (the trigger fired once)
        assertTrue(writer.offer(current, 1920, 590, "small", 8, 8, IntArray(64) { it * 3 }))
        stalled.removeAt(0).run()
        assertNotNull(c.read(1920, 590, "small", 8, 8))
        assertEquals(0L, writer.heldBytes)
        assertNull(c.read(1920, 590, "other", 8, 8))
    }
}
