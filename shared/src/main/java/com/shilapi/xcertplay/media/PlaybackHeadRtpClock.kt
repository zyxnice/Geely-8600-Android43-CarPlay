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

/**
 * Maps the frames accepted by one AudioTrack back to their RTP positions. Guarded by its caller.
 *
 * [sampleRate] lets the clock follow the output path while the head stands still; zero leaves it unaware
 * of time (the head less the latency, nothing more).
 */
internal class PlaybackHeadRtpClock(private val sampleRate: Int = 0) {
    private class Span(val firstFrame: Long, val firstSample: Long, var endFrame: Long)

    /** A head value and the earliest moment it was seen. */
    private class Seen(val atNs: Long, val frames: Long)

    private val spans = ArrayDeque<Span>()
    private val seen = ArrayDeque<Seen>()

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
     * [outputLatencyFrames] is how long a frame takes from the head to the ear (zero keeps the raw head). The
     * audible position never moves backwards: a larger latency reading holds it until the head catches up.
     *
     * What is audible at [nowNs] is what the head showed one output path earlier. While the head runs that is
     * the head less the latency. Once the head stops (the buffer ran dry, the track was paused) the frames
     * already taken keep coming out, so each head value seen earlier is credited with the time since it was
     * seen: after one output path the audible position has reached it, and it never passes the head. A
     * resumed head therefore does not walk the position through a tail that was heard during the stall.
     * This assumes the output path keeps running after the head stops; if the device itself has stopped, the
     * answer is early by at most the latency. Without [nowNs] only the subtraction is applied.
     */
    fun advance(rawHead: Int, outputLatencyFrames: Int = 0, nowNs: Long? = null) {
        val written = spans.peekLast()?.endFrame ?: return
        // The unsigned head and the committed write count are within one AudioTrack buffer.
        // Signed subtraction across the 32-bit rollover recovers their small difference.
        val head = written + (rawHead - written.toInt()).toLong()
        playedFrames = head.coerceIn(playedFrames, written)
        val latency = outputLatencyFrames.coerceAtLeast(0)
        var audible = maxOf(audibleFrames, playedFrames - latency)
        if (nowNs != null && sampleRate > 0) {
            if (seen.isEmpty() || seen.last.frames != playedFrames) seen.addLast(Seen(nowNs, playedFrames))
            for (earlier in seen) {
                val stillOnItsWay = (latency - framesIn(nowNs - earlier.atNs)).coerceAtLeast(0)
                audible = maxOf(audible, earlier.frames - stillOnItsWay)
            }
            // An entry is superseded once a later one has fully come out; a few entries cover any stall.
            while (seen.size > 1 && (seen.size > MAX_SEEN || framesIn(nowNs - secondSeenAtNs()) >= latency)) seen.removeFirst()
        }
        audibleFrames = audible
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

    private fun secondSeenAtNs(): Long = seen.iterator().let { it.next(); it.next().atNs }

    /** Frames the output path passes in [elapsedNs]; a stall is credited no further than a minute. */
    private fun framesIn(elapsedNs: Long): Long =
        if (elapsedNs <= 0) 0 else elapsedNs.coerceAtMost(MAX_CREDIT_NS) * sampleRate / 1_000_000_000L

    companion object {
        private const val RTP_MASK = 0xffff_ffffL
        private const val MAX_SEEN = 8
        private const val MAX_CREDIT_NS = 60_000_000_000L

        /** Reverse sampleTimestampUs, which truncates to whole microseconds on codec input. */
        fun sampleFromPts(ptsUs: Long, sampleRate: Int): Long =
            (ptsUs * sampleRate + 500_000L) / 1_000_000L
    }
}
