package com.shilapi.xcertplay

import android.util.Log
import com.shilapi.xcertplay.compat.RuntimeDiagnostics
import com.shilapi.xcertplay.forensics.ForensicsHub
import com.shilapi.xcertplay.orchestration.ConnectionTimeline
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Where connection timing lines go: the private session log (bounded, see [SessionLogFile]), logcat, and
 * the forensic connection ring. Logcat alone is a short ring on the head unit and loses a connection
 * within minutes.
 *
 * Process-wide, because a connection outlives the Activity that requested it: an adopted background
 * session keeps reporting into whichever session log is current. Callers only enqueue; the file is
 * written by this object's own writer thread, never by the caller (several events come from the main
 * thread and from the decoder). The queue is separate from [AsyncDiagnosticLog] so a burst of audio
 * diagnostics cannot push a timing line out.
 *
 * A line is bound, when it is queued, to the log attached at that moment, and is written to that log only.
 * A destroyed Activity therefore does not close its log itself: [release] queues the close behind the lines
 * already waiting for that log, and the writer thread closes it once they are written. The destroying
 * thread only enqueues. (Every Activity's log is a handle on the same path, logs/diplay.log; which file a
 * late line physically lands in follows that path's rotation, as for every other writer of the handle.)
 */
internal object ConnectionTimingLog {
    private const val TAG = "DiPlayTiming"
    /** [line] null: every line queued for [target] is before this entry, and the log can be closed. */
    private class Entry(val target: SessionLogFile, val line: String?, val order: Long)
    private val writer = if (RuntimeDiagnostics.enabled()) {
        BoundedDiagnosticWriter<Entry>(maxPending = 256, threadName = "diplay-timing-writer", write = ::write)
    } else null

    // Guards the three fields below and makes "read the target, take a number, enqueue" one step, so the
    // queue order is the number order and no line can be queued for a log behind that log's close entry.
    // Held for an enqueue only, never across file I/O.
    private val gate = Any()
    private var target: SessionLogFile? = null
    private var order = 0L
    /** Released logs not yet closed, with the number of their close entry; ascending. */
    private val released = ArrayDeque<Pair<SessionLogFile, Long>>()

    val timeline = ConnectionTimeline(sink = ::emit)

    /** The session log of the Activity that is now in charge. */
    fun attach(log: SessionLogFile?) = synchronized(gate) {
        target = log
    }

    /**
     * For a destroyed Activity, instead of closing [log] itself: no further line is bound to it (a newer
     * Activity's attachment is left alone), and it is closed on the writer thread after the lines already
     * queued for it. Never waits for the writer or for storage.
     */
    fun release(log: SessionLogFile?) {
        log ?: return
        val queued = synchronized(gate) {
            if (target === log) target = null
            val active = writer ?: return@synchronized false
            val at = ++order
            released.addLast(log to at)
            // If the queue later overflows and discards this entry, everything queued for the log before it
            // has been discarded too (oldest first), and the next entry written closes the log instead.
            active.enqueue(Entry(log, null, at))
            true
        }
        if (!queued) log.close()
    }

    private fun write(entry: Entry) {
        try {
            entry.line?.let(entry.target::append)
        } finally {
            closeReleased(entry.order)
        }
    }

    /** On the writer thread: closes every released log whose close entry is not after [upTo] in the queue. */
    private fun closeReleased(upTo: Long) {
        while (true) {
            val log = synchronized(gate) {
                released.firstOrNull()?.takeIf { it.second <= upTo }?.also { released.removeFirst() }
            } ?: return
            log.first.close()
        }
    }

    internal fun emit(line: String, nowMillis: Long = System.currentTimeMillis()) {
        if (!RuntimeDiagnostics.enabled()) return
        val safe = DiagnosticRedactor.redact(line) ?: return
        Log.i(TAG, safe)
        ForensicsHub.connectionEvent(safe)
        val active = writer ?: return
        val stamped = "${SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(nowMillis))}  $safe"
        synchronized(gate) {
            val file = target ?: return
            active.enqueue(Entry(file, stamped, ++order))
        }
    }

    internal fun awaitIdle(timeoutMillis: Long): Boolean = writer?.awaitIdle(timeoutMillis) ?: true
    internal val droppedCount: Long get() = writer?.droppedCount ?: 0
}
