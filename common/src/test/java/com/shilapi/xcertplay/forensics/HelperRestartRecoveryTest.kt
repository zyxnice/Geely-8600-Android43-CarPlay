package com.shilapi.xcertplay.forensics

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * HELPER-REVIEW-R2 P2-3: an unconfirmed helper writer survives an APP-PROCESS restart (static flight state
 * and the recorder's memory are lost). The new process must keep the output withheld and fully reserved
 * from the persisted claim until real evidence says the writer is gone; it must never use its own fresh
 * "no call in flight" state as that evidence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class HelperRestartRecoveryTest {
    @get:Rule val temporary = TemporaryFolder()
    private var now = 10_000_000_000L
    private var elapsed = 50_000L
    private var boot = "11111111-2222-3333-4444-555555555555"
    private val aliveTokens = HashSet<String>()

    private inner class Helper(private val idle: Boolean, private val proc: Boolean?) : PrivilegedEvidence {
        override fun status() = "OK"
        override fun snapshot(outputDirectory: File, pid: Int, tids: List<Int>, maxBytes: Long, deadlineMillis: Long): String {
            File(outputDirectory, "thread-1.txt").writeText("partial")
            aliveTokens += outputDirectory.name
            return "TIMEOUT:writer_unconfirmed"
        }
        override fun writerIdle() = idle // a fresh process always says "nothing in flight"
        override fun writerAlive(token: String): Boolean? = if (proc == null) null else token in aliveTokens
    }

    private fun newStore(files: File) =
        ForensicsStore(File(files, "forensics"), ForensicsBudget.of(64L shl 20), FreeSpace { 64L shl 30 }).also { it.initialize() }

    private fun recorder(store: ForensicsStore, helper: PrivilegedEvidence): IncidentRecorder {
        val emergency = EmergencyLog(store).also { it.initialize() }
        return IncidentRecorder(
            store = store, emergency = emergency, blackBox = BlackBox(store, 8 * 1024).also { it.start() },
            installationProvider = { null },
            sampler = ControlTcpSampler(ProcNetReader(temporary.newFolder()), TcpInfoProbe(descriptor = { null })),
            monotonic = { now }, wall = { 1_796_400_000_000L + now / 1_000_000 },
            logcat = CommandRunner { _, _ -> CommandResult("OK", ByteArray(0).inputStream()) },
            privileged = helper, bootId = { boot }, elapsed = { elapsed },
        )
    }

    /** Process A: one incident whose helper output is withheld; then A dies without cleanup. */
    private fun crashAfterWithholding(files: File): String {
        val store = newStore(files)
        val a = recorder(store, Helper(idle = false, proc = true))
        a.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, now, 1, "x"))
        a.tick()
        assertEquals(1, a.withheldCount)
        val token = store.helperOut.list()!!.single { OwnedNames.helperOutput.matches(it) }
        assertTrue(File(store.helperOut, "$token.claim").readText().contains("boot=$boot"))
        return token
    }

    @Test fun aRestartedProcessKeepsAndReservesALiveLeftoverWriterUntilItIsGone() {
        val files = temporary.newFolder("files")
        val token = crashAfterWithholding(files)
        val store = newStore(files) // process B: fresh store, fresh flight state
        val before = store.chargedBytes()
        val b = recorder(store, Helper(idle = true, proc = true))
        b.adoptLeftoverHelperOutputs()
        assertTrue("kept although B's own flight is idle", File(store.helperOut, token).isDirectory)
        assertEquals(1, b.withheldCount)
        assertTrue("its full claimed maximum is reserved again", store.chargedBytes() - before >= HELPER_MAX_BYTES / 2)
        now += 1_000_000_000; b.tick()
        assertTrue(File(store.helperOut, token).isDirectory)
        aliveTokens.clear() // the old root helper exits
        now += 1_000_000_000; b.tick()
        assertFalse(File(store.helperOut, token).exists())
        assertFalse(File(store.helperOut, "$token.claim").exists())
        assertEquals(0, b.withheldCount)
    }

    @Test fun unknownLivenessWaitsForTheClaimedDeadlineInTheHelpersOwnClockAndABootChangeReleasesAtOnce() {
        val files = temporary.newFolder("files")
        val token = crashAfterWithholding(files)
        val store = newStore(files)
        val b = recorder(store, Helper(idle = true, proc = null))
        b.adoptLeftoverHelperOutputs()
        assertTrue(File(store.helperOut, token).isDirectory)
        now += 3_600_000_000_000L; b.tick() // a wall/monotonic jump of the app does not count
        assertTrue("same boot, deadline not reached in elapsed realtime", File(store.helperOut, token).isDirectory)
        elapsed += 13_000; b.tick()
        assertFalse("helper's own hard deadline passed", File(store.helperOut, token).exists())

        val token2 = crashAfterWithholding(temporary.newFolder("files2"))
        val store2 = newStore(File(temporary.root, "files2"))
        boot = "99999999-2222-3333-4444-555555555555" // reboot: every earlier writer is dead
        recorder(store2, Helper(idle = true, proc = null)).adoptLeftoverHelperOutputs()
        assertFalse(File(store2.helperOut, token2).exists())
    }

    @Test fun anUnreservableLeftoverStopsExpansionInsteadOfBeingDeletedEarly() {
        val files = temporary.newFolder("files")
        val token = crashAfterWithholding(files)
        val tiny = ForensicsStore(File(files, "forensics"), ForensicsBudget.of(8L shl 20), FreeSpace { ForensicsBudget.MIN_FREE_RESERVE_BYTES + 4096 })
            .also { it.initialize() }
        val b = recorder(tiny, Helper(idle = true, proc = true))
        b.adoptLeftoverHelperOutputs()
        assertTrue(File(tiny.helperOut, token).isDirectory)
        b.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, now, 1, "y"))
        b.tick()
        assertEquals("no new incident while a live writer's promise is unreserved", 1, b.skippedCount)
        assertFalse(b.hasOpenIncident)
    }
}
