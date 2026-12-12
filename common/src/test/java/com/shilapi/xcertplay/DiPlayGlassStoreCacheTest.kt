// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.io.RandomAccessFile
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The store's cached paths (ADR-0019): a warm epoch skips the environment levels, a miss in a warm epoch builds
 * them lazily (cancellable), a corrupt entry is recomputed, a cancelled epoch writes nothing, writes run on the
 * disk executor only after the result was handed to the main thread, sizes do not share warmth, and one timing
 * line is logged per epoch. Pixels are always compared with DiPlayGlassKit (golden-tested against Chrome).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [29], qualifiers = "w1920dp-h590dp-mdpi")
class DiPlayGlassStoreCacheTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val cacheRoot get() = File(context.cacheDir, "diplay-glass")
    private var previous: Executor? = null
    private var previousDisk: Executor? = null
    private val work = ConcurrentHashMap<String, AtomicInteger>()
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "test-glass") }

    @Before fun setUp() {
        cacheRoot.deleteRecursively()
        previous = DiPlayGlassStore.executor
        previousDisk = DiPlayGlassStore.diskExecutor
        DiPlayGlassStore.executor = Executor { it.run() }
        DiPlayGlassStore.diskExecutor = Executor { it.run() }
        DiPlayGlassToken.probe = { _, stage -> work.getOrPut(stage) { AtomicInteger() }.incrementAndGet() }
        ShadowLog.reset()
    }

    @After fun tearDown() {
        DiPlayGlassToken.probe = null
        DiPlayGlassStore.shared(context).release()
        worker.shutdownNow()
        previous?.let { DiPlayGlassStore.executor = it }
        previousDisk?.let { DiPlayGlassStore.diskExecutor = it }
        cacheRoot.deleteRecursively()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun count(stage: String) = work[stage]?.get() ?: 0
    private fun entries() = cacheRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".px") }.toList()

    private fun open(store: DiPlayGlassStore, view: View, h: Int = 590) {
        store.ensure(1920, h, view); idle()
        assertTrue(store.ensure(1920, h, view))
    }

    private fun glass(store: DiPlayGlassStore, view: View, x: Int, y: Int, w: Int, hh: Int, variant: String = "panel"): Bitmap {
        store.glass(variant, x, y, w, hh, 32, view); idle()
        return assertNotNullAndGet(store.glass(variant, x, y, w, hh, 32, view))
    }

    private fun assertNotNullAndGet(b: Bitmap?): Bitmap { assertNotNull("glass ready", b); return b!! }

    private fun kit(x: Int, y: Int, w: Int, h: Int, variant: String = "panel", envH: Int = 590): Bitmap {
        val env = DiPlayGlassStore.loadEnvironment(context, 1920, envH).second
        return Bitmap.createBitmap(DiPlayGlassKit.render(env, x.toFloat(), y.toFloat(), w, h, 32f, variant),
            w, h, Bitmap.Config.ARGB_8888)
    }

    @Test fun bothStandardWindowsLoadExactBitmapsWithoutDiskOrRendering() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        for ((height, pieces) in DiPlayGlassAssets.pieces.values.groupBy { it.height }) {
            val env = DiPlayGlassStore.loadEnvironment(context, 1920, height).second
            work.clear()
            open(store, view, height)
            val loaded = pieces.map { glass(store, view, it.x, it.y, it.w, it.h, it.variant) }
            assertEquals(0, count("blur") + count("render"))
            assertTrue("read the packaged bytes", count("asset") >= pieces.size)
            assertTrue("no disk cache needed", entries().isEmpty())
            pieces.zip(loaded).forEach { (p, actual) ->
                val expected = DiPlayGlassKit.render(env, p.x.toFloat(), p.y.toFloat(), p.w, p.h, 32f, p.variant)
                assertTrue(p.key, actual.sameAs(Bitmap.createBitmap(expected, p.w, p.h, Bitmap.Config.ARGB_8888)))
            }
        }
    }

    @Test fun nonstandardHomeButtonCannotHoldUpThePanelOrSurviveRelease() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        open(store, view)
        val queued = ArrayList<Runnable>()
        DiPlayGlassStore.executor = Executor { queued += it }
        assertNull(store.glass("control", 1697, 18, 191, 64, 32, view))
        assertNull(store.glass("panel", 456, 104, 1432, 462, 32, view))
        idle()
        assertEquals(2, queued.size)
        queued.first().run()
        idle()
        assertNotNull(store.glass("panel", 456, 104, 1432, 462, 32, view))
        store.release("home hidden")
        queued.last().run()
        idle()
        assertEquals(0, count("blur") + count("render"))
        assertTrue(entries().isEmpty())
    }

    @Test fun aMissInAWarmEpochBuildsTheLevelsOnceAndMatchesTheKit() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        open(store, view)
        glass(store, view, 456, 104, 300, 120)
        store.release("trim 20")
        work.clear()
        open(store, view)
        assertEquals("warm: the environment task skips the levels", 0, count("blur"))
        val hit = glass(store, view, 456, 104, 300, 120)
        assertEquals("hit: nothing computed", 0, count("blur") + count("render"))
        val miss = glass(store, view, 32, 104, 400, 120, "tile")
        assertTrue("miss: the levels are built lazily", count("blur") > 0)
        val blurAfterFirstMiss = count("blur")
        glass(store, view, 32, 343, 400, 120, "tileOn")
        assertEquals("and only once per epoch", blurAfterFirstMiss, count("blur"))
        assertTrue(hit.sameAs(kit(456, 104, 300, 120)))
        assertTrue(miss.sameAs(kit(32, 104, 400, 120, "tile")))
    }

    @Test fun aCorruptEntryIsRecomputedAndRewritten() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        open(store, view)
        glass(store, view, 456, 104, 300, 120)
        val file = entries().single()
        RandomAccessFile(file, "rw").use { it.seek(it.length() - 9); it.write(it.read() xor 0x33) }
        store.release("low memory")
        work.clear()
        open(store, view)
        val again = glass(store, view, 456, 104, 300, 120)
        assertTrue("recomputed after the rejected entry", count("render") > 0)
        assertTrue(again.sameAs(kit(456, 104, 300, 120)))
        store.release("trim 20")
        work.clear()
        open(store, view)
        glass(store, view, 456, 104, 300, 120)
        assertEquals("rewritten valid: a hit again", 0, count("render"))
    }

    @Test fun aCancelledEpochWritesNothingAndALazyLevelsBuildStopsOnRelease() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        open(store, view)
        glass(store, view, 456, 104, 300, 120)            // makes 590 warm
        store.release("trim 20")
        open(store, view)                                  // warm epoch: no levels yet
        DiPlayGlassStore.executor = Executor { worker.execute(it) }
        val reached = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val after: MutableList<String> = Collections.synchronizedList(ArrayList())
        val held = java.util.concurrent.atomic.AtomicBoolean(true)
        DiPlayGlassToken.probe = { _, s ->
            if (!held.get()) after += s
            else if (s == "blur") { held.set(false); reached.countDown(); proceed.await(20, TimeUnit.SECONDS) }
        }
        assertNull(store.glass("tile", 32, 104, 400, 120, 32, view))   // miss -> lazy levels on the worker
        assertTrue(reached.await(20, TimeUnit.SECONDS))
        store.release("home hidden")
        proceed.countDown()
        worker.submit {}.get(20, TimeUnit.SECONDS)
        assertTrue("the lazy build stopped at the next checkpoint: $after", after.size <= 1 && "render" !in after)
        assertTrue("nothing posted", shadowOf(Looper.getMainLooper()).isIdle)
        assertEquals("the cancelled tile was not written", 1, entries().size)
        DiPlayGlassToken.probe = null
        DiPlayGlassStore.executor = Executor { it.run() }
        open(store, view)
        val tile = glass(store, view, 32, 104, 400, 120, "tile")
        assertTrue("not latched: the next generation renders it", tile.sameAs(kit(32, 104, 400, 120, "tile")))
    }

    @Test fun writesRunOnTheDiskExecutorOnlyAfterTheMainThreadPublished() {
        val disk = ArrayList<Runnable>()
        DiPlayGlassStore.diskExecutor = Executor { disk += it }
        var workerTasks = 0
        DiPlayGlassStore.executor = Executor { workerTasks++; it.run() }
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        open(store, view)
        assertTrue("standard decode leaves disk untouched", disk.isEmpty())
        val tasksBefore = workerTasks
        assertNull(store.glass("panel", 456, 104, 300, 120, 32, view))
        disk.single().run() // first dynamic lookup schedules the sweep, before publication
        disk.clear()
        assertEquals("one worker task for the glass, no write on the worker", tasksBefore + 1, workerTasks)
        assertTrue("computed but not yet published: nothing queued, nothing on disk", disk.isEmpty() && entries().isEmpty())
        idle()
        assertNotNull("published without waiting for the write", store.glass("panel", 456, 104, 300, 120, 32, view))
        assertEquals("the write is queued on the disk executor by the publish", 1, disk.size)
        assertTrue(entries().isEmpty())
        disk.single().run()
        assertEquals(1, entries().size)
        // computed, then released before the main thread published: never written
        disk.clear()
        assertNull(store.glass("tile", 32, 104, 400, 120, 32, view))
        store.release("home hidden")
        idle()
        assertTrue("a result cancelled before its publish is not written", disk.isEmpty())
        assertEquals(1, entries().size)
    }

    @Test fun anotherStandardSizeDefersItsOwnLevelsUntilADynamicMiss() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        open(store, view)
        glass(store, view, 456, 104, 300, 120)
        store.release("trim 20")
        work.clear()
        open(store, view, 720)
        assertEquals("720 has precomputed assets even on an empty disk", 0, count("blur"))
        val g = glass(store, view, 456, 122, 300, 120)
        assertTrue("nonstandard rect needs its own levels", count("blur") > 0)
        assertTrue(g.sameAs(kit(456, 122, 300, 120, envH = 720)))
    }

    @Test fun oneTimingLineIsLoggedPerEpochWithHitsAndMisses() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        open(store, view)
        store.glass("panel", 456, 104, 300, 120, 32, view)
        store.glass("tile", 32, 104, 400, 120, 32, view)
        idle()
        repeat(3) { store.glass("panel", 456, 104, 300, 120, 32, view); idle() }
        store.release("trim 20")
        open(store, view)
        store.glass("panel", 456, 104, 300, 120, 32, view)
        store.glass("tile", 32, 104, 400, 120, 32, view)
        idle()
        val lines = ShadowLog.getLogsForTag("DiPlayGlass").map { it.msg }.filter { it.contains("first batch ready") }
        assertEquals(lines.toString(), 2, lines.size)
        assertTrue(lines[0], lines[0].contains("glass hit=0 miss=2") && !lines[0].contains("skipped"))
        assertTrue(lines[1], lines[1].contains("levels skipped (cache), glass hit=2 miss=0"))
        assertFalse("existing environment lines are kept",
            ShadowLog.getLogsForTag("DiPlayGlass").none { it.msg.contains("environment 1920x590 ready in") })
    }
}
