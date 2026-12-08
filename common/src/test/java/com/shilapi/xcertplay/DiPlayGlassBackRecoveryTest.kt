// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.util.concurrent.Executor

/**
 * Car finding on c6d0ceb (API 18): full-material home -> 打开 CarPlay (real MAIN reveal) -> Back keeps the
 * session, but the environment and the right panel stay on the solid fallback while the tabs / rail tiles
 * show glass. Robolectric does not draw a window, so the hardware renderer's display-list reuse is modelled
 * with the framework's own flag: a view re-records ITS OWN content only when it carries PFLAG_INVALIDATED
 * (any invalidate() or requestLayout() that reaches it); otherwise its last recording (and the bitmap it
 * referenced) is reused, as API 18's View.getDisplayList does. A model, not the car's GPU.
 *
 * One test-SDK difference is removed: from API 23 View.onVisibilityChanged pushes the visibility into each
 * background/foreground drawable (Drawable.setVisible -> invalidateSelf), so hiding/showing an ancestor
 * re-records EVERY surface below it. API 18's onVisibilityChanged only awakens scroll bars. [presetDrawables]
 * puts the drawables in the target state beforehand (no invalidation), which turns that sync into a no-op.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [23], qualifiers = "zh-rCN-w1920dp-h590dp-mdpi")
class DiPlayGlassBackRecoveryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var previous: Executor? = null
    private val sinks = mutableListOf<AndroidMediaSink>()
    private val activities = mutableListOf<ActivityController<*>>()

    @Before fun setUp() {
        // 简洁模式 off: the approved glass (the mode the car finding is about)
        app.getSharedPreferences("diplay", android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("simple_mode", false).commit()
        previous = DiPlayGlassStore.executor
        DiPlayGlassStore.executor = Executor { it.run() }
        CarPlayBackgroundSession.clear()
        shadowOf(app).declareComponentUnbindable(ComponentName(
            "com.ts.car.someip.service", "com.ts.car.someip.service.manager.SomeIpServerService"))
        setBootstrapReady(true)
    }

    @After fun tearDown() {
        activities.asReversed().forEach { runCatching { it.close() } }
        CarPlayBackgroundSession.active = false
        CarPlayBackgroundSession.clear()
        sinks.forEach { it.close() }
        setBootstrapReady(false)
        DiPlayGlassStore.shared(app).release()
        previous?.let { DiPlayGlassStore.executor = it }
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

    // ------------------------------------------------------------------ display-list model

    private val privateFlags = View::class.java.getDeclaredField("mPrivateFlags").apply { isAccessible = true }

    /** What a surface's last recording shows: true = the material bitmap, false = the solid fallback. */
    private val recorded = LinkedHashMap<View, Boolean>()
    private val log = mutableListOf<String>()
    /** Surfaces recorded since [rerecorded] was last cleared. */
    private val rerecorded = HashSet<View>()

    private class Probe(bitmap: Bitmap) : Canvas(bitmap) {
        var drewBitmap = false
        override fun drawBitmap(bitmap: Bitmap, left: Float, top: Float, paint: Paint?) {
            drewBitmap = true
        }
    }

    private fun surfaces(shell: DiPlayGlassShell): List<View> {
        val out = mutableListOf<View>(shell)
        shell.forEachDescendant { if (it.background is DiPlayGlassBackground) out += it }
        return out
    }

    private fun name(view: View): String {
        val label = (view as? TextView)?.text ?: (view as? ViewGroup)?.let { group ->
            (0 until group.childCount).map { group.getChildAt(it) }.filterIsInstance<TextView>().firstOrNull()?.text
        }
        return view.javaClass.simpleName + "@" + view.width + "x" + view.height +
            (label?.toString()?.lineSequence()?.firstOrNull()?.let { "#$it" } ?: "")
    }

    private fun invalidated(view: View) = privateFlags.getInt(view) and PFLAG_INVALIDATED != 0

    /** Re-records only the invalidated surfaces (own content only), as the hardware renderer would. */
    private fun frame(shell: DiPlayGlassShell, all: Boolean = false): Int {
        var redrawn = 0
        for (view in surfaces(shell)) {
            if (!view.isShown || view.width == 0 || view.height == 0) continue
            if (!all && !invalidated(view) && view in recorded) continue
            val probe = Probe(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))
            if (view === shell) {
                DiPlayGlassShell::class.java.getDeclaredMethod("onDraw", Canvas::class.java)
                    .apply { isAccessible = true }.invoke(view, probe)
            } else {
                view.background.draw(probe)
            }
            recorded[view] = probe.drewBitmap
            rerecorded += view
            log += "  rec ${name(view)} -> ${if (probe.drewBitmap) "material" else "FALLBACK"}"
            // the recording consumed the invalidation and the view counts as drawn (a later invalidate counts)
            privateFlags.setInt(view, (privateFlags.getInt(view) and PFLAG_INVALIDATED.inv()) or PFLAG_DRAWN or
                PFLAG_HAS_BOUNDS or PFLAG_DRAWING_CACHE_VALID)
            redrawn++
        }
        return redrawn
    }

    /** Frames until nothing is invalidated any more (the store's completions arrive via main.post). */
    private fun settle(shell: DiPlayGlassShell, all: Boolean = false) {
        frame(shell, all)
        repeat(20) {
            idle()
            if (frame(shell) == 0) return
        }
    }

    private val drawableVisible = Drawable::class.java.getDeclaredField("mVisible").apply { isAccessible = true }

    private fun presetDrawables(root: View, visible: Boolean) {
        val all = mutableListOf(root)
        (root as? ViewGroup)?.forEachDescendant { all += it }
        all.forEach { view ->
            listOfNotNull(view.background, view.foreground).forEach { drawableVisible.setBoolean(it, visible) }
        }
    }

    private fun onFallback(shell: DiPlayGlassShell): List<String> =
        surfaces(shell).filter { it.isShown && recorded[it] == false }.map(::name)

    // ------------------------------------------------------------------ Host

    private inner class Host {
        val lifecycle: ActivityController<CarPlayHostActivity> =
            Robolectric.buildActivity(CarPlayHostActivity::class.java, Intent()).also { activities += it }
        val activity: CarPlayHostActivity = lifecycle.create().start().resume().visible().get()
        val sink = AndroidMediaSink().also { sinks += it; it.onScreenStreamActive(110, true) }
        val shell get() = get(activity, "homeShell") as DiPlayGlassShell
        val homeShown get() = (get(activity, "usbWaitingPanel") as View).visibility == View.VISIBLE

        init {
            set(activity, "sink", sink)
            set(activity, "homeIdle", false)
            set(activity, "currentConnectionStatus", CarPlayStatus.WaitingForIphone)
            refresh()
        }

        fun refresh() { call(activity, "updateDebugOverlays"); idle() }

        fun renderMain() {
            sink.javaClass.getDeclaredMethod("notifyMainPictureRendered", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(sink, 1)
            assertTrue(sink.mainVideoReady())
        }
    }

    private fun fullMaterialHome(): Host {
        val host = Host()
        assertTrue(host.homeShown)
        settle(host.shell, all = true)
        assertEquals("full-material home before projection", emptyList<String>(), onFallback(host.shell))
        assertTrue(host.shell.store.ready)
        return host
    }

    /** Full-material home -> real MAIN reveal (home panel GONE, material released) -> system Back. */
    private fun revealThenBack(host: Host) {
        val shell = host.shell
        val panel = get(host.activity, "usbWaitingPanel") as View
        host.renderMain()
        presetDrawables(panel, false)
        host.refresh()
        assertFalse("projection revealed: the home panel is GONE", host.homeShown)
        assertFalse("the material is freed for the video", shell.store.ready)
        rerecorded.clear()
        presetDrawables(panel, true)
        host.activity.onBackPressedDispatcher.onBackPressed()
        idle()
        log += "after Back invalidated=" + surfaces(shell).filter(::invalidated).map(::name)
        assertTrue("Back returns to the home and keeps the session", host.homeShown)
    }

    @Test fun projectionBackRestoresTheMaterialOfEverySurfaceFromTheNewEpoch() {
        val host = fullMaterialHome()
        val shell = host.shell
        revealThenBack(host)
        settle(shell)
        println(log.joinToString("\n"))
        assertEquals("after Back no surface keeps a recording of the released material", emptyList<String>(),
            surfaces(shell).filter { it.isShown && it !in rerecorded }.map(::name))
        assertEquals("after Back every surface shows the material again", emptyList<String>(), onFallback(shell))
        assertTrue(shell.store.ready)
    }

    @Test fun aSystemLowMemoryReleaseWhileTheHomeWaitsDoesNotStrandItsSurfaces() {
        val host = fullMaterialHome()
        val shell = host.shell
        revealThenBack(host)
        frame(shell)   // the first frame after Back records the not-ready state and asks for the material
        assertTrue("waiting surfaces after the first frame", onFallback(shell).isNotEmpty())
        app.onLowMemory()   // the platform's ComponentCallbacks delivery (shell trimCallbacks -> store.release)
        settle(shell)
        println(log.joinToString("\n"))
        assertEquals("the visible home rebuilds its material after the system release", emptyList<String>(),
            onFallback(shell))
        assertTrue(shell.store.ready)
    }

    private companion object {
        const val PFLAG_HAS_BOUNDS = 0x00000010
        const val PFLAG_DRAWN = 0x00000020
        const val PFLAG_DRAWING_CACHE_VALID = 0x00008000
        const val PFLAG_INVALIDATED = 0x80000000.toInt()
    }
}
