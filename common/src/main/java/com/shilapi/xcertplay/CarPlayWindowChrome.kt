package com.shilapi.xcertplay

/**
 * Pure window-chrome policy for the projection host (ADR-0014, right-card in-place work).
 *
 * The red-marked SDK18 evidence showed the host going fullscreen and hiding the OEM status / climate
 * bars the moment it was shown — before any usable video, during connecting/failure. That is wrong: the
 * projection may only claim the whole screen (hide the OEM bars) once the CURRENT session has actually
 * submitted a usable MAIN picture. Until then the host must keep the OEM bars visible so the connection
 * experience reads as part of the home, not an early fullscreen takeover.
 *
 * "Ready" here is the sink's honest current-epoch MAIN readiness (a real `releaseOutputBuffer(render=true)`
 * for the current main stream) — NOT stream-active, NOT a timer, NOT a cumulative frame count. Submission
 * to the surface is not SurfaceFlinger `actualPresentTime` (API18 has none), but it is a real decoded
 * picture handed to the surface, which is the strongest honest signal available on this platform.
 *
 * Kept as a pure function so the gate is deterministically unit-testable, including the SDK<20 (the car is
 * SDK18) legacy path that a modern-SDK Robolectric run cannot exercise for physical bar visibility.
 */
internal object CarPlayWindowChrome {
    /** The projection may hide the OEM bars / go fullscreen only when the current session is video-ready. */
    fun projecting(videoReady: Boolean): Boolean = videoReady

    /** SDK<20 legacy path: add FLAG_FULLSCREEN + hide system UI only once projecting. */
    fun legacyFullscreen(videoReady: Boolean): Boolean = projecting(videoReady)

    /** SDK>=20 path: hide the status bar only when projecting AND the user configured the top bar hidden. */
    fun hideStatusBar(videoReady: Boolean, hideTopConfigured: Boolean): Boolean =
        projecting(videoReady) && hideTopConfigured

    /** SDK>=20 path: hide the navigation bar only when projecting AND the bottom bar is configured hidden. */
    fun hideNavigationBar(videoReady: Boolean, hideBottomConfigured: Boolean): Boolean =
        projecting(videoReady) && hideBottomConfigured
}
