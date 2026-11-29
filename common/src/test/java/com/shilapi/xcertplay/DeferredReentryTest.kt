package com.shilapi.xcertplay

import com.shilapi.xcertplay.DeferredReentry.Action
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Decision table for the single-home-window deferred-entry rule (ADR-0014). The Activity applies the
 * returned action; these cases pin the PM-reviewed behaviours so a refactor cannot silently regress the
 * "defer while an overlay is open, enter exactly once on close, never force an explicit-home user back,
 * never foreground from a paused home, never enter a replaced session" contract.
 */
class DeferredReentryTest {
    private fun decide(
        live: Boolean,
        overlay: Boolean,
        armed: Boolean,
        ready: Boolean,
        resumed: Boolean = true,
        sessionCurrent: Boolean = true,
    ) = DeferredReentry.decide(
        liveSession = live,
        overlayOpen = overlay,
        armed = armed,
        videoReady = ready,
        resumed = resumed,
        armedSessionStillCurrent = sessionCurrent,
    )

    @Test fun readyWhileSettingsOpenArmsButDoesNotEnter() {
        // Video becomes ready while settings/picker overlay a live session: arm, stay on the overlay.
        assertEquals(Action.ARM, decide(live = true, overlay = true, armed = false, ready = true))
    }

    @Test fun closingOverlayWhileReadyEntersOnce() {
        // Overlay closed (plain home) + armed + current session ready + foreground => enter exactly once.
        assertEquals(Action.ENTER, decide(live = true, overlay = false, armed = true, ready = true))
    }

    @Test fun afterEnteringTheArmIsConsumedSoResumeDoesNotReenter() {
        // The Activity clears `armed` on ENTER; a subsequent resume (not armed) must not auto-reenter
        // even though the session is still live and ready.
        assertEquals(Action.NONE, decide(live = true, overlay = false, armed = false, ready = true))
    }

    @Test fun cancelledSessionWithLateReadyDisarms() {
        // Cancel/stop invalidates a pending entry: no live session => disarm, never enter on a late ready.
        assertEquals(Action.DISARM, decide(live = false, overlay = false, armed = true, ready = true))
    }

    @Test fun explicitReturnHomeNeverAutoReenters() {
        // User manually back on the plain home (never armed) with a live, ready session: do nothing.
        assertEquals(Action.NONE, decide(live = true, overlay = false, armed = false, ready = false))
    }

    @Test fun armedButNotYetReadyOnClosedOverlayWaits() {
        // Overlay closed and armed but the current session has not rendered yet: wait, do not enter.
        assertEquals(Action.NONE, decide(live = true, overlay = false, armed = true, ready = false))
    }

    @Test fun overlayOverDeadSessionDisarms() {
        // Overlay open but the session died/stopped: a dead session disarms regardless of the overlay.
        assertEquals(Action.DISARM, decide(live = false, overlay = true, armed = true, ready = false))
    }

    @Test fun pausedHomeDoesNotForegroundEvenWhenArmedAndReady() {
        // Backgrounded/paused home: a ready refresh must not steal the foreground; stay armed (NONE).
        assertEquals(Action.NONE, decide(live = true, overlay = false, armed = true, ready = true, resumed = false))
    }

    @Test fun replacedSessionInvalidatesTheArm() {
        // The session that was armed was replaced by a different one: drop the stale request, do not enter.
        assertEquals(Action.DISARM,
            decide(live = true, overlay = false, armed = true, ready = true, sessionCurrent = false))
    }
}
