package com.shilapi.xcertplay.orchestration

import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

// A stalled platform read must neither occupy the tunnel worker nor accumulate queued requests.
// The single optional reader is process-wide and retires when idle.
internal val deviceLookupWorker: ExecutorService = ThreadPoolExecutor(
    0, 1, 5, TimeUnit.SECONDS, SynchronousQueue(),
    java.util.concurrent.ThreadFactory { task -> Thread(task, "diplay-device-read").apply { isDaemon = true } },
)

/**
 * Only read the saved device on a dedicated, bounded worker. The owner thread starts the
 * hotspot. Neither task opens a Bluetooth connection or attaches AirPlay. A read miss during
 * radio startup falls back to normal selection once the hotspot is available.
 */
internal fun <H, D> prepareWireless(
    worker: ExecutorService,
    cancelled: () -> Boolean,
    lookup: (() -> D)?,
    startHotspot: () -> H,
): Pair<H, D?> {
    fun checkCurrent() {
        if (cancelled()) throw IOException("Wireless preparation cancelled")
    }
    checkCurrent()
    val pending = lookup?.let { read ->
        try {
            worker.submit<D> {
                checkCurrent()
                read()
            }
        } catch (_: RejectedExecutionException) {
            null
        }
    }
    try {
        val hotspot = startHotspot()
        checkCurrent()
        val device = try {
            pending?.get(25, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            null
        } catch (failure: ExecutionException) {
            val cause = failure.cause
            if (cause is Error) throw cause
            null
        }
        checkCurrent()
        return hotspot to device
    } finally {
        pending?.cancel(true)
    }
}
