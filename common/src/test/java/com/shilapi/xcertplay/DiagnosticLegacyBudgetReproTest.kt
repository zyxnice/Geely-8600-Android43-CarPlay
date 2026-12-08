package com.shilapi.xcertplay

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class DiagnosticLegacyBudgetReproTest {
    @Test fun existingReportIsNeverOverwritten() {
        val root = Files.createTempDirectory("legacy-report").toFile().canonicalFile
        val old = java.io.File(root, "DiPlay-诊断报告-existing.txt").apply { writeText("original evidence") }
        try {
            val method = DiagnosticExportStore.javaClass.getDeclaredMethod("writeLegacyFile", java.io.File::class.java, String::class.java, String::class.java)
            method.isAccessible = true
            runCatching { method.invoke(DiagnosticExportStore, root, old.name, "new report") }
            // With no running budget owner this formerly destructive entry must refuse new growth.
            assertEquals("original evidence", old.readText())
        } finally { root.deleteRecursively() }
    }
}
