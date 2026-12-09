package com.shilapi.xcertplay.media

/**
 * Owns the already-decoded output indexes of one nonblocking dequeue pass. Encoded reference frames
 * are never dropped; only decoded pictures are returned without rendering. The decoder worker must
 * finish each pass, including on shutdown. No buffer crosses passes.
 *
 * Without [keepPredecessor] the batch holds one index and renders only the newest picture of the
 * pass (the behaviour of 51). With it the batch also holds the picture just before the newest and
 * asks, at the end of the pass, whether that one may be shown first; anything older is still
 * returned unrendered, so a pass never queues more than two pictures.
 */
internal class VideoOutputBatch(
    private val keepPredecessor: ((presentationTimeUs: Long) -> Boolean)? = null,
    private val release: (Int, Long, Int, Int, Boolean) -> Unit,
) {
    private var index = -1
    private var presentationTimeUs = 0L
    private var flags = 0
    private var bytes = 0
    private var earlierIndex = -1
    private var earlierPresentationTimeUs = 0L
    private var earlierFlags = 0
    private var earlierBytes = 0

    /** Returns true when an older decoded output was released without rendering. */
    fun offer(nextIndex: Int, nextPresentationTimeUs: Long, nextFlags: Int, nextBytes: Int): Boolean {
        if (keepPredecessor == null) {
            val replaced = index >= 0
            finish(false)
            index = nextIndex
            presentationTimeUs = nextPresentationTimeUs
            flags = nextFlags
            bytes = nextBytes
            return replaced
        }
        val discard = earlierIndex
        val keep = index
        // Nothing stays held across a failed release: the codec's teardown reclaims the rest.
        earlierIndex = -1
        index = -1
        if (discard >= 0) release(discard, earlierPresentationTimeUs, earlierFlags, earlierBytes, false)
        earlierIndex = keep
        earlierPresentationTimeUs = presentationTimeUs
        earlierFlags = flags
        earlierBytes = bytes
        index = nextIndex
        presentationTimeUs = nextPresentationTimeUs
        flags = nextFlags
        bytes = nextBytes
        return discard >= 0
    }

    /**
     * Releases what the pass still holds, oldest first. Returns true when the newest picture was to be
     * rendered and the one before it was returned unrendered.
     */
    fun finish(render: Boolean): Boolean {
        val earlier = earlierIndex
        val newest = index
        // A failed release belongs to codec teardown, never retry an ambiguous release.
        earlierIndex = -1
        index = -1
        var superseded = false
        if (earlier >= 0) {
            val show = render && keepPredecessor?.invoke(earlierPresentationTimeUs) == true
            superseded = render && !show
            release(earlier, earlierPresentationTimeUs, earlierFlags, earlierBytes, show)
        }
        if (newest >= 0) release(newest, presentationTimeUs, flags, bytes, render)
        return superseded
    }
}
