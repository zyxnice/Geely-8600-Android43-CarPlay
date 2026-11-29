// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.shilapi.xcertplay.compat.ContextCompat
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.transport.AnwBluetoothBackend
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.Executors

/** Owns only the persistent home's inline, read-only paired-phone selection and its cancellation. */
internal class DiPlayHomePhonePicker(
    private val activity: ComponentActivity,
    private val card: () -> DiPlayConnectionView?,
    private val refresh: () -> Unit,
    private val selected: (connectAfterSelection: Boolean) -> Unit,
) {
    private data class Phone(val address: String, val name: String)
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DiPlayHomePhones").apply { isDaemon = true }
    }
    private var generation = 0
    private var connectAfterSelection = false
    private var shownContent: View? = null
    var visible = false
        private set
    private val bluetoothPermission = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (visible) {
            if (granted) open(connectAfterSelection)
            else showMessage(activity.getString(R.string.on_your_iphone_open_settings_bluetooth_and_pair_with_the_c))
        }
    }

    fun open(connectAfterSelection: Boolean) {
        this.connectAfterSelection = connectAfterSelection
        visible = true
        val request = ++generation
        val geely = AirPlayPersistence.loadGeelyBluetoothConnectionEnabled(activity)
        showMessage(activity.getString(R.string.geely_bt_picker_loading_message))
        if (!geely && Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        val app = activity.applicationContext
        val weak = WeakReference(this)
        val handler = main
        executor.execute {
            // Match the existing picker: H53 uses OEM pairedDevices, never Android's Bluetooth adapter.
            val result = runCatching {
                if (geely) {
                    AnwBluetoothBackend(app).pairedDevices().map { Phone(it.address, it.name) }
                } else {
                    val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                    if (adapter?.isEnabled == true) {
                        adapter.bondedDevices.map { Phone(it.address, it.name.orEmpty()) }
                    } else emptyList()
                }
            }
            handler.post {
                val owner = weak.get() ?: return@post
                if (!owner.visible || owner.generation != request || owner.activity.isFinishing || owner.activity.isDestroyed) return@post
                if (AirPlayPersistence.loadGeelyBluetoothConnectionEnabled(owner.activity) != geely) {
                    owner.cancel()
                    return@post
                }
                result.fold(
                    onSuccess = { owner.showPhones(it, geely) },
                    onFailure = {
                        Log.w("DiPlayHomePhones", "Paired-phone lookup failed", it)
                        owner.showMessage(owner.activity.getString(R.string.geely_bt_picker_failed_title), retry = true)
                    },
                )
            }
        }
    }

    fun cancel() {
        dismiss()
        refresh()
    }

    private fun dismiss() {
        generation++
        visible = false
        connectAfterSelection = false
        shownContent = null
    }

    fun dispose() {
        generation++
        visible = false
        shownContent = null
        executor.shutdownNow()
    }

    fun rebind() {
        if (visible) shownContent?.let(::show)
    }

    private fun showMessage(message: String, retry: Boolean = false) {
        val content = activity.diPlayColumn()
        content.addView(activity.diPlayLabel(message, 21f, DiPlayMuted))
        if (retry) content.addView(activity.diPlayButton(activity.getString(R.string.legacy_report_retry)) {
            open(connectAfterSelection)
        })
        show(content)
    }

    private fun showPhones(phones: List<Phone>, geely: Boolean) {
        val entries = phones.filter { it.address.isNotBlank() }
            .map { it.copy(name = it.name.trim().ifBlank { activity.getString(R.string.paired_device) }) }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
        if (entries.isEmpty()) {
            showMessage(activity.getString(if (geely) R.string.geely_bt_picker_empty_message
                else R.string.on_your_iphone_open_settings_bluetooth_and_pair_with_the_c))
            return
        }
        val counts = entries.groupingBy { it.name }.eachCount()
        val saved = DiPlayPreferences.phoneAddress(activity)
            .takeIf { DiPlayPreferences.phoneSelectedForTransport(activity, geely) }
        val target = CarPlayBackgroundSession.connectionTarget()?.takeIf { it.wireless }
        val content = activity.diPlayColumn()
        for (phone in entries) {
            val name = if ((counts[phone.name] ?: 0) > 1) "${phone.name} · ${phone.address.takeLast(5)}" else phone.name
            val current = target?.phoneAddress.equals(phone.address, true) && CarPlayBackgroundSession.active
            val title = when {
                current -> "$name · ${activity.getString(R.string.diplay_phone_current)}"
                saved.equals(phone.address, true) -> "$name · ${activity.getString(R.string.diplay_phone_selected)}"
                connectAfterSelection && target != null -> activity.getString(R.string.diplay_switch_to_phone, name)
                else -> name
            }
            content.addView(activity.diPlayButton(title,
                if (current || saved.equals(phone.address, true)) DiPlayButtonStyle.SELECTED else DiPlayButtonStyle.NORMAL,
            ) {
                if (CarPlayBackgroundSession.isStopping() ||
                    AirPlayPersistence.loadGeelyBluetoothConnectionEnabled(activity) != geely) return@diPlayButton
                val connect = connectAfterSelection
                DiPlayPreferences.savePhone(activity, phone.address, phone.name, geely)
                // Do not briefly reveal the previously selected phone while the new target is being applied.
                dismiss()
                selected(connect)
                refresh()
            }.apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                minimumHeight = activity.diPlayDp(68)
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = activity.diPlayDp(8) })
        }
        show(ScrollView(activity).apply { addView(content) })
    }

    private fun show(content: View) {
        shownContent = content
        (content.parent as? ViewGroup)?.removeView(content)
        card()?.showPhonePicker(content, onCancel = ::cancel, onPair = {
            val geely = AirPlayPersistence.loadGeelyBluetoothConnectionEnabled(activity)
            cancel()
            // Pairing is an explicit user action in the OEM launcher or Android system settings.
            val intent = if (geely) Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                else Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            runCatching { activity.startActivity(intent) }.onFailure {
                Log.w("DiPlayHomePhones", "Cannot open Bluetooth pairing settings", it)
            }
        })
    }
}
