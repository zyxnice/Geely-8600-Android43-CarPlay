package com.shilapi.xcertplay.forensics

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** S7 app side: segment window export (stable against the writer) and the confirmed capture lifecycle. */
class PacketCaptureTest {
    @get:Rule val folder = TemporaryFolder()

    // ---- pcap writer mirroring forensics_capture.c (LE, LINUX_SLL, snap 208, numbered segments) ---------
    private fun globalHeader(): ByteArray = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0xa1b2c3d4.toInt()).putShort(2).putShort(4).putInt(0).putInt(0).putInt(16 + 192).putInt(113).array()

    private fun record(seconds: Long, keep: Int = 40, wire: Int = 1440, marker: Byte = 0x11): ByteArray {
        val buffer = ByteBuffer.allocate(16 + 16 + keep).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(seconds.toInt()).putInt(0).putInt(16 + keep).putInt(16 + wire)
        buffer.put(ByteArray(16 + keep) { marker })
        return buffer.array()
    }

    private fun segment(directory: File, sequence: Long, seconds: LongRange, tail: ByteArray = ByteArray(0), marker: Byte = 0x11): File {
        directory.mkdirs()
        val file = File(directory, "seg-%010d.pcap".format(sequence))
        file.outputStream().use { out ->
            out.write(globalHeader())
            seconds.forEach { out.write(record(it, marker = marker)) }
            out.write(tail)
        }
        return file
    }

    /** Parses an exported pcap; returns record seconds, failing on any malformed boundary. */
    private fun records(bytes: ByteArray): List<Long> {
        assertTrue(bytes.size >= 24)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0xa1b2c3d4.toInt(), buffer.getInt(0))
        assertEquals(113, buffer.getInt(20))
        val seconds = ArrayList<Long>()
        var offset = 24
        while (offset < bytes.size) {
            assertTrue("record header at $offset", offset + 16 <= bytes.size)
            val included = buffer.getInt(offset + 8)
            assertTrue(included in 16..208)
            seconds += buffer.getInt(offset).toLong()
            offset += 16 + included
            assertTrue("record body at $offset", offset <= bytes.size)
        }
        return seconds
    }

    private fun export(plan: PcapWindow.Plan): ByteArray = plan.open().use { input ->
        val out = ByteArrayOutputStream(); input.copyTo(out); out.toByteArray()
    }

    private fun plan(directory: File, fromSeconds: Long, maxBytes: Long = 1L shl 20) =
        PcapWindow.plan(PcapWindow.pin(directory), fromSeconds * 1_000_000, maxBytes)

    @Test fun windowSelectsRecordsFromTheStartTimeAcrossSegmentsInSequenceOrder() {
        val directory = folder.newFolder("run")
        segment(directory, 7, 1900L..1999L)
        segment(directory, 8, 2000L..2049L)
        val plan = plan(directory, 1980)
        assertEquals("OK", plan.status)
        assertEquals((1980L..2049L).toList(), records(export(plan)))
        assertEquals(70L, plan.records)
        assertEquals(2049L * 1_000_000, plan.lastMicros)
        plan.close()
    }

    @Test fun overBudgetDropsTheOldestRecordsAndSaysWhereItReallyStarts() {
        val directory = folder.newFolder("run")
        segment(directory, 0, 1000L..1099L)
        segment(directory, 1, 1100L..1199L)
        val perRecord = 16 + 16 + 40
        val plan = plan(directory, 0, 24L + 130 * perRecord + 10)
        assertEquals((1070L..1199L).toList(), records(export(plan)))
        assertTrue(plan.status, plan.status.startsWith("TRUNCATED_OLDEST:requested_from_ms=0,actual_from_ms=1070000"))
    }

    @Test fun aTornTailBeingWrittenIsNotExported() {
        val directory = folder.newFolder("run")
        val torn = record(3000).copyOf(20)
        val file = segment(directory, 0, 2990L..2999L, tail = torn)
        val plan = plan(directory, 0)
        assertEquals((2990L..2999L).toList(), records(export(plan)))
        assertEquals(file.length() - torn.size, plan.bytes)
    }

    @Test fun invalidSegmentsAndCorruptRecordsAreReportedNotGuessed() {
        val directory = folder.newFolder("run")
        File(directory, "seg-0000000000.pcap").writeBytes(ByteArray(64) { 7 })
        segment(directory, 1, 10L..14L, tail = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(15).putInt(0).putInt(5000).putInt(5000).array())
        val plan = plan(directory, 0)
        assertEquals((10L..14L).toList(), records(export(plan)))
        assertTrue(plan.status, plan.status.contains("seg-0000000000.pcap:invalid_header"))
        assertTrue(plan.status, plan.status.contains("seg-0000000001.pcap:invalid_record_at_"))
    }

    /**
     * INDEPENDENT-CAPTURE-REVIEW P1-2 regression: between plan and copy the writer rotates (new segment) and
     * retention unlinks the planned oldest segment, and the current segment keeps growing. The export must be
     * exactly the planned records. (The old A/B design truncated and refilled the SAME path: the review's
     * proof copied a 2 s new round for a 1 s plan with status OK.)
     */
    @Test fun rotationAndAppendAfterPlanningCannotChangeTheExport() {
        val directory = folder.newFolder("run")
        segment(directory, 3, 100L..149L)
        val current = segment(directory, 4, 150L..159L)
        val plan = plan(directory, 120)
        // writer activity after planning (portable part):
        segment(directory, 5, 500L..520L, marker = 0x22)                // next segment created
        current.appendBytes(record(160) + record(161))                  // current segment grows
        val exported = export(plan)
        assertEquals((120L..159L).toList(), records(exported))
        assertEquals(plan.bytes, exported.size.toLong())
        plan.close()
    }

    /**
     * Retention UNLINKS a planned segment while the export holds it open (POSIX, as on Android). A Windows host
     * refuses to delete a file with an open handle, so this runs on POSIX hosts (Mac/Linux) and is skipped there.
     */
    @Test fun retentionUnlinkAfterPlanningCannotChangeTheExport() {
        org.junit.Assume.assumeTrue("needs POSIX unlink-while-open semantics (as on Android)",
            java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"))
        val directory = folder.newFolder("run-unlink")
        val oldest = segment(directory, 3, 100L..149L)
        val current = segment(directory, 4, 150L..159L)
        val plan = plan(directory, 120)
        assertTrue(oldest.delete())                                    // retention unlink
        segment(directory, 5, 500L..520L, marker = 0x22)
        current.appendBytes(record(160) + record(161))
        assertFalse(File(directory, "seg-%010d.pcap".format(3)).exists())
        val exported = export(plan)
        assertEquals((120L..159L).toList(), records(exported))
        assertEquals(plan.bytes, exported.size.toLong())
        plan.close()
    }

    /** Defense in depth: an in-place truncation (which the writer never does) fails the copy, it never mixes. */
    @Test fun anInPlaceTruncationFailsTheCopyInsteadOfMixingData() {
        val directory = folder.newFolder("run")
        val file = segment(directory, 0, 1L..50L)
        val plan = plan(directory, 0)
        RandomAccessFile(file, "rw").use { it.setLength(24) }
        val failure = runCatching { export(plan) }.exceptionOrNull()
        assertTrue("$failure", failure is java.io.EOFException)
    }

    @Test fun gapsAreExplicitRetentionMissingSegmentsAndLateStart() {
        val retained = folder.newFolder("retained")
        segment(retained, 9, 300L..310L)
        segment(retained, 11, 320L..330L)
        val plan = plan(retained, 100)
        assertTrue(plan.status, plan.status.contains("GAP:missing_segments=10-10"))
        assertTrue(plan.status, plan.status.contains("GAP:retained_from_ms=300000,requested_from_ms=100000,retention_removed_older_segments"))
        val late = folder.newFolder("late")
        segment(late, 0, 300L..310L)
        assertTrue(plan(late, 100).status.contains("capture_run_started_later"))
        assertFalse(plan(late, 300).status.contains("GAP"))
    }

    /** S8 span: default retention covers pre-window + max incident at a busy control rate; shortfall is a GAP. */
    @Test fun defaultRetentionCoversTheWholeIncidentSpanAndAShortRetentionIsReportedAsAGap() {
        val recordBytes = 16 + 16 + 40 // header-only control TCP record
        val busyControlPps = 50
        val retainedSeconds = GeelyPacketCapture.defaultSegments(256L shl 20) * GeelyPacketCapture.DEFAULT_SEGMENT_BYTES /
            (busyControlPps * recordBytes)
        assertTrue("retained $retainedSeconds s >= 120 s pre-window + 300 s incident", retainedSeconds >= 420)

        // Scaled-down retention (segments of ~1000 records, last 2 kept) at 50 pps: the window start was dropped.
        val directory = folder.newFolder("short")
        for (sequence in 0L..5L) segment(directory, sequence, (sequence * 20)..(sequence * 20 + 19))
        File(directory, "seg-0000000000.pcap").delete(); File(directory, "seg-0000000001.pcap").delete()
        File(directory, "seg-0000000002.pcap").delete(); File(directory, "seg-0000000003.pcap").delete()
        val plan = plan(directory, 60)
        assertTrue(plan.status, plan.status.contains("GAP:retained_from_ms=80000,requested_from_ms=60000,retention_removed_older_segments"))
        assertEquals((80L..119L).toList(), records(export(plan)))
    }

    /**
     * FINAL review item 1: an export pins only what it can need. 13 retained segments, a window that reaches
     * back past all of them: the plan opens at most the pin limit, closes segments outside the ranges, and
     * says the oldest part was not pinned (the old pin() held every segment until close).
     */
    @Test fun anExportPinsABoundedSetOfSegmentsAndClosesTheRest() {
        val directory = folder.newFolder("pins")
        for (sequence in 0L..12L) segment(directory, sequence, (sequence * 10)..(sequence * 10 + 9))
        val segmentSize = File(directory, "seg-0000000000.pcap").length()
        assertEquals("old behaviour: everything pinned", 13, PcapWindow.pin(directory).also { pinned -> pinned.forEach { it.close() } }.size)
        val limit = PcapWindow.pinLimit(2 * segmentSize, segmentSize, 12)
        assertEquals(4, limit)
        val plan = PcapWindow.planFrom(directory, 0, 2 * segmentSize, limit)
        assertTrue("pinned ${plan.pinnedCount} <= $limit", plan.pinnedCount <= limit)
        assertTrue(plan.status, plan.status.contains("TRUNCATED_OLDEST"))
        val exported = records(export(plan))
        assertEquals("newest records, contiguous to the end", 129L, exported.last())
        assertTrue(exported.size.toLong() * (16 + 16 + 40) + 24 <= 2 * segmentSize)
        plan.close()
        assertEquals(0, plan.pinnedCount)
        // a window inside the newest segment opens just that one (plus nothing older)
        val narrow = PcapWindow.planFrom(directory, 125_000_000, 2 * segmentSize, limit)
        assertEquals(1, narrow.pinnedCount)
        assertEquals((125L..129L).toList(), records(export(narrow)))
        narrow.close()
    }

    @Test fun theCaptureReservationCoversLiveSegmentsPlusTheWorstCasePinnedSet() {
        val capture = GeelyPacketCapture(store(), FakeLauncher())
        val segment = GeelyPacketCapture.DEFAULT_SEGMENT_BYTES
        assertEquals(5, capture.pinLimit()) // ceil(12 MiB / 4 MiB) + 2
        // 12 live segments may all be rotated/unlinked while the 5 pinned ones stay allocated
        assertTrue(capture.reservationBytes() >= (12 + 5) * segment)
    }

    // ---- managed capture lifecycle --------------------------------------------------------------------
    private class FakeLease : GeelyPacketCapture.Lease {
        var renewals = 0
        var cancelled = false
        override fun renew() { renewals++ }
        override fun cancel() { cancelled = true }
    }

    private class FakeLauncher(var answer: String = "LAUNCHED") : GeelyPacketCapture.Launcher {
        val leases = ArrayList<FakeLease>()
        val starts = ArrayList<String>()
        val nonces = ArrayList<String>()
        val alive = HashMap<String, Boolean?>()
        private var counter = 0
        override fun newNonce() = "%032x".format(++counter).also { nonces += it }
        override fun lease(nonce: String) = FakeLease().also { leases += it }
        override fun start(lease: GeelyPacketCapture.Lease, interfaceName: String, segmentBytes: Long, maxSegments: Int, controlPort: Int, lifetimeMillis: Long): String {
            starts += "$interfaceName/$segmentBytes/$maxSegments/$controlPort"
            if (answer == "LAUNCHED" || answer.startsWith("LAUNCH_UNCONFIRMED")) alive[nonces.last()] = true
            return answer
        }
        override fun alive(nonce: String): Boolean? = alive[nonce] ?: false
    }

    private fun store(): ForensicsStore {
        val free = object : FreeSpace {
            override fun availableBytes() = 64L shl 30
            override fun blockSize() = 4096L
        }
        return ForensicsStore(File(folder.root, "forensics"), ForensicsBudget.of(256L shl 20), free).also { it.initialize() }
    }

    private fun status(store: ForensicsStore, nonce: String, text: String) =
        File(store.capture, "capture-$nonce/status.txt").writeText("$text nonce=$nonce pid=4242\n")

    private var now = 0L
    private var port = 7000

    private fun capture(store: ForensicsStore, launcher: FakeLauncher, names: () -> List<String> = { listOf("wlan0") }) =
        GeelyPacketCapture(store, launcher, segmentBytes = 1L shl 20, maxSegments = 4, retryMillis = 30_000,
            startConfirmMillis = 10_000, stopConfirmMillis = 0, interfaces = names, controlPort = { port }, clock = { now })

    @Test fun interfaceChoiceAndDefaultSizes() {
        assertEquals("ap0", GeelyPacketCapture.choose(listOf("wlan0", "ap0", "rmnet0")))
        assertEquals("wlan0", GeelyPacketCapture.choose(listOf("wlan1", "wlan0")))
        assertNull(GeelyPacketCapture.choose(listOf("eth0", "lo", "wlan0;x", "p2p0")))
        assertEquals(12, GeelyPacketCapture.defaultSegments(256L shl 20))
        assertEquals(2, GeelyPacketCapture.defaultSegments(8L shl 20))
    }

    @Test fun launchedIsNotRunningUntilTheHelperConfirmsWithItsNonce() {
        val store = store()
        val launcher = FakeLauncher()
        val capture = capture(store, launcher)
        capture.start()
        assertTrue(capture.status(), capture.status().startsWith("STARTING"))
        val nonce = launcher.nonces.single()
        File(store.capture, "capture-$nonce/status.txt").writeText("state=RUNNING nonce=${"f".repeat(32)}\n")
        now += 1_000; capture.heartbeat()
        assertTrue(capture.status().startsWith("STARTING"))
        status(store, nonce, "state=RUNNING stage=running errno=0")
        now += 1_000; capture.heartbeat()
        assertTrue(capture.status(), capture.status().startsWith("RUNNING iface=wlan0 port=7000"))
        assertEquals(listOf("wlan0/${1L shl 20}/4/7000"), launcher.starts)
    }

    @Test fun anEarlyHelperFailureKeepsItsStageAndErrnoAndIsReleasedOnlyAfterTheWriterIsGone() {
        val store = store()
        val launcher = FakeLauncher()
        val capture = capture(store, launcher)
        val before = store.chargedBytes()
        capture.start()
        val nonce = launcher.nonces.single()
        status(store, nonce, "state=FAILED stage=bind errno=19")
        now += 1_000; capture.heartbeat()
        assertTrue(capture.status(), capture.status().startsWith("START_FAILED:stage=bind,errno=19"))
        assertTrue(launcher.leases.single().cancelled)
        assertEquals("terminal status but the process still exists: still reserved", 1, capture.reservedRuns)
        launcher.alive[nonce] = false
        now += 1_000; capture.heartbeat()
        assertEquals(0, capture.reservedRuns)
        assertTrue("released: only the (kept) last run's files remain charged", store.chargedBytes() < before + capture.reservationBytes())
    }

    @Test fun noRunningConfirmationWithinTheBoundEndsTheStartAndRetriesWithANewRun() {
        val store = store()
        val launcher = FakeLauncher()
        val capture = capture(store, launcher)
        capture.start()
        val first = launcher.nonces.single()
        now += 10_001; capture.heartbeat()
        assertTrue(capture.status(), capture.status().startsWith("START_UNCONFIRMED"))
        assertEquals(1, capture.reservedRuns)
        launcher.alive[first] = false
        now += 30_000; capture.heartbeat()
        assertEquals(2, launcher.starts.size)
        assertTrue(launcher.nonces[1] != first)
        assertFalse("the old run's directory is removed once a new run exists and its writer is gone",
            File(store.capture, "capture-$first").exists())
    }

    @Test fun launchUnconfirmedHoldsTheReservationWhileAWriterMayExist() {
        val store = store()
        val launcher = FakeLauncher("LAUNCH_UNCONFIRMED:TIMEOUT_bridge_wait")
        val capture = capture(store, launcher)
        capture.start()
        val nonce = launcher.nonces.single()
        assertEquals(1, capture.reservedRuns)
        assertTrue(File(store.capture, "capture-$nonce").isDirectory)
        now += 60_000; capture.heartbeat()
        assertEquals("still alive: kept, and no second run is stacked on top", 1, capture.reservedRuns)
        assertEquals(1, launcher.starts.size)
        assertTrue(capture.status(), capture.status().startsWith("WAITING_FOR_PREVIOUS_WRITER_EXIT"))
        launcher.alive[nonce] = false
        now += 1_000; capture.heartbeat()
        assertFalse("the confirmed-gone run is released and removed", File(store.capture, "capture-$nonce").exists() && capture.reservedRuns > 1)
        assertEquals("the due retry starts exactly one new run", 2, launcher.starts.size)
        assertEquals(1, capture.reservedRuns)
    }

    @Test fun nothingLaunchedReleasesAtOnceAndRemovesTheDirectory() {
        val store = store()
        val launcher = FakeLauncher("FAILED:forensics_library_owner")
        val capture = capture(store, launcher)
        val before = store.chargedBytes()
        capture.start()
        assertEquals("START_FAILED:FAILED:forensics_library_owner", capture.status().substringBefore(" unconfirmed"))
        assertEquals(before, store.chargedBytes())
        assertTrue(store.capture.listFiles()!!.isEmpty())
    }

    @Test fun runningHelperExitAndPortRetargetEndTheRunWithAReason() {
        val store = store()
        val launcher = FakeLauncher()
        val capture = capture(store, launcher)
        capture.start()
        val first = launcher.nonces.single()
        status(store, first, "state=RUNNING")
        now += 1_000; capture.heartbeat()
        repeat(3) { now += 1_000; capture.heartbeat() }
        assertTrue(launcher.leases[0].renewals >= 4)
        port = 7001
        now += 5_000; capture.heartbeat()
        assertTrue(launcher.leases[0].cancelled)
        launcher.alive[first] = false
        now += 1_000; capture.heartbeat()
        assertEquals("retarget restarts at once on the new port", "wlan0/${1L shl 20}/4/7001", launcher.starts.last())
        val second = launcher.nonces.last()
        status(store, second, "state=RUNNING")
        now += 1_000; capture.heartbeat()
        status(store, second, "state=EXITED stage=lifetime")
        now += 5_000; capture.heartbeat()
        assertTrue(capture.status(), capture.status().startsWith("HELPER_EXITED:lifetime"))
    }

    @Test fun stopCancelsAndAnUnconfirmedWriterStaysReservedLeftoversAreAdoptedNotDeleted() {
        val store = store()
        val launcher = FakeLauncher()
        val capture = capture(store, launcher)
        capture.start()
        val nonce = launcher.nonces.single()
        capture.stop()
        assertTrue(launcher.leases.single().cancelled)
        assertEquals("writer still alive after the bounded wait: reservation kept", 1, capture.reservedRuns)

        // Next generation: the leftover directory is adopted (reserved) while its writer lives, removed after.
        val next = capture(store, launcher)
        launcher.answer = "FAILED:test"
        next.start()
        assertTrue(File(store.capture, "capture-$nonce").isDirectory)
        assertEquals(1, next.reservedRuns)
        launcher.alive[nonce] = false
        now += 1_000; next.heartbeat()
        assertEquals(0, next.reservedRuns)
        assertFalse(File(store.capture, "capture-$nonce").exists())
    }

    @Test fun anOpenExportKeepsTheEndedRunsReservationAndDirectoryUntilItIsClosed() {
        val store = store()
        val launcher = FakeLauncher()
        val capture = capture(store, launcher)
        capture.start()
        val first = launcher.nonces.single()
        val directory = File(store.capture, "capture-$first")
        segment(directory, 0, 100L..110L)
        status(store, first, "state=RUNNING")
        now += 1_000; capture.heartbeat()
        val extracts = capture.freezeWindow(100_000_000L, 1L shl 20)!!
        // the writer exits and is confirmed gone while the export still holds descriptors
        status(store, first, "state=EXITED stage=lease_expired")
        launcher.alive[first] = false
        now += 5_000; capture.heartbeat()
        now += 1_000; capture.heartbeat()
        assertEquals("reservation kept while pinned", 1, capture.reservedRuns)
        now += 30_000; capture.heartbeat() // a new run starts; the old directory must survive the open export
        assertEquals(2, launcher.starts.size)
        assertTrue(directory.isDirectory)
        assertEquals((100L..110L).toList(), records(extracts[0].open().use { it.readBytes() }))
        extracts.forEach { it.close() }
        assertFalse("deleted once the export closed", directory.exists())
        now += 1_000; capture.heartbeat()
        assertEquals("only the new run is reserved now", 1, capture.reservedRuns)
    }

    // ---- R2: leftover runs are sized from their OWN durable claim, never from this process's config ----
    private fun leftover(store: ForensicsStore, nonce: String, claim: String?, actualBytes: Int = 4096): File {
        val directory = File(store.capture, "capture-$nonce").apply { mkdirs() }
        File(directory, "seg-0000000000.pcap").writeBytes(ByteArray(actualBytes))
        if (claim != null) File(store.capture, "capture-$nonce.claim").writeText(claim)
        return directory
    }

    @Test fun anOldHighRunIsRestoredAtItsClaimedMaximumNotTheNewSmallerDefault() {
        val store = store() // 256 MiB now -> 12 segments by default
        val mib = 1024L * 1024
        val claimed = 64 * 4 * mib + (64 + 3) * 4096 + 4096 // the run was started under a 3 GB config: 64 x 4 MiB
        leftover(store, "a".repeat(32), "boot=UNKNOWN\nsegment_bytes=${4 * mib}\nmax_segments=64\nwriter_max_bytes=$claimed\n")
        val restored = GeelyPacketCapture.restoreLeftovers(store) { null }
        assertEquals(1, restored.adopted.size)
        assertTrue("debt ${restored.adopted[0].debt.reservedBytes} >= claimed $claimed", restored.adopted[0].debt.reservedBytes >= claimed)
        assertTrue(store.chargedBytes() >= claimed)
    }

    @Test fun aMissingOrCorruptClaimUsesTheProtocolMaximumAndKeepsTheEvidence() {
        val store = store()
        val missing = leftover(store, "b".repeat(32), null)
        val corrupt = leftover(store, "c".repeat(32), "segment_bytes=oops\n")
        val restored = GeelyPacketCapture.restoreLeftovers(store) { null }
        assertEquals(2, restored.adopted.size)
        restored.adopted.forEach { assertTrue(it.debt.reservedBytes >= GeelyPacketCapture.CAPTURE_PROTOCOL_MAX_LIVE_BYTES) }
        assertTrue(missing.isDirectory && corrupt.isDirectory)
        assertTrue("nothing new can be granted past the debts", store.reserve(1L shl 20, listOf(File(store.incidents, ".tmp-incident-1796400000000-1")), "x").reservation == null)
    }

    @Test fun actualBytesAboveTheClaimAreCountedInFull() {
        val store = store()
        val directory = leftover(store, "d".repeat(32), "boot=UNKNOWN\nsegment_bytes=65536\nmax_segments=2\nwriter_max_bytes=200000\n", actualBytes = 3 * 1024 * 1024)
        val restored = GeelyPacketCapture.restoreLeftovers(store) { true }
        // the debt excludes BOTH the directory and its sibling claim from the scan, so both are in "actual"
        val actual = FileSafety.sizeOf(directory, blockBytes = store.blockBytes) +
            FileSafety.sizeOf(GeelyPacketCapture.claimFileFor(directory), blockBytes = store.blockBytes)
        assertTrue("debt ${restored.adopted.single().debt.reservedBytes} >= actual $actual", restored.adopted.single().debt.reservedBytes >= actual)
    }

    @Test fun eachRunWritesItsDurableClaimBeforeTheWriterIsLaunched() {
        val store = store()
        val seen = ArrayList<String>()
        val launcher = object : GeelyPacketCapture.Launcher by FakeLauncher() {
            override fun start(lease: GeelyPacketCapture.Lease, interfaceName: String, segmentBytes: Long, maxSegments: Int, controlPort: Int, lifetimeMillis: Long): String {
                seen += store.capture.listFiles()!!.filter { it.name.endsWith(".claim") }.map { it.readText() }
                return "LAUNCHED"
            }
        }
        GeelyPacketCapture(store, launcher, segmentBytes = 1L shl 20, maxSegments = 4, interfaces = { listOf("wlan0") }, clock = { now }).start()
        val claim = seen.single()
        assertTrue(claim, claim.contains("segment_bytes=${1L shl 20}") && claim.contains("max_segments=4") && claim.contains("writer_max_bytes="))
    }

    @Test fun freezeWindowReadsTheLiveRunAndClosesPinnedSegments() {
        val store = store()
        val launcher = FakeLauncher()
        val capture = capture(store, launcher)
        capture.start()
        val directory = File(store.capture, "capture-${launcher.nonces.single()}")
        segment(directory, 0, 100L..110L)
        status(store, launcher.nonces.single(), "state=RUNNING")
        val extracts = capture.freezeWindow(105_000_000L, 1L shl 20)!!
        assertEquals(listOf("capture-window.pcap", "capture-helper-status.txt"), extracts.map { it.name })
        assertEquals((105L..110L).toList(), records(extracts[0].open().use { it.readBytes() }))
        assertEquals(110_000_000L, extracts[0].lastMicros)
        extracts.forEach { it.close() }
    }
}
