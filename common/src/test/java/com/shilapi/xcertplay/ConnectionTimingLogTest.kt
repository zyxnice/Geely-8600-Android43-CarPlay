package com.shilapi.xcertplay

import com.shilapi.xcertplay.orchestration.ConnectionTimeline
import com.shilapi.xcertplay.orchestration.ConnectionTimeline.Event
import com.shilapi.xcertplay.orchestration.ConnectionTimeline.Outcome
import com.shilapi.xcertplay.orchestration.ConnectionTimeline.Trigger
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ConnectionTimingLogTest {
    private lateinit var folder: File
    // The writer and its counter are process-wide: each test counts from where it started.
    private var droppedBefore = 0L
    private val dropped get() = ConnectionTimingLog.droppedCount - droppedBefore

    @Before fun setUp() {
        folder = Files.createTempDirectory("diplay-timing-log").toFile()
        droppedBefore = ConnectionTimingLog.droppedCount
    }
    @After fun tearDown() {
        ConnectionTimingLog.attach(null)
        folder.deleteRecursively()
    }

    private fun timingLines(file: File) = file.readLines().filter { it.contains("CONNECTION_TIMING ") }
    private fun body(line: String) = line.substring(line.indexOf("CONNECTION_TIMING"))

    @Test fun aWholeAttemptIsReadBackFromTheSessionLogFileWithNothingFilteredOut() {
        val log = SessionLogFile(folder.resolve("diplay.log"))
        log.reset("session")
        ConnectionTimingLog.attach(log)
        val emitted = mutableListOf<String>()
        val timeline = ConnectionTimeline(sink = { emitted.add(it); ConnectionTimingLog.emit(it) })
        val attempt = timeline.begin(Trigger.USER, "wifi", 7)
        attempt.bluetoothBackend("H52-ANW")
        for (event in Event.values()) if (event != Event.TEXTURE_FIRST_UPDATE) attempt.mark(event)
        // The keyword filter alone would drop this line: the class name contains "Certificate".
        assertTrue(attempt.end(Outcome.FAILED, "CertificateException"))
        assertNull(DiagnosticRedactor.redact("wireless bring-up failed CertificateException"))

        assertTrue(ConnectionTimingLog.awaitIdle(5_000))
        assertEquals(0, dropped)
        val stored = timingLines(log.file)
        assertEquals(emitted, stored.map(::body))
        assertTrue(stored.all { Regex("^[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}  CONNECTION_TIMING ").containsMatchIn(it) })
        val end = stored.single { it.contains(" summary=end ") }
        assertTrue(end.contains(" outcome=failed ") && end.contains(" failureClass=CertificateException"))
        assertTrue(end.contains(" trigger=user transport=wifi backend=H52-ANW "))
        assertTrue(stored.any { it.contains(" event=wifi_config_queued ") })
        assertTrue(stored.any { it.contains(" event=wifi_config_written ") })
        assertTrue(stored.any { it.contains(" event=wifi_config_write_failed ") })
        assertTrue(stored.any { it.contains(" event=iap2_ready ") })
        assertTrue(stored.any { it.contains(" event=main_first_frame ") })
        assertTrue(stored.any { it.contains(" summary=marks ") })
        assertTrue(stored.any { it.contains(" summary=spans ") && it.contains(" overlap=1 ") })
        log.close()
    }

    @Test fun theCallerNeverWaitsForTheFileEvenWhileARotationIsStuck() {
        val file = folder.resolve("diplay.log")
        val stuck = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val log = SessionLogFile(file) { from, to -> entered.countDown(); stuck.await(20, TimeUnit.SECONDS); from.renameTo(to) }
        // Past the size limit: the next append rotates first, and the rotation blocks in the rename.
        file.writeBytes(ByteArray((SessionLogFile.MAX_BYTES + 1).toInt()) { 'x'.code.toByte() })
        ConnectionTimingLog.attach(log)
        val attempt = ConnectionTimeline(sink = ConnectionTimingLog::emit).begin(Trigger.AUTO_START, "wifi", 1)
        assertTrue("the writer thread, not the caller, reached the file", entered.await(5, TimeUnit.SECONDS))

        val started = System.nanoTime()
        for (event in Event.values()) attempt.mark(event)
        val callerMillis = (System.nanoTime() - started) / 1_000_000
        assertEquals(Outcome.DISPLAYED, attempt.endedAs)
        assertTrue("caller took ${callerMillis}ms while the file was blocked", callerMillis < 2_000)
        assertFalse(ConnectionTimingLog.awaitIdle(100))

        stuck.countDown()
        assertTrue(ConnectionTimingLog.awaitIdle(5_000))
        assertEquals(0, dropped)
        val stored = timingLines(file)
        assertEquals(Event.values().size, stored.count { it.contains(" event=") })
        assertEquals(1, stored.count { it.contains(" summary=end ") && it.contains(" outcome=displayed ") })
        log.close()
    }

    /** What CarPlayHostActivity.onDestroy does with its session log. */
    private fun destroyActivityOf(log: SessionLogFile) = ConnectionTimingLog.release(log)

    /**
     * The writer is held inside another log's rotation, so every line below is certainly still queued when
     * the Activity that owns the log is destroyed. No sleep decides the order: the writer cannot reach the
     * old log before the latch opens.
     */
    @Test fun linesQueuedWhenTheirActivityIsDestroyedReachItsOwnLogCompleteAndInOrderAndNeverTheNextActivitys() {
        val stuck = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val blockerFile = folder.resolve("blocker").also { it.mkdirs() }.resolve("diplay.log")
        blockerFile.writeBytes(ByteArray((SessionLogFile.MAX_BYTES + 1).toInt()) { 'x'.code.toByte() })
        val blocker = SessionLogFile(blockerFile) { from, to -> entered.countDown(); stuck.await(20, TimeUnit.SECONDS); from.renameTo(to) }
        val old = SessionLogFile(folder.resolve("old.log")).also { it.reset("old") }
        val current = SessionLogFile(folder.resolve("current.log")).also { it.reset("current") }
        ConnectionTimingLog.attach(blocker)
        ConnectionTimingLog.emit("CONNECTION_TIMING attempt=0 gen=0 event=request tMs=0")
        assertTrue("the writer thread is inside the blocked rotation", entered.await(5, TimeUnit.SECONDS))

        ConnectionTimingLog.attach(old)
        val emitted = java.util.Collections.synchronizedList(mutableListOf<String>())
        val timeline = ConnectionTimeline(sink = { emitted.add(it); ConnectionTimingLog.emit(it) })
        val attempt = timeline.begin(Trigger.USER, "wifi", 3)
        for (event in Event.values()) attempt.mark(event)
        assertEquals("request, every event and the summary are queued", Outcome.DISPLAYED, attempt.endedAs)

        // The next Activity takes over and the previous one is destroyed while all of that is still queued.
        ConnectionTimingLog.attach(current)
        val started = System.nanoTime()
        destroyActivityOf(old)
        val destroyMillis = (System.nanoTime() - started) / 1_000_000
        assertTrue("the destroying thread waited ${destroyMillis}ms for the writer", destroyMillis < 2_000)
        val later = timeline.begin(Trigger.RETRY_AFTER_LOSS, "wifi", 4)
        later.mark(Event.CONTROLLER_CREATED)
        assertFalse(ConnectionTimingLog.awaitIdle(100))
        assertTrue("nothing of it has reached the file yet", timingLines(old.file).isEmpty())

        stuck.countDown()
        assertTrue(ConnectionTimingLog.awaitIdle(5_000))
        assertEquals(0, dropped)
        val ofAttempt = emitted.filter { it.contains(" attempt=${attempt.id} ") }
        assertTrue(ofAttempt.first().contains(" event=request ") && ofAttempt.any { it.contains(" summary=end outcome=displayed ") })
        assertEquals("the destroyed Activity's log has its whole record, in order", ofAttempt, timingLines(old.file).map(::body))
        val ofLater = emitted.filter { it.contains(" attempt=${later.id} ") }
        assertEquals(2, ofLater.size)
        assertEquals("the next Activity's log has its own lines and none of the previous one's",
            ofLater, timingLines(current.file).map(::body))
        assertEquals(1, timingLines(blockerFile).size)

        // Closed once its queued lines were written: a late writer of the destroyed Activity is refused.
        old.append("12:00:00.000  late line of the destroyed Activity")
        assertFalse(old.file.readText().contains("late line"))
        // Destroying the current Activity too leaves no log attached: lines then go to logcat and forensics.
        destroyActivityOf(current)
        later.mark(Event.CONTROLLER_STARTED)
        assertTrue(later.end(Outcome.CANCELLED))
        assertTrue(ConnectionTimingLog.awaitIdle(5_000))
        assertEquals(ofLater, timingLines(current.file).map(::body))
        blocker.close()
    }

    /**
     * The queue is bounded and discards its oldest entries under overload. When the entry that closes a
     * released log is itself discarded, the log must still be closed, by the next entry that is written.
     */
    @Test fun aReleasedLogIsStillClosedWhenItsCloseEntryIsDiscardedByAnOverflowingQueue() {
        val stuck = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val blockerFile = folder.resolve("blocker").also { it.mkdirs() }.resolve("diplay.log")
        blockerFile.writeBytes(ByteArray((SessionLogFile.MAX_BYTES + 1).toInt()) { 'x'.code.toByte() })
        val blocker = SessionLogFile(blockerFile) { from, to -> entered.countDown(); stuck.await(20, TimeUnit.SECONDS); from.renameTo(to) }
        val old = SessionLogFile(folder.resolve("old.log")).also { it.reset("old") }
        val current = SessionLogFile(folder.resolve("current.log")).also { it.reset("current") }
        ConnectionTimingLog.attach(blocker)
        ConnectionTimingLog.emit("CONNECTION_TIMING attempt=0 gen=0 event=request tMs=0")
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        ConnectionTimingLog.attach(old)
        ConnectionTimingLog.emit("CONNECTION_TIMING attempt=0 gen=0 event=ctl_created tMs=1")
        ConnectionTimingLog.attach(current)
        ConnectionTimingLog.release(old)
        // More than the queue holds: the old log's line and its close entry are the oldest and are discarded.
        repeat(300) { ConnectionTimingLog.emit("CONNECTION_TIMING attempt=0 gen=0 event=ctl_started tMs=$it") }
        assertEquals(46, dropped)

        stuck.countDown()
        assertTrue(ConnectionTimingLog.awaitIdle(5_000))
        assertTrue("its only line was discarded with the overflow", timingLines(old.file).isEmpty())
        assertEquals(256, timingLines(current.file).size)
        old.append("12:00:00.000  late line of the destroyed Activity")
        assertFalse("closed although its close entry never reached the writer", old.file.readText().contains("late line"))
        ConnectionTimingLog.release(current)
        assertTrue(ConnectionTimingLog.awaitIdle(5_000))
        blocker.close()
    }

    @Test fun onlyTheFixedTimingFieldsAreExemptFromTheKeywordFilterAndValuesCannotCarryAddressesOrText() {
        val kept = "CONNECTION_TIMING attempt=3 gen=1 summary=end outcome=failed totalMs=15200 trigger=user " +
            "transport=wifi backend=Android failureClass=PasswordTokenCertificateException"
        assertEquals(kept, DiagnosticRedactor.redact(kept))
        assertEquals("12:00:00.000  $kept", DiagnosticRedactor.redact("12:00:00.000  $kept"))
        // An unknown field, or a known field with a value outside the label alphabet, gets the ordinary rules.
        assertNull(DiagnosticRedactor.redact("CONNECTION_TIMING attempt=3 ssid=CarNetwork"))
        assertNull(DiagnosticRedactor.redact("CONNECTION_TIMING attempt=3 failureClass=x passphrase=secret"))
        assertNull(DiagnosticRedactor.redact("CONNECTION_TIMING attempt=3 failureClass=wrong password given"))
        assertNull(DiagnosticRedactor.redact("CONNECTION_TIMING attempt=3 event=x\ntoken=abc"))
        val masked = DiagnosticRedactor.redact("CONNECTION_TIMING attempt=3 backend=01:02:03:04:05:06 transport=192.168.43.1")!!
        assertFalse(masked.contains("01:02:03") || masked.contains("192.168"))
        val hex = DiagnosticRedactor.redact("CONNECTION_TIMING attempt=3 backend=0123456789abcdef0123456789abcdef")!!
        assertFalse(hex.contains("0123456789abcdef"))
        assertNull(DiagnosticRedactor.redact("TRACE CONNECTION_TIMING attempt=3 event=request"))
    }

    @Test fun activityRotationAndOldWriterSerializeOnTheSamePath() {
        val file = folder.resolve("diplay.log")
        val old = SessionLogFile(file)
        old.reset("old")
        val renamed = CountDownLatch(1)
        val writing = CountDownLatch(1)
        val resumed = CountDownLatch(1)
        val next = SessionLogFile(File(folder, "diplay.log")) { from, to ->
            from.renameTo(to).also {
                renamed.countDown()
                check(writing.await(5, TimeUnit.SECONDS))
                // Force the old writer into the rename/truncate window if no shared lock exists.
                resumed.await(300, TimeUnit.MILLISECONDS)
            }
        }
        val line = "CONNECTION_TIMING attempt=7 gen=0 summary=end outcome=displayed totalMs=5123"
        val worker = java.util.concurrent.FutureTask {
            check(renamed.await(5, TimeUnit.SECONDS))
            writing.countDown()
            old.append(line)
            resumed.countDown()
        }
        Thread(worker).start()
        next.reset("new")
        worker.get(5, TimeUnit.SECONDS)
        assertEquals(listOf(line), timingLines(file))
        assertEquals("old", folder.resolve("previous.log").readLines().first())
        old.close()
        next.close()
    }
}
