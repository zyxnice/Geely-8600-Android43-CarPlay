package com.shilapi.xcertplay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the single-window readiness seam at the real production object (MainVideoReadiness, used by
 * CarPlayHostActivity). Readiness = the CURRENT main-screen session actually rendered a frame; a
 * cumulative lifetime count or screen-stream-active alone must not reveal the projection.
 */
class CarPlayVideoRevealTest {

    @Test fun streamActiveWithoutRenderedFrameDoesNotReveal() {
        val r = MainVideoReadiness()
        assertFalse(r.shouldRevealVideo(mainStreamActive = true))
    }

    @Test fun firstRenderedMainFrameRevealsWhileStreamActive() {
        val r = MainVideoReadiness()
        r.onMainStreamActive(true)
        r.onMainFrameRendered()
        assertTrue(r.shouldRevealVideo(mainStreamActive = true))
    }

    @Test fun renderedFrameButStreamInactiveDoesNotReveal() {
        val r = MainVideoReadiness()
        r.onMainFrameRendered()
        assertFalse(r.shouldRevealVideo(mainStreamActive = false))
    }

    /**
     * PM counterexample (#3): old main stream rendered frames, ends, a NEW main stream becomes active
     * with ZERO new output. A cumulative `count > 0` gate would reveal immediately; the epoch gate
     * must NOT, until the new stream renders its own frame.
     */
    @Test fun newStreamAfterPreviousFramesMustNotRevealUntilItRenders() {
        val r = MainVideoReadiness()
        // previous stream rendered several frames
        r.onMainStreamActive(true)
        repeat(5) { r.onMainFrameRendered() }
        assertTrue(r.shouldRevealVideo(mainStreamActive = true))
        // previous stream ends
        r.onMainStreamActive(false)
        // new stream becomes active but has produced no output yet
        r.onMainStreamActive(true)
        assertFalse("new stream with no frame must not reveal", r.shouldRevealVideo(mainStreamActive = true))
        // new stream finally renders its own frame
        r.onMainFrameRendered()
        assertTrue(r.shouldRevealVideo(mainStreamActive = true))
    }

    /** New generation/session resets readiness (stale controller cannot reveal a new session). */
    @Test fun resetEpochClearsReadiness() {
        val r = MainVideoReadiness()
        r.onMainStreamActive(true)
        r.onMainFrameRendered()
        assertTrue(r.shouldRevealVideo(mainStreamActive = true))
        r.resetEpoch()
        assertFalse(r.shouldRevealVideo(mainStreamActive = true))
    }

    /**
     * PM #4: an active ALT/instrument stream with only historical MAIN frames must NOT reveal the main
     * projection. Here MAIN is inactive (only ALT active); readiness must be false on BOTH layouts.
     */
    @Test fun altStreamActiveWithHistoricalMainFramesDoesNotRevealMain() {
        val r = MainVideoReadiness()
        r.onMainStreamActive(true)
        r.onMainFrameRendered()
        // main stream ends; only an ALT stream remains active (represented by main inactive here)
        r.onMainStreamActive(false)
        assertFalse(r.shouldRevealVideo(mainStreamActive = false))
    }
}
