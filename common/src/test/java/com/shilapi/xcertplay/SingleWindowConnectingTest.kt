package com.shilapi.xcertplay

import android.widget.FrameLayout
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import java.util.concurrent.ExecutorService
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Real-Android (Robolectric) integration test of the single-home-window seam on the actual production
 * CarPlayHostActivity: the shared DiPlayConnectionView renders the connecting/failure experience with
 * the real home actions (cancel/retry/switch-phone/settings) via the activity's own
 * refreshConnectingView() mapping, exercised through the established reflection pattern
 * (CarPlayCloseGateTest). Current-main-stream reveal readiness is owned by AndroidMediaSink (per-epoch,
 * covered by PmMainVideoReadinessRegressionTest), not this activity. Synthetic connection status events
 * are clearly labelled; no real transport/decoder/CarPlay hardware is involved (vehicle/emulator gap).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SingleWindowConnectingTest {
    private lateinit var activity: CarPlayHostActivity

    private fun field(name: String): Any? =
        CarPlayHostActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)

    private fun setField(name: String, value: Any?) =
        CarPlayHostActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)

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

    @After fun tearDown() {
        (field("homePhonePicker") as DiPlayHomePhonePicker).dispose()
        CarPlayBackgroundSession.clear()
    }

    private fun connectingView(): DiPlayConnectionView {
        // Build the shared connecting panel (DiPlayConnectionView) via the production path.
        call("showConnectingPanel", FrameLayout::class.java to FrameLayout(activity))
        return field("connectingView") as DiPlayConnectionView
    }

    private fun android.view.View.buttons(): Sequence<android.widget.Button> = when (this) {
        is android.widget.Button -> sequenceOf(this)
        is android.view.ViewGroup -> (0 until childCount).asSequence().flatMap { getChildAt(it).buttons() }
        else -> emptySequence()
    }

    private fun buttonTitles(view: DiPlayConnectionView): Set<String> =
        view.buttons().map { it.text.toString() }.toSet()

    @Test fun connectingStateShowsSharedViewWithCancelAndSettingsNotRetry() {
        setField("currentConnectionStatus", CarPlayStatus.Pairing)
        val view = connectingView()
        call("refreshConnectingView")
        val titles = buttonTitles(view)
        assertTrue("cancel present", titles.contains(activity.getString(R.string.diplay_cancel_wait)))
        // B: settings lives in the header tabs of the same shell (approved .tabs), not in the card.
        val settings = (field("homeShell") as DiPlayScreenShell).header.tabs.settingsTab
        assertEquals("settings present", activity.getString(R.string.settings), settings.text.toString())
        assertFalse("no retry while connecting", titles.contains(activity.getString(R.string.diplay_retry_connection)))
    }

    @Test fun failedStateShowsRetryInSharedView() {
        setField("currentConnectionStatus", CarPlayStatus.Failed("boom"))
        val view = connectingView()
        call("refreshConnectingView")
        val titles = buttonTitles(view)
        assertTrue("retry present on failure", titles.contains(activity.getString(R.string.diplay_retry_connection)))
        assertTrue("cancel still present", titles.contains(activity.getString(R.string.diplay_cancel_wait)))
    }

    @Test fun switchPhoneActionKeepsThePickerInsideTheCurrentHome() {
        // The persistent host now owns selection: a switch must update its right card without a new Activity.
        setField("wirelessEnabled", true)
        setField("currentConnectionStatus", CarPlayStatus.WaitingForIphone)
        val view = connectingView()
        call("refreshConnectingView")
        // B: while connecting, the phone is changed from the .phone-row (更换), not a separate action button.
        assertFalse(buttonTitles(view).contains(activity.getString(R.string.diplay_switch_phone)))
        assertTrue("switch-phone must be clickable", view.phoneRow.performClick())

        val started = org.robolectric.Shadows.shadowOf(activity).nextStartedActivity
        assertTrue("switch-phone must keep the current home", started == null)
        assertTrue("phone choices remain in the existing connection card", view.phonePickerVisible)
    }

    @Test fun wiredConnectingViewOmitsSwitchPhone() {
        // USB (not wireless): no phone picker to offer, so the switch-phone action must be absent.
        setField("wirelessEnabled", false)
        setField("currentConnectionStatus", CarPlayStatus.WaitingForIphone)
        val view = connectingView()
        call("refreshConnectingView")
        assertFalse("no switch-phone on wired",
            buttonTitles(view).contains(activity.getString(R.string.diplay_switch_phone)))
        assertEquals("no phone row on wired (USB uses the plugged-in iPhone)", android.view.View.GONE, view.phoneRow.visibility)
    }
}
