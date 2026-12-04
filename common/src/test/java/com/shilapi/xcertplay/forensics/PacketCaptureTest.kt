package com.shilapi.xcertplay.forensics

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** S7 app side: pcap window extraction and the managed capture lifecycle (host, no root/socket). */
class PacketCaptureTest {
    @get:Rule val folder = TemporaryFolder()

    // ---- pcap writer mirroring forensics_capture.c (LE, LINUX_SLL, snap 208) -------------------
    private fun globalHeader(): ByteArray = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0xa1b2c3d4.toInt()).putShort(2).putShort(4).putInt(0).putInt(0).putInt(16 + 192).putInt(113).array()

    private fun record(seconds: Long, keep: Int = 40, wire: Int = 1440, marker: Int = 0): ByteArray {
        val buffer = ByteBuffer.allocate(16 + 16 + keep).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(seconds.toInt()).putInt(marker).putInt(16 + keep).putInt(16 + wire)
        buffer.put(ByteArray(16 + keep) { 0x11 })
        return buffer.array()
    }

    private fun segment(name: String, seconds: LongRange, tail: ByteArray = ByteArray(0)): File {
        val file = File(folder.root, name)
        file.outputStream().use { out ->
            out.write(globalHeader())
            seconds.forEach { out.write(record(it)) }
            out.write(tail)
        }
        return file
    }

    /** Parses an extracted pcap; returns record seconds, fails on any malformed boundary. */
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

    private fun extract(plan: PcapWindow.Plan): ByteArray = plan.open().use { input ->
        val out = ByteArrayOutputStream(); input.copyTo(out); out.toByteArray()
    }

    @Test fun windowSelectsRecordsFromTheStartTimeAcrossBothSegmentsInTimeOrder() {
        val newer = segment("ring-A.pcap", 2000L..2049L)
        val older = segment("ring-B.pcap", 1900L..1999L)
        val plan = PcapWindow.plan(listOf(newer, older), fromWallMs = 1980_000L, maxBytes = 1L shl 20)
        assertEquals("OK", plan.status)
        val seconds = records(extract(plan))
        assertEquals((1980L..2049L).toList(), seconds)
        assertEquals(70L, plan.records)
        assertEquals(plan.bytes, extract(plan).size.toLong())
    }

    @Test fun overBudgetDropsTheOldestRecordsAndSaysWhereItReallyStarts() {
        val older = segment("ring-B.pcap", 1000L..1099L)
        val newer = segment("ring-A.pcap", 1100L..1199L)
        val perRecord = 16 + 16 + 40
        val plan = PcapWindow.plan(listOf(older, newer), fromWallMs = 0, maxBytes = 24L + 130 * perRecord + 10)
        val seconds = records(extract(plan))
        assertEquals("newest 130 records kept whole", (1070L..1199L).toList(), seconds)
        assertTrue(plan.status, plan.status.startsWith("TRUNCATED_OLDEST:requested_from_ms=0,actual_from_ms=1070000"))
        assertTrue(extract(plan).size <= 24 + 130 * perRecord + 10)
    }

    @Test fun aTornTailBeingWrittenIsNotExported() {
        val torn = record(3000).copyOf(20) // header + 4 of 56 bytes
        val file = segment("ring-A.pcap", 2990L..2999L, tail = torn)
        val plan = PcapWindow.plan(listOf(file), 0, 1L shl 20)
        assertEquals((2990L..2999L).toList(), records(extract(plan)))
        assertEquals(file.length() - torn.size, plan.bytes)
    }

    @Test fun invalidSegmentsAndCorruptRecordsAreReportedNotGuessed() {
        val bogus = File(folder.root, "ring-B.pcap").apply { writeBytes(ByteArray(64) { 7 }) }
        val corrupt = segment("ring-A.pcap", 10L..14L, tail = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(15).putInt(0).putInt(5000).putInt(5000).array())
        val plan = PcapWindow.plan(listOf(bogus, corrupt), 0, 1L shl 20)
        assertEquals((10L..14L).toList(), records(extract(plan)))
        assertTrue(plan.status, plan.status.contains("ring-B.pcap:invalid_header"))
        assertTrue(plan.status, plan.status.contains("ring-A.pcap:invalid_record_at_"))
        assertEquals("EMPTY;ring-B.pcap:invalid_header", PcapWindow.plan(listOf(bogus), 0, 1L shl 20).status)
    }

    @Test fun aSegmentRewrittenAfterPlanningFailsTheCopyInsteadOfMixingData() {
        val file = segment("ring-A.pcap", 1L..50L)
        val plan = PcapWindow.plan(listOf(file), 0, 1L shl 20)
        RandomAccessFile(file, "rw").use { it.setLength(24) } // helper rotated into this segment
        val failure = runCatching { extract(plan) }.exceptionOrNull()
        assertTrue("$failure", failure is java.io.EOFException)
    }

    // ---- managed capture lifecycle --------------------------------------------------------------
    private class FakeLease : GeelyPacketCapture.Lease {
        var renewals = 0
        var cancelled = false
        override fun renew() { renewals++ }
        override fun cancel() { cancelled = true }
    }

    private inner class FakeLauncher(var answer: String = "LAUNCHED") : GeelyPacketCapture.Launcher {
        val leases = ArrayList<FakeLease>()
        val starts = ArrayList<String>()
        private var counter = 0
        override fun newNonce() = "%032x".format(++counter)
        override fun lease(nonce: String) = FakeLease().also { leases += it }
        override fun start(lease: GeelyPacketCapture.Lease, interfaceName: String, segmentBytes: Long, lifetimeMillis: Long): String {
            starts += "$interfaceName/$segmentBytes"
            return answer
        }
    }

    private fun store(): ForensicsStore {
        val free = object : FreeSpace {
            override fun availableBytes() = 64L shl 30
            override fun blockSize() = 4096L
        }
        return ForensicsStore(File(folder.root, "forensics"), ForensicsBudget.of(256L shl 20), free)
            .also { it.initialize() }
    }

    @Test fun interfaceChoiceIsFixedAndPrefersTheAccessPoint() {
        assertEquals("ap0", GeelyPacketCapture.choose(listOf("wlan0", "ap0", "rmnet0")))
        assertEquals("wlan0", GeelyPacketCapture.choose(listOf("wlan1", "wlan0")))
        assertNull(GeelyPacketCapture.choose(listOf("eth0", "lo", "wlan0;x", "p2p0")))
        assertEquals(24L shl 20, GeelyPacketCapture.defaultSegmentBytes(256L shl 20))
        assertEquals(1L shl 20, GeelyPacketCapture.defaultSegmentBytes(8L shl 20))
    }

    @Test fun noInterfaceIsUnavailableAndRetriedOnlyAfterTheRetryPeriod() {
        var now = 1_000L
        var names = emptyList<String>()
        val launcher = FakeLauncher()
        val capture = GeelyPacketCapture(store(), launcher, segmentBytes = 1L shl 20, retryMillis = 30_000, interfaces = { names }, clock = { now })
        capture.start()
        assertTrue(capture.status(), capture.status().startsWith("UNAVAILABLE:no_hotspot_interface"))
        names = listOf("wlan0")
        now += 10_000
        capture.heartbeat()
        assertTrue("not before the retry period", launcher.starts.isEmpty())
        now += 20_000
        capture.heartbeat()
        assertEquals(listOf("wlan0/${1L shl 20}"), launcher.starts)
        assertTrue(capture.status(), capture.status().startsWith("RUNNING iface=wlan0"))
    }

    @Test fun aRefusedStartReleasesItsReservationAndRemovesItsDirectory() {
        val store = store()
        val before = store.chargedBytes()
        val launcher = FakeLauncher("FAILED:forensics_library_owner")
        val capture = GeelyPacketCapture(store, launcher, segmentBytes = 1L shl 20, interfaces = { listOf("wlan0") })
        capture.start()
        assertEquals("START_FAILED:FAILED:forensics_library_owner", capture.status())
        assertTrue(launcher.leases.single().cancelled)
        assertEquals(before, store.chargedBytes())
        assertTrue(store.capture.listFiles()!!.isEmpty())
    }

    @Test fun heartbeatRenewsAndAStoppedHelperIsRestartedWithANewDirectory() {
        var now = 0L
        val store = store()
        val launcher = FakeLauncher()
        val capture = GeelyPacketCapture(store, launcher, segmentBytes = 1L shl 20, retryMillis = 30_000,
            interfaces = { listOf("wlan0") }, clock = { now })
        capture.start()
        val first = store.capture.listFiles()!!.single()
        assertTrue(OwnedNames.capture.matches(first.name))
        val reservedWhileRunning = store.chargedBytes()
        assertTrue(reservedWhileRunning >= 2L shl 20)
        repeat(3) { now += 1_000; capture.heartbeat() }
        assertEquals(3, launcher.leases[0].renewals)

        File(first, "status.txt").writeText("state=STOPPED reason=lease_expired packets=10 rotations=0\n")
        now += 5_000
        capture.heartbeat()
        assertTrue(capture.status(), capture.status().startsWith("HELPER_STOPPED:lease_expired"))
        assertTrue(launcher.leases[0].cancelled)
        assertTrue("the stopped ring stays readable until the next start", first.isDirectory)

        now += 30_000
        capture.heartbeat()
        assertEquals(2, launcher.starts.size)
        val second = store.capture.listFiles()!!.single()
        assertNotEquals(first.name, second.name)
        assertFalse(first.exists())

        capture.stop()
        assertTrue(launcher.leases[1].cancelled)
        now += 60_000
        capture.heartbeat()
        assertEquals("no restart after stop", 2, launcher.starts.size)
    }

    @Test fun freezeWindowReadsTheLiveRingAndFlagsARotationDuringTheCopy() {
        val store = store()
        val capture = GeelyPacketCapture(store, FakeLauncher(), segmentBytes = 1L shl 20, interfaces = { listOf("wlan0") })
        capture.start()
        val directory = store.capture.listFiles()!!.single()
        File(directory, "ring-A.pcap").outputStream().use { out -> out.write(globalHeader()); (100L..110L).forEach { out.write(record(it)) } }
        File(directory, "status.txt").writeText("state=RUNNING reason=running rotations=4\n")
        val extracts = capture.freezeWindow(105_000L, 1L shl 20)!!
        assertEquals(listOf("capture-window.pcap", "capture-helper-status.txt"), extracts.map { it.name })
        val window = extracts[0]
        assertEquals((105L..110L).toList(), records(window.open().use { it.readBytes() }))
        assertNull(window.postCheck())
        File(directory, "status.txt").writeText("state=RUNNING reason=running rotations=5\n")
        assertEquals("ROTATED_DURING_COPY rotations_before=4 after=5", window.postCheck())
    }
}
