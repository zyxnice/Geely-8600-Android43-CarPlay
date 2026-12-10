package com.shilapi.xcertplay.network

import java.net.InetAddress
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener
import javax.jmdns.impl.JmDNSImpl
import javax.jmdns.impl.ServiceInfoImpl
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Test

/**
 * Every wireless teardown closes the interface mDNS responder and waits for it: a failed bring-up
 * before it reports the failure, a retry or reconnect before the next attempt may start, and a
 * disconnect before the home screen is released. A first connection after a cold start has no
 * responder to close and is not affected.
 *
 * A close has two parts. First the goodbye: three rounds one second apart, which is the pace the
 * protocol asks for (RFC 6762 section 6) and must stay. Then the socket is closed and the close
 * waits for the listener thread to end. That second part used to take a further full second after
 * the thread was already gone, waiting for a wake-up nothing sends. These tests bound the second
 * part only, and check that the first part was not shortened to get there.
 *
 * The responder runs on loopback with the calls CarPlayBonjour makes in interface mode. Both waits
 * are paced by the library, not by the radio. Nothing is sent to a real network.
 */
class InterfaceMdnsShutdownTest {
    @Test fun afterTheGoodbyeTheCloseReturnsWithoutWaitingOutAnotherSecond() {
        val responder = responderOnLoopback()
        val service = airPlayService()
        responder.registerService(service)
        Thread.sleep(300)

        val close = timedClose(responder)

        assertTrue("the service never reached the cancelled state", (service as ServiceInfoImpl).isCanceled)
        close.assertGoodbyeKeptItsPace()
        close.assertNoDeadTimeAfterTheGoodbye()
    }

    @Test fun anAnnouncedResponderClosesTheSameWay() {
        val responder = responderOnLoopback()
        val service = airPlayService()
        responder.registerService(service)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!(service as ServiceInfoImpl).isAnnounced && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue("the service was never announced", service.isAnnounced)

        val close = timedClose(responder)

        assertTrue("the service never reached the cancelled state", service.isCanceled)
        close.assertGoodbyeKeptItsPace()
        close.assertNoDeadTimeAfterTheGoodbye()
    }

    @Test fun aResponderWithoutAServiceClosesTheSameWay() {
        val responder = responderOnLoopback()
        Thread.sleep(300)

        val close = timedClose(responder)

        close.assertGoodbyeKeptItsPace()
        close.assertNoDeadTimeAfterTheGoodbye()
    }

    @Test fun theListenerThreadIsGoneWhenTheCloseReturns() {
        val responder = responderOnLoopback()
        val listener = Thread.getAllStackTraces().keys.single { it.name == "SocketListener($RESPONDER_NAME)" }
        assertTrue("the listener thread should be running before the close", listener.isAlive)

        responder.close()

        // Read at once, with no grace period: the close itself has to have waited for the thread.
        assertTrue("the close returned while the listener thread was still alive", !listener.isAlive)
    }

    /** When the goodbye finished and when the close returned, both measured from the start of the close. */
    private class TimedClose(val goodbyeDoneMs: Long, val returnedMs: Long) {
        fun assertGoodbyeKeptItsPace() = assertTrue(
            "the goodbye finished after $goodbyeDoneMs ms; three rounds a second apart take about 2000",
            goodbyeDoneMs >= GOODBYE_MIN_MS,
        )

        fun assertNoDeadTimeAfterTheGoodbye() = assertTrue(
            "the close returned ${returnedMs - goodbyeDoneMs} ms after the goodbye finished " +
                "(goodbye $goodbyeDoneMs ms, close $returnedMs ms)",
            returnedMs - goodbyeDoneMs < MAX_AFTER_GOODBYE_MS,
        )
    }

    private fun timedClose(responder: JmDNS): TimedClose {
        val impl = responder as JmDNSImpl
        val started = System.nanoTime()
        val goodbyeDoneNs = java.util.concurrent.atomic.AtomicLong()
        val watcher = Thread {
            // The responder is cancelled once the last goodbye round has been sent.
            while (!impl.isCanceled && !Thread.currentThread().isInterrupted) {
                try { Thread.sleep(5) } catch (_: InterruptedException) { return@Thread }
            }
            goodbyeDoneNs.set(System.nanoTime())
        }.apply { isDaemon = true; start() }
        responder.close()
        val returnedNs = System.nanoTime()
        watcher.join(2_000)
        watcher.interrupt()
        assertTrue("the responder never reached the cancelled state", goodbyeDoneNs.get() != 0L)
        return TimedClose((goodbyeDoneNs.get() - started) / 1_000_000, (returnedNs - started) / 1_000_000)
    }

    private fun responderOnLoopback(): JmDNS {
        val responder = try {
            JmDNS.create(InetAddress.getByName("127.0.0.1"), RESPONDER_NAME)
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
        const val RESPONDER_NAME = "diplay-shutdown-test"

        /** Rounds at 0, 1 and 2 seconds; a little under 2000 allows for timer granularity. */
        const val GOODBYE_MIN_MS = 1_900L

        /**
         * Unchanged, the library spent 1000 ms here. Closing the socket and seeing the listener
         * thread end takes a few milliseconds; the bound leaves room for a loaded test host.
         */
        const val MAX_AFTER_GOODBYE_MS = 400L
    }
}
