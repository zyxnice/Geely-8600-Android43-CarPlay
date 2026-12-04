package com.shilapi.xcertplay.forensics

import android.content.Context
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs

/** S6: the real backend adapter, driven through the real runtime/recorder/bundle path with a fake bridge. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class GeelyForensicsBackendsTest {
    private lateinit var app: Context

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        ShadowStatFs.registerStats(app.filesDir, 4_000_000, 2_000_000, 2_000_000)
        File(app.filesDir, "logs").mkdirs()
    }

    @After fun tearDown() {
        ForensicsRuntime.stop()
        await { !ForensicsRuntime.ownerPresent() }
    }

    private class Call(val output: File, val pid: Int, val tids: List<Int>, val maxBytes: Long, val timeout: Long)

    @Test fun helperOutputLandsInTheBundleUnderTheReservedCaps() {
        val calls = CopyOnWriteArrayList<Call>()
        val bridge = object : GeelyForensicsBackends.Bridge {
            override fun status() = "OK"
            override fun snapshot(output: File, pid: Int, tids: IntArray, maxBytes: Long, timeoutMillis: Long): String {
                calls += Call(output, pid, tids.toList(), maxBytes, timeoutMillis)
                File(output, "thread-1.txt").writeText("[<c0>] sk_wait_data\n")
                File(output, "helper-status.txt").writeText("thread-1.txt OK bytes=21\n")
                return "OK:files=2 bytes=46 items=1"
            }
        }
        val bundle = runOneIncident(bridge)
        assertTrue(calls.isNotEmpty())
        val first = calls.first()
        assertEquals(android.os.Process.myPid(), first.pid)
        assertTrue(first.maxBytes in 1..HELPER_MAX_BYTES)
        assertEquals(5_000L, first.timeout)
        assertTrue("helper writes only into the open bundle: ${first.output}", first.output.path.contains("/.tmp-incident-") && first.output.path.endsWith("/early/helper"))
        assertEquals("[<c0>] sk_wait_data\n", File(bundle, "early/helper/thread-1.txt").readText())
        val manifest = JSONObject(File(bundle, "manifest.json").readText())
        assertTrue(manifest.toString(), problem(manifest, "early/helper")?.getString("status") == "OK")
        val capabilities = JSONObject(File(bundle, "early/capabilities.json").readText())
        assertEquals("OK", capabilities.getString("privileged"))
    }

    @Test fun unavailableAndTimeoutAreRecordedAsDegradedNeverAsSuccess() {
        val answer = "UNAVAILABLE:not_h53"
        val bridge = object : GeelyForensicsBackends.Bridge {
            override fun status() = "UNAVAILABLE:not_h53"
            override fun snapshot(output: File, pid: Int, tids: IntArray, maxBytes: Long, timeoutMillis: Long) = answer
        }
        val bundle = runOneIncident(bridge)
        val manifest = JSONObject(File(bundle, "manifest.json").readText())
        val note = problem(manifest, "early/helper")!!
        assertEquals("DEGRADED", note.getString("status"))
        assertEquals("UNAVAILABLE:not_h53", note.getString("detail"))
        assertEquals("UNAVAILABLE:not_h53", JSONObject(File(bundle, "early/capabilities.json").readText()).getString("privileged"))
        assertFalse(File(bundle, "early/helper").listFiles().orEmpty().any { it.length() > 0 })
    }

    private fun runOneIncident(bridge: GeelyForensicsBackends.Bridge): File {
        val runtime = ForensicsRuntime.start(app, GeelyForensicsBackends { bridge })!!
        await { runtime.startupStatus == "RUNNING" }
        val incidents = File(app.filesDir, "forensics/incidents")
        ForensicsHub.current()!!.sink.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, System.nanoTime(), 1, "test"))
        await { File(incidents.listFiles()?.firstOrNull { it.name.startsWith(".tmp-incident-") } ?: File("/nonexistent"), "early/capabilities.json").isFile }
        ForensicsRuntime.stop()
        await { !ForensicsRuntime.ownerPresent() }
        return incidents.listFiles()!!.single { OwnedNames.incident.matches(it.name) }
    }

    private fun problem(manifest: JSONObject, file: String): JSONObject? {
        val problems = manifest.getJSONArray("problems")
        for (index in 0 until problems.length()) {
            val entry = problems.getJSONObject(index)
            if (entry.getString("file") == file) return entry
        }
        return null
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("condition not reached")
            Thread.sleep(25)
        }
    }
}
