// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.graphics.Bitmap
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/**
 * The material of a screen the user has already seen must not be computed again only because the store was
 * released (home hidden for the projection, TRIM_MEMORY_UI_HIDDEN, last shell detached, low memory). The work
 * is measured by the computation's own cancellation checkpoints: "blur" (environment levels) and "render"
 * (glass rows). The reopened glass must be pixel-identical to the computed one.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [29], qualifiers = "w1920dp-h590dp-mdpi")
class DiPlayGlassReuseTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var previous: Executor? = null
    private var previousDisk: Executor? = null
    private val work = ConcurrentHashMap<String, AtomicInteger>()

    /** The Host home's surfaces at 590 (variant, x, y, w, h, radius), as laid out by the approved design. */
    private val home = listOf(
        listOf("control", 768, 18, 384, 64, 32), listOf("control", 1698, 18, 190, 64, 32),
        listOf("tile", 32, 104, 400, 223, 32), listOf("tileOn", 32, 343, 400, 223, 32),
        listOf("panel", 456, 104, 1432, 462, 32),
    )

    @Before fun setUp() {
        File(context.cacheDir, "diplay-glass").deleteRecursively()
        previous = DiPlayGlassStore.executor
        DiPlayGlassStore.executor = Executor { it.run() }
        previousDisk = DiPlayGlassStore.diskExecutor
        DiPlayGlassStore.diskExecutor = Executor { it.run() }
        DiPlayGlassToken.probe = { _, stage -> work.getOrPut(stage) { AtomicInteger() }.incrementAndGet() }
    }

    @After fun tearDown() {
        DiPlayGlassToken.probe = null
        DiPlayGlassStore.shared(context).release()
        previous?.let { DiPlayGlassStore.executor = it }
        previousDisk?.let { DiPlayGlassStore.diskExecutor = it }
        File(context.cacheDir, "diplay-glass").deleteRecursively()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun count(stage: String) = work[stage]?.get() ?: 0

    private fun open(store: DiPlayGlassStore, view: View): List<Bitmap> {
        store.ensure(1920, 590, view); idle()
        assertTrue("environment ready", store.ensure(1920, 590, view))
        home.forEach { store.glass(it[0] as String, it[1] as Int, it[2] as Int, it[3] as Int, it[4] as Int, it[5] as Int, view) }
        idle()
        return home.map {
            val glass = store.glass(it[0] as String, it[1] as Int, it[2] as Int, it[3] as Int, it[4] as Int, it[5] as Int, view)
            assertNotNull("glass $it ready", glass)
            glass!!
        }
    }

    @Test fun aReleasedHomeReopensWithoutComputingItsMaterialAgain() {
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        val first = open(store, view)
        assertEquals("cold home must not build the blur pyramid", 0, count("blur"))
        assertEquals("cold home must not render pixels", 0, count("render"))
        assertEquals("precomputed pixels never go to the disk writer", 0L, store.pendingDiskBytes)
        assertTrue(File(context.cacheDir, "diplay-glass").walk().none { it.isFile })

        for (cause in listOf("trim 20", "home hidden", "low memory")) {
            store.release(cause)
            work.clear()
            val again = open(store, view)
            assertEquals("$cause: no environment level is computed again", 0, count("blur"))
            assertEquals("$cause: no glass is computed again", 0, count("render"))
            first.zip(again).forEach { (a, b) -> assertTrue("$cause: pixel-identical", a.sameAs(b)) }
        }
    }
}
