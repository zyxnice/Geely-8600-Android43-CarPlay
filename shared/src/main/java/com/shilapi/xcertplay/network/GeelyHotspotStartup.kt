// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay.network

import android.os.SystemClock
import android.util.Log
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/** One process owns both the boot worker and the wireless controller. Never retain the AP credentials. */
internal class GeelyHotspotStartup(
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
    private val pause: (Long) -> Unit = Thread::sleep,
) {
    private val lock = ReentrantLock(true)
    // Snapshot before waiting. A completed attempt may have cleared its deadline by the time
    // we acquire the lock. Only a caller arriving after that completion can start another AP.
    @Volatile private var completedGeneration = 0L
    private var bootConsumed = false
    private var pendingDeadline: Long? = null
    private var restoreStation = false

    // Never block the controller's 2 s teardown on another caller's Wi-Fi wait. Activity cancellation
    // sets a flag, while controller shutdown can also interrupt the executor thread.
    fun run(
        boot: Boolean,
        cancelled: () -> Boolean,
        confirmed: Boolean = false,
        access: () -> CarHotspotWifiAccess,
    ): CarHotspotStartResult? {
        val generation = completedGeneration
        val enteredAt = nowMillis()
        try {
            while (!lock.tryLock(50, TimeUnit.MILLISECONDS)) {
                if (cancelled()) return CarHotspotStartResult.Failure(CarHotspotFailure.OPERATION_CANCELLED)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return CarHotspotStartResult.Failure(
                if (cancelled()) CarHotspotFailure.OPERATION_CANCELLED else CarHotspotFailure.OPERATION_INTERRUPTED,
            )
        }
        return try {
            runLocked(enteredAt, generation, boot, cancelled, confirmed, access)
        } finally {
            lock.unlock()
        }
    }

    private fun runLocked(
        enteredAt: Long,
        generation: Long,
        boot: Boolean,
        cancelled: () -> Boolean,
        confirmed: Boolean,
        access: () -> CarHotspotWifiAccess,
    ): CarHotspotStartResult? {
        if (boot && bootConsumed) return null
        if (cancelled()) return CarHotspotStartResult.Failure(CarHotspotFailure.OPERATION_CANCELLED)
        // A connection that got here first can fail before the Wi-Fi service is ready. In that
        // case leave boot preparation available until a request is accepted or we see the AP up.
        if (boot) bootConsumed = true
        val deadline = nowMillis() + BOOT_READINESS_MS
        while (true) {
            val wifi = try {
                access()
            } catch (_: IllegalStateException) {
                // WifiManager may still be unavailable when the head unit delivers BOOT_COMPLETED.
                null
            }
            val result = if (wifi == null) {
                CarHotspotStartResult.Failure(CarHotspotFailure.STATE_UNAVAILABLE)
            } else {
                val timeout = CarHotspotTools.DEFAULT_START_TIMEOUT_MILLIS
                val previous = pendingDeadline
                // A caller queued behind the original attempt must never resubmit it. A fresh
                // attempt after one polling interval may retry only if the firmware explicitly
                // reports DISABLED. ENABLING is always observation-only.
                val allowEnable = generation == completedGeneration &&
                    (previous == null || enteredAt >= previous + CarHotspotTools.DEFAULT_POLL_INTERVAL_MILLIS)
                CarHotspotTools.start(
                    wifi, timeout,
                    CarHotspotTools.DEFAULT_POLL_INTERVAL_MILLIS, pause, cancelled, nowMillis,
                    earlyFactoryChecks = true,
                    pendingDeadline = previous,
                    allowEnable = allowEnable,
                    requireSecured = boot || !confirmed,
                    onPending = {
                        bootConsumed = true
                        pendingDeadline = nowMillis() + timeout
                        restoreStation = wifi.disabledStation
                    },
                )
            }
            if (result !is CarHotspotStartResult.Failure) {
                bootConsumed = true
                finishAttempt()
                return result
            }
            if (result.reason == CarHotspotFailure.FIRMWARE_REPORTED_FAILURE ||
                result.reason == CarHotspotFailure.STATE_TRANSITION_IN_PROGRESS
            ) {
                // Explicit failure/shutdown ends an earlier request. Don't block a new connection.
                val restore = restoreStation && result.reason == CarHotspotFailure.FIRMWARE_REPORTED_FAILURE &&
                    nowMillis() <= (pendingDeadline ?: 0L)
                if (restore) {
                    try {
                        wifi?.restoreStationAfterFailure()
                    } catch (error: Exception) {
                        Log.w("DiPlayGeelyWifi", "Station Wi-Fi recovery failed", error)
                    }
                }
                finishAttempt()
                return result
            }
            if (!boot || pendingDeadline != null || nowMillis() >= deadline ||
                result.reason !in transientReadFailures
            ) return result
            try {
                pause(250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return CarHotspotStartResult.Failure(CarHotspotFailure.OPERATION_INTERRUPTED)
            }
            if (cancelled()) return CarHotspotStartResult.Failure(CarHotspotFailure.OPERATION_CANCELLED)
        }
    }

    private fun finishAttempt() {
        pendingDeadline = null
        restoreStation = false
        completedGeneration++
    }

    private companion object {
        const val BOOT_READINESS_MS = 2_000L
        val transientReadFailures = setOf(
            CarHotspotFailure.CONFIGURATION_UNAVAILABLE,
            CarHotspotFailure.STATE_UNAVAILABLE,
        )
    }
}
