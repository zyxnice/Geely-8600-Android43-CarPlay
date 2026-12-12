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
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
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
    /** Backend (true = car Bluetooth) whose last real lookup returned no paired phone, or null. */
    private var emptyBackend: Boolean? = null

    /**
     * The last real lookup for the CURRENT backend returned no paired phone (home shows 先添加一台 iPhone).
     * The result belongs to the backend it was looked up on: once the saved backend differs (e.g. changed in
     * settings while the Host stayed on USB and was not recreated) it is void, and the home offers the phone
     * row again so the next tap runs a real lookup on the new backend.
     */
    val knownEmpty: Boolean get() {
        val current = AirPlayPersistence.loadGeelyBluetoothConnectionEnabled(activity)
        if (emptyBackend != null && emptyBackend != current) emptyBackend = null
        return emptyBackend == current
    }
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

    /**
     * Closes the picker AND its sheet in the card in one step, so the owner's next re-evaluation (refresh after
     * a cancel/selection) reads a consistent closed state; the MAIN-ready notification fires only once per
     * epoch, so a sheet still marked open there would hold the ready projection until some later event.
     */
    private fun dismiss() {
        generation++
        visible = false
        connectAfterSelection = false
        shownContent = null
        card()?.closePhonePicker()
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
        // .pick-sub used as the sheet's message line (app.js renderPicker empty state)
        content.addView(activity.bText(message, 21f, 400, DiPlayB.Label2, 1.45f).apply {
            val inset = activity.diPlayDp(14)
            setPadding(inset, activity.diPlayDp(8), inset, activity.diPlayDp(8))
        })
        if (retry) content.addView(DiPlayPillButton(activity, DiPlayPillKind.SMALL, DiPlayGlyph.RETRY).apply {
            text = activity.getString(R.string.diplay_b_picker_reload)
            setOnClickListener { open(connectAfterSelection) }
        }, LinearLayout.LayoutParams(-2, -2).apply {
            marginStart = activity.diPlayDp(14)
            topMargin = activity.diPlayDp(8)
        })
        show(content)
    }

    /** 前往原车蓝牙 / 配对其他设备: pairing stays an explicit user action in the OEM launcher or system settings. */
    fun openPairing() {
        val geely = AirPlayPersistence.loadGeelyBluetoothConnectionEnabled(activity)
        emptyBackend = null
        if (visible) cancel()
        val intent = if (geely) Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            else Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        runCatching { activity.startActivity(intent) }.onFailure {
            Log.w("DiPlayHomePhones", "Cannot open Bluetooth pairing settings", it)
        }
    }

    private fun showPhones(phones: List<Phone>, geely: Boolean) {
        val entries = phones.filter { it.address.isNotBlank() }
            .map { it.copy(name = it.name.trim().ifBlank { activity.getString(R.string.paired_device) }) }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
        emptyBackend = if (entries.isEmpty()) geely else null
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
        for ((index, phone) in entries.withIndex()) {
            val name = if ((counts[phone.name] ?: 0) > 1) "${phone.name} · ${phone.address.takeLast(5)}" else phone.name
            val current = target?.phoneAddress.equals(phone.address, true) && CarPlayBackgroundSession.active
            val chosen = current || saved.equals(phone.address, true)
            // .pick: the name is the row's label; the real relation to this head unit is its sub line
            val sub = when {
                current -> activity.getString(R.string.diplay_phone_current)
                saved.equals(phone.address, true) -> activity.getString(R.string.diplay_phone_selected)
                connectAfterSelection && target != null -> activity.getString(R.string.diplay_switch_to_phone, name)
                else -> activity.getString(R.string.diplay_b_pick_sub_paired)
            }
            content.addView(DiPlayPickRow(activity, name, sub, chosen) {
                if (CarPlayBackgroundSession.isStopping() ||
                    AirPlayPersistence.loadGeelyBluetoothConnectionEnabled(activity) != geely) return@DiPlayPickRow
                val connect = connectAfterSelection
                DiPlayPreferences.savePhone(activity, phone.address, phone.name, geely)
                // Do not briefly reveal the previously selected phone while the new target is being applied.
                dismiss()
                selected(connect)
                refresh()
            }, LinearLayout.LayoutParams(-1, -2).apply { if (index > 0) topMargin = activity.diPlayDp(4) })
        }
        show(content)
    }

    private fun show(content: View) {
        shownContent = content
        (content.parent as? ViewGroup)?.removeView(content)
        card()?.showPhonePicker(content, onCancel = ::cancel, onPair = ::openPairing)
    }
}
