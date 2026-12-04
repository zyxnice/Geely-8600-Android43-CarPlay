package com.shilapi.xcertplay.forensics

import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class IncidentRecorderTest {
    @get:Rule val temporary = TemporaryFolder()
    private val mib = 1024L * 1024
    private var now = 10_000_000_000L
    private var available = 100_000L * mib
    private val wallBase = 1_796_383_344_545L
    private lateinit var files: File
    private lateinit var store: ForensicsStore
    private lateinit var emergency: EmergencyLog
    private lateinit var blackBox: BlackBox
    private var installation: ForensicsHub.Installation? = null
    private val rawLogcat = ("12-04 19:22:02.640  4272 12281 I xcertplay-usb: airplay rx POST /feedback cseq=7 body=0\n" +
        "12-04 19:22:02.641  4272 12281 I xcertplay-usb: TRACE airplay control rx headers={cseq=7} bodyHex=00ff\n").toByteArray()
    private lateinit var legacy: File

    @Before fun setUp() {
        files = temporary.newFolder("files")
        val logs = File(files, "logs").apply { mkdirs() }
        legacy = File(logs, "diplay.log").apply { writeText("19:22:24.544  Receive: video ended=true body=raw\n") }
        store = newStore()
        emergency = EmergencyLog(store).also { it.initialize() }
        blackBox = BlackBox(store, 8 * 1024).also { it.start() }
    }

    @After fun tearDown() {
        installation?.let { ForensicsHub.uninstall(it) }
    }

    private fun newStore(limit: Long = 64 * mib) =
        ForensicsStore(File(files, "forensics"), ForensicsBudget.of(limit), FreeSpace { available }, listOf(File(files, "logs")))
            .also { it.initialize() }

    private fun recorder(
        settings: RecorderSettings = RecorderSettings(),
        privileged: PrivilegedEvidence? = null,
    ): IncidentRecorder {
        lateinit var recorder: IncidentRecorder
        recorder = IncidentRecorder(
            store = store, emergency = emergency, blackBox = blackBox,
            installationProvider = { installation },
            sampler = ControlTcpSampler(ProcNetReader(temporary.newFolder()), TcpInfoProbe(descriptor = { null })),
            settings = settings,
            monotonic = { now },
            wall = { wallBase + now / 1_000_000L },
            logcat = CommandRunner { _, _ -> CommandResult("OK", rawLogcat.inputStream()) },
            legacyLogs = listOf(legacy),
            privileged = privileged,
        )
        installation = ForensicsHub.install(recorder, StageRing(256), { now })
        return recorder
    }

    private fun activeProbe(): ControlSessionProbe = ForensicsHub.openControl(null)!!.also {
        it.readEnter(); it.readReturn(40); it.parsed(1, 0, 0)
        it.handlerEnter(1, RequestKind.RECORD, 0); it.activated(); it.handlerExit(1, 200, 0)
        it.readEnter()
    }

    @Test fun freezesBeforeEofAndCommitsAfterTheReconnectIsStable() {
        val recorder = recorder()
        val probe = activeProbe()
        now += 5_000_000_000L
        recorder.onTrigger(ForensicTrigger(TriggerKind.CONTROL_PROGRESS_STALL, now, probe.serial, "read wait"))
        recorder.tick()
        assertTrue(recorder.hasOpenIncident)
        val temp = store.incidents.listFiles()!!.single { it.name.startsWith(".tmp-incident-") }
        assertTrue("early stages frozen", File(temp, "early/control-stages.csv").readText().contains("HANDLER_EXIT"))
        assertArrayEquals("own logcat kept raw, TRACE included", rawLogcat, File(temp, "early/logcat-own.txt").readBytes())
        assertArrayEquals("legacy log copied raw", legacy.readBytes(), File(temp, "early/logs/diplay.log").readBytes())

        ForensicsHub.closeControl(probe, CloseReason.LOCAL_CLOSE)
        recorder.onSessionEnded(probe, "VIDEO", "PEER_EOF")
        now += 1_000_000_000L
        recorder.tick()
        val reconnect = activeProbe()
        now += 61_000_000_000L
        recorder.tick()
        assertFalse(recorder.hasOpenIncident)
        val committed = store.incidents.listFiles()!!.single { OwnedNames.incident.matches(it.name) }
        val manifest = JSONObject(File(committed, "manifest.json").readText())
        assertEquals("CONTROL_PROGRESS_STALL", manifest.getString("firstTrigger"))
        assertEquals(2, manifest.getJSONArray("triggers").length())
        assertEquals("post_window_complete", manifest.getString("closeReason"))
        assertEquals("3", File(committed, "PRIORITY").readText().trim())
        assertTrue(File(committed, "final/control-stages.csv").readText().contains("CLOSE"))
        assertTrue(File(committed, "final/probes.txt").readText().contains("session=${reconnect.serial}"))
        assertTrue(File(committed, "early/capabilities.json").isFile)
        assertTrue(manifest.getJSONArray("problems").toString().contains("no_privileged_backend"))
    }

    @Test fun cooldownSuppressesRepeatsButSessionEndAlwaysRecords() {
        val recorder = recorder(RecorderSettings(maxIncidentNs = 1_000_000_000L))
        val probe = activeProbe()
        recorder.onTrigger(ForensicTrigger(TriggerKind.MEDIA_GAP, now, -1, "gap"))
        recorder.tick()
        now += 2_000_000_000L
        recorder.tick()
        assertEquals(1, recorder.committedCount)
        recorder.onTrigger(ForensicTrigger(TriggerKind.MEDIA_GAP, now, -1, "gap again"))
        recorder.tick()
        assertFalse("same kind within cooldown", recorder.hasOpenIncident)
        recorder.onSessionEnded(probe, "CONTROL", "PEER_EOF")
        recorder.tick()
        assertTrue(recorder.hasOpenIncident)
    }

    @Test fun dailyCapIsCountedFromCommittedBundlesAcrossRestarts() {
        val recorder = recorder(RecorderSettings(maxIncidentsPerDay = 2, maxIncidentNs = 1L, cooldownNs = 0L))
        activeProbe()
        repeat(3) {
            recorder.onSessionEnded(null, "CONTROL", "PEER_EOF")
            recorder.tick()
            now += 10L
            recorder.tick()
        }
        assertEquals(2, recorder.committedCount)
        assertEquals(1, recorder.skippedCount)
        assertTrue(emergency.records().any { it.contains("SKIPPED_DAILY_CAP") })
        ForensicsHub.uninstall(installation!!)
        val restarted = recorder(RecorderSettings(maxIncidentsPerDay = 2, maxIncidentNs = 1L, cooldownNs = 0L))
        restarted.onSessionEnded(null, "CONTROL", "PEER_EOF")
        restarted.tick()
        assertFalse("cap survives restart", restarted.hasOpenIncident)
    }

    @Test fun processDeathDuringAnIncidentLeavesARecoverableEarlyFreeze() {
        val recorder = recorder()
        activeProbe()
        recorder.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, now, 1, "stall"))
        recorder.tick()
        assertTrue(recorder.hasOpenIncident)
        // Process dies here: no close/commit. Next process start recovers it.
        val nextProcess = newStore()
        val notes = nextProcess.recoverAfterRestart()
        val recovered = nextProcess.incidents.listFiles()!!.single { OwnedNames.incomplete.matches(it.name) }
        assertTrue(notes.single().startsWith("recovered:"))
        assertTrue(File(recovered, "early/control-stages.csv").isFile)
        assertFalse("recovery is rename-only", File(recovered, "RECOVERED_INCOMPLETE").exists())
    }

    @Test fun lowSpaceSkipsTheBundleAndRecordsWhy() {
        val recorder = recorder(RecorderSettings(maxIncidentNs = 1L, cooldownNs = 0L))
        // Full-size bundle does not fit above the 512 MiB floor, the 1 MiB minimal one does. The black
        // box's reserved-but-unwritten segments (~24 KiB) also count against free space, hence +64 KiB.
        available = 513 * mib + 64 * 1024
        recorder.onTrigger(ForensicTrigger(TriggerKind.WRITE_STALL, now, 1, "write"))
        recorder.tick()
        assertTrue(recorder.hasOpenIncident)
        now += 10
        recorder.tick()
        val reduced = store.incidents.listFiles()!!.single { OwnedNames.incident.matches(it.name) }
        assertTrue(JSONObject(File(reduced, "manifest.json").readText()).getJSONArray("annotations").toString().contains("reduced_budget"))
        assertTrue(FileSafety.sizeOf(reduced, blockBytes = store.blockBytes) <= mib)
        // Neither fits: nothing is written except the emergency record.
        available = 512 * mib + 512 * 1024
        recorder.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, now, 1, "handler"))
        recorder.tick()
        assertFalse(recorder.hasOpenIncident)
        assertEquals(1, recorder.skippedCount)
        assertTrue(emergency.records().any { it.contains("SKIPPED_NO_SPACE") && it.contains("LOW_SPACE") })
    }

    @Test fun overflowingTheSignalQueueDropsWithoutBlocking() {
        val recorder = recorder(RecorderSettings(queueCapacity = 4))
        repeat(10) { recorder.onConnectionEvent("event $it") }
        assertEquals(6L, recorder.droppedSignals)
        recorder.processPending()
        repeat(4) { recorder.onConnectionEvent("again $it") }
        assertEquals(6L, recorder.droppedSignals)
    }

    @Test fun helperOutputStaysInsideTheBundleReservation() {
        var given = -1L
        val helper = object : PrivilegedEvidence {
            override fun status() = "OK"
            override fun snapshot(outputDirectory: File, pid: Int, tids: List<Int>, maxBytes: Long, deadlineMillis: Long): String {
                given = maxBytes
                File(outputDirectory, "dmesg.txt").writeBytes(ByteArray(maxBytes.toInt()))
                return "OK"
            }
        }
        val recorder = recorder(RecorderSettings(incidentBudgetBytes = 2 * mib, maxIncidentNs = 1L), helper)
        activeProbe()
        recorder.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, now, 1, "stall"))
        recorder.tick()
        now += 10
        recorder.tick()
        val committed = store.incidents.listFiles()!!.single { OwnedNames.incident.matches(it.name) }
        assertTrue(given in 1..HELPER_MAX_BYTES)
        assertTrue(FileSafety.sizeOf(committed, blockBytes = store.blockBytes) <= 2 * mib + store.blockBytes)
        assertNotNull(File(committed, "early/helper/dmesg.txt").takeIf { it.isFile })
    }
}
