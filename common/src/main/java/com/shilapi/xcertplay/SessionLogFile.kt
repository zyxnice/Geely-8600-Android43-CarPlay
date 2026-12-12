package com.shilapi.xcertplay

import java.io.Closeable
import java.io.File

/** Bounded, private diagnostics. Each write is redacted before touching storage. */
internal class SessionLogFile(
    val file: File,
    /** Test seam for a storage that refuses to rename; production always uses [File.renameTo]. */
    private val rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
) : Closeable {
    // Different Activity instances can still write the same log after a handoff.
    // Serialise reset/rotate/append across handles, including the rename-to-truncate interval.
    private val lock = pathLock(file.absoluteFile)
    private var closed = false
    fun reset(header: String) = synchronized(lock) {
        if (!com.shilapi.xcertplay.compat.RuntimeDiagnostics.enabled()) return@synchronized
        if (!closed) {
            file.parentFile?.mkdirs()
            rotate()
            file.writeText("")
            append(header)
        }
    }
    fun append(line: String) = synchronized(lock) {
        if (!com.shilapi.xcertplay.compat.RuntimeDiagnostics.enabled()) return@synchronized
        if (closed) return@synchronized
        val safe = DiagnosticRedactor.redact(line) ?: return@synchronized
        runCatching {
            if (file.length() > MAX_BYTES) {
                rotate()
                file.writeText("")
            }
            file.appendText(safe + "\n")
        }
        Unit
    }

    /**
     * Shifts the archives by renaming, so a rotation moves no log bytes on the caller's thread. Only the
     * slots below the first free one move; with all seven in use the oldest is the one given up, as before.
     * A refused rename falls back to the earlier whole-file copy for that step, and a failed copy throws
     * before the caller truncates the active file, so no step can lose the only copy of a log.
     */
    private fun rotate() {
        if (!file.exists() || file.length() == 0L) return
        val archives = ARCHIVE_NAMES.map { File(file.parentFile, it) }
        var free = archives.indexOfFirst { !it.exists() }
        if (free < 0) {
            free = archives.lastIndex
            archives[free].delete()
        }
        for (index in free downTo 1) move(archives[index - 1], archives[index])
        move(file, archives.first())
    }

    private fun move(source: File, destination: File) {
        if (rename(source, destination)) return
        source.copyTo(destination, overwrite = true)
    }

    override fun close() = synchronized(lock) { closed = true }
    companion object {
        private val locks = java.util.WeakHashMap<File, java.lang.ref.WeakReference<File>>()

        // Every live handle retains the actual key. The map alone retains neither the key nor the lock.
        private fun pathLock(path: File): File = synchronized(locks) {
            locks[path]?.get() ?: path.also { locks[it] = java.lang.ref.WeakReference(it) }
        }

        const val MAX_BYTES = 512 * 1024L
        private val ARCHIVE_NAMES = listOf("previous.log") + (2..7).map { "previous-$it.log" }
        val REPORT_NAMES = ARCHIVE_NAMES.reversed() + "diplay.log"
    }
}
