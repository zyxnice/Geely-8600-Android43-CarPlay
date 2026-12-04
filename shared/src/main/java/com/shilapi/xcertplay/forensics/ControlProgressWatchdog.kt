package com.shilapi.xcertplay.forensics

import android.util.Log

/**
 * Dedicated daemon thread that polls published control-probe state and emits edge-triggered
 * [ForensicTrigger]s to the installed sink.
 *
 * Isolation guarantees (required so diagnosis cannot stall CarPlay):
 * - It reads only `@Volatile` probe fields and the hub's copy-on-write probe list; it never takes
 *   a lock that the control thread, media threads or UI thread take.
 * - It never touches sockets, storage or Binder; delivery is `sink.onTrigger`, which must enqueue.
 * - [stop] interrupts the sleep and never waits on business threads.
 */
class ControlProgressWatchdog(
    private val probes: () -> List<ControlSessionProbe> = ForensicsHub::openProbes,
    private val sink: (ForensicTrigger) -> Unit,
    private val clock: () -> Long = System::nanoTime,
    private val tickMillis: Long = 250L,
    thresholds: DetectorThresholds = DetectorThresholds(),
    private val threadFactory: (Runnable, String) -> Thread = { runnable, name -> Thread(runnable, name) },
) {
    private val detector = StallDetector(thresholds)
    @Volatile private var waitingForJoinSinceNs = 0L
    @Volatile private var lastAcceptNs = 0L
    @Volatile private var thread: Thread? = null
    @Volatile var ticks: Long = 0; private set
    @Volatile var deliveryFailures: Long = 0; private set

    /** Controller reported it is waiting for the phone to join Wi-Fi (start of a reconnect window). */
    fun noteWaitingForWifiJoin() {
        waitingForJoinSinceNs = clock()
    }

    /** A control connection was accepted, or the attempt ended; clears the join-wait window. */
    fun noteJoinWindowClosed() {
        lastAcceptNs = clock()
        waitingForJoinSinceNs = 0L
    }

    /**
     * Publishes the owner before starting it: `Thread.start()` happens-before the new thread runs, so
     * the loop always sees itself as the owner. (Assigning after start let a fast-scheduled loop see
     * a stale/null owner and exit at once while the field kept a dead thread.) If start fails, only
     * this generation's owner is cleared.
     */
    @Synchronized
    fun start() {
        if (thread != null) return
        val created = threadFactory(Runnable { loop() }, "diplay-forensics-watchdog")
        created.isDaemon = true
        thread = created
        try {
            created.start()
        } catch (error: Throwable) {
            if (thread === created) thread = null
            throw error
        }
    }

    /** True while the current owner thread exists and is alive (for capability reporting). */
    val running: Boolean get() = thread?.isAlive == true

    @Synchronized
    fun stop() {
        val running = thread ?: return
        thread = null
        running.interrupt()
    }

    /** One evaluation; exposed for deterministic tests with a controlled clock. */
    fun tick(): List<ForensicTrigger> {
        ticks++
        val now = clock()
        val states = probes().map { it.state() }
        val triggers = detector.evaluate(states, now, ConnectionView(waitingForJoinSinceNs, lastAcceptNs))
        for (trigger in triggers) {
            try {
                sink(trigger)
            } catch (error: Throwable) {
                deliveryFailures++
                runCatching { Log.w("DiPlayForensics", "trigger delivery failed: ${error.javaClass.simpleName}") }
            }
        }
        return triggers
    }

    private fun loop() {
        val self = Thread.currentThread()
        while (thread === self && !self.isInterrupted) {
            try {
                tick()
                Thread.sleep(tickMillis)
            } catch (_: InterruptedException) {
                return
            } catch (error: Throwable) {
                deliveryFailures++
                try {
                    Thread.sleep(tickMillis)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }
}
