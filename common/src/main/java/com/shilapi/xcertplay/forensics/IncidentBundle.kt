package com.shilapi.xcertplay.forensics

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * One in-progress incident directory (`incidents/.tmp-incident-<epochMs>-<n>`), written only by the
 * forensics worker thread. All bytes go through one [Reservation]; [commit] writes `manifest.json`
 * (size + SHA-256 per file, plus every truncation/failure) last and then renames the directory to
 * `incident-<epochMs>-<n>` in one rename(2), so a reader sees either a complete bundle or none.
 *
 * Raw copies (logs, /proc tables, helper output, pcap) are byte-for-byte; nothing is filtered or
 * rewritten. A copy that does not fit the reservation is cut at the boundary and recorded as
 * `TRUNCATED_QUOTA` with the original size, so the manifest always tells what is missing.
 */
class IncidentBundle internal constructor(
    private val store: ForensicsStore,
    val name: String,
    val directory: File,
    private val reservation: Reservation,
) {
    private val files = JSONArray()
    private val problems = JSONArray()
    @Volatile var committed = false; private set

    /** Held back from content so the manifest (and PRIORITY) always fit; only [commit] may use it. */
    private val manifestAllowance = minOf(MANIFEST_ALLOWANCE_BYTES, reservation.reservedBytes / 4)

    /** Bytes still available for content (excludes the manifest allowance). */
    val remainingBytes: Long get() = (reservation.remainingBytes - manifestAllowance).coerceAtLeast(0)
    val usedBytes: Long get() = reservation.usedBytes

    fun writeText(relative: String, text: String) = writeBytes(relative, text.toByteArray(Charsets.UTF_8))

    fun writeBytes(relative: String, bytes: ByteArray) {
        val target = target(relative) ?: return
        var written = 0L
        var status = "OK"
        try {
            reservation.outputStream(target).use { output ->
                // Room is measured after the open, which already charged this file's block.
                val room = remainingBytes
                val count = if (bytes.size > room) room.toInt() else bytes.size
                if (count < bytes.size) status = "TRUNCATED_QUOTA"
                output.write(bytes, 0, count)
                written = count.toLong()
            }
        } catch (error: QuotaExceededException) {
            status = "TRUNCATED_QUOTA"
        } catch (error: IOException) {
            status = "WRITE_ERROR:${error.javaClass.simpleName}"
        }
        record(relative, target, status, bytes.size.toLong(), written)
    }

    /** Raw copy of [source] (never modified); cut at the reservation boundary if needed. */
    fun copyRaw(relative: String, source: File) {
        if (!source.exists()) {
            note(relative, "MISSING", "source_absent")
            return
        }
        if (!source.canRead()) {
            note(relative, "DENIED", "source_unreadable")
            return
        }
        val target = target(relative) ?: return
        val originalSize = source.length()
        val result = runCatching { source.inputStream().use { copy(it, target) } }
        val (written, status) = result.getOrElse { 0L to "READ_ERROR:${it.javaClass.simpleName}" }
        record(relative, target, status, originalSize, written)
    }

    /** Raw copy from a stream with an explicit status from the producer (e.g. command output). */
    fun copyStream(relative: String, input: InputStream, producerStatus: String = "OK") {
        val target = target(relative) ?: return
        val (written, status) = runCatching { copy(input, target) }.getOrElse { 0L to "READ_ERROR:${it.javaClass.simpleName}" }
        record(relative, target, if (status == "OK") producerStatus else status, -1L, written)
    }

    /**
     * Prepares [relative] for a writer outside this process (the root helper). The directory is
     * created under the reservation and [maxBytes] plus [maxFiles] blocks are claimed up front, so
     * the external writer, which must honour [maxBytes]/[maxFiles], can never exceed the bundle's
     * reservation. Returns null (and records why) if the claim does not fit.
     */
    fun prepareExternalDirectory(relative: String, maxBytes: Long, maxFiles: Int): File? {
        val directory = target("$relative/.keep")?.parentFile ?: return null
        val claim = maxBytes + maxFiles * store.blockBytes
        if (claim > remainingBytes || !reservation.claim(claim)) {
            note(relative, "TRUNCATED_QUOTA", "external_claim=$claim remaining=$remainingBytes")
            return null
        }
        return directory
    }

    fun note(relative: String, status: String, detail: String) {
        problems.put(JSONObject().put("file", relative).put("status", status).put("detail", detail))
    }

    /**
     * Writes the manifest last, then publishes the bundle atomically. If even the manifest cannot be
     * stored the directory is still renamed and the failure is visible as a missing manifest.
     */
    fun commit(metadata: JSONObject, priority: Int): File? {
        if (committed) return null
        val priorityFile = File(directory, "PRIORITY")
        runCatching { reservation.outputStream(priorityFile).use { it.write("$priority\n".toByteArray()) } }
        val manifest = JSONObject(metadata.toString())
            .put("bundle", name)
            .put("files", files)
            .put("problems", problems)
            .put("reservedBytes", reservation.reservedBytes)
            .put("usedBytes", reservation.usedBytes)
        val manifestFile = File(directory, "manifest.json")
        try {
            reservation.outputStream(manifestFile).use { it.write(manifest.toString(2).toByteArray(Charsets.UTF_8)) }
        } catch (error: IOException) {
            problems.put(JSONObject().put("file", "manifest.json").put("status", "WRITE_ERROR").put("detail", error.javaClass.simpleName))
        }
        val published = File(store.incidents, name)
        val renamed = directory.renameTo(published)
        reservation.release()
        committed = true
        return if (renamed) published else null
    }

    /** Abandons the bundle (used only when the store refuses mid-way); nothing partial is published. */
    fun discard() {
        if (committed) return
        FileSafety.deleteOwned(directory)
        reservation.release()
        committed = true
    }

    private fun target(relative: String): File? {
        if (relative.isEmpty() || relative.contains("..") || relative.startsWith("/")) {
            note(relative, "INVALID", "bad_relative_path")
            return null
        }
        val file = File(directory, relative)
        if (!store.isInside(file)) {
            note(relative, "INVALID", "outside_store")
            return null
        }
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory) {
            try {
                reservation.mkdirs(parent)
            } catch (error: IOException) {
                note(relative, if (error is QuotaExceededException) "TRUNCATED_QUOTA" else "WRITE_ERROR", "mkdir")
                return null
            }
        }
        return file
    }

    private fun copy(input: InputStream, target: File): Pair<Long, String> {
        var written = 0L
        var status = "OK"
        reservation.outputStream(target).use { output ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                val room = remainingBytes
                if (count > room) {
                    if (room > 0) {
                        output.write(buffer, 0, room.toInt())
                        written += room
                    }
                    status = "TRUNCATED_QUOTA"
                    break
                }
                output.write(buffer, 0, count)
                written += count
            }
        }
        return written to status
    }

    private fun record(relative: String, file: File, status: String, sourceBytes: Long, written: Long) {
        val entry = JSONObject().put("file", relative).put("status", status).put("bytes", written)
        if (sourceBytes >= 0) entry.put("sourceBytes", sourceBytes)
        if (file.isFile) entry.put("sha256", sha256(file))
        files.put(entry)
        if (status != "OK") problems.put(JSONObject().put("file", relative).put("status", status))
    }

    companion object {
        const val MANIFEST_ALLOWANCE_BYTES = 64L * 1024

        /** Opens a bundle with [reserveBytes] charged up front; null (with store.lastRefusal) if refused. */
        fun open(store: ForensicsStore, epochMillis: Long, serial: Int, reserveBytes: Long): IncidentBundle? {
            val name = "incident-${epochMillis.toString().padStart(13, '0')}-$serial"
            val directory = File(store.incidents, ".tmp-$name")
            val result = store.reserve(reserveBytes, listOf(directory), "incident:$name")
            val reservation = result.reservation ?: return null
            try {
                reservation.mkdirs(directory)
            } catch (error: IOException) {
                reservation.release()
                return null
            }
            return IncidentBundle(store, name, directory, reservation)
        }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
