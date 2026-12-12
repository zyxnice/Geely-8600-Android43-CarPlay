package com.shilapi.xcertplay.forensics

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Real files under a temporary directory with small, controllable budgets. The 3,000,000,000-byte
 * cap is exercised through configuration and refusal paths, never by writing gigabytes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ForensicsStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val mib = 1024L * 1024
    private var available = 100_000L * 1024 * 1024
    private lateinit var appFiles: File
    private lateinit var logs: File

    @Before fun setUp() {
        appFiles = temporary.newFolder("files")
        logs = File(appFiles, "logs").apply { mkdirs() }
        File(logs, "diplay.log").writeBytes(ByteArray(10_000))
    }

    private fun store(limit: Long = 8 * mib, maxEntries: Int = 512): ForensicsStore =
        ForensicsStore(File(appFiles, "forensics"), ForensicsBudget.of(limit), FreeSpace { available }, listOf(logs), maxEntries)
            .also { it.initialize() }

    // --- budget configuration ---------------------------------------------------------------------

    @Test fun budgetIsClampedToTheHardCapAndDefaultsTo256MiB() {
        assertEquals(256 * mib, ForensicsBudget.of(null).limitBytes)
        val huge = ForensicsBudget.of(9_000_000_000L)
        assertEquals(3_000_000_000L, huge.limitBytes)
        assertTrue(huge.configNote.contains("limit_clamped_to_hard_cap"))
        assertEquals(ForensicsBudget.MIN_LIMIT_BYTES, ForensicsBudget.of(1).limitBytes)
        assertEquals(512 * mib, ForensicsBudget.of(null, 1).freeReserveBytes)
        val config = File(appFiles, "forensics.properties")
        config.writeText("limitBytes=99999999999999\nfreeReserveBytes=10\n")
        val loaded = ForensicsBudget.load(config)
        assertEquals(3_000_000_000L, loaded.limitBytes)
        assertEquals(512 * mib, loaded.freeReserveBytes)
        config.writeText("limitBytes=lots\n")
        val bad = ForensicsBudget.load(config)
        assertEquals(256 * mib, bad.limitBytes)
        assertTrue(bad.configNote.contains("limit_unparsable"))
        assertTrue(ForensicsBudget.load(File(appFiles, "absent")).configNote.contains("config_absent"))
    }

    @Test fun requestAboveTheConfiguredLimitIsRefusedWithoutAllocation() {
        val store = ForensicsStore(File(appFiles, "forensics"), ForensicsBudget.of(9_000_000_000L), FreeSpace { available })
        store.initialize()
        val result = store.reserve(3_000_000_001L, listOf(File(store.incidents, ".tmp-incident-0000000000001-1")), "test")
        assertNull(result.reservation)
        assertEquals(RefusalReason.INVALID_REQUEST, result.refusal)
    }

    // --- quota, free space, concurrency -----------------------------------------------------------

    @Test fun reservationsStopExactlyAtTheLimitIncludingExistingLogs() {
        val store = store(limit = 8 * mib)
        val charged = store.chargedBytes()
        assertTrue("existing diplay.log is charged (rounded to blocks)", charged >= 12_288)
        val room = 8 * mib - charged
        val target = File(store.incidents, ".tmp-incident-0000000000001-1")
        assertNull(store.reserve(room + 1, listOf(target), "over", evictable = false).reservation)
        assertTrue(store.lastRefusal.startsWith("QUOTA"))
        val exact = store.reserve(room, listOf(target), "exact", evictable = false).reservation
        assertNotNull(exact)
        assertEquals(8 * mib, store.chargedBytes())
        exact!!.release()
        assertEquals(charged, store.chargedBytes())
    }

    @Test fun freeSpaceFloorIsEnforced() {
        val store = store()
        val target = File(store.incidents, ".tmp-incident-0000000000001-1")
        available = 512 * mib + mib
        assertNull(store.reserve(2 * mib, listOf(target), "low").reservation)
        assertTrue(store.lastRefusal.startsWith("LOW_SPACE"))
        available = -1
        assertNull(store.reserve(4096, listOf(target), "unknown").reservation)
        assertTrue(store.lastRefusal.contains("free_space_unknown"))
    }

    @Test fun concurrentReservationsNeverOvercommit() {
        val store = store(limit = 8 * mib)
        val each = mib
        val expected = ((8 * mib - store.chargedBytes()) / each).toInt()
        val granted = AtomicInteger()
        val start = CountDownLatch(1)
        val done = CountDownLatch(16)
        val held = java.util.concurrent.ConcurrentLinkedQueue<Reservation>()
        repeat(16) { index ->
            Thread {
                start.await()
                store.reserve(each, listOf(File(store.incidents, ".tmp-incident-0000000000001-$index")), "c$index", evictable = false)
                    .reservation?.let { granted.incrementAndGet(); held += it }
                done.countDown()
            }.start()
        }
        start.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertEquals(expected, granted.get())
        assertTrue(store.chargedBytes() <= 8 * mib)
        held.forEach { it.release() }
    }

    @Test fun manyTinyFilesCannotEscapeTheReservation() {
        val store = store(maxEntries = 1000)
        val directory = File(store.incidents, ".tmp-incident-0000000000001-1").apply { mkdirs() }
        val reservation = store.reserve(64 * 1024, listOf(directory), "tiny").reservation!!
        var created = 0
        try {
            for (index in 0 until 100) {
                reservation.outputStream(File(directory, "f$index")).use { it.write(1) }
                created++
            }
        } catch (_: QuotaExceededException) {
        }
        assertTrue("each file charges a block: $created", created <= 64 * 1024 / store.blockBytes)
        assertTrue(FileSafety.sizeOf(directory, blockBytes = store.blockBytes) <= 64 * 1024 + store.blockBytes)
        reservation.release()

        val limited = ForensicsStore(File(appFiles, "forensics2"), ForensicsBudget.of(8 * mib), FreeSpace { available }, maxEntriesPerReservation = 3)
        limited.initialize()
        val dir2 = File(limited.incidents, ".tmp-incident-0000000000001-2").apply { mkdirs() }
        val small = limited.reserve(mib, listOf(dir2), "entries").reservation!!
        repeat(3) { small.outputStream(File(dir2, "e$it")).close() }
        var refused = false
        try { small.outputStream(File(dir2, "e4")).close() } catch (_: QuotaExceededException) { refused = true }
        assertTrue(refused)
        small.release()
    }

    @Test fun physicalChargeRoundsFilesAndCountsDirectories() {
        val root = temporary.newFolder("size")
        File(root, "empty").writeBytes(ByteArray(0))
        File(root, "one").writeBytes(ByteArray(4097))
        File(root, "sub").mkdirs()
        // root dir + sub dir + empty (1 block) + one (2 blocks)
        assertEquals(5 * 4096L, FileSafety.sizeOf(root, blockBytes = 4096))
    }

    // --- bundles ----------------------------------------------------------------------------------

    @Test fun bundleCommitIsAtomicWithChecksumsAndTruncationRecorded() {
        val store = store()
        val source = File(appFiles, "big.bin").apply { writeBytes(ByteArray(400 * 1024) { it.toByte() }) }
        val bundle = IncidentBundle.open(store, 1_796_383_344_545L, 1, 256 * 1024)!!
        assertTrue(bundle.directory.name.startsWith(".tmp-incident-"))
        bundle.writeText("incident.json", "{}")
        bundle.copyRaw("logs/big.bin", source)
        bundle.copyRaw("logs/absent.log", File(appFiles, "absent.log"))
        val published = bundle.commit(JSONObject().put("trigger", "TEST"), IncidentPriority.DISCONNECT).published!!
        assertFalse(File(store.incidents, ".tmp-${published.name}").exists())
        val manifest = JSONObject(File(published, "manifest.json").readText())
        val files = manifest.getJSONArray("files")
        val big = (0 until files.length()).map { files.getJSONObject(it) }.first { it.getString("file") == "logs/big.bin" }
        assertEquals("TRUNCATED_QUOTA", big.getString("status"))
        assertEquals(400 * 1024L, big.getLong("sourceBytes"))
        assertEquals(IncidentBundle.sha256(File(published, "logs/big.bin")), big.getString("sha256"))
        val problems = manifest.getJSONArray("problems").toString()
        assertTrue(problems.contains("absent.log") && problems.contains("MISSING"))
        assertEquals("3", File(published, "PRIORITY").readText().trim())
        assertTrue(FileSafety.sizeOf(published, blockBytes = store.blockBytes) <= 256 * 1024)
        assertTrue(store.chargedBytes() <= store.limitBytes)
    }

    @Test fun bundleRejectsEscapingPaths() {
        val store = store()
        val bundle = IncidentBundle.open(store, 1L, 2, 128 * 1024)!!
        bundle.writeText("../escape.txt", "x")
        bundle.writeText("/abs.txt", "x")
        val published = bundle.commit(JSONObject(), IncidentPriority.RECOVERED_EARLY).published!!
        assertFalse(File(store.incidents, "escape.txt").exists())
        assertTrue(File(published, "manifest.json").readText().contains("bad_relative_path"))
    }

    @Test fun restartRecoversInProgressBundlesAndRemovesPartialExports() {
        val store = store()
        val leftover = File(store.incidents, ".tmp-incident-0000000000005-1").apply { mkdirs() }
        File(leftover, "control-stages.csv").writeText("a,b\n")
        File(store.exports, "incident-0000000000005-9.zip.tmp").writeText("partial")
        val notes = store.recoverAfterRestart()
        val recovered = File(store.incidents, "incident-0000000000005-1.incomplete")
        assertTrue(recovered.isDirectory)
        assertEquals("rename-only: original content, no marker", listOf("control-stages.csv"), recovered.list()!!.toList())
        assertFalse(File(store.exports, "incident-0000000000005-9.zip.tmp").exists())
        assertTrue(notes.any { it.startsWith("recovered:") })
    }

    @Test fun exportCopyIsChargedAlongsideTheBundle() {
        val store = store(limit = 8 * mib)
        val bundle = IncidentBundle.open(store, 7L, 1, 2 * mib)!!
        bundle.writeBytes("payload.bin", ByteArray(1_000_000) { (it * 31).toByte() })
        val published = bundle.commit(JSONObject(), IncidentPriority.DISCONNECT).published!!
        val beforeExport = store.chargedBytes()
        val zip = IncidentExporter.export(store, published)
        assertNotNull(zip)
        assertTrue(published.isDirectory)
        assertTrue(store.chargedBytes() > beforeExport)
        assertTrue(store.chargedBytes() <= 8 * mib)

        val tight = store(limit = ForensicsBudget.MIN_LIMIT_BYTES)
        FileSafety.deleteOwned(zip!!)
        // Fill the budget so the export reservation cannot fit next to the bundle.
        val filler = tight.reserve(tight.limitBytes - tight.chargedBytes() - 4096, listOf(File(tight.blackbox, "segment-A.bin")), "fill", false).reservation!!
        assertNull(IncidentExporter.export(tight, published))
        assertTrue(tight.exports.listFiles()!!.isEmpty())
        filler.release()
    }

    @Test fun shrinkingTheQuotaEvictsLowPriorityOldestFirstAndKeepsLogs() {
        val big = store(limit = 64 * mib)
        val low = IncidentBundle.open(big, 1L, 1, 3 * mib)!!.also { it.writeBytes("p", ByteArray(2_500_000)) }.commit(JSONObject(), IncidentPriority.RECOVERED_EARLY).published!!
        val mid = IncidentBundle.open(big, 2L, 1, 3 * mib)!!.also { it.writeBytes("p", ByteArray(2_500_000)) }.commit(JSONObject(), IncidentPriority.RECONNECT_FAILURE).published!!
        val high = IncidentBundle.open(big, 3L, 1, 3 * mib)!!.also { it.writeBytes("p", ByteArray(2_500_000)) }.commit(JSONObject(), IncidentPriority.DISCONNECT).published!!
        val foreign = File(big.incidents, "notes-from-someone.txt").apply { writeText("keep") }

        val shrunk = store(limit = 8 * mib)
        val result = shrunk.reserve(2 * mib, listOf(File(shrunk.incidents, ".tmp-incident-0000000000004-1")), "new")
        assertNotNull(result.reservation)
        assertFalse(low.exists())
        assertTrue(high.exists())
        assertTrue("foreign file never deleted", foreign.isFile)
        assertTrue("existing log never deleted", File(logs, "diplay.log").isFile)
        assertTrue(shrunk.chargedBytes() <= 8 * mib)
        assertTrue(!mid.exists() || shrunk.chargedBytes() <= 8 * mib)
        result.reservation!!.release()
    }

    @Test fun diskFullRefusesButTheEmergencyLogStillRecords() {
        val store = store()
        val emergency = EmergencyLog(store).also { it.initialize() }
        assertEquals("OK", emergency.status)
        available = 100 * mib
        assertNull(IncidentBundle.open(store, 9L, 1, 256 * 1024))
        assertTrue(store.lastRefusal.startsWith("LOW_SPACE"))
        assertTrue(emergency.write(1L, "SKIPPED_LOW_SPACE ${store.lastRefusal}"))
        assertTrue(emergency.records().any { it.contains("SKIPPED_LOW_SPACE") })
        assertEquals(EmergencyLog.SIZE, File(store.root, EmergencyLog.NAME).length())
        repeat(600) { emergency.write(it.toLong(), "spam $it") }
        assertEquals("never grows", EmergencyLog.SIZE, File(store.root, EmergencyLog.NAME).length())
    }

    // --- path / symlink safety ------------------------------------------------------------------------

    @Test fun evictionUnlinksSymlinksWithoutTouchingTargets() {
        val store = store(limit = 64 * mib)
        val victim = temporary.newFolder("victim")
        val precious = File(victim, "precious.bin").apply { writeBytes(ByteArray(1024)) }
        Files.createSymbolicLink(File(store.incidents, "incident-0000000000001-1").toPath(), victim.toPath())
        Files.createSymbolicLink(File(store.exports, "incident-0000000000001-2.zip").toPath(), precious.toPath())
        val shrunk = store(limit = ForensicsBudget.MIN_LIMIT_BYTES)
        shrunk.reserve(shrunk.limitBytes - shrunk.chargedBytes(), listOf(File(shrunk.incidents, ".tmp-incident-0000000000002-1")), "x")
        assertTrue("target directory content untouched", precious.isFile)
        assertEquals(1024L, precious.length())
    }

    @Test fun symlinkRootAndOutsidePathsAreRefused() {
        val outside = temporary.newFolder("outside")
        val linkRoot = File(appFiles, "forensics-link")
        Files.createSymbolicLink(linkRoot.toPath(), outside.toPath())
        val linked = ForensicsStore(linkRoot, ForensicsBudget.of(8 * mib), FreeSpace { available })
        var refused = false
        try { linked.initialize() } catch (_: java.io.IOException) { refused = true }
        assertTrue(refused)

        val store = store()
        val result = store.reserve(4096, listOf(File(outside, "x")), "outside")
        assertEquals(RefusalReason.INVALID_REQUEST, result.refusal)
        val escaping = File(store.incidents, "link-out").also { Files.createSymbolicLink(it.toPath(), outside.toPath()) }
        assertFalse(store.isInside(File(escaping, "file")))
    }

    // --- unknown producer scan ------------------------------------------------------------------------

    @Test fun anUnknownProducerScanRefusesEveryAdmissionAndIsNamedInDiagnosticsWithoutThrowing() {
        val known = java.util.concurrent.atomic.AtomicBoolean(false)
        val producer = ExternalProducer("history", emptyList(), { 0L }, "controlled", {
            if (known.get()) 4096L else throw java.io.IOException("SCAN_UNKNOWN:storage_state:unmounted")
        })
        val store = ForensicsStore(File(appFiles, "forensics"), ForensicsBudget.of(8 * mib), FreeSpace { available }, producers = listOf(producer))
            .also { it.initialize() }
        val refused = store.reserve(4096, emptyList(), "probe", evictable = false)
        assertNull("unknown history is never charged as zero", refused.reservation)
        assertEquals(RefusalReason.STORE_UNAVAILABLE, refused.refusal)
        // Outside-budget program writes get a reason too, not an exception.
        assertTrue(store.checkOutsideBudget(4096)!!.startsWith("SCAN_UNKNOWN:"))
        // Diagnostic fields name the unknown; they neither throw nor invent a number.
        assertEquals("SCAN_UNKNOWN:SCAN_UNKNOWN:storage_state:unmounted", store.describe(store::chargedBytes))
        assertEquals("SCAN_UNKNOWN:SCAN_UNKNOWN:storage_state:unmounted", store.describe(store::overLimitBytes))
        known.set(true)
        assertNull(store.checkOutsideBudget(4096))
        assertTrue(store.describe(store::chargedBytes) is Long)
        assertNotNull(store.reserve(4096, emptyList(), "probe", evictable = false).reservation)
    }

    // --- black box -----------------------------------------------------------------------------------

    @Test fun blackBoxCapsSegmentsAndPreservesTheLastBoot() {
        val store = store()
        val first = BlackBox(store, segmentBytes = 4096).also { assertTrue(it.start()) }
        repeat(200) { first.append(listOf("line-$it-" + "x".repeat(40))) }
        first.segments().forEach { assertTrue(it.length() <= 4096) }
        assertTrue(first.segments().last().readText().contains("line-199"))
        first.stop()
        val second = BlackBox(store, segmentBytes = 4096).also { assertTrue(it.start()) }
        val preserved = store.lastboot.listFiles()!!.filter { OwnedNames.segment.matches(it.name) }
        assertTrue(preserved.any { it.readText().contains("line-199") })
        second.stop()
    }
}
