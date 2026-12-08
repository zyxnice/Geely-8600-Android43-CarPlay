// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.content.ComponentName
import android.content.Intent
import android.bluetooth.BluetoothManager
import android.content.res.Configuration
import android.os.Looper
import android.view.Surface
import android.view.View
import android.view.ViewGroup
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
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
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
import org.robolectric.annotation.GraphicsMode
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
    private val controllers = mutableListOf<CarPlayController>()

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
        // A closed Controller is not yet a released Host: shutdown publishes completeClose on
        // mainHandler after its worker finishes. Drain both before destroying/clearing this fixture.
        controllers.forEach { it.close(); assertTrue("fixture Controller closed",it.awaitClosed(2000)) }
        activities.asReversed().forEach { lifecycle ->
            val original = lifecycle.get() as CarPlayHostActivity
            finishHostWorker(original)
            idle()
            // A successful switch may recreate the Activity in the completion we just delivered.
            val replacement = lifecycle.get() as CarPlayHostActivity
            if (replacement !== original) { finishHostWorker(replacement); idle() }
            lifecycle.close()
        }
        idle()
        assertNull("fixture cleanup must release its PendingClose",CarPlayBackgroundSession.pendingClose())
        assertFalse("fixture cleanup must finish its stop batch",CarPlayBackgroundSession.isStopping())
        CarPlayBackgroundSession.active = false
        CarPlayBackgroundSession.clear()
        sinks.forEach { it.close() }
        assertFalse("fixture cleanup must release its previous owner",CarPlayBackgroundSession.hasSession())
        setBootstrapReady(false)
    }

    private fun finishHostWorker(host: CarPlayHostActivity) {
        (get(host,"controller") as? CarPlayController)?.let {
            it.close()
            assertTrue("fixture Host Controller closed",it.awaitClosed(2000))
        }
        val teardown = get(host,"teardownExecutor") as ExecutorService
        if (teardown is PausedExecutorService) teardown.runAll()
        // This is the real single-thread Host executor. Graceful shutdown retains queued cleanup;
        // awaitTermination confirms its task has posted release before the main looper is drained.
        teardown.shutdown()
        assertTrue("fixture Host cleanup worker finished",teardown.awaitTermination(2,TimeUnit.SECONDS))
        (get(host,"airPlayCommandExecutor") as ExecutorService).shutdownNow()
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

        /**
         * The connected Wi-Fi session to [address] the Host serves (as DiagnosticsProjectionHoldTest: a
         * never-started controller and this Host's sink stored as the adoptable background session).
         */
        fun installSession(address: String, name: String) {
            val current = CarPlayController(activity,
                CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL, identification = Iap2IdentificationConfig(
                    name = "test", modelIdentifier = "test", manufacturer = "test", serialNumber = "test",
                    firmwareVersion = "1", hardwareVersion = "1", carPlayUsbInterfaceNumber = 3)),
                AirPlayConfig(deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                    sourceVersion = "1", main = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 720)),
                AirPlayIdentity.generate(), PairingStore(), object : AirPlaySessionListener {},
                object : AirPlayMediaHandler {}, {})
            controllers += current
            CarPlayBackgroundSession.store(current, sink, 1920, 720, Any(),
                CarPlaySessionDisplay(1920, 720, Surface.ROTATION_0, true, true, 1920, 720),
                CarPlayBackgroundSession.Target(true, address, name)) {}
            CarPlayBackgroundSession.active = true
        }

        /** The picker's real row for [name] (its name button is what a tap on the row selects). */
        fun row(name: String): DiPlayPickRow = generateSequence(listOf<View>(activity.window.decorView)) { level ->
            level.flatMap { v -> (v as? ViewGroup)?.let { g -> (0 until g.childCount).map(g::getChildAt) }.orEmpty() }
                .takeIf { it.isNotEmpty() }
        }.flatten().filterIsInstance<DiPlayPickRow>().single { it.nameButton.text.toString() == name }

        /**
         * The modal state the picker sheet sets on the card and the screen shell is gone; focus is not left in
         * the closed sheet. With [homeStays] (no reveal) focus must be back in the card (D-pad mode).
         */
        fun assertNoModalLeft(homeStays: Boolean = false) {
            val shell = DiPlayGlassShell.find(view) as DiPlayScreenShell
            assertNull("the shell has no modal layer left", get(shell, "modalLayer"))
            for (name in listOf("rail", "panel")) {
                val g = get(view, name) as ViewGroup
                assertEquals("$name is interactive again", ViewGroup.FOCUS_AFTER_DESCENDANTS, g.descendantFocusability)
            }
            assertEquals("the sheet is gone", View.GONE, (get(view, "sheet") as View).visibility)
            assertFalse("premise: D-pad (non-touch) mode, where focus is moved", view.isInTouchMode)
            assertNull("no focus left inside the closed sheet", (get(view, "sheet") as ViewGroup).findFocus())
            if (homeStays) assertNotNull("the home stays: focus returned into the card", view.findFocus())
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
        host.assertNoModalLeft()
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
        host.assertNoModalLeft(homeStays = true)
        assertTrue("no picture yet: the home stays", host.homeShown)
        host.renderMain()
        host.refresh()
        assertFalse(host.homeShown)
        assertEquals(1, reveals())
    }

    /** Empty-text control: Chinese, default font, the description fits, so the pane has no full text. */
    @Test fun aConfigurationChangeKeepsTheOpenDiagnosticsAndItsCloseRevealsOnce() {
        val host = Host(wireless = false)
        val before = host.view
        assertTrue("诊断说明 offered", before.statusPane.diagnosticsButton()!!.performClick())
        idle()
        assertTrue(before.diagnosticsVisible)
        val fullText = before.diagnosticsFullText
        assertNull("control premise: the description fit, no full text", fullText)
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

    /**
     * Positive premise for S2: English guidance at font 1.3 is really cut at 590 (measured with the host's
     * native text layout), so the pane carries a non-empty full text. It survives the rebuild verbatim, the
     * rebuilt pane is closable, and its close reveals the ready projection once.
     */
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-w1920dp-h590dp-mdpi")
    fun aRebuiltPaneKeepsItsRealFullTextAndItsCloseRevealsOnce() {
        RuntimeEnvironment.setFontScale(1.3f)
        try {
            AirPlayPersistence.saveGeelyBluetoothConnectionEnabled(app, true)
            val host = Host(wireless = false)
            set(host.activity, "geelyBluetoothEnabled", true)
            // the Host's real English recovery advice for an unconfirmed car-Bluetooth data path
            set(host.activity, "currentConnectionStatus",
                CarPlayStatus.Failed("H52 ANW connection not confirmed before timeout or cancellation"))
            host.refresh()
            val before = host.view
            val full = before.model!!.body!!
            assertTrue("positive premise: the description is cut at 590 / font 1.3: ${before.statusPane.lede.text}",
                before.statusPane.ledeTruncated)
            leaveTouchMode(host)
            assertFalse("premise: D-pad (non-touch) mode", before.isInTouchMode)
            before.openDiagnostics()          // what Enter on the focused 更多 description runs (its click listener)
            idle()
            val shown = before.diagnosticsFullText
            assertNotNull("the open pane carries the full text", shown)
            assertEquals(full, shown)
            assertTrue(shown!!.isNotBlank())
            host.renderMain()
            host.refresh()
            assertTrue(host.homeShown)

            val night = Configuration(host.activity.resources.configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
            }
            host.activity.onConfigurationChanged(night)
            idle()
            val after = host.view
            assertNotSame(before, after)
            assertFalse("the old view left the window (only its discarded shell holds it)", before.isAttachedToWindow)
            assertTrue(after.diagnosticsVisible)
            assertEquals("the same full text, verbatim", full, after.diagnosticsFullText)
            val back = (get(after, "diagPane") as DiPlayDiagPane).back
            assertTrue("the rebuilt pane is closable", back.isShown && back.isEnabled)
            assertFalse("premise: still D-pad (non-touch) mode", after.isInTouchMode)
            assertTrue("focus is on the rebuilt pane's close control", back.isFocused)
            assertTrue(host.homeShown)
            assertEquals(0, reveals())

            // the user's close with the keyboard / D-pad Esc (the pane's own key handling)
            assertTrue(after.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP,
                android.view.KeyEvent.KEYCODE_ESCAPE)))
            idle()
            assertFalse(after.diagnosticsVisible)
            assertFalse(host.homeShown)
            assertEquals(1, reveals())
        } finally {
            RuntimeEnvironment.setFontScale(1f)
        }
    }

    /** What ViewRootImpl does when a D-pad/keyboard key arrives in touch mode (API 29 hidden ensureTouchMode). */
    private fun leaveTouchMode(host: Host) {
        val root = View::class.java.getMethod("getViewRootImpl").invoke(host.activity.window.decorView)!!
        root.javaClass.getDeclaredMethod("ensureTouchMode", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(root, false)
        idle()
    }

    private fun pairedPhones(host: Host) {
        val adapter = (host.activity.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        adapter.enable()
        val old = adapter.getRemoteDevice(OLD).also { shadowOf(it).setName("Old iPhone") }
        val new = adapter.getRemoteDevice(NEW).also { shadowOf(it).setName("New iPhone") }
        shadowOf(adapter).setBondedDevices(setOf(old, new))
        DiPlayPreferences.savePhone(host.activity, OLD, "Old iPhone", false)
    }

    private fun shutdowns(): List<String> = ShadowLog.getLogs().map { it.msg }
        .filter { it.startsWith("shutdown reason=") }

    /** Index of the first log line (any tag) matching [p], or -1: orders the reveal against the switch. */
    private fun firstLog(p: (String) -> Boolean) = ShadowLog.getLogs().indexOfFirst { p(it.msg) }

    @Test fun choosingAnotherPhoneWhileTheOldMainIsReadyNeverRevealsTheOldSession() {
        val host = Host(wireless = true)
        pairedPhones(host)
        host.installSession(OLD, "Old iPhone")
        host.openPicker()
        host.renderMain()
        host.refresh()
        assertTrue("positive premise: the old session's MAIN is ready and the picker holds it", host.homeShown)
        assertEquals(0, reveals())

        // Make the old After's race deterministic: this is the real Host shutdown task, merely
        // paused at its existing executor seam until fixture cleanup explicitly drains it.
        val originalTeardown = get(host.activity,"teardownExecutor") as ExecutorService
        originalTeardown.shutdown()
        assertTrue(originalTeardown.awaitTermination(3,TimeUnit.SECONDS))
        set(host.activity,"teardownExecutor",PausedExecutorService())
        host.row("New iPhone").nameButton.performClick()            // the user's real choice of another phone
        assertEquals(NEW, DiPlayPreferences.phoneAddress(host.activity))
        assertFalse(host.view.phonePickerVisible)
        host.assertNoModalLeft()
        assertEquals("the switch is the only teardown", listOf("shutdown reason=Switching iPhone terminateProcess=false"),
            shutdowns())
        assertNull("the old sink left the Host before any re-evaluation", get(host.activity, "sink"))
        idle()
        assertEquals("the old session is never revealed, not even briefly", 0, reveals())
        assertEquals(-1, firstLog { it.contains("event=main_connection_panel_hidden") })
    }

    @Test fun cancellingWithASessionKeepsThePhoneDoesNotReconnectAndRevealsOnce() {
        val host = Host(wireless = true)
        pairedPhones(host)
        host.installSession(OLD, "Old iPhone")
        val controllerBefore = get(host.activity, "controller")
        host.openPicker()
        host.renderMain()
        host.refresh()
        assertTrue(host.homeShown)
        host.activity.onBackPressedDispatcher.onBackPressed()
        idle()
        assertEquals("nothing chosen", OLD, DiPlayPreferences.phoneAddress(host.activity))
        assertTrue("no teardown, no reconnect", shutdowns().isEmpty())
        assertEquals(false, get(host.activity, "switchingTransport"))
        assertTrue("same controller", controllerBefore === get(host.activity, "controller"))
        host.assertNoModalLeft()
        assertFalse(host.homeShown)
        assertEquals(1, reveals())
    }

    @Test fun choosingTheCurrentPhoneContinuesItsSessionAndRevealsOnce() {
        val host = Host(wireless = true)
        pairedPhones(host)
        host.installSession(OLD, "Old iPhone")
        host.openPicker()
        host.renderMain()
        host.refresh()
        assertTrue(host.homeShown)
        host.row("Old iPhone").nameButton.performClick()
        idle()
        assertTrue("same phone: no teardown", shutdowns().isEmpty())
        host.assertNoModalLeft()
        assertFalse("the current session continues", host.homeShown)
        assertEquals(1, reveals())
    }

    private companion object {
        const val OLD = "02:00:00:00:00:07"
        const val NEW = "02:00:00:00:00:08"
    }
}
