package com.shilapi.xcertplay

import android.view.Surface
import com.shilapi.xcertplay.airplay.*
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.network.CarHotspotTools
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.Iap2LocationProvider
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.locks.ReentrantLock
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

/** Drives the Activity shutdown path with a real controller and a failing closeable resource. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [LateMuxConnectionShadow::class, LateMuxRequestShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class CarPlayCloseGateTest {
    private lateinit var activity: CarPlayHostActivity
    private lateinit var teardown: PausedExecutorService
    private var controller: CarPlayController? = null

    @Before fun setUp() {
        activity = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        // No OEM HUD service exists in this JVM fixture; supply a well-formed unavailable binder.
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
        CarPlayBackgroundSession::class.java.getDeclaredField("pendingClose").apply { isAccessible = true }
            .set(CarPlayBackgroundSession, null)
        CarPlayBackgroundSession.clear()
    }

    @Test fun repeatedShutdownCannotRunCompletionsOrExposeAnUnreleasedOwner() {
        installController(failClose = true)
        var completed = 0
        shutdown { completed++ }
        shutdown { completed++ }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(0, completed)
        assertTrue(CarPlayBackgroundSession.hasSession())
        assertNull(CarPlayBackgroundSession.snapshot())
        assertTrue(CarPlayBackgroundSession.isOwner(activity))
        teardown.runAll()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(controller!!.awaitClosed(0))
        assertEquals(0, completed)
        assertTrue(CarPlayBackgroundSession.hasSession())
        shutdown { completed++ }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(0, completed)
        // Another Activity sees the old owner but cannot adopt a closing snapshot.
        val next = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        try {
            assertFalse(CarPlayBackgroundSession.isOwner(next))
            assertNull(CarPlayBackgroundSession.snapshot())
        } finally {
            for (name in listOf("teardownExecutor", "airPlayCommandExecutor")) {
                (next.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(next) as ExecutorService).shutdownNow()
            }
        }
    }

    @Test fun aCleanShutdownReleasesTheOwnerAndCompletesAllWaitersOnce() {
        installController(failClose = false)
        var completed = 0
        shutdown { completed++ }
        shutdown { completed++ }
        teardown.runAll()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(controller!!.awaitClosed(0))
        assertFalse(CarPlayBackgroundSession.hasSession())
        assertEquals(2, completed)
        shutdown { completed++ }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(3, completed)
    }

    @Test fun hotspotWaiterReleasesTheRealControllerBeforeBootFinishes() {
        installController(failClose = false, factory = true)
        val current = controller!!
        val executor = current.javaClass.getDeclaredField("executor").apply { isAccessible = true }
            .get(current) as ExecutorService
        val phase = current.javaClass.getDeclaredField("phase").apply { isAccessible = true }
        phase.set(current, phase.type.enumConstants!!.single { it.toString() == "WIRELESS" })
        val start = current.javaClass.getDeclaredMethod("startWirelessHotspot", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val startup = CarHotspotTools::class.java.getDeclaredField("factoryStartup")
            .apply { isAccessible = true }.get(CarHotspotTools)
        val lock = startup.javaClass.getDeclaredField("lock").apply { isAccessible = true }
            .get(startup) as ReentrantLock
        // Hold only the boot owner's lock. The executor, connection entry, close and Host gate are real.
        lock.lock()
        try {
            withH53(activity) {
                executor.submit { start.invoke(current, 0) }
                val until = System.nanoTime() + 3_000_000_000L
                while (!lock.hasQueuedThreads() && System.nanoTime() < until) Thread.sleep(5)
                assertTrue("connection never entered hotspot wait", lock.hasQueuedThreads())
            }
            var completed = false
            shutdown { completed = true }
            teardown.runAll()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(current.awaitClosed(0))
            assertTrue(executor.isTerminated)
            assertTrue(completed)
            assertFalse(CarPlayBackgroundSession.isStopping())
            assertFalse(CarPlayBackgroundSession.hasSession())
        } finally {
            lock.unlock()
        }
    }

    /** The real executor can outlive the bounded teardown wait without any resource close failing. */
    @Test fun lateExecutorTerminationCannotValidateAnEarlierResourceSnapshot() {
        installController(failClose = false)
        val current = controller!!
        val executor = current.javaClass.getDeclaredField("executor").apply { isAccessible = true }
            .get(current) as ExecutorService
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        executor.execute {
            entered.countDown()
            var done = false
            while (!done) try {
                release.await()
                done = true
            } catch (_: InterruptedException) { /* Reproduce a worker that finishes late. */ }
        }
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        try {
            current.close()
            assertFalse(current.awaitClosed(4_000))
        } finally {
            release.countDown()
        }
        assertTrue(executor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse("late termination cannot prove a late-published resource was cleaned", current.awaitClosed(0))
    }

    @Test fun executorTerminationNeverOverridesAResourceCloseFailure() {
        installController(failClose = true)
        val current = controller!!
        current.close()
        assertFalse(current.awaitClosed(4_000))
        val executor = current.javaClass.getDeclaredField("executor").apply { isAccessible = true }
            .get(current) as ExecutorService
        assertTrue(executor.isTerminated)
        assertFalse(current.awaitClosed(0))
    }

    /** Real USB session + USBMUX handshake delayed by the driver until the early cleanup snapshot is over. */
    @Test fun lateMuxHandshakeAndPublicationNeverPassAnEarlierCleanResourceSnapshot() {
        installController(failClose = false)
        val current = controller!!
        val executor = current.javaClass.getDeclaredField("executor").apply { isAccessible = true }
            .get(current) as ExecutorService
        LateMuxDriver.reset()
        val pipe = lateMuxPipe()
        val published = java.util.concurrent.CountDownLatch(1)
        executor.execute {
            try {
                val mux = com.shilapi.xcertplay.transport.Iap2UsbMuxHost.open(pipe)
                // Same open-then-publish boundary as runStack, without later pairing/MFi work.
                current.javaClass.getDeclaredField("mux").apply { isAccessible = true }.set(current, mux)
            } finally { published.countDown() }
        }
        assertTrue(LateMuxDriver.entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        try {
            current.close()
            assertFalse(current.awaitClosed(4_000))
            LateMuxDriver.release.countDown()
            assertTrue(published.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(executor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS))
            assertNotNull(current.javaClass.getDeclaredField("mux").apply { isAccessible = true }.get(current))
            assertFalse("a live, late-published USBMUX host must not authorize a new owner", current.awaitClosed(0))
        } finally {
            LateMuxDriver.release.countDown()
            published.await(2, java.util.concurrent.TimeUnit.SECONDS)
            (current.javaClass.getDeclaredField("mux").apply { isAccessible = true }.get(current)
                as? com.shilapi.xcertplay.transport.Iap2UsbMuxHost)?.close()
            pipe.close()
        }
    }

    private fun lateMuxPipe(): com.shilapi.xcertplay.transport.Iap2UsbSession {
        val connection = org.robolectric.util.ReflectionHelpers.callConstructor(android.hardware.usb.UsbDeviceConnection::class.java,
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(android.hardware.usb.UsbDevice::class.java, null))
        fun endpoint(address: Int) = org.robolectric.util.ReflectionHelpers.callConstructor(android.hardware.usb.UsbEndpoint::class.java,
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, address),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 2),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 512),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 0))
        val intf = org.robolectric.util.ReflectionHelpers.callConstructor(android.hardware.usb.UsbInterface::class.java,
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 1),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 0),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(String::class.java, "USBMUX"),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 255),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 254),
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 2))
        return com.shilapi.xcertplay.transport.Iap2UsbSession::class.java.getDeclaredConstructor(
            android.hardware.usb.UsbDeviceConnection::class.java, android.hardware.usb.UsbInterface::class.java,
            android.hardware.usb.UsbEndpoint::class.java, android.hardware.usb.UsbEndpoint::class.java)
            .apply { isAccessible = true }.newInstance(connection, intf, endpoint(4), endpoint(0x85))
    }

    private fun installController(failClose: Boolean, factory: Boolean = false) {
        val provider = object : Iap2LocationProvider {
            override fun start() = false
            override fun stop() { if (failClose) throw IOException("test resource remains open") }
            override fun latestNmea(): String? = null
        }
        val current = CarPlayController(activity,
            CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL,
                transport = if (factory) CarPlayTransport.WIRELESS else CarPlayTransport.WIRED,
                wirelessHotspotMode = if (factory) WirelessHotspotMode.MANUAL else WirelessHotspotMode.WIFI_P2P,
                useGeelyFactoryHotspot = factory,
                identification = Iap2IdentificationConfig(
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
        CarPlayBackgroundSession.store(current, sink, 1920, 990, activity,
            CarPlaySessionDisplay(1920, 990, Surface.ROTATION_0, true, true, 1920, 990),
            CarPlayBackgroundSession.Target(false, null, null)) {}
    }

    private fun shutdown(completion: () -> Unit) {
        activity.javaClass.getDeclaredMethod("shutdown", Boolean::class.javaPrimitiveType,
            String::class.java, kotlin.jvm.functions.Function0::class.java)
            .apply { isAccessible = true }.invoke(activity, false, "close regression", completion)
    }
    private fun field(name: String): Any? = activity.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(activity)
    private fun setField(name: String, value: Any) = activity.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.set(activity, value)
}

/** Driver boundary only. The USB session, handshake, reader and close protocol remain production code. */
object LateMuxDriver {
    var entered = java.util.concurrent.CountDownLatch(1)
    var release = java.util.concurrent.CountDownLatch(1)
    var first = true
    var request: android.hardware.usb.UsbRequest? = null
    var buffer: java.nio.ByteBuffer? = null
    fun reset() { entered = java.util.concurrent.CountDownLatch(1); release = java.util.concurrent.CountDownLatch(1)
        first = true; request = null; buffer = null }
}

@org.robolectric.annotation.Implements(android.hardware.usb.UsbDeviceConnection::class)
class LateMuxConnectionShadow {
    @org.robolectric.annotation.Implementation fun bulkTransfer(endpoint: android.hardware.usb.UsbEndpoint,
        buffer: ByteArray, length: Int, timeoutMillis: Int) = length
    @org.robolectric.annotation.Implementation fun requestWait(timeout: Long): android.hardware.usb.UsbRequest {
        if (LateMuxDriver.first) {
            LateMuxDriver.entered.countDown()
            var ready = false
            while (!ready) try { LateMuxDriver.release.await(); ready = true } catch (_: InterruptedException) { }
            LateMuxDriver.first = false
            LateMuxDriver.buffer!!.put(byteArrayOf(0,0,0,0, 0,0,0,20, 0,0,0,2, 0,0,0,0, 0,0,0,0))
            return LateMuxDriver.request!!
        }
        Thread.sleep(timeout.coerceAtMost(10))
        throw java.util.concurrent.TimeoutException()
    }
    @org.robolectric.annotation.Implementation fun close() = Unit
}

@org.robolectric.annotation.Implements(android.hardware.usb.UsbRequest::class)
class LateMuxRequestShadow {
    @org.robolectric.annotation.RealObject private lateinit var actual: android.hardware.usb.UsbRequest
    @org.robolectric.annotation.Implementation fun initialize(connection: android.hardware.usb.UsbDeviceConnection,
        endpoint: android.hardware.usb.UsbEndpoint) = true
    @org.robolectric.annotation.Implementation fun queue(buffer: java.nio.ByteBuffer): Boolean {
        LateMuxDriver.request = actual; LateMuxDriver.buffer = buffer; return true
    }
    @org.robolectric.annotation.Implementation fun cancel() = true
    @org.robolectric.annotation.Implementation fun close() = Unit
}
