package com.shilapi.xcertplay.network

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/** The Wi-Fi trial opts into the H53 factory SoftAP on this exact head unit. */
object GeelyFactoryHotspot {
    /** The completed helper's live wl oracle is authoritative; WEXT may be stale after private CSA. */
    internal fun radioFromPreparation(info: WirelessHotspotInfo, result: String): WirelessHotspotInfo {
        val channel = result.split(':').getOrNull(1)?.toIntOrNull() ?: return info
        val frequency = when (channel) {
            in 1..13 -> 2407 + channel * 5
            149, 153, 157, 161, 165 -> 5000 + channel * 5
            else -> throw java.io.IOException("Invalid prepared Geely radio channel")
        }
        return WirelessHotspotInfo(
            ssid = info.ssid, passphrase = info.passphrase, security = info.security,
            channel = channel, frequencyMHz = frequency, bssid = info.bssid,
            interfaceName = info.interfaceName, hostAddress = info.hostAddress,
            bandLabel = if (frequency >= 5_000) "5 GHz" else "2.4 GHz", backend = info.backend,
        )
    }
    private const val META_DATA = "com.shilapi.xcertplay.GEELY_WIFI_TRIAL"

    fun enabled(context: Context): Boolean {
        if (!matches(Build.VERSION.SDK_INT, Build.BOARD, Build.DISPLAY, true)) return false
        return runCatching {
            val app = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
            app.metaData?.getBoolean(META_DATA, false) == true
        }.getOrDefault(false)
    }

    internal fun matches(api: Int, board: String?, display: String?, trial: Boolean): Boolean =
        trial && api == 18 && board == "C3ALFUS" && display == "06.03.08600.H53.00060"
}
