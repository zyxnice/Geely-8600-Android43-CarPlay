// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream

/** Exact, unpremultiplied Kit pixels in shell coordinates. Nothing here contains text or input state. */
internal object DiPlayGlassAssets {
    class Piece(val height: Int, val variant: String, val x: Int, val y: Int, val w: Int, val h: Int) {
        val key = "1920x$height|g|$variant|$x|$y|$w|$h|32"
        // Android's asset merger auto-expands .gz and strips its suffix. Preserve the gzip stream.
        val path = "diplay-glass/${key.replace('|', '_')}.dpg"
    }

    // Keep the list independent of dynamic layout. Changed geometry must miss, never stretch a nearby asset.
    val pieces = listOf(590, 720).flatMap { height ->
        val top = if (height == 590) 18 else 28
        val y = if (height == 590) 104 else 122
        val tile = if (height == 590) 223 else 274
        val body = tile * 2 + 16
        listOf(
            Piece(height, "control", 768, top, 384, 64),
            Piece(height, "control", 1698, top, 190, 64),
            Piece(height, "control", 1666, top, 222, 64),
            Piece(height, "tile", 32, y, 400, tile),
            Piece(height, "tileOn", 32, y, 400, tile),
            Piece(height, "tile", 32, y + tile + 16, 400, tile),
            Piece(height, "tileOn", 32, y + tile + 16, 400, tile),
            Piece(height, "panel", 456, y, 1432, body),
            Piece(height, "sidebar", 32, y, 400, body),
        )
    }.associateBy { it.key }

    fun supports(w: Int, h: Int) = w == 1920 && (h == 590 || h == 720)

    /** Check the full key and gzip trailer before publishing. Bound scratch space and cancellation latency. */
    fun read(piece: Piece, source: InputStream, token: DiPlayGlassToken): IntArray {
        DataInputStream(GZIPInputStream(source, 16 * 1024)).use { input ->
            require(input.readUTF() == piece.key)
            val pixels = IntArray(piece.w * piece.h)
            val chunk = ByteArray(minOf(pixels.size * 4, 64 * 1024))
            val ints = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            var offset = 0
            while (offset < pixels.size) {
                token.check("asset")
                val n = minOf(pixels.size - offset, chunk.size / 4)
                input.readFully(chunk, 0, n * 4)
                ints.rewind()
                ints.get(pixels, offset, n)
                offset += n
            }
            require(input.read() == -1)
            return pixels
        }
    }
}
