// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream
import javax.imageio.ImageIO

/** Rebuild into build/ only. A changed Kit or raster requires explicitly reviewing and updating the assets. */
class DiPlayGlassAssetsTest {
    private val module = listOf(File("."), File("common")).first { File(it, "src/main/res/drawable-nodpi").isDirectory }

    private fun environment(height: Int): DiPlayGlassKit.Environment {
        val image = ImageIO.read(File(module, "src/main/res/drawable-nodpi/diplay_env_1920x$height.png"))
        assertEquals(1920, image.width)
        assertEquals(height, image.height)
        val rgb = ByteArray(1920 * height * 3)
        val row = IntArray(1920)
        var offset = 0
        for (y in 0 until height) {
            image.getRGB(0, y, 1920, 1, row, 0, 1920)
            for (argb in row) {
                rgb[offset++] = (argb shr 16).toByte()
                rgb[offset++] = (argb shr 8).toByte()
                rgb[offset++] = argb.toByte()
            }
        }
        return DiPlayGlassKit.buildEnvironment(rgb, 1920, height)
    }

    @Test fun packagedPixelsEqualCurrentKit() {
        val shipped = File(module, "src/main/assets")
        val generated = File(module, "build/outputs/glass")
        val pieces = DiPlayGlassAssets.pieces.values
        assertEquals(18, pieces.size)
        for ((height, group) in pieces.groupBy { it.height }) {
            val env = environment(height)
            for (piece in group) {
                val px = DiPlayGlassKit.render(env, piece.x.toFloat(), piece.y.toFloat(),
                    piece.w, piece.h, 32f, piece.variant)
                val file = File(generated, piece.path)
                file.parentFile.mkdirs()
                DataOutputStream(GZIPOutputStream(file.outputStream())).use {
                    it.writeUTF(piece.key)
                    val raw = ByteArray(px.size * 4)
                    ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(px)
                    it.write(raw)
                }
                file.inputStream().use {
                    assertArrayEquals(piece.key, px, DiPlayGlassAssets.read(piece, it, DiPlayGlassToken.NONE))
                }
            }
        }
        assertEquals(pieces.map { File(it.path).name }.toSet(), File(shipped, "diplay-glass").list()?.toSet())
        for (piece in pieces) {
            fun pixels(root: File) = File(root, piece.path).inputStream().use {
                DiPlayGlassAssets.read(piece, it, DiPlayGlassToken.NONE)
            }
            assertArrayEquals(piece.key, pixels(generated), pixels(shipped))
        }
    }

    @Test fun rejectsWrongKeyTruncationAndBadChecksum() {
        val pieces = DiPlayGlassAssets.pieces.values.toList()
        val bytes = File(module, "src/main/assets/${pieces.first().path}").readBytes()
        fun rejected(data: ByteArray, piece: DiPlayGlassAssets.Piece) {
            assertTrue(runCatching { DiPlayGlassAssets.read(piece, data.inputStream(), DiPlayGlassToken.NONE) }.isFailure)
        }
        rejected(bytes, pieces[1])
        rejected(bytes.copyOf(bytes.size / 2), pieces.first())
        bytes[bytes.size - 8] = (bytes[bytes.size - 8].toInt() xor 1).toByte()
        rejected(bytes, pieces.first())
    }
}
