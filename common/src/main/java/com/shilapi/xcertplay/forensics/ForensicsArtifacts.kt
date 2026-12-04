package com.shilapi.xcertplay.forensics

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Packs a committed (or recovered `.incomplete`) incident into `exports/<name>.zip` for transfer.
 *
 * The bundle and its archive coexist during and after export, so the reservation covers the whole
 * archive up front: payload + deflate worst-case expansion + per-entry headers + blocks. The archive
 * is written to `<name>.zip.tmp` and renamed when complete; a crash leaves only the `.tmp`, which
 * [ForensicsStore.recoverAfterRestart] removes. The archive stays in private storage.
 */
object IncidentExporter {
    fun export(store: ForensicsStore, incident: File): File? {
        val name = incident.name
        if (!(OwnedNames.incident.matches(name) || OwnedNames.incomplete.matches(name)) || incident.parentFile != store.incidents) {
            return null
        }
        if (FileSafety.isSymlink(incident)) return null
        // The lease spans enumeration, reservation (which may evict), compression and rename, so the
        // source can never be chosen for eviction to make room for its own copy.
        val lease = store.leaseForRead(incident) ?: return null
        try {
            return exportLeased(store, incident, name)
        } finally {
            lease.release()
        }
    }

    private fun exportLeased(store: ForensicsStore, incident: File, name: String): File? {
        val files = incident.walkTopDown().filter { it.isFile && !FileSafety.isSymlink(it) }.toList()
        val payload = files.sumOf { it.length() }
        // Deflate stored-block fallback: <= 5 bytes per 16 KiB block; plus ~(30+46+name) per entry.
        val estimate = payload + payload / 16384 * 5 + files.sumOf { 128L + 2 * it.path.length } + 64 * 1024 + 2 * store.blockBytes
        val temporary = File(store.exports, "$name.zip.tmp")
        val target = File(store.exports, "$name.zip")
        val reservation = store.reserve(estimate, listOf(temporary, target), "export:$name").reservation ?: return null
        try {
            ZipOutputStream(reservation.outputStream(temporary)).use { zip ->
                for (file in files) {
                    zip.putNextEntry(ZipEntry(file.relativeTo(incident).path))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            if (!temporary.renameTo(target)) throw IOException("export_rename")
            return target
        } catch (error: IOException) {
            FileSafety.deleteOwned(temporary)
            return null
        } finally {
            reservation.release()
        }
    }
}

/**
 * Fixed-size (64 KiB) record log for facts that must survive even when no bundle fits:
 * SKIPPED_LOW_SPACE, QUOTA refusals, process death during an incident. The file is allocated once
 * under a reservation; later writes overwrite 256-byte slots in place and never grow the file.
 */
class EmergencyLog(private val store: ForensicsStore) {
    private val file = File(store.root, NAME)
    @Volatile var available: Boolean = false; private set
    @Volatile var status: String = "NOT_INITIALIZED"; private set

    fun initialize() {
        synchronized(this) {
            if (FileSafety.isSymlink(file)) { status = "INVALID:symlink"; return }
            if (file.isFile && file.length() == SIZE) { available = true; status = "OK"; return }
            val reservation = store.reserve(SIZE + store.blockBytes, listOf(file), "emergency-log").reservation
            if (reservation == null) {
                status = "SKIPPED:${store.lastRefusal}"
                return
            }
            try {
                RandomAccessFile(file, "rw").use { it.setLength(SIZE) }
                available = true
                status = "OK"
            } catch (error: IOException) {
                status = "ERROR:${error.javaClass.simpleName}"
            } finally {
                reservation.release()
            }
        }
    }

    /** Writes one record (truncated to the slot); returns false when the log is unavailable. */
    fun write(epochMillis: Long, record: String): Boolean = synchronized(this) {
        if (!available) return false
        try {
            RandomAccessFile(file, "rw").use { raf ->
                if (raf.length() != SIZE) { available = false; return false }
                raf.seek(0)
                val next = (runCatching { raf.readInt() }.getOrDefault(0).coerceIn(0, SLOTS - 1) + 1) % SLOTS
                val line = ("$epochMillis $record").replace('\n', ' ').toByteArray(Charsets.UTF_8)
                val slot = ByteArray(SLOT)
                System.arraycopy(line, 0, slot, 0, minOf(line.size, SLOT - 1))
                slot[SLOT - 1] = '\n'.code.toByte()
                raf.seek((next * SLOT).toLong())
                raf.write(slot)
                raf.seek(0)
                raf.writeInt(next)
            }
            true
        } catch (error: IOException) {
            false
        }
    }

    /** Records in slot order (slot 0 holds the cursor and is not a record). */
    fun records(): List<String> = synchronized(this) {
        if (!file.isFile) return emptyList()
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return emptyList()
        (1 until SLOTS).mapNotNull { index ->
            val slot = bytes.copyOfRange(index * SLOT, (index + 1) * SLOT)
            val end = slot.indexOfFirst { it == 0.toByte() || it == '\n'.code.toByte() }.let { if (it < 0) SLOT else it }
            if (end == 0) null else String(slot, 0, end, Charsets.UTF_8)
        }
    }

    companion object {
        const val NAME = "emergency.log"
        const val SLOT = 256
        const val SLOTS = 256
        const val SIZE = (SLOT * SLOTS).toLong()
    }
}

/**
 * Two alternating segments (`blackbox/segment-A.bin`, `segment-B.bin`), each capped at
 * [segmentBytes], holding recent stage/sample lines so a power loss or process death loses at most
 * the last flush interval. The space for both segments is reserved for the lifetime of the black box
 * and the writer enforces the cap itself, so rewriting a segment never changes the charge.
 *
 * At start the previous process's segments are moved to `lastboot/` (replacing an older copy).
 */
class BlackBox(private val store: ForensicsStore, private val segmentBytes: Long = DEFAULT_SEGMENT_BYTES) {
    private var reservation: Reservation? = null
    private var current = File(store.blackbox, "segment-A.bin")
    @Volatile var status: String = "NOT_STARTED"; private set
    @Volatile var droppedLines: Long = 0; private set

    /** Must be called once per process before [append]; preserves the previous segments. */
    fun start(): Boolean = synchronized(this) {
        if (reservation != null) return true
        preserveLastBoot()
        val segments = listOf(File(store.blackbox, "segment-A.bin"), File(store.blackbox, "segment-B.bin"))
        val granted = store.reserve(2 * (segmentBytes + store.blockBytes), segments, "blackbox").reservation
        if (granted == null) {
            status = "SKIPPED:${store.lastRefusal}"
            return false
        }
        reservation = granted
        segments.forEach { runCatching { it.writeBytes(ByteArray(0)) } }
        current = segments[0]
        status = "OK"
        true
    }

    fun append(lines: List<String>) = synchronized(this) {
        if (reservation == null || lines.isEmpty()) return
        val payload = lines.joinToString(separator = "\n", postfix = "\n").toByteArray(Charsets.UTF_8)
        if (payload.size > segmentBytes) {
            droppedLines += lines.size
            return
        }
        try {
            if (current.length() + payload.size > segmentBytes) {
                current = if (current.name == "segment-A.bin") File(store.blackbox, "segment-B.bin") else File(store.blackbox, "segment-A.bin")
                current.writeBytes(ByteArray(0))
            }
            java.io.FileOutputStream(current, true).use { it.write(payload) }
        } catch (error: IOException) {
            droppedLines += lines.size
            status = "WRITE_ERROR:${error.javaClass.simpleName}"
        }
    }

    /** Current segments, oldest first, for copying into an incident. */
    fun segments(): List<File> = synchronized(this) {
        val other = if (current.name == "segment-A.bin") File(store.blackbox, "segment-B.bin") else File(store.blackbox, "segment-A.bin")
        listOf(other, current).filter { it.isFile }
    }

    fun stop() = synchronized(this) {
        reservation?.release()
        reservation = null
        status = "STOPPED"
    }

    private fun preserveLastBoot() {
        val previous = store.blackbox.listFiles()?.filter { OwnedNames.segment.matches(it.name) && it.isFile && it.length() > 0 }.orEmpty()
        if (previous.isEmpty()) return
        store.lastboot.listFiles()?.filter { OwnedNames.segment.matches(it.name) }?.forEach { FileSafety.deleteOwned(it) }
        previous.forEach { segment -> segment.renameTo(File(store.lastboot, segment.name)) }
    }

    companion object {
        const val DEFAULT_SEGMENT_BYTES = 512L * 1024
    }
}

/** Re-checks a bundle against its manifest: every listed file's size and SHA-256. */
object IncidentVerifier {
    /** Empty list = consistent; otherwise one entry per problem (MISSING_MANIFEST, MISSING:, SIZE:, SHA256:). */
    fun verify(bundle: File): List<String> {
        val manifestFile = File(bundle, "manifest.json")
        if (!manifestFile.isFile || FileSafety.isSymlink(manifestFile)) return listOf("MISSING_MANIFEST")
        val manifest = runCatching { org.json.JSONObject(manifestFile.readText()) }.getOrNull() ?: return listOf("INVALID_MANIFEST")
        val files = manifest.optJSONArray("files") ?: return listOf("INVALID_MANIFEST:no_files")
        val problems = ArrayList<String>()
        for (index in 0 until files.length()) {
            val entry = files.getJSONObject(index)
            val relative = entry.getString("file")
            val expectedHash = entry.optString("sha256", "")
            if (expectedHash.isEmpty()) continue
            val file = File(bundle, relative)
            when {
                !file.isFile || FileSafety.isSymlink(file) -> problems += "MISSING:$relative"
                file.length() != entry.optLong("bytes", -1) -> problems += "SIZE:$relative"
                IncidentBundle.sha256(file) != expectedHash -> problems += "SHA256:$relative"
            }
        }
        return problems
    }
}
