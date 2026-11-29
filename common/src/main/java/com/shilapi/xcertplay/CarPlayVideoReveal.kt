package com.shilapi.xcertplay

/**
 * Single-home-window readiness: tracks whether the CURRENT main-screen session has rendered a usable
 * video frame, so the home-style connection overlay may be replaced by the live projection.
 *
 * Honest readiness (see ADR-0014): "ready" means the main screen decoder has actually rendered at
 * least one output buffer to its surface (MediaCodec.releaseOutputBuffer(render = true)) DURING THE
 * CURRENT readiness epoch. It is strictly stronger than, and must never be substituted by:
 *  - RunningControl (control channel only),
 *  - screen-stream-active (CarPlayMediaEngine.startScreenStream calls sink.onScreenStreamActive(type,
 *    true) at stream setup, BEFORE any frame),
 *  - a cumulative lifetime frame count (AndroidMediaSink.mainScreenSubmittedFrameCount() is a
 *    diagnostic counter that never resets across stream/surface replacement — using `> 0` would
 *    wrongly reveal a NEW stream that has produced no frame yet), or
 *  - any timer / fake status.
 *
 * Epoch reset: a new session/generation, or the main stream going inactive, clears readiness so the
 * next main stream must render its own frame before the projection is revealed. Only the MAIN screen
 * stream counts — an active ALT/instrument stream must never reveal the main projection.
 *
 * Evidence limit: API 18 has no SurfaceFlinger actualPresentTime, so "rendered" means the decoder
 * released the buffer to the surface for composition (render = true), not a per-pixel on-screen
 * present proof. Decode also requires a surface (AndroidMediaSink drops frames when
 * outputSurface == null, "no_surface"), so a usable frame cannot exist without the host's attached
 * TextureView — hence the single-window design keeps that TextureView under the shared home UI.
 *
 * Instance-per-activity, mutated on the main thread (host UI thread). Callbacks that arrive from
 * decode threads are posted to the main thread with a generation guard before reaching this object.
 */
internal class MainVideoReadiness {
    private var renderedThisEpoch = false

    /** New controller session or generation change: require a fresh main-screen frame. */
    fun resetEpoch() {
        renderedThisEpoch = false
    }

    /** Main screen stream active/inactive transition. Going inactive clears readiness (counterexample:
     * old stream rendered frames, ends, new stream becomes active with zero output — must not reveal). */
    fun onMainStreamActive(active: Boolean) {
        if (!active) renderedThisEpoch = false
    }

    /** The current session's main screen actually rendered a frame to the surface. */
    fun onMainFrameRendered() {
        renderedThisEpoch = true
    }

    /**
     * Adopting an already-running session that has rendered video: seed readiness to avoid a brief
     * overlay flash. The cumulative frame count is a valid signal HERE because the SAME session is
     * continuing (not a new stream reusing old frames, which is the counterexample resetEpoch guards).
     */
    fun seed(rendered: Boolean) {
        renderedThisEpoch = rendered
    }

    /**
     * @param mainStreamActive whether the MAIN screen stream is currently active.
     * @return true only when the MAIN stream is active AND a MAIN frame rendered in the current epoch.
     *         Both the wide and compact layouts use this same MAIN-only readiness.
     */
    fun shouldRevealVideo(mainStreamActive: Boolean): Boolean =
        mainStreamActive && renderedThisEpoch

    /** For tests/diagnostics. */
    fun isMainFrameRenderedThisEpoch(): Boolean = renderedThisEpoch
}
