package com.shilapi.xcertplay.airplay

import com.shilapi.xcertplay.forensics.PhoneClockSnapshot
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.*
import org.junit.Test

class AudioControlPacketsTest {
    @Test fun firstPacketsOfAKindAreShownAsHexAndTheRestOnlyCounted() {
        val packets = AudioControlPackets()
        val lines = (1..5).mapNotNull { packets.onDatagram(announcement(rtp = 1000L * it), 20, 77L) }
        assertEquals(AudioControlPackets.RAW_LINES_PER_KIND, lines.size)
        assertEquals(
            "event=control_packet payloadType=212 seen=1 bytes=20 receivedAtNs=77 " +
                "headHex=90d40007000003e8000000010000000000000bb8 " +
                "announcedRtpSample=1000 announcedPhoneNs=1000000000 announcedSecondRtpSample=3000",
            lines.first(),
        )
        val snapshot = packets.snapshot()
        assertEquals(5, snapshot.packets)
        assertEquals(5, snapshot.announcements)
        assertEquals(5000L, snapshot.latest!!.rtpSample)
    }

    @Test fun rawLinesStopAtThePerStreamLimitWhateverArrives() {
        val packets = AudioControlPackets()
        var lines = 0
        for (round in 0 until 3) {
            for (kind in 0 until 128) {
                val datagram = ByteArray(1500) { 0x11 }.also { it[1] = kind.toByte() }
                packets.onDatagram(datagram, datagram.size, 0L)?.let { line ->
                    lines++
                    val head = line.substringAfter("headHex=").substringBefore(' ')
                    assertEquals(2 * AudioControlPackets.RAW_HEAD_BYTES, head.length)
                }
            }
        }
        assertEquals(AudioControlPackets.RAW_LINES_PER_STREAM, lines)
        assertEquals(3 * 128, packets.snapshot().packets)
        assertEquals("one kind in 128 is the announcement, once per round", 3, packets.snapshot().announcements)
    }

    @Test fun shortAndEmptyDatagramsAreCountedAndNeverRead() {
        val packets = AudioControlPackets()
        assertTrue(packets.onDatagram(ByteArray(0), 0, 0L)!!.contains("payloadType=none seen=1 bytes=0 receivedAtNs=0 headHex="))
        assertNotNull(packets.onDatagram(ByteArray(64), 1, 0L))
        // A type-212 header cut short of its 20 bytes, and a length larger than the buffer.
        assertFalse(packets.onDatagram(announcement(rtp = 9), 19, 0L)!!.contains("announcedRtpSample"))
        assertNotNull(packets.onDatagram(byteArrayOf(0x80.toByte(), 0x54), 4096, 0L))
        assertEquals(4, packets.snapshot().packets)
        assertEquals(0, packets.snapshot().announcements)
        assertNull(packets.snapshot().latest)
    }

    @Test fun markerBitDoesNotChangeTheKindAndTheNewestAnnouncementWins() {
        val packets = AudioControlPackets()
        packets.onDatagram(announcement(rtp = 10, marker = true), 20, 1L)
        packets.onDatagram(announcement(rtp = 20, marker = false), 20, 2L)
        packets.onDatagram(ByteArray(40).also { it[1] = 0xd6.toByte() }, 40, 3L)
        val snapshot = packets.snapshot()
        assertEquals(3, snapshot.packets)
        assertEquals(2, snapshot.announcements)
        assertEquals(20L, snapshot.latest!!.rtpSample)
        assertEquals(2L, snapshot.latest!!.receivedNs)
    }

    @Test fun distanceIsMeasuredOnThePhoneClockAtTheMomentOfTheReport() {
        val packets = AudioControlPackets()
        // Phone clock = receiver clock + 4 s. Announced: sample 96000 at phone time 10 s, received at 6.002 s.
        packets.onDatagram(announcement(rtp = 96_000, phoneSeconds = 10, second = 144_000), 20, 6_002_000_000L)
        val clock = PhoneClockSnapshot(synced = true, offsetNs = 4_000_000_000L, rttNs = 1_500_000L)
        // Report at receiver time 6.5 s = phone time 10.5 s: the announced line is at 96000 + 24000.
        val line = AudioControlPackets.describe(packets.snapshot(), 72_000L, 48_000, 6_500_000_000L, clock)
        assertEquals(
            " controlPackets=1 timeAnnouncements=1 announcedAheadOfFeedbackMs=1000 announcedSecondAheadMs=1000 " +
                "phoneClock=synced phoneClockRttUs=1500 announcedRxLagUs=2000 announcedAgeMs=498 " +
                "announcedRtpSample=96000 announcedPhoneNs=10000000000 announcedSecondRtpSample=144000",
            line,
        )
        // A report ahead of the announced line reads negative.
        assertTrue(AudioControlPackets.describe(packets.snapshot(), 124_800L, 48_000, 6_500_000_000L, clock)
            .contains(" announcedAheadOfFeedbackMs=-100 "))
        // Without a matched clock only what was read from the wire is given.
        assertEquals(
            " controlPackets=1 timeAnnouncements=1 announcedAheadOfFeedbackMs=unknown announcedSecondAheadMs=1000 " +
                "phoneClock=unsynced announcedAgeMs=498 announcedRtpSample=96000 announcedPhoneNs=10000000000 " +
                "announcedSecondRtpSample=144000",
            AudioControlPackets.describe(packets.snapshot(), 72_000L, 48_000, 6_500_000_000L,
                PhoneClockSnapshot(synced = false, offsetNs = 123L, rttNs = -1L)),
        )
    }

    @Test fun streamReadsItsControlPortAndKeepsGoingAfterMalformedDatagrams() {
        val diagnostics = CopyOnWriteArrayList<String>()
        val stream = AudioStream(ByteArray(32), 102, { diagnostics += it })
        try {
            val (_, controlPort) = stream.listen(object : AudioStream.Listener {})
            val loopback = InetAddress.getByName("127.0.0.1")
            DatagramSocket().use { socket ->
                for (datagram in listOf(ByteArray(0), ByteArray(1), announcement(rtp = 4242))) {
                    socket.send(DatagramPacket(datagram, datagram.size, loopback, controlPort))
                }
            }
            val deadline = System.nanoTime() + 3_000_000_000L
            while (stream.controlPackets().packets < 3 && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals(3, stream.controlPackets().packets)
            assertEquals(4242L, stream.controlPackets().latest!!.rtpSample)
            val shown = diagnostics.filter { it.startsWith("Audio control type=102 audioStream=") && it.contains(" event=control_packet ") }
            assertEquals(3, shown.size)
            assertTrue(shown.last(), shown.last().contains(" payloadType=212 seen=1 bytes=20 ") &&
                shown.last().contains(" announcedRtpSample=4242 "))
        } finally {
            stream.close()
        }
    }

    private fun announcement(rtp: Long, phoneSeconds: Long = 1, second: Long = 3000, marker: Boolean = true): ByteArray =
        ByteArray(20).also {
            it[0] = 0x90.toByte(); it[1] = (if (marker) 0xd4 else 0x54).toByte(); it[3] = 7
            u32(it, 4, rtp); u32(it, 8, phoneSeconds); u32(it, 16, second)
        }

    private fun u32(target: ByteArray, offset: Int, value: Long) {
        for (index in 0 until 4) target[offset + index] = (value ushr (24 - 8 * index)).toByte()
    }
}
