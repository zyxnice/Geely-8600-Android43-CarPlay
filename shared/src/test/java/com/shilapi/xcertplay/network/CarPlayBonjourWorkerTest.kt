package com.shilapi.xcertplay.network

import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener
import javax.jmdns.impl.ServiceInfoImpl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Feed the real listener and HTTP worker without starting mDNS or publishing on the LAN. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayBonjourWorkerTest {
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val events = LinkedBlockingQueue<CarPlayBonjourEvent>()
    @Volatile
    private var closeOnResolution = false
    private val client = CarPlayBonjour(
        RuntimeEnvironment.getApplication(),
        AirPlayConfig("test", "02:00:00:00:00:01", "02:00:00:00:00:02", "1.0", AirPlayDisplayConfig(320, 240)),
        AirPlayIdentity(ByteArray(32), ByteArray(32), "test"),
        useInterfaceMdns = true,
        onEvent = ::onEvent,
    )
    private val listener = ReflectionHelpers.getField<ServiceListener>(client, "interfaceListener")
    private val worker = Thread { ReflectionHelpers.callInstanceMethod<Unit>(client, "runWorker") }

    private fun onEvent(event: CarPlayBonjourEvent) {
        events.offer(event)
        if (closeOnResolution && event is CarPlayBonjourEvent.Resolved) client.close()
    }

    @Before fun startWorker() {
        ReflectionHelpers.setField(client, "localAdvertisedAddress", loopback)
        ReflectionHelpers.setField(client, "worker", worker)
        worker.start()
    }

    @After fun stopWorker() {
        client.close()
        assertFalse(worker.isAlive)
    }

    @Test fun changedPortSupersedesAnUnansweredRequest() {
        server().use { stale ->
            server().use { fresh ->
                listener.serviceResolved(event(stale))
                request(stale).use {
                    listener.serviceResolved(event(fresh))
                    val updates = respond(fresh)
                    assertEquals(listOf(false, true), updates.map { it.updated })
                    assertEquals(-1, it.getInputStream().read())
                }
            }
        }
    }

    @Test fun anotherServiceDoesNotWaitForFailedProbeRetries() {
        server().use { stale ->
            server().use { fresh ->
                listener.serviceResolved(event(stale))
                request(stale).close()
                listener.serviceResolved(event(fresh, "other"))
                assertEquals(1, respond(fresh).last().remaining)
                // The other service succeeded while the first retry was still pending.
                // A dynamic TXT/port change must discard that retry without waiting for it.
                listener.serviceResolved(event(fresh, id = "new"))
                val update = respond(fresh).single()
                assertTrue(update.updated)
                assertEquals(0, update.remaining)
            }
        }
    }

    @Test fun identicalRecordsAreDeduplicatedButAnEarlierTxtValueCanReturn() {
        server().use { server ->
            val initial = event(server)
            listener.serviceResolved(initial)
            listener.serviceResolved(initial)
            assertFalse(respond(server).single().updated)
            listener.serviceResolved(initial)
            listener.serviceResolved(event(server, id = "changed"))
            assertTrue(respond(server).single().updated)
            listener.serviceResolved(initial)
            assertTrue(respond(server).single().updated)
        }
    }

    @Test fun retryRetainsItsDelayAttemptAndSingleResolution() {
        server().use { server ->
            listener.serviceResolved(event(server))
            request(server).close()
            server.soTimeout = 3_500
            val attempts = respond(server, expectedAttempts = 2)
            assertEquals(listOf(1, 2), attempts.map { it.attempt })
            assertTrue(attempts.last().queuedMs >= 1_500)
        }
    }

    @Test fun repeatedEofReportsOneFailureAfterSevenAttempts() {
        server().use { server ->
            server.soTimeout = 3_500
            listener.serviceResolved(event(server))
            assertTrue(events.poll(1_200, TimeUnit.MILLISECONDS) is CarPlayBonjourEvent.Resolved)
            for (attempt in 1..7) {
                request(server).close()
                val dispatch = events.poll() as CarPlayBonjourEvent.ProbeDispatch
                assertEquals(attempt, dispatch.attempt)
                if (attempt > 1) assertTrue(dispatch.queuedMs >= 1_500)
            }
            val failure = events.poll(1_200, TimeUnit.MILLISECONDS) as CarPlayBonjourEvent.Probed
            assertEquals(7, failure.attempts)
            assertEquals("AirPlay control probe returned no status line", failure.error?.message)
            assertTrue(events.isEmpty())
        }
    }

    @Test fun closingFromResolutionCallbackDoesNotDispatchOrSelfJoin() {
        server().use { server ->
            closeOnResolution = true
            listener.serviceResolved(event(server))
            worker.join(1_200)
            assertFalse(worker.isAlive)
            assertTrue(events.poll() is CarPlayBonjourEvent.Resolved)
            assertTrue(events.isEmpty())
        }
    }

    @Test fun removalInterruptsReadAndAllowsIdenticalRediscovery() {
        server().use { server ->
            val record = event(server)
            listener.serviceResolved(record)
            request(server).use {
                listener.serviceRemoved(record)
                assertEquals(-1, it.getInputStream().read())
            }
            listener.serviceResolved(record)
            assertEquals(listOf(false, false), respond(server).map { it.updated })
        }
    }

    @Test fun closingWithAnActiveAndAQueuedProbeDiscardsBoth() {
        server().use { server ->
            listener.serviceResolved(event(server))
            request(server).use {
                listener.serviceResolved(event(server, "second"))
                events.clear()
                client.close()
                assertEquals(-1, it.getInputStream().read())
                listener.serviceResolved(event(server, "late"))
                assertFalse(worker.isAlive)
                assertTrue(events.isEmpty())
            }
        }
    }

    private fun server() = ServerSocket(0, 4, loopback).apply { soTimeout = 1_200 }

    private fun request(server: ServerSocket): Socket {
        val socket = server.accept()
        socket.soTimeout = 1_200
        val reader = socket.getInputStream().bufferedReader()
        assertEquals("GET /ctrl-int/1/connect HTTP/1.1", reader.readLine())
        while (!reader.readLine().isNullOrEmpty()) Unit
        return socket
    }

    private fun respond(
        server: ServerSocket,
        expectedAttempts: Int = 1,
    ): List<CarPlayBonjourEvent.ProbeDispatch> {
        request(server).use {
            it.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
        }
        val dispatches = mutableListOf<CarPlayBonjourEvent.ProbeDispatch>()
        var resolutions = 0
        while (true) {
            val result = events.poll(1_200, TimeUnit.MILLISECONDS) ?: error("No probe result")
            if (result is CarPlayBonjourEvent.ProbeDispatch) dispatches.add(result)
            if (result is CarPlayBonjourEvent.Resolved) resolutions++
            if (result is CarPlayBonjourEvent.Probed) {
                assertEquals(server.localPort, result.endpoint.port)
                assertEquals(expectedAttempts, result.attempts)
                assertEquals("HTTP/1.1 200 OK", result.statusLine)
                assertEquals(dispatches.count { it.attempt == 1 }, resolutions)
                return dispatches
            }
        }
    }

    private fun event(server: ServerSocket, name: String = "test", id: String = "id"): ServiceEvent {
        val info = ServiceInfo.create("_diplay-test._tcp.local.", name, server.localPort, 0, 0, mapOf("id" to id))
        ServiceInfoImpl::class.java.getDeclaredMethod("addAddress", Inet4Address::class.java).apply {
            isAccessible = true
            invoke(info, loopback)
        }
        return object : ServiceEvent(info) {
            override fun getDNS(): JmDNS = error("No DNS traffic expected")
            override fun getInfo(): ServiceInfo = info
            override fun getType(): String = info.type
            override fun getName(): String = name
        }
    }
}
