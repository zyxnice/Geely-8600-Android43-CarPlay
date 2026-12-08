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

/** Production-path regression for the reproduced teardown dead end; no transport or guard is mocked. */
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

    @Test fun uncleanDisconnectCompletesFalseAndOffersRecheckWithoutOpeningAnotherOwner() {
        installSession(failClose = true)
        val results = mutableListOf<Boolean>()
        CarPlayBackgroundSession.stop { results += it }
        drain()
        assertEquals(listOf(false), results)
        assertFalse(controller!!.awaitClosed(0))
        assertTrue(CarPlayBackgroundSession.isOwner(activity))
        assertNull(CarPlayBackgroundSession.snapshot())
        assertTrue(CarPlayBackgroundSession.isStopping())
        val model = homeModel()
        assertEquals(DiPlayHomeState.FAILED, model.state)
        assertFalse(model.transportEnabled)
        assertEquals(listOf(R.string.diplay_close_check, R.string.diplay_close_exit), model.actions.map { it.title })
        model.actions.first().click()
        CarPlayBackgroundSession.stop { results += it }
        call("startConnection", Boolean::class.javaPrimitiveType!! to false)
        call("switchHostTransport", Boolean::class.javaPrimitiveType!! to true)
        drain()
        assertEquals(listOf(false, false), results)
        assertTrue(CarPlayBackgroundSession.isStopping())
        assertEquals(DiPlayHomeState.FAILED, homeModel().state)
        assertNull(field("controller"))
    }

    @Test fun uncleanRestartStaysPausedAndCancelCannotMisreportSuccessfulCleanup() {
        installSession(failClose = true)
        setDisplaySize(1920, 990)
        setField("homeIdle", false)
        call("restartCarPlay", String::class.java to "regression: reconnect after loss")
        drain()
        assertSame(controller, field("controller"))
        assertEquals(true, field("handshakeResetInProgress"))
        val model = homeModel()
        assertEquals(DiPlayHomeState.FAILED, model.state)
        model.actions.first().click()
        var result: Boolean? = null
        CarPlayBackgroundSession.stop { result = it }
        drain()
        assertEquals(false, result)
        assertTrue(CarPlayBackgroundSession.isStopping())
        assertEquals(DiPlayHomeState.FAILED, homeModel().state)
    }

    @Test fun blockedStateSurvivesAReplacementActivityAndRepeatedChecks() {
        installSession(failClose = true)
        CarPlayBackgroundSession.stop()
        drain()
        val next = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        try {
            val model = next.javaClass.getDeclaredMethod("homeModel").apply { isAccessible = true }
                .invoke(next) as DiPlayHomeModel
            assertEquals(DiPlayHomeState.FAILED, model.state)
            assertFalse(model.transportEnabled)
            repeat(3) { model.actions.first().click() }
            assertTrue(CarPlayBackgroundSession.isStopping())
            assertTrue(CarPlayBackgroundSession.isOwner(activity))
        } finally {
            for (name in listOf("teardownExecutor", "airPlayCommandExecutor"))
                (next.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(next) as ExecutorService).shutdownNow()
        }
    }

    @Test fun realSlowResourceFinishesAfterHostTimeoutAndRecheckReturnsToIdleWithoutConnecting() {
        val release = java.util.concurrent.CountDownLatch(1)
        installSession(failClose = false, closeWait = release)
        val results = mutableListOf<Boolean>()
        try {
            CarPlayBackgroundSession.stop { results += it }
            drain() // The real Host's four-second bound expires while location teardown is still waiting.
            assertEquals(listOf(false), results)
            assertEquals(DiPlayHomeState.FAILED, homeModel().state)
            assertFalse(controller!!.teardownFinished())
            release.countDown()
            assertTrue(controller!!.awaitClosed(4_000))
            homeModel().actions.first().click()
            assertFalse(CarPlayBackgroundSession.isStopping())
            assertEquals(false, field("handshakeResetInProgress"))
            assertNull(field("controller"))
            assertEquals(DiPlayHomeState.IDLE, homeModel().state)
            assertEquals(listOf(false), results) // Old failed continuation is never resurrected.
        } finally { release.countDown() }
    }

    @Test fun duplicateStopsFinishOnceEachAndDoNotStartConcurrentTeardown() {
        installSession(failClose = true)
        val results = mutableListOf<Boolean>()
        CarPlayBackgroundSession.stop { results += it }
        CarPlayBackgroundSession.stop { results += it }
        drain()
        assertEquals(listOf(false, false), results)
        assertTrue(CarPlayBackgroundSession.isStopping())
    }

    @Test fun exitFromPausedHomeDoesNotWaitBehindTheTeardownExecutor() {
        installSession(failClose = true)
        CarPlayBackgroundSession.stop()
        drain()
        org.robolectric.shadows.ShadowProcess.clearKilledProcesses()
        var queuedWorkerRan = false
        teardown.execute { queuedWorkerRan = true }
        val exit = homeModel().actions.last()
        exit.click()
        exit.click() // Repeated requests share the same exit gate.
        val pid = android.os.Process.myPid()
        val deadline = System.nanoTime() + 2_000_000_000L
        while (!org.robolectric.shadows.ShadowProcess.wasKilled(pid) && System.nanoTime() < deadline)
            Thread.yield()
        assertTrue("the real exit path requested process termination", org.robolectric.shadows.ShadowProcess.wasKilled(pid))
        assertTrue(activity.isFinishing)
        assertFalse("exit must not queue behind teardown", queuedWorkerRan)
        assertTrue("exit does not claim the old USB owner was released", CarPlayBackgroundSession.isStopping())
    }

    @Test fun usbAndBootIntentsCannotReplaceThePausedOwnerOrFinishTheHome() {
        installSession(failClose = true)
        CarPlayBackgroundSession.stop()
        drain()
        call("onNewIntent", Intent::class.java to Intent("android.hardware.usb.action.USB_DEVICE_ATTACHED")
            .putExtra(EXTRA_TRANSPORT_WIRELESS, true).putExtra(EXTRA_BOOT_AUTO_CONNECT, true))
        assertFalse(activity.isFinishing)
        assertEquals(false, field("wirelessEnabled"))
        assertEquals(DiPlayHomeState.FAILED, homeModel().state)
        assertTrue(CarPlayBackgroundSession.isOwner(activity))
        assertTrue(CarPlayBackgroundSession.isStopping())
    }

    @Test fun shutdownAlsoCompletesStopWaitersJoinedDuringItsCleanupExactlyOnce() {
        installSession(failClose = false)
        val results = mutableListOf<Boolean>()
        var shutdowns = 0
        call("shutdown", Boolean::class.javaPrimitiveType!! to false, String::class.java to "test shutdown",
            kotlin.jvm.functions.Function0::class.java to { shutdowns++ })
        CarPlayBackgroundSession.stop { results += it }
        CarPlayBackgroundSession.stop { results += it }
        drain()
        assertEquals(listOf(true,true),results)
        assertEquals(1,shutdowns)
        CarPlayBackgroundSession.stop { results += it }
        assertEquals(listOf(true,true,true),results)
        assertFalse(CarPlayBackgroundSession.isStopping())
    }

    @Test fun failedShutdownCompletesJoinedStopWaitersFalseAndNeverRevivesThem() {
        installSession(failClose = true)
        val results = mutableListOf<Boolean>()
        var shutdowns = 0
        call("shutdown", Boolean::class.javaPrimitiveType!! to false, String::class.java to "test failure",
            kotlin.jvm.functions.Function0::class.java to { shutdowns++ })
        CarPlayBackgroundSession.stop { results += it }
        CarPlayBackgroundSession.stop { results += it }
        drain()
        assertEquals(listOf(false,false),results)
        assertEquals(0,shutdowns)
        CarPlayBackgroundSession.stop { results += it }
        assertEquals(listOf(false,false,false),results)
        assertTrue(CarPlayBackgroundSession.isStopping())
    }

    @Test fun recreatedHostResumesLateCleanupObservationWithoutManualRecheck() {
        recreatedHostLateCleanup(completedBeforeRegistration = false)
    }

    @Test fun recreatedHostAlsoRecoversWhenCleanupFinishedBeforeObserverRegistration() {
        recreatedHostLateCleanup(completedBeforeRegistration = true)
    }

    private fun recreatedHostLateCleanup(completedBeforeRegistration: Boolean) {
        // Exercise full lifecycle in this case, rather than a replacement .get()/manual check model.
        teardown.shutdownNow()
        (field("airPlayCommandExecutor") as ExecutorService).shutdownNow()
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible=true }.setBoolean(DiPlayBootstrap,true)
        val lifecycle = Robolectric.buildActivity(CarPlayHostActivity::class.java)
        activity = lifecycle.get()
        shadowOf(activity.application).setComponentNameAndServiceForBindService(
            android.content.ComponentName(activity,"TestHudService"),android.os.Binder())
        DiPlayPreferences.saveAutoConnect(activity,false)
        lifecycle.create().start().resume()
        (field("teardownExecutor") as ExecutorService).shutdownNow()
        teardown = PausedExecutorService()
        setField("teardownExecutor",teardown)
        val release = java.util.concurrent.CountDownLatch(1)
        installSession(failClose = false,closeWait = release)
        val results = mutableListOf<Boolean>()
        var replacement: org.robolectric.android.controller.ActivityController<CarPlayHostActivity>? = null
        try {
            CarPlayBackgroundSession.stop { results += it }
            drain()
            assertEquals(listOf(false),results)
            assertEquals(DiPlayHomeState.FAILED,homeModel().state)
            lifecycle.pause().stop().destroy()
            if (completedBeforeRegistration) {
                release.countDown()
                assertTrue(controller!!.awaitClosed(4000))
            }
            replacement = Robolectric.buildActivity(CarPlayHostActivity::class.java)
            replacement.create().start().resume()
            val next = replacement.get()
            if (!completedBeforeRegistration) {
                release.countDown()
                assertTrue(controller!!.awaitClosed(4000))
            }
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            assertNull(CarPlayBackgroundSession.pendingClose())
            assertFalse(CarPlayBackgroundSession.isStopping())
            val model = next.javaClass.getDeclaredMethod("homeModel").apply { isAccessible=true }.invoke(next) as DiPlayHomeModel
            assertEquals(DiPlayHomeState.IDLE,model.state)
            assertEquals(listOf(false),results) // no resurrection of the old failed continuation
            assertFalse(CarPlayBackgroundSession.hasSession())
            val sizeType = next.javaClass.declaredClasses.first { it.simpleName == "DisplaySize" }
            val size = sizeType.declaredConstructors.first { it.parameterTypes.size == 2 }.apply { isAccessible=true }.newInstance(1920,990)
            // Explicit user entry after idle, then the real producer's controller/store ownership seam.
            next.javaClass.getDeclaredMethod("startConnection",Boolean::class.javaPrimitiveType).apply { isAccessible=true }.invoke(next,false)
            next.javaClass.getDeclaredMethod("startCarPlay",sizeType).apply { isAccessible=true }.invoke(next,size)
            assertTrue(CarPlayBackgroundSession.isOwner(next))
            assertFalse(CarPlayBackgroundSession.isOwner(activity))
            val newController = next.javaClass.getDeclaredField("controller").apply { isAccessible=true }.get(next) as CarPlayController
            assertNotSame(controller,newController)
            newController.close()
            assertTrue(newController.awaitClosed(4000))
            CarPlayBackgroundSession.clear(newController)
        } finally {
            release.countDown()
            replacement?.let { current ->
                runCatching { current.pause().stop().destroy() }
                for (name in listOf("teardownExecutor","airPlayCommandExecutor"))
                    (current.get().javaClass.getDeclaredField(name).apply { isAccessible=true }.get(current.get()) as ExecutorService).shutdownNow()
            }
            com.shilapi.xcertplay.forensics.ForensicsRuntime.stop()
            DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible=true }.setBoolean(DiPlayBootstrap,false)
        }
    }

    @Test fun disconnectTimeoutCannotPublishSuccessThroughReentrantLateCleanupObserver() { timeoutBeforeUiDispatch("disconnect") }
    @Test fun restartTimeoutCannotPublishSuccessThroughReentrantLateCleanupObserver() { timeoutBeforeUiDispatch("restart") }
    @Test fun shutdownTimeoutCannotPublishSuccessThroughReentrantLateCleanupObserver() { timeoutBeforeUiDispatch("shutdown") }

    private fun timeoutBeforeUiDispatch(path: String) {
        teardown.shutdownNow()
        (field("airPlayCommandExecutor") as ExecutorService).shutdownNow()
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible=true }.setBoolean(DiPlayBootstrap,true)
        val lifecycle = Robolectric.buildActivity(CarPlayHostActivity::class.java)
        activity = lifecycle.get()
        shadowOf(activity.application).setComponentNameAndServiceForBindService(android.content.ComponentName(activity,"TestHudService"),android.os.Binder())
        DiPlayPreferences.saveAutoConnect(activity,false)
        lifecycle.create().start().resume()
        (field("teardownExecutor") as ExecutorService).shutdownNow()
        teardown = PausedExecutorService();setField("teardownExecutor",teardown)
        val release = java.util.concurrent.CountDownLatch(1)
        installSession(false,release)
        setDisplaySize(1920,990)
        setField("homeIdle",false)
        val results = mutableListOf<Boolean>()
        var shutdownContinuation = 0
        val reentrant = mutableListOf<Boolean>()
        try {
            when (path) {
                "restart" -> call("restartCarPlay",String::class.java to "timeout reentry")
                "shutdown" -> call("shutdown",Boolean::class.javaPrimitiveType!! to false,String::class.java to "timeout reentry",
                    kotlin.jvm.functions.Function0::class.java to { shutdownContinuation++ })
            }
            CarPlayBackgroundSession.stop { clean ->
                results += clean
                if (!clean) CarPlayBackgroundSession.stop { reentrant += it }
            }
            shadowOf(android.os.Looper.getMainLooper()).idle()
            teardown.runAll() // four-second bound expires; deliberately leave the failure UI task queued
            assertFalse(controller!!.teardownFinished())
            release.countDown()
            assertTrue(controller!!.awaitClosed(4000))
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals("original timeout continuation remains false for $path",listOf(false),results)
            assertEquals(0,shutdownContinuation)
            assertEquals("reentrant stop still sees blocked phase",listOf(false),reentrant)
            assertNull(CarPlayBackgroundSession.pendingClose())
            assertFalse(CarPlayBackgroundSession.isStopping())
            assertEquals(DiPlayHomeState.IDLE,homeModel().state)
            assertNull(field("controller"))
        } finally {
            release.countDown()
            runCatching { lifecycle.pause().stop().destroy() }
            com.shilapi.xcertplay.forensics.ForensicsRuntime.stop()
            DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible=true }.setBoolean(DiPlayBootstrap,false)
        }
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
    private fun installSession(failClose: Boolean, closeWait: java.util.concurrent.CountDownLatch? = null) {
        val provider = object : Iap2LocationProvider {
            override fun start() = false
            override fun stop() { closeWait?.await(); if (failClose) throw IOException("test resource remains open") }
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
            kotlin.jvm.functions.Function1::class.java).apply { isAccessible = true }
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
