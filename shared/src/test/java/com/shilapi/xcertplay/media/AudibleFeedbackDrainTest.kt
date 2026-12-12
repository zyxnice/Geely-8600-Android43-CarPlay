package com.shilapi.xcertplay.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The audible position while the playback head is NOT advancing. What the mixer has already taken keeps
 * leaving the output path after the head stops (the buffer ran dry, or the track was paused once it had),
 * so the audible position must reach the end of what was taken and then hold there.
 *
 * The production clock with the figures of the independent review's probe: 48 kHz, 100 ms of output path.
 * There is no sound device here; this is the clock's arithmetic over time, not a measurement.
 */
class AudibleFeedbackDrainTest {
    private val rate = 48_000
    private val latency = 4_800 // 100 ms
    private val ms = 1_000_000L

    @Test fun afterTheHeadStopsTheTailBecomesAudibleAndThenThePositionHolds() {
        val clock = PlaybackHeadRtpClock(rate)
        val stopped = 10_000 * ms
        clock.recordWrite(0, 48_000, 1_000_000)
        clock.advance(48_000, latency, stopped) // everything written has been taken by the mixer
        assertEquals("100 ms of it is still on its way out", 1_043_200L, clock.rtpSample())
        clock.advance(48_000, latency, stopped + 50 * ms)
        assertEquals("half of the tail has been heard", 1_045_600L, clock.rtpSample())
        clock.advance(48_000, latency, stopped + 100 * ms)
        assertEquals("the last frame has been heard", 1_048_000L, clock.rtpSample())
        for (later in listOf(101L, 2_000L, 60_000L)) {
            clock.advance(48_000, latency, stopped + later * ms)
            assertEquals("never past what was taken (+$later ms)", 1_048_000L, clock.rtpSample())
            assertEquals(48_000L, clock.audibleFrames)
        }
    }

    @Test fun aNewRangeAfterALongStallIsNotReportedThroughTheOldTail() {
        val clock = PlaybackHeadRtpClock(rate)
        val stopped = 10_000 * ms
        clock.recordWrite(0, 48_000, 1_000_000)
        clock.advance(48_000, latency, stopped)
        val resumed = stopped + 3_000 * ms
        // A new RTP range is written; the writer reads the head, which has not moved yet.
        assertEquals(true, clock.recordWrite(48_000, 9_600, 5_000_000))
        clock.advance(48_000, latency, resumed)
        assertEquals("the old range was heard to its end long ago", 1_048_000L, clock.rtpSample())
        clock.advance(50_400, latency, resumed + 50 * ms)
        assertEquals("50 ms of the new range has been taken, none of it is audible yet", 1_048_000L, clock.rtpSample())
        clock.advance(52_800, latency, resumed + 100 * ms)
        assertEquals(1_048_000L, clock.rtpSample())
        clock.advance(52_801, latency, resumed + 100 * ms + 20_834)
        assertEquals("the first frame of the new range is heard one output path after it was taken", 5_000_001L, clock.rtpSample())
        clock.advance(57_600, latency, resumed + 200 * ms)
        assertEquals(5_000_000L + 4_800, clock.rtpSample())
    }

    @Test fun aStallNobodyAskedAboutIsCreditedFromTheMomentItWasSeenToBegin() {
        val clock = PlaybackHeadRtpClock(rate)
        val stopped = 10_000 * ms
        clock.recordWrite(0, 48_000, 1_000_000)
        clock.advance(48_000, latency, stopped) // the renderer saw the buffer run dry and paused the track
        // No feedback during the stall. The same RTP range simply continues 400 ms later.
        assertEquals(false, clock.recordWrite(48_000, 9_600, 1_048_000))
        clock.advance(48_960, latency, stopped + 420 * ms) // 20 ms into the refill
        assertEquals("everything before the stall has been heard; the refill has not come out yet",
            1_048_000L, clock.rtpSample())
        clock.advance(48_000 + 9_600, latency, stopped + 600 * ms)
        assertEquals(1_048_000L + 9_600 - 4_800, clock.rtpSample())
    }

    @Test fun aStallShorterThanTheOutputPathIsCreditedOnlyForTheTimeThatPassed() {
        val clock = PlaybackHeadRtpClock(rate)
        val stopped = 10_000 * ms
        clock.recordWrite(0, 48_000, 1_000_000)
        clock.advance(48_000, latency, stopped)
        clock.recordWrite(48_000, 9_600, 1_048_000)
        // The head stood still for 40 ms and has since run for 10 ms.
        clock.advance(48_480, latency, stopped + 50 * ms)
        assertEquals("what the head showed 100 ms ago: 50 ms before it stopped", 1_048_000L - 2_400, clock.rtpSample())
    }

    @Test fun whileTheHeadKeepsMovingTheAnswerIsStillTheHeadLessTheOutputPath() {
        val clock = PlaybackHeadRtpClock(rate)
        var now = 10_000 * ms
        clock.recordWrite(0, 480_000, 1_000_000)
        var head = 9_600
        repeat(40) {
            clock.advance(head, latency, now)
            assertEquals(1_000_000L + head - latency, clock.rtpSample())
            head += 9_600      // 200 ms of audio
            now += 200 * ms    // in 200 ms
        }
    }

    @Test fun withoutAnOutputPathFigureTimeChangesNothing() {
        val clock = PlaybackHeadRtpClock(rate)
        clock.recordWrite(0, 48_000, 1_000_000)
        clock.advance(24_000, 0, 10_000 * ms)
        assertEquals(1_024_000L, clock.rtpSample())
        clock.advance(24_000, 0, 70_000 * ms)
        assertEquals("the raw head, exactly as on 51", 1_024_000L, clock.rtpSample())
    }

    @Test fun nothingIsAudibleBeforeTheFirstFrameCouldHaveLeftEvenIfTheHeadThenStalls() {
        val clock = PlaybackHeadRtpClock(rate)
        clock.recordWrite(0, 2_400, 1_000_000)
        clock.advance(2_400, latency, 10_000 * ms) // a 50 ms burst, all taken, then nothing more
        assertNull(clock.rtpSample())
        clock.advance(2_400, latency, 10_000 * ms + 60 * ms)
        assertEquals("10 ms of it is out", 1_000_480L, clock.rtpSample())
        clock.advance(2_400, latency, 10_000 * ms + 500 * ms)
        assertEquals(1_002_400L, clock.rtpSample())
    }

    @Test fun aClockThatIsNeverToldTheTimeKeepsTheSimpleSubtraction() {
        val clock = PlaybackHeadRtpClock(rate)
        clock.recordWrite(0, 48_000, 1_000_000)
        clock.advance(48_000, latency)
        clock.advance(48_000, latency)
        assertEquals(1_043_200L, clock.rtpSample())
    }
}
