package com.shilapi.xcertplay

/**
 * Single-home-window deferred-entry decision (NOTES.md / ADR-0014): when the CURRENT session becomes
 * genuinely video-ready while settings or the phone picker are open, wait until they close and THEN enter
 * CarPlay exactly once; never force a user who explicitly returned to a plain home (no overlay, not
 * armed) back into projection; a stopped/replaced session invalidates any pending entry; and a
 * paused/background home never steals the foreground.
 *
 * Pure decision over the current host/home state so it is deterministically testable; the Activity
 * applies the resulting action, owns the one-shot (clearing `armed` on ENTER) and records which session
 * an arm belongs to (so [armedSessionStillCurrent] can reject an entry into a different session).
 */
internal object DeferredReentry {
    enum class Action { ARM, DISARM, ENTER, NONE }

    /**
     * @param liveSession a session exists and is not stopping.
     * @param overlayOpen settings, the phone picker or the 诊断说明 pane is currently open over the home.
     * @param armed a deferred entry was previously armed (an overlay was open over a live session).
     * @param videoReady the current session's main stream has rendered a usable frame.
     * @param resumed the home Activity is in the foreground (resumed); a paused/background home must not
     *   foreground projection on a refresh.
     * @param armedSessionStillCurrent the session that was live when armed is still the current session;
     *   false means the session was replaced, so the old deferred request must not enter the new one.
     */
    fun decide(
        liveSession: Boolean,
        overlayOpen: Boolean,
        armed: Boolean,
        videoReady: Boolean,
        resumed: Boolean,
        armedSessionStillCurrent: Boolean,
    ): Action = when {
        !liveSession -> Action.DISARM                              // cancel/stop/no session invalidates
        overlayOpen -> Action.ARM                                  // keep waiting while settings/picker are open
        armed && !armedSessionStillCurrent -> Action.DISARM        // session replaced => drop the stale request
        armed && videoReady && resumed -> Action.ENTER             // overlay closed + ready + foreground => enter once
        else -> Action.NONE                                        // not armed (explicit home), not ready, or paused
    }
}
