package com.shilapi.xcertplay.forensics

import android.content.Context
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
            override fun captureLauncher(privateDirectory: File, library: String) = noLaunch
        }
        val bundle = runOneIncident(bridge)
        assertTrue(calls.isNotEmpty())
        val first = calls.first()
        assertEquals(android.os.Process.myPid(), first.pid)
        assertTrue(first.maxBytes in 1..HELPER_MAX_BYTES)
        assertEquals(5_000L, first.timeout)
        assertTrue("helper writes only into a reserved store helper area, never into a bundle: ${first.output}",
            Regex(".*/forensics/helper/out-[0-9a-f]{32}$").matches(first.output.path))
        assertFalse("adopted into the bundle after the writer returned", first.output.exists())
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
            override fun captureLauncher(privateDirectory: File, library: String) = noLaunch
        }
        val bundle = runOneIncident(bridge)
        val manifest = JSONObject(File(bundle, "manifest.json").readText())
        val note = problem(manifest, "early/helper")!!
        assertEquals("DEGRADED", note.getString("status"))
        assertEquals("UNAVAILABLE:not_h53", note.getString("detail"))
        assertEquals("UNAVAILABLE:not_h53", JSONObject(File(bundle, "early/capabilities.json").readText()).getString("privileged"))
        assertFalse(File(bundle, "early/helper").listFiles().orEmpty().any { it.length() > 0 })
    }

    private val noLaunch = object : GeelyPacketCapture.Launcher {
        override fun newNonce() = "0".repeat(32)
        override fun lease(nonce: String) = object : GeelyPacketCapture.Lease { override fun renew() {}; override fun cancel() {} }
        override fun start(lease: GeelyPacketCapture.Lease, interfaceName: String, segmentBytes: Long, lifetimeMillis: Long) = "FAILED:test"
    }

    @Test fun captureWindowsCoverThePreWindowThenOnlyWhatTheEarlyFreezeDidNotCover() {
        class Call(val phaseWallMs: Long, val fromWallMs: Long, val maxBytes: Long)
        val calls = CopyOnWriteArrayList<Call>()
        var rotation = 0
        val capture = object : ManagedCapture {
            override fun status() = "RUNNING test"
            override fun freeze(): List<File> = error("whole-file freeze must not be used when a window is offered")
            override fun freezeWindow(fromWallMs: Long, maxBytes: Long): List<CaptureExtract> {
                calls += Call(System.currentTimeMillis(), fromWallMs, maxBytes)
                val content = "pcap-${calls.size}".toByteArray()
                return listOf(CaptureExtract("capture-window.pcap", "OK records=1", { content.inputStream() },
                    { if (calls.size == 2) "ROTATED_DURING_COPY rotations_before=$rotation after=${rotation + 1}" else null }))
            }
            override fun start() {}
            override fun heartbeat() {}
            override fun stop() {}
        }
        val runtime = ForensicsRuntime.start(app, object : PrivilegedBackends {
            override fun privileged(context: Context, store: ForensicsStore): PrivilegedEvidence? = null
            override fun capture(context: Context, store: ForensicsStore) = capture
        })!!
        await { runtime.startupStatus == "RUNNING" }
        val incidents = File(app.filesDir, "forensics/incidents")
        val triggerWall = System.currentTimeMillis()
        ForensicsHub.current()!!.sink.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, System.nanoTime(), 1, "test"))
        await { calls.size == 1 }
        Thread.sleep(50)
        ForensicsRuntime.stop()
        await { !ForensicsRuntime.ownerPresent() }
        assertEquals(2, calls.size)
        val early = calls[0]
        val final = calls[1]
        assertTrue("early from = trigger - 120 s (±2 s): ${triggerWall - early.fromWallMs}",
            kotlin.math.abs(triggerWall - 120_000 - early.fromWallMs) < 2_000)
        assertTrue("final starts where the early export started reading", final.fromWallMs in early.fromWallMs + 119_000..early.phaseWallMs)
        assertTrue(early.maxBytes in 1..CAPTURE_PHASE_MAX_BYTES)
        val bundle = incidents.listFiles()!!.single { OwnedNames.incident.matches(it.name) }
        assertEquals("pcap-1", File(bundle, "early/capture/capture-window.pcap").readText())
        assertEquals("pcap-2", File(bundle, "final/capture/capture-window.pcap").readText())
        val manifest = JSONObject(File(bundle, "manifest.json").readText())
        assertEquals("CHANGED_DURING_COPY", problem(manifest, "final/capture/capture-window.pcap", "CHANGED_DURING_COPY")?.getString("status"))
        assertEquals(null, problem(manifest, "early/capture/capture-window.pcap", "CHANGED_DURING_COPY"))
    }

    private fun problem(manifest: JSONObject, file: String, status: String): JSONObject? {
        val problems = manifest.getJSONArray("problems")
        for (index in 0 until problems.length()) {
            val entry = problems.getJSONObject(index)
            if (entry.getString("file") == file && entry.getString("status") == status) return entry
        }
        return null
    }

    @Test fun nonH53BridgeGivesAStatusOnlyCaptureThatNeverLaunches() {
        val bridge = object : GeelyForensicsBackends.Bridge {
            override fun status() = "UNAVAILABLE:not_h53"
            override fun snapshot(output: File, pid: Int, tids: IntArray, maxBytes: Long, timeoutMillis: Long) = status()
            override fun captureLauncher(privateDirectory: File, library: String): GeelyPacketCapture.Launcher = error("must not be built")
        }
        val runtime = ForensicsRuntime.start(app, GeelyForensicsBackends { bridge })!!
        await { runtime.startupStatus == "RUNNING" }
        assertEquals("UNAVAILABLE:not_h53", runtime.capabilities().getString("capture"))
    }

    /** INDEPENDENT-HELPER-REVIEW P2-3: an unconfirmed writer's directory never enters a published bundle. */
    @Test fun anUnconfirmedHelperWriterIsWithheldWithItsBudgetUntilItIsObservedGone() {
        val release = CountDownLatch(1)
        val idle = java.util.concurrent.atomic.AtomicBoolean(false)
        val outputs = CopyOnWriteArrayList<File>()
        val helper = object : PrivilegedEvidence {
            override fun status() = "OK"
            override fun snapshot(outputDirectory: File, pid: Int, tids: List<Int>, maxBytes: Long, deadlineMillis: Long): String {
                outputs += outputDirectory
                File(outputDirectory, "thread-1.txt").writeText("early bytes")
                Thread {
                    release.await(20, TimeUnit.SECONDS)
                    File(outputDirectory, "late.txt").writeText("written after the caller gave up")
                    idle.set(true)
                }.start()
                return "TIMEOUT:writer_unconfirmed"
            }
            override fun writerIdle() = idle.get()
        }
        val runtime = ForensicsRuntime.start(app, object : PrivilegedBackends {
            override fun privileged(context: Context, store: ForensicsStore) = helper
            override fun capture(context: Context, store: ForensicsStore): ManagedCapture? = null
        })!!
        await { runtime.startupStatus == "RUNNING" }
        val incidents = File(app.filesDir, "forensics/incidents")
        ForensicsHub.current()!!.sink.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, System.nanoTime(), 1, "test"))
        await { File(incidents.listFiles()?.firstOrNull { it.name.startsWith(".tmp-incident-") } ?: File("/nonexistent"), "early/capabilities.json").isFile }
        val open = incidents.listFiles()!!.single { it.name.startsWith(".tmp-incident-") }
        assertFalse("nothing of the unconfirmed writer inside the bundle", File(open, "early/helper").exists())
        assertTrue("still reserved and present outside the bundle", outputs.first().isDirectory)
        assertEquals(1, runtime.capabilities().getInt("withheldHelperOutputs"))

        release.countDown()
        await { File(outputs.first(), "late.txt").isFile || !outputs.first().exists() }
        ForensicsRuntime.stop()
        await { !ForensicsRuntime.ownerPresent() }
        val bundle = incidents.listFiles()!!.single { OwnedNames.incident.matches(it.name) }
        val manifest = JSONObject(File(bundle, "manifest.json").readText())
        assertEquals("WITHHELD_UNCONFIRMED_WRITER", problem(manifest, "early/helper", "WITHHELD_UNCONFIRMED_WRITER")?.getString("status"))
        assertFalse(bundle.walkTopDown().any { it.name == "late.txt" || it.name == "thread-1.txt" })
        // Every file the manifest lists still has the recorded hash (nothing changed after publication).
        val files = manifest.getJSONArray("files")
        for (index in 0 until files.length()) {
            val entry = files.getJSONObject(index)
            if (!entry.has("sha256")) continue
            val file = File(bundle, entry.getString("file"))
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
            assertEquals(entry.getString("file"), entry.getString("sha256"), digest)
        }
        assertTrue("withheld output removed only after the writer was observed gone",
            File(app.filesDir, "forensics/helper").listFiles().orEmpty().isEmpty())
    }

    @Test fun programAreaFloorRefusalNeverOpensTheBridge() {
        val opened = java.util.concurrent.atomic.AtomicInteger()
        val backends = GeelyForensicsBackends { opened.incrementAndGet(); error("must not open") }
        val store = ForensicsStore(File(app.filesDir, "forensics-floor"), ForensicsBudget.of(null),
            FreeSpace { ForensicsBudget.MIN_FREE_RESERVE_BYTES + 1024 }).also { it.initialize() }
        val evidence = backends.privileged(app, store)
        assertTrue(evidence.status(), evidence.status().startsWith("UNAVAILABLE:program_area_LOW_SPACE"))
        assertEquals(evidence.status(), evidence.snapshot(File(app.filesDir, "x"), 1, emptyList(), 1, 1))
        assertEquals(evidence.status(), backends.capture(app, store).status())
        assertEquals(0, opened.get())
    }

    /** Parent S6/S7 integration: the real managed capture keeps renewing its lease while a slow freeze runs. */
    @Test fun realPacketCaptureLeaseIsRenewedDuringASlowHelperFreeze() {
        val renewals = java.util.concurrent.atomic.AtomicInteger()
        val renewalsDuringSnapshot = java.util.concurrent.atomic.AtomicInteger(-1)
        val launcher = object : GeelyPacketCapture.Launcher {
            override fun newNonce() = "a".repeat(32)
            override fun lease(nonce: String) = object : GeelyPacketCapture.Lease {
                override fun renew() { renewals.incrementAndGet() }
                override fun cancel() {}
            }
            override fun start(lease: GeelyPacketCapture.Lease, interfaceName: String, segmentBytes: Long, lifetimeMillis: Long) = "LAUNCHED"
        }
        val slow = object : PrivilegedEvidence {
            override fun status() = "OK"
            override fun snapshot(outputDirectory: File, pid: Int, tids: List<Int>, maxBytes: Long, deadlineMillis: Long): String {
                val before = renewals.get()
                Thread.sleep(3_200)
                renewalsDuringSnapshot.set(renewals.get() - before)
                return "OK"
            }
        }
        val runtime = ForensicsRuntime.start(app, object : PrivilegedBackends {
            override fun privileged(context: Context, store: ForensicsStore) = slow
            override fun capture(context: Context, store: ForensicsStore) =
                GeelyPacketCapture(store, launcher, segmentBytes = 1L shl 20, interfaces = { listOf("wlan0") })
        })!!
        await { runtime.startupStatus == "RUNNING" }
        assertTrue(runtime.capabilities().getString("capture"), runtime.capabilities().getString("capture").startsWith("RUNNING iface=wlan0"))
        ForensicsHub.current()!!.sink.onTrigger(ForensicsTriggerFactory.stall())
        await { renewalsDuringSnapshot.get() >= 0 }
        assertTrue("lease renewed during the 3.2 s freeze: ${renewalsDuringSnapshot.get()}", renewalsDuringSnapshot.get() >= 2)
    }

    private object ForensicsTriggerFactory {
        fun stall() = ForensicTrigger(TriggerKind.HANDLER_STALL, System.nanoTime(), 1, "slow")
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
