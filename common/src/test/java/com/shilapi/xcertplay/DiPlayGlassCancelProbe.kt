// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.os.Looper
import android.view.View
import org.junit.After
import org.junit.Assume.assumeTrue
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Timing probe on a real worker thread (not a gate; runs only with DIPLAY_GLASS_PROBE=<output file>).
 * It starts a long environment build / glass render, releases the store while the worker is inside
 * DiPlayGlassKit, then samples the worker's stack and measures how long a task queued after the release
 * waits. The deterministic checks live in DiPlayGlassStoreTest; this records wall-clock evidence.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [29], qualifiers = "w1920dp-h590dp-mdpi")
class DiPlayGlassCancelProbe {
    private val context get() = RuntimeEnvironment.getApplication()
    private val out = System.getenv("DIPLAY_GLASS_PROBE")
    private var previous: Executor? = null
    private lateinit var pool: ExecutorService
    @Volatile private var worker: Thread? = null
    private val report = StringBuilder()

    @Before fun setUp() {
        assumeTrue("set DIPLAY_GLASS_PROBE=<file> to run the probe", !out.isNullOrEmpty())
        previous = DiPlayGlassStore.executor
        pool = Executors.newSingleThreadExecutor { r -> Thread(r, "probe-glass").also { worker = it } }
    }

    @After fun tearDown() {
        if (out.isNullOrEmpty()) return
        DiPlayGlassStore.shared(context).release()
        previous?.let { DiPlayGlassStore.executor = it }
        pool.shutdownNow()
        File(out).appendText(report.toString())
    }

    private fun ms(from: Long) = (System.nanoTime() - from) / 1_000_000

    private fun kitFrames(): List<String> = worker?.stackTrace.orEmpty()
        .filter { it.className.startsWith("com.shilapi.xcertplay.DiPlayGlass") }
        .map { "${it.className.substringAfterLast('.')}.${it.methodName}" }

    /** Waits until the worker is inside [method], releases, and reports what the worker still does. */
    private fun releaseWhileRunning(label: String, method: String, fullMs: Long) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (kitFrames().none { it.endsWith(method) }) {
            check(System.nanoTime() < deadline) { "worker never reached $method" }
            Thread.sleep(0, 200_000)
        }
        val atRelease = kitFrames().firstOrNull() ?: "?"
        val released = System.nanoTime()
        DiPlayGlassStore.shared(context).release()
        val marker = pool.submit<Long> { ms(released) }
        val seen = LinkedHashSet<String>()
        while (!marker.isDone) { kitFrames().firstOrNull()?.let { seen += it }; Thread.sleep(1) }
        val waited = marker.get()
        shadowOf(Looper.getMainLooper()).idle()
        report.append("$label\tfull_ms=$fullMs\tin_at_release=$atRelease\tnext_task_waited_ms=$waited\t")
            .append("frames_after_release=${seen.joinToString(",")}\tready=${DiPlayGlassStore.shared(context).ready}\n")
    }

    @Test fun environmentBuildReleasedWhileRunning() {
        val t = System.nanoTime()
        DiPlayGlassStore.loadEnvironment(context, 1920, 591)
        val full = ms(t)
        val started = CountDownLatch(1)
        DiPlayGlassStore.executor = Executor { r -> pool.execute { started.countDown(); r.run() } }
        DiPlayGlassStore.shared(context).ensure(1920, 591, View(context))
        started.await()
        releaseWhileRunning("environment", "blurFixed", full)
    }

    @Test fun glassRenderReleasedWhileRunning() {
        DiPlayGlassStore.executor = Executor { it.run() }
        val store = DiPlayGlassStore.shared(context)
        val view = View(context)
        store.ensure(1920, 590, view); shadowOf(Looper.getMainLooper()).idle()
        check(store.ensure(1920, 590, view))
        val env = DiPlayGlassStore.loadEnvironment(context, 1920, 590).second
        val t = System.nanoTime()
        DiPlayGlassKit.render(env, 0f, 0f, 1920, 590, 32f, "panel")
        val full = ms(t)
        DiPlayGlassStore.executor = Executor { r -> pool.execute(r) }
        store.glass("panel", 0, 0, 1920, 590, 32, view)
        releaseWhileRunning("glass", "render", full)
    }
}
