// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.robolectric.Shadows.shadowOf
import com.shilapi.xcertplay.host.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w1280dp-h480dp-mdpi")
class DiPlayConnectionViewTest {
    @Suppress("DEPRECATION")
    @Test fun headerShowsTheInstalledPackageVersionAndKeepsNavigationReachable() {
        val context = RuntimeEnvironment.getApplication()
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        info.versionName = "9.8.7-QA"
        shadowOf(context.packageManager).installPackage(info)
        val header = context.diPlayPageHeader(true, false, {}, {}, {})
        layout(header, 1920)
        fun labels(view: View): Sequence<TextView> = when (view) {
            is TextView -> sequenceOf(view)
            is ViewGroup -> (0 until view.childCount).asSequence().flatMap { labels(view.getChildAt(it)) }
            else -> emptySequence()
        }
        val title = labels(header).single { it.text.toString() == context.getString(R.string.diplay) + " 9.8.7" }
        assertEquals(View.VISIBLE, title.visibility)
        assertTrue(title.measuredWidth > 0)
        assertTrue((header as ViewGroup).boundsOf(title).right <= header.width)
        assertEquals(3, header.buttons().count())
    }

    @Test fun widescreenKeepsBothModesAndSessionActionsTogether() {
        val context = RuntimeEnvironment.getApplication()
        val chosen = mutableListOf<Boolean>()
        val view = DiPlayConnectionView(context, chosen::add)
        var disconnects = 0
        view.show(true, "Connected", "iPhone", "Wi-Fi", DiPlayAccent, listOf(
            DiPlayConnectionView.Action(R.string.diplay_continue_carplay) {},
            DiPlayConnectionView.Action(R.string.diplay_switch_phone) {},
            DiPlayConnectionView.Action(R.string.disconnect) { disconnects++ },
        ))
        layout(view, 1280)

        val usb = view.buttons().first { it.text.startsWith("USB") }
        val wifi = view.buttons().first { it.text.startsWith("Wi-Fi") }
        val disconnect = view.buttons().first { it.text == context.getString(R.string.disconnect) }
        assertEquals(LinearLayout.HORIZONTAL, view.orientation)
        assertTrue(view.boundsOf(usb).bottom < view.boundsOf(wifi).top)
        assertEquals(view.boundsOf(usb).left, view.boundsOf(wifi).left)
        assertEquals(usb.width, wifi.width)
        assertTrue(wifi.isSelected)
        assertFalse(usb.isSelected)
        usb.performClick()
        wifi.performClick()
        disconnect.performClick()
        assertEquals(listOf(false, true), chosen)
        assertEquals(1, disconnects)
    }

    @Test fun compactAndLargeTextKeepActionsReachableAndAllowWrapping() {
        val application = RuntimeEnvironment.getApplication()
        val context: Context = application.createConfigurationContext(Configuration(application.resources.configuration).apply {
            screenWidthDp = 480
            screenHeightDp = 800
            fontScale = 1.5f
        })
        val view = DiPlayConnectionView(context) {}
        view.show(false, "Waiting for device", "User’s exceptionally long iPhone name", "Connect the data cable.",
            DiPlayAccent, listOf(
                DiPlayConnectionView.Action(R.string.diplay_cancel_wait) {},
                DiPlayConnectionView.Action(R.string.diagnostics) {},
            ))
        layout(view, 480)

        val buttons = view.buttons().toList()
        assertEquals(LinearLayout.VERTICAL, view.orientation)
        assertEquals(4, buttons.size)
        val usb = Rect(0, 0, buttons[0].width, buttons[0].height)
        val wifi = Rect(0, 0, buttons[1].width, buttons[1].height)
        view.offsetDescendantRectToMyCoords(buttons[0], usb)
        view.offsetDescendantRectToMyCoords(buttons[1], wifi)
        assertTrue(usb.bottom <= wifi.top)
        assertTrue(buttons[2].bottom <= buttons[3].top)
        assertTrue(buttons.all { it.height >= context.diPlayDp(52) && it.width <= 480 })
    }

    @Test fun wideCardsFillTheViewportAndKeepActionsAtTheBottom() {
        val context = RuntimeEnvironment.getApplication()
        for ((width, height) in listOf(1280 to 400, 1920 to 520)) {
            val view = DiPlayConnectionView(context) {}
            val primary = R.string.diplay_continue_carplay
            view.show(true, "Connected", "iPhone", "Wi-Fi", DiPlayAccent, listOf(
                DiPlayConnectionView.Action(primary, DiPlayButtonStyle.PRIMARY) {},
                DiPlayConnectionView.Action(R.string.diplay_switch_phone) {},
                DiPlayConnectionView.Action(R.string.disconnect) {},
            ))
            val container = context.diPlayColumn().apply {
                setPadding(24, 16, 24, 20)
                addView(view, LinearLayout.LayoutParams(-1, -2, 1f))
            }
            val scroll = ScrollView(context).apply {
                isFillViewport = true
                addView(container, ViewGroup.LayoutParams(-1, -2))
            }
            scroll.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
            )
            scroll.layout(0, 0, width, height)
            val usb = view.buttons().first { it.text.startsWith("USB") }
            val wifi = view.buttons().first { it.text.startsWith("Wi-Fi") }
            val action = view.buttons().first { it.text == context.getString(primary) }
            val mainCard = (view.getChildAt(1) as ViewGroup).getChildAt(0)
            val usbBounds = scroll.boundsOf(usb)
            val wifiBounds = scroll.boundsOf(wifi)
            val mainBounds = scroll.boundsOf(mainCard)
            assertEquals("USB top aligns with the main card", mainBounds.top, usbBounds.top)
            assertEquals("Wi-Fi bottom aligns with the main card", mainBounds.bottom, wifiBounds.bottom)
            assertTrue("transport cards are equal height within pixel rounding",
                kotlin.math.abs(usbBounds.height() - wifiBounds.height()) <= 1)
            assertEquals("only the intended inter-card gap remains", context.diPlayDp(12),
                wifiBounds.top - usbBounds.bottom)
            assertEquals(height - 20, scroll.boundsOf(wifi).bottom)
            assertTrue(scroll.boundsOf(usb).bottom < scroll.boundsOf(wifi).top)
            assertEquals(height - 20 - context.diPlayDp(32), scroll.boundsOf(action).bottom)
        }
    }

    private fun ViewGroup.boundsOf(child: View): Rect = Rect(0, 0, child.width, child.height).also {
        offsetDescendantRectToMyCoords(child, it)
    }

    private fun layout(view: View, width: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        view.layout(0, 0, width, view.measuredHeight)
    }

    private fun View.buttons(): Sequence<Button> = when (this) {
        is Button -> sequenceOf(this)
        is ViewGroup -> (0 until childCount).asSequence().flatMap { getChildAt(it).buttons() }
        else -> emptySequence()
    }
}
