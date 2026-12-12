package com.shilapi.xcertplay

/** Main-thread, fixed-size sampling of TextureView updates, not physical display presentation.
 * No frame payloads or per-frame entries are retained. Decoder submissions and texture updates are
 * separate counts: Surface submission alone must never be called a measured screen refresh.
 */
internal class TextureUpdateStats {
    private var generation: Int? = null
    private var startedNs = 0L
    private var lastNs = 0L
    private var submittedAtStart = 0L
    private var lastSubmitted = 0L
    private var updates = 0L
    private var maxGapNs = 0L

    fun update(ownerGeneration: Int, submitted: Long, nowNs: Long = System.nanoTime()): String? {
        if (generation != ownerGeneration || submitted < lastSubmitted || nowNs < lastNs) {
            generation = ownerGeneration
            startedNs = nowNs
            lastNs = nowNs
            submittedAtStart = submitted
            lastSubmitted = submitted
            updates = 0
            maxGapNs = 0
            return null
        }
        updates++
        maxGapNs = maxOf(maxGapNs, nowNs - lastNs)
        lastNs = nowNs
        lastSubmitted = submitted
        val elapsed = nowNs - startedNs
        if (elapsed < 5_000_000_000L) return null
        val line = "Surface: generation=$ownerGeneration windowMs=${elapsed / 1_000_000} " +
            "textureUpdates=$updates submissions=${submitted - submittedAtStart} maxUpdateGapMs=${maxGapNs / 1_000_000}"
        startedNs = nowNs
        submittedAtStart = submitted
        updates = 0
        maxGapNs = 0
        return line
    }
}
