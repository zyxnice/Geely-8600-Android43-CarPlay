// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.app.Activity
import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lifetime of the process-wide glass store: sharing, release, cancellation of queued and running work,
 * size ownership between shells and the failure latch. The running-cancellation tests use a real worker
 * thread and hold it at a checkpoint in the middle of the computation through [DiPlayGlassToken.probe].
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [29], qualifiers = "w1920dp-h590dp-mdpi")
class DiPlayGlassStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var previous: Executor? = null
    private var tasks = 0
    private val direct = Executor { tasks++; it.run() }
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "test-glass") }
    /** The real single background thread, as in production. */
    private val threaded = Executor { tasks++; worker.execute(it) }

    @Before fun setUp() {
        // These cases are about the computation itself: start without cached glass (ADR-0019 cache, see
        // DiPlayGlassDiskCacheTest / DiPlayGlassReuseTest for the cached paths).
        java.io.File(context.cacheDir, "diplay-glass").deleteRecursively()
        previous = DiPlayGlassStore.executor
        DiPlayGlassStore.executor = direct
    }

    @After fun tearDown() {
        DiPlayGlassToken.probe = null
        DiPlayGlassStore.shared(context).release()
        worker.shutdownNow()
        previous?.let { DiPlayGlassStore.executor = it }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Waits until every task queued so far on the worker has returned (the worker is free again). */
    private fun drain() = worker.submit {}.get(20, TimeUnit.SECONDS)

    private fun ready(store: DiPlayGlassStore, requester: View?, w: Int = 1920, h: Int = 590): Boolean {
        store.ensure(w, h, requester)
        if (DiPlayGlassStore.executor === threaded) drain()
        idle()
        return store.ensure(w, h, requester)
    }

    /**
     * Holds the worker at the [at]-th checkpoint of [stage] (i.e. in the middle of the computation) until
     * [resume]; records whether the token was cancelled when it resumed and every checkpoint after that.
     */
    private class Gate(private val stage: String, private val at: Int) {
        private val reached = CountDownLatch(1)
        private val proceed = CountDownLatch(1)
        private val seen = AtomicInteger()
        @Volatile private var held = true
        @Volatile var cancelledOnResume: Boolean? = null
        val after: MutableList<String> = Collections.synchronizedList(ArrayList())

        fun install() {
            DiPlayGlassToken.probe = { token, s ->
                if (!held) after += s
                else if (s == stage && seen.incrementAndGet() == at) {
                    reached.countDown()
                    proceed.await(20, TimeUnit.SECONDS)
                    held = false
                    cancelledOnResume = token.cancelled
                }
            }
        }

        fun awaitRunning() = assertTrue("worker reached $stage #$at", reached.await(20, TimeUnit.SECONDS))
        fun resume() = proceed.countDown()
    }

    @Test fun everyShellUsesTheSameStoreSoARebuiltScreenReusesTheMaterial() {
        val a = DiPlayGlassShell(context)
        val b = DiPlayGlassShell(context)
        assertSame(a.store, b.store)
        assertTrue(ready(a.store, a))
        val before = tasks
        assertTrue("a new shell (DiPlayActivity.render) finds the environment ready", b.store.ensure(1920, 590, b))
        assertEquals(before, tasks)
    }

    @Test fun releasedOnlyAfterTheLastShellDetaches() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        val first = View(context)
        val second = View(context)
        assertTrue(ready(store, view))
        store.acquire(first); store.acquire(second)
        store.releaseUser(first)
        idle()
        assertTrue("another shell is still attached", store.ready)
        // a view swap detaches the old shell and attaches the new one before the posted check runs
        val swapped = View(context)
        store.releaseUser(second); store.acquire(swapped)
        idle()
        assertTrue(store.ready)
        store.releaseUser(swapped)
        idle()
        assertFalse("no shell left: environment and glass are freed", store.ready)
    }

    @Test fun aFailedRenderIsLatchedInsteadOfResubmittedFromEveryDraw() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        assertTrue(ready(store, view))
        // a zero-width surface makes Bitmap.createBitmap throw inside the worker
        assertNull(store.glass("panel", 0, 0, 0, 10, 4, view))
        idle()
        val after = tasks
        repeat(3) { assertNull(store.glass("panel", 0, 0, 0, 10, 4, view)); idle() }
        assertEquals("no resubmission after the failure", after, tasks)
        // a valid surface still renders; a release clears the latch
        assertNull(store.glass("panel", 0, 0, 20, 10, 4, view))
        idle()
        assertNotNull(store.glass("panel", 0, 0, 20, 10, 4, view))
        store.release()
        assertTrue(ready(store, view))
        assertNull(store.glass("panel", 0, 0, 0, 10, 4, view))
        assertTrue("released: the failed key may be tried once again", tasks > after)
    }

    @Test fun aFailedEnvironmentIsLatchedWhileACancelledOneIsNot() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        DiPlayGlassToken.probe = { _, stage -> if (stage == "decode") error("decode failed") }
        assertFalse(ready(store, view))
        val after = tasks
        repeat(3) { assertFalse(store.ensure(1920, 590, view)); idle() }
        assertEquals("a failed environment is not retried from every draw", after, tasks)
        DiPlayGlassToken.probe = null
        store.release()
        assertTrue("a release clears the latch", ready(store, view))
        assertEquals(after + 1, tasks)
    }

    @Test fun anEnvironmentBuildStopsMidwayWhenReleasedAndTheNextOneRuns() {
        DiPlayGlassStore.executor = threaded
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        val gate = Gate("blur", at = 400).apply { install() }   // inside the light blur, after decode/pixels
        assertFalse(store.ensure(1920, 591, view)) // nonstandard window keeps the eager cold build
        gate.awaitRunning()
        store.release()
        gate.resume()
        drain()
        assertEquals("the build saw the cancel at the checkpoint it was held at", true, gate.cancelledOnResume)
        assertEquals("no further row, pass or stage ran after the cancel", emptyList<String>(), gate.after.toList())
        assertTrue("the cancelled build posted nothing", shadowOf(Looper.getMainLooper()).isIdle)
        assertFalse(store.ready)
        DiPlayGlassToken.probe = null
        val before = tasks
        assertTrue("the next generation builds on the same worker", ready(store, view))
        assertEquals("a cancellation is not latched as a failure: exactly one new build", before + 1, tasks)
        assertEquals(1920, store.envBitmap!!.width)
    }

    @Test fun aResizeStopsTheRunningBuildAndTheNewSizeFollowsImmediately() {
        DiPlayGlassStore.executor = threaded
        val store = DiPlayGlassStore.shared(context)
        val gate = Gate("blur", at = 400).apply { install() }
        assertFalse(store.ensure(1920, 591, null))
        gate.awaitRunning()
        assertFalse(store.ensure(1920, 720, null))   // queued behind the held 591 build
        gate.resume()
        drain()
        assertEquals(true, gate.cancelledOnResume)
        assertEquals("the 591 build stopped at once; the next checkpoint is the 720 build's decode",
            "decode", gate.after.first())
        idle()
        assertTrue(store.ensure(1920, 720, null))
        assertEquals(720, store.envBitmap!!.height)
    }

    @Test fun releaseDuringAssetInflationStopsAtTheNextChunkWithoutFallback() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        assertTrue(ready(store, view))
        DiPlayGlassStore.executor = threaded
        val gate = Gate("asset", at = 2).apply { install() }
        assertNull(store.glass("panel", 456, 104, 1432, 462, 32, view))
        gate.awaitRunning()
        store.release("home hidden")
        gate.resume()
        drain()
        assertEquals(true, gate.cancelledOnResume)
        assertTrue(gate.after.isEmpty())
        assertTrue(shadowOf(Looper.getMainLooper()).isIdle)
        assertFalse(store.ready)
    }

    @Test fun aGlassRenderStopsMidwayWhenReleasedAndTheNextGenerationMatchesTheKit() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        assertTrue(ready(store, view))
        DiPlayGlassStore.executor = threaded
        val gate = Gate("render", at = 100).apply { install() }   // row 100 of 200
        assertNull(store.glass("panel", 456, 104, 400, 200, 32, view))
        gate.awaitRunning()
        store.release()
        gate.resume()
        drain()
        assertEquals(true, gate.cancelledOnResume)
        assertEquals("no further glass row and no bitmap after the cancel", emptyList<String>(), gate.after.toList())
        assertTrue("the cancelled render posted nothing", shadowOf(Looper.getMainLooper()).isIdle)
        DiPlayGlassToken.probe = null
        assertTrue(ready(store, view))
        assertNull(store.glass("panel", 456, 104, 400, 200, 32, view))
        drain(); idle()
        val glass = store.glass("panel", 456, 104, 400, 200, 32, view)
        assertNotNull("the next generation renders", glass)
        val env = DiPlayGlassStore.loadEnvironment(context, 1920, 590).second
        val px = DiPlayGlassKit.render(env, 456f, 104f, 400, 200, 32f, "panel")
        assertTrue("same pixels as the kit (golden-tested port)",
            glass!!.sameAs(Bitmap.createBitmap(px, 400, 200, Bitmap.Config.ARGB_8888)))
    }

    @Test fun queuedEnvironmentGlassAndShadowWorkIsDroppedBeforeItStarts() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        assertTrue(ready(store, view))
        val queued = ArrayList<Runnable>()
        DiPlayGlassStore.executor = Executor { queued += it }
        assertNull(store.glass("panel", 0, 104, 400, 200, 32, view))
        assertNull(store.shadow(DiPlayShadowSpec.GLASS, 400, 200, 32, view))
        assertFalse(store.ensure(1920, 720, null))   // resize: a queued 720 environment
        assertEquals(3, queued.size)
        store.release()
        val checkpoints = AtomicInteger()
        DiPlayGlassToken.probe = { _, _ -> checkpoints.incrementAndGet() }
        queued.forEach { it.run() }
        assertEquals("stale environment/glass/shadow tasks returned before any work", 0, checkpoints.get())
        assertTrue("and posted nothing", shadowOf(Looper.getMainLooper()).isIdle)
        DiPlayGlassToken.probe = null
        DiPlayGlassStore.executor = direct
        assertTrue("the next generation continues", ready(store, view))
        assertNull(store.glass("panel", 0, 104, 400, 200, 32, view)); idle()
        assertNull(store.shadow(DiPlayShadowSpec.GLASS, 400, 200, 32, view)); idle()
        assertNotNull(store.glass("panel", 0, 104, 400, 200, 32, view))
        assertNotNull(store.shadow(DiPlayShadowSpec.GLASS, 400, 200, 32, view))
    }

    @Test fun aResizeDropsTheOldEnvironmentsGlassButKeepsShadowWork() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        assertTrue(ready(store, view))
        val queued = ArrayList<Runnable>()
        DiPlayGlassStore.executor = Executor { queued += it }
        assertNull(store.glass("panel", 0, 104, 400, 200, 32, view))
        assertNull(store.shadow(DiPlayShadowSpec.GLASS, 400, 200, 32, view))
        assertFalse(store.ensure(1920, 720, null))
        val (glassTask, shadowTask, envTask) = queued
        val seen: MutableList<String> = Collections.synchronizedList(ArrayList())
        DiPlayGlassToken.probe = { _, s -> seen += s }
        glassTask.run()
        assertEquals("the 590 glass task is stale after the resize", emptyList<String>(), seen.toList())
        shadowTask.run(); envTask.run(); idle()
        assertTrue("the shadow (independent of the environment) still rendered", seen.contains("shadow"))
        val submitted = queued.size
        assertNotNull("and was kept", store.shadow(DiPlayShadowSpec.GLASS, 400, 200, 32, view))
        assertTrue(store.ensure(1920, 720, null))
        assertEquals("no resubmission", submitted, queued.size)
    }

    @Test fun aHiddenOrDifferentlySizedShellDoesNotCancelTheVisibleOwnersWork() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        val a = DiPlayGlassShell(activity).apply { reduceTransparency = true }   // draws never call ensure()
        val b = DiPlayGlassShell(activity).apply { reduceTransparency = true }
        root.addView(a); root.addView(b)
        activity.setContentView(root)
        idle()
        assertEquals("precondition: the shells are visible to the user", View.VISIBLE, b.windowVisibility)
        val store = a.store
        DiPlayGlassStore.executor = threaded
        val gate = Gate("blur", at = 400).apply { install() }
        assertFalse(store.ensure(1920, 591, b))   // b attached last: it owns the size
        gate.awaitRunning()
        a.visibility = View.GONE                   // a's panel hidden (projection revealed in that window)
        a.visibility = View.VISIBLE
        assertFalse("a differently sized non-owner gets its fallback", store.ensure(1920, 720, a))
        val submitted = tasks
        gate.resume()
        drain(); idle()
        assertEquals(false, gate.cancelledOnResume)
        assertTrue("b's build ran on to its later stages", gate.after.contains("downsample"))
        assertTrue("b's environment is ready", store.ensure(1920, 591, b))
        assertEquals(submitted, tasks)
        DiPlayGlassToken.probe = null
        root.removeView(b)                         // b detaches: a is the visible owner now
        idle()
        assertTrue(store.ready)
        assertTrue("a may switch the size now", ready(store, a, 1920, 720))
        a.visibility = View.GONE                   // no visible shell left: everything is freed
        assertFalse(store.ready)
    }
}
