// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.CRC32

/**
 * Bounded, app-private, regenerable cache of computed glass pixels (ADR-0019). One file per glass key:
 * a header (magic, format, the full key, width, height, payload length, CRC32 of the payload) and the
 * unpremultiplied ARGB ints exactly as [DiPlayGlassKit.render] returned them, so a hit rebuilt with the same
 * Bitmap.createBitmap call is pixel-identical to a computed result.
 *
 * - [root]/[version]/ holds the files; [version] binds them to the cache format, the glass algorithm and the
 *   installed APK (versionCode + lastUpdateTime, which also covers the environment rasters). Other version
 *   directories and stale temporary files are deleted by [sweep].
 * - Writes go to a temporary file in the same directory and are renamed into place; a failed or partial
 *   write never becomes visible. Before a write the oldest files (least recently used: a hit refreshes the
 *   file time) are evicted until the new file fits [budgetBytes]; a file larger than the budget is not written.
 * - A file whose header, key, size, length or CRC does not match is deleted and reported as a miss.
 *
 * Not thread-confined, but every method does file IO: callers use the glass worker (reads, [hasAny]) and the
 * disk executor (writes, [sweep]) only, never the main thread. Holds no Context, Activity or View.
 */
internal class DiPlayGlassDiskCache(
    private val root: File,
    private val version: () -> String,
    private val budgetBytes: Long = MAX_BYTES,
) {
    private val dir: File by lazy { File(root, version()) }
    @Volatile private var writeFailureLogged = false
    @Volatile private var corruptLogged = false

    /** Number of files rejected as corrupt (diagnostics / tests). */
    @Volatile var corruptCount = 0
        private set

    /** True when at least one glass of an environment of [w]×[h] is cached (the warm path may skip the levels). */
    fun hasAny(w: Int, h: Int): Boolean {
        val prefix = prefix(w, h)
        return dir.list()?.any { it.startsWith(prefix) && it.endsWith(SUFFIX) } == true
    }

    /** The cached pixels of [key] (w×h ARGB), or null on a miss; a corrupt file is deleted. */
    fun read(envW: Int, envH: Int, key: String, w: Int, h: Int): IntArray? {
        val file = fileFor(envW, envH, key)
        if (!file.isFile) return null
        val expected = HEADER_FIXED + utfLength(key) + w.toLong() * h * 4
        val px = try {
            if (file.length() != expected) throw CorruptException("length ${file.length()} != $expected")
            DataInputStream(BufferedInputStream(FileInputStream(file), 64 * 1024)).use { input ->
                if (input.readInt() != MAGIC) throw CorruptException("magic")
                if (input.readInt() != FORMAT) throw CorruptException("format")
                if (input.readUTF() != key) throw CorruptException("key")
                if (input.readInt() != w || input.readInt() != h) throw CorruptException("size")
                val length = input.readInt()
                val crc = input.readLong()
                if (length != w * h * 4) throw CorruptException("payload length")
                val bytes = ByteArray(length)
                input.readFully(bytes)
                if (CRC32().apply { update(bytes) }.value != crc) throw CorruptException("crc")
                IntArray(w * h).also { ByteBuffer.wrap(bytes).asIntBuffer().get(it) }
            }
        } catch (e: Exception) {
            corruptCount++
            if (!corruptLogged) {
                corruptLogged = true
                Log.w(TAG, "glass cache entry rejected (${e.message}); recomputing")
            }
            file.delete()
            return null
        }
        file.setLastModified(System.currentTimeMillis())   // least recently used eviction
        return px
    }

    /** Stores [px] for [key]; never throws (a full disk or IO error only skips the cache). */
    fun write(envW: Int, envH: Int, key: String, w: Int, h: Int, px: IntArray) {
        if (px.size != w * h) return
        val size = HEADER_FIXED + utfLength(key) + w.toLong() * h * 4
        if (size > budgetBytes) return
        val target = fileFor(envW, envH, key)
        var tmp: File? = null
        try {
            if (!dir.isDirectory && !dir.mkdirs()) throw java.io.IOException("cannot create ${dir.name}")
            evictFor(size, target)
            val bytes = ByteArray(w * h * 4)
            ByteBuffer.wrap(bytes).asIntBuffer().put(px)
            val crc = CRC32().apply { update(bytes) }.value
            tmp = File(dir, target.name + TMP)
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 64 * 1024)).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(FORMAT)
                out.writeUTF(key)
                out.writeInt(w)
                out.writeInt(h)
                out.writeInt(bytes.size)
                out.writeLong(crc)
                out.write(bytes)
            }
            if (tmp.length() != size) throw java.io.IOException("short write ${tmp.length()} != $size")
            if (!tmp.renameTo(target)) throw java.io.IOException("rename failed")
            tmp = null
        } catch (e: Exception) {
            if (!writeFailureLogged) {
                writeFailureLogged = true
                Log.w(TAG, "glass cache write skipped (${e.message})")
            }
        } finally {
            tmp?.delete()
        }
    }

    /** Deletes other versions' directories and leftover temporary files of this version. */
    fun sweep() {
        try {
            root.listFiles()?.forEach { if (it.name != dir.name) it.deleteRecursively() }
            dir.listFiles()?.forEach { if (it.name.endsWith(TMP)) it.delete() }
        } catch (e: Exception) {
            Log.w(TAG, "glass cache sweep failed (${e.message})")
        }
    }

    /** Bytes currently used by this version's entries. */
    fun usedBytes(): Long = dir.listFiles()?.filter { it.name.endsWith(SUFFIX) }?.sumOf { it.length() } ?: 0L

    private fun evictFor(incoming: Long, target: File) {
        val entries = dir.listFiles()?.filter { it.name.endsWith(SUFFIX) && it != target }.orEmpty()
            .map { Triple(it, it.length(), it.lastModified()) }
            .sortedBy { it.third }
        var used = entries.sumOf { it.second }
        for ((file, length, _) in entries) {
            if (used + incoming <= budgetBytes) break
            if (file.delete()) used -= length
        }
    }

    private fun fileFor(envW: Int, envH: Int, key: String) = File(dir, prefix(envW, envH) + sha1(key) + SUFFIX)

    private fun prefix(w: Int, h: Int) = "g${w}x$h-"

    private class CorruptException(message: String) : Exception(message)

    companion object {
        private const val TAG = "DiPlayGlass"
        /** Total size of all entries (ADR-0019). */
        const val MAX_BYTES = 32L * 1024 * 1024
        /** Bump when the file layout changes. */
        const val FORMAT = 1
        /** Bump when DiPlayGlassKit's output for the same key can change without an APK update. */
        const val KIT = 1
        private const val MAGIC = 0x44504743   // "DPGC"
        private const val SUFFIX = ".px"
        private const val TMP = ".tmp"
        // magic + format + (UTF length prefix 2) + w + h + payload length + crc
        private const val HEADER_FIXED = 4L + 4 + 2 + 4 + 4 + 4 + 8

        private fun utfLength(key: String): Long {
            var n = 0L
            for (c in key) n += when {
                c.code in 1..0x7f -> 1
                c.code == 0 || c.code <= 0x7ff -> 2
                else -> 3
            }
            return n
        }

        private fun sha1(text: String): String =
            MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }

        fun versionName(format: Int, kit: Int, versionCode: Long, lastUpdateTime: Long) =
            "f$format-k$kit-$versionCode-$lastUpdateTime"
    }
}
