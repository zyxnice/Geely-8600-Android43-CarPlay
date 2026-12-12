package com.shilapi.xcertplay.transport

import com.shilapi.xcertplay.iap2.session.Iap2Session
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import com.shilapi.xcertplay.mfi.Iap2MfiAuthenticationClient
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class Iap2LinkWakeTest {
    @Test
    fun wifiConfigurationIsNotWrittenWhileTheBluetoothWriterIsBlocked() {
        val release = CountDownLatch(1)
        val writing = CountDownLatch(1)
        val queued = CountDownLatch(1)
        val enqueueTimes = LinkedBlockingQueue<Long>()
        val confirmedTimes = LinkedBlockingQueue<Long>()
        val completed = LinkedBlockingQueue<Iap2WirelessControlStage>()
        val progress = LinkedBlockingQueue<String>()
        val stream = CallbackDuplexByteStream(
            writeBytes = { data, offset, count ->
                forEachControl(data, offset, count) { _, payload ->
                    if (payload.size >= 6 && payload[4].toInt() == 0x57 && payload[5].toInt() == 3) {
                        writing.countDown()
                        check(release.await(3, TimeUnit.SECONDS))
                    }
                }
                count
            },
            closeTransport = { release.countDown() },
        )
        Iap2Session.openWireless(stream).use { session ->
            val mfi = Iap2MfiAuthenticationClient(object : MfiAuthenticator {
                override fun protocolMajor() = 3
                override fun readCertificate(maximumOutputLength: Int) = byteArrayOf(1)
                override fun signChallenge(challenge: ByteArray): ByteArray = error("Unexpected challenge")
            })
            val run = FutureTask {
                Iap2WirelessControlClient(session, mfi).run(
                    identification = Iap2IdentificationConfig(
                        "test", "model", "test", "123", "1", "1",
                        Iap2WirelessIdentification("00:01:02:03:04:05", "test"),
                    ),
                    endpoint = Iap2WirelessCarPlayEndpoint(
                        "test", "test-only", 6, Iap2WirelessSecurity.WPA_WPA2, listOf("192.168.1.1"), 49152,
                        "test", "aabb", "1",
                    ),
                    timeoutMillis = 5_000,
                    onLinkReady = { progress.add("ready") },
                    onStage = { progress.add(it.name) },
                    onAvailability = { progress.add("available=$it") },
                    onQueued = { _, at -> enqueueTimes.add(at) },
                    onSent = { queued.countDown() },
                    onWritten = { stage, queuedAt, writtenAt ->
                        assertTrue(writtenAt >= queuedAt)
                        confirmedTimes.add(queuedAt)
                        completed.add(stage)
                    },
                )
            }
            Thread(run).start()
            try {
                negotiate(stream)
                listOf(0x1d02, 0xaa05, 0x4e0d, 0x5702).forEachIndexed { index, id ->
                    val body = if (id == 0x4e0d) byteArrayOf(0, 5, 0, 0, 0) else byteArrayOf()
                    assertTrue(stream.onBytes(packet(0x40, 2 + index, 99, 10, Iap2Frame(id, body).encodedFrame())))
                }
                assertTrue(queued.await(2, TimeUnit.SECONDS))
                assertEquals(
                    listOf("ready", "IDENTIFIED", "AUTHENTICATED", "SUBSCRIBED", "available=false"),
                    List(5) { progress.poll() },
                )
                assertTrue(writing.await(2, TimeUnit.SECONDS))
                assertNull("Write reported before the writer returned", completed.poll())
                release.countDown()
                assertEquals(Iap2WirelessControlStage.WIFI_CONFIG_SENT, completed.poll(2, TimeUnit.SECONDS))
                val replies = listOf(
                    0x4300 to Iap2WirelessControlStage.CARPLAY_START_SENT,
                    0x4e0e to Iap2WirelessControlStage.POST_TRANSPORT_WIFI_CONFIG_SENT,
                )
                replies.forEachIndexed { index, (id, expected) ->
                    val frame = Iap2Frame(id, byteArrayOf()).encodedFrame()
                    assertTrue(stream.onBytes(packet(0x40, 6 + index, 105 + index, 10, frame)))
                    assertEquals(expected, completed.poll(2, TimeUnit.SECONDS))
                }
                repeat(3) {
                    val confirmed = confirmedTimes.poll(2, TimeUnit.SECONDS)
                    assertNotNull(confirmed)
                    assertEquals(confirmed, enqueueTimes.poll(2, TimeUnit.SECONDS))
                }
                // End from the peer so teardown cannot race the control thread's next recv.
                assertTrue(stream.onEndOfInput())
                val failure = runCatching { run.get(2, TimeUnit.SECONDS) }.exceptionOrNull()
                assertEquals("iAP2 link ended", failure?.cause?.message)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun finalFragmentWaitsForAckWindowAndRetransmissionDoesNotRepeatCompletion() {
        val written = LinkedBlockingQueue<Int>()
        val completions = AtomicInteger()
        val stream = CallbackDuplexByteStream(
            writeBytes = { bytes, offset, count ->
                forEachControl(bytes, offset, count) { sequence, _ -> written.add(sequence) }
                count
            },
            closeTransport = {},
        )
        Iap2Session.openWireless(stream).use { session ->
            // Four payload bytes per packet. The third fragment is held by the engine until ACK.
            negotiate(stream, window = 1, maxLength = 14)
            assertTrue(session.awaitReady(2_000))
            val frame = Iap2Frame(0x5703, ByteArray(6))
            session.send(frame, 2_000, Iap2FrameWrite({ _, _ -> completions.incrementAndGet() }, {}))
            assertEquals(100, written.poll(2, TimeUnit.SECONDS))
            assertEquals(101, written.poll(2, TimeUnit.SECONDS))
            assertTrue(stream.onBytes(packet(0x20, 1, 99, 0, byteArrayOf(100))))
            assertEquals(100, written.poll(2, TimeUnit.SECONDS))
            assertEquals(0, completions.get())
            assertTrue(stream.onBytes(packet(0x40, 2, 101, 10, byteArrayOf(1))))
            assertEquals(102, written.poll(2, TimeUnit.SECONDS))
            assertTrue(stream.onBytes(packet(0x20, 2, 101, 0, byteArrayOf(102))))
            assertEquals(102, written.poll(2, TimeUnit.SECONDS))
        }
        assertEquals(1, completions.get())
    }

    @Test
    fun partialWriterFailureOnSplitFrameReportsOneFailureAndNeverCompletion() {
        val failed = AtomicInteger()
        val written = AtomicInteger()
        val stream = CallbackDuplexByteStream(
            writeBytes = { bytes, offset, count ->
                if (offset > 0) throw IOException("incomplete packet")
                if (count >= 10 && bytes[7].toInt() == 10) count - 1 else count
            },
            closeTransport = {},
        )
        val session = Iap2Session.openWireless(stream)
        try {
            negotiate(stream, maxLength = 14)
            assertTrue(session.awaitReady(2_000))
            val write = Iap2FrameWrite({ _, _ -> written.incrementAndGet() }, { failed.incrementAndGet() })
            val failure = runCatching {
                session.send(Iap2Frame(0x4301, ByteArray(6)), 2_000, write)
                session.recv(2_000)
            }.exceptionOrNull()
            assertEquals("incomplete packet", failure?.message)
            assertEquals(1, failed.get())
            assertEquals(0, written.get())
        } finally {
            session.close()
        }
    }

    @Test
    fun closeReleasesBackpressureWithoutCompletingUnsentCommands() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reports = AtomicInteger()
        val stream = CallbackDuplexByteStream(
            writeBytes = { bytes, _, count ->
                if (count >= 10 && bytes[7].toInt() == 10) {
                    started.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                }
                count
            },
            closeTransport = { release.countDown() },
        )
        val link = Iap2LinkChannel.openWireless(stream)
        val payload = byteArrayOf(1)
        val write = Iap2FrameWrite({ _, _ -> reports.incrementAndGet() }, { reports.incrementAndGet() })
        val waiter = FutureTask { link.sendControlAwaitCapacity(payload, 5_000, write) }
        try {
            negotiate(stream)
            assertTrue(link.awaitReady(2_000))
            assertTrue(link.sendControlAwaitCapacity(payload, 0, write))
            assertTrue(started.await(2, TimeUnit.SECONDS))
            repeat(64) { assertTrue(link.sendControlAwaitCapacity(payload, 0, write)) }
            assertFalse(link.sendControl(payload))
            Thread(waiter).start()
        } finally {
            link.close()
        }
        assertFalse(waiter.get(2, TimeUnit.SECONDS))
        assertFalse(link.sendControl(payload))
        assertEquals(0, reports.get())
    }

    @Test
    fun wakeBeforeReceiveIsStickyCoalescedAndDoesNotSpinWhenIdle() {
        val stream = CallbackDuplexByteStream({ _, _, count -> count }, {})
        val excessivePolls = CountDownLatch(10)
        val observed = object : WakeableDuplexByteStream by stream {
            override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
                excessivePolls.countDown()
                return stream.recv(maxBytes, timeoutMillis)
            }
        }
        repeat(30) { observed.wakeReceiver() }
        val first = FutureTask { observed.recv(32, 5_000) }
        Thread(first).start()
        assertNull(first.get(2, TimeUnit.SECONDS))
        Iap2LinkChannel.openWireless(observed).use { link ->
            negotiate(stream)
            assertTrue(link.awaitReady(2_000))
            // Two input chunks plus about three idle receives; a stale wake or 5ms poll exceeds ten.
            assertFalse(excessivePolls.await(300, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun repliesWakeAnIdleLinkWithoutWaitingForTheNextReceiveTimeout() {
        val writes = LinkedBlockingQueue<Long>()
        val stream = CallbackDuplexByteStream(
            writeBytes = { bytes, offset, count ->
                forEachControl(bytes, offset, count) { _, _ -> writes.add(System.nanoTime()) }
                count
            },
            closeTransport = {},
        )
        Iap2LinkChannel.openWireless(stream).use { link ->
            negotiate(stream)
            assertTrue(link.awaitReady(2_000))
            val waits = List(5) { index ->
                val incoming = byteArrayOf(index.toByte())
                assertTrue(stream.onBytes(packet(0x40, 2 + index, 99 + index, 10, incoming)))
                assertArrayEquals(incoming, link.recvControl(2_000))
                val started = System.nanoTime()
                assertTrue(link.sendControl(byteArrayOf(41, 42, 43)))
                val written = checkNotNull(writes.poll(2, TimeUnit.SECONDS))
                (written - started) / 1_000_000.0
            }
            // Use a median to tolerate individual scheduling stalls on busy build hosts.
            println("iAP2 request-to-writer waits in ms: $waits")
            assertTrue("Replies still wait for the 100ms receive timeout: $waits", waits.sorted()[2] < 70)
        }
    }

    private fun forEachControl(data: ByteArray, offset: Int, count: Int, accept: (Int, ByteArray) -> Unit) {
        var start = offset
        while (start + 9 <= offset + count && data[start + 1].toInt() == 90) {
            val size = ((data[start + 2].toInt() and 255) shl 8) or (data[start + 3].toInt() and 255)
            check(size >= 9 && start + size <= offset + count)
            if (data[start + 7].toInt() == 10) {
                accept(data[start + 5].toInt() and 255, data.copyOfRange(start + 9, start + size - 1))
            }
            start += size
        }
    }

    private fun negotiate(stream: CallbackDuplexByteStream, window: Int = 8, maxLength: Int = 4096) {
        val sync = Iap2LinkEngine.SynchronizationPayload(
            maxOutgoing = window,
            maxLength = maxLength,
            retransmissionTimeoutMillis = 2_000,
            acknowledgementTimeoutMillis = 500,
            maxRetransmissions = 4,
            maxAcknowledgements = 3,
            sessions = listOf(Iap2LinkEngine.SessionDescriptor(10, 0, 2)),
        )
        assertTrue(stream.onBytes(byteArrayOf(-1, 85, 2, 0, -18, 16)))
        assertTrue(stream.onBytes(packet(0xc0, 1, 99, 0, sync.encode())))
    }

    private fun packet(control: Int, sequence: Int, ack: Int, session: Int, data: ByteArray): ByteArray {
        val size = 10 + data.size
        val header = byteArrayOf(
            -1, 90, (size ushr 8).toByte(), size.toByte(), control.toByte(),
            sequence.toByte(), ack.toByte(), session.toByte(), 0,
        )
        header[8] = (-header.sum()).toByte()
        return header + data + (-data.sum()).toByte()
    }
}
