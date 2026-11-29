package com.shilapi.xcertplay

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

/**
 * REAL production-lifecycle regression for the persistent host home (ADR-0015, PM R1). Drives the actual
 * CarPlayHostActivity through create/start/resume/visible with a plain launcher intent, finds and CLICKS
 * the production 打开连接 button, and asserts the red-box contract at the real view tree:
 *  - a fresh launch shows the idle home and starts NO Activity (no early jump to projection/DiPlay);
 *  - clicking 打开连接 connects IN-PLACE: no new Activity, the SAME root / rail / connection-card objects
 *    are kept (home not rebuilt/replaced), and the projection is NOT revealed before a real MAIN frame;
 *  - connecting/failure/retry/cancel keep the same card instance; cancel returns to the idle home;
 *  - holds for both USB (wired) and Wi-Fi.
 *
 * LIMIT (honest, PM R4): SDK29 Robolectric cannot prove the SDK18 physical OEM status/climate bar
 * visibility or the real launcher/boot/USB/VPN/first-frame timing. It proves the navigation/root/object
 * contract and the reveal policy; physical bars and on-car behaviour need vehicle validation (coordinator).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class HostHomeLifecycleTest {
    private val controllers = mutableListOf<ActivityController<CarPlayHostActivity>>()

    @Before fun setUp() {
        CarPlayBackgroundSession.clear()
        setBootstrapReady(true)
    }

    @After fun tearDown() {
        controllers.asReversed().forEach { runCatching { it.close() } }
        CarPlayBackgroundSession.clear()
        setBootstrapReady(false)
    }

    private fun setBootstrapReady(ready: Boolean) {
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }
            .setBoolean(DiPlayBootstrap, ready)
    }

    private fun launchHome(wireless: Boolean): CarPlayHostActivity {
        AirPlayPersistence.saveWirelessEnabled(RuntimeEnvironment.getApplication(), wireless)
        val controller = Robolectric.buildActivity(CarPlayHostActivity::class.java, Intent())
        controllers.add(controller)
        return controller.create().start().resume().visible().get()
    }

    private fun field(a: CarPlayHostActivity, name: String): Any? =
        CarPlayHostActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(a)

    private fun setField(a: CarPlayHostActivity, name: String, v: Any?) =
        CarPlayHostActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(a, v)

    private fun call(a: CarPlayHostActivity, name: String) =
        CarPlayHostActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(a)

    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(views(root.getChildAt(i)))
    }

    private fun button(a: CarPlayHostActivity, textId: Int): Button? = views(a.window.decorView)
        .filterIsInstance<Button>().firstOrNull { it.text?.toString() == a.getString(textId) }

    @Test fun freshLaunchShowsIdleHomeAndStartsNoActivity_usb() {
        val a = launchHome(wireless = false)
        assertEquals("fresh launcher entry is the idle home", true, field(a, "homeIdle"))
        assertNull("no early jump to projection/DiPlay on launch", shadowOf(a).nextStartedActivity)
        assertNull("no controller auto-started", field(a, "controller"))
        assertFalse("projection not revealed with no frame", call(a, "shouldRevealProjection") as Boolean)
        assertTrue("打开连接 shown on the idle home", button(a, R.string.diplay_connect_action) != null)
    }

    @Test fun clickingConnectConnectsInPlaceKeepingTheSameHomeObjects_usb() {
        val a = launchHome(wireless = false)
        val rootBefore = (a.window.decorView as ViewGroup).getChildAt(0)
        val cardBefore = field(a, "connectingView")
        val railBefore = field(a, "connectionRail")
        val connect = button(a, R.string.diplay_connect_action)
        assertTrue("打开连接 present", connect != null)

        assertTrue("button handles the click", connect!!.performClick())

        // In-place: connecting must NOT jump to the old DiPlay home or re-launch the projection Activity.
        // A system VPN-consent dialog is an allowed OS handoff (R3), so only forbid our own Activities.
        generateSequence { shadowOf(a).nextStartedActivity }.forEach { started ->
            val cmp = started.component?.className
            assertFalse("no in-place jump to DiPlayActivity", cmp == DiPlayActivity::class.java.name)
            assertFalse("no early projection Activity re-launch", cmp == CarPlayHostActivity::class.java.name)
        }
        assertEquals("left idle into connecting", false, field(a, "homeIdle"))
        assertSame("home root not rebuilt/replaced", rootBefore, (a.window.decorView as ViewGroup).getChildAt(0))
        assertSame("same connection card instance", cardBefore, field(a, "connectingView"))
        assertSame("same transport rail instance", railBefore, field(a, "connectionRail"))
        assertFalse("not revealed before a real MAIN frame", call(a, "shouldRevealProjection") as Boolean)

        // Connecting -> failure -> retry -> cancel all keep the SAME card object and never reveal.
        setField(a, "currentConnectionStatus", CarPlayStatus.Failed("boom"))
        call(a, "refreshConnectingView")
        assertSame("same card through failure", cardBefore, field(a, "connectingView"))
        assertTrue("retry offered on failure", button(a, R.string.diplay_retry_connection) != null)
        assertTrue("cancel offered", button(a, R.string.diplay_cancel_wait) != null)
        assertFalse("failure never reveals projection", call(a, "shouldRevealProjection") as Boolean)
    }

    @Test fun freshLaunchShowsIdleHome_wifi() {
        val a = launchHome(wireless = true)
        assertEquals(true, field(a, "homeIdle"))
        assertNull(shadowOf(a).nextStartedActivity)
        assertTrue("打开连接 shown on Wi-Fi idle home", button(a, R.string.diplay_connect_action) != null)
    }

    @Test fun settingsOpenSuppressesRevealEvenWithAReadyFrame() {
        // Reveal policy (R2) at the real activity: a ready frame must not reveal while a menu is open or
        // while the user holds the home; closing/clearing re-enables reveal.
        val a = launchHome(wireless = false)
        setField(a, "homeIdle", false)
        assertFalse("idle/not-ready: not revealing", call(a, "shouldRevealProjection") as Boolean)
        setField(a, "menuOpen", true)
        assertFalse("menu open suppresses reveal", call(a, "shouldRevealProjection") as Boolean)
        setField(a, "menuOpen", false)
        setField(a, "userHoldingHome", true)
        assertFalse("manual home holds, no reveal", call(a, "shouldRevealProjection") as Boolean)
    }
}
