package com.shilapi.xcertplay.forensics

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.io.SequenceInputStream
import java.util.Collections

/**
 * Time-window extraction from the capture helper's pcap A/B ring (LINUX_SLL, little-endian, written by
 * `forensics_capture.c`). Constant memory: each segment is scanned record header by record header;
 * the result is the global header followed by whole-record byte ranges of the segments, oldest first.
 *
 * - A segment may be appended to while it is read: scanning stops at the last COMPLETE record, and
 *   only that prefix is streamed.
 * - Records are selected from the first one whose timestamp is >= [fromWallMs].
 * - If the selection exceeds [maxBytes], the OLDEST records are dropped (the newest data next to the
 *   trigger is what matters); the status then says `TRUNCATED_OLDEST` with the actual start time.
 */
object PcapWindow {
    const val GLOBAL_HEADER = 24
    const val RECORD_HEADER = 16
    private const val MAGIC_LE = 0xa1b2c3d4L
    private const val LINKTYPE_LINUX_SLL = 113L
    /** SLL (16) + FX_SNAP (192): no valid record is larger. */
    const val MAX_RECORD_DATA = 16 + 192

    class Range(val file: File, val start: Long, val end: Long) {
        val length: Long get() = end - start
    }

    class Plan(
        val header: ByteArray?,
        val ranges: List<Range>,
        val status: String,
        val records: Long,
        val firstMicros: Long?,
    ) {
        val bytes: Long get() = if (header == null) 0L else GLOBAL_HEADER + ranges.sumOf { it.length }
        fun open(): InputStream {
            val parts = ArrayList<InputStream>()
            parts += ByteArrayInputStream(header ?: ByteArray(0))
            ranges.forEach { parts += RangeStream(it) }
            return SequenceInputStream(Collections.enumeration(parts))
        }
    }

    private class Scan(
        val file: File,
        val header: ByteArray?,
        val firstMicros: Long?,
        /** offset of the first record with ts >= from, or [validEnd] if none */
        val selectedStart: Long,
        val selectedRecords: Long,
        val validEnd: Long,
        val problem: String?,
    )

    fun plan(segments: List<File>, fromWallMs: Long, maxBytes: Long): Plan {
        val fromMicros = fromWallMs * 1000
        val problems = ArrayList<String>()
        val scans = segments.mapNotNull { file ->
            val scan = runCatching { scan(file, fromMicros) }.getOrElse { problems += "${file.name}:read_${it.javaClass.simpleName}"; null }
            scan?.problem?.let { problems += "${file.name}:$it" }
            scan?.takeIf { it.header != null && it.firstMicros != null }
        }.sortedBy { it.firstMicros }
        val header = scans.firstOrNull()?.header
        if (header == null) return Plan(null, emptyList(), (listOf("EMPTY") + problems).joinToString(";"), 0, null)

        var ranges = scans.filter { it.selectedStart < it.validEnd }.map { Range(it.file, it.selectedStart, it.validEnd) }
        var records = scans.sumOf { it.selectedRecords }
        var status = "OK"
        val budget = maxBytes - GLOBAL_HEADER
        if (budget <= 0) return Plan(null, emptyList(), "NO_BUDGET", 0, null)
        if (ranges.sumOf { it.length } > budget) {
            // Drop oldest: keep the newest ranges whole while they fit, then a record-aligned tail of the next.
            val kept = ArrayList<Range>()
            var remaining = budget
            for (range in ranges.asReversed()) {
                if (range.length <= remaining) {
                    kept += range
                    remaining -= range.length
                    continue
                }
                val aligned = alignedStart(range.file, range.end - remaining, range.start, range.end)
                if (aligned < range.end) kept += Range(range.file, aligned, range.end)
                break
            }
            ranges = kept.asReversed()
            records = ranges.sumOf { countRecords(it) }
            status = "TRUNCATED_OLDEST:requested_from_ms=$fromWallMs"
        }
        val first = ranges.firstOrNull()?.let { firstTimestamp(it) }
        if (first != null && status != "OK") status += ",actual_from_ms=${first / 1000}"
        if (ranges.isEmpty()) status = "EMPTY_WINDOW"
        if (problems.isNotEmpty()) status += ";" + problems.joinToString(";")
        return Plan(header, ranges, status, records, first)
    }

    private fun scan(file: File, fromMicros: Long): Scan {
        val length = file.length()
        DataReader(file).use { reader ->
            val header = ByteArray(GLOBAL_HEADER)
            if (!reader.readFully(header)) return Scan(file, null, null, 0, 0, 0, "short_header")
            if (le32(header, 0) != MAGIC_LE || le32(header, 20) != LINKTYPE_LINUX_SLL) {
                return Scan(file, null, null, 0, 0, 0, "invalid_header")
            }
            var offset = GLOBAL_HEADER.toLong()
            var first: Long? = null
            var selected = -1L
            var selectedRecords = 0L
            var problem: String? = null
            val record = ByteArray(RECORD_HEADER)
            while (offset + RECORD_HEADER <= length) {
                if (!reader.readFully(record)) break
                val micros = le32(record, 0) * 1_000_000 + le32(record, 4)
                val included = le32(record, 8)
                val original = le32(record, 12)
                if (included > MAX_RECORD_DATA || included > original) { problem = "invalid_record_at_$offset"; break }
                if (offset + RECORD_HEADER + included > length) break // torn tail being written
                if (!reader.skipFully(included)) break
                if (first == null) first = micros
                if (selected < 0 && micros >= fromMicros) selected = offset
                if (selected >= 0) selectedRecords++
                offset += RECORD_HEADER + included
            }
            return Scan(file, header, first, if (selected < 0) offset else selected, selectedRecords, offset, problem)
        }
    }

    /** First record boundary at or after [minimum] within [start, end). */
    private fun alignedStart(file: File, minimum: Long, start: Long, end: Long): Long {
        DataReader(file).use { reader ->
            if (!reader.skipFully(start)) return end
            var offset = start
            val record = ByteArray(RECORD_HEADER)
            while (offset < end) {
                if (offset >= minimum) return offset
                if (!reader.readFully(record)) return end
                val included = le32(record, 8)
                if (!reader.skipFully(included)) return end
                offset += RECORD_HEADER + included
            }
            return end
        }
    }

    private fun countRecords(range: Range): Long = walk(range) { _, _ -> }

    private fun firstTimestamp(range: Range): Long? {
        var first: Long? = null
        DataReader(range.file).use { reader ->
            if (!reader.skipFully(range.start)) return null
            val record = ByteArray(RECORD_HEADER)
            if (range.start + RECORD_HEADER <= range.end && reader.readFully(record)) first = le32(record, 0) * 1_000_000 + le32(record, 4)
        }
        return first
    }

    private fun walk(range: Range, visit: (Long, Long) -> Unit): Long {
        var count = 0L
        DataReader(range.file).use { reader ->
            if (!reader.skipFully(range.start)) return 0
            var offset = range.start
            val record = ByteArray(RECORD_HEADER)
            while (offset < range.end && reader.readFully(record)) {
                val included = le32(record, 8)
                visit(offset, le32(record, 0))
                if (!reader.skipFully(included)) break
                offset += RECORD_HEADER + included
                count++
            }
        }
        return count
    }

    private fun le32(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xff) or ((bytes[offset + 1].toLong() and 0xff) shl 8) or
            ((bytes[offset + 2].toLong() and 0xff) shl 16) or ((bytes[offset + 3].toLong() and 0xff) shl 24)

    private class DataReader(file: File) : AutoCloseable {
        private val input = BufferedInputStream(FileInputStream(file), 64 * 1024)
        fun readFully(buffer: ByteArray): Boolean {
            var done = 0
            while (done < buffer.size) {
                val count = input.read(buffer, done, buffer.size - done)
                if (count < 0) return false
                done += count
            }
            return true
        }
        fun skipFully(bytes: Long): Boolean {
            var left = bytes
            while (left > 0) {
                val skipped = input.skip(left)
                if (skipped <= 0) { if (input.read() < 0) return false; left-- } else left -= skipped
            }
            return true
        }
        override fun close() = input.close()
    }

    /** Streams exactly [Range.start, Range.end) of a file (fixed at plan time). */
    private class RangeStream(private val range: Range) : InputStream() {
        private var file: RandomAccessFile? = null
        private var position = range.start
        private fun handle(): RandomAccessFile = file ?: RandomAccessFile(range.file, "r").also { it.seek(range.start); file = it }
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= range.end) return -1
            val count = handle().read(buffer, offset, minOf(length.toLong(), range.end - position).toInt())
            if (count < 0) throw EOFException("pcap segment shrank below the planned range")
            position += count
            return count
        }
        override fun close() { file?.close() }
    }
}
