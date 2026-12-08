// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Looper
import android.os.Parcel
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The persistent Host's "no paired phone" result (homePhonePicker.knownEmpty) must belong to the backend it
 * was looked up on. Drives the one real path that keeps the Host instance across a backend change: an empty
 * car-Bluetooth (OEM) lookup, the USB tile (in place), settings switching to Android Bluetooth (no recreate
 * while on USB), back, and the Wi-Fi tile (in place). The OEM list comes from the production
 * AnwBluetoothBackend over a bound Binder answering the paired-list transaction; Android Bluetooth is
 * Robolectric's adapter with one bonded iPhone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class HostKnownEmptyBackendTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val controllers = mutableListOf<ActivityController<CarPlayHostActivity>>()
    private val oem = OemService()

    /** The car's ANW service: paired-list transaction 0x10 with [phones] (address to name). */
    private class OemService : Binder() {
        @Volatile var phones: List<Pair<String, String>> = emptyList()
        @Volatile var gate: CountDownLatch? = null
        init { attachInterface(null, "com.anwsdk.service.IAnwPhoneLink") }
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != 0x10) return false
            gate?.await(10, TimeUnit.SECONDS)
            data.enforceInterface("com.anwsdk.service.IAnwPhoneLink")
            val out = requireNotNull(reply)
            out.writeNoException()
            out.writeInt(1)
            out.writeIntArray(intArrayOf(phones.size))
            out.writeStringArray(Array(16) { phones.getOrNull(it)?.second })
            out.writeStringArray(Array(16) { phones.getOrNull(it)?.first })
            out.writeIntArray(IntArray(16))
            return true
        }
    }

    @Before fun setUp() {
        CarPlayBackgroundSession.clear()
        val shadowApp = shadowOf(app)
        shadowApp.declareComponentUnbindable(ComponentName(
            "com.ts.car.someip.service", "com.ts.car.someip.service.manager.SomeIpServerService"))
        shadowApp.setComponentNameAndServiceForBindService(
            ComponentName("com.anwsdk.service", "com.anwsdk.service.AnwSdkService"), oem)
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setEnabled(true)
        val phoneB = adapter.getRemoteDevice("AA:BB:CC:DD:EE:0B")
        shadowOf(phoneB).setName("iPhone B")
        shadowOf(adapter).setBondedDevices(setOf(phoneB))
        setBootstrapReady(true)
    }

    @After fun tearDown() {
        oem.gate?.countDown()
        controllers.asReversed().forEach { runCatching { it.close() } }
        CarPlayBackgroundSession.clear()
        setBootstrapReady(false)
    }

    private fun setBootstrapReady(ready: Boolean) {
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }
            .setBoolean(DiPlayBootstrap, ready)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun field(a: CarPlayHostActivity, name: String): Any? =
        CarPlayHostActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(a)

    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(views(root.getChildAt(i)))
    }

    private fun shownTexts(a: CarPlayHostActivity): List<String> = views(a.window.decorView)
        .filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }.toList()

    /** Pumps the main looper while the picker's worker binds the service and answers (real threads). */
    private fun awaitShown(a: CarPlayHostActivity, text: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (text !in shownTexts(a)) {
            check(System.nanoTime() < deadline) { "\"$text\" never shown; visible: ${shownTexts(a)}" }
            idle()
            Thread.sleep(5)
        }
    }

    private fun launch(): Pair<ActivityController<CarPlayHostActivity>, CarPlayHostActivity> {
        AirPlayPersistence.saveWirelessEnabled(app, true)
        AirPlayPersistence.saveGeelyBluetoothConnectionEnabled(app, true)   // backend A: car Bluetooth
        val controller = Robolectric.buildActivity(CarPlayHostActivity::class.java, Intent())
        controllers.add(controller)
        return controller to controller.create().start().resume().visible().get()
    }

    private fun card(a: CarPlayHostActivity) = field(a, "connectingView") as DiPlayConnectionView

    /** A's lookup is really empty: the picker says so and, cancelled, the home shows the add-phone guide. */
    private fun emptyLookupOnCarBluetooth(a: CarPlayHostActivity) {
        assertTrue(card(a).phoneRow.performClick())
        awaitShown(a, a.getString(R.string.geely_bt_picker_empty_message))
        card(a).dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE))
        idle()
        assertTrue("same backend, really empty: 先添加一台 iPhone",
            a.getString(R.string.diplay_b_title_empty) in shownTexts(a))
        assertEquals(View.GONE, card(a).phoneRow.visibility)
    }

    /** USB tile -> settings tab -> backend B saved by the settings toggle -> back -> Wi-Fi tile, same Host. */
    private fun usbDetourToAndroidBluetooth(controller: ActivityController<CarPlayHostActivity>, a: CarPlayHostActivity) {
        val view = card(a)
        assertTrue(view.rail.usb.performClick())
        idle()
        assertEquals(false, field(a, "wirelessEnabled"))
        (field(a, "homeShell") as DiPlayScreenShell).header.tabs.settingsTab.performClick()
        assertEquals(DiPlayActivity::class.java.name, shadowOf(a).nextStartedActivity?.component?.className)
        controller.pause().stop()
        AirPlayPersistence.saveGeelyBluetoothConnectionEnabled(app, false)   // DiPlayActivity 原车蓝牙 toggle
        controller.restart().start().resume()
        idle()
        assertSame("USB: the backend change does not recreate the Host", view, card(a))
        assertTrue(view.rail.wifi.performClick())
        idle()
        assertSame("the Wi-Fi tile switches in place", view, card(a))
        assertEquals(true, field(a, "wirelessEnabled"))
    }

    @Test fun anEmptyResultOfTheCarBackendIsNotReusedForAnotherBackendAfterTheUsbDetour() {
        val (controller, a) = launch()
        emptyLookupOnCarBluetooth(a)
        usbDetourToAndroidBluetooth(controller, a)

        val view = card(a)
        assertFalse("A's empty result must not hide B's phones: ${shownTexts(a)}",
            a.getString(R.string.diplay_b_title_empty) in shownTexts(a))
        assertEquals("the phone row is offered on backend B", View.VISIBLE, view.phoneRow.visibility)
        assertTrue(view.phoneRow.performClick())
        awaitShown(a, "iPhone B")
        val row = views(a.window.decorView).filterIsInstance<DiPlayPickRow>().single { r ->
            r.isShown && views(r).filterIsInstance<TextView>().any { it.text.toString() == "iPhone B" }
        }
        assertTrue("B's paired iPhone can be chosen directly", row.performClick())
        idle()
        assertEquals("AA:BB:CC:DD:EE:0B", DiPlayPreferences.phoneAddress(a))
        assertEquals("iPhone B", view.phoneRow.name.text.toString())
    }

    @Test fun aLookupStillRunningWhenTheBackendChangesIsDroppedAndMarksNothingEmpty() {
        val (controller, a) = launch()
        oem.gate = CountDownLatch(1)
        assertTrue(card(a).phoneRow.performClick())          // A's lookup blocks inside the OEM service
        controller.pause().stop()
        AirPlayPersistence.saveGeelyBluetoothConnectionEnabled(app, false)
        oem.gate!!.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (card(a).phonePickerVisible) {
            check(System.nanoTime() < deadline) { "stale lookup never dropped" }
            idle(); Thread.sleep(5)
        }
        assertFalse("the stale empty answer is not recorded",
            (field(a, "homePhonePicker") as DiPlayHomePhonePicker).knownEmpty)
        oem.gate = null
    }
}
