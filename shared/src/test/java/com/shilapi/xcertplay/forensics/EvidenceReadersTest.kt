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

    @Test fun tcpInfoRefusesDescriptorWhoseEndpointsDoNotMatch() {
        withConnectedSocket { socket ->
            val mismatched = TcpInfoProbe(fakeNative(endpoints = intArrayOf(2, 1, socket.localPort + 1, socket.port)), { 42 })
            val result = mismatched.read(socket)
            assertEquals(EvidenceStatus.INVALID, result.status)
            assertTrue(result.detail.startsWith("fd_mismatch"))

            val matching = TcpInfoProbe(fakeNative(endpoints = intArrayOf(2, 1, socket.localPort, socket.port)), { 42 })
            val ok = matching.read(socket)
            assertEquals(EvidenceStatus.OK, ok.status)
            assertEquals(104, ok.value!!.bytes)

            val notStream = TcpInfoProbe(fakeNative(endpoints = intArrayOf(2, 2, socket.localPort, socket.port)), { 42 })
            assertEquals(EvidenceStatus.INVALID, notStream.read(socket).status)
        }
    }

    @Test fun tcpInfoReportsMissingLibraryAndDescriptor() {
        withConnectedSocket { socket ->
            val noLibrary = TcpInfoProbe(fakeNative(load = Evidence.fail(EvidenceStatus.MISSING, "library")), { 42 })
            assertEquals(EvidenceStatus.MISSING, noLibrary.read(socket).status)
            val noFd = TcpInfoProbe(fakeNative(), { null })
            assertEquals("fd_unavailable", noFd.read(socket).detail)
            val denied = TcpInfoProbe(
                fakeNative(endpoints = intArrayOf(2, 1, socket.localPort, socket.port), tcpInfoResult = -13), { 42 },
            )
            assertEquals(EvidenceStatus.DENIED, denied.read(socket).status)
        }
        assertEquals(EvidenceStatus.MISSING, TcpInfoProbe(fakeNative(), { 1 }).read(null).status)
    }

    @Test fun samplerRequiresConsecutiveEvidenceBeforeATcpAnomaly() {
        val root = temporary.newFolder("proc2").apply { File(this, "net").mkdirs() }
        File(root, "net/tcp").writeText(tcpTable)
        File(root, "net/snmp").writeText("Tcp: RetransSegs\nTcp: 10\n")
        val probe = ControlSessionProbe(9, StageRing(16), { 100L }, null)
        probe.opened(7000, 0xCF12, -1)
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
        endpoints: IntArray = intArrayOf(2, 1, 0, 0),
        tcpInfoResult: Int = 104,
    ) = object : TcpInfoProbe.Native {
        override fun load() = load
        override fun tcpInfo(fd: Int, out: ByteArray): Int = tcpInfoResult
        override fun endpoints(fd: Int, out: IntArray): Int {
            endpoints.copyInto(out)
            return 0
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
