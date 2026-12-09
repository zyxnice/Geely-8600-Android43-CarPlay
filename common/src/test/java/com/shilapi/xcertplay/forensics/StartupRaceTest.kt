package com.shilapi.xcertplay.forensics

import android.content.Context
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs

/**
 * S8 startup race (parent review): the runtime's disk/backend setup is held on a latch while a REAL
 * AirPlaySession accepts, reads and activates. The session must already have its probe and stage
 * events, and after setup completes the same serial's early events must reach the recorder.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class StartupRaceTest {
    private lateinit var app: Context
    private val cleanup = ArrayList<AutoCloseable>()

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        ShadowStatFs.registerStats(app.filesDir, 4_000_000, 2_000_000, 2_000_000)
        // The runtime starts its disk side only on a mounted shared volume (Robolectric defaults to "removed").
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageState(android.os.Environment.MEDIA_MOUNTED)
        File(app.filesDir, "logs").mkdirs()
    }

    @After fun tearDown() {
        cleanup.asReversed().forEach { runCatching { it.close() } }
        ForensicsRuntime.stop()
        await { !ForensicsRuntime.ownerPresent() }
    }

    private fun blockedBackends(entered: CountDownLatch, release: CountDownLatch) = object : PrivilegedBackends {
        override fun privileged(context: Context, store: ForensicsStore): PrivilegedEvidence? {
            entered.countDown()
            release.await(20, TimeUnit.SECONDS)
            return null
        }
        override fun capture(context: Context, store: ForensicsStore): ManagedCapture? = null
    }

    /** A real control session over loopback; returns the phone side. */
    private fun session(): Socket {
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).also { cleanup += it }
        val phone = Socket().also { cleanup += it }
        phone.connect(listener.localSocketAddress)
        val accepted = listener.accept()
        val session = AirPlaySession(
            socket = accepted,
            config = AirPlayConfig(
                deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                sourceVersion = "1.0", main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
            ),
            identity = AirPlayIdentity.generate(),
            pairings = PairingStore(),
            mfi = null,
            listener = object : AirPlaySessionListener {},
            media = object : AirPlayMediaHandler {},
        ).also { cleanup += it }
        session.start()
        phone.getOutputStream().apply { write("RECORD * RTSP/1.0\r\nCSeq: 1\r\nContent-Length: 0\r\n\r\n".toByteArray()); flush() }
        return phone
    }

    @Test fun aSessionAcceptedWhileSetupIsBlockedIsProbedAndItsEarlyEventsReachTheRecorder() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val runtime = ForensicsRuntime.start(app, blockedBackends(entered, release))!!
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertNotNull("hub installed synchronously at start, before any disk/backend work", ForensicsHub.current())

        session()
        await { ForensicsHub.openProbes().any { it.state().active && it.state().handlersCompleted >= 1 } }
        val probe = ForensicsHub.openProbes().single()
        assertEquals("STARTING", runtime.startupStatus)
        val early = ForensicsHub.current()!!.ring.snapshot().events.filter { it.session == probe.serial }
        assertTrue("stage events recorded during setup: ${early.size}", early.any { it.stage == ControlStage.HANDLER_EXIT })

        release.countDown()
        await { runtime.startupStatus == "RUNNING" }
        // RUNNING means setup-ready; wait for the actual consumer, not a scheduler timing gap.
        await { runtime.capabilities().getLong("earlySignalsReplayed") >= 1 }
        assertTrue(runtime.capabilities().getLong("earlySignalsReplayed") >= 1) // control_open of that session
        assertEquals(0L, runtime.capabilities().getLong("earlySignalsDropped"))
        assertTrue("the same probe is still the hub's", ForensicsHub.openProbes().any { it === probe })

        ForensicsHub.current()!!.sink.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, System.nanoTime(), probe.serial, "race"))
        val incidents = File(app.filesDir, "forensics/incidents")
        await { File(incidents.listFiles()?.firstOrNull { it.name.startsWith(".tmp-incident-") } ?: File("/nonexistent"), "early/capabilities.json").isFile }
        ForensicsRuntime.stop()
        await { !ForensicsRuntime.ownerPresent() }
        val bundle = incidents.listFiles()!!.single { OwnedNames.incident.matches(it.name) }
        val stages = File(bundle, "early/control-stages.csv").readLines().filter { !it.startsWith("#") && !it.startsWith("sequence") }
        assertTrue("events of session ${probe.serial} from before setup completed are in the bundle",
            stages.any { it.split(',')[2] == probe.serial.toString() && it.split(',')[3] == ControlStage.name(ControlStage.HANDLER_EXIT) })
        assertTrue(File(bundle, "early/probes.txt").readText().contains("session=${probe.serial}"))
        assertTrue(File(bundle, "early/signals.csv").readText().contains("control_open,session=${probe.serial}"))
    }

    @Test fun aSessionThatEndsAndAGenerationStoppedDuringSetupAreBoundedAndReported() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val runtime = ForensicsRuntime.start(app, blockedBackends(entered, release))!!
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val phone = session()
        await { ForensicsHub.openProbes().isNotEmpty() }
        phone.close() // EOF while setup is blocked
        await { ForensicsHub.openProbes().isEmpty() }
        // Lifecycle barrier: the probe leaves the registry BEFORE its close and session-end facts are offered;
        // wait until the front really holds open + close + end (not a sleep), then stop.
        await { runtime.capabilities().getInt("earlySignalsPending") >= 3 }
        ForensicsRuntime.stop()
        release.countDown()
        await { !ForensicsRuntime.ownerPresent() }
        assertEquals("CANCELLED_DURING_SETUP;early_signals_dropped=" + (runtime.startupStatus.substringAfter("dropped=")), runtime.startupStatus)
        assertTrue("open/close/end were buffered and dropped with a count", runtime.startupStatus.substringAfter("dropped=").toLong() >= 3)
        assertTrue(runtime.capabilities().getLong("earlySignalsDropped") >= 3)
        assertNull(ForensicsHub.current())
    }

    /**
     * FINAL core review P1-3: A is stopping (its setup held), B is started: B's front exists at once. A real
     * session accepted now is B's from its first read and its early stages reach B's bundle after A exits.
     */
    @Test fun aSessionAcceptedWhileThePreviousGenerationIsStillFinishingBelongsToTheNextOne() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val a = ForensicsRuntime.start(app, blockedBackends(entered, release))!!
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        ForensicsRuntime.stop()
        val b = ForensicsRuntime.start(app, PrivilegedBackends.None)!!
        assertEquals("QUEUED_FRONT_READY", b.startupStatus)
        session()
        await { ForensicsHub.openProbes().any { it.state().active && it.state().handlersCompleted >= 1 } }
        val probe = ForensicsHub.openProbes().single()
        assertTrue("the new session's probe is owned by B", b.installationForTest!!.openProbes().any { it === probe })
        release.countDown()
        await { b.startupStatus == "RUNNING" }
        await { b.capabilities().getLong("earlySignalsReplayed") >= 1 }
        assertTrue(a.exited)
        assertTrue("B received the session's facts", b.capabilities().getLong("earlySignalsReplayed") >= 1)
        ForensicsHub.current()!!.sink.onTrigger(ForensicTrigger(TriggerKind.HANDLER_STALL, System.nanoTime(), probe.serial, "pending"))
        val incidents = File(app.filesDir, "forensics/incidents")
        await { File(incidents.listFiles()?.firstOrNull { it.name.startsWith(".tmp-incident-") } ?: File("/nonexistent"), "early/capabilities.json").isFile }
        ForensicsRuntime.stop()
        await { !ForensicsRuntime.ownerPresent() }
        val bundle = incidents.listFiles()!!.single { OwnedNames.incident.matches(it.name) }
        assertTrue(File(bundle, "early/signals.csv").readText().contains("control_open,session=${probe.serial}"))
        val stages = File(bundle, "early/control-stages.csv").readLines().filter { !it.startsWith("#") && !it.startsWith("sequence") }
        assertTrue(stages.any { it.split(',')[2] == probe.serial.toString() && it.split(',')[3] == ControlStage.name(ControlStage.HANDLER_EXIT) })
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("condition not reached")
            Thread.sleep(25)
        }
    }

    @Suppress("unused") private fun json(file: File) = JSONObject(file.readText())
}
