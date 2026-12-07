// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.os.Looper
import android.view.View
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.util.concurrent.Executor

/** Lifetime of the process-wide glass store: sharing, release, cancellation and the failure latch. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [29], qualifiers = "w1920dp-h590dp-mdpi")
class DiPlayGlassStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var previous: Executor? = null
    private var tasks = 0

    @Before fun setUp() {
        previous = DiPlayGlassStore.executor
        DiPlayGlassStore.executor = Executor { tasks++; it.run() }
    }

    @After fun tearDown() {
        DiPlayGlassStore.shared(context).release()
        previous?.let { DiPlayGlassStore.executor = it }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun ready(store: DiPlayGlassStore, requester: View): Boolean {
        store.ensure(1920, 590, requester)
        idle()
        return store.ensure(1920, 590, requester)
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
        assertTrue(ready(store, view))
        store.acquire(); store.acquire()
        store.releaseUser()
        idle()
        assertTrue("another shell is still attached", store.ready)
        // a view swap detaches the old shell and attaches the new one before the posted check runs
        store.releaseUser(); store.acquire()
        idle()
        assertTrue(store.ready)
        store.releaseUser()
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

    @Test fun workQueuedBeforeAReleaseDoesNotRun() {
        val queued = ArrayList<Runnable>()
        DiPlayGlassStore.executor = Executor { queued += it }
        val store = DiPlayGlassStore.shared(context)
        store.ensure(1920, 590, View(context))
        assertEquals(1, queued.size)
        store.release()
        DiPlayGlassStore.executor = Executor { tasks++; it.run() }
        queued.single().run()
        idle()
        assertFalse("the stale decode was skipped", store.ready)
    }
}
