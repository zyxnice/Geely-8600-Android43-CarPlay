package com.shilapi.xcertplay.airplay

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The phone tells a media stream, on its control port, which RTP sample belongs to which moment on
 * the phone's clock. These tests go through the real SETUP handler, the real UDP ports and the real
 * timing-port clock; only the phone is played by the test.
 *
 * The 20-byte packet built here follows public AirPlay receivers (payload type 212). It shows that
 * the receiver reads what arrives; it is not evidence of what this iPhone sends over CarPlay.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayAudioTimelineTest {
    @Test fun feedbackLineSaysHowFarTheAudibleSampleIsFromThePhonesAnnouncement() {
        val fixture = Fixture()
        try {
            val phone = fixture.syncPhoneClock()
            fixture.startStream()
            val heardAtNs = System.nanoTime()
            // The phone pairs sample 100000 with the instant the receiver reads its position; the
            // receiver's audible sample at that instant is one second (48000 samples) behind it.
            fixture.sendControl(timeSync(rtp = 100_000, phoneNs = phone.at(heardAtNs), second = 148_000))
            fixture.position = AudioPlaybackPosition(52_000L, 59_680L, heardAtNs, "timeline-test", 7680, "platform:160ms")
            val line = fixture.feedbackLineContaining("timeAnnouncements=1")
            assertEquals("1", field(line, "controlPackets"))
            assertEquals("100000", field(line, "announcedRtpSample"))
            assertEquals("148000", field(line, "announcedSecondRtpSample"))
            assertEquals("1000", field(line, "announcedSecondAheadMs"))
            assertEquals("synced", field(line, "phoneClock"))
            val ahead = field(line, "announcedAheadOfFeedbackMs").toLong()
            assertTrue("expected about 1000 ms, line was: $line", ahead in 950L..1050L)
            // What the phone is told does not change: the audible sample is still the report.
            assertEquals(52_000L, fixture.feedbackEntry()["sampleTime"])
        } finally {
            fixture.close()
        }
    }

    @Test fun announcementIsExtrapolatedOnThePhoneClockAndSurvivesRtpWrap() {
        val fixture = Fixture()
        try {
            val phone = fixture.syncPhoneClock()
            fixture.startStream()
            val heardAtNs = System.nanoTime()
            // Announced half a second before the position is read, 24000 samples short of the 32-bit
            // wrap: at the read the announced line has just reached sample 0 (mod 2^32).
            fixture.sendControl(timeSync(rtp = 0x1_0000_0000L - 24_000, phoneNs = phone.at(heardAtNs) - 500_000_000L, second = 0))
            fixture.position = AudioPlaybackPosition(0x1_0000_0000L - 9_600, 0L, heardAtNs, "timeline-test", 0, "none")
            val line = fixture.feedbackLineContaining("timeAnnouncements=1")
            val ahead = field(line, "announcedAheadOfFeedbackMs").toLong()
            assertTrue("expected about 200 ms, line was: $line", ahead in 150L..250L)
        } finally {
            fixture.close()
        }
    }

    @Test fun withoutASyncedPhoneClockTheLineGivesTheRawAnnouncementAndNoDistance() {
        val fixture = Fixture()
        try {
            fixture.startStream()
            fixture.sendControl(timeSync(rtp = 100_000, phoneNs = 5_000_000_000_000L, second = 148_000))
            fixture.position = AudioPlaybackPosition(52_000L, 59_680L, System.nanoTime(), "timeline-test", 7680, "platform:160ms")
            val line = fixture.feedbackLineContaining("timeAnnouncements=1")
            assertEquals("100000", field(line, "announcedRtpSample"))
            assertEquals("5000000000000", field(line, "announcedPhoneNs"))
            assertEquals("unsynced", field(line, "phoneClock"))
            assertEquals("unknown", field(line, "announcedAheadOfFeedbackMs"))
        } finally {
            fixture.close()
        }
    }

    @Test fun streamWithoutControlTrafficSaysSoInsteadOfStayingSilent() {
        val fixture = Fixture()
        try {
            fixture.startStream()
            fixture.position = AudioPlaybackPosition(52_000L, 59_680L, System.nanoTime(), "timeline-test", 7680, "platform:160ms")
            fixture.feedbackEntry()
            val line = fixture.diagnostics.last()
            assertTrue(line, Regex(" outputLatencyFrames=7680 outputLatency=platform:160ms audioStream=\\d+ controlPackets=0 timeAnnouncements=0$").containsMatchIn(line))
        } finally {
            fixture.close()
        }
    }

    @Test fun otherControlPacketsAreCountedButNeverTakenForAnAnnouncement() {
        val fixture = Fixture()
        try {
            fixture.startStream()
            fixture.sendControl(byteArrayOf(0x80.toByte(), 0xd6.toByte(), 0, 1) + ByteArray(40) { 0x5a })
            fixture.sendControl(byteArrayOf(0x90.toByte(), 0xd4.toByte(), 0, 7, 0, 0)) // too short to be one
            fixture.sendControl(ByteArray(1))
            fixture.position = AudioPlaybackPosition(52_000L, 59_680L, System.nanoTime(), "timeline-test", 7680, "platform:160ms")
            val line = fixture.feedbackLineContaining("controlPackets=3")
            assertEquals("0", field(line, "timeAnnouncements"))
            assertFalse(line, line.contains("announcedRtpSample="))
        } finally {
            fixture.close()
        }
    }

    private fun field(line: String, name: String): String =
        Regex("(?:^| )$name=(\\S+)").find(line)?.groupValues?.get(1) ?: fail("no $name in: $line").let { "" }

    /** One engine, one session and one 102/media stream, plus a phone whose clock the session follows. */
    private class Fixture {
        val diagnostics = CopyOnWriteArrayList<String>()
        @Volatile var position: AudioPlaybackPosition? = null
        private val arrived = CountDownLatch(1)
        private val engine = CarPlayMediaEngine(object : MediaSink {
            override fun audioPlaybackPositionSource(id: AudioStreamId): () -> AudioPlaybackPosition? = { position }
            override fun onAudioFeedbackDiagnostic(message: String) { diagnostics += message }
            override fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) = arrived.countDown()
        })
        private val session = AirPlaySession(
            socket = Socket(),
            config = AirPlayConfig(
                deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                sourceVersion = "1.0", main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
            ),
            identity = AirPlayIdentity.generate(), pairings = PairingStore(), mfi = null,
            listener = object : AirPlaySessionListener {}, media = object : AirPlayMediaHandler {},
        ).also { created ->
            val secret = ByteArray(32).also(SecureRandom()::nextBytes)
            created.pairVerify.javaClass.getDeclaredField("sharedSecret").apply { isAccessible = true }
                .set(created.pairVerify, secret)
        }
        private val loopback = InetAddress.getByName("127.0.0.1")
        private var response: Map<String, Any?>? = null
        private var phone: PhoneTimingPort? = null

        /** Runs the session's own timing-port client against a phone clock and waits until it follows it. */
        fun syncPhoneClock(): PhoneTimingPort {
            val port = PhoneTimingPort().also { phone = it }
            val clock = AirPlaySession::class.java.getDeclaredField("ntp").apply { isAccessible = true }.get(session) as NtpClock
            clock.listen()
            clock.start(loopback, port.port)
            val deadline = System.nanoTime() + 10_000_000_000L
            while (!clock.forensicSnapshot().synced) {
                assertTrue("the session clock never followed the phone", System.nanoTime() < deadline)
                Thread.sleep(20)
            }
            return port
        }

        fun startStream() {
            val setup = mapOf("audioType" to "media", "audioFormat" to 0x800000L, "streamConnectionID" to 42L,
                "audioLatencyMs" to 1000L, "controlPort" to 56760L)
            val accepted = engine.onAudio(session, 102, setup)!!
            response = accepted
            val key = AirPlayCrypto.hkdfSha512(session.sharedSecret!!, "DataStream-Salt42".toByteArray(),
                "DataStream-Output-Encryption-Key".toByteArray(), 32)
            val packet = MicrophonePacketizer.sealPacket(key, 102, MicrophoneCounters(timestamp = 3072), ByteArray(8), 1024)
            DatagramSocket().use { it.send(DatagramPacket(packet, packet.size, loopback, accepted["dataPort"] as Int)) }
            assertTrue("The RTP packet did not reach the media sink", arrived.await(3, TimeUnit.SECONDS))
        }

        fun sendControl(datagram: ByteArray) {
            DatagramSocket().use { it.send(DatagramPacket(datagram, datagram.size, loopback, response!!["controlPort"] as Int)) }
        }

        fun feedbackEntry(): Map<*, *> = (engine.onFeedback(session)?.get("streams") as List<*>).single() as Map<*, *>

        /** The control port is read on its own thread; ask again until the line shows the packet. */
        fun feedbackLineContaining(expected: String): String {
            val deadline = System.nanoTime() + 3_000_000_000L
            while (true) {
                feedbackEntry()
                val line = diagnostics.last()
                if (line.contains(" $expected")) return line
                if (System.nanoTime() >= deadline) fail("the feedback line never showed $expected: $line")
                Thread.sleep(10)
            }
        }

        fun close() {
            engine.onSessionClosed(session)
            session.close()
            phone?.close()
        }
    }

    /** The phone's side of the timing port: answers each request with its own clock (type 211). */
    private class PhoneTimingPort {
        private val socket = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 100 }
        private val running = AtomicBoolean(true)
        val port: Int get() = socket.localPort

        /** The phone's clock reading for a moment on the receiver's monotonic clock. */
        fun at(receiverNs: Long): Long = receiverNs + PHONE_AHEAD_NS

        init {
            Thread({
                val buffer = ByteArray(64)
                while (running.get()) {
                    val request = DatagramPacket(buffer, buffer.size)
                    try { socket.receive(request) } catch (_: SocketTimeoutException) { continue } catch (_: Exception) { return@Thread }
                    if (request.length < 32 || (buffer[1].toInt() and 0xff) != 210) continue
                    val answer = ByteArray(32)
                    answer[0] = 0x80.toByte(); answer[1] = 211.toByte(); answer[3] = 7
                    buffer.copyInto(answer, 8, 24, 32)
                    val now = ntp(at(System.nanoTime()))
                    now.copyInto(answer, 16); now.copyInto(answer, 24)
                    try { socket.send(DatagramPacket(answer, answer.size, request.address, request.port)) } catch (_: Exception) { return@Thread }
                }
            }, "test-phone-timing").apply { isDaemon = true; start() }
        }

        fun close() {
            running.set(false)
            socket.close()
        }
    }

    private companion object {
        /** An arbitrary phone clock, far from both the wall clock and the receiver's monotonic clock. */
        const val PHONE_AHEAD_NS = 5_000_000_000_000L

        fun ntp(ns: Long): ByteArray {
            val seconds = ns / 1_000_000_000L
            val fraction = ((ns % 1_000_000_000L) shl 32) / 1_000_000_000L
            return ByteArray(8).also { u32(it, 0, seconds); u32(it, 4, fraction) }
        }

        fun timeSync(rtp: Long, phoneNs: Long, second: Long): ByteArray = ByteArray(20).also {
            it[0] = 0x90.toByte(); it[1] = 0xd4.toByte(); it[3] = 7
            u32(it, 4, rtp)
            ntp(phoneNs).copyInto(it, 8)
            u32(it, 16, second)
        }

        fun u32(target: ByteArray, offset: Int, value: Long) {
            for (index in 0 until 4) target[offset + index] = (value ushr (24 - 8 * index)).toByte()
        }
    }
}
