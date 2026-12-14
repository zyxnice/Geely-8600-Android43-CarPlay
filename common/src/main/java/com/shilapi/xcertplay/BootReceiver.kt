package com.shilapi.xcertplay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.shilapi.xcertplay.network.GeelyFactoryHotspot

internal const val EXTRA_BOOT_RECEIVED_NS = "com.shilapi.xcertplay.BOOT_RECEIVED_NS"

/** Starts the CarPlay host after boot when the user has enabled the startup option. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val receivedNs = System.nanoTime()
        // The saved AP can start even if the owner wants to stay on the factory home screen.
        try {
            if (GeelyFactoryHotspot.enabled(context) && AirPlayPersistence.shouldPrepareBootHotspot(context)) {
                val service = Intent(context, BootHotspotService::class.java)
                    .putExtra(EXTRA_BOOT_RECEIVED_NS, receivedNs)
                if (context.startService(service) == null) Log.w(TAG, "Boot hotspot service unavailable")
            }
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not start boot hotspot service", error)
        }
        val launchEnabled = AirPlayPersistence.loadAutoStartOnBoot(context)
        StartupDiagnosticSnapshot.received(context, launchEnabled)
        if (!launchEnabled) return

        // The persistent host owns saved auto-connect policy; mark boot so an already-open idle host
        // can handle startup too, without treating ordinary returns from settings/home as a new boot.
        val launch = Intent(context, CarPlayHostActivity::class.java).apply {
            putExtra(EXTRA_BOOT_AUTO_CONNECT, true)
            putExtra(EXTRA_BOOT_RECEIVED_NS, receivedNs)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        }
        try {
            context.startActivity(launch)
            StartupDiagnosticSnapshot.launchResult(context)
        } catch (error: RuntimeException) {
            StartupDiagnosticSnapshot.launchResult(context, error)
            Log.w(TAG, "Boot auto-start could not launch CarPlayHostActivity", error)
        }
    }

    private companion object {
        const val TAG = "xcertplay-boot"
    }
}
