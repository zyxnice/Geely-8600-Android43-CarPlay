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
 *   directories, stale temporary files and anything else in [root] are deleted by [sweep].
 * - [budgetBytes] bounds the WHOLE root: every file under it counts (all versions, temporary files), also at
 *   the instant a new temporary file is complete. Stale files are reclaimed first, then entries by least recent
 *   use (a hit refreshes the file time); a write that still does not fit (an entry larger than the budget, or a
 *   delete the platform refuses) is refused. Nothing outside [root] is touched.
 * - Writes go to a temporary file in the same directory and are renamed into place; a failed, partial or
 *   cancelled write never becomes visible and its temporary file is deleted.
 * - A file whose header, key, size, length or CRC does not match is deleted and reported as a miss.
 *
 * Not thread-confined, but every method does file IO: callers use the glass worker (reads, [hasAny]) and the
 * disk executor (writes, [sweep]) only, never the main thread. Holds no Context, Activity or View.
 */
internal class DiPlayGlassDiskCache(
    private val root: File,
    private val version: () -> String,
    private val budgetBytes: Long = MAX_BYTES,
    private val files: FileOps = FileOps(),
) {
    /**
     * The only file mutations of this cache (delete, rename, open a temporary file for writing). Production uses
     * the platform calls; tests inject a refusal or a stalled stream at exactly these points, never a fake cache.
     */
    internal open class FileOps {
        open fun delete(file: File): Boolean = file.delete()
        open fun rename(from: File, to: File): Boolean = from.renameTo(to)
        open fun output(file: File): java.io.OutputStream = FileOutputStream(file)
    }

    private val dir: File by lazy { File(root, version()) }
    @Volatile private var writeFailureLogged = false
    @Volatile private var corruptLogged = false
    @Volatile private var fullLogged = false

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
            files.delete(file)
            return null
        }
        file.setLastModified(System.currentTimeMillis())   // least recently used eviction
        return px
    }

    /**
     * Stores [px] for [key] and returns true when the entry is in place; never throws. Refused (false) when the
     * entry plus everything already under [root] — every version directory, leftover temporary files, anything
     * else — cannot be brought within [budgetBytes] by deleting stale files and least recently used entries,
     * including the moment the complete temporary file exists next to the other files (an entry being
     * replaced still counts until the rename, so it is reclaimed like any other file when both would not fit).
     * A delete the platform refuses is not counted as freed. [cancelled] is polled before every chunk of the CRC
     * and write passes (64 KiB) and once more after the stream is closed (the last write call and the final flush
     * returned), before the rename: a cancelled write deletes its temporary file and returns false. A single
     * blocking OS write call cannot be interrupted; the check runs when it returns. No full-size copy of the
     * payload is made.
     */
    fun write(envW: Int, envH: Int, key: String, w: Int, h: Int, px: IntArray, cancelled: () -> Boolean = { false }): Boolean {
        if (px.size != w * h) return false
        val size = HEADER_FIXED + utfLength(key) + w.toLong() * h * 4
        if (size > budgetBytes) return false
        val target = fileFor(envW, envH, key)
        var tmp: File? = null
        try {
            if (!dir.isDirectory && !dir.mkdirs()) throw java.io.IOException("cannot create ${dir.name}")
            if (!makeRoom(size)) {
                if (!fullLogged) { fullLogged = true; Log.w(TAG, "glass cache full (budget $budgetBytes bytes); write refused") }
                return false
            }
            val chunk = ByteArray(CHUNK_INTS * 4)
            val crc = CRC32()
            forEachChunk(px, chunk, cancelled) { n -> crc.update(chunk, 0, n) }
            tmp = File(dir, target.name + TMP)
            DataOutputStream(BufferedOutputStream(files.output(tmp), 64 * 1024)).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(FORMAT)
                out.writeUTF(key)
                out.writeInt(w)
                out.writeInt(h)
                out.writeInt(w * h * 4)
                out.writeLong(crc.value)
                forEachChunk(px, chunk, cancelled) { n -> out.write(chunk, 0, n) }
            }
            // The last write call and the closing flush cannot be interrupted; a cancel that happened while they ran
            // is observed here, after they returned and before anything is committed (finally deletes the tmp).
            if (cancelled()) return false
            if (tmp.length() != size) throw java.io.IOException("short write ${tmp.length()} != $size")
            if (!files.rename(tmp, target)) throw java.io.IOException("rename failed")
            tmp = null
            return true
        } catch (e: java.util.concurrent.CancellationException) {
            return false
        } catch (e: Exception) {
            if (!writeFailureLogged) {
                writeFailureLogged = true
                Log.w(TAG, "glass cache write skipped (${e.message})")
            }
            return false
        } finally {
            tmp?.let { files.delete(it) }
        }
    }

    /**
     * Deletes other versions' directories, leftover temporary files of this version and anything else in [root];
     * returns false when the platform refused a delete (those bytes keep counting against the budget).
     */
    fun sweep(): Boolean = try {
        var ok = true
        for (f in root.walkBottomUp()) {
            if (f == root || f == dir) continue
            val ours = f.parentFile == dir && f.isFile && f.name.endsWith(SUFFIX)
            if (!ours && !(files.delete(f) && !f.exists())) ok = false
        }
        if (!ok) Log.w(TAG, "glass cache sweep could not delete every stale file; it counts against the budget")
        ok
    } catch (e: Exception) {
        Log.w(TAG, "glass cache sweep failed (${e.message})")
        false
    }

    /** Bytes of every file under the cache root (all versions, temporary and stale files). */
    fun usedBytes(): Long = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** Frees space for [incoming] bytes: stale files first, then entries by least recent use. */
    private fun makeRoom(incoming: Long): Boolean {
        val all = root.walkTopDown().filter { it.isFile }.toList()
        var used = all.sumOf { it.length() }
        if (used + incoming <= budgetBytes) return true
        val (entries, stale) = all.partition { it.parentFile == dir && it.name.endsWith(SUFFIX) }
        for (file in stale + entries.sortedBy { it.lastModified() }) {
            val length = file.length()
            if (files.delete(file) && !file.exists()) used -= length
            if (used + incoming <= budgetBytes) return true
        }
        return false
    }

    private inline fun forEachChunk(px: IntArray, chunk: ByteArray, cancelled: () -> Boolean, sink: (Int) -> Unit) {
        val view = ByteBuffer.wrap(chunk).asIntBuffer()
        var i = 0
        while (i < px.size) {
            if (cancelled()) throw java.util.concurrent.CancellationException("write cancelled")
            val n = minOf(CHUNK_INTS, px.size - i)
            view.clear()
            view.put(px, i, n)
            sink(n * 4)
            i += n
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
        /** Ints per CRC/write chunk (64 KiB) and per cancellation check. */
        private const val CHUNK_INTS = 16 * 1024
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

/**
 * The single owner of pending glass cache writes (ADR-0019): a bounded queue drained by ONE task at a time on
 * the disk executor, so the executor never holds more than one write task of this owner.
 *
 * - Every queued or running write keeps its pixel array alive; their total is bounded by [budgetBytes]
 *   ([heldBytes]). An offer that would exceed it is dropped (the cache is regenerable: that glass is simply
 *   computed again next time); nothing runs on the caller's thread, there is no caller-runs fallback.
 * - Each write carries the token of the epoch that published it. [cancel] removes that epoch's queued writes at
 *   once (their pixels are released immediately); the running one polls the token before every 64 KiB chunk and
 *   deletes its temporary file. A write blocked inside one OS call keeps its (counted) array until that call
 *   returns; it is never reported as released earlier.
 */
internal class DiPlayGlassDiskWriter(
    private val cache: DiPlayGlassDiskCache,
    private val executor: () -> java.util.concurrent.Executor,
    val budgetBytes: Long = MAX_PENDING_BYTES,
) {
    private class Job(val token: DiPlayGlassToken, val envW: Int, val envH: Int, val key: String,
                      val w: Int, val h: Int, val px: IntArray) {
        val bytes = px.size * 4L
    }

    private val lock = Any()
    private val queue = java.util.ArrayDeque<Job>()
    private var running: Job? = null
    private var draining = false
    private var droppedLogged = false

    /** Bytes of pixel arrays held by queued and running writes. */
    var heldBytes = 0L
        get() = synchronized(lock) { field }
        private set

    /** Writes dropped because the held bytes would exceed [budgetBytes] (diagnostics / tests). */
    var dropped = 0
        get() = synchronized(lock) { field }
        private set

    /** Queues a write of a result the main thread has just published for [token]'s epoch; false if dropped. */
    fun offer(token: DiPlayGlassToken, envW: Int, envH: Int, key: String, w: Int, h: Int, px: IntArray): Boolean {
        val job = Job(token, envW, envH, key, w, h, px)
        val start: Boolean
        synchronized(lock) {
            if (token.cancelled) return false
            if (heldBytes + job.bytes > budgetBytes) {
                dropped++
                if (!droppedLogged) {
                    droppedLogged = true
                    Log.i(TAG, "glass cache write dropped: ${heldBytes + job.bytes} bytes would exceed the pending budget $budgetBytes")
                }
                return false
            }
            queue.addLast(job)
            heldBytes += job.bytes
            start = !draining
            if (start) draining = true
        }
        if (start) {
            try {
                executor().execute(::drain)
            } catch (e: java.util.concurrent.RejectedExecutionException) {
                synchronized(lock) { draining = false; queue.clear(); heldBytes = running?.bytes ?: 0L }
                return false
            }
        }
        return true
    }

    /** Drops [token]'s queued writes now; its running write stops at the next chunk. */
    fun cancel(token: DiPlayGlassToken) {
        synchronized(lock) {
            val it = queue.iterator()
            while (it.hasNext()) {
                val job = it.next()
                if (job.token === token) { it.remove(); heldBytes -= job.bytes }
            }
        }
    }

    private fun drain() {
        while (true) {
            val job = synchronized(lock) {
                val next = queue.pollFirst()
                if (next == null) { draining = false; return }
                running = next
                next
            }
            try {
                if (!job.token.cancelled) {
                    cache.write(job.envW, job.envH, job.key, job.w, job.h, job.px) { job.token.cancelled }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "glass cache write failed (${e.message})")
            } finally {
                synchronized(lock) { running = null; heldBytes -= job.bytes }
            }
        }
    }

    companion object {
        private const val TAG = "DiPlayGlass"
        /**
         * Pixel bytes queued or being written at once: one 720 home (five surfaces, 4.25 MB) fits; anything
         * beyond is dropped rather than retained while the disk is slow.
         */
        const val MAX_PENDING_BYTES = 5L * 1024 * 1024
    }
}
