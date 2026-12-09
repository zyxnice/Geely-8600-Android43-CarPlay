package com.shilapi.xcertplay.media

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The phone asks which RTP sample is playing and lines its picture up with the answer. The answer used to be
 * the AudioTrack playback head: what the mixer has TAKEN, not what has left the device. Whatever the output
 * path below the track takes, the sound was that much later than the phone was told.
 *
 * These tests use the production clock and the production latency reader with a real (Robolectric)
 * AudioTrack. The figures of the first test are the H53's: 48 kHz, a 24,960-frame (520 ms) track.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AudibleFeedbackPositionTest {
    private val rate = 48_000
    private val h53TrackFrames = 24_960

    private fun track(): AudioTrack {
        @Suppress("DEPRECATION")
        return AudioTrack(AudioManager.STREAM_MUSIC, rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
            h53TrackFrames * 4, AudioTrack.MODE_STREAM)
    }

    @Test fun thePhoneIsToldTheSampleThatIsAudibleNotTheOneTheMixerJustTook() {
        val track = track()
        try {
            // The platform's figure for this track: its 520 ms buffer plus 100 ms of output path.
            shadowOf(track).setLatency(620)
            val latency = OutputPathLatency.of(PortableAudio.reportedLatencyMillis(track), h53TrackFrames, rate)
            assertEquals("platform:100ms", latency.note)
            assertEquals(4_800, latency.frames)

            val clock = PlaybackHeadRtpClock()
            clock.recordWrite(0, 96_000, 1_000_000) // two seconds of PCM whose first frame is RTP 1,000,000
            clock.advance(48_000, latency.frames)   // the mixer has taken one second of it
            assertEquals("the raw head is still available for diagnostics", 48_000L, clock.playedFrames)
            assertEquals("what has left the device: one second less 100 ms", 1_000_000L + 48_000 - 4_800, clock.rtpSample())
        } finally { track.release() }
    }

    @Test fun nothingIsReportedAsPlayingUntilTheFirstFrameHasLeftTheOutputPath() {
        val clock = PlaybackHeadRtpClock()
        clock.recordWrite(0, 48_000, 5_000)
        clock.advance(4_800, 4_800)
        assertNull("the head moved, but nothing is audible yet", clock.rtpSample())
        clock.advance(4_801, 4_800)
        assertEquals(5_001L, clock.rtpSample())
    }

    @Test fun anRtpGapIsCrossedWhenItIsHeardNotWhenTheMixerCrossesIt() {
        val clock = PlaybackHeadRtpClock()
        clock.recordWrite(0, 1_024, 1_024)
        clock.recordWrite(1_024, 4_096, 90_000) // packets were lost: the PCM continues, the RTP position jumps
        clock.advance(1_500, 600)               // the head is in the new range, the ear is still in the old one
        assertEquals(1_024L + 900, clock.rtpSample())
        clock.advance(1_624, 600)               // the last old frame is being heard
        assertEquals(1_024L + 1_024, clock.rtpSample())
        clock.advance(1_625, 600)
        assertEquals(90_001L, clock.rtpSample())
    }

    @Test fun theReportedPositionNeverMovesBackwardsWhenTheLatencyReadingChanges() {
        val clock = PlaybackHeadRtpClock()
        clock.recordWrite(0, 96_000, 0)
        clock.advance(20_000, 1_000)
        assertEquals(19_000L, clock.rtpSample())
        clock.advance(20_100, 4_800) // rerouted: a longer output path
        assertEquals("held, not rewound", 19_000L, clock.rtpSample())
        clock.advance(30_000, 4_800)
        assertEquals(25_200L, clock.rtpSample())
        clock.advance(30_000, 0)     // and a shorter one: forward at once
        assertEquals(30_000L, clock.rtpSample())
    }

    @Test fun withNoLatencyTheClockIsTheRawHeadAcrossBothUnsignedWraps() {
        val clock = PlaybackHeadRtpClock()
        val wrap = 1L shl 32
        clock.recordWrite(wrap - 8, 8, wrap - 3)
        clock.recordWrite(wrap, 8, 5)
        clock.advance(-2)
        assertEquals(wrap - 2, clock.playedFrames)
        assertEquals(wrap - 2, clock.audibleFrames)
        assertEquals(3L, clock.rtpSample())
        clock.advance(4, 6) // head past the wrap, ear still before it
        assertEquals(wrap + 4, clock.playedFrames)
        assertEquals(wrap - 2, clock.audibleFrames)
        assertEquals(3L, clock.rtpSample())
        clock.advance(8, 6)
        assertEquals(wrap + 2, clock.audibleFrames)
        assertEquals(7L, clock.rtpSample())
    }

    @Test fun aPlatformFigureIsUsedOnlyWhenItIsCredible() {
        fun of(total: Int?, frames: Int = h53TrackFrames) = OutputPathLatency.of(total, frames, rate)
        assertEquals(OutputPathLatency(0, "unreported"), of(null))
        assertEquals(OutputPathLatency(0, "buffer_unknown:total=620ms"), of(620, frames = -1))
        assertEquals(OutputPathLatency(0, "none:total=520ms,buffer=520ms"), of(520))
        assertEquals(OutputPathLatency(0, "none:total=300ms,buffer=520ms"), of(300))
        assertEquals(OutputPathLatency(48, "platform:1ms"), of(521))
        assertEquals(OutputPathLatency(24_000, "platform:500ms"), of(1_020))
        assertEquals("more than half a second below the track is not believed", OutputPathLatency(0, "implausible:total=1021ms,buffer=520ms"), of(1_021))
        assertEquals(OutputPathLatency(0, "off"), OutputPathLatency.OFF)
    }

    @Test fun theProductionReaderReturnsThePlatformsOwnFigureForTheTrack() {
        val track = track()
        try {
            shadowOf(track).setLatency(587)
            assertEquals(587, PortableAudio.reportedLatencyMillis(track))
            shadowOf(track).setLatency(0)
            assertEquals(0, PortableAudio.reportedLatencyMillis(track))
            assertTrue(OutputPathLatency.of(PortableAudio.reportedLatencyMillis(track), h53TrackFrames, rate).frames == 0)
        } finally { track.release() }
    }
}
