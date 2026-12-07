// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.view.Surface
import android.view.View
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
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
import org.robolectric.android.util.concurrent.PausedExecutorService
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.ExecutorService

/**
 * The 诊断说明 pane is a user overlay over the home: while it is open a CURRENT session's real MAIN frame
 * must not take the screen away (Host reveal / DiPlayActivity deferred entry), a new state bound under it
 * (connected: no 诊断说明 entry) must not close it, and closing it re-evaluates the same session once.
 * Real Activities, a real AndroidMediaSink with its current-epoch MAIN picture marked rendered, real
 * never-started controllers; no iPhone, transport or credentials.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class DiagnosticsProjectionHoldTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val sinks = mutableListOf<AndroidMediaSink>()
    private val controllers = mutableListOf<CarPlayController>()
    private val activities = mutableListOf<ActivityController<*>>()

    @Before fun setUp() {
        CarPlayBackgroundSession.clear()
        shadowOf(app).declareComponentUnbindable(ComponentName(
            "com.ts.car.someip.service", "com.ts.car.someip.service.manager.SomeIpServerService"))
        setBootstrapReady(true)
    }

    @After fun tearDown() {
        activities.asReversed().forEach { runCatching { it.close() } }
        CarPlayBackgroundSession.active = false
        CarPlayBackgroundSession.clear()
        controllers.forEach { it.close(); it.awaitClosed(2000) }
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

    private fun newSink() = AndroidMediaSink().also { sinks += it; it.onScreenStreamActive(110, true) }

    /** The renderer's real output callback for the current MAIN epoch (covered by PmMainVideoReadiness). */
    private fun renderMain(sink: AndroidMediaSink) {
        sink.javaClass.getDeclaredMethod("notifyMainPictureRendered", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(sink, 1)
        assertTrue("positive control: the current MAIN is really ready", sink.mainVideoReady())
    }

    private fun openDiagnostics(view: DiPlayConnectionView) {
        assertTrue("诊断说明 offered", view.statusPane.diagnosticsButton()!!.performClick())
        assertTrue(view.diagnosticsVisible)
    }

    /** The pane's own back control (the user's close). */
    private fun closeDiagnostics(view: DiPlayConnectionView) {
        assertTrue((get(view, "diagPane") as DiPlayDiagPane).back.performClick())
        idle()
    }

    // ------------------------------------------------------------------------------------------ Host

    private inner class Host {
        val lifecycle: ActivityController<CarPlayHostActivity> =
            Robolectric.buildActivity(CarPlayHostActivity::class.java, Intent()).also { activities += it }
        val activity: CarPlayHostActivity = lifecycle.create().start().resume().visible().get()
        val sink = newSink()
        val view get() = get(activity, "connectingView") as DiPlayConnectionView
        val homeShown get() = (get(activity, "usbWaitingPanel") as View).visibility == View.VISIBLE
        val reveals get() = call(activity, "shouldRevealProjection") as Boolean

        init {
            set(activity, "sink", sink)
            set(activity, "homeIdle", false)
            set(activity, "currentConnectionStatus", CarPlayStatus.WaitingForIphone)
            refresh()
            assertTrue("connecting, before any MAIN frame: the home is shown", homeShown)
        }

        /** What onMainVideoRendered posts for the current controller. */
        fun refresh() { call(activity, "updateDebugOverlays"); idle() }
    }

    @Test fun hostKeepsTheOpenDiagnosticsWhenTheCurrentMainIsReadyAndRevealsOnceAfterClosing() {
        val host = Host()
        openDiagnostics(host.view)
        renderMain(host.sink)
        host.refresh()
        assertTrue("the pane the user is reading stays open", host.view.diagnosticsVisible)
        assertTrue("the home is kept", host.homeShown)
        assertFalse(host.reveals)
        closeDiagnostics(host.view)
        assertTrue("closing re-evaluates: the same ready session takes the screen", host.reveals)
        assertFalse("revealed by the close itself", host.homeShown)
        host.refresh()
        assertFalse("and stays revealed (no second transition back to the home)", host.homeShown)
    }

    @Test fun hostDoesNotRevealAReplacedMainAfterTheDiagnosticsClose() {
        val host = Host()
        openDiagnostics(host.view)
        renderMain(host.sink)
        host.refresh()
        host.sink.onScreenStreamActive(110, true)   // replacement MAIN setup: the old picture is stale
        closeDiagnostics(host.view)
        assertFalse(host.reveals)
        assertTrue("a stale MAIN does not take the screen", host.homeShown)
    }

    @Test fun hostBackClosesTheDiagnosticsFirstThenTheReadySessionReveals() {
        val host = Host()
        openDiagnostics(host.view)
        renderMain(host.sink)
        host.refresh()
        host.activity.onBackPressedDispatcher.onBackPressed()
        idle()
        assertFalse(host.view.diagnosticsVisible)
        assertEquals("Back from 诊断说明 is not a manual return home", false, get(host.activity, "userHoldingHome"))
        assertTrue(host.reveals)
        assertFalse(host.homeShown)
    }

    // ------------------------------------------------------------------------------- DiPlayActivity

    private fun installSession(ready: Boolean, wireless: Boolean = false): AndroidMediaSink {
        val home = activities.last().get() as android.content.Context
        val current = CarPlayController(home,
            CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL, identification = Iap2IdentificationConfig(
                name = "test", modelIdentifier = "test", manufacturer = "test", serialNumber = "test",
                firmwareVersion = "1", hardwareVersion = "1", carPlayUsbInterfaceNumber = 3)),
            AirPlayConfig(deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                sourceVersion = "1", main = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 720)),
            AirPlayIdentity.generate(), PairingStore(), object : AirPlaySessionListener {},
            object : AirPlayMediaHandler {}, {})
        controllers += current
        val sink = newSink()
        if (ready) renderMain(sink)
        CarPlayBackgroundSession.store(current, sink, 1920, 720, Any(),
            CarPlaySessionDisplay(1920, 720, Surface.ROTATION_0, true, true, 1920, 720),
            CarPlayBackgroundSession.Target(wireless, null, null)) {}
        return sink
    }

    private fun diPlayHome(): DiPlayActivity {
        setBootstrapReady(false)
        // As DiPlayStartupTest: keep the MANUAL car-hotspot state read (a real background read that completes
        // at an arbitrary time) out of these step-by-step cases. That read's late result over an open pane is
        // covered on its real path, gated at the platform call, by ManualHotspotDiagnosticsHoldTest.
        AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.WIFI_P2P)
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java)
        activities += controller
        val activity = controller.get()
        (get(activity, "setupExecutor") as ExecutorService).shutdownNow()
        set(activity, "setupExecutor", PausedExecutorService())
        controller.setup()
        return activity
    }

    /** refreshStatus as the 1 s tick runs it; the page under test is still the one the activity shows. */
    private fun refresh(activity: DiPlayActivity) {
        val view = get(activity, "connectionView")
        call(activity, "refreshStatus")
        idle()
        assertSame("the home was not re-rendered under the test", view, get(activity, "connectionView"))
    }

    private fun started(activity: DiPlayActivity) = shadowOf(activity).nextStartedActivity?.component?.className

    @Test fun diPlayHomeKeepsTheDiagnosticsOpenThroughConnectedAndEntersOnceAfterClosing() {
        val activity = diPlayHome()
        val sink = installSession(ready = false)
        refresh(activity)
        val view = get(activity, "connectionView") as DiPlayConnectionView
        openDiagnostics(view)
        refresh(activity)
        // The session connects and its MAIN picture is rendered while the user reads the pane.
        CarPlayBackgroundSession.active = true
        renderMain(sink)
        refresh(activity)
        assertEquals(DiPlayHomeState.CONNECTED, view.model?.state)
        assertTrue("a connected state bound under the pane does not close it", view.diagnosticsVisible)
        assertNull("no entry while the pane is open", started(activity))
        refresh(activity)
        assertNull(started(activity))
        closeDiagnostics(view)
        assertEquals("closing enters the same ready session", CarPlayHostActivity::class.java.name, started(activity))
        refresh(activity)
        assertNull("exactly once", started(activity))
    }

    /** A live session whose MAIN is ready while the user reads 诊断说明 (the deferred entry is armed). */
    private fun readySessionUnderOpenDiagnostics(activity: DiPlayActivity) {
        val sink = installSession(ready = false)
        refresh(activity)
        openDiagnostics(get(activity, "connectionView") as DiPlayConnectionView)
        refresh(activity)
        CarPlayBackgroundSession.active = true
        renderMain(sink)
        refresh(activity)
        assertNull("positive control: no entry under the open pane", started(activity))
    }

    @Suppress("UNCHECKED_CAST")
    private fun lifecycle(activity: DiPlayActivity) =
        activities.single { it.get() === activity } as ActivityController<DiPlayActivity>

    /** After a rebuild of the same home: the pane is open on the new view, nothing entered, close enters once. */
    private fun assertPaneKeptThenOneEntryOnClose(activity: DiPlayActivity, before: DiPlayConnectionView, why: String) {
        val now = get(activity, "connectionView") as DiPlayConnectionView
        assertTrue("$why: the home was really rebuilt (positive control)", now !== before)
        assertNull("$why: the ready session does not take the screen under the pane", started(activity))
        assertTrue("$why: the pane the user is reading is open again", now.diagnosticsVisible)
        refresh(activity)
        assertNull(started(activity))
        closeDiagnostics(now)
        assertEquals("$why: the user's close enters the current ready session",
            CarPlayHostActivity::class.java.name, started(activity))
        refresh(activity)
        assertNull("$why: exactly once", started(activity))
    }

    @Test fun diPlayHomeKeepsTheDiagnosticsThroughADayNightChange() {
        val activity = diPlayHome()
        readySessionUnderOpenDiagnostics(activity)
        val before = get(activity, "connectionView") as DiPlayConnectionView
        val night = android.content.res.Configuration(activity.resources.configuration).apply {
            uiMode = (uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
        lifecycle(activity).configurationChange(night)   // handled in place (configChanges uiMode): render()
        idle()
        assertPaneKeptThenOneEntryOnClose(activity, before, "day/night")
    }

    @Test fun diPlayHomeKeepsTheDiagnosticsWhenTheUserReturnsToIt() {
        val activity = diPlayHome()
        readySessionUnderOpenDiagnostics(activity)
        val before = get(activity, "connectionView") as DiPlayConnectionView
        lifecycle(activity).pause().stop()                 // e.g. the car's home key, then back to DiPlay
        idle()
        lifecycle(activity).restart().start().resume()
        idle()
        assertPaneKeptThenOneEntryOnClose(activity, before, "return")
    }

    @Test fun anExplicitNewIntentHomeStillShowsAFreshHomeAndDoesNotEnter() {
        val activity = diPlayHome()
        readySessionUnderOpenDiagnostics(activity)
        val before = get(activity, "connectionView") as DiPlayConnectionView
        lifecycle(activity).newIntent(Intent(app, DiPlayActivity::class.java))
        idle()
        val now = get(activity, "connectionView") as DiPlayConnectionView
        assertTrue(now !== before)
        assertFalse("an explicit navigation shows a fresh home", now.diagnosticsVisible)
        refresh(activity)
        assertNull("and, as before, drops the armed entry", started(activity))
    }

    /** Large font: the rebuilt pane shows the same full text of the cut description (real English guidance). */
    @Test @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-w1920dp-h590dp-mdpi")
    fun aRebuiltHomeKeepsTheFullTextOfTheOpenPane() {
        RuntimeEnvironment.setFontScale(1.3f)
        try {
            val activity = diPlayHome()
            installSession(ready = false, wireless = true)
            refresh(activity)
            val view = get(activity, "connectionView") as DiPlayConnectionView
            val full = view.model!!.body!!
            assertTrue("positive control: cut at 590 / font 1.3: ${view.statusPane.lede.text}",
                view.statusPane.ledeTruncated)
            assertTrue(view.statusPane.lede.performClick())
            assertEquals(full, view.diagnosticsFullText)
            val night = android.content.res.Configuration(activity.resources.configuration).apply {
                uiMode = (uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
            }
            lifecycle(activity).configurationChange(night)
            idle()
            val now = get(activity, "connectionView") as DiPlayConnectionView
            assertTrue(now !== view)
            assertTrue(now.diagnosticsVisible)
            assertEquals("the same full text after the rebuild", full, now.diagnosticsFullText)
        } finally {
            RuntimeEnvironment.setFontScale(1f)
        }
    }

    @Test fun diPlayHomeDoesNotEnterAReplacedSessionAfterTheDiagnosticsClose() {
        val activity = diPlayHome()
        installSession(ready = false)
        refresh(activity)
        val view = get(activity, "connectionView") as DiPlayConnectionView
        openDiagnostics(view)
        refresh(activity)
        CarPlayBackgroundSession.clear()
        installSession(ready = true)                   // a different session became ready meanwhile
        closeDiagnostics(view)
        assertNull("the old request does not enter a different session", started(activity))
    }
}
