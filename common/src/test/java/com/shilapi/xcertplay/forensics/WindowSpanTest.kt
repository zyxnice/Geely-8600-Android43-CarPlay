package com.shilapi.xcertplay.forensics

import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * S8 window span: with the default capacities, the >= 120 s pre-window (early) and the whole incident
 * including the reconnect (final, up to 120 s + 300 s) are covered at the target event rate, and any
 * shortfall is written as an explicit gap instead of a silently shorter window.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class WindowSpanTest {
    @get:Rule val temporary = TemporaryFolder()
    private var now = 0L
    private val second = 1_000_000_000L
    private lateinit var files: File
    private lateinit var store: ForensicsStore
    private var installation: ForensicsHub.Installation? = null

    @Before fun setUp() {
        files = temporary.newFolder("files")
        File(files, "logs").mkdirs()
        store = ForensicsStore(File(files, "forensics"), ForensicsBudget.of(256L shl 20), FreeSpace { 64L shl 30 })
            .also { it.initialize() }
    }

    @After fun tearDown() { installation?.let { ForensicsHub.uninstall(it) } }

    /** Target control-stage rate: a /feedback round trip (~10 stage events) every second plus margin. */
    private val targetEventsPerSecond = 20

    @Test fun stageRingCoversPreWindowAndWholeIncidentAtTargetRateAndReportsAGapBeyondIt() {
        val ring = StageRing()
        var time = 0L
        repeat(420 * targetEventsPerSecond) { time += second / targetEventsPerSecond; ring.record(time, 1, ControlStage.READ_ENTER) }
        val final = ring.snapshot(time - 420 * second)
        assertTrue("420 s at $targetEventsPerSecond/s fits ${ring.capacity}", final.windowCovered)

        val flood = StageRing()
        time = 0L
        repeat(120 * 200) { time += second / 200; flood.record(time, 1, ControlStage.READ_ENTER) }
        val gapped = flood.snapshot(time - 120 * second)
        assertFalse("200 events/s for 120 s exceeds the ring: reported as a gap", gapped.windowCovered)
        assertTrue(gapped.oldestRetainedNs!! > time - 120 * second)
    }

    private fun recorder(settings: RecorderSettings): IncidentRecorder {
        val recorder = IncidentRecorder(
            store = store, emergency = EmergencyLog(store).also { it.initialize() }, blackBox = BlackBox(store, 64 * 1024).also { it.start() },
            installationProvider = { installation },
            sampler = ControlTcpSampler(ProcNetReader(temporary.newFolder()), TcpInfoProbe(descriptor = { null })),
            settings = settings,
            monotonic = { now },
            wall = { 1_796_400_000_000L + now / 1_000_000L },
            logcat = CommandRunner { _, _ -> CommandResult("OK", ByteArray(0).inputStream()) },
        )
        installation = ForensicsHub.install(recorder, StageRing(), { now })
        return recorder
    }

    /** Runs [seconds] of simulated time: control traffic at the target rate, recorder ticks every 0.5 s. */
    private fun run(recorder: IncidentRecorder, probe: ControlSessionProbe, seconds: Int) {
        repeat(seconds * 2) {
            now += second / 2
            repeat(targetEventsPerSecond / 2 / 2) { // each request below records 2+ stage events
                probe.readEnter(); probe.readReturn(40)
            }
            recorder.tick()
        }
    }

    private fun incidentFiles(): File = store.incidents.listFiles()!!.single { OwnedNames.incident.matches(it.name) }

    private fun firstLine(file: File) = file.readLines().first()

    @Test fun defaultHistoriesCoverEarlyAndFinalWindowsOfAFullLengthIncident() {
        now = 10 * second
        val recorder = recorder(RecorderSettings())
        val probe = ForensicsHub.openControl(null)!!
        run(recorder, probe, 200) // > 120 s of history before the trigger
        recorder.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, now, probe.serial, "span"))
        recorder.tick()
        run(recorder, probe, 301) // no stable reconnect: closes at maxIncident (300 s), window 420 s
        assertFalse(recorder.hasOpenIncident)
        val bundle = incidentFiles()
        for (phase in listOf("early", "final")) {
            assertTrue("$phase samples: " + firstLine(File(bundle, "$phase/samples.txt")), firstLine(File(bundle, "$phase/samples.txt")).contains("covered=true"))
            assertTrue("$phase signals", firstLine(File(bundle, "$phase/signals.csv")).contains("covered=true"))
            assertTrue("$phase stages", File(bundle, "$phase/control-stages.csv").readLines()[1].contains("covered=true"))
        }
        val manifest = JSONObject(File(bundle, "manifest.json").readText())
        assertNull(problem(manifest, "WINDOW_GAP"))
        assertNull(problem(manifest, "WINDOW_BEFORE_RECORDING_START"))
    }

    @Test fun theOldSampleHistoryWouldSilentlyMissThePreWindowInTheFinalFreezeAndIsNowReported() {
        now = 10 * second
        val recorder = recorder(RecorderSettings(sampleHistory = 600))
        val probe = ForensicsHub.openControl(null)!!
        run(recorder, probe, 200)
        recorder.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, now, probe.serial, "span"))
        recorder.tick()
        run(recorder, probe, 301)
        val bundle = incidentFiles()
        assertTrue(firstLine(File(bundle, "early/samples.txt")).contains("covered=true"))
        assertTrue(firstLine(File(bundle, "final/samples.txt")).contains("covered=false"))
        val gap = problem(JSONObject(File(bundle, "manifest.json").readText()), "WINDOW_GAP")
        assertNotNull(gap)
        assertEquals("final/samples", gap!!.getString("file"))
    }

    @Test fun aWindowReachingBeforeTheRecordingStartIsReported() {
        now = 10 * second
        val recorder = recorder(RecorderSettings())
        val probe = ForensicsHub.openControl(null)!!
        run(recorder, probe, 30) // only 30 s recorded before the trigger
        recorder.onTrigger(ForensicsTriggerAt.now(now, probe.serial))
        recorder.tick()
        recorder.shutdown("test")
        val start = problem(JSONObject(File(incidentFiles(), "manifest.json").readText()), "WINDOW_BEFORE_RECORDING_START")
        assertNotNull(start)
        assertTrue(start!!.getString("detail"), start.getString("detail").contains("missing_ms=90"))
    }

    private object ForensicsTriggerAt {
        fun now(at: Long, serial: Int) = ForensicTrigger(TriggerKind.HANDLER_STALL, at, serial, "start")
    }

    private fun problem(manifest: JSONObject, status: String): JSONObject? {
        val problems = manifest.getJSONArray("problems")
        for (index in 0 until problems.length()) if (problems.getJSONObject(index).getString("status") == status) return problems.getJSONObject(index)
        return null
    }
}
