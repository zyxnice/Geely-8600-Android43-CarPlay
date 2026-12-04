package com.shilapi.xcertplay.forensics

import java.util.concurrent.atomic.AtomicReference

/**
 * Bounded Java stack capture of another thread.
 *
 * `Thread.getStackTrace()` suspends the target at a safepoint; a thread blocked in a native socket
 * read is already suspended-safe, but to guarantee the caller (the forensics worker) is never held,
 * the capture runs on a short-lived daemon thread and the caller waits at most [timeoutMillis].
 * A capture that does not finish in time is reported as TIMEOUT and abandoned (it is a daemon).
 */
object ThreadSnapshot {
    /** Hard cap on capture threads alive at once (an abandoned, stuck capture still counts). */
    const val MAX_LIVE_CAPTURES = 2
    private val live = java.util.concurrent.atomic.AtomicInteger(0)

    /** Captures currently alive (including abandoned ones that have not finished). */
    val liveCaptures: Int get() = live.get()

    fun javaStack(
        target: Thread?,
        timeoutMillis: Long = 500L,
        capture: (Thread) -> Array<StackTraceElement> = { it.stackTrace },
    ): Evidence<String> {
        if (target == null) return Evidence.fail(EvidenceStatus.MISSING, "thread_released")
        if (!target.isAlive) return Evidence.fail(EvidenceStatus.MISSING, "thread_ended")
        // Reserve a slot before creating a thread; when saturated, degrade without spawning more.
        while (true) {
            val current = live.get()
            if (current >= MAX_LIVE_CAPTURES) return Evidence.fail(EvidenceStatus.SKIPPED, "stack_capture_saturated live=$current")
            if (live.compareAndSet(current, current + 1)) break
        }
        val result = AtomicReference<Evidence<String>?>(null)
        val worker = Thread({
            try {
                result.set(
                    try {
                        val frames = capture(target)
                        val text = buildString {
                            append("thread=").append(target.name).append(" state=").append(target.state).append('\n')
                            frames.forEach { append("  at ").append(it.toString()).append('\n') }
                        }
                        Evidence.ok(text)
                    } catch (error: SecurityException) {
                        Evidence.fail(EvidenceStatus.DENIED, "security")
                    } catch (error: Throwable) {
                        Evidence.fail(EvidenceStatus.ERROR, error.javaClass.simpleName)
                    },
                )
            } finally {
                live.decrementAndGet()
            }
        }, "diplay-forensics-stack").apply { isDaemon = true }
        try {
            worker.start()
        } catch (error: Throwable) {
            live.decrementAndGet()
            return Evidence.fail(EvidenceStatus.ERROR, "start:${error.javaClass.simpleName}")
        }
        try {
            worker.join(timeoutMillis.coerceAtLeast(1L)) // join(0) would wait forever
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return Evidence.fail(EvidenceStatus.TIMEOUT, "interrupted")
        }
        return result.get() ?: Evidence.fail(EvidenceStatus.TIMEOUT, "after_ms=$timeoutMillis live=${live.get()}")
    }
}
