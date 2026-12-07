// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt

/**
 * Geometry and behaviour of the approved B home (styles.css values in design px = dp at mdpi). The
 * numbers asserted here are the approved canvas: 1920×590 with the OEM bars and 1920×720 full screen.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)   // real text measurement for wrap/ellipsis assertions
@Config(sdk = [29], qualifiers = "zh-rCN-w1920dp-h720dp-mdpi")
class DiPlayConnectionViewTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private class Screen(val shell: DiPlayScreenShell, val view: DiPlayConnectionView, val selected: MutableList<Boolean>)

    private fun screen(ctx: Context = context): Screen {
        val selected = mutableListOf<Boolean>()
        val header = ctx.diPlayPageHeader(true, false, {}, {}, {})
        val shell = DiPlayScreenShell(ctx, header)
        val view = DiPlayConnectionView(ctx) { selected += it }
        shell.setContent(view)
        return Screen(shell, view, selected)
    }

    private fun layout(view: View, w: Int, h: Int) {
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, w, h)
    }

    private fun ViewGroup.boundsOf(child: View): Rect = Rect(0, 0, child.width, child.height).also {
        offsetDescendantRectToMyCoords(child, it)
    }

    private fun model(
        state: DiPlayHomeState = DiPlayHomeState.IDLE,
        wireless: Boolean = true,
        phone: String? = "我的 iPhone",
        actions: List<DiPlayConnectionView.Action> = listOf(
            DiPlayConnectionView.Action(R.string.diplay_connect_action, DiPlayButtonStyle.PRIMARY) {}),
        transportEnabled: Boolean = true,
        steps: List<DiPlayStep>? = null,
        body: String = context.getString(R.string.diplay_b_body_idle_wifi),
        onPhone: () -> Unit = {},
    ) = DiPlayHomeModel(state, wireless, context.getString(R.string.diplay_disconnected),
        context.getString(R.string.diplay_b_title_idle), body,
        if (wireless) DiPlayHomeModel.Phone(phone, onPhone) else null, actions, steps,
        transportEnabled = transportEnabled)

    @Test fun frameMatchesTheApprovedCanvasAt590And720() {
        // styles.css: .topbar top 18 (full 28), .body top 104 / bottom 24 (full 122 / 34), sides 32;
        // .view columns 400 | gap 24 | 1fr; .modes rows 1fr 1fr gap 16; .tabs 384×64 centred.
        for ((height, topbar, bodyTop, bodyBottom) in listOf(
            listOf(590, 18, 104, 24), listOf(720, 28, 122, 34))) {
            val s = screen()
            s.view.show(model())
            layout(s.shell, 1920, height)
            val header = s.shell.header
            assertEquals("topbar @$height", Rect(32, topbar, 1888, topbar + 64), s.shell.boundsOf(header))
            assertEquals("tabs centred @$height", Rect(768, topbar, 1152, topbar + 64), s.shell.boundsOf(header.tabs))
            assertEquals("car home right-aligned", 1888, s.shell.boundsOf(header.home).right)
            val bottom = height - bodyBottom
            val rail = s.shell.boundsOf(s.view.rail)
            val panel = s.shell.boundsOf(s.view.panel)
            assertEquals(Rect(32, bodyTop, 432, bottom), rail)
            assertEquals(Rect(456, bodyTop, 1888, bottom), panel)
            val usb = s.shell.boundsOf(s.view.rail.usb)
            val wifi = s.shell.boundsOf(s.view.rail.wifi)
            assertEquals("USB top flush with the panel", panel.top, usb.top)
            assertEquals("Wi-Fi bottom flush with the panel", panel.bottom, wifi.bottom)
            assertTrue("equal tiles", kotlin.math.abs(usb.height() - wifi.height()) <= 1)
            assertEquals("tile gap", 16, wifi.top - usb.bottom)
            // #paneStatus padding 40 44 36 48; visual column 440; actions pinned to the bottom (margin-top:auto)
            val pane = s.view.statusPane
            val title = s.shell.boundsOf(pane.title)
            assertEquals(panel.left + 48, title.left)
            assertEquals(panel.top + 40, title.top)
            assertEquals(panel.bottom - 36, s.shell.boundsOf(pane.actions).bottom)
            val pill = s.shell.boundsOf(pane.pill)
            assertEquals(42, pill.height())
            assertTrue("visual column right edge", pill.right <= panel.right - 44)
            assertTrue("text column stays left of the 440 visual column",
                s.shell.boundsOf(pane.actions).right <= panel.right - 44 - 440 - 40)
        }
    }

    @Test fun headerShowsBrandTabsAndCarHomeOnlyAndTheVersionIsNotInIt() {
        val s = screen()
        layout(s.shell, 1920, 590)
        val texts = s.shell.header.texts().map { it.text.toString() }.toList()
        assertTrue(texts.contains(context.getString(R.string.diplay)))
        assertTrue(texts.none { it.startsWith(context.getString(R.string.diplay) + " ") })
        assertEquals(listOf(context.getString(R.string.diplay_connection_tab), context.getString(R.string.settings),
            context.getString(R.string.car_home)), s.shell.header.buttons().map { it.text.toString() }.toList())
        assertTrue(s.shell.header.tabs.connectionTab.isSelected)
    }

    @Test fun tilesSelectWhileIdleAndAreLockedWhileConnectingUnlockAndConnected() {
        val s = screen()
        s.view.show(model())
        layout(s.shell, 1920, 590)
        val usb = s.view.rail.usb
        assertEquals("USB\n${context.getString(R.string.diplay_usb_mode)}", usb.text.toString())
        assertTrue(s.view.rail.wifi.isSelected)
        assertFalse(usb.isSelected)
        assertTrue(usb.performClick())
        assertEquals(listOf(false), s.selected)
        for (state in listOf(DiPlayHomeState.CONNECTING, DiPlayHomeState.UNLOCK, DiPlayHomeState.CONNECTED)) {
            s.selected.clear()
            s.view.show(model(state = state, transportEnabled = false, steps = DiPlayHomeProgress.connecting(null)))
            assertFalse("$state disables the tiles", usb.isEnabled)
            usb.performClick()
            s.view.rail.wifi.performClick()
            assertEquals("$state ignores even programmatic clicks", emptyList<Boolean>(), s.selected)
        }
    }

    @Test fun arrowKeysMoveFocusBetweenTilesButNeverSelectATransport() {
        val s = screen()
        s.view.show(model())
        layout(s.shell, 1920, 590)
        val usb = s.view.rail.usb
        val wifi = s.view.rail.wifi
        usb.isFocusableInTouchMode = true; wifi.isFocusableInTouchMode = true
        assertTrue(usb.requestFocus())
        assertTrue(usb.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)))
        assertTrue(wifi.isFocused)
        assertTrue(wifi.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)))
        assertTrue(usb.isFocused)
        assertEquals("moving focus selects nothing (selecting may connect or end a session)", emptyList<Boolean>(), s.selected)
        // the outer directions are left to focus search, so focus can reach the panel
        assertFalse(usb.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        assertFalse(usb.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)))
        // Enter selects
        usb.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        usb.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        assertEquals(listOf(false), s.selected)
    }

    @Test fun tabArrowsMoveFocusOnlyAndReleaseItAtTheEdge() {
        val s = screen()
        var opened = 0
        s.shell.header.tabs.settingsTab.setOnClickListener { opened++ }
        layout(s.shell, 1920, 590)
        val tabs = s.shell.header.tabs
        tabs.connectionTab.isFocusableInTouchMode = true; tabs.settingsTab.isFocusableInTouchMode = true
        assertTrue(tabs.connectionTab.requestFocus())
        assertTrue(tabs.connectionTab.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        assertTrue(tabs.settingsTab.isFocused)
        assertEquals(0, opened)
        assertFalse("→ on 设置 is left to focus search (车机主页)",
            tabs.settingsTab.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
    }

    @Test fun actionsCallTheirOwnCallbacks() {
        val s = screen()
        var opened = 0
        var disconnects = 0
        s.view.show(DiPlayHomeModel(DiPlayHomeState.CONNECTED, true, "CarPlay 已连接",
            context.getString(R.string.diplay_b_title_connected), "", DiPlayHomeModel.Phone("我的 iPhone") {}, listOf(
                DiPlayConnectionView.Action(R.string.diplay_continue_carplay, DiPlayButtonStyle.PRIMARY) { opened++ },
                DiPlayConnectionView.Action(R.string.disconnect, DiPlayButtonStyle.DISCONNECT) { disconnects++ },
            ), transportEnabled = false, showDiagnostics = false))
        layout(s.shell, 1920, 590)
        val buttons = s.view.statusPane.actions.buttons().toList()
        assertEquals(listOf(context.getString(R.string.diplay_continue_carplay), context.getString(R.string.disconnect)),
            buttons.map { it.text.toString() })
        buttons[1].performClick()
        assertEquals(1, disconnects)
        assertEquals(0, opened)
        buttons[0].performClick()
        assertEquals(1, opened)
    }

    @Test fun glyphPillsCentreIconAndLabelWithTheirOwnPadding() {
        val plain = DiPlayPillButton(context, DiPlayPillKind.PLAIN, DiPlayGlyph.INFO).apply { text = "诊断说明" }
        plain.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        assertEquals(".btn-plain padding 0 24px", 24, plain.paddingLeft)
        assertEquals(24, plain.paddingRight)
        val primary = DiPlayPillButton(context, DiPlayPillKind.PRIMARY, DiPlayGlyph.RETRY).apply { text = "重试" }
        primary.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        assertEquals("min-width 184", 184, primary.measuredWidth)
        assertEquals("icon + label centred together", primary.paddingLeft, primary.paddingRight)
        assertTrue(primary.paddingLeft > 36)
    }

    @Test fun cssLineBoxesAreKeptExactly() {
        val s = screen()
        s.view.show(model())
        layout(s.shell, 1920, 590)
        val pane = s.view.statusPane
        // .title 46px / line-height 1.32 · .lede 24px / 1.5 (two lines here)
        assertEquals((46 * 1.32f).roundToInt(), pane.title.height / pane.title.lineCount)
        assertEquals((24 * 1.5f).roundToInt(), pane.lede.layout.getLineBottom(0) - pane.lede.layout.getLineTop(0))
        // .mode-name 34/1.3 then .mode-sub 22/1.4 with a 2px gap
        val tile = s.view.rail.usb.layout
        assertEquals((34 * 1.3f).roundToInt(), tile.getLineBottom(0) - tile.getLineTop(0))
        assertEquals((22 * 1.4f).roundToInt() + 2, tile.getLineBottom(1) - tile.getLineTop(1))
        assertEquals("text sits on the tile's bottom padding (26)", s.view.rail.usb.height - 26,
            s.view.rail.usb.totalPaddingTop + tile.height)
    }

    @Test fun longPhoneNamesEllipsizeAndKeepChangeWhole() {
        val s = screen()
        val name = "张晓明的 iPhone 15 Pro Max（家庭共享 · 车载专用）张晓明的 iPhone 15 Pro Max（家庭共享 · 车载专用）"
        s.view.show(model(phone = name))
        layout(s.shell, 1920, 590)
        val row = s.view.phoneRow
        val textColumnRight = s.shell.boundsOf(s.view.panel).right - 44 - 440 - 40
        assertTrue("row stays in the text column", s.shell.boundsOf(row).right <= textColumnRight)
        assertTrue("the name is ellipsized", row.name.layout.getEllipsisCount(0) > 0)
        val change = row.texts().single { it.text.toString() == context.getString(R.string.diplay_b_change) }
        assertEquals("更换 is not cut", 0, change.layout.getEllipsisCount(0))
        assertTrue(row.boundsOf(change).right <= row.width - 22)
        assertEquals(64, row.height)
    }

    @Test fun failedActionsWithRealCopyStayInsideTheTextColumn() {
        val s = screen()
        s.view.show(model(state = DiPlayHomeState.FAILED, steps = DiPlayHomeProgress.failed(null), actions = listOf(
            DiPlayConnectionView.Action(R.string.diplay_retry_connection, DiPlayButtonStyle.PRIMARY, DiPlayGlyph.RETRY) {},
            DiPlayConnectionView.Action(R.string.diplay_cancel_wait, DiPlayButtonStyle.DISCONNECT) {},
            DiPlayConnectionView.Action(R.string.diplay_switch_phone) {},
        ), body = "原厂蓝牙数据通路未建立。请确认 iPhone 已解锁，Wi-Fi 和蓝牙已打开，然后重试。".repeat(3)))
        layout(s.shell, 1920, 590)
        val pane = s.view.statusPane
        val textRight = s.shell.boundsOf(s.view.panel).right - 44 - 440 - 40
        val buttons = pane.actions.buttons().toList()
        assertEquals(4, buttons.size)   // + 诊断说明
        for (b in buttons) {
            val r = s.shell.boundsOf(b)
            assertTrue("${b.text} inside the text column", r.right <= textRight)
            assertTrue("${b.text} below the phone row", r.top >= s.shell.boundsOf(s.view.phoneRow).bottom)
            assertEquals(72, r.height())
        }
        assertTrue("lede is clipped by lines, not by the actions",
            s.shell.boundsOf(pane.lede).bottom <= s.shell.boundsOf(s.view.phoneRow).top)
        assertTrue(pane.steps.visible())
    }

    @Test fun pickerSheetIsModalBackClosesAndShowRestoresTheHome() {
        val s = screen()
        var cancels = 0
        s.view.show(model())
        layout(s.shell, 1920, 590)
        val row = DiPlayPickRow(context, "我的 iPhone", "已配对", true) {}
        s.view.showPhonePicker(row, onCancel = { cancels++ }, onPair = null)
        layout(s.shell, 1920, 590)
        assertTrue(s.view.phonePickerVisible)
        assertEquals(ViewGroup.FOCUS_BLOCK_DESCENDANTS, s.view.rail.descendantFocusability)
        assertEquals(ViewGroup.FOCUS_BLOCK_DESCENDANTS, s.view.panel.descendantFocusability)
        assertEquals(ViewGroup.FOCUS_BLOCK_DESCENDANTS, s.shell.header.descendantFocusability)
        // .sheet-wrap sits over the right column: left 424 in the body
        val sheetLayer = s.shell.boundsOf(row.rootSheet())
        assertEquals(s.shell.boundsOf(s.view.panel), sheetLayer)
        // a tap on the (inert) top bar never reaches the tabs
        var settingsTaps = 0
        s.shell.header.tabs.settingsTab.setOnClickListener { settingsTaps++ }
        tap(s.shell, 1000f, 40f)
        assertEquals(0, settingsTaps)
        // a tap on the inert USB tile never selects a transport
        tap(s.shell, 200f, 200f)
        assertEquals(emptyList<Boolean>(), s.selected)
        // Esc / Back closes through the owner's cancel
        s.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE))
        assertEquals(1, cancels)
        // the owner re-renders the home: the sheet goes away and nothing stays inert
        s.view.show(model())
        assertFalse(s.view.phonePickerVisible)
        assertEquals(ViewGroup.FOCUS_AFTER_DESCENDANTS, s.view.rail.descendantFocusability)
        assertEquals(ViewGroup.FOCUS_AFTER_DESCENDANTS, s.shell.header.descendantFocusability)
        assertNull(s.shell.modalLayer)
    }

    @Test fun sheetIsCentredAt760AndPickNamesClampToTwoLines() {
        val s = screen()
        s.view.show(model())
        val list = context.diPlayColumn()
        val long = DiPlayPickRow(context, "Alexandra Konstantinopoulou’s iPhone 16 Pro ".repeat(4), "已配对", false) {}
        list.addView(long)
        s.view.showPhonePicker(list, {}, null)
        layout(s.shell, 1920, 590)
        val layer = long.rootSheet() as DiPlaySheetLayer
        val sheet = layer.boundsOf(layer.sheet)
        assertEquals(760, sheet.width())
        assertEquals((layer.width - 760) / 2, sheet.left)
        assertEquals(2, long.nameButton.lineCount)
        assertTrue(long.nameButton.layout.getEllipsisCount(1) > 0)
        assertTrue(long.height >= 86)
    }

    @Test fun diagnosticsPaneOpensFromThePlainActionAndBackReturns() {
        val s = screen()
        s.view.show(model())
        layout(s.shell, 1920, 590)
        val diag = s.view.statusPane.actions.buttons().single { it.text == context.getString(R.string.diplay_b_diagnostics) }
        assertTrue(diag.performClick())
        assertTrue(s.view.diagnosticsVisible)
        layout(s.shell, 1920, 590)
        val texts = s.view.panel.texts().filter { it.visible() }.map { it.text.toString() }.toList()
        for (id in listOf(R.string.diplay_b_diag_usb_title, R.string.diplay_b_diag_wifi_title,
            R.string.diplay_b_diag_phone_title, R.string.diplay_b_diag_retry_title)) {
            assertTrue(texts.contains(context.getString(id)))
        }
        s.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE))
        assertFalse(s.view.diagnosticsVisible)
        assertTrue(s.view.statusPane.visible())
    }

    @Test fun largeFontKeepsEveryControlInsideItsPanel() {
        val app = RuntimeEnvironment.getApplication()
        val large = app.createConfigurationContext(Configuration(app.resources.configuration).apply { fontScale = 1.3f })
        val s = screen(large)
        s.view.show(DiPlayHomeModel(DiPlayHomeState.FAILED, true, large.getString(R.string.diplay_b_status_failed),
            large.getString(R.string.diplay_b_title_failed), large.getString(R.string.diplay_b_body_unlock).repeat(2),
            DiPlayHomeModel.Phone("我的 iPhone") {}, listOf(
                DiPlayConnectionView.Action(R.string.diplay_retry_connection, DiPlayButtonStyle.PRIMARY, DiPlayGlyph.RETRY) {},
                DiPlayConnectionView.Action(R.string.diplay_cancel_wait, DiPlayButtonStyle.DISCONNECT) {},
            ), DiPlayHomeProgress.failed(null)))
        layout(s.shell, 1920, 590)
        val panel = s.shell.boundsOf(s.view.panel)
        for (b in s.view.statusPane.actions.buttons()) {
            val r = s.shell.boundsOf(b)
            assertTrue("${b.text} inside the panel", r.right <= panel.right && r.bottom <= panel.bottom)
        }
        assertTrue(s.view.statusPane.pill.visible())
        assertTrue(s.view.statusPane.steps.visible())
        assertTrue(s.shell.boundsOf(s.view.statusPane.pill).bottom <= panel.bottom)
    }

    @Test fun compactWindowsStackAndKeepEverythingReachable() {
        val app = RuntimeEnvironment.getApplication()
        val narrow = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
            screenWidthDp = 480; screenHeightDp = 800
        })
        val s = screen(narrow)
        s.view.show(model())
        layout(s.shell, 480, 800)
        val usb = s.shell.boundsOf(s.view.rail.usb)
        val wifi = s.shell.boundsOf(s.view.rail.wifi)
        assertEquals("tiles side by side", usb.top, wifi.top)
        assertTrue(s.shell.boundsOf(s.view.panel).top > usb.bottom)
        assertSame(s.view.rail, s.view.getChildAt(0))
        assertTrue(s.view.statusPane.actions.buttons().all { it.width <= 480 })
    }

    /** isShown needs a ViewRoot; these trees are detached, so walk the visibility chain instead. */
    private fun View.visible(): Boolean {
        var v: View? = this
        while (v != null) {
            if (v.visibility != View.VISIBLE) return false
            v = v.parent as? View
        }
        return true
    }

    private fun View.rootSheet(): View {
        var p: View = this
        while (p.parent is View && p !is DiPlaySheetLayer) p = p.parent as View
        return p
    }

    private fun tap(target: View, x: Float, y: Float) {
        val t = SystemClock.uptimeMillis()
        target.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
        target.dispatchTouchEvent(MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_UP, x, y, 0))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    private fun View.buttons(): Sequence<Button> = when (this) {
        is Button -> sequenceOf(this)
        is ViewGroup -> (0 until childCount).asSequence().flatMap { getChildAt(it).buttons() }
        else -> emptySequence()
    }

    private fun View.texts(): Sequence<TextView> = when (this) {
        is TextView -> sequenceOf(this)
        is ViewGroup -> (0 until childCount).asSequence().flatMap { getChildAt(it).texts() }
        else -> emptySequence()
    }
}
