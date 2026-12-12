package com.shilapi.xcertplay.media

/**
 * H53's API 18 mixer normally requires a FULL track before it takes the first frame. Keep only
 * the first contiguous PCM burst on the renderer thread so that, if the next burst is late,
 * we can put zeros BEFORE the music. Those frames occupy the mixer while the next batch arrives.
 * Never pad between music samples, on resume, or when the track fills normally.
 */
internal class H53AacStartup private constructor() {
    // Allocated on first PCM, never on SETUP or the network thread.
    private val pcm by lazy(LazyThreadSafetyMode.NONE) { ByteArray(CAPACITY_BYTES) }
    private var size = 0
    private var firstSample = 0L
    private var lastPcmNs = 0L
    private var firstReceiveNs: Long? = null

    fun received(atNs: Long) {
        if (firstReceiveNs == null) firstReceiveNs = atNs
    }

    /** False means drain the saved range unchanged, then pass this block through the usual writer. */
    fun hold(data: ByteArray, offset: Int, length: Int, sample: Long, nowNs: Long): Boolean {
        if (length <= 0 || length % FRAME_BYTES != 0 || length >= CAPACITY_BYTES - size) return false
        if (size == 0) {
            firstSample = sample
        } else if ((sample - firstSample - size / FRAME_BYTES).toInt() != 0) {
            return false // RTP discontinuity, allowing for 32-bit wrap
        }
        data.copyInto(pcm, size, offset, offset + length)
        size += length
        lastPcmNs = nowNs
        return true
    }

    /** Called only when the input queue is empty, after draining available decoder output. */
    fun readyInGap(nowNs: Long, lastArrivalNs: Long): Boolean {
        val first = firstReceiveNs ?: return false
        return size >= MIN_BURST_BYTES && nowNs - first >= SLOW_START_NS &&
            nowNs - lastPcmNs >= GAP_NS && nowNs - lastArrivalNs >= GAP_NS
    }

    // Hand smaller bursts to the existing native fill path before the next batch. A short
    // clip below the user's start setting retains the original bounded tail wait.
    fun passThroughDue(nowNs: Long, tailWaitNs: Long): Boolean =
        size in 1 until MIN_BURST_BYTES &&
            nowNs - lastPcmNs >= if (size >= START_BYTES) PASS_THROUGH_NS else tailWaitNs

    /** Called once after detaching from the renderer. Only real PCM gets an RTP mapping. */
    fun drain(prime: Boolean, write: (ByteArray, Int, Int, Long?) -> Unit) {
        if (size == 0) return
        val prefix = if (prime && size >= MIN_BURST_BYTES) CAPACITY_BYTES - size else 0
        // The unused end of this fresh array is still zero. No moving or copying the music.
        // Keep each write bounded to one AAC block even if the device rejects a write.
        var offset = 0
        while (offset < prefix) {
            val count = minOf(BLOCK_BYTES, prefix - offset)
            write(pcm, size + offset, count, null)
            offset += count
        }
        offset = 0
        while (offset < size) {
            val count = minOf(BLOCK_BYTES, size - offset)
            write(pcm, offset, count, (firstSample + offset / FRAME_BYTES) and 0xffff_ffffL)
            offset += count
        }
    }

    companion object {
        private const val FRAME_BYTES = 4 // stereo PCM16, 48 kHz
        private const val BLOCK_BYTES = 1024 * FRAME_BYTES
        private const val START_BYTES = 14_400 * FRAME_BYTES
        private const val CAPACITY_BYTES = 24_960 * FRAME_BYTES
        // API 18 trials showed that padding a 17-unit burst could delay music. Require
        // 22 full units (469 ms), limiting the worst possible prefix to 2,432 frames (51 ms).
        private const val MIN_BURST_BYTES = 22 * BLOCK_BYTES
        private const val SLOW_START_NS = 520_000_000L
        private const val PASS_THROUGH_NS = 120_000_000L
        // Two 456 ms gaps with only 8 AAC units between them leave ~35 ms in reserve:
        // 256 + 520 + 8 * 1024 / 48 - 2 * 456. Shorter gaps keep the natural fill path.
        private const val GAP_NS = 256_000_000L

        fun create(h53WirelessAac: Boolean, sdk: Int, media: Boolean, rate: Int, configuredMs: Int,
            measuredFrames: Int, startBytes: Int): H53AacStartup? =
            if (h53WirelessAac && sdk == 18 && media && rate == 48_000 &&
                configuredMs == MediaAudioBuffer.DEFAULT_MILLIS &&
                measuredFrames == CAPACITY_BYTES / FRAME_BYTES && startBytes == START_BYTES
            ) H53AacStartup() else null
    }
}
