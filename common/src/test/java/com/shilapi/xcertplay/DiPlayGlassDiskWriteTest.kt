// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.os.Looper
import android.view.View
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
import java.io.File
import java.util.concurrent.Executor

/**
 * P1 (independent review of 4c510eb5): the cache writes must not become a second, unbounded pixel cache. With a
 * stalled disk (an executor that does not run), repeated compute → publish → release cycles must keep a bounded
 * number of queued tasks, and nothing of a released/resized epoch may be written once the disk resumes. The
 * current epoch still writes (control).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [29], qualifiers = "w1920dp-h590dp-mdpi")
class DiPlayGlassDiskWriteTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val cacheRoot get() = File(context.cacheDir, "diplay-glass")
    private var previous: Executor? = null
    private var previousDisk: Executor? = null
    /** The stalled disk: tasks are kept, not run, until the test resumes them. */
    private val stalled = ArrayList<Runnable>()

    @Before fun setUp() {
        cacheRoot.deleteRecursively()
        previous = DiPlayGlassStore.executor
        previousDisk = DiPlayGlassStore.diskExecutor
        DiPlayGlassStore.executor = Executor { it.run() }
        DiPlayGlassStore.diskExecutor = Executor { stalled += it }
    }

    @After fun tearDown() {
        DiPlayGlassStore.shared(context).release()
        previous?.let { DiPlayGlassStore.executor = it }
        previousDisk?.let { DiPlayGlassStore.diskExecutor = it }
        cacheRoot.deleteRecursively()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun entries() = cacheRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".px") }.toList()
    private fun resumeDisk() { while (stalled.isNotEmpty()) stalled.removeAt(0).run() }

    /** Same pixel budget as the 590 home. A nonstandard radius forces the dynamic disk path at both sizes. */
    private fun home(store: DiPlayGlassStore, view: View, h: Int = 590) {
        val dynamicRadius = 31
        store.ensure(1920, h, view); idle()
        for ((v, r) in listOf("control" to intArrayOf(768, 18, 384, 64), "control" to intArrayOf(1666, 18, 222, 64),
                "tile" to intArrayOf(32, 104, 400, 223), "tileOn" to intArrayOf(32, 343, 400, 223),
                "panel" to intArrayOf(456, 104, 1432, 462))) {
            store.glass(v, r[0], r[1], r[2], r[3], dynamicRadius, view)
        }
        idle()
        assertNotNull("positive premise: the material was published",
            store.glass("panel", 456, 104, 1432, 462, dynamicRadius, view))
    }

    @Test fun aStalledDiskKeepsABoundedQueueAndReleasedEpochsWriteNothing() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        repeat(4) {
            home(store, view)
            assertTrue("held pending pixels stay within the owner's budget: ${store.pendingDiskBytes}",
                store.pendingDiskBytes in 1..DiPlayGlassDiskWriter.MAX_PENDING_BYTES)
            store.release(if (it % 2 == 0) "home hidden" else "low memory")
            assertEquals("a release frees the queued pixels at once", 0L, store.pendingDiskBytes)
        }
        assertTrue("queued disk tasks stay bounded with a stalled disk: ${stalled.size}", stalled.size <= 2)
        resumeDisk()
        assertEquals("every published epoch was released before the disk resumed: nothing written", 0, entries().size)
    }

    @Test fun aResizedEpochWritesNothingButTheCurrentOneDoes() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        home(store, view)                     // 590 published, writes stalled
        assertTrue("resize must cancel real writes", store.pendingDiskBytes > 0)
        home(store, view, h = 720)            // the owner resizes: the 590 epoch is dropped
        resumeDisk()
        val names = entries().map { it.name }
        assertTrue("nothing of the dropped 590 epoch: $names", names.none { it.startsWith("g1920x590-") })
        assertEquals("the current 720 epoch writes its five surfaces (control)", 5, names.count { it.startsWith("g1920x720-") })
    }
}
