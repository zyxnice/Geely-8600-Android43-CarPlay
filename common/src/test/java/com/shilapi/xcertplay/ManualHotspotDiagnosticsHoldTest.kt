// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.content.ComponentName
import android.net.wifi.WifiManager
import android.os.Looper
import android.view.KeyEvent
import android.view.Surface
import android.view.View
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.util.concurrent.PausedExecutorService
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowWifiManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * MANUAL car hotspot: DiPlayActivity.onResume submits the real asynchronous READ_STATE. Its result can
 * arrive at any time, e.g. while the user reads 诊断说明 over a session whose MAIN becomes ready. The
 * result must update the home in place: the open pane (with its full text and focus) stays, the session
 * is not entered under it, and the user's close enters the current session exactly once.
 *
 * The read is the production one end to end: CarHotspotTools.readState on the real hotspot worker calls
 * WifiManager.getWifiApState (reflectively, as on the car); only that platform call is held by
 * [GatedApState] until the test releases it with a raw AOSP state, then the worker's real main-thread
 * completion runs. Real Activity, real AndroidMediaSink MAIN readiness, real never-started controllers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [ManualHotspotDiagnosticsHoldTest.GatedApState::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ManualHotspotDiagnosticsHoldTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val sinks = mutableListOf<AndroidMediaSink>()
    private val controllers = mutableListOf<CarPlayController>()
    private val activities = mutableListOf<ActivityController<*>>()

    /** Holds the platform AP-state read (the call CarHotspotTools.readState makes) until released. */
    @Implements(WifiManager::class)
    class GatedApState : ShadowWifiManager() {
        companion object {
            @Volatile var reached = CountDownLatch(1)
            @Volatile var release = CountDownLatch(1)
            @Volatile var raw = AOSP_DISABLED
            fun reset() { release.countDown(); reached = CountDownLatch(1); release = CountDownLatch(1) }
            fun complete(state: Int) { raw = state; release.countDown() }
        }
        @Implementation fun getWifiApState(): Int {
            reached.countDown()
            release.await(10, TimeUnit.SECONDS)
            return raw
        }
    }

    @Before fun setUp() {
        GatedApState.reset()
        setBootstrapReady(false)                       // setup stays PREPARING unless a test runs it
        CarPlayBackgroundSession.clear()
        shadowOf(app).declareComponentUnbindable(ComponentName(
            "com.ts.car.someip.service", "com.ts.car.someip.service.manager.SomeIpServerService"))
    }

    @After fun tearDown() {
        GatedApState.complete(AOSP_DISABLED)   // never leave the shared hotspot worker blocked
        awaitHotspotWorkerIdle()
        activities.asReversed().forEach { runCatching { it.close() } }
        CarPlayBackgroundSession.active = false
        CarPlayBackgroundSession.clear()
        controllers.forEach { it.close(); it.awaitClosed(2000) }
        sinks.forEach { it.close() }
        RuntimeEnvironment.setFontScale(1f)
        setBootstrapReady(false)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun get(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun call(target: Any, name: String): Any? =
        target.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(target)

    private fun awaitHotspotWorkerIdle() {
        val busy = DiPlayActivity::class.java.getDeclaredField("hotspotOperationBusy").apply { isAccessible = true }
            .get(null) as java.util.concurrent.atomic.AtomicBoolean
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (busy.get() && System.nanoTime() < end) Thread.sleep(5)
        idle()
    }

    /** The home as the user opens it in MANUAL mode; onResume's real READ_STATE is now held at the platform. */
    private fun manualHome(): DiPlayActivity {
        AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.MANUAL)
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java)
        activities += controller
        val activity = controller.get()
        (get(activity, "setupExecutor") as ExecutorService).shutdownNow()
        activity.javaClass.getDeclaredField("setupExecutor").apply { isAccessible = true }
            .set(activity, PausedExecutorService())
        controller.setup()
        assertTrue("onResume's READ_STATE reached the platform AP-state read on the hotspot worker",
            GatedApState.reached.await(5, TimeUnit.SECONDS))
        assertNull("the state is still unknown", get(activity, "carHotspotEnabledSnapshot"))
        return activity
    }

    /** Release the platform read with [raw]; the worker's real completion is then delivered on the main thread. */
    private fun deliverLateState(activity: DiPlayActivity, raw: Int) {
        GatedApState.complete(raw)
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < end) {
            idle()
            if (get(activity, "carHotspotEnabledSnapshot") != null) return
            Thread.sleep(5)
        }
        fail("the READ_STATE completion was not delivered")
    }

    private fun installSession(context: android.content.Context, ready: Boolean, wireless: Boolean = false): AndroidMediaSink {
        val current = CarPlayController(context,
            CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL, identification = Iap2IdentificationConfig(
                name = "test", modelIdentifier = "test", manufacturer = "test", serialNumber = "test",
                firmwareVersion = "1", hardwareVersion = "1", carPlayUsbInterfaceNumber = 3)),
            AirPlayConfig(deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                sourceVersion = "1", main = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 720)),
            AirPlayIdentity.generate(), PairingStore(), object : AirPlaySessionListener {},
            object : AirPlayMediaHandler {}, {})
        controllers += current
        val sink = AndroidMediaSink().also { sinks += it; it.onScreenStreamActive(110, true) }
        if (ready) renderMain(sink)
        CarPlayBackgroundSession.store(current, sink, 1920, 720, Any(),
            CarPlaySessionDisplay(1920, 720, Surface.ROTATION_0, true, true, 1920, 720),
            CarPlayBackgroundSession.Target(wireless, null, null)) {}
        return sink
    }

    private fun renderMain(sink: AndroidMediaSink) {
        sink.javaClass.getDeclaredMethod("notifyMainPictureRendered", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(sink, 1)
        assertTrue("positive control: the current MAIN is really ready", sink.mainVideoReady())
    }

    private fun home(activity: DiPlayActivity) = get(activity, "connectionView") as DiPlayConnectionView

    /** refreshStatus as the 1 s tick runs it. */
    private fun tick(activity: DiPlayActivity) { call(activity, "refreshStatus"); idle() }

    private fun started(activity: DiPlayActivity) = shadowOf(activity).nextStartedActivity?.component?.className

    private fun closeByUser(view: DiPlayConnectionView) {
        assertTrue((get(view, "diagPane") as DiPlayDiagPane).back.performClick())
        idle()
    }

    private fun lateStateKeepsTheDiagnosticsAndEntersOnceAfterTheClose(raw: Int) {
        val activity = manualHome()
        val sink = installSession(activity, ready = false)
        tick(activity)
        val view = home(activity)
        assertTrue(view.statusPane.diagnosticsButton()!!.performClick())
        tick(activity)                                     // arms the deferred entry for this session
        CarPlayBackgroundSession.active = true
        renderMain(sink)
        tick(activity)
        assertTrue(view.diagnosticsVisible)
        assertNull("positive control: no entry under the open pane before the late state", started(activity))

        deliverLateState(activity, raw)

        assertNull("the ready session does not take the screen under the pane", started(activity))
        assertTrue("the pane the user is reading is still open on the home", home(activity).diagnosticsVisible)
        assertSame("the late hotspot state updates the home in place", view, home(activity))
        tick(activity)
        assertNull(started(activity))
        closeByUser(view)
        assertEquals("the user's close enters the current ready session",
            CarPlayHostActivity::class.java.name, started(activity))
        tick(activity)
        assertNull("exactly once", started(activity))
    }

    @Test fun lateEnabledStateKeepsTheOpenDiagnosticsAndTheReadySessionEntersOnceAfterTheUserCloses() =
        lateStateKeepsTheDiagnosticsAndEntersOnceAfterTheClose(AOSP_ENABLED)

    @Test fun lateDisabledStateKeepsTheOpenDiagnosticsAndTheReadySessionEntersOnceAfterTheUserCloses() =
        lateStateKeepsTheDiagnosticsAndEntersOnceAfterTheClose(AOSP_DISABLED)

    /**
     * Large font: the cut description (the real English Wi-Fi connecting guidance at 590 / font 1.3), opened
     * by D-pad, keeps its full text and focus through the late state; Back returns focus to it.
     */
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "en-w1920dp-h590dp-mdpi")
    fun lateStateKeepsTheFullTextAndFocusOfAnOpenedCutDescription() {
        RuntimeEnvironment.setFontScale(1.3f)
        for (raw in intArrayOf(AOSP_ENABLED, AOSP_DISABLED)) {
            val activity = manualHome()
            installSession(activity, ready = false, wireless = true)
            tick(activity)
            val view = home(activity)
            val lede = view.statusPane.lede
            val full = view.model!!.body!!
            assertTrue("positive control ($raw): the description is cut at 590 / font 1.3: ${lede.text}",
                view.statusPane.ledeTruncated && lede.isFocusable)
            assertTrue(lede.requestFocusFromTouch())       // D-pad user: out of touch mode, on the description
            assertFalse(lede.isInTouchMode)
            assertTrue(lede.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)))
            assertTrue(lede.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER)))
            idle()
            val back = (get(view, "diagPane") as DiPlayDiagPane).back
            assertTrue(view.diagnosticsVisible)
            assertEquals(full, view.diagnosticsBody.text.toString())
            assertTrue("focus moved into the pane", back.isFocused)

            deliverLateState(activity, raw)

            val now = home(activity)
            assertTrue("($raw) the pane is still open on the home", now.diagnosticsVisible)
            assertEquals("($raw) full text still shown", View.VISIBLE, now.diagnosticsBody.visibility)
            assertEquals(full, now.diagnosticsBody.text.toString())
            assertTrue("($raw) focus still on the pane's back control", back.isFocused)
            assertSame("($raw) updated in place", view, now)
            activity.onBackPressedDispatcher.onBackPressed()
            idle()
            assertFalse(view.diagnosticsVisible)
            assertTrue("($raw) Back returns focus to the description that opened the pane", lede.isFocused)

            activities.removeAt(activities.lastIndex).close()
            CarPlayBackgroundSession.clear()
            GatedApState.reset()
        }
    }

    /** The reason for the late read is unchanged: on the plain READY Wi-Fi home an off hotspot is shown. */
    @Test fun lateDisabledStateStillShowsTheHotspotReminderOnTheReadyWifiHome() {
        AirPlayPersistence.saveWirelessEnabled(app, true)
        DiPlayPreferences.saveAutoConnect(app, false)
        val activity = manualHome()
        setBootstrapReady(true)                            // the real setup task, with an already-validated identity
        assertEquals(1, (get(activity, "setupExecutor") as PausedExecutorService).runAll())
        idle()
        val view = home(activity)
        assertEquals(DiPlayHomeState.IDLE, view.model?.state)
        val off = app.getString(R.string.diplay_car_hotspot_off)
        assertFalse("unknown state: no reminder yet", view.model?.title == off)

        deliverLateState(activity, AOSP_DISABLED)

        assertEquals("the off hotspot is shown on the ready Wi-Fi home", off, home(activity).model?.title)
        assertEquals(app.getString(R.string.diplay_car_hotspot_off_hint), home(activity).model?.body)
        assertSame("in place", view, home(activity))
    }

    private fun setBootstrapReady(ready: Boolean) {
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }
            .setBoolean(DiPlayBootstrap, ready)
    }

    private companion object {
        const val AOSP_DISABLED = 11
        const val AOSP_ENABLED = 13
    }
}
