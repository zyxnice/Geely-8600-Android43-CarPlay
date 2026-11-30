package com.shilapi.xcertplay

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import org.junit.After
import org.junit.Assert.*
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

/** Exercises the real boot receiver -> persistent host and launcher entry, with saved user settings.
 * The paused UI loop stops before a physical Surface/controller is available; this proves that the
 * saved connection is requested in place, not that an API18 phone or OEM hotspot has connected. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class HostStartupAutoConnectTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val activities = mutableListOf<ActivityController<CarPlayHostActivity>>()

    @Before fun setUp() {
        CarPlayBackgroundSession.clear()
        app.getSharedPreferences("diplay", Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(app).declareComponentUnbindable(ComponentName(
            "com.ts.car.someip.service", "com.ts.car.someip.service.manager.SomeIpServerService"))
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }
            .setBoolean(DiPlayBootstrap, true)
        AirPlayPersistence.saveManualHotspotSsid(app, "Test CarPlay AP")
        AirPlayPersistence.saveManualHotspotPassphrase(app, "test-passphrase")
        AirPlayPersistence.saveGeelyBluetoothConnectionEnabled(app, false)
        AirPlayPersistence.saveAutoStartOnBoot(app, true)
        DiPlayPreferences.saveAutoConnect(app, true)
    }

    @After fun tearDown() {
        activities.asReversed().forEach { runCatching { it.close() } }
        CarPlayBackgroundSession.clear()
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }
            .setBoolean(DiPlayBootstrap, false)
    }

    private fun bootIntent(): Intent {
        var result: Intent? = null
        val context = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) { result = intent }
        }
        BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        return requireNotNull(result)
    }

    private fun launch(intent: Intent = Intent(), state: Bundle? = null): ActivityController<CarPlayHostActivity> =
        Robolectric.buildActivity(CarPlayHostActivity::class.java, intent).also {
            activities.add(it)
            it.create(state).start().resume().visible()
        }

    private fun field(a: CarPlayHostActivity, name: String): Any? =
        CarPlayHostActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(a)

    private fun call(a: CarPlayHostActivity, name: String): Any? =
        CarPlayHostActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(a)

    private fun views(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(views(view.getChildAt(i)))
    }

    private fun button(a: CarPlayHostActivity, title: Int): Button? = views(a.window.decorView)
        .filterIsInstance<Button>().firstOrNull { it.isShown && it.text.toString() == a.getString(title) }

    private fun savedWirelessPhone() {
        AirPlayPersistence.saveWirelessEnabled(app, true)
        DiPlayPreferences.savePhone(app, "02:00:00:00:00:42", "Saved iPhone", false)
    }

    @Test fun bootStartsTheSavedWirelessPhoneInTheExistingHome() {
        savedWirelessPhone()
        val a = launch(bootIntent()).get()
        assertFalse("boot must leave idle without an Open click", field(a, "homeIdle") as Boolean)
        assertNotNull("connection can be cancelled in the right card", button(a, R.string.diplay_cancel_wait))
        assertFalse("never reveal before a real current MAIN frame", call(a, "shouldRevealProjection") as Boolean)
        val config = call(a, "createRuntimeConfig") as CarPlayRuntimeConfig
        assertEquals("02:00:00:00:00:42", config.wirelessBluetoothDeviceAddress)
        assertEquals(CarPlayTransport.WIRELESS, config.transport)
        assertNull("boot must not open another app page", shadowOf(a).nextStartedActivity)
    }

    @Test fun launcherAlsoHonoursTheExistingConnectWhenOpenedSetting() {
        savedWirelessPhone()
        val a = launch(Intent(Intent.ACTION_MAIN)).get()
        assertFalse(field(a, "homeIdle") as Boolean)
        assertNotNull(button(a, R.string.diplay_cancel_wait))
    }

    @Test fun bootKeepsTheSavedUsbTransportWithoutRequiringABluetoothPhone() {
        AirPlayPersistence.saveWirelessEnabled(app, false)
        val a = launch(bootIntent()).get()
        assertFalse(field(a, "homeIdle") as Boolean)
        assertEquals(false, field(a, "wirelessEnabled"))
        assertEquals(CarPlayTransport.WIRED, (call(a, "createRuntimeConfig") as CarPlayRuntimeConfig).transport)
        assertFalse((field(a, "connectingView") as DiPlayConnectionView).phonePickerVisible)
    }

    @Test fun disablingAutoConnectStillOpensTheIdleHomeAtBoot() {
        savedWirelessPhone()
        DiPlayPreferences.saveAutoConnect(app, false)
        val a = launch(bootIntent()).get()
        assertTrue(field(a, "homeIdle") as Boolean)
        assertNotNull(button(a, R.string.diplay_connect_action))
    }

    @Test fun noSavedPhoneDoesNotOpenAPickerOrConnectToAnUnselectedPhoneAtBoot() {
        AirPlayPersistence.saveWirelessEnabled(app, true)
        val a = launch(bootIntent()).get()
        assertTrue(field(a, "homeIdle") as Boolean)
        assertFalse((field(a, "connectingView") as DiPlayConnectionView).phonePickerVisible)
    }

    @Test fun aSavedPhoneFromTheOtherBluetoothBackendDoesNotAutoConnect() {
        savedWirelessPhone()
        AirPlayPersistence.saveGeelyBluetoothConnectionEnabled(app, true)
        val a = launch(bootIntent()).get()
        assertTrue(field(a, "homeIdle") as Boolean)
    }

    @Test fun warmBootDeliveryCanStartAnExistingIdleHostOnce() {
        savedWirelessPhone()
        DiPlayPreferences.saveAutoConnect(app, false)
        val lifecycle = launch()
        val a = lifecycle.get()
        val root = (a.window.decorView as ViewGroup).getChildAt(0)
        val card = field(a, "connectingView")
        DiPlayPreferences.saveAutoConnect(app, true)
        lifecycle.newIntent(bootIntent())
        assertFalse(field(a, "homeIdle") as Boolean)
        assertSame(root, (a.window.decorView as ViewGroup).getChildAt(0))
        assertSame(card, field(a, "connectingView"))
    }

    @Test fun cancelAndResumeOrDuplicateBootNeverRestartTheCancelledRequest() {
        savedWirelessPhone()
        val lifecycle = launch(bootIntent())
        val a = lifecycle.get()
        button(a, R.string.diplay_cancel_wait)!!.performClick()
        assertTrue(field(a, "homeIdle") as Boolean)
        lifecycle.pause().resume()
        lifecycle.newIntent(bootIntent())
        assertTrue("cancel must remain respected", field(a, "homeIdle") as Boolean)
    }

    @Test fun recreationAfterCancellationDoesNotCreateANewAutoConnectRequest() {
        savedWirelessPhone()
        val lifecycle = launch(bootIntent())
        button(lifecycle.get(), R.string.diplay_cancel_wait)!!.performClick()
        val state = Bundle()
        lifecycle.saveInstanceState(state)
        val recreated = launch(bootIntent(), state)
        recreated.newIntent(bootIntent())
        assertTrue(field(recreated.get(), "homeIdle") as Boolean)
    }
}
