// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/**
 * A failure description that does not fit its room (large font, long real recovery advice) must have a
 * visual way to the whole text for touch and D-pad users, not only TalkBack; one that fits keeps the
 * approved composition. The descriptions are the Host's real failure copy (failureText + recovery advice).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [29], qualifiers = "zh-rCN-w1920dp-h720dp-mdpi")
class DiPlayFailedFullTextTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() {
        CarPlayBackgroundSession.clear()
        shadowOf(app).declareComponentUnbindable(ComponentName(
            "com.ts.car.someip.service", "com.ts.car.someip.service.manager.SomeIpServerService"))
        setBootstrapReady(true)
    }

    @After fun tearDown() {
        CarPlayBackgroundSession.clear()
        setBootstrapReady(false)
    }

    private fun setBootstrapReady(ready: Boolean) {
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }
            .setBoolean(DiPlayBootstrap, ready)
    }

    /** The real Host's failed home for [message] (Wi-Fi, car Bluetooth backend). */
    private fun hostFailedModel(message: String): DiPlayHomeModel {
        AirPlayPersistence.saveWirelessEnabled(app, true)
        AirPlayPersistence.saveGeelyBluetoothConnectionEnabled(app, true)
        val controller = Robolectric.buildActivity(CarPlayHostActivity::class.java, Intent())
        try {
            val host = controller.create().start().resume().get()
            fun set(name: String, v: Any?) = CarPlayHostActivity::class.java.getDeclaredField(name)
                .apply { isAccessible = true }.set(host, v)
            set("homeIdle", false)
            set("currentConnectionStatus", CarPlayStatus.Failed(message))
            return CarPlayHostActivity::class.java.getDeclaredMethod("homeModel").apply { isAccessible = true }
                .invoke(host) as DiPlayHomeModel
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private val longReal get() = hostFailedModel("H52 ANW connection not confirmed before timeout or cancellation")

    private fun ctx(scale: Float): Context = if (scale == 1f) app
        else app.createConfigurationContext(Configuration(app.resources.configuration).apply { fontScale = scale })

    private class Screen(val shell: DiPlayScreenShell, val view: DiPlayConnectionView)

    private fun screen(ctx: Context, model: DiPlayHomeModel, height: Int): Screen {
        val shell = DiPlayScreenShell(ctx, ctx.diPlayPageHeader(true, false, {}, {}, {}))
        val view = DiPlayConnectionView(ctx) {}
        shell.setContent(view)
        view.show(model)
        layout(shell, height)
        return Screen(shell, view)
    }

    private fun layout(shell: View, height: Int) {
        shell.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        shell.layout(0, 0, 1920, height)
    }

    private fun ViewGroup.boundsOf(child: View): Rect = Rect(0, 0, child.width, child.height).also {
        offsetDescendantRectToMyCoords(child, it)
    }

    private fun View.visible(): Boolean {
        var v: View? = this
        while (v != null) {
            if (v.visibility != View.VISIBLE) return false
            v = v.parent as? View
        }
        return width > 0 && height > 0
    }

    private fun texts(root: View): Sequence<TextView> = sequence {
        if (root is TextView) yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(texts(root.getChildAt(i)))
    }

    /** Whole text drawn, nothing ellipsized, and the view lies inside the visible part of its scroller. */
    private fun assertFullyVisible(shell: DiPlayScreenShell, text: TextView, body: String, where: String) {
        assertTrue("$where: full text view shown", text.visible())
        assertEquals("$where: the whole description", body, text.text.toString())
        val layout = text.layout!!
        for (i in 0 until layout.lineCount) assertEquals("$where: line $i not ellipsized", 0, layout.getEllipsisCount(i))
        assertTrue("$where: every line laid out", layout.height <= text.height - text.paddingTop - text.paddingBottom)
        var scroller: View? = text.parent as? View
        while (scroller != null && scroller !is ScrollView) scroller = scroller.parent as? View
        val r = shell.boundsOf(text)
        val viewport = shell.boundsOf(scroller!!)
        assertTrue("$where: the recovery conditions are on screen without scrolling ($r in $viewport)",
            r.top >= viewport.top && r.bottom <= viewport.bottom)
    }

    /** The full description shown in the 诊断说明 pane (the user reached it, so it must be on screen). */
    private fun fullTextAfterOpening(s: Screen, body: String, height: Int, where: String) {
        layout(s.shell, height)
        assertTrue("$where: 诊断说明 opened", s.view.diagnosticsVisible)
        val shown = texts(s.view.panel).firstOrNull { it.visible() && it.text.toString() == body }
        assertNotNull("$where: the full description is visible after opening", shown)
        assertFullyVisible(s.shell, shown!!, body, where)
    }

    @Test fun aCutRealFailureOpensItsFullTextByTouchAt590And720AndBothFontScales() {
        val model = longReal
        val body = model.body!!
        var cutSeen = false
        for (height in listOf(590, 720)) for (scale in listOf(1f, 1.3f)) {
            val where = "$height@$scale"
            val s = screen(ctx(scale), model, height)
            val lede = s.view.statusPane.lede
            val cut = lede.text.toString() != body || lede.layout.getEllipsisCount(lede.layout.lineCount - 1) > 0
            if (!cut) {
                assertFalse("$where: a description that fits is not a control", lede.isClickable)
                continue
            }
            cutSeen = true
            val more = app.getString(R.string.diplay_b_more)
            assertTrue("$where: the cut text visibly ends in 更多: ${lede.text}", lede.text.endsWith(more))
            assertEquals("$where: no second ellipsis", 0, lede.layout.getEllipsisCount(lede.layout.lineCount - 1))
            assertTrue("$where: 更多 stays left of the visual column",
                s.shell.boundsOf(lede).right <= s.shell.boundsOf(s.view.panel).right - 44 - 440 - 40)
            assertTrue("$where: touch reaches it", lede.isClickable && lede.performClick())
            fullTextAfterOpening(s, body, height, where)
            s.view.closeDiagnostics()
            layout(s.shell, height)
            assertTrue("$where: back on the status", lede.visible())
        }
        assertTrue("the reported case (590, font 1.3, long real error) is cut", cutSeen)
    }

    @Test fun dPadReachesTheCutDescriptionAndOpensTheFullText() {
        val model = longReal
        val s = screen(ctx(1.3f), model, 590)
        val lede = s.view.statusPane.lede
        assertTrue(s.view.phoneRow.requestFocus())
        // what the window root does for D-pad up (the tree here is not attached to a window)
        val up = android.view.FocusFinder.getInstance().findNextFocus(s.shell, s.view.phoneRow, View.FOCUS_UP)
        assertTrue("D-pad up from the phone row lands on the cut description, got $up " +
            "(touch=${lede.isInTouchMode} focusable=${lede.isFocusable} lede=${s.shell.boundsOf(lede)} row=${s.shell.boundsOf(s.view.phoneRow)})", up === lede)
        assertTrue(lede.requestFocus())
        assertTrue(lede.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)))
        assertTrue(lede.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER)))
        fullTextAfterOpening(s, model.body!!, 590, "D-pad")
    }

    @Test fun the诊断说明ButtonShowsTheSameFullTextWhenTheDescriptionIsCut() {
        val model = longReal
        val s = screen(ctx(1.3f), model, 590)
        assertTrue(s.view.statusPane.diagnosticsButton()!!.performClick())
        fullTextAfterOpening(s, model.body!!, 590, "诊断说明")
    }

    @Test fun shortDescriptionsKeepTheApprovedCompositionAndPane() {
        val failed = longReal
        val short = DiPlayHomeModel(DiPlayHomeState.FAILED, true, failed.status, failed.title,
            "iPhone 在等待时间内没有回应。请确认 iPhone 已解锁、Wi-Fi 和蓝牙已打开，然后重试。",
            failed.phone, failed.actions, failed.steps)
        for (height in listOf(590, 720)) {
            val s = screen(app, short, height)
            val lede = s.view.statusPane.lede
            assertEquals("$height: approved sample fits at the default font", short.body, lede.text.toString())
            assertFalse(lede.isClickable || lede.isFocusable)
            assertTrue(s.view.statusPane.diagnosticsButton()!!.performClick())
            layout(s.shell, height)
            assertFalse("$height: the approved 诊断说明 pane has no extra block",
                texts(s.view.panel).any { it.visible() && it.text.toString() == short.body })
        }
    }
}
