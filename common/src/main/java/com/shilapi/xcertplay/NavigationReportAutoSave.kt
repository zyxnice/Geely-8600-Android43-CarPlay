// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.content.Context
import android.util.Log
import com.shilapi.xcertplay.forensics.DiagnosticSaveFailure
import com.shilapi.xcertplay.forensics.DiagnosticSaveException
import com.shilapi.xcertplay.forensics.LegacyProducers
import com.shilapi.xcertplay.hud.GeelyNavigationReport
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Only the H53 diagnostic collector produces reports. No UI, shared-log scan or network access. */
internal object NavigationReportAutoSave {
    private const val TAG = "DiPlayNavReport"
    private data class Pending(val app: Context, val report: GeelyNavigationReport, val endedAt: Long)
    // Leave room for a checkpoint and both end reports during a transient storage retry.
    private val writer = BoundedDiagnosticWriter<Pending>(maxPending = 4, threadName = "diplay-nav-report") {
        save(it)
    }

    fun enqueue(context: Context, report: GeelyNavigationReport) {
        val dropped = writer.droppedCount
        writer.enqueue(Pending(context.applicationContext, report, System.currentTimeMillis()))
        if (writer.droppedCount != dropped) Log.w(TAG, "navigation report queue full, oldest pending report dropped")
    }

    private fun save(pending: Pending) {
        val report = pending.report
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date(pending.endedAt))
        val category = if (report.reason.startsWith("limit-")) "限速" else "导航"
        val name = LegacyProducers.REPORT_PREFIX + "$category-$stamp.txt"
        val content = buildString {
            appendLine("DiPlay navigation diagnostics")
            appendLine("channelStartEpochMs=${report.channelStartMillis} endedAtEpochMs=${pending.endedAt} " +
                "reason=${report.reason} droppedLines=${report.droppedLines}")
            report.lines.forEach { appendLine(it) }
            appendLine("endOfReport lines=${report.lines.size}")
        }
        // Retry temporary admission failures only. A late response to a timed-out request may
        // leave an empty file. The store allocates a unique name and only a full write has a footer.
        for (attempt in 0..2) {
            try {
                val saved = DiagnosticExportStore.saveLegacy(pending.app, name, content)
                Log.i(TAG, "saved ${saved.lastPathSegment} reason=${report.reason} droppedLines=${report.droppedLines}")
                return
            } catch (error: Exception) {
                if (attempt == 2 || DiagnosticSaveException.failureOf(error) !in retryable) {
                    DiagnosticExportStore.logFailure(TAG, "navigation", error)
                    return
                }
                Thread.sleep(1_000L shl attempt)
            }
        }
    }

    private val retryable = setOf(
        DiagnosticSaveFailure.STORAGE_NOT_READY, DiagnosticSaveFailure.BUSY,
        DiagnosticSaveFailure.TRY_LATER, DiagnosticSaveFailure.NOT_RUNNING,
    )

    internal fun awaitIdle(timeoutMillis: Long) = writer.awaitIdle(timeoutMillis)
}
