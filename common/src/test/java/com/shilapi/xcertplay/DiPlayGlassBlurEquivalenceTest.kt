// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.CancellationException
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.min
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * buildEnvironment against a verbatim copy of the 166e9b3 arithmetic (the version that widened the whole
 * image into a temporary IntArray before the light blur). Every level must stay byte-identical; only the
 * amount of memory the light blur asks for may change.
 */
class DiPlayGlassBlurEquivalenceTest {
    @After fun tearDown() { DiPlayGlassToken.probe = null }

    @Test fun everyLevelIsByteIdenticalAcrossSizesAndEdges() {
        // 1-pixel rows/columns and sizes below the blur radius exercise every clamp; odd sizes the half grid.
        val sizes = listOf(1 to 1, 1 to 7, 7 to 1, 2 to 2, 3 to 5, 4 to 4, 5 to 3, 13 to 9, 64 to 37, 257 to 101)
        for ((w, h) in sizes) for (seed in 0..2) assertSameLevels(pattern(w, h, seed), w, h, "${w}x$h seed=$seed")
    }

    @Test fun bothShippedEnvironmentsAreByteIdentical() {
        for (height in listOf(590, 720)) {
            val (rgb, w, h) = shipped(height)
            assertSameLevels(rgb, w, h, "diplay_env_1920x$height")
        }
    }

    @Test fun aCancelAtAnyBlurCheckpointStopsAtThatCheckpoint() {
        val w = 40
        val h = 24
        val rgb = pattern(w, h, 1)
        var total = 0
        DiPlayGlassToken.probe = { _, stage -> if (stage == "blur") total++ }
        DiPlayGlassKit.buildEnvironment(rgb, w, h, DiPlayGlassToken())
        assertTrue(total > 0)
        for (cancelAt in listOf(1, 2, h, h + 1, total / 3, total / 2, total - 1, total)) {
            val token = DiPlayGlassToken()
            var seen = 0
            var afterCancel = 0
            DiPlayGlassToken.probe = { _, stage ->
                if (stage == "blur") {
                    if (token.cancelled) afterCancel++
                    if (++seen == cancelAt) token.cancel()
                }
            }
            val result = runCatching { DiPlayGlassKit.buildEnvironment(rgb, w, h, token) }
            assertTrue("cancelAt=$cancelAt", result.exceptionOrNull() is CancellationException)
            assertEquals("cancelAt=$cancelAt stops at the checkpoint that saw the cancel", cancelAt, seen)
            assertEquals(0, afterCancel)
        }
    }

    /** Work amount, not time: the light blur no longer allocates the w*h*3 Int copy (4 bytes each). */
    @Test fun theLightBlurNoLongerAllocatesTheFullSizeFixedPointCopy() {
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        assumeTrue("per-thread allocation counters unavailable", bean != null && bean.isThreadAllocatedMemorySupported)
        val (rgb, w, h) = shipped(590)
        fun allocated(block: () -> Unit): Long {
            val id = Thread.currentThread().id
            val before = bean!!.getThreadAllocatedBytes(id)
            block()
            return bean.getThreadAllocatedBytes(id) - before
        }
        repeat(2) { DiPlayGlassKit.buildEnvironment(rgb, w, h); Baseline.light(rgb, w, h) } // settle JIT/escape analysis
        val current = allocated { DiPlayGlassKit.buildEnvironment(rgb, w, h) }
        val baseline = allocated { Baseline.build(rgb, w, h) }
        val copy = w.toLong() * h * 3 * 4
        println("glass buildEnvironment 1920x590 allocated bytes: baseline=$baseline current=$current saved=${baseline - current} fixedCopy=$copy")
        assertTrue("saved ${baseline - current} of $copy", baseline - current >= copy * 9 / 10)
    }

    private fun assertSameLevels(rgb: ByteArray, w: Int, h: Int, label: String) {
        val env = DiPlayGlassKit.buildEnvironment(rgb.copyOf(), w, h)
        val half = Baseline.downsample(rgb, w, h, 2)
        val (w2, h2) = (w + 1) / 2 to (h + 1) / 2
        assertArrayEquals("$label light", Baseline.light(rgb, w, h), env.light.data)
        assertArrayEquals("$label medium", Baseline.blurFixed(half.copyOf(), w2, h2, 3, 3), env.medium.data)
        assertArrayEquals("$label heavy", Baseline.blurFixed(half, w2, h2, 6, 3), env.heavy.data)
        assertArrayEquals("$label sharp", rgb, env.sharp.data)
    }

    private fun pattern(w: Int, h: Int, seed: Int): ByteArray {
        val random = java.util.Random(seed * 7919L + w * 31L + h)
        return ByteArray(w * h * 3).also { bytes ->
            when (seed) {
                0 -> random.nextBytes(bytes)                                    // noise
                1 -> for (i in bytes.indices) bytes[i] = if ((i / 3 + i / (3 * w)) % 2 == 0) 0 else -1  // 0/255 checker
                else -> for (i in bytes.indices) bytes[i] = ((i * 37) % 256).toByte()                  // ramps
            }
        }
    }

    private fun shipped(height: Int): Triple<ByteArray, Int, Int> {
        val file = listOf("src/main/res/drawable-nodpi", "common/src/main/res/drawable-nodpi")
            .map { File(it, "diplay_env_1920x$height.png") }.first { it.isFile }
        val image = ImageIO.read(file)
        val w = image.width
        val h = image.height
        val rgb = ByteArray(w * h * 3)
        val row = IntArray(w)
        for (y in 0 until h) {
            image.getRGB(0, y, w, 1, row, 0, w)
            for (x in 0 until w) {
                val c = row[x]
                val o = (y * w + x) * 3
                rgb[o] = (c shr 16).toByte(); rgb[o + 1] = (c shr 8).toByte(); rgb[o + 2] = c.toByte()
            }
        }
        return Triple(rgb, w, h)
    }

    /** DiPlayGlassKit.blur / blurFixed / downsample exactly as in 166e9b3, minus the cancellation polls. */
    private object Baseline {
        fun build(rgb: ByteArray, w: Int, h: Int) {
            light(rgb, w, h)
            val half = downsample(rgb, w, h, 2)
            val (w2, h2) = (w + 1) / 2 to (h + 1) / 2
            blurFixed(half.copyOf(), w2, h2, 3, 3)
            blurFixed(half, w2, h2, 6, 3)
        }

        fun light(rgb: ByteArray, w: Int, h: Int): ByteArray {
            val fixed = IntArray(w * h * 3)
            for (y in 0 until h) {
                for (i in y * w * 3 until (y + 1) * w * 3) fixed[i] = (rgb[i].toInt() and 0xff) shl 8
            }
            return blurFixed(fixed, w, h, 2, 2)
        }

        fun blurFixed(fixed: IntArray, w: Int, h: Int, r: Int, passes: Int): ByteArray {
            val out = ByteArray(w * h * 3)
            val a = IntArray(w * h)
            val b = IntArray(w * h)
            val n = 2 * r + 1
            for (c in 0 until 3) {
                for (i in 0 until w * h) a[i] = fixed[i * 3 + c]
                repeat(passes) {
                    for (y in 0 until h) {
                        val row = y * w
                        var acc = 0L
                        for (k in -r..r) acc += a[row + k.coerceIn(0, w - 1)]
                        for (x in 0 until w) {
                            b[row + x] = ((acc + n / 2) / n).toInt()
                            acc += a[row + min(w - 1, x + r + 1)] - a[row + max(0, x - r)]
                        }
                    }
                    for (x in 0 until w) {
                        var acc = 0L
                        for (k in -r..r) acc += b[k.coerceIn(0, h - 1) * w + x]
                        for (y in 0 until h) {
                            a[y * w + x] = ((acc + n / 2) / n).toInt()
                            acc += b[min(h - 1, y + r + 1) * w + x] - b[max(0, y - r) * w + x]
                        }
                    }
                }
                for (i in 0 until w * h) out[i * 3 + c] = ((a[i] + 128) shr 8).coerceIn(0, 255).toByte()
            }
            return out
        }

        fun downsample(rgb: ByteArray, w: Int, h: Int, f: Int): IntArray {
            val w2 = (w + f - 1) / f
            val h2 = (h + f - 1) / f
            val out = IntArray(w2 * h2 * 3)
            for (y in 0 until h2) for (x in 0 until w2) {
                var r = 0
                var g = 0
                var b = 0
                for (j in 0 until f) for (i in 0 until f) {
                    val o = (min(h - 1, y * f + j) * w + min(w - 1, x * f + i)) * 3
                    r += rgb[o].toInt() and 0xff; g += rgb[o + 1].toInt() and 0xff; b += rgb[o + 2].toInt() and 0xff
                }
                val o = (y * w2 + x) * 3
                val n = f * f
                out[o] = (r shl 8) / n; out[o + 1] = (g shl 8) / n; out[o + 2] = (b shl 8) / n
            }
            return out
        }
    }
}
