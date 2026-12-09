package com.shilapi.xcertplay.media

/**
 * Decides whether the decoded picture just before the newest one of a dequeue pass may be shown too.
 *
 * It keeps an upper estimate of when the display has taken everything this decoder queued to its
 * Surface, assuming the Surface hands the display one picture per refresh in the order queued. The
 * predecessor is shown only while that estimate says the queue is empty, so the newest picture of the
 * pass waits at most one refresh longer than it would alone; while pictures arrive faster than the
 * display takes them the estimate stays ahead and only the newest is shown, as before.
 *
 * This is a model of the queue, not a reading of it: the platform at API 18 offers neither a timed
 * release nor the queue's depth. A period of zero turns the policy off.
 */
internal class VideoOutputPacing(private val periodNs: Long) {
    private var queueEmptyByNs = Long.MIN_VALUE

    val enabled: Boolean get() = periodNs > 0

    val periodMicros: Long get() = if (periodNs > 0) periodNs / 1000 else 0

    fun mayShowPredecessor(nowNs: Long, presentationTimeUs: Long): Boolean =
        periodNs > 0 && nowNs >= queueEmptyByNs && nowNs - presentationTimeUs * 1000 <= MAX_PICTURE_AGE_NS

    fun onRendered(nowNs: Long) {
        if (periodNs > 0) queueEmptyByNs = maxOf(queueEmptyByNs, nowNs) + periodNs
    }

    companion object {
        /** A predecessor older than the pipeline's own stale-frame bound is not worth a refresh. */
        const val MAX_PICTURE_AGE_NS = 250_000_000L
        private const val MIN_REFRESH_HZ = 30f
        private const val MAX_REFRESH_HZ = 120f

        /** Zero (policy off) unless the display reports a refresh rate a panel could have. */
        fun periodNs(refreshRateHz: Float?): Long {
            if (refreshRateHz == null || refreshRateHz.isNaN()) return 0
            if (refreshRateHz < MIN_REFRESH_HZ || refreshRateHz > MAX_REFRESH_HZ) return 0
            return (1_000_000_000.0 / refreshRateHz).toLong()
        }
    }
}
