// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.app.Activity
import android.graphics.Rect
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A glass surface's material rect (environment coordinates) must be where its background is drawn. A view's
 * background does not move with the view's OWN scroll (View.drawBackground translates by it), but it does move
 * with every scrolled ancestor. The 车机主页 button is a single-line, centred Button, whose own scrollX is the
 * text layout's centring offset (about half of a "very wide" layout), so counting it put the glass hundreds of
 * thousands of px to the left.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "zh-rCN-w1920dp-h590dp-mdpi")
class DiPlayGlassCoordinateTest {
    private val activity: Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    private fun layout(root: View, w: Int = 1920, h: Int = 590) {
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, w, h)
    }

    /** Where the view's own box (= its background) lies in [shell]: ancestors' positions and scrolls only. */
    private fun boxIn(shell: View, view: View): Rect {
        var x = view.left
        var y = view.top
        var parent = view.parent as View
        while (parent !== shell) {
            x += parent.left - parent.scrollX
            y += parent.top - parent.scrollY
            parent = parent.parent as View
        }
        return Rect(x, y, x + view.width, y + view.height)
    }

    @Test fun theCarHomeButtonsOwnTextScrollDoesNotMoveItsGlass() {
        val header = activity.diPlayPageHeader(true, false, {}, {}, {})
        val shell = DiPlayScreenShell(activity, header)
        activity.setContentView(shell, FrameLayout.LayoutParams(-1, -1))
        layout(shell)
        val home = header.home
        home.viewTreeObserver.dispatchOnPreDraw()   // TextView applies its gravity scroll before drawing
        assertTrue("precondition: the single-line centred button has its own text scroll", home.scrollX != 0)
        val rect = Rect()
        assertTrue(shell.designRectOf(home, rect))
        assertEquals(boxIn(shell, home), rect)
        assertTrue("inside the 1920 design canvas", rect.left in 0..1920 && rect.right in 0..1920)
    }

    @Test fun aScrolledAncestorStillMovesTheGlass() {
        val shell = DiPlayGlassShell(activity)
        val scroll = ScrollView(activity)
        val column = FrameLayout(activity)
        val surface = View(activity).apply { diPlayGlass(DiPlayGlassVariant.PANEL, 32) }
        column.addView(surface, FrameLayout.LayoutParams(400, 200).apply { topMargin = 500; leftMargin = 40 })
        scroll.addView(column, FrameLayout.LayoutParams(-1, 1200))
        shell.addView(scroll, FrameLayout.LayoutParams(-1, -1).apply { topMargin = 100 })
        activity.setContentView(shell, FrameLayout.LayoutParams(-1, -1))
        layout(shell)
        scroll.scrollTo(0, 200)
        val rect = Rect()
        assertTrue(shell.designRectOf(surface, rect))
        assertEquals(Rect(40, 100 + 500 - 200, 440, 100 + 500 - 200 + 200), rect)
    }

    /**
     * Non-mdpi (hdpi, density 1.5) with BOTH the surface's own scroll and a scrolled ancestor: only the
     * ancestor's scroll moves the glass, and the px rect is converted to design px once.
     */
    @Test @Config(qualifiers = "zh-rCN-w1920dp-h590dp-hdpi")
    fun ownAndAncestorScrollTogetherAtHdpi() {
        assertEquals(1.5f, activity.resources.displayMetrics.density)
        val shell = DiPlayGlassShell(activity)
        val scroll = ScrollView(activity)
        val column = FrameLayout(activity)
        val surface = View(activity).apply { diPlayGlass(DiPlayGlassVariant.PANEL, 32) }
        column.addView(surface, FrameLayout.LayoutParams(600, 300).apply { topMargin = 750; leftMargin = 60 })
        scroll.addView(column, FrameLayout.LayoutParams(-1, 1800))
        shell.addView(scroll, FrameLayout.LayoutParams(-1, -1).apply { topMargin = 150 })
        activity.setContentView(shell, FrameLayout.LayoutParams(-1, -1))
        layout(shell, 2880, 885)
        scroll.scrollTo(0, 300)
        surface.scrollTo(45, 21)
        assertTrue("premise: both scrolls are non-zero", scroll.scrollY != 0 && surface.scrollX != 0 && surface.scrollY != 0)
        val rect = Rect()
        assertTrue(shell.designRectOf(surface, rect))
        // px: (60, 150 + 750 - 300) .. (+600, +300) -> design px at 1.5
        assertEquals(Rect(40, 400, 440, 600), rect)
        assertEquals("the same as the box helper, in design px", boxIn(shell, surface).let {
            Rect(Math.round(it.left / 1.5f), Math.round(it.top / 1.5f), Math.round(it.right / 1.5f), Math.round(it.bottom / 1.5f))
        }, rect)
    }
}
