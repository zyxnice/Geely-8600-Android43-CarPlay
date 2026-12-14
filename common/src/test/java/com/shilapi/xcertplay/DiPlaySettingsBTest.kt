// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.content.Context
import android.graphics.Rect
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CompoundButton
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
 * The B settings: the approved sidebar lists the five real categories in their saved order, and every
 * restyled control still writes the same preference key through the same callback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "zh-rCN-w1920dp-h590dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class DiPlaySettingsBTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val controllers = mutableListOf<ActivityController<DiPlayActivity>>()

    @Before fun setUp() {
        CarPlayBackgroundSession.clear()
        clearPreferences()
        AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.WIFI_P2P)
        AirPlayPersistence.saveGeelyBluetoothConnectionEnabled(context, false)
    }

    @After fun tearDown() {
        try { controllers.asReversed().forEach { it.close() } } finally {
            controllers.forEach { (field(it.get(), "setupExecutor") as ExecutorService).shutdownNow() }
            CarPlayBackgroundSession.clear()
            clearPreferences()
        }
    }

    private fun open(): DiPlayActivity {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java)
        val activity = controller.get()
        (field(activity, "setupExecutor") as ExecutorService).shutdownNow()
        activity.javaClass.getDeclaredField("setupExecutor").apply { isAccessible = true }
            .set(activity, PausedExecutorService())
        controllers += controller
        controller.create().start().postCreate(null).resume().postResume().visible()
        idle()
        tab(activity, R.string.settings).performClick()
        idle()
        return activity
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun tab(activity: DiPlayActivity, id: Int): Button =
        views(activity.window.decorView).filterIsInstance<DiPlayTabs>().single().let { tabs ->
            if (id == R.string.settings) tabs.settingsTab else tabs.connectionTab
        }

    private fun categories(activity: DiPlayActivity) =
        views(activity.window.decorView).filterIsInstance<DiPlayCategoryRow>().toList()

    private fun category(activity: DiPlayActivity, id: Int) {
        categories(activity).single { it.text.toString() == activity.getString(id) }.performClick()
        idle()
    }

    private fun heading(activity: DiPlayActivity) = field(activity, "settingsHeading") as String

    private fun rowSwitch(activity: DiPlayActivity, title: Int): CompoundButton =
        views(activity.window.decorView).filterIsInstance<DiPlayRow>()
            .single { it.label.text.toString() == activity.getString(title) }
            .let { row -> views(row).filterIsInstance<CompoundButton>().single() }

    private fun segmented(activity: DiPlayActivity, title: Int): DiPlaySegmented =
        views(activity.window.decorView).filterIsInstance<DiPlayRow>()
            .single { it.label.text.toString() == activity.getString(title) }
            .let { row -> views(row).filterIsInstance<DiPlaySegmented>().single() }

    @Test fun sidebarListsTheFiveRealCategoriesInSavedOrderAndTracksTheShownOne() {
        val activity = open()
        val expected = listOf(R.string.diplay_connection_startup, R.string.diplay_display, R.string.diplay_sound,
            R.string.diplay_hud_navigation, R.string.diplay_advanced_diagnostics).map { activity.getString(it) }
        assertEquals(expected, categories(activity).map { it.text.toString() })
        assertTrue(tab(activity, R.string.settings).isSelected)
        for (title in expected) {
            categories(activity).single { it.text.toString() == title }.performClick()
            idle()
            assertEquals(title, heading(activity))
            assertEquals(listOf(title), categories(activity).filter { it.isSelected }.map { it.text.toString() })
        }
    }

    @Test fun approvedGeometrySidebar400AndPanelFillTheBody() {
        val activity = open()
        val root = activity.window.decorView.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        val settings = views(root).filterIsInstance<DiPlaySettingsView>().single()
        val sidebar = settings.getChildAt(0)
        val panel = settings.getChildAt(1)
        val s = boundsIn(root, sidebar)
        val p = boundsIn(root, panel)
        assertEquals(400, s.width())
        assertEquals(24, p.left - s.right)
        assertEquals(s.top, p.top)
        assertEquals(s.bottom, p.bottom)
        assertEquals(root.width - 32, p.right)
    }

    @Test fun connectionTogglesWriteTheirOriginalKeys() {
        val activity = open()
        category(activity, R.string.diplay_connection_startup)
        val before = DiPlayPreferences.autoConnect(activity)
        rowSwitch(activity, R.string.connect_when_diplay_opens).performClick()
        assertEquals(!before, DiPlayPreferences.autoConnect(activity))
        val boot = AirPlayPersistence.loadAutoStartOnBoot(activity)
        // the whole row is the target (label tap toggles the switch)
        views(activity.window.decorView).filterIsInstance<DiPlayRow>()
            .single { it.label.text.toString() == activity.getString(R.string.open_after_the_car_starts) }
            .label.performClick()
        assertEquals(!boot, AirPlayPersistence.loadAutoStartOnBoot(activity))
    }

    @Test fun hotspotDefaultsOnAndKeepsItsOwnSettingWhenReopeningConnection() {
        val activity = open()
        assertFalse(views(activity.window.decorView).filterIsInstance<DiPlayRow>()
            .any { it.label.text.toString() == activity.getString(R.string.geely_boot_hotspot) })
        val boot = AirPlayPersistence.loadAutoStartOnBoot(activity)
        withH53(activity) {
            category(activity, R.string.diplay_display)
            category(activity, R.string.diplay_connection_startup)
            val control = rowSwitch(activity, R.string.geely_boot_hotspot)
            assertTrue(control.isChecked)
            assertTrue(control.isClickable)
            control.performClick()
            assertFalse(AirPlayPersistence.loadBootHotspot(activity))
            category(activity, R.string.diplay_display)
            category(activity, R.string.diplay_connection_startup)
            assertFalse(rowSwitch(activity, R.string.geely_boot_hotspot).isChecked)
            assertEquals(boot, AirPlayPersistence.loadAutoStartOnBoot(activity))
        }
    }

    @Test fun displaySegmentsAndSwitchesWriteTheirOriginalKeys() {
        val activity = open()
        category(activity, R.string.diplay_display)
        val fps = segmented(activity, R.string.frame_rate)
        val other = if (AirPlayPersistence.loadFps(activity) == 60) 0 else 1
        fps.buttons[other].performClick()
        assertEquals(if (other == 1) 60 else 30, AirPlayPersistence.loadFps(activity))
        segmented(activity, R.string.resolution).buttons[2].performClick()
        assertEquals(6, AirPlayPersistence.loadDisplayScaleTenths(activity))
        val showFps = AirPlayPersistence.loadShowFps(activity)
        rowSwitch(activity, R.string.carplay_show_live_fps).performClick()
        assertEquals(!showFps, AirPlayPersistence.loadShowFps(activity))
    }

    @Test fun audioBufferSegmentWritesTheMediaBufferPreset() {
        val activity = open()
        category(activity, R.string.diplay_sound)
        segmented(activity, R.string.music_buffer).buttons[2].performClick()
        assertEquals(com.shilapi.xcertplay.media.MediaAudioBuffer.presets[2], AirPlayPersistence.loadMediaBufferMillis(activity))
    }

    @Test fun navigationLocationSwitchWritesItsKey() {
        val activity = open()
        category(activity, R.string.diplay_hud_navigation)
        val before = AirPlayPersistence.loadLocationReportingEnabled(activity)
        rowSwitch(activity, R.string.report_location_to_iphone).performClick()
        assertNotEquals(before, AirPlayPersistence.loadLocationReportingEnabled(activity))
    }

    @Test fun aboutRowShowsTheVersionOpensASubPageAndBackReturns() {
        val activity = open()
        category(activity, R.string.diplay_advanced_diagnostics)
        val about = views(activity.window.decorView).filterIsInstance<DiPlayRow>()
            .single { it.label.text.toString() == activity.getString(R.string.about_diplay) }
        assertTrue(about.desc.text.toString().startsWith("版本 "))
        assertTrue(about.performClick())
        idle()
        assertEquals("about", field(activity, "page"))
        assertEquals(activity.getString(R.string.about_diplay), heading(activity))
        // the sidebar keeps 高级与诊断 current while its sub-page is open
        assertEquals(listOf(activity.getString(R.string.diplay_advanced_diagnostics)),
            categories(activity).filter { it.isSelected }.map { it.text.toString() })
        val back = views(activity.window.decorView).filterIsInstance<DiPlayRoundButton>().single()
        back.performClick()
        idle()
        assertEquals("settings", field(activity, "page"))
        assertEquals(activity.getString(R.string.diplay_advanced_diagnostics), heading(activity))
    }

    @Test fun connectionTabReturnsHomeAndSwitchesAreRealSwitchesForAccessibility() {
        val activity = open()
        category(activity, R.string.diplay_connection_startup)
        val sw = rowSwitch(activity, R.string.connect_when_diplay_opens)
        // API18-safe: the class is reported through the node info (getAccessibilityClassName is API23)
        assertEquals("android.widget.Switch", sw.createAccessibilityNodeInfo().className.toString())
        assertTrue(sw.createAccessibilityNodeInfo().isCheckable)
        assertEquals(activity.getString(R.string.connect_when_diplay_opens), sw.contentDescription)
        tab(activity, R.string.diplay_connection_tab).performClick()
        idle()
        assertEquals("home", field(activity, "page"))
        assertTrue(views(activity.window.decorView).any { it is DiPlayConnectionView })
        assertFalse(views(activity.window.decorView).any { it is DiPlaySettingsView })
    }

    @Test fun arrowsMoveFocusInSegmentsAndCategoriesWithoutChoosing() {
        val activity = open()
        category(activity, R.string.diplay_display)
        val fps = segmented(activity, R.string.frame_rate)
        val saved = AirPlayPersistence.loadFps(activity)
        fps.buttons.forEach { it.isFocusableInTouchMode = true }
        assertTrue(fps.buttons[0].requestFocus())
        assertTrue(fps.buttons[0].dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        assertTrue(fps.buttons[1].isFocused)
        assertEquals("an arrow press never saves (choosing may ask to reconnect)", saved, AirPlayPersistence.loadFps(activity))
        assertFalse("the last segment lets focus leave the control",
            fps.buttons[1].dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))

        val rows = categories(activity)
        rows.forEach { it.isFocusableInTouchMode = true }
        assertTrue(rows[1].requestFocus())
        assertTrue(rows[1].dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)))
        idle()
        assertTrue(rows[2].isFocused)
        assertEquals("moving focus does not open the category", activity.getString(R.string.diplay_display), heading(activity))
    }

    @Test fun backClosesTheDiagnosticsPaneBeforeLeavingTheHome() {
        val activity = open()
        tab(activity, R.string.diplay_connection_tab).performClick()
        idle()
        val home = views(activity.window.decorView).filterIsInstance<DiPlayConnectionView>().single()
        home.statusPane.actions.let { row -> views(row).filterIsInstance<Button>() }
            .single { it.text.toString() == activity.getString(R.string.diplay_b_diagnostics) }.performClick()
        assertTrue(home.diagnosticsVisible)
        activity.onBackPressedDispatcher.onBackPressed()
        idle()
        assertFalse(home.diagnosticsVisible)
        assertFalse("Back closed the pane, not the window", activity.isFinishing)
    }

    private fun boundsIn(root: ViewGroup, child: View) = Rect(0, 0, child.width, child.height).also {
        root.offsetDescendantRectToMyCoords(child, it)
    }

    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) yieldAll(views(root.getChildAt(index)))
    }

    private fun field(activity: DiPlayActivity, name: String): Any? = activity.javaClass
        .getDeclaredField(name).apply { isAccessible = true }.get(activity)

    private fun clearPreferences() {
        for (name in listOf("diplay", "xcertplay_airplay")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

}
