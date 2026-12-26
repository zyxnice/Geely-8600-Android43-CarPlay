// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay.media

import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class LimitSignMaskTest {
    private val detector = LimitSignMask()

    private fun picture(value: String, circle: Color, fill: Color, ink: Color): IntArray {
        val image = BufferedImage(640, 240, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        g.color = circle
        g.fillOval(60, 40, 44, 44)
        g.color = fill
        g.fillOval(64, 44, 36, 36)
        g.color = ink
        g.font = Font("SansSerif", Font.BOLD, if (value.length == 3) 15 else 20)
        g.drawString(value, 82 - g.fontMetrics.stringWidth(value) / 2, 69)
        g.dispose()
        return image.getRGB(0, 0, 640, 240, null, 0, 640)
    }

    @Test fun capturesOnlyTheInteriorOfRedRingCandidates() {
        for (value in listOf("40", "60", "80", "100", "120")) {
            val mask = detector.detect(picture(value, Color.RED, Color.WHITE, Color.BLACK)).single()
            assertEquals(96, mask.substringAfterLast(',').length)
        }
        assertTrue(detector.detect(picture("60", Color.RED, Color.RED, Color.WHITE)).isEmpty())
        assertTrue(detector.detect(picture("60", Color.WHITE, Color.WHITE, Color.BLUE)).isEmpty())
        assertTrue(detector.detect(picture("60", Color.GREEN, Color.GREEN, Color.WHITE)).isEmpty())
    }

    @Test fun planarWithPaddingKeepsTheRedRing() {
        val rgb = picture("80", Color.RED, Color.WHITE, Color.BLACK)
        val plane = 672 * 256
        val data = ByteBuffer.allocate(plane * 3 / 2)
        for (y in 0 until 240) {
            for (x in 0 until 640) {
                val pixel = rgb[y * 640 + x]
                val red = pixel == Color.RED.rgb
                val uv = plane + (y / 2) * 336 + x / 2
                data.put(y * 672 + x, (if (red) 82 else if (pixel == Color.WHITE.rgb) 235 else 16).toByte())
                data.put(uv, (if (red) 90 else 128).toByte())
                data.put(uv + plane / 4, (if (red) 240 else 128).toByte())
            }
        }
        assertEquals(1, detector.fromPlanar(data, 640, 240, 672, 256).size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsTruncatedLayout() {
        detector.fromPlanar(ByteBuffer.allocate(40), 640, 240, 640, 240)
    }
}
