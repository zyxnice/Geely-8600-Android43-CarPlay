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
 * the real home actions (cancel/retry/settings), and the projection reveal uses current-epoch MAIN
 * frame readiness (not stream-active). Drives the production object MainVideoReadiness the activity
 * holds, and the activity's own refreshConnectingView() mapping, via the established reflection
 * pattern (CarPlayCloseGateTest). Synthetic connection status/readiness events are clearly labelled;
 * no real transport/decoder/CarPlay hardware is involved (that remains a vehicle/emulator gap).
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

    @Test fun revealReadinessIsPerEpochMainFrame_notStreamActive() {
        val readiness = field("mainVideoReadiness") as MainVideoReadiness
        // stream active but no frame yet -> not ready (no premature reveal)
        readiness.onMainStreamActive(true)
        assertFalse(readiness.shouldRevealVideo(mainStreamActive = true))
        // first real main frame -> ready
        readiness.onMainFrameRendered()
        assertTrue(readiness.shouldRevealVideo(mainStreamActive = true))
        // counterexample: stream ends, new stream active, no new frame -> not ready
        readiness.onMainStreamActive(false)
        readiness.onMainStreamActive(true)
        assertFalse(readiness.shouldRevealVideo(mainStreamActive = true))
    }
}
