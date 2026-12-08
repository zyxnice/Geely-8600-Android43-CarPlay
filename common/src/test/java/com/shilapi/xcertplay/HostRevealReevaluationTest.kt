// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.content.ComponentName
import android.content.Intent
import android.content.res.Configuration
import android.os.Looper
import android.view.View
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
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
import org.robolectric.shadows.ShadowLog
import java.time.Duration
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * A user overlay (phone picker, 诊断说明) holds the Host home while the CURRENT MAIN is ready; once the user
 * closes it the home must be revealed at once and exactly once. The MAIN-ready notification fires only once
 * per epoch, so the close itself must leave a consistent state for the single re-evaluation it triggers.
 *
 * Real CarPlayHostActivity, real DiPlayHomePhonePicker / DiPlayConnectionView, a real AndroidMediaSink whose
 * current-epoch MAIN is marked rendered through its own notify method (as DiagnosticsProjectionHoldTest).
 * This proves the Host's reveal policy and state, not that a head unit received or presented a picture.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "zh-rCN-w1920dp-h590dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class HostRevealReevaluationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val sinks = mutableListOf<AndroidMediaSink>()
    private val activities = mutableListOf<ActivityController<*>>()

    @Before fun setUp() {
        app.getSharedPreferences("diplay", 0).edit().clear().commit()
        AirPlayPersistence.saveGeelyBluetoothConnectionEnabled(app, false)
        CarPlayBackgroundSession.clear()
        shadowOf(app).declareComponentUnbindable(ComponentName(
            "com.ts.car.someip.service", "com.ts.car.someip.service.manager.SomeIpServerService"))
        setBootstrapReady(true)
        ShadowLog.reset()
    }

    @After fun tearDown() {
        activities.asReversed().forEach { runCatching { it.close() } }
        CarPlayBackgroundSession.active = false
        CarPlayBackgroundSession.clear()
        sinks.forEach { it.close() }
        setBootstrapReady(false)
    }

    private fun setBootstrapReady(ready: Boolean) {
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }
            .setBoolean(DiPlayBootstrap, ready)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun get(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun set(target: Any, name: String, value: Any?) =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)

    private fun call(target: Any, name: String): Any? =
        target.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(target)

    /** Reveals logged by the Host (one per home-panel -> projection transition). */
    private fun reveals(): Int = ShadowLog.getLogsForTag("DiPlayUsbTiming")
        .count { it.msg.contains("event=main_connection_panel_hidden") }

    private inner class Host(wireless: Boolean) {
        val lifecycle: ActivityController<CarPlayHostActivity> =
            Robolectric.buildActivity(CarPlayHostActivity::class.java, Intent()).also { activities += it }
        val activity: CarPlayHostActivity = lifecycle.create().start().resume().visible().get()
        val sink = AndroidMediaSink().also { sinks += it; it.onScreenStreamActive(110, true) }
        val view get() = get(activity, "connectingView") as DiPlayConnectionView
        val picker get() = get(activity, "homePhonePicker") as DiPlayHomePhonePicker
        val homeShown get() = (get(activity, "usbWaitingPanel") as View).visibility == View.VISIBLE

        init {
            set(activity, "wirelessEnabled", wireless)
            set(activity, "sink", sink)
            set(activity, "homeIdle", false)
            set(activity, "currentConnectionStatus", CarPlayStatus.WaitingForIphone)
            refresh()
            assertTrue("connecting, before any MAIN frame: the home is shown", homeShown)
        }

        /** What the sink's MAIN-ready listener posts for the current controller. */
        fun refresh() { call(activity, "updateDebugOverlays"); idle() }

        /** The renderer's real output callback for the CURRENT MAIN epoch. */
        fun renderMain() {
            val epoch = AndroidMediaSink::class.java.getDeclaredField("mainStreamEpoch")
                .apply { isAccessible = true }.getInt(sink)
            sink.javaClass.getDeclaredMethod("notifyMainPictureRendered", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(sink, epoch)
            assertTrue("positive control: the current MAIN is really ready", sink.mainVideoReady())
        }

        /** 换一台 iPhone / the phone row: the real picker, its paired-phone lookup drained. */
        fun openPicker() {
            picker.open(true)
            val executor = picker.javaClass.getDeclaredField("executor").apply { isAccessible = true }
                .get(picker) as ExecutorService
            executor.submit {}.get(3, TimeUnit.SECONDS)
            idle()
            assertTrue(picker.visible)
            assertTrue("the picker sheet is shown in the card", view.phonePickerVisible)
        }
    }

    @Test fun cancellingThePhonePickerAfterTheCurrentMainIsReadyRevealsAtOnceAndOnce() {
        val host = Host(wireless = true)
        host.openPicker()
        host.renderMain()
        host.refresh()                                   // MAIN-ready listener while the picker is open
        assertTrue("the open picker holds the home", host.homeShown)
        assertEquals(0, reveals())

        host.activity.onBackPressedDispatcher.onBackPressed()   // the user cancels the picker
        idle()
        assertFalse("picker closed", host.picker.visible)
        assertFalse("its sheet closed in the same step", host.view.phonePickerVisible)
        assertFalse("the ready projection is revealed by the cancel itself", host.homeShown)
        assertEquals("revealed exactly once", 1, reveals())

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        host.refresh()
        assertFalse(host.homeShown)
        assertEquals("no second reveal", 1, reveals())
    }

    @Test fun cancellingThePhonePickerBeforeMainKeepsTheHomeUntilTheFirstPicture() {
        val host = Host(wireless = true)
        host.openPicker()
        host.activity.onBackPressedDispatcher.onBackPressed()
        idle()
        assertFalse(host.view.phonePickerVisible)
        assertTrue("no picture yet: the home stays", host.homeShown)
        host.renderMain()
        host.refresh()
        assertFalse(host.homeShown)
        assertEquals(1, reveals())
    }

    @Test fun aConfigurationChangeKeepsTheOpenDiagnosticsAndItsCloseRevealsOnce() {
        val host = Host(wireless = false)
        val before = host.view
        assertTrue("诊断说明 offered", before.statusPane.diagnosticsButton()!!.performClick())
        idle()
        assertTrue(before.diagnosticsVisible)
        val fullText = before.diagnosticsFullText
        host.renderMain()
        host.refresh()
        assertTrue("the open pane holds the home", host.homeShown)

        val night = Configuration(host.activity.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
        }
        host.activity.onConfigurationChanged(night)
        idle()
        val after = host.view
        assertNotSame("the Host rebuilt its connection view", before, after)
        assertTrue("the rebuilt view keeps the pane the user is reading", after.diagnosticsVisible)
        assertEquals("with the same full text", fullText, after.diagnosticsFullText)
        assertTrue("and still holds the home", host.homeShown)
        assertEquals(0, reveals())

        assertTrue((get(after, "diagPane") as DiPlayDiagPane).back.performClick())   // the user's close
        idle()
        assertFalse(after.diagnosticsVisible)
        assertFalse("closing reveals the ready projection", host.homeShown)
        assertEquals("exactly once", 1, reveals())
        host.refresh()
        assertEquals(1, reveals())
    }
}
