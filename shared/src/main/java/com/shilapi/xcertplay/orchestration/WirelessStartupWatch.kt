package com.shilapi.xcertplay.orchestration

import android.os.Handler

/**
 * H53 bring-up only. Each milestone buys one new wait, never a free extension for every
 * identical packet. Once MAIN renders, only the normal session-loss path owns recovery.
 * Delivery is provisional: the Host must check again before acting on an expired timer.
 */
internal class WirelessStartupWatch(
    private val handler: Handler,
    private val current: (Int) -> Boolean,
    private val earlyPicture: () -> Boolean = { false },
    private val report: (String) -> Unit,
) {
    enum class Step { BLUETOOTH, LINK, IDENTIFIED, AUTHENTICATED, CONFIG, START, TCP, REQUEST, RECORD, TUNNEL }
    private var run = -1
    private val seen = mutableSetOf<Step>()
    private var timer: Runnable? = null
    private var paused = false
    private var ended = false
    private var overdue = false

    private fun accept(generation: Int): Boolean {
        if (!current(generation)) return false
        if (run != generation) {
            stop()
            run = generation
            seen.clear()
            paused = false
            ended = false
        }
        return !ended
    }

    /** A new RECORD can reuse this controller after an older session rendered or stalled. */
    @Synchronized fun replacement(generation: Int) {
        if (!current(generation)) return
        stop()
        run = -1
        progress(generation, Step.RECORD)
    }

    @Synchronized fun progress(generation: Int, step: Step) {
        if (!accept(generation) || !seen.add(step)) return
        if (step == Step.RECORD) paused = false
        if (!paused) schedule(generation, step.name)
    }

    /** A phone reporting CarPlay unavailable may be waiting for user action. */
    @Synchronized fun availability(generation: Int, available: Boolean) {
        if (!accept(generation) || Step.RECORD in seen || paused == !available) return
        paused = !available
        if (paused) cancel() else schedule(generation, "AVAILABLE")
    }

    private fun schedule(generation: Int, label: String) {
        cancel()
        val next = object : Runnable {
            override fun run() {
                synchronized(this@WirelessStartupWatch) {
                    if (timer !== this || !current(generation)) return
                    // RECORD may trail the first decoded screen. Check again in case a new
                    // SETUP retires that screen before RECORD arrives.
                    if (earlyPicture()) {
                        schedule(generation, label)
                        return
                    }
                    timer = null
                    overdue = true
                }
                report(label)
            }
        }
        timer = next
        handler.postDelayed(next, 60_000L)
    }

    @Synchronized fun stalled(): Boolean = overdue && current(run)

    @Synchronized fun rendered(generation: Int) {
        if (accept(generation)) stop()
    }

    @Synchronized fun stop() {
        cancel()
        ended = true
    }

    private fun cancel() {
        timer?.let { handler.removeCallbacks(it) }
        timer = null
        overdue = false
    }
}
