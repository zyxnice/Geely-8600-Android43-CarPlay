package com.shilapi.xcertplay

import android.content.Intent
import android.view.Surface
import com.shilapi.xcertplay.airplay.*
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.Iap2LocationProvider
import java.io.IOException
import java.util.concurrent.ExecutorService
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.util.concurrent.PausedExecutorService
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * REPRODUCTION (docs/aegis/work/2026-12-08-app-performance, D1), not the desired behaviour.
 *
 * Drives the production stopSessionInPlace / restartCarPlay / CarPlayBackgroundSession.stop / homeModel
 * with a real CarPlayController whose teardown is not clean (one resource refuses to close), exactly like
 * CarPlayCloseGateTest does for shutdown(). The fail-closed part is correct and must stay: no new owner
 * while the old one may be alive. What these tests pin is the missing way out: the stop completion never
 * runs, the stop gate never reopens, and the home shows a plain "connecting" card whose only button does
 * nothing. When the Gate-1 approved recovery state is wired in, the assertions marked DEAD END are
 * replaced by the recovery contract; the FAIL-CLOSED assertions stay.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class UncleanTeardownDeadEndReproTest {
    private lateinit var activity: CarPlayHostActivity
    private lateinit var teardown: PausedExecutorService
    private var controller: CarPlayController? = null

    @Before fun setUp() {
        resetStopGate()
        activity = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        shadowOf(activity.application).setComponentNameAndServiceForBindService(
            android.content.ComponentName(activity, "TestHudService"), android.os.Binder())
        (field("teardownExecutor") as ExecutorService).shutdownNow()
        teardown = PausedExecutorService()
        setField("teardownExecutor", teardown)
    }

    @After fun tearDown() {
        controller?.close()
        controller?.awaitClosed(2000)
        teardown.shutdownNow()
        (field("airPlayCommandExecutor") as ExecutorService).shutdownNow()
        resetStopGate()
    }

    /**
     * The dead end outlives the Activity: `stopping` and its waiters are process-wide and clear() does not
     * reset them, so without this the reproduced state would leak into every later test in this JVM.
     */
    private fun resetStopGate() {
        CarPlayBackgroundSession.clear()
        val gate = CarPlayBackgroundSession::class.java
        synchronized(CarPlayBackgroundSession) {
            gate.getDeclaredField("stopping").apply { isAccessible = true }.setBoolean(CarPlayBackgroundSession, false)
            (gate.getDeclaredField("stopWaiters").apply { isAccessible = true }
                .get(CarPlayBackgroundSession) as MutableList<*>).clear()
        }
    }

    @Test fun uncleanDisconnectNeverCompletesAndLeavesAnInertConnectingCard() {
        installSession(failClose = true)
        var completions = 0
        CarPlayBackgroundSession.stop { completions++ }
        drain()

        // FAIL-CLOSED (keep): the old owner is not released and no snapshot can be adopted.
        assertFalse(controller!!.awaitClosed(0))
        assertTrue(CarPlayBackgroundSession.isOwner(activity))
        assertNull(CarPlayBackgroundSession.snapshot())
        assertEquals(true, field("handshakeResetInProgress"))

        // DEAD END: the completion is dropped, so the process-wide stop gate stays shut for good.
        assertEquals(0, completions)
        assertTrue(CarPlayBackgroundSession.isStopping())
        // The session service is left running (the unclean branch returns before stopService).
        assertFalse(stoppedServices().contains(DiPlaySessionService::class.java.name))

        // DEAD END: the home is an ordinary "connecting" card; nothing names the blocked teardown.
        val model = homeModel()
        assertEquals(DiPlayHomeState.CONNECTING, model.state)
        assertFalse(model.transportEnabled)
        assertEquals(listOf(R.string.diplay_cancel_wait), model.actions.map { it.title })
        assertFalse(model.title.contains("释放"))
        assertFalse(model.body.orEmpty().contains("释放"))

        // DEAD END: its only button, a later waiter, a new connection and a transport switch all no-op.
        model.actions.single().click()
        CarPlayBackgroundSession.stop { completions++ }
        call("startConnection", Boolean::class.javaPrimitiveType!! to false)
        call("switchHostTransport", Boolean::class.javaPrimitiveType!! to true)
        drain()
        assertEquals(0, completions)
        assertTrue(CarPlayBackgroundSession.isStopping())
        assertEquals(DiPlayHomeState.CONNECTING, homeModel().state)
        assertNull(field("controller"))
    }

    @Test fun uncleanRestartKeepsTheGateShutAndCancelCannotRecoverIt() {
        installSession(failClose = true)
        setDisplaySize(1920, 990)
        setField("homeIdle", false)
        call("restartCarPlay", String::class.java to "repro: reconnect after loss")
        drain()

        // FAIL-CLOSED (keep): no new controller was started over the unreleased one.
        assertSame(controller, field("controller"))
        assertEquals(true, field("handshakeResetInProgress"))
        assertTrue(CarPlayBackgroundSession.isOwner(activity))

        // DEAD END: "reopening CarPlay" with a cancel button; retry is rejected by the same flag.
        val model = homeModel()
        assertEquals(DiPlayHomeState.CONNECTING, model.state)
        assertEquals(activity.getString(R.string.diplay_reopening_carplay), model.title)
        assertEquals(listOf(R.string.diplay_cancel_wait), model.actions.map { it.title })
        call("restartCarPlay", String::class.java to "User requested connection retry")
        drain()
        assertSame(controller, field("controller"))

        // DEAD END: cancel re-enters stopSessionInPlace; the controller's verdict is final, so this
        // second wait is unclean too and the gate is now shut permanently, with no completion.
        var cancelled = 0
        CarPlayBackgroundSession.stop { cancelled++ }
        drain()
        assertEquals(0, cancelled)
        assertTrue(CarPlayBackgroundSession.isStopping())
        assertEquals(true, field("handshakeResetInProgress"))
        assertEquals(DiPlayHomeState.CONNECTING, homeModel().state)
    }

    /** Control: the same paths with a clean teardown complete and return to the idle home. */
    @Test fun cleanDisconnectCompletesReleasesTheOwnerAndReturnsToTheIdleHome() {
        installSession(failClose = false)
        var completions = 0
        CarPlayBackgroundSession.stop { completions++ }
        drain()
        assertTrue(controller!!.awaitClosed(0))
        assertEquals(1, completions)
        assertFalse(CarPlayBackgroundSession.isStopping())
        assertFalse(CarPlayBackgroundSession.hasSession())
        assertEquals(false, field("handshakeResetInProgress"))
        assertTrue(stoppedServices().contains(DiPlaySessionService::class.java.name))
        assertEquals(DiPlayHomeState.IDLE, homeModel().state)
    }

    private fun drain() {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        teardown.runAll()
        shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    private fun stoppedServices(): List<String> {
        val names = mutableListOf<String>()
        val shadow = shadowOf(activity.application)
        while (true) {
            val next: Intent = shadow.nextStoppedService ?: break
            names += next.component?.className.orEmpty()
        }
        stopped += names
        return stopped
    }
    private val stopped = mutableListOf<String>()

    /** Registers the session the way startCarPlay does: stop -> runOnUiThread { stopSessionInPlace }. */
    private fun installSession(failClose: Boolean) {
        val provider = object : Iap2LocationProvider {
            override fun start() = false
            override fun stop() { if (failClose) throw IOException("test resource remains open") }
            override fun latestNmea(): String? = null
        }
        val current = CarPlayController(activity,
            CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL, identification = Iap2IdentificationConfig(
                name = "test", modelIdentifier = "test", manufacturer = "test", serialNumber = "test",
                firmwareVersion = "1", hardwareVersion = "1", carPlayUsbInterfaceNumber = 3)),
            AirPlayConfig(deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                sourceVersion = "1", main = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 990)),
            AirPlayIdentity.generate(), PairingStore(), object : AirPlaySessionListener {},
            object : AirPlayMediaHandler {}, {}, locationProvider = provider)
        controller = current
        val sink = AndroidMediaSink()
        setField("controller", current)
        setField("sink", sink)
        val stopInPlace = activity.javaClass.getDeclaredMethod("stopSessionInPlace",
            kotlin.jvm.functions.Function0::class.java).apply { isAccessible = true }
        CarPlayBackgroundSession.store(current, sink, 1920, 990, activity,
            CarPlaySessionDisplay(1920, 990, Surface.ROTATION_0, true, true, 1920, 990),
            CarPlayBackgroundSession.Target(false, null, null)) { completion ->
            activity.runOnUiThread { stopInPlace.invoke(activity, completion) }
        }
    }

    private fun setDisplaySize(width: Int, height: Int) {
        val type = activity.javaClass.declaredClasses.first { it.simpleName == "DisplaySize" }
        val size = type.declaredConstructors.first { it.parameterTypes.size == 2 }
            .apply { isAccessible = true }.newInstance(width, height)
        setField("activeDisplaySize", size)
    }

    private fun homeModel(): DiPlayHomeModel = call("homeModel") as DiPlayHomeModel
    private fun call(name: String, vararg args: Pair<Class<*>, Any?>): Any? =
        activity.javaClass.getDeclaredMethod(name, *args.map { it.first }.toTypedArray())
            .apply { isAccessible = true }.invoke(activity, *args.map { it.second }.toTypedArray())
    private fun field(name: String): Any? = activity.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(activity)
    private fun setField(name: String, value: Any?) = activity.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.set(activity, value)
}
