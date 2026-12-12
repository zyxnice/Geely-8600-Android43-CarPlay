package com.shilapi.xcertplay.orchestration

import com.shilapi.xcertplay.orchestration.ConnectionTimeline.Event
import com.shilapi.xcertplay.orchestration.ConnectionTimeline.Outcome
import com.shilapi.xcertplay.orchestration.ConnectionTimeline.Trigger
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test

class ConnectionTimelineTest {
    private val nowNs = AtomicLong(5_000_000_000L)
    private val lines = Collections.synchronizedList(mutableListOf<String>())
    private val timeline = ConnectionTimeline(clock = nowNs::get, sink = { lines.add(it) })

    private fun advance(millis: Long) { nowNs.addAndGet(millis * 1_000_000L) }
    private fun ConnectionTimeline.Attempt.after(millis: Long, event: Event) { advance(millis); mark(event) }
    private fun linesOf(attempt: ConnectionTimeline.Attempt) = lines.filter { it.contains(" attempt=${attempt.id} ") }
    private fun field(line: String, key: String) = Regex(" $key=([^ ]+)").find(line)?.groupValues?.get(1)
    private fun listed(attempt: ConnectionTimeline.Attempt, kind: String): Map<String, Long> =
        linesOf(attempt).filter { it.contains(" summary=$kind ") }.flatMap { field(it, kind)!!.split(',') }
            .associate { it.substringBefore('+') to it.substringAfter('+').toLong() }

    @Test fun aQueuedConfigurationIsNotProofOfTransportWrite() {
        val attempt = timeline.begin(Trigger.USER, "wifi", 2)
        attempt.after(10, Event.WIFI_CONFIG_SENT)
        attempt.after(20, Event.AIRPLAY_FIRST_REQUEST)
        attempt.end(Outcome.FAILED)
        assertFalse(listed(attempt, "spans").containsKey("config_to_request"))
    }

    @Test fun startupWriteAndRecoveryUseDistinctClocksAndWriteFailureIsNotASuccess() {
        val attempt = timeline.begin(Trigger.RETRY_AFTER_LOSS, "wifi", 3)
        attempt.recordLossStart(nowNs.get() - 2_000_000_000L)
        attempt.recordMfiStartup(13, true)
        val config = com.shilapi.xcertplay.transport.Iap2WirelessControlStage.WIFI_CONFIG_SENT
        val start = com.shilapi.xcertplay.transport.Iap2WirelessControlStage.CARPLAY_START_SENT
        attempt.after(20, Event.IAP2_LINK)
        attempt.after(80, Event.IAP2_READY)
        attempt.after(10, Event.IAP2_AUTHENTICATED)
        val queued = nowNs.get()
        advance(100)
        attempt.writeCompleted(config, queued, nowNs.get())
        attempt.writeFailed(start)
        attempt.after(10, Event.AIRPLAY_FIRST_REQUEST)
        attempt.after(50, Event.MAIN_FIRST_FRAME)
        attempt.mark(Event.REVEALED)
        attempt.mark(Event.TEXTURE_FIRST_UPDATE)
        assertEquals(80L, listed(attempt, "spans")["iap2_ready"])
        assertEquals(110L, attempt.at(Event.WIFI_CONFIG_SENT))
        assertEquals(210L, attempt.at(Event.WIFI_CONFIG_WRITTEN))
        assertEquals(10L, listed(attempt, "spans")["iap2_auth"])
        assertEquals(10L, listed(attempt, "spans")["config_to_request"])
        assertTrue(lines.any { "queueToWriteUs=100000" in it })
        assertTrue(lines.any { "lossToDisplayMs=2270" in it })
        assertTrue(lines.any { "validationMs=13 reused=1" in it })
        assertNotNull(attempt.at(Event.START_SESSION_WRITE_FAILED))
        assertNull(attempt.at(Event.START_SESSION_WRITTEN))
    }

    private fun wirelessUpToFirstFrame(attempt: ConnectionTimeline.Attempt) {
        attempt.after(40, Event.CONTROLLER_CREATED)
        attempt.after(5, Event.CONTROLLER_STARTED)
        attempt.after(30, Event.MFI_READY)
        attempt.after(1, Event.HOTSPOT_BEGIN)
        attempt.after(300, Event.HOTSPOT_READY)
        attempt.after(60, Event.LISTENER_READY)
        attempt.after(1, Event.BONJOUR_BEGIN)
        attempt.after(20, Event.BONJOUR_STARTED)
        attempt.bluetoothBackend("Android")
        attempt.after(1, Event.BT_BEGIN)
        attempt.after(1400, Event.BT_CONNECTED)
        attempt.after(10, Event.IAP2_LINK)
        attempt.after(300, Event.IAP2_IDENTIFIED)
        attempt.after(500, Event.IAP2_AUTHENTICATED)
        attempt.after(100, Event.WIFI_CONFIG_SENT)
        attempt.after(0, Event.WIFI_CONFIG_WRITTEN)
        attempt.after(2500, Event.AIRPLAY_FIRST_REQUEST)
        attempt.after(600, Event.AIRPLAY_RECORD)
        attempt.after(100, Event.IAP2_TUNNEL_READY)
        attempt.after(50, Event.HANDOFF_DONE)
        attempt.after(200, Event.MAIN_STREAM_BEGIN)
        attempt.after(400, Event.MAIN_FIRST_FRAME)
    }

    @Test fun totalRunsFromTheRequestToThePictureAndNeitherRecordNorHandoffEndsTheAttempt() {
        val attempt = timeline.begin(Trigger.USER, "wifi", hostGeneration = 3)
        wirelessUpToFirstFrame(attempt)
        // RECORD, the handoff and even the first decoded picture are steps, not the end.
        assertTrue(attempt.isOpen)
        assertTrue(linesOf(attempt).none { it.contains(" summary=") })
        attempt.after(30, Event.REVEALED)
        assertTrue("a reveal is a view state; the view has not taken a picture yet", attempt.isOpen)
        attempt.after(16, Event.TEXTURE_FIRST_UPDATE)
        assertEquals(Outcome.DISPLAYED, attempt.endedAs)

        val request = linesOf(attempt).first()
        assertEquals("CONNECTION_TIMING attempt=${attempt.id} gen=3 event=request tMs=0 trigger=user transport=wifi", request)
        val end = linesOf(attempt).single { it.contains(" summary=end ") }
        assertEquals("displayed", field(end, "outcome"))
        assertEquals("6664", field(end, "totalMs"))
        assertEquals("6618", field(end, "firstFrameMs"))
        assertEquals("6648", field(end, "revealMs"))
        assertEquals("6664", field(end, "textureMs"))
        assertEquals("Android", field(end, "backend"))
        assertEquals("user", field(end, "trigger"))
        assertEquals("Android", field(linesOf(attempt).single { it.contains(" event=bt_connected ") }, "backend"))

        val marks = listed(attempt, "marks")
        assertEquals(0L, marks["request"])
        assertEquals(40L, marks["ctl_created"])
        assertEquals(6018L, marks["handoff_done"])
        assertEquals(Event.values().count { attempt.at(it) != null }, marks.size)
        val spans = listed(attempt, "spans")
        assertEquals(300L, spans["hotspot"])
        assertEquals(1400L, spans["bt_connect"])
        assertEquals(2500L, spans["config_to_request"])
        assertEquals(400L, spans["first_frame"])
        assertEquals(30L, spans["reveal"])
    }

    @Test fun overlappingStagesAreReportedSeparatelyAndNeverAddedUpIntoTheTotal() {
        val attempt = timeline.begin(Trigger.AUTO_START, "wifi", 1)
        attempt.after(10, Event.CONTROLLER_STARTED)
        attempt.after(0, Event.HOTSPOT_BEGIN)
        attempt.after(0, Event.BONJOUR_BEGIN)
        attempt.after(0, Event.BT_BEGIN)
        // Three stages run side by side for the same 1000 ms.
        attempt.after(1000, Event.HOTSPOT_READY)
        attempt.after(0, Event.BONJOUR_STARTED)
        attempt.after(0, Event.BT_CONNECTED)
        advance(90)
        assertTrue(attempt.end(Outcome.CANCELLED))
        val spans = listed(attempt, "spans")
        assertEquals(1000L, spans["hotspot"])
        assertEquals(1000L, spans["bonjour_start"])
        assertEquals(1000L, spans["bt_connect"])
        val end = linesOf(attempt).single { it.contains(" summary=end ") }
        assertEquals("1100", field(end, "totalMs"))
        assertTrue(spans.values.sum() > 1100L)
        assertTrue(linesOf(attempt).filter { it.contains(" summary=spans ") }.all { it.contains(" overlap=1 ") })
    }

    @Test fun aRepeatedFirstFrameKeepsTheFirstTimeAndWritesOneLine() {
        val attempt = timeline.begin(Trigger.USER, "wifi", 1)
        attempt.after(100, Event.MAIN_STREAM_BEGIN)
        attempt.after(700, Event.MAIN_FIRST_FRAME)
        repeat(50) { attempt.after(16, Event.MAIN_FIRST_FRAME) }
        // A replacement main stream starts and renders again inside the same attempt.
        attempt.after(5, Event.MAIN_STREAM_BEGIN)
        attempt.after(5, Event.MAIN_FIRST_FRAME)
        assertEquals(800L, attempt.at(Event.MAIN_FIRST_FRAME))
        assertEquals(100L, attempt.at(Event.MAIN_STREAM_BEGIN))
        assertEquals(1, linesOf(attempt).count { it.contains(" event=main_first_frame ") })
        assertEquals(52, attempt.duplicateCount)
        attempt.end(Outcome.CLOSED)
        assertEquals("52", field(linesOf(attempt).single { it.contains(" summary=end ") }, "duplicates"))
    }

    @Test fun cancelFailureAndRestartEachCloseTheRecordAndTheFirstEndWins() {
        val cancelled = timeline.begin(Trigger.USER, "wifi", 1).also { it.after(900, Event.BT_BEGIN) }
        advance(300)
        assertTrue(cancelled.end(Outcome.CANCELLED))
        assertFalse("the controller's own close comes later and must not rewrite the outcome", cancelled.end(Outcome.CLOSED))
        val failed = timeline.begin(Trigger.USER_RETRY, "usb", 2).also { it.after(200, Event.USB_DISCOVER) }
        advance(15_000)
        assertTrue(failed.end(Outcome.FAILED, "IOException"))
        assertFalse(failed.end(Outcome.FAILED, "status"))
        val restarted = timeline.begin(Trigger.RETRY_AFTER_LOSS, "wifi", 3)
        advance(50)
        assertTrue(restarted.end(Outcome.RESTARTED))

        fun end(attempt: ConnectionTimeline.Attempt) = linesOf(attempt).single { it.contains(" summary=end ") }
        assertEquals("cancelled", field(end(cancelled), "outcome"))
        assertEquals("1200", field(end(cancelled), "totalMs"))
        assertEquals("failed", field(end(failed), "outcome"))
        assertEquals("IOException", field(end(failed), "failureClass"))
        assertEquals("15200", field(end(failed), "totalMs"))
        assertEquals("usb", field(end(failed), "transport"))
        assertEquals("restarted", field(end(restarted), "outcome"))
        assertEquals("retry_after_loss", field(end(restarted), "trigger"))
        for (attempt in listOf(cancelled, failed, restarted)) {
            assertEquals(1, linesOf(attempt).count { it.contains(" summary=end ") })
            assertNull(field(end(attempt), "firstFrameMs"))
        }
    }

    @Test fun aSupersededOwnersLateCallbacksReachNeitherItsOwnRecordNorTheNextAttempt() {
        val old = timeline.begin(Trigger.USER, "wifi", 4)
        old.after(100, Event.MAIN_STREAM_BEGIN)
        assertTrue(old.end(Outcome.RESTARTED))
        val oldLines = linesOf(old).size
        val next = timeline.begin(Trigger.RETRY_AFTER_LOSS, "wifi", 5)
        assertNotEquals(old.id, next.id)
        val nextLines = linesOf(next).size

        // The old decoder, view and controller report after the generation moved on.
        advance(400)
        assertFalse(old.mark(Event.MAIN_FIRST_FRAME))
        assertFalse(old.mark(Event.TEXTURE_FIRST_UPDATE))
        assertFalse(old.mark(Event.REVEALED))
        assertFalse(old.end(Outcome.FAILED, "IOException"))

        assertEquals(oldLines, linesOf(old).size)
        assertEquals(nextLines, linesOf(next).size)
        assertEquals(Outcome.RESTARTED, old.endedAs)
        assertEquals(3, old.droppedAfterEndCount)
        assertNull(old.at(Event.MAIN_FIRST_FRAME))
        assertTrue(next.isOpen)
        assertNull(next.at(Event.MAIN_FIRST_FRAME))
        assertNull(next.at(Event.REVEALED))
    }

    @Test fun anAttemptThatWasShownIgnoresTheLaterLossOfThatSession() {
        val attempt = timeline.begin(Trigger.USER, "wifi", 1)
        attempt.after(500, Event.MAIN_FIRST_FRAME)
        attempt.after(10, Event.TEXTURE_FIRST_UPDATE)
        attempt.after(10, Event.REVEALED)
        assertEquals(Outcome.DISPLAYED, attempt.endedAs)
        advance(600_000)
        assertFalse(attempt.end(Outcome.FAILED, "IOException"))
        assertFalse(attempt.end(Outcome.RESTARTED))
        assertEquals("520", field(linesOf(attempt).single { it.contains(" summary=end ") }, "totalMs"))
    }

    @Test fun theControllersOwnRestartStartsANewAttemptThatNamesItsParentUnlessTheOwnerGaveUp() {
        val first = timeline.begin(Trigger.USER, "wifi", 2)
        first.bluetoothBackend("H52-ANW")
        first.after(700, Event.BT_BEGIN)
        val second = first.successor(Trigger.INTERNAL_RETRY)
        assertEquals(Outcome.RESTARTED, first.endedAs)
        assertTrue(second.isOpen)
        val request = linesOf(second).first()
        assertEquals("internal_retry", field(request, "trigger"))
        assertEquals(first.id.toString(), field(request, "parent"))
        assertEquals("0", field(request, "tMs"))
        second.after(10, Event.BT_BEGIN)
        assertEquals("H52-ANW", field(linesOf(second).single { it.contains(" event=bt_begin ") }, "backend"))

        assertTrue(second.end(Outcome.CANCELLED))
        val before = lines.size
        val none = second.successor(Trigger.INTERNAL_RETRY)
        assertFalse(none.isOpen)
        assertFalse(none.mark(Event.BT_BEGIN))
        assertEquals("a cancelled owner gets no new record", before, lines.size)
    }

    @Test fun everyLineStaysShortAndCarriesOnlyLabelsAndNumbers() {
        val attempt = timeline.begin(Trigger.DISPLAY_CHANGE, "wi fi:01:02:03:04:05:06", 2147483647)
        attempt.bluetoothBackend("a b=c 10.0.0.1")
        for (event in Event.values()) if (event != Event.REVEALED) attempt.after(123_456, event)
        attempt.end(Outcome.FAILED, "javax.net.ssl.SSLHandshakeException: peer 01:02:03:04:05:06 token=abc")
        val allowed = Regex("^CONNECTION_TIMING( [A-Za-z]+=[A-Za-z0-9_$+,-]+)+$")
        for (line in linesOf(attempt)) {
            assertTrue(line, line.length <= 400)
            assertTrue(line, allowed.matches(line))
        }
        assertTrue(linesOf(attempt).count { it.contains(" summary=marks ") } > 1)
        assertEquals(Event.values().size - 1, listed(attempt, "marks").size)
        assertFalse(lines.any { it.contains("01:02") || it.contains("10.0.0.1") || it.contains("token=") })
    }

    @Test fun oneEventReportedFromManyThreadsIsRecordedOnce() {
        val attempt = timeline.begin(Trigger.USER, "wifi", 1)
        attempt.mark(Event.MAIN_FIRST_FRAME)
        val start = CountDownLatch(1)
        val threads = (1..16).map {
            Thread { start.await(); repeat(200) { attempt.mark(Event.TEXTURE_FIRST_UPDATE); attempt.mark(Event.REVEALED) } }
                .apply { start() }
        }
        start.countDown()
        threads.forEach { it.join(TimeUnit.SECONDS.toMillis(10)) }
        assertEquals(Outcome.DISPLAYED, attempt.endedAs)
        assertEquals(1, linesOf(attempt).count { it.contains(" event=texture_first_update ") })
        assertEquals(1, linesOf(attempt).count { it.contains(" event=revealed ") })
        assertEquals(1, linesOf(attempt).count { it.contains(" summary=end ") })
        assertEquals(16 * 200 * 2 - 2, attempt.duplicateCount + attempt.droppedAfterEndCount)
    }

    @Test fun aSinkThatThrowsDoesNotReachTheCaller() {
        val broken = ConnectionTimeline(clock = nowNs::get, sink = { throw IllegalStateException("disk") })
        val attempt = broken.begin(Trigger.USER, "wifi", 1)
        assertTrue(attempt.mark(Event.BT_BEGIN))
        assertTrue(attempt.end(Outcome.CANCELLED))
    }

    @Test fun onlyStatusesThatAreStepsOfAConnectionBecomeEventsAndWirelessActiveIsTheHandoffNotAPicture() {
        assertEquals(Event.HANDOFF_DONE, CarPlayStatus.WirelessActive.timingEvent())
        assertEquals(Event.HOTSPOT_BEGIN, CarPlayStatus.StartingHotspot.timingEvent())
        assertEquals(Event.HOTSPOT_READY, CarPlayStatus.HotspotReady("n", "5GHz", 149, "b", "a", "x").timingEvent())
        assertNull(CarPlayStatus.Failed("x").timingEvent())
        assertNull(CarPlayStatus.WaitingForWifiJoin.timingEvent())
        assertEquals(Event.WIFI_CONFIG_SENT,
            com.shilapi.xcertplay.transport.Iap2WirelessControlStage.POST_TRANSPORT_WIFI_CONFIG_SENT.timingEvent())
        assertEquals(Event.START_SESSION_SENT,
            com.shilapi.xcertplay.transport.Iap2WirelessControlStage.CARPLAY_START_SENT.timingEvent())
    }
    @Test fun aMainStreamBelongsToTheAttemptThatSetItUpAndItsPictureIsLookedUpByEpoch() {
        val streams = MainStreamTiming()
        val first = timeline.begin(Trigger.USER, "wifi", 1)
        streams.setup(first) { advance(10); streams.streamBegan(1) }
        assertEquals(10L, first.at(Event.MAIN_STREAM_BEGIN))
        assertSame(first, streams.attemptOf(1))
        advance(40)
        streams.firstPicture(1)
        assertEquals(50L, first.at(Event.MAIN_FIRST_FRAME))

        // The same owner connects again; the previous stream is still the sink's current one.
        val retry = first.successor(Trigger.INTERNAL_RETRY)
        assertSame("until its own stream is set up, the sink's stream is still the previous attempt's", first, streams.attemptOf(1))
        streams.firstPicture(1)
        assertNull(retry.at(Event.MAIN_FIRST_FRAME))

        // The stream ends (the sink moves to epoch 2 without a setup), then the retry sets up epoch 3.
        assertNull(streams.attemptOf(2))
        streams.setup(retry) { advance(5); streams.streamBegan(3) }
        assertSame(retry, streams.attemptOf(3))
        assertNull("an earlier epoch has no owner any more", streams.attemptOf(1))
        streams.firstPicture(1) // a superseded decoder, late
        assertNull(retry.at(Event.MAIN_FIRST_FRAME))
        advance(30)
        streams.firstPicture(3)
        assertEquals(5L, retry.at(Event.MAIN_STREAM_BEGIN))
        assertEquals(35L, retry.at(Event.MAIN_FIRST_FRAME))
        assertEquals(1, linesOf(retry).count { it.contains(" event=main_first_frame ") })
        // The previous stream's repeated picture went to its own, ended attempt and was dropped there.
        assertEquals(1, first.droppedAfterEndCount)
        assertEquals(1, linesOf(first).count { it.contains(" event=main_first_frame ") })
    }

    @Test fun aStreamSetUpForASupersededRunOrOutsideASetupBelongsToNoAttempt() {
        val streams = MainStreamTiming()
        val attempt = timeline.begin(Trigger.USER, "wifi", 1)
        streams.setup(attempt) { streams.streamBegan(1) }
        // A superseded run's session sets up a stream: the caller passes no attempt.
        streams.setup(null) { streams.streamBegan(2) }
        assertNull(streams.attemptOf(2))
        assertNull("and the earlier stream is no longer the sink's", streams.attemptOf(1))
        streams.firstPicture(2)
        assertNull(attempt.at(Event.MAIN_FIRST_FRAME))
        // A begin reported outside any setup (no party vouches for its owner).
        streams.setup(attempt) { streams.streamBegan(3) }
        streams.streamBegan(4)
        assertNull(streams.attemptOf(4))
        assertNull(streams.attemptOf(3))
        // The owner is cleared when a setup fails, too.
        assertThrows(IllegalStateException::class.java) { streams.setup(attempt) { throw IllegalStateException("rejected") } }
        streams.streamBegan(5)
        assertNull(streams.attemptOf(5))
        assertEquals(0, attempt.duplicateCount)
        assertEquals(2, linesOf(attempt).count { it.contains(" event=main_stream_begin ") })
    }

    @Test fun aBeginReportedFromAnotherThreadDuringASetupWaitsAndIsNotGivenThatSetupsOwner() {
        val streams = MainStreamTiming()
        val attempt = timeline.begin(Trigger.USER, "wifi", 1)
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val setup = Thread { streams.setup(attempt) { inside.countDown(); release.await(5, TimeUnit.SECONDS); streams.streamBegan(1) } }
        setup.start()
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        val other = Thread { streams.streamBegan(2) }
        other.start()
        other.join(200)
        assertTrue("the foreign begin waits for the setup in progress", other.isAlive)
        release.countDown()
        setup.join(5_000)
        other.join(5_000)
        assertFalse(other.isAlive)
        assertNotNull(attempt.at(Event.MAIN_STREAM_BEGIN))
        assertEquals(0, attempt.duplicateCount)
        assertNull("epoch 2 began outside the setup: no owner", streams.attemptOf(2))
    }

    @Test fun viewCallbacksCannotSealTheRecordBeforeTheDecoderReports() {
        val attempt = timeline.begin(Trigger.USER, "wifi", 1)
        val streams = MainStreamTiming()
        streams.setup(attempt) { streams.streamBegan(1) }
        advance(400)
        val submitted = nowNs.get()
        attempt.after(100, Event.TEXTURE_FIRST_UPDATE)
        attempt.after(10, Event.REVEALED)
        assertTrue(attempt.isOpen)
        advance(10)
        streams.firstPicture(1, submitted)
        val end = linesOf(attempt).single { it.contains(" summary=end ") }
        assertEquals("400", field(end, "firstFrameMs"))
        assertEquals("510", field(end, "totalMs"))
        assertEquals(Outcome.DISPLAYED, attempt.endedAs)
    }

    @Test fun replacingMainBeforeRevealRequiresANewTextureAndSubmission() {
        val attempt = timeline.begin(Trigger.USER, "wifi", 1)
        val streams = MainStreamTiming()
        streams.setup(attempt) { streams.streamBegan(1) }
        advance(400)
        streams.firstPicture(1)
        streams.viewEvent(1, Event.TEXTURE_FIRST_UPDATE)
        streams.setup(attempt) { streams.streamBegan(2) }
        advance(700)
        streams.firstPicture(2)
        streams.viewEvent(2, Event.REVEALED)
        streams.viewEvent(1, Event.TEXTURE_FIRST_UPDATE)
        assertTrue(attempt.isOpen)
        advance(120)
        streams.viewEvent(2, Event.TEXTURE_FIRST_UPDATE)
        assertEquals(Outcome.DISPLAYED, attempt.endedAs)
        assertEquals(1100L, attempt.at(Event.MAIN_FIRST_FRAME))
        assertEquals(1220L, attempt.at(Event.TEXTURE_FIRST_UPDATE))
    }

    @Test fun bootAndServiceWaitAreNotCountedTwice() {
        val attempt = timeline.begin(Trigger.AUTO_START, "wifi", 2)
        attempt.recordStartup(1_000_000_000L, 4_000_000_000L, 4_990_000_000L)
        val startup = linesOf(attempt).single { it.contains(" summary=startup ") }
        assertEquals("4000", field(startup, "bootToRequestMs"))
        assertEquals("1000", field(startup, "hostToRequestMs"))
        assertEquals("10", field(startup, "homeToRequestMs"))
        attempt.after(10, Event.SERVICE_BIND_BEGIN)
        attempt.after(50, Event.SERVICE_BOUND)
        attempt.after(100, Event.NETWORK_ATTACH)
        attempt.after(1, Event.SERVICE_AVAILABLE)
        attempt.after(15, Event.LISTENER_READY)
        attempt.end(Outcome.CLOSED)
        assertEquals(1L, listed(attempt, "spans")["service_wait"])
        assertEquals(15L, listed(attempt, "spans")["listener"])
        assertEquals("176", field(linesOf(attempt).single { it.contains(" summary=end ") }, "totalMs"))
    }
}
