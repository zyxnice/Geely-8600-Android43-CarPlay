package com.shilapi.xcertplay.media

import java.util.ArrayDeque

/**
 * What the platform itself reports about the output path BELOW one AudioTrack (mixer, HAL, amplifier): the
 * time between the mixer taking a frame from the track and that frame leaving the device. The playback head
 * counts the former; the phone is told the latter (see [PlaybackHeadRtpClock.advance]).
 *
 * This is the device's own figure, read per track; it is not a tuned constant. The hidden
 * `AudioTrack.getLatency()` (present on API 18) is the output latency plus the track's own buffer, so the
 * buffer is taken off again. A device that reports nothing, less than its buffer, or more than [MAX_MILLIS]
 * contributes zero and says why in [note]; whatever the amplifier adds beyond the platform's figure is not
 * known here and stays a matter for physical measurement.
 */
internal data class OutputPathLatency(val frames: Int, val note: String) {
    companion object {
        /** A media output path does not plausibly take longer; a larger reading is treated as unreliable. */
        const val MAX_MILLIS = 500
        val OFF = OutputPathLatency(0, "off")

        fun of(reportedTotalMillis: Int?, bufferFrames: Int, sampleRate: Int): OutputPathLatency {
            if (reportedTotalMillis == null) return OutputPathLatency(0, "unreported")
            if (bufferFrames <= 0 || sampleRate <= 0) return OutputPathLatency(0, "buffer_unknown:total=${reportedTotalMillis}ms")
            val bufferMillis = bufferFrames * 1000L / sampleRate
            val below = reportedTotalMillis - bufferMillis
            return when {
                below <= 0 -> OutputPathLatency(0, "none:total=${reportedTotalMillis}ms,buffer=${bufferMillis}ms")
                below > MAX_MILLIS -> OutputPathLatency(0, "implausible:total=${reportedTotalMillis}ms,buffer=${bufferMillis}ms")
                else -> OutputPathLatency((below * sampleRate / 1000).toInt(), "platform:${below}ms")
            }
        }
    }
}

/** Maps the frames accepted by one AudioTrack back to their RTP positions. Guarded by its caller. */
internal class PlaybackHeadRtpClock {
    private class Span(val firstFrame: Long, val firstSample: Long, var endFrame: Long)

    private val spans = ArrayDeque<Span>()

    /** Frames the mixer has taken from the track: the raw playback head, unwrapped. */
    var playedFrames = 0L
        private set

    /** Frames that have left the output path: [playedFrames] less the platform's latency below the track. */
    var audibleFrames = 0L
        private set

    /** Adjacent PCM and RTP ranges merge. A discontinuity needs a fresh head read to prune history. */
    fun recordWrite(firstFrame: Long, frameCount: Int, firstSample: Long): Boolean {
        val last = spans.peekLast()
        if (last != null && last.endFrame == firstFrame &&
            ((last.firstSample + firstFrame - last.firstFrame) and RTP_MASK) == (firstSample and RTP_MASK)
        ) {
            last.endFrame += frameCount
            return false
        }
        spans.addLast(Span(firstFrame, firstSample, firstFrame + frameCount))
        return last != null
    }

    /**
     * [outputLatencyFrames] is how far the audible position trails the head (zero keeps the raw head). The
     * audible position never moves backwards: a larger latency reading holds it until the head catches up.
     */
    fun advance(rawHead: Int, outputLatencyFrames: Int = 0) {
        val written = spans.peekLast()?.endFrame ?: return
        // The unsigned head and the committed write count are within one AudioTrack buffer.
        // Signed subtraction across the 32-bit rollover recovers their small difference.
        val head = written + (rawHead - written.toInt()).toLong()
        playedFrames = head.coerceIn(playedFrames, written)
        audibleFrames = maxOf(audibleFrames, playedFrames - outputLatencyFrames.coerceAtLeast(0))
        // At the boundary the last old frame has played, even if a new range is being prebuffered. A range
        // is kept until the AUDIBLE position has left it, which is later than the head leaving it.
        while (spans.size > 1 && audibleFrames > spans.first.endFrame) spans.removeFirst()
    }

    /** The RTP position that is audible now, or null while nothing of the oldest range has been heard yet. */
    fun rtpSample(): Long? {
        val span = spans.peekFirst() ?: return null
        if (audibleFrames <= span.firstFrame) return null
        return (span.firstSample + audibleFrames - span.firstFrame) and RTP_MASK
    }

    companion object {
        private const val RTP_MASK = 0xffff_ffffL

        /** Reverse sampleTimestampUs, which truncates to whole microseconds on codec input. */
        fun sampleFromPts(ptsUs: Long, sampleRate: Int): Long =
            (ptsUs * sampleRate + 500_000L) / 1_000_000L
    }
}
