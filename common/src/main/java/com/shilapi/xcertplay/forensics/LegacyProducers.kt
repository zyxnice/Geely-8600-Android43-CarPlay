package com.shilapi.xcertplay.forensics

import java.io.File

/**
 * Fixed budget list of the diagnostic writers that existed before this module (they are counted in the
 * same total, never modified, rotated or deleted by forensics). Each bound is derived from the writer's
 * own existing rules; see the constants' comments. All are charged `max(actual, bound)`.
 *
 * | producer          | location                         | normal bound (block size B)                              |
 * |-------------------|----------------------------------|----------------------------------------------------------|
 * | session logs      | files/logs (diplay.log + 7 arch.) | sum_i max(a_i, slot) + one rotation copy (see logsBound)   |
 * | Wi-Fi disconnects | files/logs/wifi-disconnects.jsonl | AtomicFile backup + new: 2 x max(actual, 500 x 4 KiB)      |
 * | frame trace (B)   | external AND files /frame-trace   | each: 64 MiB directory cap + 9 B (stage B + diagnostics)  |
 * | audio captures    | files/ and external/audio-captures| actual + each active Store reservation                  |
 *
 * Report/audio history is read-only and scanned on every admission. New writers are bounded by the
 * same Store, including repeated setups and persistent markers; no independent session cap exists.
 */
object LegacyProducers {
    /** SessionLogFile.MAX_BYTES; rotation is checked BEFORE an append (`length > MAX_BYTES`). */
    const val SESSION_LOG_MAX_BYTES = 512L * 1024
    /** Active + previous.log + previous-2..7.log (SessionLogFile.REPORT_NAMES). */
    const val SESSION_LOG_FILES = 8
    /**
     * One append past the threshold: DiagnosticRedactor keeps 700 UTF-16 units; a unit encodes to at
     * most 3 UTF-8 bytes (a surrogate pair is 4 bytes for 2 units), plus the newline.
     */
    const val SESSION_LOG_MAX_APPEND_BYTES = 700L * 3 + 1
    /** WirelessDisconnectReport.MAX_RECORDS. */
    const val WIFI_REPORT_RECORDS = 500
    /**
     * Per-record bound for wifi-disconnects.jsonl. The record has ~40 fixed keys whose values are
     * numbers, booleans, enum names, Build.DISPLAY (<= 91 chars, PROP_VALUE_MAX), the app versionName,
     * an interface name (<= 32, validated) and exception simple class names; measured worst case
     * with all string fields at those limits is about 1.6 KiB (see LegacyProducerBudgetTest).
     */
    const val WIFI_REPORT_RECORD_BYTES = 4L * 1024
    /** VideoFrameTrace: every file reserves 8 MiB, the directory is refused beyond 64 MiB. */
    const val FRAME_TRACE_DIRECTORY_BYTES = 64L * 1024 * 1024
    const val FRAME_TRACE_FILES = 8
    /** AudioPacketCapture payload bound per setup; concurrent stream count is NOT assumed. */
    const val AUDIO_CAPTURE_FILE_BYTES = 16L * 1024 * 1024
    const val AUDIO_CAPTURE_MARKER = "audio-capture.enabled"
    const val AUDIO_CAPTURE_DIRECTORY = "audio-captures"

    fun ceil(bytes: Long, block: Long): Long = (bytes + block - 1) / block * block

    fun sessionLogBound(block: Long): Long =
        SESSION_LOG_FILES * (ceil(SESSION_LOG_MAX_BYTES + SESSION_LOG_MAX_APPEND_BYTES, block) + block)

    fun wifiReportBound(block: Long): Long = 2 * ceil(WIFI_REPORT_RECORDS * WIFI_REPORT_RECORD_BYTES, block) + 3 * block

    /** SessionLogFile names (active + 7 archives) and the Wi-Fi history files (base + AtomicFile backup). */
    val SESSION_LOG_NAMES = listOf("diplay.log", "previous.log") + (2..7).map { "previous-$it.log" }
    val WIFI_REPORT_NAMES = listOf("wifi-disconnects.jsonl", "wifi-disconnects.jsonl.bak")

    /**
     * Peak the files/logs producers can normally reach FROM THE CURRENT STATE (an oversized leftover never
     * absorbs another slot's growth):
     * - session logs: every slot may grow to max(current, normal slot) and rotation copies one file at a
     *   time (destination deleted first), so peak <= sum_i max(a_i, slot) + max(max_i a_i, slot) (one copy);
     * - Wi-Fi history: AtomicFile keeps the backup while writing the new base: 2 x max(base, backup, nominal);
     * - any other file in the directory: its actual size (it has no known writer here);
     * - plus the directory block.
     */
    fun logsBound(logs: java.io.File, block: Long): Long {
        val slot = ceil(SESSION_LOG_MAX_BYTES + SESSION_LOG_MAX_APPEND_BYTES, block) + block
        fun size(name: String) = FileSafety.sizeOf(java.io.File(logs, name), blockBytes = block)
        val session = SESSION_LOG_NAMES.map(::size)
        val sessionPeak = session.sumOf { maxOf(it, slot) } + maxOf(session.maxOrNull() ?: 0L, slot)
        val nominalWifi = ceil(WIFI_REPORT_RECORDS * WIFI_REPORT_RECORD_BYTES, block) + block
        val wifi = WIFI_REPORT_NAMES.map(::size)
        val wifiPeak = 2 * maxOf(wifi.maxOrNull() ?: 0L, nominalWifi) + block
        val known = (SESSION_LOG_NAMES + WIFI_REPORT_NAMES).toSet()
        val unknown = logs.listFiles().orEmpty().filter { it.name !in known }.sumOf { FileSafety.sizeOf(it, blockBytes = block) }
        return sessionPeak + wifiPeak + unknown + block
    }

    /**
     * Mount states in which the shared volume can really be listed (Environment.MEDIA_MOUNTED and
     * MEDIA_MOUNTED_READ_ONLY). In any other state the report root may be a missing path or an empty
     * mount point: its history is unknown, never zero.
     */
    fun scannable(state: String?): Boolean = state == "mounted" || state == "mounted_ro"

    /**
     * @param filesDir app files directory; @param externalDir getExternalFilesDir(null) (may be null)
     * @param frameTraceEnabled stage B media performance with runtime diagnostics (the B+LOG candidate)
     * @param reportRootState current mount state of the volume holding [reportRoot]; read on every scan
     */
    fun of(filesDir: File, externalDir: File?, frameTraceEnabled: Boolean, reportRoot: File? = null,
           reportRootState: (() -> String?)? = null, blockSizeForPath: ((File) -> Long)? = null): List<ExternalProducer> {
        fun chargeBlock(path: File, storeBlock: Long): Long {
            val target = blockSizeForPath?.invoke(path) ?: storeBlock
            if (target !in 512L..65536L) throw java.io.IOException("SCAN_UNKNOWN:block_size:${path.name}")
            return maxOf(storeBlock, target)
        }
        val logs = File(filesDir, "logs")
        val producers = ArrayList<ExternalProducer>()
        producers += ExternalProducer("logs", listOf(logs), { block -> logsBound(logs, block) },
            "per_slot_session_logs+wifi_atomicfile+unknown_actual")
        // AndroidMediaSink chooses the trace directory again for every decoder: external/frame-trace when
        // the platform names the external directory at that moment, else files/frame-trace. The writer
        // admits itself by that directory's own 64 MiB rule and never asks the Store, so EACH directory
        // it can pick is promised its full bound in advance while the writer can run. The same directory
        // reached by two names is one producer; a disabled writer promises nothing (actual only).
        fun traceProducer(name: String, directory: File, enabledNote: String) = ExternalProducer(name, listOf(directory),
            { block -> if (frameTraceEnabled) FRAME_TRACE_DIRECTORY_BYTES + (FRAME_TRACE_FILES + 1) * chargeBlock(directory, block) else 0L },
            if (frameTraceEnabled) enabledNote else "disabled_actual_only",
            { block -> strictSize(directory, chargeBlock(directory, block)) })
        val activeTrace = File(externalDir ?: filesDir, "frame-trace")
        val fallbackTrace = File(filesDir, "frame-trace").takeIf { externalDir != null && !sameDirectory(it, activeTrace) }
        producers += traceProducer("frame_trace", activeTrace, "stage_b_enabled")
        if (fallbackTrace != null) producers += traceProducer("frame_trace_fallback", fallbackTrace, "stage_b_enabled_fallback_directory")
        val audioDirectories = listOfNotNull(File(filesDir, AUDIO_CAPTURE_DIRECTORY), externalDir?.let { File(it, AUDIO_CAPTURE_DIRECTORY) })
        producers += ExternalProducer("audio_captures", audioDirectories, { 0L }, "actual_plus_per_setup_store_reservation",
            { block -> audioDirectories.sumOf { strictSize(it, chargeBlock(it, block)) } })
        if (reportRoot != null) producers += ExternalProducer("legacy_reports", emptyList(), { 0L }, "actual_plus_per_export_store_reservation",
            { block ->
                if (reportRootState != null) reportRootState().let { if (!scannable(it)) throw java.io.IOException("SCAN_UNKNOWN:storage_state:$it") }
                reportBytes(reportRoot, chargeBlock(reportRoot, block))
            })
        return producers
    }

    /**
     * One physical directory reached by two spellings of its PARENT (the same path, `.`, a platform alias of
     * the root); an unresolvable path is compared as written. A directory that is itself a symbolic link is
     * never merged with its target: it keeps its own producer, whose strict scan refuses the link.
     */
    private fun sameDirectory(first: File, second: File): Boolean {
        if (FileSafety.isSymlink(first) || FileSafety.isSymlink(second)) return false
        return runCatching { first.canonicalFile == second.canonicalFile }.getOrDefault(first.absoluteFile == second.absoluteFile)
    }

    const val REPORT_PREFIX = "DiPlay-诊断报告-"

    /** Dynamic known-name scan, never follows links, never counts unrelated user documents. */
    internal fun reportBytes(directory: File, block: Long): Long {
        if (!directory.isDirectory || !directory.canRead() || FileSafety.isSymlink(directory))
            throw java.io.IOException("SCAN_UNKNOWN:report_root")
        val files = directory.listFiles() ?: throw java.io.IOException("SCAN_UNKNOWN:report_listing")
        return files.filter { it.name.startsWith(REPORT_PREFIX) }.sumOf { strictSize(it, block) }
    }

    internal fun strictSize(file: File, block: Long): Long {
        if (FileSafety.isSymlink(file)) throw java.io.IOException("SCAN_UNKNOWN:symlink:${file.name}")
        if (!file.exists()) {
            val parent = file.parentFile
            if (parent == null || !parent.isDirectory || !parent.canRead() || parent.listFiles() == null)
                throw java.io.IOException("SCAN_UNKNOWN:missing_parent:${file.name}")
            return 0
        }
        if (!file.canRead()) throw java.io.IOException("SCAN_UNKNOWN:unreadable:${file.name}")
        if (file.isFile) return maxOf(block, ceil(file.length(), block))
        if (!file.isDirectory) throw java.io.IOException("SCAN_UNKNOWN:nonregular:${file.name}")
        val children = file.listFiles() ?: throw java.io.IOException("SCAN_UNKNOWN:listing:${file.name}")
        return block + children.sumOf { strictSize(it, block) }
    }
}
