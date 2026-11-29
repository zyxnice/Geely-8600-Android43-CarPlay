package com.shilapi.xcertplay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decision table for the readiness-gated window chrome (right-card in-place work / ADR-0014). Pins the
 * fix for the red-marked SDK18 evidence: the host must NOT go fullscreen / hide the OEM status & climate
 * bars until the CURRENT session has a real MAIN picture.
 *
 * LIMIT (honest): this proves the POLICY deterministically, including the SDK<20 legacy branch the car
 * (SDK18) actually runs, which a modern-SDK Robolectric run cannot exercise for physical bar visibility.
 * Whether the OEM bars physically stay/disappear on the real head unit must be verified on the vehicle by
 * the coordinator; this test does not claim physical validation.
 */
class CarPlayWindowChromeTest {
    @Test fun preReadyNeverProjectsOrHidesBars() {
        // Connecting / unlock / failure / retry: not video-ready => keep OEM bars, no fullscreen.
        assertFalse("no early legacy fullscreen", CarPlayWindowChrome.legacyFullscreen(videoReady = false))
        assertFalse("keep status bar pre-ready even if configured hidden",
            CarPlayWindowChrome.hideStatusBar(videoReady = false, hideTopConfigured = true))
        assertFalse("keep nav/climate bar pre-ready even if configured hidden",
            CarPlayWindowChrome.hideNavigationBar(videoReady = false, hideBottomConfigured = true))
        assertFalse("not projecting pre-ready", CarPlayWindowChrome.projecting(videoReady = false))
    }

    @Test fun readyProjectsAndHonoursTheConfiguredBarPreferences() {
        // A real current-session MAIN frame => projection may claim the screen per the user's bar config.
        assertTrue("legacy fullscreen only once ready", CarPlayWindowChrome.legacyFullscreen(videoReady = true))
        assertTrue("projecting once ready", CarPlayWindowChrome.projecting(videoReady = true))
        assertTrue("hide status when ready + configured",
            CarPlayWindowChrome.hideStatusBar(videoReady = true, hideTopConfigured = true))
        assertTrue("hide nav when ready + configured",
            CarPlayWindowChrome.hideNavigationBar(videoReady = true, hideBottomConfigured = true))
    }

    @Test fun readyStillRespectsUserChoosingToKeepABar() {
        // If the user configured a bar shown, readiness must not force-hide it.
        assertFalse("ready but top configured shown stays shown",
            CarPlayWindowChrome.hideStatusBar(videoReady = true, hideTopConfigured = false))
        assertFalse("ready but bottom configured shown stays shown",
            CarPlayWindowChrome.hideNavigationBar(videoReady = true, hideBottomConfigured = false))
    }
}
