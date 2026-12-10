package com.shilapi.xcertplay.airplay

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A raw control-packet line is only evidence for a feedback line if both can be tied to the same
 * stream. Streams of one type can coexist under different audio types, a stream can be replaced
 * while its old reader is still finishing, and the control port accepts datagrams from any sender.
 * So each raw line has to say which stream instance read it, on which local port, and from whom,
 * and the feedback line has to carry the same stream key.
 *
 * Real SETUP handler and real UDP ports; the phone is played by the test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayAudioControlOriginTest {
    @Test fun rawControlLineAndFeedbackLineNameTheSameStream() {
        val fixture = Fixture()
        try {
            val stream = fixture.setup(102, "media", connectionId = 42)
            fixture.startPlayback(stream, connectionId = 42)
            val sender = DatagramSocket(0, fixture.loopback)
            val raw = sender.use {
                it.send(DatagramPacket(ANNOUNCEMENT, ANNOUNCEMENT.size, fixture.loopback, stream.controlPort))
                fixture.rawLine { line -> field(line, "streamConnectionID") == "42" } to it.localPort
            }
            val (line, senderPort) = raw
            assertTrue(line, line.startsWith("Audio control type=102 "))
            assertEquals("media", field(line, "audioType"))
            assertEquals(stream.controlPort.toString(), field(line, "localControlPort"))
            assertEquals("127.0.0.1:$senderPort", field(line, "from"))
            assertEquals("212", field(line, "payloadType"))

            val feedback = fixture.feedbackLine()
            assertEquals("42", field(feedback, "streamConnectionID"))
            assertEquals("raw line: $line\nfeedback line: $feedback", field(line, "audioStream"), field(feedback, "audioStream"))
        } finally {
            fixture.close()
        }
    }

    @Test fun twoStreamsOfOneTypeEachSignTheirOwnPackets() {
        val fixture = Fixture()
        try {
            val main = fixture.setup(100, "default", connectionId = 7)
            val alert = fixture.setup(100, "alert", connectionId = 8)
            DatagramSocket(0, fixture.loopback).use {
                it.send(DatagramPacket(ANNOUNCEMENT, ANNOUNCEMENT.size, fixture.loopback, alert.controlPort))
                it.send(DatagramPacket(ANNOUNCEMENT, ANNOUNCEMENT.size, fixture.loopback, main.controlPort))
            }
            val fromAlert = fixture.rawLine { field(it, "localControlPort") == alert.controlPort.toString() }
            val fromMain = fixture.rawLine { field(it, "localControlPort") == main.controlPort.toString() }
            assertEquals("alert", field(fromAlert, "audioType"))
            assertEquals("8", field(fromAlert, "streamConnectionID"))
            assertEquals("default", field(fromMain, "audioType"))
            assertEquals("7", field(fromMain, "streamConnectionID"))
            assertNotEquals(field(fromMain, "audioStream"), field(fromAlert, "audioStream"))
        } finally {
            fixture.close()
        }
    }

    @Test fun aReplacementStreamIsADifferentStreamInBothLines() {
        val fixture = Fixture()
        try {
            val first = fixture.setup(102, "media", connectionId = 42)
            DatagramSocket(0, fixture.loopback).use {
                it.send(DatagramPacket(ANNOUNCEMENT, ANNOUNCEMENT.size, fixture.loopback, first.controlPort))
            }
            val before = fixture.rawLine { field(it, "streamConnectionID") == "42" }

            val second = fixture.setup(102, "media", connectionId = 43)
            fixture.startPlayback(second, connectionId = 43)
            DatagramSocket(0, fixture.loopback).use {
                it.send(DatagramPacket(ANNOUNCEMENT, ANNOUNCEMENT.size, fixture.loopback, second.controlPort))
            }
            val after = fixture.rawLine { field(it, "streamConnectionID") == "43" }
            // Whatever the old reader still logs keeps the old key; the new stream never reuses it.
            assertNotEquals(field(before, "audioStream"), field(after, "audioStream"))
            assertEquals(field(after, "audioStream"), field(fixture.feedbackLine(), "audioStream"))
        } finally {
            fixture.close()
        }
    }

    @Test fun aDatagramFromAnotherSenderIsReadAsBeforeButShowsWhereItCameFrom() {
        val fixture = Fixture()
        try {
            val stream = fixture.setup(102, "media", connectionId = 42)
            val phone = DatagramSocket(0, fixture.loopback)
            val stranger = DatagramSocket(0, fixture.loopback)
            try {
                phone.send(DatagramPacket(ANNOUNCEMENT, ANNOUNCEMENT.size, fixture.loopback, stream.controlPort))
                stranger.send(DatagramPacket(ANNOUNCEMENT, ANNOUNCEMENT.size, fixture.loopback, stream.controlPort))
                val fromPhone = fixture.rawLine { field(it, "from") == "127.0.0.1:${phone.localPort}" }
                val fromStranger = fixture.rawLine { field(it, "from") == "127.0.0.1:${stranger.localPort}" }
                // Not filtered: the receive rule is unchanged, the line only records the origin.
                assertEquals(field(fromPhone, "audioStream"), field(fromStranger, "audioStream"))
                assertEquals(setOf("1", "2"), setOf(field(fromPhone, "seen"), field(fromStranger, "seen")))
            } finally {
                phone.close()
                stranger.close()
            }
        } finally {
            fixture.close()
        }
    }

    private class Stream(val dataPort: Int, val controlPort: Int)

    private class Fixture {
        val loopback: InetAddress = InetAddress.getByName("127.0.0.1")
        private val debug = CopyOnWriteArrayList<String>()
        private val feedback = CopyOnWriteArrayList<String>()
        @Volatile private var arrived = CountDownLatch(1)
        private val engine = CarPlayMediaEngine(object : MediaSink {
            override fun audioPlaybackPositionSource(id: AudioStreamId): () -> AudioPlaybackPosition? =
                { AudioPlaybackPosition(52_000L, 59_680L, System.nanoTime(), "origin-test", 7680, "platform:160ms") }
            override fun onAudioFeedbackDiagnostic(message: String) { feedback += message }
            override fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) = arrived.countDown()
        })
        private val session = AirPlaySession(
            socket = Socket(),
            config = AirPlayConfig(
                deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                sourceVersion = "1.0", main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
            ),
            identity = AirPlayIdentity.generate(), pairings = PairingStore(), mfi = null,
            listener = object : AirPlaySessionListener {
                override fun onDebugLog(message: String) { debug += message }
            },
            media = object : AirPlayMediaHandler {},
        ).also { created ->
            val secret = ByteArray(32).also(SecureRandom()::nextBytes)
            created.pairVerify.javaClass.getDeclaredField("sharedSecret").apply { isAccessible = true }
                .set(created.pairVerify, secret)
        }

        fun setup(type: Int, audioType: String, connectionId: Long): Stream {
            val accepted = engine.onAudio(session, type, mapOf("audioType" to audioType, "audioFormat" to 0x800000L,
                "streamConnectionID" to connectionId, "audioLatencyMs" to 1000L, "controlPort" to 56760L))!!
            return Stream(accepted["dataPort"] as Int, accepted["controlPort"] as Int)
        }

        /** One real encrypted RTP packet, so the stream has a playback position to report. */
        fun startPlayback(stream: Stream, connectionId: Long) {
            arrived = CountDownLatch(1)
            val key = AirPlayCrypto.hkdfSha512(session.sharedSecret!!, "DataStream-Salt$connectionId".toByteArray(),
                "DataStream-Output-Encryption-Key".toByteArray(), 32)
            val packet = MicrophonePacketizer.sealPacket(key, 102, MicrophoneCounters(timestamp = 3072), ByteArray(8), 1024)
            DatagramSocket().use { it.send(DatagramPacket(packet, packet.size, loopback, stream.dataPort)) }
            assertTrue("The RTP packet did not reach the media sink", arrived.await(3, TimeUnit.SECONDS))
        }

        /** The control port is read on its own thread; wait for the raw line that [matches]. */
        fun rawLine(matches: (String) -> Boolean): String {
            val deadline = System.nanoTime() + 3_000_000_000L
            while (true) {
                val lines = debug.filter { it.startsWith("Audio control ") && it.contains("event=control_packet") }
                lines.firstOrNull { line -> runCatching { matches(line) }.getOrDefault(false) }?.let { return it }
                if (System.nanoTime() >= deadline) fail("no matching raw control line among: $lines")
                Thread.sleep(10)
            }
        }

        fun feedbackLine(): String {
            engine.onFeedback(session)
            return feedback.last()
        }

        fun close() {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    private companion object {
        /** Payload type 212, 20 bytes, as public AirPlay receivers read it. */
        val ANNOUNCEMENT = ByteArray(20).also { it[0] = 0x90.toByte(); it[1] = 0xd4.toByte(); it[3] = 7; it[7] = 1; it[11] = 1 }

        fun field(line: String, name: String): String =
            Regex("(?:^| )$name=(\\S+)").find(line)?.groupValues?.get(1) ?: throw AssertionError("no $name in: $line")
    }
}
