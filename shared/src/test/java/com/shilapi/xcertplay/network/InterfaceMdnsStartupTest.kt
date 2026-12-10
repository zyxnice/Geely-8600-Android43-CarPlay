package com.shilapi.xcertplay.network

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.jmdns.ServiceInfo
import javax.jmdns.impl.ServiceInfoImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Test

/**
 * CarPlayBonjour creates the interface responder and registers the AirPlay service inside the
 * wireless bring-up, before Bluetooth is connected, and returns without waiting. A responder may
 * answer for a name only after it has probed for it three times and announced it twice.
 *
 * The protocol sets the pace (RFC 6762 sections 8.1 and 8.3): a random 0-250 ms before the first
 * probe, 250 ms between probes, 250 ms after the last probe in which a conflict must still be
 * honoured, then two announcements a second apart. The library kept that pace only for a responder
 * whose host was already announced. A new one probed a second apart, as after a conflict, and so
 * could not answer for its service until about five seconds after it was created.
 *
 * The first tests are the part that changed: a responder that has met no conflict. The rest are
 * what must not change: the wait between the last probe and the first announcement and between the
 * announcements, the one-second pace after a conflict or a recovery, the limit on how often probing
 * may restart, and a close during probing. Two of them hold the thread that reports a conflict at
 * the point where another thread can register a service, because that is where a slower pace could
 * be lost.
 *
 * These are timings of the library on a test host. The messages are really sent: on a host whose
 * multicast route does not stay on loopback (a macOS host with a dual-stack Java socket is one) they
 * go out on that host's network, which is why the names are test names and nothing here is an AirPlay
 * or CarPlay service type. Whether a connection in the vehicle completes sooner depends on how this
 * wait overlaps Bluetooth and the phone joining the network, which no test here can show.
 */
class InterfaceMdnsStartupTest {
    @Test fun aNewResponderProbesAndAnnouncesAtTheProtocolsPace() = withResponder { responder, sinceCreated ->
        val service = testService("first")
        val registeredMs = sinceCreated()
        responder.registerService(service)
        awaitAnnounced(responder, service)

        val host = responder.timesOf(responder.probesFor(responder.localHost.name))
        val hostAnnounced = responder.timesOf(responder.announcementsOf(responder.localHost.name))
        val probes = responder.timesOf(responder.probesFor(service.qualifiedName))
        val announced = responder.timesOf(responder.announcementsOf(service.qualifiedName))
        val seen = "host probes $host announcements $hostAnnounced; service registered $registeredMs probes $probes announcements $announced (ms)"
        println("MDNS-STARTUP $seen")

        assertEquals(seen, 3, host.size)
        assertEquals(seen, 3, probes.size)
        assertEquals(seen, 2, hostAnnounced.size)
        assertEquals(seen, 2, announced.size)
        assertTrue("the host's first probe waited as if after a conflict: $seen", host[0] < FIRST_PROBE_BY_MS)
        assertTrue("the service's first probe waited as if after a conflict: $seen", probes[0] - registeredMs < FIRST_PROBE_BY_MS)
        for (timeline in listOf(host, probes)) {
            for (index in 1..2) {
                val gap = timeline[index] - timeline[index - 1]
                assertTrue("probes $gap ms apart, the protocol asks for 250: $seen", gap in PROBE_GAP_MIN_MS until PROBE_GAP_BELOW_MS)
            }
        }
        // Unchanged, and must stay: a full second after the last probe, and between the announcements.
        assertTrue("first announcement too soon after the last probe: $seen", hostAnnounced[0] - host[2] >= SECOND_MIN_MS)
        assertTrue("first announcement too soon after the last probe: $seen", announced[0] - probes[2] >= SECOND_MIN_MS)
        assertTrue("announcements too close: $seen", hostAnnounced[1] - hostAnnounced[0] >= SECOND_MIN_MS)
        assertTrue("announcements too close: $seen", announced[1] - announced[0] >= SECOND_MIN_MS)
        assertTrue("not announced until ${maxOf(hostAnnounced[1], announced[1])} ms: $seen", maxOf(hostAnnounced[1], announced[1]) < ANNOUNCED_BY_MS)
    }

    @Test fun theServiceIsAnsweredForOnlyOnceAnnouncedAndThatIsWellBeforeFiveSeconds() = withResponder { responder, sinceCreated ->
        val service = testService("asked")
        responder.registerService(service)
        val question = MdnsMessage.browseWantingDirectReply(QUESTION_ID, SERVICE_TYPE)
        var answeredMs = -1L
        var answer = ByteArray(0)
        // A real socket: the reply is addressed to it and has to arrive on it.
        DatagramSocket(0, LOOPBACK).use { asker ->
            asker.soTimeout = 80
            val packet = DatagramPacket(ByteArray(9000), 9000)
            while (answeredMs < 0 && sinceCreated() < 8_000) {
                responder.deliverQueryWantingDirectReply(question, LOOPBACK, asker.localPort)
                try {
                    asker.receive(packet)
                    answeredMs = sinceCreated()
                    answer = packet.data.copyOf(packet.length)
                } catch (_: SocketTimeoutException) {
                }
            }
        }

        val replies = responder.sent().filter { it.id == QUESTION_ID }
        val announcements = responder.announcementsOf(responder.localHost.name) + responder.announcementsOf(service.qualifiedName)
        val seen = "answer received $answeredMs ms; announcements host ${responder.timesOf(responder.announcementsOf(responder.localHost.name))} " +
            "service ${responder.timesOf(responder.announcementsOf(service.qualifiedName))} ms"
        println("MDNS-STARTUP $seen")
        assertTrue("the question was never answered: $seen", answeredMs >= 0)
        assertEquals(QUESTION_ID, MdnsMessage.idOf(answer))
        assertTrue("the answer does not name the service", String(answer, Charsets.ISO_8859_1).contains("asked"))
        assertEquals("announcements before the first answer: $seen", 4, announcements.count { it.atNanos < replies.first().atNanos })
        assertTrue("first answer only after $answeredMs ms: $seen", answeredMs < ANNOUNCED_BY_MS)
    }

    @Test fun afterAnotherHostDeniesTheNameProbingStartsAgainASecondApart() = withResponder { responder, sinceCreated ->
        val service = testService("denied")
        responder.registerService(service)
        val firstName = responder.localHost.name
        awaitProbe(responder, firstName)

        val deniedMs = sinceCreated()
        responder.deliverResponse(MdnsMessage.addressResponse(firstName, OTHER_HOST), OTHER_HOST)
        Thread.sleep(2_300)

        val renamed = responder.localHost.name
        assertEquals("$HOST-1.local.", renamed)
        val again = responder.timesOf(responder.probesFor(renamed))
        val seen = "denied at $deniedMs ms, probes for the new name at $again ms"
        println("MDNS-STARTUP $seen")
        assertTrue("fewer than two probes for the new name: $seen", again.size >= 2)
        assertTrue("probed again within a second of the conflict: $seen", again[0] - deniedMs >= SECOND_MIN_MS)
        assertTrue("probes after the conflict less than a second apart: $seen", again[1] - again[0] >= SECOND_MIN_MS)
        assertTrue("the old name was probed for after it was denied", responder.timesOf(responder.probesFor(firstName)).all { it <= deniedMs })
    }

    /**
     * Another host's probe for the same name wins the tie-break. The thread that reports it has
     * released the host for a new probe task but is not finished; a service registered at exactly
     * that moment starts the task that takes the host. That task must keep the one-second pace.
     */
    @Test fun aServiceRegisteredWhileALostTieBreakIsBeingHandledDoesNotBringTheFastPaceBack() = withResponder { responder, sinceCreated ->
        val firstName = responder.localHost.name
        awaitProbe(responder, firstName)
        val released = CountDownLatch(1)
        val resume = CountDownLatch(1)
        responder.pauseNextQueryBeforeItsReply { released.countDown(); resume.await(5, TimeUnit.SECONDS) }
        val handler = Thread { responder.deliverQuery(MdnsMessage.probeClaiming(firstName, OTHER_HOST), OTHER_HOST) }.apply { start() }
        assertTrue("the query never reached its reply step", released.await(5, TimeUnit.SECONDS))

        val service = testService("interleaved")
        val registeredMs = sinceCreated()
        responder.registerService(service)
        resume.countDown()
        handler.join(5_000)
        Thread.sleep(1_300)

        val renamed = responder.localHost.name
        assertEquals("$HOST-1.local.", renamed)
        val hostAgain = responder.timesOf(responder.probesFor(renamed))
        val serviceProbes = responder.timesOf(responder.probesFor(service.qualifiedName))
        val seen = "service registered at $registeredMs ms; probes for the new host name $hostAgain, for the service $serviceProbes ms"
        println("MDNS-STARTUP $seen")
        assertTrue("the new name was never probed for: $seen", hostAgain.isNotEmpty())
        assertTrue("the lost name was probed for again within a second: $seen", hostAgain[0] - registeredMs >= SECOND_MIN_MS)
        assertTrue("the service was probed for within a second of the conflict: $seen", serviceProbes.all { it - registeredMs >= SECOND_MIN_MS })
    }

    /** The same moment on the other path: a response denies a service, and the thread handling it is held on a later record. */
    @Test fun aServiceRegisteredWhileADeniedServiceIsBeingHandledDoesNotBringTheFastPaceBack() = withResponder { responder, sinceCreated ->
        val denied = testService("contested")
        responder.registerService(denied)
        val firstName = denied.qualifiedName
        awaitProbe(responder, firstName)
        val released = CountDownLatch(1)
        val resume = CountDownLatch(1)
        responder.pauseWhenRecordArrives(OTHER_HOST_NAME) { released.countDown(); resume.await(5, TimeUnit.SECONDS) }
        val handler = Thread {
            responder.deliverResponse(MdnsMessage.serviceResponse(firstName, 9, OTHER_HOST_NAME, OTHER_HOST), OTHER_HOST)
        }.apply { start() }
        assertTrue("the response never reached its address record", released.await(5, TimeUnit.SECONDS))

        val registeredMs = sinceCreated()
        responder.registerService(testService("bystander"))
        resume.countDown()
        handler.join(5_000)
        Thread.sleep(1_300)

        val renamed = denied.qualifiedName
        assertTrue("the denied service kept its name $renamed", renamed != firstName)
        val again = responder.timesOf(responder.probesFor(renamed))
        val seen = "second service registered at $registeredMs ms; probes for the renamed service $again ms"
        println("MDNS-STARTUP $seen")
        assertTrue("the renamed service was never probed for: $seen", again.isNotEmpty())
        assertTrue("the denied service was probed for again within a second: $seen", again[0] - registeredMs >= SECOND_MIN_MS)
    }

    @Test fun afterARecoveryProbingIsASecondApart() = withResponder { responder, sinceCreated ->
        val service = testService("recovered")
        responder.registerService(service)
        awaitProbe(responder, service.qualifiedName)

        val recoverMs = sinceCreated()
        responder.recover()
        val deadline = recoverMs + 9_000
        fun after() = responder.timesOf(responder.probesFor(responder.localHost.name)).filter { it > recoverMs }
        while (after().size < 2 && sinceCreated() < deadline) Thread.sleep(20)

        val again = after()
        val farewells = responder.timesOf(responder.sent().filter { message -> !message.query && message.answers.isNotEmpty() && message.answers.all { it.ttl == 0 } })
        val seen = "recover at $recoverMs ms, goodbyes $farewells, probes after it $again ms"
        println("MDNS-STARTUP $seen")
        assertTrue("fewer than two probes after the recovery: $seen", again.size >= 2)
        assertTrue("probes after a recovery less than a second apart: $seen", again[1] - again[0] >= SECOND_MIN_MS)
        farewells.lastOrNull()?.let { last ->
            assertTrue("probed within a second of the recovery's goodbye: $seen", again[0] - last >= SECOND_MIN_MS)
        }
    }

    /** The library's own fast case, which it had before: a service added to a host that is already announced. */
    @Test fun aServiceAddedToAnAnnouncedResponderStillProbesAtTheProtocolsPace() = withResponder { responder, sinceCreated ->
        val first = testService("early")
        responder.registerService(first)
        awaitAnnounced(responder, first)

        val late = testService("late")
        val registeredMs = sinceCreated()
        responder.registerService(late)
        while (responder.probesFor(late.qualifiedName).size < 3 && sinceCreated() < registeredMs + 2_500) Thread.sleep(20)

        val probes = responder.timesOf(responder.probesFor(late.qualifiedName))
        val seen = "registered at $registeredMs ms, probes $probes ms"
        println("MDNS-STARTUP $seen")
        assertEquals(seen, 3, probes.size)
        assertTrue(seen, probes[0] - registeredMs < FIRST_PROBE_BY_MS)
        assertTrue(seen, probes[1] - probes[0] in PROBE_GAP_MIN_MS until PROBE_GAP_BELOW_MS)
        assertTrue(seen, probes[2] - probes[1] in PROBE_GAP_MIN_MS until PROBE_GAP_BELOW_MS)
    }

    /** The library slows down once probing has been started ten times within five seconds; the new pace must not get round that. */
    @Test fun theTenthProbeTaskWithinFiveSecondsStillWaitsASecond() = withResponder { responder, sinceCreated ->
        // The responder's own start was the first; each registration starts another.
        val services = (2..10).map { testService("burst$it") }
        val registeredMs = services.map { service -> sinceCreated().also { responder.registerService(service) } }
        assertEquals(10, responder.throttle)
        Thread.sleep(1_400)

        val ninth = responder.timesOf(responder.probesFor(services[7].qualifiedName))
        val tenth = responder.timesOf(responder.probesFor(services[8].qualifiedName))
        val seen = "ninth task started ${registeredMs[7]} probes $ninth; tenth started ${registeredMs[8]} probes $tenth (ms)"
        println("MDNS-STARTUP $seen")
        assertTrue("the ninth task did not probe at the protocol's pace: $seen", ninth.isNotEmpty() && ninth[0] - registeredMs[7] < FIRST_PROBE_BY_MS)
        assertTrue("the tenth task never probed: $seen", tenth.isNotEmpty())
        assertTrue("the tenth task probed within a second: $seen", tenth[0] - registeredMs[8] >= SECOND_MIN_MS)
    }

    @Test fun aCloseDuringProbingSendsNoFurtherProbeAndNeverAnnounces() {
        val responder = create()
        try {
            val service = testService("closing")
            responder.registerService(service)
            awaitProbe(responder, service.qualifiedName)

            val closingNanos = System.nanoTime()
            responder.close()
            val closedNanos = System.nanoTime()
            Thread.sleep(1_300)

            assertTrue("a probe was sent after the close began", responder.sent().none { it.query && it.atNanos > closingNanos })
            assertTrue("a message was sent after the close returned", responder.sent().none { it.atNanos > closedNanos })
            assertTrue(
                "an announcement was sent although the close came during probing",
                responder.sent().none { message -> !message.query && message.answers.any { it.ttl > 0 } },
            )
            assertTrue("the service was not cancelled", (service as ServiceInfoImpl).isCanceled)
            assertTrue("the host was not cancelled", responder.isCanceled)
        } finally {
            responder.forget()
        }
    }

    private fun withResponder(test: (ObservedResponder, () -> Long) -> Unit) {
        val createdNanos = System.nanoTime()
        val responder = create()
        try {
            created[responder] = createdNanos
            test(responder) { (System.nanoTime() - createdNanos) / 1_000_000 }
        } finally {
            responder.close()
            created.remove(responder)
            responder.forget()
        }
    }

    private val created = java.util.concurrent.ConcurrentHashMap<ObservedResponder, Long>()

    /** Milliseconds from just before the responder was created. */
    private fun ObservedResponder.timesOf(messages: List<ObservedResponder.Sent>): List<Long> =
        messages.map { (it.atNanos - created.getValue(this)) / 1_000_000 }

    private fun create(): ObservedResponder = try {
        ObservedResponder(LOOPBACK, HOST)
    } catch (error: java.io.IOException) {
        // A host that cannot join the mDNS group cannot run this measurement.
        assumeNoException(error)
        throw error
    }

    private fun awaitProbe(responder: ObservedResponder, name: String) {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (responder.probesFor(name).isEmpty() && System.nanoTime() < deadline) Thread.sleep(2)
        assertTrue("no probe for $name within three seconds", responder.probesFor(name).isNotEmpty())
    }

    private fun awaitAnnounced(responder: ObservedResponder, service: ServiceInfo) {
        val deadline = System.nanoTime() + 9_000_000_000L
        while (!(responder.isAnnounced && (service as ServiceInfoImpl).isAnnounced) && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue("not announced within nine seconds", responder.isAnnounced && (service as ServiceInfoImpl).isAnnounced)
    }

    private fun testService(name: String): ServiceInfo = ServiceInfo.create(SERVICE_TYPE, name, 7000, 0, 0, mapOf("purpose" to "test"))

    private companion object {
        val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")

        /** Compares higher than loopback, so its probe wins the tie-break. */
        val OTHER_HOST: InetAddress = InetAddress.getByName("127.0.0.9")
        const val OTHER_HOST_NAME = "diplay-startup-other.local."
        const val HOST = "diplay-startup-test"
        const val SERVICE_TYPE = "_diplay-test._tcp.local."
        const val QUESTION_ID = 0x4242

        /** The protocol's pace puts the first probe within 250 ms; the pace after a conflict puts it at 1000 ms. */
        const val FIRST_PROBE_BY_MS = 700L

        /** 250 ms apart by the library's timer; the lower bound allows for a slow first send, the upper one is still well short of a second. */
        const val PROBE_GAP_MIN_MS = 225L
        const val PROBE_GAP_BELOW_MS = 700L

        /** A second by the library's timer; a little under it allows for timer jitter, as in InterfaceMdnsShutdownTest. */
        const val SECOND_MIN_MS = 950L

        /** At the protocol's pace both names are announced about 2.7 s after creation; a second apart throughout, not before 5 s. */
        const val ANNOUNCED_BY_MS = 4_000L
    }
}
