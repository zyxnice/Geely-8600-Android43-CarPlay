// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.app.IntentService
import android.content.Intent
import android.util.Log
import com.shilapi.xcertplay.network.CarHotspotStartResult
import com.shilapi.xcertplay.network.CarHotspotTools

/** API 18 only. Finish after one boot request, without opening the UI or starting a CarPlay session. */
@Suppress("DEPRECATION")
class BootHotspotService : IntentService("DiPlayBootHotspot") {
    override fun onHandleIntent(intent: Intent?) {
        if (intent == null || !AirPlayPersistence.shouldPrepareBootHotspot(this)) return
        val started = System.nanoTime()
        val received = intent.getLongExtra(EXTRA_BOOT_RECEIVED_NS, started)
        Log.i(TAG, "begin bootToWorkerMs=${(started - received) / 1_000_000}")
        val result = CarHotspotTools.prepareGeelyAtBoot(this) {
            !AirPlayPersistence.shouldPrepareBootHotspot(this)
        }
        val outcome = when (result) {
            null -> "skipped"
            is CarHotspotStartResult.AlreadyEnabled -> "already_enabled"
            is CarHotspotStartResult.Enabled -> "enabled"
            is CarHotspotStartResult.Failure -> "failed reason=${result.reason}"
        }
        Log.i(TAG, "factory AP $outcome bootToResultMs=${(System.nanoTime() - received) / 1_000_000}")
    }

    private companion object {
        const val TAG = "DiPlayBootHotspot"
    }
}
