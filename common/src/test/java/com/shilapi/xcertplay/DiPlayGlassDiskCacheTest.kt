// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/** File format, validation, atomic writes, the size budget and the version sweep of the glass disk cache. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DiPlayGlassDiskCacheTest {
    private lateinit var root: File

    @Before fun setUp() { root = Files.createTempDirectory("glass-cache").toFile() }
    @After fun tearDown() { root.deleteRecursively() }

    private fun cache(budget: Long = DiPlayGlassDiskCache.MAX_BYTES, version: String = "f1-k1-1-1") =
        DiPlayGlassDiskCache(root, { version }, budget)

    private fun px(w: Int, h: Int, seed: Int) = IntArray(w * h) { (it * 2654435761L.toInt()) xor seed }
    private fun entries(version: String = "f1-k1-1-1") = File(root, version).listFiles().orEmpty().filter { it.name.endsWith(".px") }
    private fun entrySize(key: String, w: Int, h: Int) = 4L + 4 + 2 + key.length + 4 + 4 + 4 + 8 + w * h * 4L

    @Test fun aWrittenEntryReadsBackIdenticallyAndOnlyForItsSize() {
        val c = cache()
        val data = px(40, 30, 7)
        assertFalse(c.hasAny(1920, 590))
        c.write(1920, 590, "1920x590|g|panel|1|2|40|30|8", 40, 30, data)
        assertTrue(c.hasAny(1920, 590))
        assertFalse("another environment size is not warm", c.hasAny(1920, 720))
        assertArrayEquals(data, c.read(1920, 590, "1920x590|g|panel|1|2|40|30|8", 40, 30))
        assertNull("other key", c.read(1920, 590, "1920x590|g|panel|1|2|40|30|9", 40, 30))
        assertEquals(0, c.corruptCount)
    }

    @Test fun aCorruptTruncatedOrForeignEntryIsDeletedAndMissed() {
        val c = cache()
        val key = "1920x590|g|tile|0|0|20|10|4"
        c.write(1920, 590, key, 20, 10, px(20, 10, 1))
        val file = entries().single()
        RandomAccessFile(file, "rw").use { it.seek(it.length() - 5); it.write(it.read() xor 0x5a) }   // payload bit flip
        assertNull("CRC mismatch", c.read(1920, 590, key, 20, 10))
        assertFalse("deleted", file.exists())

        c.write(1920, 590, key, 20, 10, px(20, 10, 1))
        RandomAccessFile(entries().single(), "rw").use { it.setLength(it.length() - 3) }   // truncated
        assertNull(c.read(1920, 590, key, 20, 10))
        assertTrue(entries().isEmpty())

        // a valid file of another key copied under this key's name (hash collision model): the stored key differs
        val other = "1920x590|g|tile|0|0|20|10|5"
        c.write(1920, 590, other, 20, 10, px(20, 10, 2))
        val otherFile = entries().single()
        c.write(1920, 590, key, 20, 10, px(20, 10, 1))
        val keyFile = entries().single { it != otherFile }
        otherFile.copyTo(keyFile, overwrite = true)
        assertNull("stored key is checked, not only the file name", c.read(1920, 590, key, 20, 10))
        assertFalse(keyFile.exists())
        assertEquals(3, c.corruptCount)
    }

    @Test fun theBudgetEvictsLeastRecentlyUsedAndRefusesAnOversizedEntry() {
        val w = 32; val h = 32
        val one = entrySize("k0000", w, h)
        val c = cache(budget = one * 3)
        for (i in 0 until 3) c.write(1920, 590, "k000$i", w, h, px(w, h, i))
        assertEquals(3, entries().size)
        // explicit times: k0000 oldest, then k0002, k0001 most recent
        val files = (0 until 3).associateWith { i -> entries().single { f -> f.name.contains(sha("k000$i")) } }
        files[0]!!.setLastModified(1_000_000L); files[2]!!.setLastModified(2_000_000L); files[1]!!.setLastModified(3_000_000L)
        c.write(1920, 590, "k0003", w, h, px(w, h, 3))
        assertNull("least recently used is evicted", c.read(1920, 590, "k0000", w, h))
        assertTrue(c.read(1920, 590, "k0001", w, h) != null && c.read(1920, 590, "k0002", w, h) != null)
        assertTrue(c.read(1920, 590, "k0003", w, h) != null)
        assertTrue("within the budget", c.usedBytes() <= one * 3)

        c.write(1920, 590, "huge", 64, 64, px(64, 64, 9))
        assertNull("an entry larger than the whole budget is not written", c.read(1920, 590, "huge", 64, 64))
        assertTrue(c.usedBytes() <= one * 3)
    }

    @Test fun theDefaultBudgetIs32MiB() = assertEquals(32L * 1024 * 1024, DiPlayGlassDiskCache.MAX_BYTES)

    @Test fun aFailedWriteLeavesNothingAndDoesNotThrow() {
        val blocked = File(root, "f1-k1-1-1").apply { writeText("not a directory") }
        val c = cache()
        c.write(1920, 590, "k", 8, 8, px(8, 8, 1))
        assertNull(c.read(1920, 590, "k", 8, 8))
        assertTrue(blocked.isFile)
        assertFalse(c.hasAny(1920, 590))
    }

    @Test fun theSweepRemovesOtherVersionsAndLeftoverTemporaryFiles() {
        val old = cache(version = "f1-k1-1-0")
        old.write(1920, 590, "k", 8, 8, px(8, 8, 1))
        val c = cache()
        c.write(1920, 590, "k", 8, 8, px(8, 8, 1))
        val tmp = File(root, "f1-k1-1-1/g1920x590-dead.px.tmp").apply { writeText("partial") }
        assertTrue("a temporary file is never an entry", entries().none { it == tmp })
        c.sweep()
        assertFalse(File(root, "f1-k1-1-0").exists())
        assertFalse(tmp.exists())
        assertTrue(c.read(1920, 590, "k", 8, 8) != null)
    }

    private fun sha(text: String) = java.security.MessageDigest.getInstance("SHA-1").digest(text.toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
