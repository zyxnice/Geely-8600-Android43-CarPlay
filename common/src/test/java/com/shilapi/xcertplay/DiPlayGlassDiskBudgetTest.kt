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

/**
 * ADR-0019 capacity: the budget holds for the WHOLE cache root (every version directory, leftover temporary
 * files, anything else in it), including the moment a new file is complete but not yet renamed (tmp + target
 * coexist). Measured on the real files by walking the root, never through the cache's own accounting.
 * A write that cannot be made to fit (a delete refused by the platform or by the injected refusal point) is
 * refused; the caller keeps its computed result.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DiPlayGlassDiskBudgetTest {
    private lateinit var root: File
    private var peak = 0L

    @Before fun setUp() { root = Files.createTempDirectory("glass-budget").toFile() }
    @After fun tearDown() { root.deleteRecursively() }

    private val w = 32
    private val h = 32
    private fun key(i: Int) = "1920x590|g|tile|$i|0|$w|$h|8"
    private val entry = 4L + 4 + 2 + key(0).length + 4 + 4 + 4 + 8 + w * h * 4L
    private fun px(seed: Int) = IntArray(w * h) { it * 31 + seed }

    /** Bytes of every regular file under the cache root (all versions, temporary and foreign files). */
    private fun rootBytes(): Long = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    private fun leftoverTmp() = root.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.toList()

    /** Records the root total at the instant each temporary file is complete, before its rename. */
    private open inner class Measuring : DiPlayGlassDiskCache.FileOps() {
        override fun output(file: File): OutputStream = object : FilterOutputStream(super.output(file)) {
            override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len) }
            override fun close() { super.close(); peak = maxOf(peak, rootBytes()) }
        }
    }

    private fun cache(budget: Long, ops: DiPlayGlassDiskCache.FileOps = Measuring(), version: String = "f1-k1-1-1") =
        DiPlayGlassDiskCache(root, { version }, budget, ops)

    @Test fun aLeftoverTemporaryFileCountsAgainstTheBudget() {
        val budget = entry * 2
        File(root, "f1-k1-1-1").mkdirs()
        File(root, "f1-k1-1-1/g1920x590-dead.px.tmp").writeBytes(ByteArray((entry + 1).toInt()))   // a killed write
        val c = cache(budget)
        c.write(1920, 590, key(0), w, h, px(0))
        c.write(1920, 590, key(1), w, h, px(1))
        assertTrue("root ${rootBytes()} <= $budget", rootBytes() <= budget)
        assertTrue("peak $peak <= $budget", peak <= budget)
        assertNotNull("the newest entry fits once the leftover is reclaimed", c.read(1920, 590, key(1), w, h))
    }

    @Test fun anOldVersionThatCannotBeDeletedCountsAndTheWriteIsRefused() {
        val old = cache(entry * 4, version = "f1-k1-1-0")
        assertTrue(old.write(1920, 590, key(0), w, h, px(0)))
        assertTrue(old.write(1920, 590, key(1), w, h, px(1)))
        val oldDir = File(root, "f1-k1-1-0")
        // Directory write flags have different semantics on Windows and Unix. Refuse only this version's
        // deletes at the existing file-operation boundary; all storage and accounting still use real files.
        val ops = object : Measuring() {
            override fun delete(file: File): Boolean =
                if (file == oldDir || file.parentFile == oldDir) false else super.delete(file)
        }
        val budget = entry * 2
        assertEquals("positive premise: the old version fills the budget", budget, rootBytes())
        val c = cache(budget, ops)
        assertFalse("the refused old-version deletes are reported", c.sweep())
        assertTrue("positive premise: the old version really survived the sweep", oldDir.listFiles()!!.isNotEmpty())
        peak = 0L
        assertFalse(c.write(1920, 590, key(1), w, h, px(1)))
        assertFalse(c.write(1920, 590, key(2), w, h, px(2)))
        assertNull(c.read(1920, 590, key(1), w, h))
        assertNull(c.read(1920, 590, key(2), w, h))
        assertEquals("no temporary file was opened while the old version fills the budget", 0L, peak)
        assertTrue("root ${rootBytes()} <= $budget", rootBytes() <= budget)
        assertTrue("peak $peak <= $budget", peak <= budget)
        assertTrue(leftoverTmp().isEmpty())
    }

    @Test fun aTargetAndItsTemporaryFileNeverExceedTheBudgetTogether() {
        val budget = entry + entry / 2      // one entry fits, an entry plus its replacement does not
        val c = cache(budget)
        c.write(1920, 590, key(0), w, h, px(0))
        assertNotNull(c.read(1920, 590, key(0), w, h))
        peak = 0
        c.write(1920, 590, key(0), w, h, px(7))                           // rewrite of an existing target
        assertTrue("positive premise: the rewrite really opened a temporary file", peak > 0)
        assertTrue("peak $peak <= $budget", peak <= budget)
        assertTrue(rootBytes() <= budget)
        assertTrue(leftoverTmp().isEmpty())
    }

    @Test fun aRefusedDeleteRefusesTheWriteInsteadOfOverfilling() {
        val budget = entry * 2
        var refuse = false
        val ops = object : Measuring() {
            override fun delete(file: File): Boolean = if (refuse && file.name.endsWith(".px")) false else super.delete(file)
        }
        val c = cache(budget, ops)
        c.write(1920, 590, key(0), w, h, px(0))
        c.write(1920, 590, key(1), w, h, px(1))
        assertEquals("positive premise: the cache is full", budget, rootBytes())
        refuse = true
        peak = 0
        c.write(1920, 590, key(2), w, h, px(2))
        assertNull("refused, not overfilled", c.read(1920, 590, key(2), w, h))
        assertEquals("no temporary file was even opened", 0L, peak)
        assertTrue(rootBytes() <= budget)
        assertTrue(leftoverTmp().isEmpty())
        assertNotNull("the existing entries are untouched", c.read(1920, 590, key(0), w, h))
    }

    @Test fun aForeignFileInTheRootCounts() {
        val budget = entry * 2
        File(root, "stray.bin").writeBytes(ByteArray(entry.toInt()))
        val c = cache(budget)
        c.write(1920, 590, key(0), w, h, px(0))
        c.write(1920, 590, key(1), w, h, px(1))
        assertTrue("root ${rootBytes()} <= $budget", rootBytes() <= budget)
        assertTrue("peak $peak <= $budget", peak <= budget)
        assertFalse(leftoverTmp().isNotEmpty())
    }
}
