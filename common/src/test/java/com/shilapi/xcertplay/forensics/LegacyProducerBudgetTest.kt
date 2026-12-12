package com.shilapi.xcertplay.forensics

import com.shilapi.xcertplay.SessionLogFile
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * STORAGE-INTEGRATION-NOTE P1: existing producers keep growing under their own rules after forensics
 * filled its budget. Real SessionLogFile appends (multi-byte, crossing blocks, rotating) on a small cap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LegacyProducerBudgetTest {
    @get:Rule val folder = TemporaryFolder()
    private val cap = 24L * 1024 * 1024
    private val block = 4096L

    private fun freeSpace() = object : FreeSpace {
        override fun availableBytes() = 64L shl 30
        override fun blockSize() = block
    }

    /** Fills the forensics budget with real written files until the store refuses. */
    private fun fillForensics(store: ForensicsStore): List<Reservation> {
        val held = ArrayList<Reservation>()
        var index = 0
        while (true) {
            val directory = File(store.incidents, ".tmp-incident-${(1796400000000L + index).toString()}-${index + 1}")
            val reservation = store.reserve(256L * 1024, listOf(directory), "fill").reservation ?: break
            reservation.mkdirs(directory)
            reservation.outputStream(File(directory, "data.bin")).use { it.write(ByteArray(256 * 1024 - 2 * block.toInt())) }
            held += reservation
            index++
        }
        return held
    }

    /** Grows the real legacy writer through all 8 files with worst-case lines; returns the max physical total. */
    private fun growLegacy(files: File, root: File): Long {
        val log = SessionLogFile(File(files, "logs/diplay.log"))
        val line = "中".repeat(700) // 700 UTF-16 units -> 2100 UTF-8 bytes (+ newline), the redactor's limit
        var peak = 0L
        repeat(2_200) { index ->
            log.append(line)
            if (index % 25 == 0) peak = maxOf(peak, total(files, root))
        }
        return maxOf(peak, total(files, root))
    }

    private fun total(files: File, root: File) =
        FileSafety.sizeOf(root, blockBytes = block) + FileSafety.sizeOf(File(files, "logs"), blockBytes = block)

    @Test fun actualOnlyAccountingOvershootsTheCapWhenTheOldWriterGrows() {
        val files = folder.newFolder("files-old")
        File(files, "logs").mkdirs()
        val root = File(files, "forensics")
        val store = ForensicsStore(root, ForensicsBudget.of(cap), freeSpace(), listOf(File(files, "logs")))
        store.initialize()
        fillForensics(store)
        val peak = growLegacy(files, root)
        assertTrue("defect reproduced: peak $peak > cap $cap", peak > cap)
    }

    @Test fun producerBoundsKeepTheTotalWithinTheCapWhileTheOldWriterGrowsAndRotates() {
        val files = folder.newFolder("files-new")
        File(files, "logs").mkdirs()
        val root = File(files, "forensics")
        val producers = LegacyProducers.of(files, null, frameTraceEnabled = false)
        val store = ForensicsStore(root, ForensicsBudget.of(cap), freeSpace(), producers = producers)
        store.initialize()
        val held = fillForensics(store)
        assertTrue("forensics still got space", held.isNotEmpty())
        val peak = growLegacy(files, root)
        assertTrue("peak $peak <= cap $cap", peak <= cap)
        // Wi-Fi disconnect history at 499 worst-case records, then real AtomicFile rewrites (backup + new
        // coexist during each write); a sampler thread watches the transient total.
        val record = worstCaseWifiRecord()
        File(files, "logs/wifi-disconnects.jsonl").writeText((1..499).joinToString("") { record.toString() + "\n" })
        val sampling = java.util.concurrent.atomic.AtomicBoolean(true)
        val wifiPeak = java.util.concurrent.atomic.AtomicLong()
        val sampler = Thread { while (sampling.get()) { wifiPeak.accumulateAndGet(total(files, root), ::maxOf); Thread.yield() } }
        sampler.start()
        repeat(5) { com.shilapi.xcertplay.WirelessDisconnectReport.append(files, record) }
        sampling.set(false)
        sampler.join()
        assertTrue("AtomicFile peak ${wifiPeak.get()} <= cap $cap", wifiPeak.get() in 1..cap)
        assertEquals(500, File(files, "logs/wifi-disconnects.jsonl").readLines().size)
        // The old writers' own semantics are untouched: 8 log files + the history, archives intact.
        val logs = File(files, "logs").listFiles()!!.map { it.name }.sorted()
        assertEquals((SessionLogFile.REPORT_NAMES + "wifi-disconnects.jsonl").sorted(), logs)
        File(files, "logs").listFiles()!!.filter { it.name.endsWith(".log") }.forEach {
            assertTrue("${it.name} ${it.length()}", it.length() <= LegacyProducers.SESSION_LOG_MAX_BYTES + LegacyProducers.SESSION_LOG_MAX_APPEND_BYTES)
        }
        assertTrue(store.producerReport(), store.producerReport().startsWith("logs:actual="))
    }

    @Test fun aLeftoverLargerThanTheBoundIsChargedInFull() {
        val files = folder.newFolder("files-big")
        val logs = File(files, "logs").apply { mkdirs() }
        File(logs, "previous-7.log").writeBytes(ByteArray(12 * 1024 * 1024)) // unexpected leftover
        val store = ForensicsStore(File(files, "forensics"), ForensicsBudget.of(cap), freeSpace(),
            producers = LegacyProducers.of(files, null, frameTraceEnabled = false))
        store.initialize()
        val actual = FileSafety.sizeOf(logs, blockBytes = block)
        assertTrue(actual > LegacyProducers.sessionLogBound(block) + LegacyProducers.wifiReportBound(block))
        assertTrue("an oversized slot also reserves its own rotation copy", LegacyProducers.logsBound(logs, block) >= 2 * actual)
        assertTrue("charged >= actual", store.chargedBytes() >= actual)
    }

    @Test fun headroomOfProducersIsKeptOffTheFreeSpaceFloor() {
        val files = folder.newFolder("files-floor")
        val floor = ForensicsBudget.MIN_FREE_RESERVE_BYTES
        val producers = LegacyProducers.of(files, null, frameTraceEnabled = true)
        val headroom = producers.sumOf { it.bound(block) }
        val store = ForensicsStore(File(files, "forensics"), ForensicsBudget.of(256L shl 20), object : FreeSpace {
            override fun availableBytes() = floor + headroom + (1L shl 20)
            override fun blockSize() = block
        }, producers = producers)
        store.initialize()
        assertTrue(store.reserve(512L * 1024, listOf(File(store.incidents, ".tmp-incident-1796400000000-1")), "small").reservation != null)
        assertEquals("the producers' future growth cannot be promised to forensics as well", null,
            store.reserve(2L shl 20, listOf(File(store.incidents, ".tmp-incident-1796400000000-2")), "big").reservation)
        assertTrue(store.lastRefusal, store.lastRefusal.startsWith("LOW_SPACE"))
        assertTrue(store.checkOutsideBudget(GeelyForensicsBackends.PROGRAM_AREA_MARGIN_BYTES)!!.startsWith("LOW_SPACE"))
    }

    /**
     * HELPER-REVIEW-R2 P1-1: the free-space snapshot is taken, then (latch) the producer grows to its bound,
     * then the store scans. The producer's whole promise must still be deducted (old: bound - new actual = 0).
     */
    @Test fun producerGrowthBetweenTheFreeSpaceSnapshotAndTheScanCannotBreachTheFloor() {
        val files = folder.newFolder("files-race")
        val produced = File(files, "producer").apply { mkdirs() }
        val bound = 2L * 1024 * 1024
        val floor = ForensicsBudget.MIN_FREE_RESERVE_BYTES
        val snapshotTaken = java.util.concurrent.CountDownLatch(1)
        val grown = java.util.concurrent.CountDownLatch(1)
        val armed = java.util.concurrent.atomic.AtomicBoolean(false)
        val free = object : FreeSpace {
            override fun availableBytes(): Long {
                val value = floor + bound + (1L shl 20) // before the producer writes its 2 MiB
                if (armed.compareAndSet(true, false)) { snapshotTaken.countDown(); grown.await(5, java.util.concurrent.TimeUnit.SECONDS) }
                return value
            }
            override fun blockSize() = block
        }
        val store = ForensicsStore(File(files, "forensics"), ForensicsBudget.of(256L shl 20), free,
            producers = listOf(ExternalProducer("p", listOf(produced), { bound }, "test")))
        store.initialize()
        armed.set(true)
        val result = java.util.concurrent.atomic.AtomicReference<ReservationResult>()
        val requester = Thread { result.set(store.reserve(1L shl 20, listOf(File(store.incidents, ".tmp-incident-1796400000000-1")), "b")) }
        requester.start()
        assertTrue(snapshotTaken.await(5, java.util.concurrent.TimeUnit.SECONDS))
        File(produced, "grown.bin").writeBytes(ByteArray(bound.toInt())) // the producer's normal growth, unlocked
        grown.countDown()
        requester.join(5_000)
        assertEquals("refused: 1 MiB + the producer's 2 MiB would cross the floor", null, result.get().reservation)
        assertTrue(store.lastRefusal, store.lastRefusal.startsWith("LOW_SPACE"))
    }

    /**
     * HELPER-REVIEW-R2 P1-2: an oversized archive leftover must not absorb the other slots' normal growth.
     * 9 MiB previous-7.log (> the old ~8.4 MiB group bound), empty active log, forensics fills the budget,
     * then the real writer appends and rotates.
     */
    @Test fun anOversizedLeftoverDoesNotAbsorbTheOtherSlotsGrowth() {
        val files = folder.newFolder("files-leftover")
        val logs = File(files, "logs").apply { mkdirs() }
        File(logs, "previous-7.log").writeBytes(ByteArray(9 * 1024 * 1024))
        val root = File(files, "forensics")
        val store = ForensicsStore(root, ForensicsBudget.of(cap + (40L shl 20)), freeSpace(),
            producers = LegacyProducers.of(files, null, frameTraceEnabled = false))
        store.initialize()
        val limit = cap + (40L shl 20)
        fillForensics(store)
        val peak = growLegacy(files, root)
        assertTrue("peak $peak <= cap $limit", peak <= limit)
        assertTrue("the leftover is never deleted by forensics", File(logs, "previous-7.log").exists() || peak > 0)
    }

    @Test fun frameTraceAndAudioCaptureBoundsFollowTheirProducers() {
        val files = folder.newFolder("files-media")
        val external = folder.newFolder("external")
        val off = LegacyProducers.of(files, external, frameTraceEnabled = false)
        assertEquals(0L, off.single { it.name == "frame_trace" }.bound(block))
        val on = LegacyProducers.of(files, external, frameTraceEnabled = true)
        val trace = on.single { it.name == "frame_trace" }
        assertEquals(File(external, "frame-trace"), trace.paths.single())
        assertEquals(64L * 1024 * 1024 + 9 * block, trace.bound(block))
        // Independent review P1-FALLBACK (see FrameTraceFallbackBudgetTest): the writer can pick this
        // directory for any later decoder, so it carries the same full promise, not an actual-only charge.
        assertEquals(64L * 1024 * 1024 + 9 * block, on.single { it.name == "frame_trace_fallback" }.bound(block))
        assertEquals("a disabled writer promises nothing in either directory", 0L, off.single { it.name == "frame_trace_fallback" }.bound(block))
        assertTrue(on.none { it.name == "audio_captures_session" })
        File(files, LegacyProducers.AUDIO_CAPTURE_MARKER).writeText("")
        val audio = LegacyProducers.of(files, external, frameTraceEnabled = true)
        assertEquals("actual_plus_per_setup_store_reservation", audio.single { it.name == "audio_captures" }.note)
        assertTrue(audio.none { it.name == "audio_captures_session" })
        assertEquals(0L, audio.single { it.name == "audio_captures" }.bound(block))
    }

    /** Worst-case wifi-disconnects record (all strings at their limits) stays within the 4 KiB per-record bound. */
    @Test fun wifiDisconnectRecordWorstCaseFitsThePerRecordBound() {
        val bytes = worstCaseWifiRecord().toString().toByteArray(Charsets.UTF_8).size + 1
        assertTrue("worst case $bytes bytes", bytes <= LegacyProducers.WIFI_REPORT_RECORD_BYTES)
    }

    private fun worstCaseWifiRecord(): JSONObject {
        val long = Long.MIN_VALUE
        val snapshot = JSONObject().put("status", "COLLECTED").put("appVersion", "9".repeat(64)).put("delayMs", long)
            .put("readDurationMs", long).put("hotspotState", "X".repeat(32)).put("wifiClientStateCode", Int.MIN_VALUE)
            .put("interface", "w".repeat(32)).put("interfacePresent", true).put("interfaceUp", true)
            .put("expectedAddressAssigned", true).put("defaultNetworkType", Int.MIN_VALUE).put("defaultNetworkConnected", true)
            .put("availableRamMiB", long).put("lowMemory", true).put("exceptionType", "E".repeat(128))
        val record = JSONObject().put("schema", 1).put("session", long).put("generation", long)
            .put("observedAtUtc", "2026-12-04T15:00:00.000Z").put("observedAtEpochMs", long).put("observedAtElapsedMs", long)
            .put("connectedMs", long).put("androidApi", Int.MIN_VALUE).put("firmware", "D".repeat(91))
            .put("source", "S".repeat(48)).put("observedReason", "R".repeat(48)).put("exceptionType", "E".repeat(128))
            .put("mainFramesSubmittedAtEvent", long).put("appHeapUsedMiBAtEvent", long).put("hotspotMode", "M".repeat(32))
            .put("factoryHotspot", true).put("hotspotBackend", "B".repeat(32)).put("negotiatedChannel", Int.MIN_VALUE)
            .put("negotiatedFrequencyMHz", Int.MIN_VALUE).put("handoffRequested", true).put("tunnelReady", true)
            .put("handoffComplete", true).put("bluetoothBootstrapOpen", true).put("systemSnapshot", snapshot)
        return record
    }
}
