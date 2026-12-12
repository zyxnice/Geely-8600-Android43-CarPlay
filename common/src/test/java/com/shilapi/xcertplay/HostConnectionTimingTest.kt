package com.shilapi.xcertplay

import android.view.Surface
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.orchestration.ConnectionTimeline
import com.shilapi.xcertplay.orchestration.ConnectionTimeline.Outcome
import com.shilapi.xcertplay.orchestration.ConnectionTimeline.Trigger
import java.io.Closeable
import java.io.File
import java.util.concurrent.ExecutorService
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.util.concurrent.PausedExecutorService
import org.robolectric.annotation.Config

/** The host's own wiring: where a request opens a record, and which connection that record belongs to. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class HostConnectionTimingTest {
    private lateinit var activity: CarPlayHostActivity

    private fun field(name: String) = activity.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun pending() = field("pendingTiming").get(activity) as ConnectionTimeline.Attempt?
    private fun begin(trigger: Trigger) {
        activity.javaClass.getDeclaredMethod("beginConnectionTiming", Trigger::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(activity, trigger, false)
    }
    private fun stored(attempt: ConnectionTimeline.Attempt): List<String> {
        assertTrue(ConnectionTimingLog.awaitIdle(5_000))
        return File(activity.filesDir, "logs/diplay.log").readLines().filter { it.contains(" CONNECTION_TIMING attempt=${attempt.id} ") }
    }

    @Before fun prepare() {
        activity = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        activity.javaClass.getDeclaredMethod("initializeSessionLog").apply { isAccessible = true }.invoke(activity)
    }

    @After fun cleanup() {
        assertTrue(ConnectionTimingLog.awaitIdle(5_000))
        ConnectionTimingLog.attach(null)
        (field("sessionLog").get(activity) as Closeable).close()
        for (name in listOf("teardownExecutor", "airPlayCommandExecutor")) (field(name).get(activity) as ExecutorService).shutdownNow()
    }

    @Test fun aRequestOpensARecordInTheSessionLogAndANewerRequestClosesItAsSuperseded() {
        field("restartGeneration").set(activity, 4)
        begin(Trigger.USER)
        val first = pending()!!
        begin(Trigger.USER_RETRY)
        val second = pending()!!
        assertNotSame(first, second)
        assertEquals(Outcome.SUPERSEDED, first.endedAs)
        assertTrue(second.isOpen)

        val firstLines = stored(first)
        assertTrue(firstLines.first().contains(" gen=4 event=request tMs=0 trigger=user transport="))
        assertEquals(1, firstLines.count { it.contains(" summary=end outcome=superseded ") })
        assertTrue(stored(second).single().contains(" event=request tMs=0 trigger=user_retry "))
        second.end(Outcome.CANCELLED)
    }

    @Test fun returningToTheHomeBeforeAControllerExistsClosesTheRequestAsCancelled() {
        begin(Trigger.AUTO_START)
        val attempt = pending()!!
        activity.javaClass.getDeclaredMethod("showHostHome").apply { isAccessible = true }.invoke(activity)
        assertNull(pending())
        assertEquals(Outcome.CANCELLED, attempt.endedAs)
        val lines = stored(attempt)
        assertEquals(1, lines.count { it.contains(" summary=end outcome=cancelled ") && it.contains(" trigger=auto_start ") })
        assertTrue(lines.none { it.contains("firstFrameMs=") })
    }

    /**
     * The comparison marker restores the one-second pace of the vendor Bluetooth backend for the next
     * connection, and only when that backend is the one in use. Read from the app's private files.
     */
    @Test fun theVendorPollingComparisonMarkerReachesTheRuntimeConfigOnlyWithTheVendorBackend() {
        fun legacyPolling() = (activity.javaClass.getDeclaredMethod("createRuntimeConfig").apply { isAccessible = true }
            .invoke(activity) as CarPlayRuntimeConfig).anwLegacyConnectPolling
        val marker = File(activity.filesDir, "anw-connect-poll-1s.enabled")
        field("airPlayIdentity").set(activity, AirPlayIdentity.generate()) // onCreate did not run in this fixture
        try {
            field("geelyBluetoothEnabled").set(activity, true)
            assertFalse("default: the quarter-second early queries", legacyPolling())
            marker.writeText("")
            assertTrue(legacyPolling())
            field("geelyBluetoothEnabled").set(activity, false)
            assertFalse("the standard backend has no polling to restore", legacyPolling())
        } finally {
            marker.delete()
        }
    }

    /**
     * A restart ends the running connection's record and opens the next one. The next record belongs to the
     * controller the restart will create, so it carries that controller's generation, not the one being
     * torn down. The teardown worker is held: nothing is started.
     */
    @Test fun aRestartsRecordCarriesTheGenerationOfTheControllerItWillStart() {
        field("restartGeneration").set(activity, 4)
        val running = ConnectionTimingLog.timeline.begin(Trigger.USER, "usb", 4)
        val current = CarPlayController(activity,
            CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL, identification = Iap2IdentificationConfig(
                name = "test", modelIdentifier = "test", manufacturer = "test", serialNumber = "test",
                firmwareVersion = "1", hardwareVersion = "1", carPlayUsbInterfaceNumber = 3)),
            AirPlayConfig(deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                sourceVersion = "1", main = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 990)),
            AirPlayIdentity.generate(), PairingStore(), object : AirPlaySessionListener {},
            object : AirPlayMediaHandler {}, {}, connectionTiming = running)
        val sink = AndroidMediaSink()
        (field("teardownExecutor").get(activity) as ExecutorService).shutdownNow()
        field("teardownExecutor").set(activity, PausedExecutorService())
        try {
            field("controller").set(activity, current)
            field("sink").set(activity, sink)
            CarPlayBackgroundSession.store(current, sink, 1920, 990, activity,
                CarPlaySessionDisplay(1920, 990, Surface.ROTATION_0, true, true, 1920, 990),
                CarPlayBackgroundSession.Target(false, null, null)) {}
            val size = activity.javaClass.declaredClasses.first { it.simpleName == "DisplaySize" }
                .declaredConstructors.first { it.parameterTypes.size == 2 }.apply { isAccessible = true }.newInstance(1920, 990)
            field("activeDisplaySize").set(activity, size)

            activity.javaClass.getDeclaredMethod("restartCarPlay", String::class.java, Trigger::class.java)
                .apply { isAccessible = true }.invoke(activity, "test: user asked to connect again", Trigger.USER_RETRY)

            assertEquals(Outcome.RESTARTED, running.endedAs)
            val next = pending()!!
            assertTrue(next.isOpen)
            val generation = field("restartGeneration").getInt(activity)
            assertEquals("the restart moved to the next generation", 5, generation)
            assertTrue(stored(running).single { it.contains(" summary=end ") }.contains(" gen=4 summary=end outcome=restarted "))
            val recorded = stored(next)
            val request = recorded.single { it.contains(" event=request ") }
            assertEquals(1, recorded.count { it.contains(" event=display_size_ready ") })
            assertTrue(request, request.contains(" parent=${running.id}"))
            assertTrue(request, request.contains(" gen=$generation event=request tMs=0 trigger=user_retry "))
            next.end(Outcome.CANCELLED)
        } finally {
            current.close()
            assertTrue(current.awaitClosed(2000))
            sink.close()
            field("controller").set(activity, null)
            field("sink").set(activity, null)
            CarPlayBackgroundSession::class.java.getDeclaredField("pendingClose").apply { isAccessible = true }
                .set(CarPlayBackgroundSession, null)
            CarPlayBackgroundSession.clear()
        }
    }
}
