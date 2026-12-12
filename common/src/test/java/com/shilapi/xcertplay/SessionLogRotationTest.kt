package com.shilapi.xcertplay

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** The real SessionLogFile on a real directory: what a rotation keeps, moves and refuses to lose. */
class SessionLogRotationTest {
    private val folder: File = Files.createTempDirectory("diplay-rotation").toFile()
    private val active = File(folder, "diplay.log")
    private val archiveNames = listOf("previous.log") + (2..7).map { "previous-$it.log" }

    @After fun tearDown() { folder.deleteRecursively() }

    private fun archive(index: Int) = File(folder, archiveNames[index])
    private fun fillAllSlots() {
        active.writeText("active\n")
        archiveNames.forEachIndexed { index, name -> File(folder, name).writeText("archive-$index\n") }
    }

    @Test fun aFullRotationRenamesEveryFileAndCopiesNone() {
        fillAllSlots()
        val renames = mutableListOf<Pair<String, String>>()
        val log = SessionLogFile(active) { from, to ->
            from.renameTo(to).also { moved -> assertTrue("rename ${from.name} -> ${to.name}", moved) }
                .also { renames += from.name to to.name }
        }
        log.reset("header")
        // Every move was a successful rename, so the copy fallback never ran: no log byte was rewritten.
        assertEquals(
            (6 downTo 1).map { archiveNames[it - 1] to archiveNames[it] } + ("diplay.log" to "previous.log"),
            renames,
        )
        assertEquals("active\n", archive(0).readText())
        for (index in 1..6) assertEquals("archive-${index - 1}\n", archive(index).readText())
        assertEquals("header\n", active.readText())
        assertEquals(8, folder.list()!!.size)
    }

    @Test fun aRefusedRenameFallsBackToTheCopyWithTheSameResult() {
        fillAllSlots()
        SessionLogFile(active) { _, _ -> false }.reset("header")
        assertEquals("active\n", archive(0).readText())
        for (index in 1..6) assertEquals("archive-${index - 1}\n", archive(index).readText())
        assertEquals("header\n", active.readText())
    }

    @Test fun oneRefusedRenameInTheMiddleStillShiftsEverythingOnce() {
        fillAllSlots()
        SessionLogFile(active) { from, to -> from.name != "previous-3.log" && from.renameTo(to) }.reset("header")
        assertEquals("active\n", archive(0).readText())
        for (index in 1..6) assertEquals("archive-${index - 1}\n", archive(index).readText())
        assertEquals("header\n", active.readText())
    }

    @Test fun onlyTheSlotsBelowTheFirstFreeOneMove() {
        active.writeText("active\n")
        archive(0).writeText("archive-0\n")
        archive(1).writeText("archive-1\n")
        archive(5).writeText("archive-5\n") // a gap at 2..4: the old tail has no reason to be given up
        SessionLogFile(active).reset("header")
        assertEquals("active\n", archive(0).readText())
        assertEquals("archive-0\n", archive(1).readText())
        assertEquals("archive-1\n", archive(2).readText())
        assertFalse(archive(3).exists())
        assertEquals("archive-5\n", archive(5).readText())
    }

    @Test fun aMoveThatCannotCompleteLeavesTheActiveLogUntruncated() {
        active.writeText("only copy\n")
        // previous.log cannot be replaced: it is a directory that is not empty.
        File(archive(0), "pinned").apply { parentFile!!.mkdirs(); writeText("x") }
        val log = SessionLogFile(active) { _, _ -> false }
        assertTrue(runCatching { log.reset("header") }.isFailure)
        assertEquals("only copy\n", active.readText())
        // The size-triggered path swallows the same failure and also keeps the file as it is.
        val big = "y".repeat(600) + "\n"
        active.writeText(big.repeat((SessionLogFile.MAX_BYTES / big.length).toInt() + 2))
        val before = active.length()
        log.append("dropped while rotation is impossible")
        assertEquals(before, active.length())
        assertTrue(File(archive(0), "pinned").isFile)
    }

    @Test fun sizeTriggeredRotationsKeepEveryLineOnceAndInOrder() {
        val log = SessionLogFile(active)
        log.reset("header")
        val lines = (0 until 9_000).map { "line %06d ".format(it) + "x".repeat(140) }
        lines.forEach(log::append)
        assertTrue("at least two rotations", archive(1).isFile)
        val stored = SessionLogFile.REPORT_NAMES.map { File(folder, it) }.filter { it.isFile }.flatMap { it.readLines() }
        assertEquals(listOf("header") + lines, stored)
        assertTrue(archive(0).length() > SessionLogFile.MAX_BYTES)
        assertTrue(archive(0).length() <= SessionLogFile.MAX_BYTES + 700 * 3 + 1)
    }

    @Test fun concurrentWritersLoseAndDuplicateNothingAcrossRotations() {
        val log = SessionLogFile(active)
        log.reset("header")
        val writers = 4
        val perWriter = 2_500
        val start = CountDownLatch(1)
        val threads = (0 until writers).map { writer ->
            Thread {
                start.await()
                for (index in 0 until perWriter) log.append("w$writer line %05d ".format(index) + "x".repeat(140))
            }.apply { start() }
        }
        start.countDown()
        threads.forEach { it.join(30_000) }
        assertTrue("rotated", archive(0).isFile)
        val stored = SessionLogFile.REPORT_NAMES.map { File(folder, it) }.filter { it.isFile }.flatMap { it.readLines() }
        assertEquals(writers * perWriter + 1, stored.size)
        for (writer in 0 until writers) {
            // Per-writer order survives rotation because the archives are read oldest first.
            assertEquals(
                (0 until perWriter).map { "w$writer line %05d".format(it) },
                stored.filter { it.startsWith("w$writer ") }.map { it.take(13) },
            )
        }
    }

    @Test fun aClosedLogIgnoresLaterLinesAndResets() {
        val log = SessionLogFile(active)
        log.reset("header")
        log.append("kept")
        log.close()
        log.append("late")
        log.reset("second header")
        assertEquals(listOf("header", "kept"), active.readLines())
        assertFalse(archive(0).exists())
    }
}
