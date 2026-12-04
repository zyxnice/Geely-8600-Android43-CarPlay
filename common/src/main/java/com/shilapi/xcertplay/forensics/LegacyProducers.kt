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
 * | frame trace (B)   | <external or files>/frame-trace   | 64 MiB directory cap + 9 B (stage B + diagnostics only)   |
 * | audio captures    | files/ and external/audio-captures| actual; + 3 x 16 MiB when a marker enables a session     |
 *
 * audio-captures has no cross-session cap in its producer (a new file per stream setup, never deleted),
 * so with the persistent private marker the total can grow past the cap without forensics writing
 * anything: that state is reported as `ENABLED_UNBOUNDED`, not hidden.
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
    /** AudioPacketCapture: maxBytes per stream file; up to 3 audio streams (main, alt, media) per session. */
    const val AUDIO_CAPTURE_FILE_BYTES = 16L * 1024 * 1024
    const val AUDIO_CAPTURE_STREAMS = 3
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
     * @param filesDir app files directory; @param externalDir getExternalFilesDir(null) (may be null)
     * @param frameTraceEnabled stage B media performance with runtime diagnostics (the B+LOG candidate)
     */
    fun of(filesDir: File, externalDir: File?, frameTraceEnabled: Boolean): List<ExternalProducer> {
        val logs = File(filesDir, "logs")
        val producers = ArrayList<ExternalProducer>()
        producers += ExternalProducer("logs", listOf(logs), { block -> logsBound(logs, block) },
            "per_slot_session_logs+wifi_atomicfile+unknown_actual")
        // AndroidMediaSink writes to external/frame-trace when external storage is available, else files/.
        val activeTrace = File(externalDir ?: filesDir, "frame-trace")
        val inactiveTrace = if (externalDir != null) File(filesDir, "frame-trace") else null
        producers += ExternalProducer("frame_trace", listOf(activeTrace),
            { block -> if (frameTraceEnabled) FRAME_TRACE_DIRECTORY_BYTES + (FRAME_TRACE_FILES + 1) * block else 0L },
            if (frameTraceEnabled) "stage_b_enabled" else "disabled_actual_only")
        if (inactiveTrace != null) producers += ExternalProducer("frame_trace_fallback", listOf(inactiveTrace), { 0L }, "actual_only")
        val privateMarker = File(filesDir, AUDIO_CAPTURE_MARKER).isFile
        val externalMarker = externalDir?.let { File(it, AUDIO_CAPTURE_MARKER).isFile } == true
        val audioEnabled = privateMarker || externalMarker
        producers += ExternalProducer("audio_captures",
            listOfNotNull(File(filesDir, AUDIO_CAPTURE_DIRECTORY), externalDir?.let { File(it, AUDIO_CAPTURE_DIRECTORY) }),
            { 0L }, // actual; an enabled session's growth is the separate headroom entry below
            when {
                privateMarker -> "ENABLED_UNBOUNDED:private_marker"
                externalMarker -> "ENABLED_ONE_SESSION:external_marker"
                else -> "disabled_actual_only"
            })
        if (audioEnabled) {
            // One session's normal growth on top of whatever exists (files are never deleted by the producer).
            // Conservative: this headroom is not reduced while the session writes (over-count <= 48 MiB).
            val audioDirectories = listOfNotNull(File(filesDir, AUDIO_CAPTURE_DIRECTORY), externalDir?.let { File(it, AUDIO_CAPTURE_DIRECTORY) })
            producers += ExternalProducer("audio_captures_session", emptyList(),
                { block -> AUDIO_CAPTURE_STREAMS * (ceil(AUDIO_CAPTURE_FILE_BYTES, block) + block) },
                "session_headroom dirs=${audioDirectories.size}")
        }
        return producers
    }
}
