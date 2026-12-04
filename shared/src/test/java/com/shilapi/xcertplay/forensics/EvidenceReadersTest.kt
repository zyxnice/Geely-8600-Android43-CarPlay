package com.shilapi.xcertplay.forensics

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EvidenceReadersTest {
    @get:Rule val temporary = TemporaryFolder()

    // Kernel 3.x tcp4_seq_show output: one ESTABLISHED socket with full trailing fields, one LISTEN.
    private val tcpTable = """
          sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
           0: 0100A8C0:1B58 8C2BA8C0:CF12 01 0000003C:00000000 01:0000001E 00000002 10036        0 81234 3 d6a1c000 46 4 0 10 -1
           1: 00000000:1B58 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10036        0 81200 1 d6a1c400 300 0 0 2 -1
           2: garbage
    """.trimIndent()

    @Test fun parsesTcpRowsIncludingOptionalTrailingFields() {
        val (rows, malformed) = ProcNetParser.parseTcp(tcpTable, 4)
        assertEquals(1, malformed)
        val established = rows.first { it.state == 1 }
        assertEquals(7000, established.localPort)
        assertEquals(0xCF12, established.remotePort)
        assertEquals(0x3CL, established.txQueue)
        assertEquals(0L, established.rxQueue)
        assertEquals(1, established.timerActive)
        assertEquals(2L, established.retransmits)
        assertEquals(10036, established.uid)
        assertEquals(46L, established.rtoTicks)
        assertEquals(10L, established.cwnd)
        assertEquals(-1L, established.ssthresh)
        assertTrue(established.csv(5).contains("ESTABLISHED"))
    }

    @Test fun missingTrailingFieldsAreMissingNotZero() {
        val shortRow = "  sl local\n   0: 0100A8C0:1B58 8C2BA8C0:CF12 01 00000000:00000000 00:00000000 00000000 10036 0 81234"
        val row = ProcNetParser.parseTcp(shortRow, 4).first.single()
        assertNull(row.rtoTicks)
        assertNull(row.cwnd)
        assertTrue(row.csv(1).endsWith("MISSING,MISSING,MISSING,MISSING,MISSING"))
    }

    @Test fun parsesSnmpAndThreadStat() {
        val snmp = "Ip: Forwarding DefaultTTL\nIp: 1 64\nTcp: RtoAlgorithm RetransSegs InSegs\nTcp: 1 17 900\n"
        val counters = ProcNetParser.parseCounters(snmp)
        assertEquals(17L, counters["Tcp.RetransSegs"])
        assertEquals(900L, counters["Tcp.InSegs"])
        val stat = ProcNetParser.parseThreadStat("4321 (airplay control) S 4272 1 0 0 -1 0 0 0 0 0 33 7 0 0 20 0")!!
        assertEquals('S', stat.state)
        assertEquals(33L, stat.utimeTicks)
        assertEquals(7L, stat.stimeTicks)
    }

    @Test fun readerDistinguishesMissingAndDenied() {
        val root = temporary.newFolder("proc")
        val reader = ProcNetReader(root)
        assertEquals(EvidenceStatus.MISSING, reader.tcpRows().status)
        assertEquals(EvidenceStatus.MISSING, reader.threadStat(-1).status)
        File(root, "net").mkdirs()
        val tcp = File(root, "net/tcp").apply { writeText(tcpTable) }
        assertEquals(EvidenceStatus.OK, reader.tcpRows().status)
        assumeTrue("running as root defeats permission checks", System.getProperty("user.name") != "root")
        // POSIX permission bits only: on a Windows host File.setReadable cannot deny the owner (reported as skipped).
        assumeTrue("needs POSIX permission bits", java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"))
        tcp.setReadable(false, false)
        try {
            assertEquals(EvidenceStatus.DENIED, reader.tcpRows().status)
        } finally {
            tcp.setReadable(true, false)
        }
    }

    @Test fun tcpInfoParsingMarksFieldsBeyondKernelLengthMissing() {
        val raw = ByteArray(256)
        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        raw[0] = 1; raw[2] = 3; raw[6] = 0x76.toByte()
        buffer.putInt(8, 204_000)   // rto
        buffer.putInt(24, 5)        // unacked
        buffer.putInt(68, 1_250_000) // rtt
        buffer.putInt(100, 9)       // total_retrans
        val full = TcpInfo.parse(raw, 104)!!
        assertEquals(1, full.state)
        assertEquals(3, full.retransmits)
        assertEquals(6, full.sndWscale)
        assertEquals(7, full.rcvWscale)
        assertEquals(204_000L, full.rtoUs)
        assertEquals(5L, full.unacked)
        assertEquals(1_250_000L, full.rttUs)
        assertEquals(9L, full.totalRetrans)
        val short = TcpInfo.parse(raw, 72)!!
        assertEquals(1_250_000L, short.rttUs)
        assertNull(short.rttvarUs)
        assertNull(short.totalRetrans)
        assertTrue(short.csv(0).endsWith("MISSING"))
        assertNull(TcpInfo.parse(raw, 4))
    }

    @Test fun tcpInfoMapsNativeVerdictsAndNeverOkWithoutIdentity() {
        withConnectedSocket { socket ->
            val identity = SocketIdentity.of(socket)!!
            assertEquals(EvidenceStatus.OK, TcpInfoProbe(fakeNative(result = 104), { 42 }).read(socket).status)
            val mismatch = TcpInfoProbe(fakeNative(result = TcpInfoNative.IDENTITY_MISMATCH), { 42 }).read(socket)
            assertEquals(EvidenceStatus.INVALID, mismatch.status)
            assertTrue(mismatch.detail.startsWith("fd_identity_mismatch"))
            assertEquals(EvidenceStatus.INVALID, TcpInfoProbe(fakeNative(result = TcpInfoNative.NOT_STREAM), { 42 }).read(socket).status)
            assertEquals(EvidenceStatus.INVALID, TcpInfoProbe(fakeNative(result = -9), { 42 }).read(socket).status)
            assertEquals(EvidenceStatus.DENIED, TcpInfoProbe(fakeNative(result = -13), { 42 }).read(socket).status)
            assertEquals(EvidenceStatus.MISSING, TcpInfoProbe(fakeNative(result = -92), { 42 }).read(socket).status)
            val noLibrary = TcpInfoProbe(fakeNative(load = Evidence.fail(EvidenceStatus.MISSING, "library")), { 42 })
            assertEquals(EvidenceStatus.MISSING, noLibrary.read(socket).status)
            assertEquals("fd_unavailable", TcpInfoProbe(fakeNative(), { null }).read(socket).detail)
            // The expected identity handed to native is the full 4-tuple, normalized.
            var seen: SocketIdentity? = null
            TcpInfoProbe(fakeNative(onSample = { seen = it }), { 42 }).read(socket)
            assertEquals(identity.toString(), seen.toString())
            assertEquals("socket_identity_unknown", TcpInfoProbe(fakeNative(), { 42 }).read(socket, expected = null).detail)
        }
        assertEquals(EvidenceStatus.MISSING, TcpInfoProbe(fakeNative(), { 1 }).read(null).status)
    }

    @Test fun socketClosedDuringTheNativeSampleIsNeverOk() {
        withConnectedSocket { socket ->
            // Native returns a perfectly valid tuple/struct, but the original socket closed meanwhile:
            // the descriptor could have been reused by an identical 4-tuple, so the sample is refused.
            val closing = object : TcpInfoProbe.Native {
                override fun load() = Evidence.ok(Unit)
                override fun sample(fd: Int, expected: SocketIdentity, tcpInfo: ByteArray, actual: IntArray): Int {
                    socket.close()
                    return 104
                }
            }
            val result = TcpInfoProbe(closing, { 42 }).read(socket)
            assertEquals(EvidenceStatus.INVALID, result.status)
            assertEquals("closed_during_sample", result.detail)
        }
        withConnectedSocket { socket ->
            assertEquals(EvidenceStatus.OK, TcpInfoProbe(fakeNative(result = 104), { 42 }).read(socket).status)
        }
    }

    @Test fun procRowsAreAttributedByTheFullFourTupleInEitherOrder() {
        // Same uid, same ports 7000/0xCF12, different peers (192.168.43.140 vs 192.168.43.141).
        val target = "   0: 012BA8C0:1B58 8C2BA8C0:CF12 01 00000000:00000003 00:00000000 00000000 10036 0 1 1 0 46 4 0 10 -1"
        val other = "   1: 012BA8C0:1B58 8D2BA8C0:CF12 01 00000007:00000000 00:00000000 00000002 10036 0 2 1 0 46 4 0 10 -1"
        val header = "  sl local rem\n"
        val identity = SocketIdentity(
            SocketIdentity.normalize(byteArrayOf(192.toByte(), 168.toByte(), 43, 1))!!, 7000,
            SocketIdentity.normalize(byteArrayOf(192.toByte(), 168.toByte(), 43, 140.toByte()))!!, 0xCF12,
        )
        val sampler = ControlTcpSampler(ProcNetReader(temporary.newFolder()), TcpInfoProbe(fakeNative(), { null }), appUid = 10036)
        for (order in listOf("$header$target\n$other\n", "$header$other\n$target\n")) {
            val rows = ProcNetParser.parseTcp(order, 4).first
            val match = sampler.attribute(identity, rows, true)
            assertEquals(EvidenceStatus.OK, match.status)
            assertEquals(1L, match.value!!.inode)
            assertEquals(3L, match.value!!.rxQueue)
        }
        // A v4-mapped tcp6 row for the same flow matches the IPv4 identity; tables merged in either order.
        val v6 = "   0: 0000000000000000FFFF0000012BA8C0:1B58 0000000000000000FFFF00008C2BA8C0:CF12 01 00000000:00000000 00:00000000 00000000 10036 0 9 1 0 46 4 0 10 -1"
        val merged = ProcNetParser.parseTcp("$header$other\n", 4).first + ProcNetParser.parseTcp("$header$v6\n", 6).first
        assertEquals(9L, sampler.attribute(identity, merged, true).value!!.inode)
        assertEquals(9L, sampler.attribute(identity, merged.reversed(), true).value!!.inode)
        // Two rows for one identity cannot be told apart: INVALID, never "first row".
        val duplicate = ProcNetParser.parseTcp("$header$target\n$target\n", 4).first
        assertEquals(EvidenceStatus.INVALID, sampler.attribute(identity, duplicate, true).status)
        assertEquals(EvidenceStatus.MISSING, sampler.attribute(null, duplicate, true).status)
        assertEquals(EvidenceStatus.MISSING, sampler.attribute(identity, duplicate, false).status)
        assertEquals(EvidenceStatus.MISSING, sampler.attribute(identity, ProcNetParser.parseTcp("$header$other\n", 4).first, true).status)
    }

    @Test fun parsedAddressesAreNormalizedFromKernelWordOrder() {
        assertEquals("192.168.43.1", SocketIdentity.text(ProcNetParser.parseAddress("012BA8C0")))
        assertEquals("192.168.43.1", SocketIdentity.text(ProcNetParser.parseAddress("0000000000000000FFFF0000012BA8C0")))
        assertEquals("0:0:0:0:0:0:0:1", SocketIdentity.text(ProcNetParser.parseAddress("00000000000000000000000001000000")))
        assertEquals(null, ProcNetParser.parseAddress("XYZ"))
    }

    @Test fun stackCaptureIsBoundedWhenCapturesHang() {
        val release = java.util.concurrent.CountDownLatch(1)
        val target = Thread { Thread.sleep(10_000) }.apply { isDaemon = true; start() }
        val hang: (Thread) -> Array<StackTraceElement> = { release.await(); emptyArray() }
        val first = ThreadSnapshot.javaStack(target, 50, hang)
        val second = ThreadSnapshot.javaStack(target, 50, hang)
        assertEquals(EvidenceStatus.TIMEOUT, first.status)
        assertEquals(EvidenceStatus.TIMEOUT, second.status)
        assertEquals(ThreadSnapshot.MAX_LIVE_CAPTURES, ThreadSnapshot.liveCaptures)
        val third = ThreadSnapshot.javaStack(target, 50, hang)
        assertEquals(EvidenceStatus.SKIPPED, third.status)
        assertTrue(third.detail.startsWith("stack_capture_saturated"))
        assertEquals("no thread created while saturated", ThreadSnapshot.MAX_LIVE_CAPTURES, ThreadSnapshot.liveCaptures)
        release.countDown()
        val deadline = System.nanoTime() + 5_000_000_000L
        while (ThreadSnapshot.liveCaptures > 0 && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(0, ThreadSnapshot.liveCaptures)
        assertEquals(EvidenceStatus.OK, ThreadSnapshot.javaStack(target, 2_000).status)
        target.interrupt()
    }

    @Test fun samplerRequiresConsecutiveEvidenceBeforeATcpAnomaly() {
        val root = temporary.newFolder("proc2").apply { File(this, "net").mkdirs() }
        File(root, "net/tcp").writeText(tcpTable)
        File(root, "net/snmp").writeText("Tcp: RetransSegs\nTcp: 10\n")
        val probe = ControlSessionProbe(9, StageRing(16), { 100L }, null)
        probe.opened(7000, 0xCF12, -1)
        probe.identity = SocketIdentity(
            SocketIdentity.normalize(byteArrayOf(192.toByte(), 168.toByte(), 0, 1))!!, 7000,
            SocketIdentity.normalize(byteArrayOf(192.toByte(), 168.toByte(), 43, 140.toByte()))!!, 0xCF12,
        )
        probe.activated()
        val sampler = ControlTcpSampler(ProcNetReader(root), TcpInfoProbe(fakeNative(), { null }), appUid = 10036, consecutive = 3)

        val first = sampler.sample(listOf(probe), 1)
        assertTrue(first.triggers.isEmpty())
        assertEquals(1, first.tcpRows.size)
        assertTrue(first.tcpInfoStatus.single().contains("MISSING"))
        assertTrue(first.threadStates.single().contains("stat=MISSING"))
        File(root, "net/snmp").writeText("Tcp: RetransSegs\nTcp: 14\n")
        val second = sampler.sample(listOf(probe), 2)
        assertTrue(second.triggers.isEmpty())
        assertEquals(4L, second.counterDeltas["Tcp.RetransSegs"])
        val third = sampler.sample(listOf(probe), 3)
        val kinds = third.triggers.map { it.detail.substringBefore(' ') }.toSet()
        assertEquals(setOf("retransmitting", "tx_queue_stuck"), kinds)
        assertTrue("fires once per episode", sampler.sample(listOf(probe), 4).triggers.isEmpty())
    }

    @Test fun threadSnapshotCapturesBlockedThreadAndReportsEndedThread() {
        val lock = Object()
        val blocked = Thread {
            synchronized(lock) { try { (lock as java.lang.Object).wait(5_000) } catch (_: InterruptedException) {} }
        }.apply { isDaemon = true; start() }
        Thread.sleep(100)
        val stack = ThreadSnapshot.javaStack(blocked, 2_000)
        assertEquals(EvidenceStatus.OK, stack.status)
        assertTrue(stack.value!!.contains("wait"))
        blocked.interrupt()
        blocked.join(2_000)
        assertEquals(EvidenceStatus.MISSING, ThreadSnapshot.javaStack(blocked).status)
        assertEquals(EvidenceStatus.MISSING, ThreadSnapshot.javaStack(null).status)
    }

    private fun fakeNative(
        load: Evidence<Unit> = Evidence.ok(Unit),
        result: Int = 104,
        onSample: (SocketIdentity) -> Unit = {},
    ) = object : TcpInfoProbe.Native {
        override fun load() = load
        override fun sample(fd: Int, expected: SocketIdentity, tcpInfo: ByteArray, actual: IntArray): Int {
            onSample(expected)
            return result
        }
    }

    private fun withConnectedSocket(block: (Socket) -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            Socket(InetAddress.getByName("127.0.0.1"), server.localPort).use { client ->
                server.accept().use { block(client) }
            }
        }
    }
}
