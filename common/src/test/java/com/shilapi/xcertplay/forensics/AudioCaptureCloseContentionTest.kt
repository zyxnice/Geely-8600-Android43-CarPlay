package com.shilapi.xcertplay.forensics

import android.content.Context
import android.os.Environment
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayCrypto
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.airplay.MediaSink
import com.shilapi.xcertplay.airplay.MicrophoneCounters
import com.shilapi.xcertplay.airplay.MicrophonePacketizer
import com.shilapi.xcertplay.airplay.PairingStore
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.ShadowStatFs

/**
 * Native review P3-2: closing an audio capture on the media threads while the forensics worker is inside a
 * budget scan. Driven through the production chain: `CarPlayMediaEngine.onAudio` (SETUP), real encrypted
 * RTP datagrams received by the real `airplay-audio-rx` thread, the 512-packet limit, `onTeardown`, the
 * real runtime's capture provider, Store and external outputs. Only the DURATION of one history scan is
 * arranged (a producer whose scan waits), as a slow disk would.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AudioCaptureCloseContentionTest {
    private lateinit var app: Context
    private lateinit var base: File
    private lateinit var captures: File
    private val received = ConcurrentHashMap<AudioStreamId, AtomicInteger>()
    private val sink = object : MediaSink {
        override fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {
            received.getOrPut(id) { AtomicInteger() }.incrementAndGet()
        }
    }
    private val secret = ByteArray(32) { (it * 7 + 1).toByte() }
    private val scanIsSlow = AtomicBoolean(false)
    private val scanEntered = CountDownLatch(1)
    private val scanMayFinish = CountDownLatch(1)
    private val control = Executors.newSingleThreadExecutor()
    private var session: AirPlaySession? = null
    private var engine: CarPlayMediaEngine? = null
    private val streams = ArrayList<Stream>()

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        ShadowStatFs.registerStats(app.filesDir, 4_000_000, 2_000_000, 2_000_000)
        File(app.filesDir, "logs").mkdirs()
        base = Files.createTempDirectory("capture-close").toFile().canonicalFile
        val volume = File(base, "sdcard").apply { mkdirs() }
        ShadowStatFs.registerStats(base, 4_000_000, 2_000_000, 2_000_000)
        ShadowEnvironment.setExternalStorageDirectory(volume.toPath())
        ShadowEnvironment.setExternalStoragePublicDirectory(File(volume, "Android/data/diplay/files").apply { mkdirs() }.toPath())
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
        // The app's external directory, as on the vehicle. (On this Mac the internal one sits behind the /var
        // symlink, which the production ancestor check rightly refuses.)
        captures = File(app.getExternalFilesDir(null)!!.canonicalFile, LegacyProducers.AUDIO_CAPTURE_DIRECTORY).apply { deleteRecursively() }
    }

    @After fun tearDown() {
        scanMayFinish.countDown()
        control.shutdownNow()
        control.awaitTermination(5, TimeUnit.SECONDS)
        streams.forEach { runCatching { it.close() } } // also when an assertion failed half way
        runCatching { session?.let { engine?.onSessionClosed(it) } }
        runCatching { session?.close() }
        ForensicsRuntime.stop()
        await("runtime exit") { !ForensicsRuntime.ownerPresent() }
        base.deleteRecursively()
        captures.deleteRecursively()
    }

    private fun newSession(): AirPlaySession {
        val created = AirPlaySession(
            socket = Socket(),
            config = AirPlayConfig(deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                sourceVersion = "1.0", main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480)),
            identity = AirPlayIdentity.generate(), pairings = PairingStore(), mfi = null,
            listener = object : AirPlaySessionListener {}, media = object : AirPlayMediaHandler {},
        )
        val verify = AirPlaySession::class.java.getDeclaredField("pairVerify").apply { isAccessible = true }.get(created)
        verify.javaClass.getDeclaredField("sharedSecret").apply { isAccessible = true }.set(verify, secret)
        return created
    }

    /** One audio stream as the phone sets it up, with a sender for valid encrypted RTP datagrams. */
    private inner class Stream(val type: Int, val audioType: String, private val connectionId: Long) {
        val id = AudioStreamId(type, audioType)
        private val key = AirPlayCrypto.hkdfSha512(secret, "DataStream-Salt$connectionId".toByteArray(Charsets.US_ASCII),
            "DataStream-Output-Encryption-Key".toByteArray(Charsets.US_ASCII), 32)
        private val counters = MicrophoneCounters(timestamp = 1024)
        private val socket = DatagramSocket()
        private var port = 0
        var sent = 0; private set
        init { streams += this }

        fun setup() {
            val response = engine!!.onAudio(session!!, type, mapOf("audioType" to audioType, "audioFormat" to 0x8000L, "streamConnectionID" to connectionId))
            assertNotNull("SETUP answered", response)
            port = response!!["dataPort"] as Int
        }

        /** Sends [count] datagrams, waiting for the receiver now and then so loopback never overflows. */
        fun send(count: Int, awaitDelivery: Boolean = true) {
            repeat(count) {
                val packet = MicrophonePacketizer.sealPacket(key, type, counters, ByteArray(8), 1024)
                socket.send(DatagramPacket(packet, packet.size, InetAddress.getByName("127.0.0.1"), port))
                sent++
                if (awaitDelivery && sent % 32 == 0) await("delivery of $sent to $id") { delivered() >= sent }
            }
            if (awaitDelivery) await("delivery of $sent to $id") { delivered() >= sent }
        }

        fun delivered() = received[id]?.get() ?: 0
        fun close() = socket.close()
    }

    private fun captureFiles() = captures.listFiles().orEmpty().filter { it.name.endsWith(".xcap") }
    private fun outputs(runtime: ForensicsRuntime) = runtime.capabilities().getString("externalOutputs")

    /** From now on the next history scan of the Store takes as long as the test holds it. */
    private fun armSlowScan(store: ForensicsStore) {
        val field = ForensicsStore::class.java.getDeclaredField("producers").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") val existing = field.get(store) as List<ExternalProducer>
        field.set(store, existing + ExternalProducer("slow-history", emptyList(), { 0L }, "controlled_duration", {
            if (scanIsSlow.compareAndSet(true, false)) { scanEntered.countDown(); scanMayFinish.await(20, TimeUnit.SECONDS) }
            0L
        }))
    }

    @Test fun mediaThreadsNeverWaitForABudgetScanWhenACaptureCloses() {
        val runtime = ForensicsRuntime.start(app)!!
        await("runtime running") { runtime.startupStatus == "RUNNING" }
        val store = runtime.storeForTest!!
        session = newSession()
        engine = CarPlayMediaEngine(sink, audioCaptureDirectory = captures, audioCaptureOutputProvider = runtime.audioCaptureProvider())

        val music = Stream(102, "media", 42)
        val guidance = Stream(100, "default", 43)
        music.setup()
        guidance.setup()
        await("both captures admitted") { captureFiles().size == 2 }
        music.send(500)      // twelve packets short of the 512-packet capture limit
        guidance.send(8)
        val chargedWithTwoCaptures = store.chargedBytes()

        // A third stream is set up; its admission is the worker's budget scan, and that scan is slow.
        armSlowScan(store)
        scanIsSlow.set(true)
        val siri = Stream(100, "speechrecognition", 44)
        siri.setup()
        assertTrue("the worker is inside the admission scan", scanEntered.await(5, TimeUnit.SECONDS))

        // 1) The audio receive thread reaches the packet limit and closes its capture during that scan.
        music.send(40, awaitDelivery = false)
        val limitDelivered = awaitOrNull(3_000) { music.delivered() >= music.sent }
        val deliveredDuringScan = music.delivered()
        // 2) The control thread tears a stream down during that scan.
        val teardown = control.submit { engine!!.onTeardown(session!!, 100) }
        val teardownReturned = runCatching { teardown.get(3, TimeUnit.SECONDS) }.isSuccess
        val stillScanning = scanMayFinish.count == 1L

        scanMayFinish.countDown() // the slow scan ends; whatever waited is released
        await("music delivery after the scan") { music.delivered() >= music.sent }
        runCatching { teardown.get(10, TimeUnit.SECONDS) }

        assertTrue("the scan was still running while the closes were measured", stillScanning)
        assertTrue("media threads waited for the budget scan: receive thread delivered $deliveredDuringScan of ${music.sent} " +
            "packets within 3 s of reaching the capture limit; TEARDOWN returned within 3 s = $teardownReturned",
            limitDelivered && teardownReturned)

        // Nothing is lost by not waiting: the capture is complete, and its promise is released by the worker.
        val full = captureFiles().maxByOrNull { it.length() }!!
        assertEquals("512 records of 12+8+16+8 wire bytes and 12+8 RTP bytes each", 512, records(full))
        engine!!.onTeardown(session!!, 102)
        await("all capture writers closed and released: ${outputs(runtime)}") { outputs(runtime).contains("writers=0 promised=0") }
        await("the Store no longer holds the capture promises") { store.chargedBytes() <= chargedWithTwoCaptures }
    }

    @Test fun repeatedSetupAndTeardownLeaveNoWriterOrPromiseBehind() {
        val runtime = ForensicsRuntime.start(app)!!
        await("runtime running") { runtime.startupStatus == "RUNNING" }
        val store = runtime.storeForTest!!
        session = newSession()
        engine = CarPlayMediaEngine(sink, audioCaptureDirectory = captures, audioCaptureOutputProvider = runtime.audioCaptureProvider())
        val before = store.chargedBytes()
        val stream = Stream(102, "media", 42)
        repeat(6) { round ->
            stream.setup() // the same stream key: replaces and closes the previous capture
            await("capture $round admitted") { captureFiles().size == round + 1 }
            stream.send(20)
        }
        engine!!.onTeardown(session!!, 102)
        await("writers released: ${outputs(runtime)}") { outputs(runtime).contains("writers=0 promised=0") }
        // Six files stay on disk (never deleted) and are charged by their actual size; no promise remains.
        val files = captureFiles()
        assertEquals(6, files.size)
        val actual = files.sumOf { maxOf(4096L, (it.length() + 4095) / 4096 * 4096) } + 4096
        await("only actual bytes stay charged") { store.chargedBytes() == before + actual }
    }

    /** Record count of a capture file, by its documented format. */
    private fun records(file: File): Int {
        java.io.DataInputStream(file.inputStream().buffered()).use { input ->
            input.skipBytes(8 + 4 + 4 + 8)
            var count = 0
            while (true) {
                val wire = try { input.readInt() } catch (_: java.io.EOFException) { return count }
                val rtp = input.readInt(); input.readInt(); input.readLong()
                val error = input.readInt()
                input.skipBytes(wire + maxOf(rtp, 0) + error)
                count++
            }
        }
    }

    private fun awaitOrNull(millis: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + millis * 1_000_000
        while (!condition()) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(10)
        }
        return true
    }

    private fun await(what: String, condition: () -> Boolean) {
        if (!awaitOrNull(20_000, condition)) throw AssertionError("not reached within 20 s: $what")
    }
}
