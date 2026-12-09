package com.shilapi.xcertplay.forensics

import com.shilapi.xcertplay.airplay.AudioCaptureOutput
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

/**
 * External files retain their location and are NEVER store-owned deletion candidates. One current
 * runtime owns this adapter; every admission uses its same Store and a non-evicting reservation.
 * Historical actual bytes remain in producer scans, including active files (conservative double count).
 * Admission/scans/revocation run on the runtime disk worker, not the UI or packet callback.
 */
internal class ExternalDiagnosticOutputs(
    private val store: ForensicsStore,
    private val audioDirectories: List<File>,
    private val reportDirectory: File,
    private val freeSpace: (File) -> FreeSpace,
    private val writable: (File) -> Boolean = { it.canWrite() },
    private val openFile: (File) -> OutputStream = { FileOutputStream(it, false) },
) {
    private val admission = Any()
    @Volatile private var accepting = true
    private val writers = LinkedHashSet<Writer>()
    @Volatile private var writerCount = 0
    @Volatile private var promisedBytes = 0L
    @Volatile var lastRefusal = ""; private set
    @Volatile var closeFailure = ""; private set

    fun stopAdmissions() { accepting = false }

    fun openAudio(directory: File, type: Int, audioType: String, bytes: Long): AudioCaptureOutput =
        open(directory, "audio-${System.currentTimeMillis()}-type-$type.xcap", bytes, "audio:$type:$audioType", true)

    fun openReport(name: String, bytes: Long): AudioCaptureOutput =
        open(reportDirectory, name, bytes, "report", false)

    private fun open(directory: File, name: String, bytes: Long, purpose: String, audio: Boolean): AudioCaptureOutput = synchronized(admission) {
        try {
            if (!accepting) refuse(DiagnosticSaveFailure.TRY_LATER, "generation_not_accepting")
            if (bytes < 0 || bytes > store.limitBytes) refuse(DiagnosticSaveFailure.OTHER, "invalid_payload_length")
            if (name != File(name).name || name == "." || name == ".." ||
                (!audio && !name.startsWith(LegacyProducers.REPORT_PREFIX))) refuse(DiagnosticSaveFailure.OTHER, "invalid_diagnostic_name")
            val permitted = if (audio) audioDirectories else listOf(reportDirectory)
            if (permitted.none { it.absoluteFile == directory.absoluteFile }) refuse(DiagnosticSaveFailure.OTHER, "unknown_diagnostic_directory")
            requireSafeAncestors(directory)
            val parent = directory.takeIf { it.exists() } ?: directory.parentFile
                ?: refuse(DiagnosticSaveFailure.STORAGE_NOT_READY, "directory_parent_missing")
            if (!parent.isDirectory || !parent.canRead() || !writable(parent)) refuse(DiagnosticSaveFailure.STORAGE_NOT_READY, "storage_unavailable_or_readonly")
            val targetSpace = freeSpace(parent)
            val targetBlock = targetSpace.blockSize()
            if (targetBlock !in 512L..65536L) refuse(DiagnosticSaveFailure.STORAGE_NOT_READY, "target_block_unknown")
            val block = maxOf(store.blockBytes, targetBlock)
            // Payload rounding + one file entry + optional missing directory. Empty files still cost a block.
            val charge = maxOf(block, LegacyProducers.ceil(bytes, block)) + block + if (directory.exists()) 0L else block
            val result = store.reserve(charge, emptyList(), purpose, evictable = false)
            val reserved = result.reservation ?: refuse(when (result.refusal) {
                RefusalReason.QUOTA -> DiagnosticSaveFailure.LIMIT_REACHED
                // Free space that could not be read is not a measured shortage: refused the same, named differently.
                RefusalReason.LOW_SPACE -> if (result.freeSpaceUnknown) DiagnosticSaveFailure.STORAGE_NOT_READY else DiagnosticSaveFailure.LOW_SPACE
                RefusalReason.STORE_UNAVAILABLE -> DiagnosticSaveFailure.STORAGE_NOT_READY // unknown history or missing root
                else -> DiagnosticSaveFailure.OTHER
            }, "${result.refusal}:${result.detail}")
            try {
                // Deduct FULL external promises even when a stale snapshot includes some realized bytes.
                // All producers are deducted conservatively, including those on another partition.
                val available = targetSpace.availableBytes()
                val outstanding = writers.sumOf { it.reservation.reservedBytes } + store.producerPromiseBytes()
                if (available < 0 || available - outstanding - charge < store.freeReserveBytes)
                    refuse(if (available < 0) DiagnosticSaveFailure.STORAGE_NOT_READY else DiagnosticSaveFailure.LOW_SPACE,
                        "TARGET_LOW_SPACE_OR_UNKNOWN:available=$available outstanding=$outstanding request=$charge")
                if (!accepting) refuse(DiagnosticSaveFailure.TRY_LATER, "generation_stopping")
                if (!directory.isDirectory && !directory.mkdir()) refuse(DiagnosticSaveFailure.STORAGE_NOT_READY, "directory_create_failed")
                requireSafeAncestors(directory)
                if (!directory.canRead() || !writable(directory)) refuse(DiagnosticSaveFailure.STORAGE_NOT_READY, "directory_readonly")
                var file: File? = null
                repeat(16) { attempt ->
                    if (file == null) {
                        val suffix = if (attempt == 0) "" else "-${UUID.randomUUID()}"
                        val dot = name.lastIndexOf('.')
                        val unique = if (suffix.isEmpty()) name else if (dot > 0) name.substring(0, dot) + suffix + name.substring(dot) else name + suffix
                        val candidate = File(directory, unique)
                        val names = directory.list() ?: refuse(DiagnosticSaveFailure.STORAGE_NOT_READY, "SCAN_UNKNOWN:target_listing")
                        if (FileSafety.isSymlink(candidate) || (!candidate.exists() && candidate.name in names))
                            throw IOException("target_symlink_or_unknown_entry")
                        if (candidate.createNewFile()) file = candidate
                    }
                }
                val created = file ?: throw IOException("unique_file_unavailable")
                requireSafeAncestors(created)
                // Nothing deletes even our own partial: failures remain visible in the dynamic actual scan.
                val raw = openFile(created)
                val writer = Writer(raw, reserved, bytes)
                writers.add(writer) // registered before any header/payload can be written
                writerCount = writers.size
                promisedBytes += reserved.reservedBytes
                return@synchronized AudioCaptureOutput(created, writer)
            } catch (error: Throwable) {
                reserved.release() // no stream has escaped / no buffered writer exists on this path
                throw error
            }
        } catch (error: Throwable) {
            lastRefusal = "${error.javaClass.simpleName}:${error.message}"
            throw error
        }
    }

    /** No OWNER_LOCK held. A blocked/failed close retains this generation and its complete debt. */
    fun revokeAll(): Boolean {
        accepting = false
        val snapshot = synchronized(admission) { writers.toList() }
        snapshot.forEach { runCatching { it.close() } }
        return synchronized(admission) { writers.isEmpty() }
    }

    /** Memory-only status; producer scans are performed only by the disk worker. */
    fun describe(): String =
        "accepting=$accepting writers=$writerCount promised=$promisedBytes lastRefusal=$lastRefusal closeFailure=$closeFailure"

    private inner class Writer(raw: OutputStream, val reservation: Reservation, private val maxPayload: Long) : OutputStream() {
        // This is the OUTERMOST buffer. Shared uses only an unbuffered DataOutputStream above us.
        private val output = BufferedOutputStream(raw)
        private var written = 0L
        private var closed = false
        private var failedClose = false

        @Synchronized override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
        @Synchronized override fun write(bytes: ByteArray, off: Int, len: Int) {
            if (off < 0 || len < 0 || off > bytes.size - len) throw IndexOutOfBoundsException()
            if (closed || failedClose || !accepting) throw IOException("diagnostic_writer_revoked")
            if (len.toLong() > maxPayload - written || !reservation.claim(len.toLong())) throw QuotaExceededException("external_payload_limit")
            written += len
            output.write(bytes, off, len)
        }
        @Synchronized override fun flush() {
            if (closed || failedClose || !accepting) throw IOException("diagnostic_writer_revoked")
            output.flush()
        }
        @Synchronized override fun close() {
            if (closed) return
            if (failedClose) throw IOException("diagnostic_close_unconfirmed")
            // BufferedOutputStream.close flushes before closing. Any failure retains the reservation,
            // blocks late writes and prevents runtime generation handover; never pretend it released.
            try {
                output.flush()
                output.close()
            }
            catch (error: Throwable) {
                failedClose = true
                closeFailure = "${error.javaClass.simpleName}:${error.message}"
                throw error
            }
            closed = true
            synchronized(admission) {
                writers.remove(this)
                writerCount = writers.size
                promisedBytes -= reservation.reservedBytes
                reservation.release()
            }
        }
    }

    companion object {
        /** The refusal's user-level kind is fixed here, where its cause is known; the detail goes to logs. */
        private fun refuse(failure: DiagnosticSaveFailure, detail: String): Nothing = throw DiagnosticSaveException(failure, detail)

        private fun requireSafeAncestors(file: File) {
            var cursor: File? = file.absoluteFile
            while (cursor != null) {
                if (FileSafety.isSymlink(cursor)) throw IOException("symlink_ancestor:${cursor.name}")
                cursor = cursor.parentFile
            }
        }
    }
}
