package com.shilapi.xcertplay.forensics

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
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

/** Regressions for INDEPENDENT-STORAGE-REVIEW.md (S4). Real files; free space is injected. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ForensicsStorageReviewRegressionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val mib = 1024L * 1024
    private val floor = ForensicsBudget.MIN_FREE_RESERVE_BYTES
    private var available = 100_000L * mib
    private lateinit var files: File

    @Before fun setUp() {
        files = temporary.newFolder("files")
        File(files, "logs").mkdirs()
        File(files, "logs/diplay.log").writeBytes(ByteArray(4096) { 7 })
    }

    private fun store(limit: Long = 64 * mib) =
        ForensicsStore(File(files, "forensics"), ForensicsBudget.of(limit), FreeSpace { available }, listOf(File(files, "logs")))
            .also { it.initialize() }

    // --- 1: free-space floor counts unwritten reservations -----------------------------------------

    @Test fun secondUnwrittenReservationCannotCrossTheFloor() {
        val store = store()
        available = floor + 2 * mib
        val first = store.reserve(2 * mib, listOf(File(store.incidents, ".tmp-incident-0000000000001-1")), "a", false)
        assertNotNull(first.reservation)
        val second = store.reserve(2 * mib, listOf(File(store.incidents, ".tmp-incident-0000000000001-2")), "b", false)
        assertNull("A's 2 MiB is promised but not on disk yet", second.reservation)
        assertEquals(RefusalReason.LOW_SPACE, second.refusal)
        first.reservation!!.release()
    }

    @Test fun openPromiseWithholdsSpaceUntilReleased() {
        val store = store()
        available = floor + 2 * mib
        val directory = File(store.incidents, ".tmp-incident-0000000000002-1")
        val first = store.reserve(2 * mib, listOf(directory), "a", false).reservation!!
        first.mkdirs(directory)
        first.outputStream(File(directory, "data")).use { it.write(ByteArray(mib.toInt())) }
        // The filesystem now really has ~1 MiB less; A's outstanding promise is the remainder.
        available -= FileSafety.sizeOf(directory, blockBytes = store.blockBytes)
        assertNull(store.reserve(1 * mib, listOf(File(store.incidents, ".tmp-incident-0000000000002-2")), "b", false).reservation)
        first.release()
        val afterRelease = store.reserve(512 * 1024, listOf(File(store.incidents, ".tmp-incident-0000000000002-3")), "c", false)
        assertNotNull("released reservation no longer withholds space", afterRelease.reservation)
        afterRelease.reservation!!.release()
    }

    // R2: an open writer realizing its promise between B's free-space snapshot and B's accounting
    // must not let B through (stale large `available` + fresh small `outstanding`).
    @Test fun realizationDuringAnotherReservationsSnapshotCannotCrossTheFloor() {
        val snapshotTaken = java.util.concurrent.CountDownLatch(1)
        val writerDone = java.util.concurrent.CountDownLatch(1)
        var filesystemFree = floor + 2 * mib
        val pausingThread = java.util.concurrent.atomic.AtomicReference<Thread?>(null)
        val space = object : FreeSpace {
            override fun availableBytes(): Long {
                val value = filesystemFree
                if (Thread.currentThread() === pausingThread.get()) {
                    snapshotTaken.countDown()
                    writerDone.await(5, java.util.concurrent.TimeUnit.SECONDS)
                }
                return value
            }
        }
        val store = ForensicsStore(File(files, "forensics"), ForensicsBudget.of(64 * mib), space, listOf(File(files, "logs")))
        store.initialize()
        val directoryA = File(store.incidents, ".tmp-incident-0000000000003-1")
        val a = store.reserve(2 * mib, listOf(directoryA), "a", false).reservation!!
        a.mkdirs(directoryA)
        val streamA = a.outputStream(File(directoryA, "data"))
        var resultB: ReservationResult? = null
        val b = Thread {
            resultB = store.reserve(1 * mib, listOf(File(store.incidents, ".tmp-incident-0000000000003-2")), "b", false)
        }
        pausingThread.set(b)
        b.start()
        assertTrue(snapshotTaken.await(5, java.util.concurrent.TimeUnit.SECONDS))
        // A realizes almost all of its promise while B holds the stale snapshot (no store lock needed).
        val payload = (a.remainingBytes - store.blockBytes).toInt()
        streamA.write(ByteArray(payload))
        streamA.close()
        filesystemFree -= FileSafety.sizeOf(directoryA, blockBytes = store.blockBytes)
        writerDone.countDown()
        b.join(5_000)
        assertNull("B must not be granted on a stale snapshot", resultB!!.reservation)
        assertEquals(RefusalReason.LOW_SPACE, resultB!!.refusal)
        a.release()
    }

    // --- 2: export never evicts its own source ------------------------------------------------------

    @Test fun exportUnderPressureKeepsTheSourceBundleIntact() {
        val store = store(limit = ForensicsBudget.MIN_LIMIT_BYTES)
        val bundle = IncidentBundle.open(store, 5L, 1, 3 * mib)!!
        bundle.writeBytes("payload.bin", ByteArray(2_000_000) { (it * 13).toByte() })
        val source = bundle.commit(JSONObject(), IncidentPriority.RECOVERED_EARLY).published!!
        val before = source.walkTopDown().filter { it.isFile }.associate { it.relativeTo(source).path to it.readBytes() }
        // Leave less room than the export needs; the only evictable entry is the source itself.
        val filler = store.reserve(store.limitBytes - store.chargedBytes() - 512 * 1024,
            listOf(File(store.blackbox, "segment-A.bin")), "fill", false).reservation!!
        assertNull(IncidentExporter.export(store, source))
        assertTrue("source bundle must survive a refused export", source.isDirectory)
        before.forEach { (path, bytes) -> assertArrayEquals(path, bytes, File(source, path).readBytes()) }
        assertTrue(store.exports.listFiles()!!.isEmpty())
        filler.release()
    }

    @Test fun leasedBundleIsSkippedByCountEnforcement() {
        val store = store()
        val first = IncidentBundle.open(store, 1L, 1, mib)!!.commit(JSONObject(), IncidentPriority.RECOVERED_EARLY).published!!
        IncidentBundle.open(store, 2L, 1, mib)!!.commit(JSONObject(), IncidentPriority.DISCONNECT)
        val lease = store.leaseForRead(first)!!
        store.enforceCount(1)
        assertTrue(first.isDirectory)
        lease.release()
        store.enforceCount(1)
        assertFalse(first.exists())
    }

    // --- 3: recovery never follows links and writes nothing -----------------------------------------

    @Test fun linkedLeftoverDirectoryIsUnlinkedWithoutTouchingItsTarget() {
        val store = store()
        val outside = temporary.newFolder("outside")
        val sentinel = File(outside, "sentinel.log").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        Files.createSymbolicLink(File(store.incidents, ".tmp-incident-0000000000007-1").toPath(), outside.toPath())
        val notes = store.recoverAfterRestart()
        assertArrayEquals(byteArrayOf(1, 2, 3), sentinel.readBytes())
        assertEquals(listOf("sentinel.log"), outside.list()!!.toList())
        assertFalse(File(store.incidents, "incident-0000000000007-1.incomplete").exists())
        assertTrue(notes.any { it.startsWith("unlinked_symlink:") })
    }

    @Test fun linkedMarkerInsideALeftoverIsNeverWrittenThrough() {
        val store = store()
        val oldLog = File(files, "logs/previous.log").apply { writeText("original application log\n") }
        val leftover = File(store.incidents, ".tmp-incident-0000000000008-1").apply { mkdirs() }
        Files.createSymbolicLink(File(leftover, "RECOVERED_INCOMPLETE").toPath(), oldLog.toPath())
        store.recoverAfterRestart()
        assertEquals("original application log\n", oldLog.readText())
        assertTrue(File(store.incidents, "incident-0000000000008-1.incomplete").isDirectory)
    }

    @Test fun recoveryAtFullQuotaAndLowSpaceAddsNoBytes() {
        val store = store(limit = ForensicsBudget.MIN_LIMIT_BYTES)
        val leftover = File(store.incidents, ".tmp-incident-0000000000009-1").apply { mkdirs() }
        File(leftover, "early.csv").writeText("x\n")
        val filler = store.reserve(store.limitBytes - store.chargedBytes(), listOf(File(store.blackbox, "segment-A.bin")), "fill", false)
            .reservation!!
        available = floor
        val before = store.chargedBytes()
        val notes = store.recoverAfterRestart()
        val recovered = File(store.incidents, "incident-0000000000009-1.incomplete")
        assertTrue(recovered.isDirectory)
        assertEquals(listOf("early.csv"), recovered.list()!!.toList())
        assertEquals("rename only: no new file or directory", before, store.chargedBytes())
        assertTrue(notes.single().startsWith("recovered:"))
        filler.release()
    }
}
