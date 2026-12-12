package com.shilapi.xcertplay.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoOutputBatchTest {
    @Test fun failedReplacementRetiresOldIndexAndLeavesCodecTeardownToReclaimNewIndex() {
        val released = mutableListOf<Int>()
        val batch = VideoOutputBatch { index, _, _, _, _ ->
            released.add(index)
            throw IllegalStateException("release failed; owner must tear down codec")
        }
        batch.offer(2, 100, 0, 10)
        try { batch.offer(4, 200, 0, 10) } catch (_: IllegalStateException) { }
        batch.finish(false)
        assertEquals(listOf(2), released)
    }

    @Test fun burstReleasesOldDecodedPicturesAndRendersOnlyNewestWithItsMetadata() {
        val released = mutableListOf<String>()
        val batch = VideoOutputBatch { index, pts, flags, bytes, render ->
            released.add("$index/$pts/$flags/$bytes/$render")
        }
        assertFalse(batch.offer(2, 100L, 0, 200))
        assertTrue(batch.offer(4, 200L, 1, 400))
        assertTrue(batch.offer(6, 300L, 0, 600))
        batch.finish(true)
        batch.finish(true)
        assertEquals(listOf("2/100/0/200/false", "4/200/1/400/false", "6/300/0/600/true"), released)
    }

    @Test fun isolatedFrameIsRenderedAtEndOfSamePassAndNeverRetainedForNextPass() {
        val released = mutableListOf<Pair<Int, Boolean>>()
        val batch = VideoOutputBatch { index, _, _, _, render -> released.add(index to render) }
        batch.offer(0, 1, 0, 10)
        batch.finish(true)
        batch.offer(0, 2, 0, 20)
        batch.finish(true)
        assertEquals(listOf(0 to true, 0 to true), released)
    }

    @Test fun shutdownReleasesHeldBufferWithoutRenderingAndFailureIsNotRetried() {
        val released = mutableListOf<Boolean>()
        val batch = VideoOutputBatch { _, _, _, _, render -> released.add(render) }
        batch.offer(0, 1, 0, 10)
        batch.finish(false)
        assertEquals(listOf(false), released)
        var calls = 0
        val failing = VideoOutputBatch { _, _, _, _, _ -> calls++; throw IllegalStateException("codec closed") }
        failing.offer(1, 2, 0, 10)
        try { failing.finish(true) } catch (_: IllegalStateException) { }
        failing.finish(false)
        assertEquals(1, calls)
    }

    @Test fun thePictureBeforeTheNewestIsShownFirstWhenThePolicyAllowsIt() {
        val released = mutableListOf<String>()
        val asked = mutableListOf<Long>()
        val batch = VideoOutputBatch({ pts -> asked.add(pts); true }) { index, pts, flags, bytes, render ->
            released.add("$index/$pts/$flags/$bytes/$render")
        }
        assertFalse(batch.offer(2, 100L, 0, 200))
        assertFalse("the predecessor is held, not discarded", batch.offer(4, 200L, 1, 400))
        assertTrue(released.isEmpty())
        assertFalse(batch.finish(true))
        assertEquals(listOf(100L), asked)
        assertEquals(listOf("2/100/0/200/true", "4/200/1/400/true"), released)
        assertFalse(batch.finish(true))
        assertEquals(2, released.size)
    }

    @Test fun aPassNeverQueuesMoreThanTwoPicturesAndDiscardsTheOldestFirst() {
        val released = mutableListOf<Pair<Int, Boolean>>()
        val batch = VideoOutputBatch({ true }) { index, _, _, _, render -> released.add(index to render) }
        assertFalse(batch.offer(1, 10, 0, 1))
        assertFalse(batch.offer(2, 20, 0, 1))
        assertTrue(batch.offer(3, 30, 0, 1))
        assertTrue(batch.offer(4, 40, 0, 1))
        assertEquals(listOf(1 to false, 2 to false), released)
        assertFalse(batch.finish(true))
        assertEquals(listOf(1 to false, 2 to false, 3 to true, 4 to true), released)
    }

    @Test fun aRefusedPredecessorIsReturnedUnrenderedAndCountedAsSuperseded() {
        val released = mutableListOf<Pair<Int, Boolean>>()
        val batch = VideoOutputBatch({ false }) { index, _, _, _, render -> released.add(index to render) }
        batch.offer(1, 10, 0, 1)
        batch.offer(2, 20, 0, 1)
        assertTrue(batch.finish(true))
        assertEquals(listOf(1 to false, 2 to true), released)
    }

    @Test fun anIsolatedPictureNeverConsultsThePolicy() {
        var asked = 0
        val released = mutableListOf<Pair<Int, Boolean>>()
        val batch = VideoOutputBatch({ asked++; true }) { index, _, _, _, render -> released.add(index to render) }
        batch.offer(7, 10, 0, 1)
        assertFalse(batch.finish(true))
        assertEquals(0, asked)
        assertEquals(listOf(7 to true), released)
    }

    @Test fun shutdownShowsNeitherHeldPictureAndDoesNotConsultThePolicy() {
        var asked = 0
        val released = mutableListOf<Pair<Int, Boolean>>()
        val batch = VideoOutputBatch({ asked++; true }) { index, _, _, _, render -> released.add(index to render) }
        batch.offer(1, 10, 0, 1)
        batch.offer(2, 20, 0, 1)
        assertFalse("a pass cut short supersedes nothing", batch.finish(false))
        assertEquals(0, asked)
        assertEquals(listOf(1 to false, 2 to false), released)
    }

    @Test fun aFailedReleaseLeavesEveryOtherHeldIndexToCodecTeardown() {
        val attempted = mutableListOf<Int>()
        val batch = VideoOutputBatch({ true }) { index, _, _, _, _ ->
            attempted.add(index)
            throw IllegalStateException("codec closed")
        }
        batch.offer(1, 10, 0, 1)
        batch.offer(2, 20, 0, 1)
        try { batch.offer(3, 30, 0, 1) } catch (_: IllegalStateException) { }
        assertFalse(batch.finish(false))
        assertEquals("index 1 failed once; 2 and 3 are never released by the batch", listOf(1), attempted)
        batch.offer(5, 50, 0, 1)
        batch.offer(6, 60, 0, 1)
        try { batch.finish(true) } catch (_: IllegalStateException) { }
        batch.finish(false)
        assertEquals(listOf(1, 5), attempted)
    }
}
