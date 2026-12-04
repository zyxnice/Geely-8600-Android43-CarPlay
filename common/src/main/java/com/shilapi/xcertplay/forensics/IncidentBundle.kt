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
        var stream: QuotaStream? = null
        try {
            reservation.outputStream(target).also { stream = it }.use { output ->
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
        record(relative, target, withSync(status, stream), bytes.size.toLong(), written)
    }

    /** "OK" with a failed fsync becomes "OK_NOT_SYNCED:<error>" (written, durability not confirmed). */
    private fun withSync(status: String, stream: QuotaStream?): String {
        val error = stream?.syncError ?: return status
        return "${status}_NOT_SYNCED:$error"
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
    /** Returns the copy's own status ("OK", "OK_NOT_SYNCED:..", TRUNCATED_*, READ_ERROR:.., "INVALID"). */
    fun copyStream(relative: String, input: InputStream, producerStatus: String = "OK"): String {
        val target = target(relative) ?: return "INVALID"
        val (written, status) = runCatching { copy(input, target) }.getOrElse { 0L to "READ_ERROR:${it.javaClass.simpleName}" }
        record(relative, target, if (status == "OK") producerStatus else status, -1L, written)
        return status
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
     * Writes the manifest last and publishes the bundle under its final name ONLY if the manifest was
     * written completely and fsync'd. Otherwise, or if the final rename fails, the directory is
     * renamed to `<name>.incomplete` (or left as `.tmp-*` for startup recovery if even that fails)
     * and [CommitResult.Incomplete] says why. The reservation is released in every case.
     *
     * Durability boundary: file contents are fsync'd; API 18 offers no directory fsync, so the
     * rename itself is atomic but its persistence across power loss is not guaranteed here.
     */
    fun commit(metadata: JSONObject, priority: Int): CommitResult {
        if (committed) return CommitResult.Incomplete(null, "already_committed")
        committed = true
        try {
            val priorityFile = File(directory, "PRIORITY")
            try {
                reservation.outputStream(priorityFile).use { it.write("$priority\n".toByteArray()) }
            } catch (error: IOException) {
                note("PRIORITY", "WRITE_ERROR", error.javaClass.simpleName)
            }
            val manifest = JSONObject(metadata.toString())
                .put("bundle", name)
                .put("files", files)
                .put("problems", problems)
                .put("reservedBytes", reservation.reservedBytes)
                .put("usedBytes", reservation.usedBytes)
                .put("durability", "file_contents_fsynced;directory_rename_not_fsynced_api18")
            val manifestFile = File(directory, "manifest.json")
            val manifestFailure = try {
                val stream = reservation.outputStream(manifestFile)
                stream.use { it.write(manifest.toString(2).toByteArray(Charsets.UTF_8)) }
                stream.syncError?.let { "manifest_not_synced:$it" }
            } catch (error: IOException) {
                "manifest_write_failed:${error.javaClass.simpleName}"
            }
            if (manifestFailure != null) return markIncomplete(manifestFailure)
            val published = File(store.incidents, name)
            if (published.exists() || !directory.renameTo(published)) return markIncomplete("final_rename_failed")
            return CommitResult.Committed(published)
        } finally {
            reservation.release()
        }
    }

    private fun markIncomplete(reason: String): CommitResult {
        val target = File(store.incidents, "$name.incomplete")
        return if (!target.exists() && directory.renameTo(target)) CommitResult.Incomplete(target, reason)
        else CommitResult.Incomplete(directory, "$reason;left_for_startup_recovery")
    }

    /**
     * Moves a directory written by an external writer whose exit WAS confirmed (from the store's helper
     * area) into this bundle at [relative], claiming its caps on this bundle's reservation first, then
     * registers it like [finalizeExternalDirectory]. On any refusal the source is left for the caller
     * to delete and the reason is noted; nothing outside the bundle is published.
     */
    fun adoptExternalDirectory(relative: String, source: File, maxBytes: Long, maxFiles: Int) {
        if (FileSafety.isSymlink(source) || !source.isDirectory) {
            note(relative, "INVALID", "external_source_missing_or_link")
            return
        }
        val directory = prepareExternalDirectory(relative, maxBytes, maxFiles) ?: return
        if (!(directory.delete() || !directory.exists()) || !source.renameTo(directory)) {
            note(relative, "ADOPT_FAILED", "rename_into_bundle_failed")
            return
        }
        finalizeExternalDirectory(relative, directory, maxBytes, maxFiles, writerConfirmedDone = true)
    }

    /**
     * Bounded finalization of a directory written by an external writer (the root helper) after the
     * writer returned. Never follows links: symbolic links and non-regular entries are removed;
     * files beyond [maxFiles] or beyond [maxBytes] in total (name order) are removed; every kept
     * file is registered with size, SHA-256 and status. [writerConfirmedDone]=false (the writer timed
     * out) marks kept files UNCONFIRMED_WRITER_TIMEOUT: they may still change, and verification
     * against the manifest will reveal it.
     */
    fun finalizeExternalDirectory(relative: String, directory: File, maxBytes: Long, maxFiles: Int, writerConfirmedDone: Boolean) {
        if (FileSafety.isSymlink(directory) || !directory.isDirectory) {
            note(relative, "INVALID", "external_directory_missing_or_link")
            return
        }
        val kept = ArrayList<File>()
        var bytes = 0L
        var entries = 0
        fun visit(current: File) {
            val children = current.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                val childRelative = "$relative/${child.relativeTo(directory).path}"
                when {
                    FileSafety.isSymlink(child) -> { child.delete(); note(childRelative, "REJECTED_SYMLINK", "removed") }
                    child.isDirectory -> {
                        entries++
                        if (entries > maxFiles) { FileSafety.deleteOwned(child); note(childRelative, "OVER_LIMIT_REMOVED", "entries>$maxFiles") }
                        else visit(child)
                    }
                    !child.isFile -> { child.delete(); note(childRelative, "REJECTED_SPECIAL", "removed") }
                    else -> {
                        entries++
                        val length = child.length()
                        if (entries > maxFiles || bytes + length > maxBytes) {
                            child.delete()
                            note(childRelative, "OVER_LIMIT_REMOVED", "entries=$entries bytes=${bytes + length} max=$maxBytes/$maxFiles")
                        } else {
                            bytes += length
                            kept += child
                        }
                    }
                }
            }
        }
        visit(directory)
        val status = if (writerConfirmedDone) "OK" else "UNCONFIRMED_WRITER_TIMEOUT"
        for (file in kept) record("$relative/${file.relativeTo(directory).path}", file, status, file.length(), file.length())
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
        val stream = reservation.outputStream(target)
        stream.use { output ->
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
        return written to withSync(status, stream)
    }

    private fun record(relative: String, file: File, status: String, sourceBytes: Long, written: Long) {
        val entry = JSONObject().put("file", relative).put("status", status).put("bytes", written)
        if (sourceBytes >= 0) entry.put("sourceBytes", sourceBytes)
        if (file.isFile) entry.put("sha256", sha256(file))
        files.put(entry)
        if (status != "OK") problems.put(JSONObject().put("file", relative).put("status", status))
    }

    sealed class CommitResult {
        /** The final directory if (and only if) the bundle was committed. */
        open val published: File? get() = null

        /** Published under the final name with a complete, fsync'd manifest. */
        class Committed(val directory: File) : CommitResult() {
            override val published: File get() = directory
        }

        /** Not published; [directory] is the `.incomplete` (or left `.tmp-*`) location, if any. */
        class Incomplete(val directory: File?, val reason: String) : CommitResult()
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
