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
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real ready input exercises the launcher Host; a missing frame must not mask lifecycle bugs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class PmHostReadyLifecycleRegressionTest {
    private lateinit var lifecycle: ActivityController<CarPlayHostActivity>
    private lateinit var activity: CarPlayHostActivity
    private lateinit var sink: AndroidMediaSink
    private var controller: CarPlayController? = null

    @Before fun prepare() {
        CarPlayBackgroundSession.clear()
        // This Windows host has no BYD HUD service. Keep that external binder absent rather than returning null.
        shadowOf(RuntimeEnvironment.getApplication())
            .declareComponentUnbindable(android.content.ComponentName(
                "com.ts.car.someip.service", "com.ts.car.someip.service.manager.SomeIpServerService"))
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }
            .setBoolean(DiPlayBootstrap, true)
        lifecycle = Robolectric.buildActivity(CarPlayHostActivity::class.java, Intent())
        activity = lifecycle.create().start().resume().visible().get()
        sink = AndroidMediaSink()
        sink.onScreenStreamActive(110, true)
        sink.javaClass.getDeclaredMethod("notifyMainPictureRendered", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(sink, 1)
        set("sink", sink)
        set("homeIdle", false)
        assertTrue("positive control: current MAIN really ready", sink.mainVideoReady())
        assertTrue("positive control: eligible foreground reveals", reveals())
    }

    @After fun cleanup() {
        set("sink", null)
        controller?.let { it.close(); it.awaitClosed(2000) }
        sink.close()
        lifecycle.close()
        CarPlayBackgroundSession.clear()
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }
            .setBoolean(DiPlayBootstrap, false)
    }

    @Test fun pausedHostCannotRevealEvenWhenCurrentMainIsReady() {
        lifecycle.pause()
        assertFalse("a ready decoder cannot authorize a background UI reveal", reveals())
        lifecycle.resume()
        assertTrue("foreground restores an eligible ready projection", reveals())
    }

    @Test fun settingsAndManualHomeSuppressAnActuallyReadyPicture() {
        set("menuOpen", true)
        assertFalse("settings edit holds the home", reveals())
        set("menuOpen", false)
        assertTrue("closing settings allows the same current ready picture", reveals())
        set("userHoldingHome", true)
        assertFalse("manual home wins over actual decoder readiness", reveals())
    }

    @Test fun replacementMainSetupInvalidatesReadinessAtTheHostBoundary() {
        sink.onScreenStreamActive(110, true)
        assertFalse("replacement setup cannot reuse an old MAIN picture", reveals())
    }

    @Test fun openingTheRealSettingsRouteImmediatelyDefersReadyProjection() {
        CarPlayHostActivity::class.java.getDeclaredMethod("openSettingsMenu")
            .apply { isAccessible = true }.invoke(activity)
        assertFalse("opening settings must hold ready projection before the OS pause callback", reveals())
        val intent = shadowOf(activity).nextStartedActivity
        assertTrue("settings must return to its existing host", intent!!.getBooleanExtra(
            "com.shilapi.xcertplay.RETURN_TO_HOST", false))
    }

    @Test fun transportCannotChangeWhileThePreviousOwnerIsStillDraining() {
        val wirelessField = CarPlayHostActivity::class.java.getDeclaredField("wirelessEnabled")
            .apply { isAccessible = true }
        val previous = wirelessField.getBoolean(activity)
        set("handshakeResetInProgress", true)
        CarPlayHostActivity::class.java.getDeclaredMethod("switchHostTransport", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(activity, !previous)
        org.junit.Assert.assertEquals("transport remains unchanged until the old owner drains",
            previous, wirelessField.getBoolean(activity))
    }

    @Test fun disconnectKeepsThePersistentHostAndItsExecutorsReusable() {
        val current = CarPlayController(activity,
            CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL, identification = Iap2IdentificationConfig(
                name = "test", modelIdentifier = "test", manufacturer = "test", serialNumber = "test",
                firmwareVersion = "1", hardwareVersion = "1", carPlayUsbInterfaceNumber = 3)),
            AirPlayConfig(deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                sourceVersion = "1", main = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 720)),
            AirPlayIdentity.generate(), PairingStore(), object : AirPlaySessionListener {},
            object : AirPlayMediaHandler {}, {})
        controller = current
        CarPlayBackgroundSession.store(current, sink, 1920, 720, Any(),
            CarPlaySessionDisplay(1920, 720, Surface.ROTATION_0, true, true, 1920, 720),
            CarPlayBackgroundSession.Target(false, null, null)) {}
        // Adoption installs the actual production stop callback, not the seed callback above.
        CarPlayHostActivity::class.java.getDeclaredMethod("adoptBackgroundSession")
            .apply { isAccessible = true }.invoke(activity)
        val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
        CarPlayBackgroundSession.stop()
        assertFalse("disconnect must not finish the persistent home Activity", activity.isFinishing)
        val teardown = CarPlayHostActivity::class.java.getDeclaredField("teardownExecutor")
            .apply { isAccessible = true }.get(activity) as ExecutorService
        teardown.submit {}.get(3, TimeUnit.SECONDS)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse("normal disconnect must leave the executor reusable", teardown.isShutdown)
        assertFalse("a clean disconnect releases the session owner", CarPlayBackgroundSession.hasSession())
        assertTrue("the same home root remains attached",
            root === activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0))
    }

    private fun set(name: String, value: Any?) = CarPlayHostActivity::class.java
        .getDeclaredField(name).apply { isAccessible = true }.set(activity, value)

    private fun reveals(): Boolean = CarPlayHostActivity::class.java
        .getDeclaredMethod("shouldRevealProjection").apply { isAccessible = true }
        .invoke(activity) as Boolean
}
