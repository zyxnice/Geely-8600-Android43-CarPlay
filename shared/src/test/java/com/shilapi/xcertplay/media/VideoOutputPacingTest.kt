package com.shilapi.xcertplay.media

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The predecessor policy against its own stated assumption: a display that takes one queued picture
 * per refresh, in order. Nothing here measures the H53 panel, its compositor or what a viewer sees.
 */
class VideoOutputPacingTest {
    private val period = 17_543_859L // the refresh period SurfaceFlinger reported on the H53 unit
    private fun ptsAt(nowNs: Long, ageNs: Long = 50_000_000L) = (nowNs - ageNs) / 1000

    @Test fun aPairArrivingOnAnIdleDisplayMayBeShownInFull() {
        val pacing = VideoOutputPacing(period)
        val now = 1_000_000_000L
        assertTrue(pacing.mayShowPredecessor(now, ptsAt(now)))
    }

    @Test fun afterAPairTheDisplayIsBusyForTwoRefreshes() {
        val pacing = VideoOutputPacing(period)
        var now = 1_000_000_000L
        assertTrue(pacing.mayShowPredecessor(now, ptsAt(now)))
        pacing.onRendered(now)
        pacing.onRendered(now + 200_000)
        now += 5_000_000
        assertFalse("5 ms later both pictures may still be queued", pacing.mayShowPredecessor(now, ptsAt(now)))
        now = 1_000_000_000L + 2 * period - 1 // the first is taken within one refresh, the second within the next
        assertFalse(pacing.mayShowPredecessor(now, ptsAt(now)))
        now += 1
        assertTrue("two refreshes after the pair the queue is empty whatever the refresh phase",
            pacing.mayShowPredecessor(now, ptsAt(now)))
    }

    @Test fun aSinglePictureKeepsTheDisplayBusyForOneRefresh() {
        val pacing = VideoOutputPacing(period)
        val shown = 2_000_000_000L
        pacing.onRendered(shown)
        assertFalse(pacing.mayShowPredecessor(shown + period - 1, ptsAt(shown)))
        assertTrue(pacing.mayShowPredecessor(shown + period, ptsAt(shown + period)))
    }

    @Test fun picturesArrivingFasterThanTheDisplayNeverEarnAPredecessor() {
        val pacing = VideoOutputPacing(period)
        var now = 3_000_000_000L
        repeat(600) { // ten seconds at 60 pictures a second on a 57 Hz panel
            pacing.onRendered(now)
            now += 16_666_667
            assertFalse(pacing.mayShowPredecessor(now - 1_000_000, ptsAt(now)))
        }
    }

    @Test fun aPredecessorOlderThanTheStaleFrameBoundIsNotShown() {
        val pacing = VideoOutputPacing(period)
        val now = 4_000_000_000L
        assertTrue(pacing.mayShowPredecessor(now, ptsAt(now, VideoOutputPacing.MAX_PICTURE_AGE_NS)))
        assertFalse(pacing.mayShowPredecessor(now, ptsAt(now, VideoOutputPacing.MAX_PICTURE_AGE_NS + 1_000_000)))
    }

    @Test fun aZeroPeriodTurnsThePolicyOff() {
        val pacing = VideoOutputPacing(0)
        assertFalse(pacing.enabled)
        assertEquals(0, pacing.periodMicros)
        assertFalse(pacing.mayShowPredecessor(5_000_000_000L, ptsAt(5_000_000_000L)))
        pacing.onRendered(5_000_000_000L)
        assertFalse(pacing.mayShowPredecessor(9_000_000_000L, ptsAt(9_000_000_000L)))
    }

    @Test fun thePeriodComesOnlyFromARefreshRateAPanelCouldHave() {
        assertEquals(17_543_859L, VideoOutputPacing.periodNs(57.0f))
        assertEquals(16_666_666L, VideoOutputPacing.periodNs(60f))
        for (rate in listOf(null, Float.NaN, 0f, -1f, 29.9f, 120.1f, 1000f, Float.POSITIVE_INFINITY))
            assertEquals("rate=$rate", 0L, VideoOutputPacing.periodNs(rate))
        assertTrue(VideoOutputPacing(VideoOutputPacing.periodNs(57f)).enabled)
        assertEquals(17_543L, VideoOutputPacing(VideoOutputPacing.periodNs(57f)).periodMicros)
    }

    /**
     * Replays decode passes into the real batch and policy in front of a simulated display that takes one
     * queued picture per refresh. Whenever the policy shows a predecessor the simulated queue must
     * already be empty, so the newest picture of that pass is taken at most one refresh later than alone.
     */
    @Test fun aPredecessorIsOnlyEverQueuedBehindAnEmptyDisplayQueue() {
        for (seed in 1L..40L) {
            val random = Random(seed)
            val phase = (random.nextDouble() * period).toLong()
            val pacing = VideoOutputPacing(period)
            val queuedAt = ArrayList<Long>() // submission times, in order
            fun takenBy(now: Long): Int { // pictures the display has taken by `now`
                var taken = 0
                var free = Long.MIN_VALUE
                for (at in queuedAt) {
                    val firstRefresh = phase + ((at - phase) / period + 1) * period // first refresh after queuing
                    val slot = maxOf(firstRefresh, if (free == Long.MIN_VALUE) firstRefresh else free + period)
                    free = slot
                    if (slot <= now) taken++
                }
                return taken
            }
            var now = 10_000_000_000L
            var paced = 0
            repeat(2_000) {
                now += when (random.nextInt(4)) { 0 -> 1_000_000L; 1 -> 5_000_000L; 2 -> 33_000_000L; else -> 70_000_000L }
                val pictures = 1 + random.nextInt(3)
                val passStart = now
                val batch = VideoOutputBatch({ pts ->
                    pacing.mayShowPredecessor(passStart, pts).also { allowed ->
                        if (allowed) {
                            paced++
                            assertEquals("seed=$seed: the display still held a picture", queuedAt.size, takenBy(passStart))
                        }
                    }
                }) { _, _, _, _, render ->
                    if (render) { queuedAt.add(now); pacing.onRendered(now); now += 300_000 }
                }
                repeat(pictures) { batch.offer(it, ptsAt(passStart), 0, 1) }
                batch.finish(true)
            }
            assertTrue("seed=$seed exercised the policy ($paced)", paced > 50)
        }
    }

    /**
     * The arithmetic of the two policies on one fixed arrival pattern: 30 pictures a second where every
     * tenth arrives together with the next. It states what each policy submits, nothing about the panel.
     */
    @Test fun onAPatternOfOccasionalPairsEveryDecodedPictureIsSubmitted() {
        fun submitted(policyPeriod: Long): Pair<Int, Int> {
            val pacing = VideoOutputPacing(policyPeriod)
            var now = 20_000_000_000L
            var decoded = 0
            var rendered = 0
            repeat(300) { pass ->
                val pair = pass % 10 == 9
                now += if (pair) 66_666_667L else 33_333_333L
                val at = now
                val keep: ((Long) -> Boolean)? = if (pacing.enabled) { pts -> pacing.mayShowPredecessor(at, pts) } else null
                val batch = VideoOutputBatch(keep) { _, _, _, _, render ->
                    decoded++
                    if (render) { rendered++; pacing.onRendered(at) }
                }
                repeat(if (pair) 2 else 1) { batch.offer(it, ptsAt(at), 0, 1) }
                batch.finish(true)
            }
            return decoded to rendered
        }
        assertEquals("newest only, as on 51", 330 to 300, submitted(0))
        assertEquals("with the predecessor policy", 330 to 330, submitted(period))
    }
}
