package com.shilapi.xcertplay.forensics

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.util.Collections

/**
 * Time-window export from the capture helper's numbered segments (`seg-<10 digits>.pcap`, LINUX_SLL, LE).
 *
 * Stability contract with the writer (`forensics_capture.c`): a finished segment is never modified, the
 * current one only grows, rotation creates a NEW file and retention unlinks old ones - nothing is ever
 * truncated or rewritten in place. Every segment is opened ONCE ([pin]); the scan and the copy both read
 * through that same descriptor with positional reads, so an unlink after pinning cannot change the
 * bytes, and the planned prefix of the growing segment never changes. A torn tail (record being written)
 * is excluded. Pinned-but-unlinked segments still occupy disk until [Plan.close]: the capture
 * reservation includes this freeze headroom.
 *
 * Records are selected from the first one at/after [plan]'s `fromMicros`; if the selection exceeds
 * `maxBytes`, the OLDEST records are dropped (status `TRUNCATED_OLDEST` with the real start). If the oldest
 * retained record is newer than the window start, the status says `GAP` and why (retention, missing
 * segment numbers, or the capture run started later). [Plan.lastMicros] is the newest exported record.
 */
object PcapWindow {
    const val GLOBAL_HEADER = 24
    const val RECORD_HEADER = 16
    private const val MAGIC_LE = 0xa1b2c3d4L
    private const val LINKTYPE_LINUX_SLL = 113L
    /** SLL (16) + FX_SNAP (192): no valid record is larger. */
    const val MAX_RECORD_DATA = 16 + 192
    private val NAME = Regex("^seg-([0-9]{10})\\.pcap$")

    /** One opened segment; [channel] is the pinned descriptor used for every read. */
    class Segment(val name: String, val sequence: Long, private val input: FileInputStream) : Closeable {
        val channel: FileChannel get() = input.channel
        override fun close() = runCatching { input.close() }.let { }
    }

    /** Opens every `seg-*.pcap` of [directory] (no links), oldest sequence first. */
    fun pin(directory: File): List<Segment> {
        val files = directory.listFiles().orEmpty()
            .mapNotNull { file -> NAME.find(file.name)?.let { it.groupValues[1].toLong() to file } }
            .filter { (_, file) -> file.isFile && !FileSafety.isSymlink(file) }
            .sortedBy { it.first }
        return files.mapNotNull { (sequence, file) -> runCatching { Segment(file.name, sequence, FileInputStream(file)) }.getOrNull() }
    }

    /**
     * Pins at most what a window export can need: segments are opened newest first, one at a time, and
     * opening stops at the segment whose first record is at/before [fromMicros], when the opened segments
     * already hold [maxBytes], or at [pinLimit] segments. After planning, segments outside the export
     * ranges are closed at once. Pinned physical bytes are therefore <= pinLimit x segment limit (a pinned
     * current segment may still grow to the limit), which the capture reservation covers on top of its
     * live segments - so a writer that rotates/unlinks while a copy is paused cannot exceed the budget.
     */
    fun planFrom(directory: File, fromMicros: Long, maxBytes: Long, pinLimit: Int): Plan {
        val listed = directory.listFiles().orEmpty()
            .mapNotNull { file -> NAME.find(file.name)?.let { it.groupValues[1].toLong() to file } }
            .filter { (_, file) -> file.isFile && !FileSafety.isSymlink(file) }
            .sortedByDescending { it.first }
        val pinned = ArrayList<Segment>()
        var bytes = 0L
        var stoppedEarly = false
        for ((index, entry) in listed.withIndex()) {
            if (pinned.size >= pinLimit) { stoppedEarly = index < listed.size; break }
            val segment = runCatching { Segment(entry.second.name, entry.first, FileInputStream(entry.second)) }.getOrNull() ?: continue
            pinned += segment
            bytes += runCatching { segment.channel.size() }.getOrDefault(0L)
            val first = runCatching { firstMicros(segment) }.getOrNull()
            if (first != null && first <= fromMicros) break
            if (bytes >= maxBytes) { stoppedEarly = index + 1 < listed.size; break }
        }
        val plan = plan(pinned.reversed(), fromMicros, maxBytes, olderNotPinned = stoppedEarly)
        plan.releaseUnused()
        return plan
    }

    /** Most segments [planFrom] can hold for a window of [maxBytes] (byte stop + the growing current one). */
    fun pinLimit(maxBytes: Long, segmentBytes: Long, maxSegments: Int): Int =
        minOf(((maxBytes + segmentBytes - 1) / segmentBytes).toInt() + 2, maxSegments + 1)

    private fun firstMicros(segment: Segment): Long? {
        val buffer = ByteBuffer.allocate(GLOBAL_HEADER + RECORD_HEADER)
        while (buffer.hasRemaining()) if (segment.channel.read(buffer, buffer.position().toLong()) < 0) return null
        val bytes = buffer.array()
        return le32(bytes, GLOBAL_HEADER) * 1_000_000 + le32(bytes, GLOBAL_HEADER + 4)
    }

    class Range(val segment: Segment, val start: Long, val end: Long) {
        val length: Long get() = end - start
    }

    class Plan(
        val header: ByteArray?,
        val ranges: List<Range>,
        val status: String,
        val records: Long,
        val firstMicros: Long?,
        val lastMicros: Long?,
        segments: List<Segment>,
    ) : Closeable {
        private val held = ArrayList(segments)
        /** Segments (descriptors) this plan still holds open. */
        val pinnedCount: Int get() = held.size
        /** Closes every pinned segment no export range needs (right after planning). */
        internal fun releaseUnused() {
            val used = ranges.map { it.segment }.toSet()
            held.filter { it !in used }.forEach { it.close() }
            held.retainAll(used)
        }
        val bytes: Long get() = if (header == null) 0L else GLOBAL_HEADER + ranges.sumOf { it.length }
        fun open(): InputStream {
            val parts = ArrayList<InputStream>()
            parts += ByteArrayInputStream(header ?: ByteArray(0))
            ranges.forEach { parts += RangeStream(it) }
            return SequenceInputStream(Collections.enumeration(parts))
        }
        /** Releases the pinned descriptors (and with them the disk space of unlinked segments). */
        override fun close() { held.forEach { it.close() }; held.clear() }
    }

    private class Scan(
        val segment: Segment,
        val header: ByteArray?,
        val firstMicros: Long?,
        val lastMicros: Long?,
        val selectedStart: Long,
        val selectedRecords: Long,
        val validEnd: Long,
        val problem: String?,
    )

    /** Plans over already pinned [segments]; the returned plan owns (closes) them. */
    fun plan(segments: List<Segment>, fromMicros: Long, maxBytes: Long, olderNotPinned: Boolean = false): Plan {
        val problems = ArrayList<String>()
        val scans = segments.mapNotNull { segment ->
            val scan = runCatching { scan(segment, fromMicros) }.getOrElse { problems += "${segment.name}:read_${it.javaClass.simpleName}"; null }
            scan?.problem?.let { problems += "${segment.name}:$it" }
            scan?.takeIf { it.header != null && it.firstMicros != null }
        }
        // Gap evidence: missing sequence numbers between pinned segments, and the oldest retained record.
        segments.zipWithNext().filter { (a, b) -> b.sequence != a.sequence + 1 }
            .forEach { (a, b) -> problems += "GAP:missing_segments=${a.sequence + 1}-${b.sequence - 1}" }
        val header = scans.firstOrNull()?.header
        if (header == null) return Plan(null, emptyList(), (listOf("EMPTY") + problems).joinToString(";"), 0, null, null, segments)
        val oldest = scans.first()
        if (olderNotPinned && oldest.firstMicros!! > fromMicros) {
            problems += "TRUNCATED_OLDEST:older_segments_not_pinned(budget_or_pin_limit),from_ms=${oldest.firstMicros / 1000}"
        } else if (oldest.firstMicros!! > fromMicros) {
            val why = if (oldest.segment.sequence > 0) "retention_removed_older_segments" else "capture_run_started_later"
            problems += "GAP:retained_from_ms=${oldest.firstMicros / 1000},requested_from_ms=${fromMicros / 1000},$why"
        }

        var ranges = scans.filter { it.selectedStart < it.validEnd }.map { Range(it.segment, it.selectedStart, it.validEnd) }
        var records = scans.sumOf { it.selectedRecords }
        var status = "OK"
        val budget = maxBytes - GLOBAL_HEADER
        if (budget <= 0) return Plan(null, emptyList(), "NO_BUDGET", 0, null, null, segments)
        if (ranges.sumOf { it.length } > budget) {
            val kept = ArrayList<Range>()
            var remaining = budget
            for (range in ranges.asReversed()) {
                if (range.length <= remaining) {
                    kept += range
                    remaining -= range.length
                    continue
                }
                val aligned = alignedStart(range.segment, range.end - remaining, range.start, range.end)
                if (aligned < range.end) kept += Range(range.segment, aligned, range.end)
                break
            }
            ranges = kept.asReversed()
            records = ranges.sumOf { countRecords(it) }
            status = "TRUNCATED_OLDEST:requested_from_ms=${fromMicros / 1000}"
        }
        val first = ranges.firstOrNull()?.let { firstTimestamp(it) }
        if (first != null && status != "OK") status += ",actual_from_ms=${first / 1000}"
        if (ranges.isEmpty()) status = "EMPTY_WINDOW"
        val last = ranges.lastOrNull()?.let { range -> scans.first { it.segment === range.segment }.lastMicros }
        if (problems.isNotEmpty()) status += ";" + problems.joinToString(";")
        return Plan(header, ranges, status, records, first, last, segments)
    }

    private fun reader(segment: Segment, position: Long): BufferedInputStream {
        segment.channel.position(position)
        // Not closed by callers: closing it would close the pinned channel.
        return BufferedInputStream(Channels.newInputStream(segment.channel), 64 * 1024)
    }

    private fun scan(segment: Segment, fromMicros: Long): Scan {
        val length = segment.channel.size()
        val input = reader(segment, 0)
        val header = ByteArray(GLOBAL_HEADER)
        if (!readFully(input, header)) return Scan(segment, null, null, null, 0, 0, 0, "short_header")
        if (le32(header, 0) != MAGIC_LE || le32(header, 20) != LINKTYPE_LINUX_SLL) {
            return Scan(segment, null, null, null, 0, 0, 0, "invalid_header")
        }
        var offset = GLOBAL_HEADER.toLong()
        var first: Long? = null
        var last: Long? = null
        var selected = -1L
        var selectedRecords = 0L
        var problem: String? = null
        val record = ByteArray(RECORD_HEADER)
        while (offset + RECORD_HEADER <= length) {
            if (!readFully(input, record)) break
            val micros = le32(record, 0) * 1_000_000 + le32(record, 4)
            val included = le32(record, 8)
            val original = le32(record, 12)
            if (included > MAX_RECORD_DATA || included > original) { problem = "invalid_record_at_$offset"; break }
            if (offset + RECORD_HEADER + included > length) break // torn tail being written
            if (!skipFully(input, included)) break
            if (first == null) first = micros
            last = micros
            if (selected < 0 && micros >= fromMicros) selected = offset
            if (selected >= 0) selectedRecords++
            offset += RECORD_HEADER + included
        }
        return Scan(segment, header, first, last, if (selected < 0) offset else selected, selectedRecords, offset, problem)
    }

    private fun alignedStart(segment: Segment, minimum: Long, start: Long, end: Long): Long {
        val input = reader(segment, start)
        var offset = start
        val record = ByteArray(RECORD_HEADER)
        while (offset < end) {
            if (offset >= minimum) return offset
            if (!readFully(input, record)) return end
            val included = le32(record, 8)
            if (!skipFully(input, included)) return end
            offset += RECORD_HEADER + included
        }
        return end
    }

    private fun countRecords(range: Range): Long {
        val input = reader(range.segment, range.start)
        var offset = range.start
        var count = 0L
        val record = ByteArray(RECORD_HEADER)
        while (offset < range.end && readFully(input, record)) {
            val included = le32(record, 8)
            if (!skipFully(input, included)) break
            offset += RECORD_HEADER + included
            count++
        }
        return count
    }

    private fun firstTimestamp(range: Range): Long? {
        if (range.start + RECORD_HEADER > range.end) return null
        val buffer = ByteBuffer.allocate(RECORD_HEADER)
        while (buffer.hasRemaining()) if (range.segment.channel.read(buffer, range.start + buffer.position()) < 0) return null
        val record = buffer.array()
        return le32(record, 0) * 1_000_000 + le32(record, 4)
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var done = 0
        while (done < buffer.size) {
            val count = input.read(buffer, done, buffer.size - done)
            if (count < 0) return false
            done += count
        }
        return true
    }

    private fun skipFully(input: InputStream, bytes: Long): Boolean {
        var left = bytes
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped <= 0) { if (input.read() < 0) return false; left-- } else left -= skipped
        }
        return true
    }

    private fun le32(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xff) or ((bytes[offset + 1].toLong() and 0xff) shl 8) or
            ((bytes[offset + 2].toLong() and 0xff) shl 16) or ((bytes[offset + 3].toLong() and 0xff) shl 24)

    /** Streams exactly [Range.start, Range.end) of the pinned descriptor (positional reads). */
    private class RangeStream(private val range: Range) : InputStream() {
        private var position = range.start
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= range.end) return -1
            val wanted = minOf(length.toLong(), range.end - position).toInt()
            val count = range.segment.channel.read(ByteBuffer.wrap(buffer, offset, wanted), position)
            if (count < 0) throw EOFException("pinned segment shorter than planned")
            position += count
            return count
        }
    }
}
