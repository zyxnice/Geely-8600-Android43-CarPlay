package com.shilapi.xcertplay.forensics

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Regressions for INDEPENDENT-RECORDER-REVIEW (P1-3, P2-4, P2-5) and S8 integration notes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ForensicsRecorderReviewRegressionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val mib = 1024L * 1024
    private var now = 10_000_000_000L
    private lateinit var files: File
    private lateinit var store: ForensicsStore
    private lateinit var emergency: EmergencyLog
    private var installation: ForensicsHub.Installation? = null
    private val joinWindow = ArrayList<Boolean>()

    @Before fun setUp() {
        files = temporary.newFolder("files")
        File(files, "logs").mkdirs()
        store = ForensicsStore(File(files, "forensics"), ForensicsBudget.of(64 * mib), FreeSpace { 100_000L * mib }, listOf(File(files, "logs")))
        store.initialize()
        emergency = EmergencyLog(store).also { it.initialize() }
    }

    @After fun tearDown() {
        installation?.let { ForensicsHub.uninstall(it) }
    }

    private fun recorder(
        privileged: PrivilegedEvidence? = null,
        capture: PacketCapture? = null,
        stackCapture: (Thread?, Long) -> Evidence<String> = { thread, millis -> ThreadSnapshot.javaStack(thread, millis) },
    ): IncidentRecorder {
        val recorder = IncidentRecorder(
            store = store, emergency = emergency, blackBox = BlackBox(store, 8 * 1024).also { it.start() },
            installationProvider = { installation },
            sampler = ControlTcpSampler(ProcNetReader(temporary.newFolder()), TcpInfoProbe(descriptor = { null })),
            settings = RecorderSettings(maxIncidentNs = 1L, cooldownNs = 0L),
            monotonic = { now }, wall = { 1_796_383_344_545L + now / 1_000_000L },
            logcat = CommandRunner { _, _ -> CommandResult("OK", ByteArray(0).inputStream()) },
            privileged = privileged, capture = capture,
            onJoinWindow = { joinWindow += it },
            stackCapture = stackCapture,
        )
        installation = ForensicsHub.install(recorder, StageRing(256), { now })
        return recorder
    }

    // --- P1-3: commit result ---------------------------------------------------------------------

    @Test fun manifestWriteFailureIsNotPublishedOrCountedAsCommitted() {
        val recorder = recorder()
        recorder.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, now, 1, "stall"))
        recorder.tick()
        val temp = store.incidents.listFiles()!!.single { it.name.startsWith(".tmp-incident-") }
        File(temp, "manifest.json").mkdirs() // a real I/O failure for the manifest write
        now += 10
        recorder.tick()
        assertEquals(0, recorder.committedCount)
        assertEquals(1, recorder.incompleteCount)
        assertTrue(store.incidents.listFiles()!!.none { OwnedNames.incident.matches(it.name) })
        assertTrue(store.incidents.listFiles()!!.any { OwnedNames.incomplete.matches(it.name) })
        assertTrue(emergency.records().any { it.contains("INCIDENT_NOT_COMMITTED") && it.contains("manifest_write_failed") })
    }

    @Test fun finalRenameFailureIsIncompleteAndKeepsTheManifest() {
        val bundle = IncidentBundle.open(store, 42L, 1, mib)!!
        bundle.writeText("a.txt", "evidence")
        File(store.incidents, bundle.name).apply { mkdirs(); File(this, "squatter").writeText("x") }
        val result = bundle.commit(JSONObject(), IncidentPriority.DISCONNECT)
        assertTrue(result is IncidentBundle.CommitResult.Incomplete)
        assertNull(result.published)
        assertEquals("final_rename_failed", (result as IncidentBundle.CommitResult.Incomplete).reason)
        assertEquals(emptyList<String>(), IncidentVerifier.verify(result.directory!!))
    }

    @Test fun committedBundleVerifiesAndCorruptionIsDetected() {
        val bundle = IncidentBundle.open(store, 43L, 1, mib)!!
        bundle.writeText("early/a.txt", "alpha")
        bundle.writeBytes("early/b.bin", ByteArray(5000) { it.toByte() })
        val published = bundle.commit(JSONObject(), IncidentPriority.DISCONNECT).published!!
        assertEquals(emptyList<String>(), IncidentVerifier.verify(published))
        File(published, "early/b.bin").writeBytes(ByteArray(5000) { (it + 1).toByte() })
        assertEquals(listOf("SHA256:early/b.bin"), IncidentVerifier.verify(published))
        File(published, "early/a.txt").delete()
        assertTrue(IncidentVerifier.verify(published).contains("MISSING:early/a.txt"))
    }

    // --- P2-4: external writer finalization ------------------------------------------------------------

    @Test fun helperOutputIsRegisteredBoundedAndLinkSafe() {
        val sentinel = temporary.newFile("sentinel.log").apply { writeBytes(byteArrayOf(9, 8, 7)) }
        var budget = 0L
        val helper = object : PrivilegedEvidence {
            override fun status() = "OK"
            override fun snapshot(outputDirectory: File, pid: Int, tids: List<Int>, maxBytes: Long, deadlineMillis: Long): String {
                budget = maxBytes
                File(outputDirectory, "a-dmesg.txt").writeText("kernel lines")
                File(outputDirectory, "b-huge.bin").writeBytes(ByteArray((maxBytes + 1).toInt()))
                Files.createSymbolicLink(File(outputDirectory, "c-link").toPath(), sentinel.toPath())
                repeat(HELPER_MAX_FILES + 5) { File(outputDirectory, "z-$it.txt").writeText("$it") }
                return "OK"
            }
        }
        val recorder = recorder(privileged = helper)
        recorder.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, now, 1, "stall"))
        recorder.tick()
        now += 10
        recorder.tick()
        val committed = store.incidents.listFiles()!!.single { OwnedNames.incident.matches(it.name) }
        val manifest = JSONObject(File(committed, "manifest.json").readText())
        val listed = (0 until manifest.getJSONArray("files").length()).map { manifest.getJSONArray("files").getJSONObject(it) }
        val dmesg = listed.single { it.getString("file") == "early/helper/a-dmesg.txt" }
        assertEquals(IncidentBundle.sha256(File(committed, "early/helper/a-dmesg.txt")), dmesg.getString("sha256"))
        val problems = manifest.getJSONArray("problems").toString()
        assertTrue(problems.contains("b-huge.bin") && problems.contains("OVER_LIMIT_REMOVED"))
        assertTrue(problems.contains("c-link") && problems.contains("REJECTED_SYMLINK"))
        assertFalse(File(committed, "early/helper/b-huge.bin").exists())
        assertFalse(File(committed, "early/helper/c-link").exists())
        assertArrayEquals(byteArrayOf(9, 8, 7), sentinel.readBytes())
        val helperFiles = File(committed, "early/helper").listFiles()!!
        assertTrue(helperFiles.size <= HELPER_MAX_FILES)
        assertTrue(helperFiles.sumOf { it.length() } <= budget)
        assertEquals(emptyList<String>(), IncidentVerifier.verify(committed))
        File(committed, "early/helper/a-dmesg.txt").writeText("tampered")
        assertTrue(IncidentVerifier.verify(committed).any { it.endsWith("early/helper/a-dmesg.txt") })
    }

    // --- S8 integration notes -----------------------------------------------------------------------

    @Test fun captureFreezeFailureIsPersisted() {
        val capture = object : PacketCapture {
            override fun status() = "OK"
            override fun freeze(): List<File> = throw java.io.IOException("ring busy")
        }
        val recorder = recorder(capture = capture)
        recorder.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, now, 1, "stall"))
        recorder.tick()
        now += 10
        recorder.tick()
        val committed = store.incidents.listFiles()!!.single { OwnedNames.incident.matches(it.name) }
        val problems = JSONObject(File(committed, "manifest.json").readText()).getJSONArray("problems").toString()
        assertTrue(problems.contains("freeze:IOException:ring busy"))
    }

    @Test fun bothControllerStageFormsDriveTheJoinWindow() {
        val recorder = recorder()
        recorder.onConnectionEvent("CONNECTION_DIAGNOSTIC attempt=2 run=1 phase=WIRELESS stage=CarPlayStatus\$WaitingForWifiJoin")
        recorder.onConnectionEvent("CONNECTION_DIAGNOSTIC attempt=2 run=1 phase=WIRELESS stage=Failed")
        recorder.onConnectionEvent("CONNECTION_DIAGNOSTIC attempt=3 run=1 phase=WIRELESS stage=WaitingForWifiJoin")
        recorder.onConnectionEvent("CONNECTION_DIAGNOSTIC attempt=3 run=1 phase=WIRELESS teardown begin transport=WIRELESS")
        recorder.processPending()
        assertEquals(listOf(true, false, true, false), joinWindow)
    }

    // --- P2-5: stack capture saturation through the recorder -------------------------------------------

    @Test fun hungStackCapturesDegradeWithoutUnboundedThreads() {
        val release = CountDownLatch(1)
        val hang: (Thread) -> Array<StackTraceElement> = { release.await(); emptyArray() }
        val recorder = recorder(stackCapture = { thread, _ -> ThreadSnapshot.javaStack(thread, 20, hang) })
        ForensicsHub.openControl(null)!!.also { it.activated() }
        repeat(4) {
            recorder.onSessionEnded(null, "CONTROL", "PEER_EOF")
            recorder.tick()
            now += 10
            recorder.tick()
            assertTrue(ThreadSnapshot.liveCaptures <= ThreadSnapshot.MAX_LIVE_CAPTURES)
        }
        val stacks = store.incidents.listFiles()!!.filter { OwnedNames.incident.matches(it.name) }
            .flatMap { listOf(File(it, "early/control-thread-stacks.txt"), File(it, "final/control-thread-stacks.txt")) }
            .joinToString("\n") { it.readText() }
        assertTrue(stacks.contains("stack_capture_saturated"))
        release.countDown()
        val deadline = System.nanoTime() + 5_000_000_000L
        while (ThreadSnapshot.liveCaptures > 0 && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(0, ThreadSnapshot.liveCaptures)
    }
}
