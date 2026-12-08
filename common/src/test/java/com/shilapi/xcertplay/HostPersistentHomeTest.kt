package com.shilapi.xcertplay

import android.widget.FrameLayout
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import java.util.concurrent.ExecutorService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Real-Android (Robolectric) boundary tests for the persistent host home (ADR-0015): the production
 * CarPlayHostActivity now IS the launcher/home shell and must, from a fresh launch, show the IDLE home
 * (打开连接 / choose iPhone) WITHOUT auto-starting a connection or jumping to another Activity; 打开连接
 * starts the connection IN-PLACE; cancel returns to the in-place idle home. The reveal to full-screen is
 * gated on a real current-session MAIN frame (CarPlayWindowChrome / ADR-0014), covered separately.
 *
 * LIMIT (honest): SDK29 Robolectric cannot exercise the SDK18 launcher/boot entry, USB attach, VPN
 * consent or the physical OEM bar visibility / first-frame reveal timing. Those require on-vehicle
 * validation by the coordinator; these tests pin the UI-boundary contract only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class HostPersistentHomeTest {
    private lateinit var activity: CarPlayHostActivity

    private fun setField(name: String, value: Any?) =
        CarPlayHostActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)

    private fun field(name: String): Any? =
        CarPlayHostActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)

    private fun call(name: String, vararg args: Pair<Class<*>, Any?>): Any? {
        val m = CarPlayHostActivity::class.java.getDeclaredMethod(name, *args.map { it.first }.toTypedArray())
        m.isAccessible = true
        return m.invoke(activity, *args.map { it.second }.toTypedArray())
    }

    @Before fun setUp() {
        CarPlayBackgroundSession.clear()
        activity = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        (field("teardownExecutor") as ExecutorService).shutdownNow()
        (field("airPlayCommandExecutor") as ExecutorService).shutdownNow()
    }

    @After fun tearDown() { CarPlayBackgroundSession.clear() }

    private fun connectingView(): DiPlayConnectionView {
        call("showConnectingPanel", FrameLayout::class.java to FrameLayout(activity))
        return field("connectingView") as DiPlayConnectionView
    }

    private fun android.view.View.buttons(): Sequence<android.widget.Button> = when (this) {
        is android.widget.Button -> sequenceOf(this)
        is android.view.ViewGroup -> (0 until childCount).asSequence().flatMap { getChildAt(it).buttons() }
        else -> emptySequence()
    }

    private fun titles(view: DiPlayConnectionView): Set<String> =
        view.buttons().map { it.text.toString() }.toSet()

    @Test fun idleHomeShowsConnectActionAndNoCancel() {
        setField("homeIdle", true)
        setField("currentConnectionStatus", null)
        val view = connectingView()
        call("refreshConnectingView")
        val t = titles(view)
        assertTrue("打开连接 present on idle home",
            t.contains(activity.getString(R.string.diplay_connect_action)))
        assertFalse("no cancel on idle home (nothing to cancel)",
            t.contains(activity.getString(R.string.diplay_cancel_wait)))
        // B: settings is the header's second tab (approved .tabs), not a card action.
        val settings = (field("homeShell") as DiPlayScreenShell).header.tabs.settingsTab
        assertEquals("settings reachable from idle home", activity.getString(R.string.settings), settings.text.toString())
        assertTrue(settings.isEnabled)
        assertFalse("settings is no longer a card action", t.contains(activity.getString(R.string.settings)))
    }

    @Test fun connectingStateShowsCancelNotConnect() {
        setField("homeIdle", false)
        setField("currentConnectionStatus", CarPlayStatus.Pairing)
        val view = connectingView()
        call("refreshConnectingView")
        val t = titles(view)
        assertTrue("cancel present while connecting", t.contains(activity.getString(R.string.diplay_cancel_wait)))
        assertFalse("no 打开连接 while already connecting",
            t.contains(activity.getString(R.string.diplay_connect_action)))
    }

    @Test fun showHostHomeReturnsToIdleInPlaceWithoutNavigation() {
        setField("homeIdle", false)
        setField("currentConnectionStatus", CarPlayStatus.Failed("boom"))
        call("showHostHome")
        assertEquals("returns to idle", true, field("homeIdle"))
        assertNull("connecting status cleared", field("currentConnectionStatus"))
        assertNull("no Activity launched when returning home in-place", shadowOf(activity).nextStartedActivity)
    }

    @Test fun idleHomeDoesNotAutoStartAConnection() {
        setField("homeIdle", true)
        call("maybeStartCarPlay")
        assertNull("idle home must not start a controller", field("controller"))
        assertNull("idle home must not launch any Activity", shadowOf(activity).nextStartedActivity)
    }
}
