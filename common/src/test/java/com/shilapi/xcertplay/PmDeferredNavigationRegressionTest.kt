package com.shilapi.xcertplay

import android.content.Intent
import android.view.Surface
import com.shilapi.xcertplay.airplay.*
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import java.util.concurrent.ExecutorService
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Actual home Activity navigation with real, never-started controllers and synthetic renderer-ready
 * input. No iPhone, transport, ADB, network, hardware decoder or real credentials are used. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class PmDeferredNavigationRegressionTest {
    private lateinit var activity: DiPlayActivity
    private val controllers = mutableListOf<CarPlayController>()
    private val sinks = mutableListOf<AndroidMediaSink>()

    @Before fun prepare() {
        CarPlayBackgroundSession.clear()
        activity = Robolectric.buildActivity(DiPlayActivity::class.java).get()
        set("activityResumed", true)
    }

    @After fun cleanup() {
        CarPlayBackgroundSession.clear()
        controllers.forEach { it.close(); assertTrue(it.awaitClosed(2000)) }
        sinks.forEach { it.close() }
        (activity.javaClass.getDeclaredField("setupExecutor").apply { isAccessible = true }
            .get(activity) as ExecutorService).shutdownNow()
    }

    @Test fun settingsCloseEntersCurrentReadyProjectionOnce() {
        installSession(ready = true)
        set("page", "settings"); update()
        assertNull(shadowOf(activity).nextStartedActivity)
        set("page", "home"); update()
        assertEquals(CarPlayHostActivity::class.java.name, shadowOf(activity).nextStartedActivity?.component?.className)
        update()
        assertNull("consumed deferred entry must not repeat", shadowOf(activity).nextStartedActivity)
    }

    @Test fun pausedHomeMustNotForegroundProjectionOnAReadyRefresh() {
        installSession(ready = true)
        set("page", "settings"); update()
        set("page", "home")
        set("activityResumed", false)
        update()
        assertNull("paused/background home must not steal foreground", shadowOf(activity).nextStartedActivity)
    }

    @Test fun explicitHomeWithoutSettingsRequestDoesNotAutoEnter() {
        installSession(ready = true)
        set("page", "home"); update()
        assertNull("manual home must stay home even with ready video", shadowOf(activity).nextStartedActivity)
    }

    @Test fun explicitManualHomeIntentInvalidatesAnEarlierSettingsRequest() {
        installSession(ready = true)
        set("page", "settings"); update()
        activity.javaClass.getDeclaredMethod("onNewIntent", Intent::class.java).apply { isAccessible = true }
            .invoke(activity, Intent(activity, DiPlayActivity::class.java).putExtra("page", "home"))
        assertNull("an explicit manual-home route must invalidate old settings reentry", shadowOf(activity).nextStartedActivity)
    }

    @Test fun replacingTheSessionBetweenRefreshesInvalidatesTheOldDeferredRequest() {
        installSession(ready = false)
        set("page", "settings"); update()
        // The old session stops and a different one is installed before the next UI refresh.
        CarPlayBackgroundSession.clear()
        installSession(ready = true)
        set("page", "home"); update()
        assertNull("an old deferred request must not enter a different session", shadowOf(activity).nextStartedActivity)
    }

    private fun update() = activity.javaClass.getDeclaredMethod("updateDeferredCarPlayReentry")
        .apply { isAccessible = true }.invoke(activity)

    private fun set(name: String, value: Any) = activity.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.set(activity, value)

    private fun installSession(ready: Boolean) {
        val current = CarPlayController(activity,
            CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL, identification = Iap2IdentificationConfig(
                name = "test", modelIdentifier = "test", manufacturer = "test", serialNumber = "test",
                firmwareVersion = "1", hardwareVersion = "1", carPlayUsbInterfaceNumber = 3)),
            AirPlayConfig(deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                sourceVersion = "1", main = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 720)),
            AirPlayIdentity.generate(), PairingStore(), object : AirPlaySessionListener {},
            object : AirPlayMediaHandler {}, {})
        controllers.add(current)
        val sink = AndroidMediaSink()
        sinks.add(sink)
        sink.onScreenStreamActive(110, true)
        if (ready) {
            // Renderer is an external input to this navigation test. Its actual output callback and
            // lifecycle are independently covered by PmMainVideoReadinessRegressionTest.
            sink.javaClass.getDeclaredMethod("notifyMainPictureRendered", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(sink, 1)
        }
        CarPlayBackgroundSession.store(current, sink, 1920, 720, Any(),
            CarPlaySessionDisplay(1920, 720, Surface.ROTATION_0, true, true, 1920, 720),
            CarPlayBackgroundSession.Target(false, null, null)) {}
    }
}
