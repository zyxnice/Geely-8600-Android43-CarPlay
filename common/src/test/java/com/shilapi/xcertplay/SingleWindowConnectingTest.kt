package com.shilapi.xcertplay

import android.widget.FrameLayout
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import java.util.concurrent.ExecutorService
import org.junit.After
import org.junit.Assert.assertFalse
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
        assertTrue("settings present", titles.contains(activity.getString(R.string.settings)))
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

    @Test fun switchPhoneActionLaunchesHomeWithChoosePhoneExtra() {
        // Wireless: the connecting view offers "switch phone"; clicking it must route back to the home
        // window carrying EXTRA_CHOOSE_PHONE so DiPlayActivity opens the picker even on the same transport
        // (consumed end-to-end in DiPlayStartupTest.switchPhoneExtraOpensTheHomePhonePickerAndIsConsumedOnce).
        setField("wirelessEnabled", true)
        setField("currentConnectionStatus", CarPlayStatus.WaitingForIphone)
        val view = connectingView()
        call("refreshConnectingView")
        val switchPhone = view.buttons().single { it.text == activity.getString(R.string.diplay_switch_phone) }
        assertTrue("switch-phone must be clickable", switchPhone.performClick())

        val started = org.robolectric.Shadows.shadowOf(activity).nextStartedActivity
        assertTrue("switch-phone must launch the home window",
            started != null && started.component?.className == DiPlayActivity::class.java.name)
        assertTrue("home launch must carry the choose-phone extra", started!!.hasExtra(EXTRA_CHOOSE_PHONE))
    }

    @Test fun wiredConnectingViewOmitsSwitchPhone() {
        // USB (not wireless): no phone picker to offer, so the switch-phone action must be absent.
        setField("wirelessEnabled", false)
        setField("currentConnectionStatus", CarPlayStatus.WaitingForIphone)
        val view = connectingView()
        call("refreshConnectingView")
        assertFalse("no switch-phone on wired",
            buttonTitles(view).contains(activity.getString(R.string.diplay_switch_phone)))
    }
}
