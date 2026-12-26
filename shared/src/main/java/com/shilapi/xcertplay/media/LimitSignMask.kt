// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay.media

import java.nio.ByteBuffer
import kotlin.math.abs

/** Diagnostic red-ring candidates only. No digit inference and no vehicle output. */
internal class LimitSignMask {
    private val red = BooleanArray(W * H)
    private val queue = IntArray(W * H)
    private val rgb = IntArray(W * H)

    /** Sample the visible area of a planar 4:2:0 picture, respecting row and plane padding. */
    fun fromPlanar(data: ByteBuffer, w: Int, h: Int, stride: Int, rows: Int): List<String> {
        require(w in 320..2048 && h in 180..1088 && stride in w..2048 && rows in h..1088)
        val plane = stride * rows
        require(stride % 2 == 0 && rows % 2 == 0 && data.limit() >= plane * 3 / 2)
        val row = ByteArray(stride * 2)
        try {
            for (y in 0 until H) {
                val sy = (2 * y + 1) * h / (2 * H)
                val uv = plane + (sy / 2) * (stride / 2)
                data.position(sy * stride)
                data.get(row, 0, stride)
                data.position(uv)
                data.get(row, stride, stride / 2)
                data.position(uv + plane / 4)
                data.get(row, stride + stride / 2, stride / 2)
                for (x in 0 until W) {
                    val sx = (2 * x + 1) * w / (2 * W)
                    val luma = 298 * ((row[sx].toInt() and 255) - 16) + 128
                    val u = (row[stride + sx / 2].toInt() and 255) - 128
                    val v = (row[stride + stride / 2 + sx / 2].toInt() and 255) - 128
                    val r = ((luma + 409 * v) shr 8).coerceIn(0, 255)
                    val g = ((luma - 100 * u - 208 * v) shr 8).coerceIn(0, 255)
                    val b = ((luma + 516 * u) shr 8).coerceIn(0, 255)
                    rgb[y * W + x] = (r shl 16) or (g shl 8) or b
                }
            }
            return detect(rgb)
        } finally {
            rgb.fill(0)
            row.fill(0)
        }
    }

    fun detect(pixels: IntArray): List<String> {
        require(pixels.size == W * H)
        val signs = mutableListOf<String>()
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = c ushr 16 and 255
            red[i] = r >= 145 && r - (c ushr 8 and 255) >= 65 && r - (c and 255) >= 55
        }
        // Omit dock and lower status bar. Bound work even for dense red map tiles.
        for (start in W * 2 until W * 208) {
            if (!red[start]) continue
            var left = start % W
            var right = left
            val top = start / W
            var bottom = top
            var head = 0
            var tail = 1
            queue[0] = start
            red[start] = false
            while (head < tail) {
                val p = queue[head++]
                val x = p % W
                val y = p / W
                left = minOf(left, x)
                right = maxOf(right, x)
                bottom = maxOf(bottom, y)
                for (ny in maxOf(0, y - 1)..minOf(H - 1, y + 1)) {
                    for (nx in maxOf(0, x - 1)..minOf(W - 1, x + 1)) {
                        val next = ny * W + nx
                        if (red[next]) {
                            red[next] = false
                            queue[tail++] = next
                        }
                    }
                }
            }
            val d = right - left + 1
            if (left < 40 || d !in 15..65 || abs(bottom - top + 1 - d) > d / 5 ||
                tail !in d * 2..d * d / 2) continue
            val cx = (left + right) / 2
            val cy = (top + bottom) / 2
            // Most red pixels must be on the perimeter. A red countdown has a filled centre.
            var ring = 0
            for (j in 0 until tail) {
                val dx = queue[j] % W - cx
                val dy = queue[j] / W - cy
                if ((dx * dx + dy * dy) * 100 in d * d * 11..d * d * 30) ring++
            }
            if (ring * 5 < tail * 4) continue
            val mask = glyph(pixels, cx, cy, d) ?: continue
            signs.add("$cx,$cy,$d,$mask")
            if (signs.size == 3) break
        }
        return signs
    }

    /** 24 x 16 one-bit interior. Keep only high-contrast marks on a light background. */
    private fun glyph(pixels: IntArray, cx: Int, cy: Int, d: Int): String? {
        var white = 0
        var dark = 0
        var bits = 0
        var leftInk = 0
        var rightInk = 0
        val hex = StringBuilder(96)
        for (y in 0..15) {
            for (x in 0..23) {
                val px = ((cx * 72) + (x * 2 - 23) * d + 36) / 72
                val py = ((cy * 72) + (y * 2 - 15) * d + 36) / 72
                val c = pixels[py * W + px]
                val r = c ushr 16 and 255
                val g = c ushr 8 and 255
                val b = c and 255
                if (minOf(r, g, b) > 175) white++
                bits = bits shl 1
                if (maxOf(r, g, b) < 145) {
                    dark++
                    // The pedestrian symbol has a central head and widely spread legs.
                    if (y in 2..9 && x < 9) leftInk++
                    if (y in 2..9 && x > 14) rightInk++
                    bits++
                }
                if (x % 4 == 3) {
                    hex.append("0123456789abcdef"[bits])
                    bits = 0
                }
            }
        }
        return if (white >= 150 && dark in 38..220 && leftInk >= 8 && rightInk >= 8) hex.toString() else null
    }

    companion object {
        const val W = 640
        const val H = 240
    }
}
