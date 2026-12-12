package com.shilapi.xcertplay.network

import java.net.InetAddress
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener
import javax.jmdns.impl.DNSStatefulObject
import javax.jmdns.impl.JmDNSImpl
import javax.jmdns.impl.ServiceInfoImpl
import javax.jmdns.impl.constants.DNSState
import org.junit.Assert.assertEquals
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
 * waits for the listener thread to end. In every run measured, that second part took a further full
 * second, waiting for a wake-up nothing sends while the thread was already on its way out. These
 * tests bound the second part only, and check the first part round by round so that it cannot be
 * shortened to make a close faster.
 *
 * The responder is created on the loopback address with the calls CarPlayBonjour makes in interface
 * mode, under test names and a test service type. Both waits are paced by the library, not by the
 * radio. The messages are really sent, and on a host whose multicast route does not stay on loopback
 * they go out on that host's network; see InterfaceMdnsStartupTest.
 */
class InterfaceMdnsShutdownTest {
    @Test fun afterTheGoodbyeTheCloseReturnsWithoutWaitingOutAnotherSecond() {
        val responder = responderOnLoopback()
        val service = testService()
        responder.registerService(service)
        Thread.sleep(300)

        val close = timedClose(responder)

        assertTrue("the service never reached the cancelled state", (service as ServiceInfoImpl).isCanceled)
        close.assertGoodbyeKeptItsPace()
        close.assertNoDeadTimeAfterTheGoodbye()
    }

    @Test fun anAnnouncedResponderClosesTheSameWay() {
        val responder = responderOnLoopback()
        val service = testService()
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

    /**
     * [roundsDoneMs]: when each goodbye round had been sent, [returnedMs]: when the close returned;
     * all measured from the start of the close.
     */
    private class TimedClose(val roundsDoneMs: List<Long>, val returnedMs: Long) {
        fun assertGoodbyeKeptItsPace() {
            assertEquals("goodbye rounds seen, at $roundsDoneMs ms", 3, roundsDoneMs.size)
            for (index in 1 until roundsDoneMs.size) {
                val gap = roundsDoneMs[index] - roundsDoneMs[index - 1]
                assertTrue("goodbye rounds ${index} and ${index + 1} were $gap ms apart, at $roundsDoneMs ms", gap >= ROUND_GAP_MIN_MS)
            }
        }

        fun assertNoDeadTimeAfterTheGoodbye() = assertTrue(
            "the close returned ${returnedMs - roundsDoneMs.last()} ms after the last goodbye round " +
                "(rounds at $roundsDoneMs ms, close $returnedMs ms)",
            returnedMs - roundsDoneMs.last() < MAX_AFTER_GOODBYE_MS,
        )
    }

    private fun timedClose(responder: JmDNS): TimedClose {
        val state = cancelStateOf(responder as JmDNSImpl)
        val started = System.nanoTime()
        // The responder's state moves one step each time a goodbye round has been sent:
        // CANCELING_1 -> CANCELING_2 -> CANCELING_3 -> CANCELED.
        val roundsDone = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val watcher = Thread {
            var awaiting = listOf(DNSState.CANCELING_2, DNSState.CANCELING_3, DNSState.CANCELED)
            while (awaiting.isNotEmpty() && !Thread.currentThread().isInterrupted) {
                val now = state()
                val reached = awaiting.indexOf(now)
                if (reached >= 0) {
                    val atMs = (System.nanoTime() - started) / 1_000_000
                    // A step the 2 ms sampling stepped over is recorded at the same instant, so a
                    // compressed goodbye shows up as rounds with no gap between them.
                    repeat(reached + 1) { roundsDone += atMs }
                    awaiting = awaiting.drop(reached + 1)
                }
                try { Thread.sleep(2) } catch (_: InterruptedException) { return@Thread }
            }
        }.apply { isDaemon = true; start() }
        responder.close()
        val returnedMs = (System.nanoTime() - started) / 1_000_000
        watcher.join(2_000)
        watcher.interrupt()
        return TimedClose(roundsDone.toList(), returnedMs)
    }

    /** Reads the responder's own state field; the library exposes only "cancelling" and "cancelled". */
    private fun cancelStateOf(responder: JmDNSImpl): () -> DNSState {
        val hostState = responder.localHost.javaClass.getDeclaredField("_state").apply { isAccessible = true }.get(responder.localHost)
        val field = DNSStatefulObject.DefaultImplementation::class.java.getDeclaredField("_state").apply { isAccessible = true }
        return { field.get(hostState) as DNSState }
    }

    private fun responderOnLoopback(): JmDNS {
        val responder = try {
            JmDNS.create(InetAddress.getByName("127.0.0.1"), RESPONDER_NAME)
        } catch (error: java.io.IOException) {
            // A host that cannot join the mDNS group on loopback cannot run this measurement.
            assumeNoException(error)
            throw error
        }
        responder.addServiceListener("_diplay-test-ctrl._tcp.local.", object : ServiceListener {
            override fun serviceAdded(event: ServiceEvent) = Unit
            override fun serviceRemoved(event: ServiceEvent) = Unit
            override fun serviceResolved(event: ServiceEvent) = Unit
        })
        return responder
    }

    private fun testService(): ServiceInfo = ServiceInfo.create(
        "_diplay-test._tcp.local.", "shutdown-test", 7000, 0, 0,
        mapOf("purpose" to "test"),
    )

    private companion object {
        const val RESPONDER_NAME = "diplay-shutdown-test"

        /**
         * RFC 6762 section 6: at least one second between multicasts of the same record. The library
         * sends its rounds a second apart; a little under that allows for timer and sampling jitter.
         */
        const val ROUND_GAP_MIN_MS = 950L

        /**
         * Unchanged, the library spent 1000 ms here. Closing the socket and seeing the listener
         * thread end takes a few milliseconds; the bound leaves room for a loaded test host.
         */
        const val MAX_AFTER_GOODBYE_MS = 400L
    }
}
