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
import java.util.concurrent.ExecutorService
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.util.concurrent.PausedExecutorService
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * Native review P3-1: the Host is rebuilt while an ordinary disconnect is still RELEASING, and the
 * disconnect then completes cleanly. Real Activities through their full lifecycle, the real controller
 * and the real close gate; only the teardown executor is paused so the rebuild can happen in between.
 * What is checked is the card the replacement Host actually SHOWS (the model last bound to its view).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@LooperMode(LooperMode.Mode.PAUSED)
class HostRebuildDuringReleaseTest {
    private lateinit var first: ActivityController<CarPlayHostActivity>
    private var replacement: ActivityController<CarPlayHostActivity>? = null
    private lateinit var teardown: PausedExecutorService
    private var controller: CarPlayController? = null

    @Before fun setUp() {
        resetStopGate()
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }.setBoolean(DiPlayBootstrap, true)
        first = Robolectric.buildActivity(CarPlayHostActivity::class.java)
        val host = first.get()
        shadowOf(host.application).setComponentNameAndServiceForBindService(
            android.content.ComponentName(host, "TestHudService"), android.os.Binder())
        DiPlayPreferences.saveAutoConnect(host, false)
        first.create().start().resume()
        (field(host, "teardownExecutor") as ExecutorService).shutdownNow()
        teardown = PausedExecutorService()
        setField(host, "teardownExecutor", teardown)
    }

    @After fun tearDown() {
        controller?.close()
        controller?.awaitClosed(2000)
        teardown.shutdownNow()
        for (lifecycle in listOfNotNull(first, replacement)) {
            runCatching { lifecycle.pause().stop().destroy() }
            for (name in listOf("teardownExecutor", "airPlayCommandExecutor"))
                (field(lifecycle.get(), name) as ExecutorService).shutdownNow()
        }
        com.shilapi.xcertplay.forensics.ForensicsRuntime.stop()
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }.setBoolean(DiPlayBootstrap, false)
        resetStopGate()
    }

    @Test fun aHostRebuiltWhileDisconnectingShowsTheIdleHomeOnceTheDisconnectCompletes() {
        installSession()
        val results = mutableListOf<Boolean>()
        CarPlayBackgroundSession.stop { results += it }
        idle() // the disconnect is requested; the old controller has not been closed yet
        assertEquals(CarPlayBackgroundSession.ClosePhase.RELEASING, CarPlayBackgroundSession.pendingClose()?.phase)

        val next = rebuild(Intent())
        val releasing = shown(next)
        assertEquals("the replacement shows the disconnecting card", next.getString(R.string.diplay_close_releasing_title), releasing?.title)
        assertTrue("which offers nothing to press", releasing!!.actions.isEmpty() && !releasing.transportEnabled)

        teardown.runAll() // the old controller closes cleanly
        idle()
        // The gate itself is released exactly as before, and the old continuation reports success once.
        assertTrue(controller!!.awaitClosed(0))
        assertNull(CarPlayBackgroundSession.pendingClose())
        assertFalse(CarPlayBackgroundSession.isStopping())
        assertFalse(CarPlayBackgroundSession.hasSession())
        assertEquals(listOf(true), results)

        val after = shown(next)!!
        assertEquals("the replacement Host redraws once the disconnect is complete; it still shows \"${after.title}\" / \"${after.status}\"",
            DiPlayHomeState.IDLE, after.state)
        assertTrue("and the transport choice is usable again", after.transportEnabled)
        assertNull("nothing connects on its own", field(next, "controller"))
        assertFalse(CarPlayBackgroundSession.isOwner(next))
    }

    @Test fun aHostStartedByATransportRequestWhileDisconnectingDoesNotStaySpinning() {
        installSession()
        CarPlayBackgroundSession.stop()
        idle()
        val next = rebuild(Intent().putExtra(EXTRA_TRANSPORT_WIRELESS, false))
        assertEquals(next.getString(R.string.diplay_close_releasing_title), shown(next)?.title)

        teardown.runAll()
        idle()
        assertNull(CarPlayBackgroundSession.pendingClose())
        assertFalse(CarPlayBackgroundSession.isStopping())

        // The request arrived during the disconnect and was not carried out. The Host must not pretend it is
        // connecting: it returns to the idle home, and only an explicit new connection gets a new owner.
        val after = shown(next)!!
        assertEquals("shown after the disconnect: \"${after.title}\" / \"${after.status}\" state=${after.state}", DiPlayHomeState.IDLE, after.state)
        assertNull(field(next, "controller"))
        assertFalse(CarPlayBackgroundSession.hasSession())
        assertFalse(CarPlayBackgroundSession.isOwner(next))
    }

    /**
     * A close that is not a requested disconnect (the old Host's own reconnect). Its continuation still
     * belongs to the old Host exactly as before; the replacement only stops showing "disconnecting".
     */
    @Test fun aReconnectOfTheOldHostIsNotTakenOverTheReplacementOnlyRedraws() {
        installSession()
        val old = first.get()
        val sizeType = old.javaClass.declaredClasses.first { it.simpleName == "DisplaySize" }
        setField(old, "activeDisplaySize", sizeType.declaredConstructors.first { it.parameterTypes.size == 2 }
            .apply { isAccessible = true }.newInstance(1920, 990))
        setField(old, "homeIdle", false)
        old.javaClass.getDeclaredMethod("restartCarPlay", String::class.java).apply { isAccessible = true }
            .invoke(old, "test: reconnect after loss")
        idle()
        val closing = CarPlayBackgroundSession.pendingClose()
        assertEquals(CarPlayBackgroundSession.ClosePhase.RELEASING, closing?.phase)
        assertFalse(closing!!.stopRequested)

        val next = rebuild(Intent())
        assertEquals(next.getString(R.string.diplay_close_releasing_title), shown(next)?.title)
        teardown.runAll()
        idle()
        assertNull(CarPlayBackgroundSession.pendingClose())
        val restarted = field(old, "controller") as CarPlayController?
        try {
            assertNotEquals("the replacement no longer shows the disconnecting card",
                next.getString(R.string.diplay_close_releasing_title), shown(next)?.title)
            assertNull("the replacement did not start anything", field(next, "controller"))
            assertFalse(CarPlayBackgroundSession.isOwner(next))
            // The old Host's continuation ran to its end as before (whether it then manages to start a new
            // stack depends on its own prerequisites, which this test does not arrange).
            assertEquals(false, field(old, "handshakeResetInProgress"))
            assertNotSame(controller, restarted)
            assertFalse(CarPlayBackgroundSession.isStopping())
        } finally {
            restarted?.close()
            restarted?.awaitClosed(4000)
            CarPlayBackgroundSession.clear(restarted)
        }
    }

    /**
     * Native review P3-4, kept as a contract (not a defect to fix): a connect request that reaches the Host
     * while a close is pending is dropped and is not replayed when the close completes. Replaying it would
     * start a connection the user did not ask for after a disconnect, and could switch transport under a
     * reconnect that is still in flight. The user gets the idle home and connects explicitly.
     */
    @Test fun aUsbAttachDuringAnOrdinaryDisconnectIsDroppedAndNotReplayed() {
        installSession()
        val host = first.get()
        AirPlayPersistence.saveWirelessEnabled(host, true)
        val results = mutableListOf<Boolean>()
        CarPlayBackgroundSession.stop { results += it }
        idle()
        assertEquals(CarPlayBackgroundSession.ClosePhase.RELEASING, CarPlayBackgroundSession.pendingClose()?.phase)

        host.javaClass.getDeclaredMethod("onNewIntent", Intent::class.java).apply { isAccessible = true }
            .invoke(host, Intent("android.hardware.usb.action.USB_DEVICE_ATTACHED").putExtra(EXTRA_BOOT_AUTO_CONNECT, true))
        idle()
        assertFalse("the Host is not replaced or finished by the request", host.isFinishing)
        assertTrue("the saved transport choice is not changed by a dropped request", AirPlayPersistence.loadWirelessEnabled(host))

        teardown.runAll()
        idle()
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5))
        assertEquals(listOf(true), results)
        assertNull(CarPlayBackgroundSession.pendingClose())
        assertEquals(DiPlayHomeState.IDLE, shown(host)?.state)
        assertNull("the dropped request is not replayed after the close", field(host, "controller"))
        assertFalse(CarPlayBackgroundSession.hasSession())
        assertTrue(AirPlayPersistence.loadWirelessEnabled(host))
    }

    /** Destroys the first Host (not finishing: a rebuild) and brings up its replacement. */
    private fun rebuild(intent: Intent): CarPlayHostActivity {
        first.pause().stop().destroy()
        val lifecycle = Robolectric.buildActivity(CarPlayHostActivity::class.java, intent)
        replacement = lifecycle
        lifecycle.create().start().resume()
        idle()
        return lifecycle.get()
    }

    private fun shown(host: CarPlayHostActivity): DiPlayHomeModel? = (field(host, "connectingView") as DiPlayConnectionView?)?.model

    private fun idle() = shadowOf(android.os.Looper.getMainLooper()).idle()

    private fun resetStopGate() {
        CarPlayBackgroundSession::class.java.getDeclaredField("pendingClose").apply { isAccessible = true }
            .set(CarPlayBackgroundSession, null)
        CarPlayBackgroundSession.clear()
        val gate = CarPlayBackgroundSession::class.java
        synchronized(CarPlayBackgroundSession) {
            gate.getDeclaredField("stopping").apply { isAccessible = true }.setBoolean(CarPlayBackgroundSession, false)
            (gate.getDeclaredField("stopWaiters").apply { isAccessible = true }
                .get(CarPlayBackgroundSession) as MutableList<*>).clear()
        }
    }

    /** Registers the session the way startCarPlay does: stop -> runOnUiThread { stopSessionInPlace }. */
    private fun installSession() {
        val host = first.get()
        val provider = object : Iap2LocationProvider {
            override fun start() = false
            override fun stop() = Unit
            override fun latestNmea(): String? = null
        }
        val current = CarPlayController(host,
            CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL, identification = Iap2IdentificationConfig(
                name = "test", modelIdentifier = "test", manufacturer = "test", serialNumber = "test",
                firmwareVersion = "1", hardwareVersion = "1", carPlayUsbInterfaceNumber = 3)),
            AirPlayConfig(deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                sourceVersion = "1", main = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 990)),
            AirPlayIdentity.generate(), PairingStore(), object : AirPlaySessionListener {},
            object : AirPlayMediaHandler {}, {}, locationProvider = provider)
        controller = current
        val sink = AndroidMediaSink()
        setField(host, "controller", current)
        setField(host, "sink", sink)
        val stopInPlace = host.javaClass.getDeclaredMethod("stopSessionInPlace",
            kotlin.jvm.functions.Function1::class.java).apply { isAccessible = true }
        CarPlayBackgroundSession.store(current, sink, 1920, 990, host,
            CarPlaySessionDisplay(1920, 990, Surface.ROTATION_0, true, true, 1920, 990),
            CarPlayBackgroundSession.Target(false, null, null)) { completion ->
            host.runOnUiThread { stopInPlace.invoke(host, completion) }
        }
    }

    private fun field(host: CarPlayHostActivity, name: String): Any? = host.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(host)
    private fun setField(host: CarPlayHostActivity, name: String, value: Any?) = host.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.set(host, value)
}
