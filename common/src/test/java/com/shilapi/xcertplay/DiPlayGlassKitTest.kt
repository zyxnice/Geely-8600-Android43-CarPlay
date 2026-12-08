// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

/**
 * The Kotlin glass port against Chrome's output of the approved, unmodified glass.js renderGlass
 * (goldens and environment rasters from scripts/appleui-material/generate_material.py). Plain JVM:
 * no Android graphics are involved in DiPlayGlassKit, so this compares the shipped arithmetic itself.
 */
class DiPlayGlassKitTest {
    private val envs = HashMap<Int, DiPlayGlassKit.Environment>()

    private fun env(height: Int): DiPlayGlassKit.Environment = envs.getOrPut(height) {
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
        DiPlayGlassKit.buildEnvironment(rgb, w, h)
    }

    private val goldens = listOf(
        "glass-tile-590-32_104_400_223_32.png",
        "glass-tileOn-590-32_343_400_223_32.png",
        "glass-panel-590-1100_150_300_200_32.png",
        "glass-sidebar-590-32_104_400_462_32.png",
        "glass-control-590-768_18_384_64_32.png",
        "glass-sheet-720-900_200_320_220_34.png",
    )

    @Test fun everyVariantMatchesTheApprovedRendererToWithinOneLevel() {
        val report = StringBuilder()
        for (name in goldens) {
            val parts = name.removeSuffix(".png").split('-')
            val variant = parts[1]
            val height = parts[2].toInt()
            val (x, y, w, h, r) = parts[3].split('_').map { it.toInt() }
            val golden = ImageIO.read(javaClass.getResourceAsStream("/appleui/$name")!!)
            assertEquals(w, golden.width)
            assertEquals(h, golden.height)
            val ours = DiPlayGlassKit.render(env(height), x.toFloat(), y.toFloat(), w, h, r.toFloat(), variant)

            var sum = 0L
            var count = 0
            var worst = 0
            val histogram = IntArray(256)
            var alphaWorst = 0
            for (j in 0 until h) for (i in 0 until w) {
                val g = golden.getRGB(i, j)
                val o = ours[j * w + i]
                val ga = g ushr 24
                val oa = o ushr 24
                alphaWorst = maxOf(alphaWorst, abs(ga - oa))
                // colour of partly covered edge pixels is quantised by the canvas' premultiplied store
                if (ga != 255 || oa != 255) continue
                for (shift in intArrayOf(16, 8, 0)) {
                    val d = abs(((g shr shift) and 255) - ((o shr shift) and 255))
                    sum += d; count++; histogram[d]++
                    if (d > worst) worst = d
                }
            }
            val mean = sum.toDouble() / count
            var acc = 0
            var p999 = 0
            while (p999 < 255 && acc + histogram[p999] < count * .999) { acc += histogram[p999]; p999++ }
            // measured on Mac/JDK25: mean ≤ .083, max 1 level (byte storage of the blurred levels), alpha exact
            report.append("$variant mean=%.3f p99.9=%d max=%d alpha=%d\n".format(mean, p999, worst, alphaWorst))
            assertTrue("$name mean ${"%.3f".format(mean)}", mean <= .2)
            assertTrue("$name p99.9 $p999", p999 <= 1)
            assertTrue("$name max $worst", worst <= 1)
            assertTrue("$name edge alpha $alphaWorst", alphaWorst <= 1)
        }
        println(report)
    }

    @Test fun cornersAreTransparentAndTheInteriorIsOpaque() {
        val out = DiPlayGlassKit.render(env(590), 456f, 104f, 400, 200, 32f, "panel")
        assertEquals(0, out[0] ushr 24)
        assertEquals(0, out[399] ushr 24)
        assertEquals(255, out[100 * 400 + 200] ushr 24)
        assertEquals(255, out[0 * 400 + 200] ushr 24)   // straight top edge, centre column
    }

    @Test fun retainedEnvironmentStaysWithinTheBudget() {
        // full-size sharp+light (3 B/px each) + half-size medium+heavy: ≈ 7.5 B/px ⇒ ≈ 8.5 MB at 1920×590
        val e = env(590)
        assertTrue("${e.retainedBytes}", e.retainedBytes <= 1920L * 590 * 8)
    }
}
