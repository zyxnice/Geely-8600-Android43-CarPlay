package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.compat.RuntimeDiagnostics

/** Worker-owned timings. Output age ends at dequeue, never at physical display presentation. */
internal class VideoPipelineStats(
    private val report: (String) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    enum class Stage {
        QUEUE_AGE, INPUT_WAIT, INPUT_COPY, INPUT_SUBMIT, OUTPUT_POLL, CODEC_AGE, OUTPUT_RELEASE,
        RECEIVE_TO_SUBMIT, SUBMIT_INTERVAL,
    }
    private val counts = LongArray(Stage.entries.size)
    private val totals = LongArray(Stage.entries.size)
    private val maxima = LongArray(Stage.entries.size)
    private var started = nanoTime()
    private var decoded = 0L
    private var rendered = 0L
    private var superseded = 0L
    private var paced = 0L
    /** The display period the pacing policy works with, 0 while it is off. Set once by the owner. */
    var pacePeriodMicros = 0L
    // Bounded metadata only; codec may omit outputs. Never retain access-unit payloads here.
    private val receivedByPts = LinkedHashMap<Long, Long>()
    private var lastSubmitNs: Long? = null

    fun input(presentationTimeUs: Long, receivedNs: Long) {
        if (!RuntimeDiagnostics.enabled()) return
        receivedByPts[presentationTimeUs] = receivedNs
        if (receivedByPts.size > 128) {
            val iterator = receivedByPts.entries.iterator()
            iterator.next()
            iterator.remove()
        }
    }

    /** Successful release to Surface, not physical presentation or end-to-end touch latency. */
    fun released(presentationTimeUs: Long, render: Boolean, submittedNs: Long) {
        if (!RuntimeDiagnostics.enabled()) return
        val receivedNs = receivedByPts.remove(presentationTimeUs)
        if (!render) return
        if (receivedNs != null) record(Stage.RECEIVE_TO_SUBMIT, submittedNs - receivedNs)
        lastSubmitNs?.let { record(Stage.SUBMIT_INTERVAL, submittedNs - it) }
        lastSubmitNs = submittedNs
    }

    fun decoderChanged() {
        if (!RuntimeDiagnostics.enabled()) return
        receivedByPts.clear()
        lastSubmitNs = null
    }

    fun record(stage: Stage, elapsedNs: Long) {
        if (!RuntimeDiagnostics.enabled()) return
        if (elapsedNs < 0) return
        val index = stage.ordinal
        counts[index]++
        totals[index] += elapsedNs
        maxima[index] = maxOf(maxima[index], elapsedNs)
    }

    fun output(render: Boolean) {
        if (!RuntimeDiagnostics.enabled()) return
        decoded++
        if (render) rendered++
    }

    fun superseded() {
        if (!RuntimeDiagnostics.enabled()) return
        superseded++
    }

    /** A picture actually submitted for display ahead of the newest one of its pass, instead of being superseded. */
    fun paced() {
        if (!RuntimeDiagnostics.enabled()) return
        paced++
    }

    fun flush(ended: Boolean = false) {
        if (!RuntimeDiagnostics.enabled()) return
        val now = nanoTime()
        if (!ended && now - started < 5_000_000_000L) return
        if (counts.all { it == 0L } && decoded == 0L) {
            started = now
            return
        }
        val fields = Stage.entries.joinToString(" ") { stage ->
            val index = stage.ordinal
            val average = if (counts[index] == 0L) 0L else totals[index] / counts[index]
            "${stage.name}Us=${average / 1000}/${maxima[index] / 1000}"
        }
        runCatching { report("pipeline avg/max $fields decoded=$decoded rendered=$rendered " +
            "superseded=$superseded ended=$ended paced=$paced pacePeriodUs=$pacePeriodMicros") }
        counts.fill(0)
        totals.fill(0)
        maxima.fill(0)
        decoded = 0
        rendered = 0
        superseded = 0
        paced = 0
        started = now
    }
}
