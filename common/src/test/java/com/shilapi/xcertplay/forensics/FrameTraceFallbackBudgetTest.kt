package com.shilapi.xcertplay.forensics

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Independent review P1-FALLBACK: the frame trace writer chooses its directory per decoder
 * (`getExternalFilesDir(null) ?: filesDir`) and admits itself by its own 64 MiB directory rule, never through
 * the Store. Both directories it can write to must therefore be promised to it in advance.
 *
 * Real producer factory, real Store admission, the real paths, and the real `FrameTraceLog` writer of the
 * shared module (it is `internal` there, so it is constructed by its JVM name).
 */
class FrameTraceFallbackBudgetTest {
    @get:Rule val folder = TemporaryFolder()
    private val block = 4096L
    private val mib = 1024L * 1024
    private val traceFile = LegacyProducers.FRAME_TRACE_DIRECTORY_BYTES / LegacyProducers.FRAME_TRACE_FILES // 8 MiB, the writer's file limit

    private fun freeSpace(available: Long = 64L shl 30) = object : FreeSpace {
        override fun availableBytes() = available
        override fun blockSize() = block
    }

    private class Layout(val files: File, val external: File) {
        val externalTrace = File(external, "frame-trace")
        val internalTrace = File(files, "frame-trace")
    }

    private fun layout(): Layout {
        val files = folder.newFolder().canonicalFile
        val external = folder.newFolder().canonicalFile
        File(files, "logs").mkdirs()
        return Layout(files, external)
    }

    private fun store(layout: Layout, limit: Long?, enabled: Boolean = true, free: Long = 64L shl 30): ForensicsStore =
        ForensicsStore(File(layout.files, "forensics"), ForensicsBudget.of(limit), freeSpace(free),
            producers = LegacyProducers.of(layout.files, layout.external, enabled)).also { it.initialize() }

    /** History exactly as the trace writer leaves it: files of at most its 8 MiB limit. */
    private fun history(directory: File, count: Int) {
        directory.mkdirs()
        repeat(count) { RandomAccessFile(File(directory, "frame-trace-old-$it.csv"), "rw").use { file -> file.setLength(traceFile) } }
    }

    /** Commits everything the Store still offers (other diagnostics would take it the same way). */
    private fun commitRemaining(store: ForensicsStore): Reservation {
        val remaining = store.limitBytes - store.chargedBytes()
        assertTrue("something is left to promise: $remaining", remaining > 0)
        return store.reserve(remaining, emptyList(), "everything-left", evictable = false).reservation
            ?: throw AssertionError("the Store refused what it reported as remaining: ${store.lastRefusal}")
    }

    /** The shared module's real writer, filled until it stops at its own file limit. Returns the file. */
    private fun realWriterFills(directory: File, name: String): File {
        val file = File(directory, name)
        val type = Class.forName("com.shilapi.xcertplay.media.FrameTraceLog")
        val status = ArrayList<String>()
        val writer = type.getConstructor(File::class.java, Function1::class.java, Int::class.javaPrimitiveType, Long::class.javaPrimitiveType)
            .newInstance(file, { message: String -> synchronized(status) { status += message }; Unit }, 4096, traceFile)
        val event = type.methods.single { it.name == "event" && it.parameterTypes.size == 4 }
        // awaitClosed(n) is Thread.join(n): only a POSITIVE timeout is a bounded wait (0 would wait forever).
        val joined = type.getMethod("awaitClosed", Long::class.javaPrimitiveType)
        try {
            assertEquals(true, type.getMethod("start").invoke(writer))
            val deadline = System.nanoTime() + 60_000_000_000L
            // Events are offered without blocking (a full queue drops them); keep offering until the writer
            // reaches its file limit and ends by itself, exactly as a long session does.
            do {
                if (System.nanoTime() > deadline) throw AssertionError("writer did not reach its limit: ${synchronized(status) { status.toList() }} length=${file.length()}")
                repeat(2000) { event.invoke(writer, "RECEIVED", null, 123_456_789L, System.nanoTime()) }
            } while (joined.invoke(writer, 2L) != true)
        } finally {
            (writer as Closeable).close()
            // close() only marks the writer; its thread leaves within one 250 ms queue poll.
            assertEquals("the trace writer thread ended: ${synchronized(status) { status.toList() }}", true, joined.invoke(writer, 5_000L))
        }
        assertTrue("the writer admitted itself and wrote its file: ${file.length()} $status", file.length() > traceFile - mib)
        return file
    }

    @Test fun aSessionThatFallsBackToTheInternalDirectoryStaysInsideWhatWasPromised() {
        val layout = layout()
        history(layout.externalTrace, 8) // the external directory is already at the writer's 64 MiB cap
        val store = store(layout, 256 * mib)
        val limit = store.limitBytes
        val everything = commitRemaining(store)
        assertTrue(store.chargedBytes() <= limit)

        // A later decoder is answered null by the platform and writes to files/frame-trace instead. The
        // writer checks only that directory's own 64 MiB rule; nothing asks the Store.
        val written = realWriterFills(layout.internalTrace, "frame-trace-fallback-1.csv")
        assertTrue("first fallback file stays inside the promise: charged=${store.chargedBytes()} limit=$limit written=${written.length()}",
            store.chargedBytes() <= limit)

        // Reconnects can repeat this until that directory holds its own 64 MiB.
        history(layout.internalTrace, 7)
        assertTrue("a full fallback directory stays inside the promise: charged=${store.chargedBytes()} limit=$limit",
            store.chargedBytes() <= limit)
        everything.release()
    }

    @Test fun theHardCapHoldsWhenBothTraceDirectoriesFill() {
        val layout = layout()
        history(layout.externalTrace, 8)
        val store = store(layout, ForensicsBudget.HARD_LIMIT_BYTES, free = 64L shl 30)
        assertEquals(3_000_000_000L, store.limitBytes)
        val everything = commitRemaining(store)
        history(layout.internalTrace, 8)
        assertTrue("3,000,000,000 B is never exceeded: ${store.chargedBytes()}", store.chargedBytes() <= 3_000_000_000L)
        everything.release()
    }

    @Test fun bothDirectoriesWithHistoryAreChargedOnceEachAndTheFloorCountsBothPromises() {
        val layout = layout()
        history(layout.externalTrace, 3)
        history(layout.internalTrace, 2)
        val bound = LegacyProducers.FRAME_TRACE_DIRECTORY_BYTES + (LegacyProducers.FRAME_TRACE_FILES + 1) * block
        val producers = LegacyProducers.of(layout.files, layout.external, true)
        val trace = producers.filter { it.name.startsWith("frame_trace") }
        assertEquals("one entry per directory", listOf(layout.externalTrace, layout.internalTrace), trace.flatMap { it.paths })
        assertEquals("each directory keeps its own full promise", listOf(bound, bound), trace.map { it.bound(block) })
        assertEquals(listOf(block + 3 * traceFile, block + 2 * traceFile), trace.map { it.actual(block) })

        // 512 MiB floor: free space must cover the floor plus BOTH promises (and the logs') before anything new.
        val promises = store(layout, 256 * mib).producerPromiseBytes()
        assertTrue("both trace promises are in the floor deduction: $promises", promises >= 2 * bound)
        val floor = ForensicsBudget.of(256 * mib).freeReserveBytes
        assertEquals(512 * mib, floor)
        val tight = store(layout(), 256 * mib, free = floor + promises + 8 * block - 1)
        assertNull("one byte short of floor + promises + request is refused",
            tight.reserve(8 * block, emptyList(), "probe", evictable = false).reservation)
        assertTrue(tight.lastRefusal, tight.lastRefusal.startsWith("LOW_SPACE"))
    }

    @Test fun aDisabledTraceChargesOnlyWhatExistsAndTheSameDirectoryIsNeverCountedTwice() {
        val layout = layout()
        history(layout.externalTrace, 1)
        history(layout.internalTrace, 1)
        val off = LegacyProducers.of(layout.files, layout.external, false).filter { it.name.startsWith("frame_trace") }
        assertEquals("no future growth is promised when the writer cannot run", listOf(0L, 0L), off.map { it.bound(block) })
        assertEquals(listOf(block + traceFile, block + traceFile), off.map { it.actual(block) })

        // No external directory, or one that is the files directory itself: a single entry, a single promise.
        for (same in listOf<File?>(null, layout.files, File(layout.files, "."))) {
            val single = LegacyProducers.of(layout.files, same, true).filter { it.name.startsWith("frame_trace") }
            assertEquals("external=$same", 1, single.size)
            assertEquals(LegacyProducers.FRAME_TRACE_DIRECTORY_BYTES + 9 * block, single.single().bound(block))
        }
        val enabledStore = store(layout, 256 * mib)
        val granted = enabledStore.reserve(block, emptyList(), "probe", evictable = false).reservation
        assertNotNull("the default 256 MiB budget still admits new diagnostics with both promises charged", granted)
        granted!!.release()
        assertFalse(enabledStore.chargedBytes() > enabledStore.limitBytes)
    }

    /**
     * A1c review P2: `files/frame-trace` is a symbolic link to the ordinary `external/frame-trace`. Merging the
     * two names by their canonical path dropped the fallback producer, and with it the strict scan that
     * refuses a linked producer directory. The link must still be refused; the same holds the other way round.
     */
    @Test fun aLinkedTraceDirectoryIsRefusedByTheScanNotMergedAway() {
        for (linkIsInternal in listOf(true, false)) for (enabled in listOf(true, false)) {
            val layout = layout()
            val (link, target) = if (linkIsInternal) layout.internalTrace to layout.externalTrace else layout.externalTrace to layout.internalTrace
            history(target, 1)
            java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath())
            val what = "link=${if (linkIsInternal) "internal" else "external"} enabled=$enabled"
            // The Store refuses at its first strict scan: when it is initialized, or else at the reservation.
            val refusal = try {
                val store = store(layout, null, enabled)
                val result = store.reserve(block, emptyList(), "with-a-linked-trace-directory", evictable = false)
                assertNull("nothing is admitted while a trace directory is a link, $what (charged=${store.chargedBytes()})", result.reservation)
                "${result.refusal}:${result.detail}"
            } catch (error: java.io.IOException) {
                "initialize:${error.message}"
            }
            assertTrue("$what: $refusal", refusal.contains("SCAN_UNKNOWN:symlink:frame-trace"))
            val names = LegacyProducers.of(layout.files, layout.external, enabled).map { it.name }.filter { it.startsWith("frame_trace") }
            assertEquals("both directories keep their producer, $what", listOf("frame_trace", "frame_trace_fallback"), names)
            assertEquals("the linked history is untouched, $what", 1, target.listFiles()!!.size)
        }
    }
}
