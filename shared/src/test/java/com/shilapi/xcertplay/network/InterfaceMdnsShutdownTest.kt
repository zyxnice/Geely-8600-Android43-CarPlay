package com.shilapi.xcertplay.network

import java.net.InetAddress
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener
import javax.jmdns.impl.ServiceInfoImpl
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Test

/**
 * Every wireless teardown closes the interface mDNS responder and waits for it: a failed bring-up
 * before it reports the failure, a retry or reconnect before the next attempt may start, and a
 * disconnect before the home screen is released. The wait is paced by timers inside the vendored
 * library, not by the radio, so it is the same on the vehicle as here.
 *
 * The responder runs on loopback with the calls CarPlayBonjour makes in interface mode. Nothing is
 * sent to a real network.
 */
class InterfaceMdnsShutdownTest {
    @Test fun closingTheResponderDoesNotHoldATeardownForSeconds() {
        val responder = responderOnLoopback()
        val service = airPlayService()
        responder.registerService(service)
        Thread.sleep(300)

        val started = System.nanoTime()
        responder.close()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertTrue("closing the responder took $elapsedMs ms", elapsedMs < MAX_CLOSE_MS)
        // The goodbye sequence ran to its end; the close did not give up on it.
        assertTrue("the service never reached the cancelled state", (service as ServiceInfoImpl).isCanceled)
    }

    @Test fun closingAnAnnouncedResponderIsAsQuickAndAlsoFinishesItsGoodbye() {
        val responder = responderOnLoopback()
        val service = airPlayService()
        responder.registerService(service)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!(service as ServiceInfoImpl).isAnnounced && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue("the service was never announced", service.isAnnounced)

        val started = System.nanoTime()
        responder.close()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertTrue("closing the announced responder took $elapsedMs ms", elapsedMs < MAX_CLOSE_MS)
        assertTrue("the service never reached the cancelled state", service.isCanceled)
    }

    @Test fun aResponderWithoutAServiceClosesWithinTheSameBound() {
        val responder = responderOnLoopback()
        Thread.sleep(300)
        val started = System.nanoTime()
        responder.close()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("closing an empty responder took $elapsedMs ms", elapsedMs < MAX_CLOSE_MS)
    }

    private fun responderOnLoopback(): JmDNS {
        val responder = try {
            JmDNS.create(InetAddress.getByName("127.0.0.1"), "diplay-shutdown-test")
        } catch (error: java.io.IOException) {
            // A host that cannot join the mDNS group on loopback cannot run this measurement.
            assumeNoException(error)
            throw error
        }
        responder.addServiceListener("_carplay-ctrl._tcp.local.", object : ServiceListener {
            override fun serviceAdded(event: ServiceEvent) = Unit
            override fun serviceRemoved(event: ServiceEvent) = Unit
            override fun serviceResolved(event: ServiceEvent) = Unit
        })
        return responder
    }

    private fun airPlayService(): ServiceInfo = ServiceInfo.create(
        "_airplay._tcp.local.", "shutdown-test", 7000, 0, 0,
        mapOf("deviceid" to "02:00:00:00:00:02", "features" to "0x44540380,0x61"),
    )

    private companion object {
        /**
         * Unchanged, the library took 3.0 s: goodbye rounds at 0, 1 and 2 s, then a full second waiting
         * for a wake-up from the listener thread that nothing sends. Either wait alone is over this
         * bound; with both shortened a close measures about 0.5 s on the development host.
         */
        const val MAX_CLOSE_MS = 1_000L
    }
}
