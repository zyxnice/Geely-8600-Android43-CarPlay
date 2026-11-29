package com.shilapi.xcertplay

import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import java.util.concurrent.ExecutorService
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** PM regression of production Android views with no controller, decoder, ADB or real transport. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "zh-rCN-w1920dp-h720dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class PmSingleWindowViewRegressionTest {
    private lateinit var activity: CarPlayHostActivity

    @Before fun prepare() {
        activity = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        CarPlayBackgroundSession.clear()
    }

    @After fun cleanup() {
        for (name in listOf("teardownExecutor", "airPlayCommandExecutor")) {
            (field(name) as ExecutorService).shutdownNow()
        }
        CarPlayBackgroundSession.clear()
    }

    @Test fun bothTransportsShowSharedHomeBeforeAnyVideoOutput() {
        val root = buildViews()
        for (wireless in listOf(false, true)) {
            activity.javaClass.getDeclaredField("wirelessEnabled").apply { isAccessible = true }
                .setBoolean(activity, wireless)
            invoke("updateDebugOverlays")
            val panel = field("usbWaitingPanel") as ViewGroup
            assertTrue("shared home visible before video, wireless=$wireless", panel.visibility == View.VISIBLE)
            assertTrue("actual shared home component exists", panel.hasHomeComponent())
        }
        assertTrue(root.childCount > 0)
    }

    @Test fun configurationChangeMustRebuildSharedHomeControls() {
        buildViews()
        val panel = field("usbWaitingPanel") as ViewGroup
        assertTrue("precondition: real home content exists", panel.hasHomeComponent())
        val changed = Configuration(activity.resources.configuration).apply { screenWidthDp = 1280 }
        activity.onConfigurationChanged(changed)
        assertTrue("configuration change must not leave an empty visible home panel", panel.hasHomeComponent())
    }

    private fun buildViews(): ViewGroup = invoke("buildContentView") as ViewGroup
    private fun field(name: String): Any? = activity.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(activity)
    private fun invoke(name: String): Any? = activity.javaClass.getDeclaredMethod(name)
        .apply { isAccessible = true }.invoke(activity)
    private fun View.hasHomeComponent(): Boolean = this is DiPlayConnectionView ||
        (this is ViewGroup && (0 until childCount).any { getChildAt(it).hasHomeComponent() })
}
