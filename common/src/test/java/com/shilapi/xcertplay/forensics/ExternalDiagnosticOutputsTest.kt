package com.shilapi.xcertplay.forensics

import com.shilapi.xcertplay.airplay.AudioPacketCapture
import com.shilapi.xcertplay.airplay.AudioCaptureOutputProvider
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class ExternalDiagnosticOutputsTest {
    private class Fixture : java.io.Closeable {
        val root = Files.createTempDirectory("diagnostic-budget").toFile().canonicalFile
        val files = File(root, "files").apply { mkdir() }
        val external = File(root, "external").apply { mkdir() }
        val audio = File(external, "audio-captures")
        var targetAvailable = Long.MAX_VALUE / 4
        val target = FreeSpace { targetAvailable }
        var internalAvailable = Long.MAX_VALUE / 4
        val store = ForensicsStore(File(files, "forensics"), ForensicsBudget.of(8L * 1024 * 1024), FreeSpace { internalAvailable },
            producers = listOf(
                ExternalProducer("audio", listOf(audio), { 0L }, "actual", { LegacyProducers.strictSize(audio, it) }),
                ExternalProducer("reports", emptyList(), { 0L }, "actual", { LegacyProducers.reportBytes(external, it) })))
            .also { it.initialize() }
        fun outputs(writable: (File) -> Boolean = { it.canWrite() }, opener: (File) -> OutputStream = { java.io.FileOutputStream(it) }) =
            ExternalDiagnosticOutputs(store, listOf(audio), external, { target }, writable, opener)
        override fun close() { root.deleteRecursively() }
    }
    private fun report(id: String) = "${LegacyProducers.REPORT_PREFIX}$id.txt"

    @Test fun oversizedHistoryBlocksAllNewGrowthWithoutEvictionOrTruncation(): Unit = Fixture().use { f ->
        val old = File(f.external, report("old"))
        java.io.RandomAccessFile(old, "rw").use { it.setLength(9L * 1024 * 1024) }
        val incident = File(f.store.incidents, "incident-1234567890123-1").apply { mkdir(); File(this, "evidence").writeText("keep") }
        val outputs = f.outputs()
        assertThrows(IOException::class.java) { outputs.openReport(old.name, 1) }
        assertThrows(IOException::class.java) { outputs.openAudio(f.audio, 100, "media", 1024) }
        assertEquals(9L * 1024 * 1024, old.length())
        assertTrue(incident.exists())
        assertTrue(f.store.overLimitBytes() > 0)
    }

    @Test fun concurrentReportAndSameTypeDifferentAudioWritersShareOneStore(): Unit = Fixture().use { f ->
        val outputs = f.outputs()
        val pool = Executors.newFixedThreadPool(6)
        val start = CountDownLatch(1)
        try {
            val tasks = (0..5).map { index -> pool.submit<com.shilapi.xcertplay.airplay.AudioCaptureOutput?> {
                start.await()
                runCatching { if (index % 2 == 0) outputs.openReport(report("same"), 2L*1024*1024)
                    else outputs.openAudio(f.audio, 100, "type-$index", 2L*1024*1024) }.getOrNull()
            } }
            start.countDown()
            val admitted = tasks.mapNotNull { it.get(5, TimeUnit.SECONDS) }
            assertEquals(3, admitted.size)
            assertTrue(f.store.chargedBytes() <= f.store.limitBytes)
            admitted.forEach { it.stream.close() }
            assertTrue(outputs.revokeAll())
        } finally { pool.shutdownNow() }
    }

    @Test fun closedHistoryIsStillChargedAcrossRepeatedSetupsAndSessions(): Unit = Fixture().use { f ->
        val outputs = f.outputs()
        repeat(3) { index ->
            val out = outputs.openAudio(f.audio, 100, "stream-$index", 2L*1024*1024)
            out.stream.write(ByteArray(2*1024*1024)); out.stream.close()
        }
        val before = f.store.chargedBytes()
        assertTrue(before > 6L*1024*1024)
        assertThrows(IOException::class.java) { outputs.openAudio(f.audio, 100, "new-session", 2L*1024*1024) }
        assertEquals(3, f.audio.listFiles()!!.size)
    }

    @Test fun targetPartitionDeductsCompleteOutstandingPromiseWithAStaleSnapshot(): Unit = Fixture().use { f ->
        val outputs = f.outputs()
        f.targetAvailable = f.store.freeReserveBytes + 3L*1024*1024
        val a = outputs.openAudio(f.audio, 100, "a", 2L*1024*1024)
        a.stream.write(ByteArray(1024*1024))
        // Same stale snapshot still says 3MiB above floor. B must deduct A's whole 2MiB promise.
        assertThrows(IOException::class.java) { outputs.openReport(report("b"), 2L*1024*1024) }
        a.stream.close()
    }

    @Test fun identicalNamesNeverOverwriteAndUtf8UsesRoundedBlockAndDirectoryCharge(): Unit = Fixture().use { f ->
        val outputs = f.outputs()
        val old = File(f.external, report("same")).apply { writeText("old") }
        val bytes = "中文😀".toByteArray(Charsets.UTF_8)
        val a = outputs.openReport(old.name, bytes.size.toLong())
        val promised = f.store.chargedBytes()
        assertTrue(promised >= 2 * f.store.blockBytes)
        assertNotEquals(old, a.file)
        a.stream.write(bytes); a.stream.close()
        assertEquals("中文😀", a.file.readText())
        assertEquals("old", old.readText())
        val empty = outputs.openAudio(f.audio, 100, "empty", 0)
        assertThrows(IOException::class.java) { empty.stream.write(1) }
        empty.stream.close()
        assertTrue(f.audio.isDirectory)
    }

    @Test fun payloadLimitAndRevocationFenceLateBufferedWrites(): Unit = Fixture().use { f ->
        val outputs = f.outputs()
        val out = outputs.openReport(report("max"), 3)
        out.stream.write(byteArrayOf(1,2,3))
        assertThrows(IOException::class.java) { out.stream.write(4) }
        assertTrue(outputs.revokeAll())
        assertEquals(3, out.file.length())
        assertThrows(IOException::class.java) { out.stream.write(5) }
        assertThrows(IOException::class.java) { out.stream.flush() }
        out.stream.close()
        assertThrows(IOException::class.java) { outputs.openReport(report("late"), 1) }
    }

    @Test fun closeFailureRetainsDebtAndBlocksGenerationHandover(): Unit = Fixture().use { f ->
        val outputs = f.outputs(opener = { file ->
            val real = java.io.FileOutputStream(file)
            object : OutputStream() {
                override fun write(b: Int) = real.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) = real.write(b,off,len)
                override fun close() { real.close(); throw IOException("close unconfirmed") }
            }
        })
        val out = outputs.openReport(report("fail"), 1024)
        out.stream.write(1)
        val charged = f.store.chargedBytes()
        assertThrows(IOException::class.java) { out.stream.close() }
        assertFalse(outputs.revokeAll())
        assertTrue(f.store.chargedBytes() >= charged)
        assertTrue(outputs.describe().contains("writers=1"))
        assertThrows(IOException::class.java) { out.stream.write(1) }
    }

    /** Native review P3-3: the last flush of a real capture fails (disk full). The descriptor must not leak. */
    @Test fun aFailedLastFlushStillClosesTheFileAndKeepsDebtAndGeneration(): Unit = Fixture().use { f ->
        var rawCloses = 0
        val outputs = f.outputs(opener = { file ->
            val real = java.io.FileOutputStream(file)
            object : OutputStream() {
                override fun write(b: Int) = real.write(b)
                // The 24-byte capture header fits; the buffered record that follows does not.
                override fun write(b: ByteArray, off: Int, len: Int) { if (len > 24) throw IOException("ENOSPC") else real.write(b, off, len) }
                override fun close() { rawCloses++; real.close() }
            }
        })
        val capture = AudioPacketCapture(f.audio, 100, maxPackets = 1, maxBytes = 4096,
            provider = AudioCaptureOutputProvider { dir, type, audioType, bytes, ready -> ready(outputs.openAudio(dir, type, audioType, bytes)) }, audioType = "media")
        val charged = f.store.chargedBytes()
        capture.record(ByteArray(64), null, null, null) // the packet limit closes the capture; its flush fails
        assertEquals("the file descriptor is closed even though the flush failed", 1, rawCloses)
        assertEquals("only the header reached the file", 24L, capture.file.length())
        // Unconfirmed close: the writer, its whole promise and the generation stay held, as before.
        assertTrue(outputs.describe(), outputs.describe().contains("writers=1") && outputs.describe().contains("closeFailure=IOException:ENOSPC"))
        assertTrue(f.store.chargedBytes() >= charged)
        assertFalse(outputs.revokeAll())
        assertEquals("a later revocation does not close the descriptor twice", 1, rawCloses)
    }

    /** A5 review P2 boundary: the worker's release returns ONLY promises of confirmed-closed files. */
    @Test fun releasingClosedPromisesNeverReleasesAnOpenOrUnconfirmedWriter(): Unit = Fixture().use { f ->
        val outputs = f.outputs(opener = { file ->
            val real = java.io.FileOutputStream(file)
            object : OutputStream() {
                override fun write(b: Int) = real.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) = real.write(b, off, len)
                override fun close() { real.close(); if (file.name.contains("unconfirmed")) throw IOException("close unconfirmed") }
            }
        })
        val baseline = f.store.chargedBytes()
        val finished = outputs.openReport(report("finished"), 64 * 1024)
        val unconfirmed = outputs.openReport(report("unconfirmed"), 64 * 1024)
        val open = outputs.openReport(report("open"), 64 * 1024)
        listOf(finished, unconfirmed, open).forEach { it.stream.write(1) }
        finished.stream.close()
        assertThrows(IOException::class.java) { unconfirmed.stream.close() }
        val held = f.store.chargedBytes()
        outputs.releaseClosed()
        outputs.releaseClosed() // repeating it releases nothing more
        val promise = 64L * 1024 + 4096 // payload + one file entry; the directory already existed
        assertEquals("exactly the finished file's promise came back", held - promise, f.store.chargedBytes())
        assertTrue(outputs.describe(), outputs.describe().contains("writers=2 promised=${2 * promise}"))
        // The unconfirmed and the open writer still hold everything, and the generation cannot be handed over.
        assertThrows(IOException::class.java) { unconfirmed.stream.write(1) }
        open.stream.write(2)
        assertFalse(outputs.revokeAll())
        assertTrue(outputs.describe(), outputs.describe().contains("writers=1 promised=$promise"))
        assertTrue(f.store.chargedBytes() >= baseline + promise)
    }

    @Test fun openWriteAndFlushFailuresKeepPartialsCounted(): Unit = Fixture().use { f ->
        val openFail = f.outputs(opener = { throw IOException("open failed") })
        assertThrows(IOException::class.java) { openFail.openReport(report("open"), 2) }
        assertEquals(1, f.external.listFiles()!!.size)
        val outputs = f.outputs(opener = { object : OutputStream() {
            override fun write(b: Int) { throw IOException("write failed") }
            override fun flush() { throw IOException("flush failed") }
        } })
        val out = outputs.openReport(report("write"), 9000)
        assertThrows(IOException::class.java) { out.stream.write(ByteArray(9000)) }
        assertThrows(IOException::class.java) { out.stream.flush() }
        assertFalse(outputs.revokeAll())
        assertTrue(outputs.describe().contains("writers=1"))
    }

    @Test fun invalidPathsSymlinksAndUnknownScansFailClosed(): Unit = Fixture().use { f ->
        val outputs = f.outputs()
        assertThrows(IOException::class.java) { outputs.openReport("../escape.txt", 1) }
        assertThrows(IOException::class.java) { outputs.openAudio(File(f.root, "alias"), 1, "x", 1) }
        Files.createSymbolicLink(File(f.external, report("link")).toPath(), File(f.root,"target").toPath())
        assertThrows(IOException::class.java) { outputs.openReport(report("link"), 1) }
        f.audio.writeText("not a directory")
        assertThrows(IOException::class.java) { outputs.openAudio(f.audio, 1, "x", 1) }
        assertEquals("not a directory", f.audio.readText())
        val bad = File(f.root,"bad-root").apply { writeText("bad") }
        assertThrows(IOException::class.java) { LegacyProducers.reportBytes(bad,4096) }
    }

    @Test fun separateReadonlyAndUnknownSpaceTargetsCannotBorrowInternalSpace(): Unit = Fixture().use { f ->
        assertThrows(IOException::class.java) { f.outputs(writable = { false }).openReport(report("ro"),1) }
        f.targetAvailable = -1
        assertThrows(IOException::class.java) { f.outputs().openReport(report("unknown"),1) }
        f.targetAvailable = f.store.freeReserveBytes
        assertThrows(IOException::class.java) { f.outputs().openReport(report("low"),1) }
        assertTrue(f.external.listFiles()!!.isEmpty())
    }

    /** A2 review P2-1: free space that cannot be READ is "storage not ready"; only a known shortage is "low space". */
    @Test fun unknownFreeSpaceIsNotReportedAsLowSpaceOnEitherVolume(): Unit = Fixture().use { f ->
        fun kind(id: String) = try { f.outputs().openReport(report(id), 1).stream.close(); null }
            catch (error: DiagnosticSaveException) { error.failure }
        val chargedBefore = f.store.chargedBytes()
        f.targetAvailable = -1 // the shared volume answers its block size but not its free space
        assertEquals(DiagnosticSaveFailure.STORAGE_NOT_READY, kind("target-unknown"))
        f.targetAvailable = Long.MAX_VALUE / 4
        f.internalAvailable = -1 // the app partition (the Store's own floor check)
        assertEquals(DiagnosticSaveFailure.STORAGE_NOT_READY, kind("internal-unknown"))
        assertTrue("the Store's own record keeps its existing text: ${f.store.lastRefusal}", f.store.lastRefusal.contains("free_space_unknown"))
        f.internalAvailable = f.store.freeReserveBytes // known, and below floor + request
        assertEquals(DiagnosticSaveFailure.LOW_SPACE, kind("internal-low"))
        f.internalAvailable = Long.MAX_VALUE / 4
        f.targetAvailable = f.store.freeReserveBytes
        assertEquals(DiagnosticSaveFailure.LOW_SPACE, kind("target-low"))
        assertTrue("every refusal left no file", f.external.listFiles()!!.isEmpty())
        assertEquals("and no reservation is left behind", chargedBefore, f.store.chargedBytes())
        f.targetAvailable = Long.MAX_VALUE / 4
        assertEquals("admission works again", null, kind("fine"))
    }

    @Test fun blockedCloseAndConcurrentOpenCannotEscapeRevocation(): Unit = Fixture().use { f ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val outputs = f.outputs(opener = { file ->
            val real = java.io.FileOutputStream(file)
            object : OutputStream() {
                override fun write(b: Int) = real.write(b)
                override fun close() { entered.countDown(); release.await(5,TimeUnit.SECONDS); real.close() }
            }
        })
        val out = outputs.openReport(report("blocked"),32)
        out.stream.write(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val revoked = pool.submit<Boolean> { outputs.revokeAll() }
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            assertFalse(revoked.isDone)
            assertTrue(outputs.describe().contains("writers=1"))
            assertThrows(IOException::class.java) { outputs.openReport(report("late"),1) }
            release.countDown()
            assertTrue(revoked.get(5,TimeUnit.SECONDS))
            assertTrue(outputs.describe().contains("writers=0"))
        } finally { release.countDown(); pool.shutdownNow() }
    }

    @Test fun stopDuringAdmissionCannotLeaveAnUnregisteredWriter(): Unit = Fixture().use { f ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val outputs = ExternalDiagnosticOutputs(f.store,listOf(f.audio),f.external,{ object : FreeSpace {
            override fun availableBytes(): Long { entered.countDown(); release.await(5,TimeUnit.SECONDS); return Long.MAX_VALUE/4 }
        } })
        val pool = Executors.newSingleThreadExecutor()
        try {
            val opening = pool.submit<Boolean> { runCatching { outputs.openReport(report("race"),1024) }.isSuccess }
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            outputs.stopAdmissions() // never takes the admission/IO monitor
            release.countDown()
            assertFalse(opening.get(5,TimeUnit.SECONDS))
            assertTrue(outputs.revokeAll())
            assertTrue(f.external.listFiles()!!.isEmpty())
        } finally { release.countDown();pool.shutdownNow() }
    }

    @Test fun externalLargerBlocksAndUnknownEnumerationAreAccounted(): Unit = Fixture().use { f ->
        val large = LegacyProducers.of(f.files,f.external,false,f.external) { 65536L }
        f.audio.mkdir()
        File(f.audio,"tiny.xcap").writeBytes(byteArrayOf(1))
        assertEquals(2*65536L,large.single { it.name=="audio_captures" }.actual(4096))
        val unknown = object : File(f.root,"unlistable") {
            override fun isDirectory() = true
            override fun canRead() = true
            override fun listFiles(): Array<File>? = null
        }
        assertThrows(IOException::class.java) { LegacyProducers.reportBytes(unknown,4096) }
        val provider = ExternalProducer("unknown",emptyList(),{0},"unknown",{ throw IOException("SCAN_UNKNOWN") })
        val store = ForensicsStore(File(f.files,"another-store"),ForensicsBudget.of(null),FreeSpace { Long.MAX_VALUE/4 },producers=listOf(provider)).also { it.initialize() }
        val refusal = store.reserve(4096,emptyList(),"unknown",evictable=false)
        assertEquals(RefusalReason.STORE_UNAVAILABLE,refusal.refusal)
        assertTrue(refusal.detail.contains("SCAN_UNKNOWN"))
    }

    @Test fun headerFailureRetainsVisibleDebtAndLateReadinessCannotResurrectClosedCapture(): Unit = Fixture().use { f ->
        val outputs = f.outputs()
        var ready: ((com.shilapi.xcertplay.airplay.AudioCaptureOutput?) -> Unit)? = null
        val capture = AudioPacketCapture(f.audio,100,provider=AudioCaptureOutputProvider { _,_,_,_,callback -> ready=callback })
        capture.record(byteArrayOf(1),null,null,null)
        capture.close()
        val late = outputs.openAudio(f.audio,100,"late",64)
        requireNotNull(ready).invoke(late)
        assertEquals(0,late.file.length())
        assertTrue(outputs.describe().contains("writers=0"))
        val failed = f.outputs(opener = { object : OutputStream() { override fun write(value: Int) { throw IOException("header write failed") } } })
        val broken = AudioPacketCapture(f.audio,100,maxBytes=64,provider=AudioCaptureOutputProvider { dir,type,audioType,bytes,callback -> callback(failed.openAudio(dir,type,audioType,bytes)) })
        broken.record(byteArrayOf(1),null,null,null);broken.close()
        assertFalse(failed.revokeAll())
        assertTrue(failed.describe().contains("writers=1"))
    }

    @Test fun realAudioProducerKeepsXcaudioFormatAndHasNoUnboundedFallback(): Unit = Fixture().use { f ->
        val outputs = f.outputs()
        val absent = AudioPacketCapture(f.audio, 100)
        absent.record(byteArrayOf(1), null, null, null); absent.close()
        assertFalse(f.audio.exists())
        val capture = AudioPacketCapture(f.audio, 100, maxPackets = 1, maxBytes = 64,
            provider = AudioCaptureOutputProvider { dir, type, audioType, bytes, ready -> ready(outputs.openAudio(dir,type,audioType,bytes)) }, audioType = "media")
        capture.record(byteArrayOf(1,2), byteArrayOf(3), 4, null)
        capture.close()
        val bytes = capture.file.readBytes()
        assertEquals("XCAUDIO1", String(bytes.copyOfRange(0,8), Charsets.US_ASCII))
        assertEquals(24+24+3,bytes.size)
        assertTrue(outputs.revokeAll())
    }
}
