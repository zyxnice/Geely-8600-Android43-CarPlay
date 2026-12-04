package com.shilapi.xcertplay.forensics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Real child processes (POSIX sh). Regression for INDEPENDENT-RECORDER-REVIEW P1-1. */
class CommandRunnerDeadlineTest {
    @Before fun requireShell() {
        assumeTrue("needs /bin/sh", File("/bin/sh").canExecute())
    }

    @Test fun childThatClosesOutputButKeepsRunningIsATimeoutWithinTheDeadline() {
        val started = System.nanoTime()
        val result = ProcessCommandRunner.run(listOf("/bin/sh", "-c", "exec 1>&- 2>&-; sleep 2"), 50)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("status=${result.status}", result.status.startsWith("TIMEOUT"))
        assertTrue("total time bounded by deadline + bounded cleanup, was $elapsedMs ms", elapsedMs < 50 + ProcessCommandRunner.CLEANUP_BUDGET_MS + 300)
    }

    @Test fun childThatNeverClosesOutputIsATimeout() {
        val started = System.nanoTime()
        val result = ProcessCommandRunner.run(listOf("/bin/sh", "-c", "echo partial; sleep 5"), 200)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(result.status.startsWith("TIMEOUT"))
        assertEquals("partial\n", String(result.output!!.readBytes()))
        assertTrue(elapsedMs < 200 + ProcessCommandRunner.CLEANUP_BUDGET_MS + 300)
    }

    @Test fun normalCommandAndExitCodesAreReported() {
        val ok = ProcessCommandRunner.run(listOf("/bin/sh", "-c", "echo hello"), 2_000)
        assertEquals("OK", ok.status)
        assertEquals("hello\n", String(ok.output!!.readBytes()))
        assertEquals("EXIT_3", ProcessCommandRunner.run(listOf("/bin/sh", "-c", "exit 3"), 2_000).status)
        assertTrue(ProcessCommandRunner.run(listOf("/nonexistent/command"), 500).status.startsWith("MISSING"))
    }
}
