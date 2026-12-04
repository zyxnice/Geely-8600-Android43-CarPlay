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
    fun javaStack(target: Thread?, timeoutMillis: Long = 500L): Evidence<String> {
        if (target == null) return Evidence.fail(EvidenceStatus.MISSING, "thread_released")
        if (!target.isAlive) return Evidence.fail(EvidenceStatus.MISSING, "thread_ended")
        val result = AtomicReference<Evidence<String>?>(null)
        val capture = Thread({
            result.set(
                try {
                    val frames = target.stackTrace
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
        }, "diplay-forensics-stack").apply { isDaemon = true }
        capture.start()
        try {
            capture.join(timeoutMillis.coerceAtLeast(1L)) // join(0) would wait forever
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return Evidence.fail(EvidenceStatus.TIMEOUT, "interrupted")
        }
        return result.get() ?: Evidence.fail(EvidenceStatus.TIMEOUT, "after_ms=$timeoutMillis")
    }
}
