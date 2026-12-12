package com.shilapi.xcertplay

import android.content.Context
import android.os.Build
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.orchestration.MfiTarget
import java.io.File
import java.security.MessageDigest

/** Installs the private beta's experimental identity. It has no remote fallback. */
internal object DiPlayBootstrap {
    @Volatile private var ready = false

    private var prepared: LocalMfiAuthenticationClient.Startup? = null

    /** A single cold launch, never a reusable process-wide credential cache. */
    @Synchronized fun takeStartup(): LocalMfiAuthenticationClient.Startup? =
        prepared.also { prepared = null }


    @Synchronized fun ensure(context: Context) {
        if (ready) return
        val privateData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            context.noBackupFilesDir
        } else {
            // Android 4.3 has no separate no-backup directory; the app-private files dir is
            // protected by the manifest's allowBackup=false setting.
            context.filesDir
        }
        val target = File(privateData, LocalMfiAuthenticationClient.DIRECTORY)
        val verified = if (!target.exists()) {
            val staging = File(privateData, "offline-mfi-staging")
            staging.deleteRecursively()
            check(staging.mkdirs()) { "Could not prepare local authentication" }
            staging.setReadable(false, false); staging.setReadable(true, true)
            staging.setExecutable(false, false); staging.setExecutable(true, true)
            try {
                for (name in listOf("identity.pk8", "certificate.p7b")) {
                    val file = File(staging, name)
                    context.assets.open("offline-mfi/$name").use { input ->
                        file.outputStream().use { output -> input.copyTo(output) }
                    }
                    file.setReadable(false, false); file.setReadable(true, true)
                    file.setWritable(false, false); file.setWritable(true, true)
                }
                val staged = LocalMfiAuthenticationClient.prepareStartup(staging)
                check(staging.renameTo(target)) { "Could not install local authentication" }
                staged
            } finally {
                staging.deleteRecursively()
            }
        } else LocalMfiAuthenticationClient.prepareStartup(target)
        AirPlayPersistence.saveMfiTarget(context, MfiTarget.LOCAL)
        AirPlayPersistence.saveDebugLogsEnabled(context, false)
        prepared = verified
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            synchronized(this) { prepared = null }
        }, 15_000L)
        ready = true
    }

    fun deviceId(identity: AirPlayIdentity): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(identity.publicKey).take(6).toByteArray()
        bytes[0] = ((bytes[0].toInt() and 0xfc) or 0x02).toByte()
        return bytes.joinToString(":") { "%02X".format(it.toInt() and 0xff) }
    }
}

internal object DiPlayPreferences {
    private fun prefs(context: Context) = context.getSharedPreferences("diplay", Context.MODE_PRIVATE)
    fun phoneAddress(context: Context): String? = prefs(context).getString("phone_address", null)
    fun phoneName(context: Context): String = prefs(context).getString("phone_name", null) ?: "Your iPhone"
    fun phoneUsesGeelyBluetooth(context: Context): Boolean = prefs(context).getBoolean("phone_uses_geely_h52_bluetooth", false)
    fun phoneSelectedForTransport(context: Context, geelyBluetooth: Boolean): Boolean =
        phoneAddress(context) != null && phoneUsesGeelyBluetooth(context) == geelyBluetooth
    fun savePhone(context: Context, address: String, name: String, geelyBluetooth: Boolean = false) {
        prefs(context).edit()
            .putString("phone_address", address)
            .putString("phone_name", name)
            .putBoolean("phone_uses_geely_h52_bluetooth", geelyBluetooth)
            .apply()
    }
    fun autoConnect(context: Context) = prefs(context).getBoolean(
        "auto_connect", com.shilapi.xcertplay.network.GeelyFactoryHotspot.enabled(context),
    )
    fun saveAutoConnect(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("auto_connect", value).apply()
    }

    /** 简洁模式 (设置 → 显示): graphite surfaces without the glass material; on unless the user turned it off. */
    const val SIMPLE_MODE = "simple_mode"
    fun simpleMode(context: Context): Boolean = prefs(context).getBoolean(SIMPLE_MODE, true)
    fun saveSimpleMode(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(SIMPLE_MODE, value).apply()
    }

    /** Called on the main thread when 简洁模式 changes (the preferences keep listeners weakly: hold it). */
    class SimpleModeListener(private val onChange: (Boolean) -> Unit) :
        android.content.SharedPreferences.OnSharedPreferenceChangeListener {
        override fun onSharedPreferenceChanged(prefs: android.content.SharedPreferences, key: String?) {
            if (key == SIMPLE_MODE) onChange(prefs.getBoolean(SIMPLE_MODE, true))
        }
    }
    fun listen(context: Context, listener: SimpleModeListener) =
        prefs(context).registerOnSharedPreferenceChangeListener(listener)
    fun unlisten(context: Context, listener: SimpleModeListener) =
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener)
}
