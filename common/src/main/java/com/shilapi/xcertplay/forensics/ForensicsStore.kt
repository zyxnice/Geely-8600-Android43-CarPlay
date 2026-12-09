package com.shilapi.xcertplay.forensics

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * Storage budget for everything the forensics module writes.
 *
 * - [HARD_LIMIT_BYTES] (3,000,000,000 bytes, decimal) can never be exceeded; any configured value
 *   above it, below [MIN_LIMIT_BYTES], or unparsable is clamped/replaced and the reason recorded.
 * - [DEFAULT_LIMIT_BYTES] (256 MiB) is the default target, not a size to fill.
 * - [freeReserveBytes] (>= 512 MiB) of the app partition must stay free after every reservation.
 */
class ForensicsBudget private constructor(
    val limitBytes: Long,
    val freeReserveBytes: Long,
    val configNote: String,
) {
    companion object {
        const val HARD_LIMIT_BYTES = 3_000_000_000L
        const val DEFAULT_LIMIT_BYTES = 256L * 1024 * 1024
        const val MIN_LIMIT_BYTES = 8L * 1024 * 1024
        const val MIN_FREE_RESERVE_BYTES = 512L * 1024 * 1024

        fun of(limitBytes: Long?, freeReserveBytes: Long? = null): ForensicsBudget {
            val notes = ArrayList<String>()
            val limit = when {
                limitBytes == null -> DEFAULT_LIMIT_BYTES
                limitBytes > HARD_LIMIT_BYTES -> { notes += "limit_clamped_to_hard_cap"; HARD_LIMIT_BYTES }
                limitBytes < MIN_LIMIT_BYTES -> { notes += "limit_raised_to_minimum"; MIN_LIMIT_BYTES }
                else -> limitBytes
            }
            val reserve = when {
                freeReserveBytes == null -> MIN_FREE_RESERVE_BYTES
                freeReserveBytes < MIN_FREE_RESERVE_BYTES -> { notes += "free_reserve_raised_to_minimum"; MIN_FREE_RESERVE_BYTES }
                else -> freeReserveBytes
            }
            return ForensicsBudget(limit, reserve, notes.joinToString(";"))
        }

        /** Reads `limitBytes`/`freeReserveBytes` from a private properties file; bad values are ignored. */
        fun load(config: File): ForensicsBudget {
            if (!config.isFile) return of(null).withNote("config_absent")
            val properties = java.util.Properties()
            val read = runCatching { config.inputStream().use { properties.load(it) } }
            if (read.isFailure) return of(null).withNote("config_unreadable")
            val limit = properties.getProperty("limitBytes")?.trim()?.toLongOrNull()
            val reserve = properties.getProperty("freeReserveBytes")?.trim()?.toLongOrNull()
            val budget = of(limit, reserve)
            return if (properties.getProperty("limitBytes") != null && limit == null) budget.withNote("limit_unparsable") else budget
        }
    }

    fun withNote(note: String) = ForensicsBudget(limitBytes, freeReserveBytes, listOf(configNote, note).filter { it.isNotEmpty() }.joinToString(";"))
}

/** Free space of the partition holding the forensics root (StatFs on device). */
fun interface FreeSpace {
    fun availableBytes(): Long

    /** Filesystem block size used to charge physical allocation (StatFs.getBlockSizeLong). */
    fun blockSize(): Long = DEFAULT_BLOCK_BYTES

    companion object {
        const val DEFAULT_BLOCK_BYTES = 4096L
    }
}

/**
 * An existing diagnostic writer outside the forensics store (e.g. files/logs) whose files are counted
 * but never written or deleted by this module. Its charge is `max(actual, bound)`: [bound] is the size
 * the producer can NORMALLY grow to under its own existing rules (derived from its source, per block
 * size), so its future growth is already budgeted when forensics reserves space; a larger actual size
 * (unexpected leftovers) is still counted in full. `bound = 0` means "count actual only" (an unbounded
 * or disabled producer; see [note]).
 */
class ExternalProducer(
    val name: String,
    val paths: List<File>,
    /** Normal upper bound for the given physical block size, in bytes. */
    val bound: (blockBytes: Long) -> Long,
    val note: String,
    private val actualScan: ((Long) -> Long)? = null,
) {
    fun actual(blockBytes: Long): Long = actualScan?.invoke(blockBytes) ?: paths.sumOf { FileSafety.sizeOf(it, blockBytes = blockBytes) }
}

/**
 * Bytes promised to one writer. Paths in [ownedPaths] are excluded from the usage scan while the
 * reservation is open (so in-progress bytes are counted once, as the reserved amount).
 *
 * Physical allocation is charged, not just payload: every file opened through [outputStream] and
 * every directory created through [mkdirs] first claims one filesystem block (covering per-file
 * rounding and the directory entry), and at most [maxEntries] files/directories may be created, so
 * many tiny files cannot exceed the reservation on disk.
 */
class Reservation internal constructor(
    private val store: ForensicsStore,
    val id: Long,
    val reservedBytes: Long,
    val ownedPaths: List<File>,
    val purpose: String,
    private val blockBytes: Long,
    val maxEntries: Int,
) {
    private val used = AtomicLong(0)
    private val entries = java.util.concurrent.atomic.AtomicInteger(0)
    val createdEntries: Int get() = entries.get()
    @Volatile var released = false; private set

    val usedBytes: Long get() = used.get()
    val remainingBytes: Long get() = reservedBytes - used.get()

    /** Claims [bytes] of this reservation; false (nothing claimed) if it would exceed it. */
    fun claim(bytes: Long): Boolean {
        while (true) {
            val current = used.get()
            if (current + bytes > reservedBytes) return false
            if (used.compareAndSet(current, current + bytes)) return true
        }
    }

    /** A file stream that refuses bytes beyond this reservation (throws [QuotaExceededException]). */
    fun outputStream(file: File, append: Boolean = false): QuotaStream {
        store.requireOwnedPath(file)
        if (!(append && file.isFile)) chargeEntry("file:${file.name}")
        return QuotaStream(FileOutputStream(file, append), this)
    }

    /** Creates missing directories up to [directory], charging one block per created level. */
    fun mkdirs(directory: File) {
        store.requireOwnedPath(directory)
        if (directory.isDirectory) return
        directory.parentFile?.let { if (!it.isDirectory) mkdirs(it) }
        chargeEntry("dir:${directory.name}")
        if (!directory.mkdir() && !directory.isDirectory) throw IOException("mkdir_failed:${directory.name}")
    }

    private fun chargeEntry(what: String) {
        if (entries.incrementAndGet() > maxEntries) {
            entries.decrementAndGet()
            throw QuotaExceededException("reservation $id ($purpose) entry limit $maxEntries: $what")
        }
        if (!claim(blockBytes)) {
            entries.decrementAndGet()
            throw QuotaExceededException("reservation $id ($purpose) full: block for $what")
        }
    }

    fun release() {
        if (!released) {
            released = true
            store.releaseReservation(this)
        }
    }
}

class QuotaExceededException(message: String) : IOException(message)

/**
 * File stream bounded by a [Reservation]. [close] flushes and fsyncs; an fsync failure does not throw
 * (the bytes were written) but is kept in [syncError] so callers report "written, not durable"
 * instead of silent success.
 */
class QuotaStream internal constructor(private val delegate: FileOutputStream, private val reservation: Reservation) : OutputStream() {
    @Volatile var syncError: String? = null; private set
    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        if (!reservation.claim(len.toLong())) {
            throw QuotaExceededException("reservation ${reservation.id} (${reservation.purpose}) full: ${reservation.reservedBytes}")
        }
        delegate.write(b, off, len)
    }
    override fun flush() = delegate.flush()
    override fun close() {
        try {
            delegate.flush()
            try {
                delegate.fd.sync()
            } catch (error: IOException) {
                syncError = error.javaClass.simpleName
            }
        } finally {
            delegate.close()
        }
    }
}

/** Why a reservation was refused. */
enum class RefusalReason { QUOTA, LOW_SPACE, INVALID_REQUEST, STORE_UNAVAILABLE }

class ReservationResult private constructor(
    val reservation: Reservation?,
    val refusal: RefusalReason?,
    val detail: String,
    /**
     * With [RefusalReason.LOW_SPACE]: the free space could not be READ, so the floor cannot be proven. The
     * refusal is the same; it is not a measured shortage and must not be reported to the user as one.
     */
    val freeSpaceUnknown: Boolean = false,
) {
    companion object {
        fun granted(reservation: Reservation) = ReservationResult(reservation, null, "")
        fun refused(reason: RefusalReason, detail: String, freeSpaceUnknown: Boolean = false) =
            ReservationResult(null, reason, detail, freeSpaceUnknown)
    }
}

/**
 * Root of all forensic storage and the single authority on its budget.
 *
 * Layout under [root] (`files/forensics`): `incidents/` (committed `incident-*`, in-progress
 * `.tmp-incident-*`, recovered `*.incomplete`), `exports/` (`incident-*.zip`), `blackbox/`
 * (`segment-A.bin`, `segment-B.bin`), `lastboot/` (previous process's segments), `capture/`
 * (`capture-<nonce>` directories written by the capture helper), `helper/` (`out-<nonce>`
 * snapshot output) and `emergency.log` (fixed 64 KiB, preallocated).
 *
 * Every reservation and eviction runs under [lock]; business threads never call into this class.
 * Deletion is limited to entries matching [OwnedNames] inside these subdirectories, and symbolic
 * links are never followed (a link is removed as a link, its target is never touched).
 */
class ForensicsStore(
    val root: File,
    private val budget: ForensicsBudget,
    private val freeSpace: FreeSpace,
    /** Existing diagnostic files (e.g. files/logs) counted against the budget but never deleted. */
    private val countedExternal: List<File> = emptyList(),
    /** Upper bound on files+directories any single reservation may create. */
    private val maxEntriesPerReservation: Int = 512,
    /** Existing producers charged as max(actual, normal bound) (see [ExternalProducer]). */
    private val producers: List<ExternalProducer> = emptyList(),
) {
    private val lock = Any()
    /** Physical allocation unit used for every charge and scan (sane bounds if StatFs is odd). */
    val blockBytes: Long = runCatching { freeSpace.blockSize() }.getOrDefault(FreeSpace.DEFAULT_BLOCK_BYTES).coerceIn(512L, 65536L)
    private val open = LinkedHashMap<Long, Reservation>()
    private val leases = HashMap<File, Int>()
    private var nextId = 1L
    @Volatile var lastRefusal: String = ""; private set

    val incidents = File(root, "incidents")
    val exports = File(root, "exports")
    val blackbox = File(root, "blackbox")
    val lastboot = File(root, "lastboot")
    val capture = File(root, "capture")
    val helperOut = File(root, "helper")

    val limitBytes: Long get() = budget.limitBytes
    val freeReserveBytes: Long get() = budget.freeReserveBytes
    val configNote: String get() = budget.configNote

    /** Creates the layout; refuses a root or subdirectory that is a symbolic link. */
    fun initialize() {
        synchronized(lock) {
            if (root.exists() && FileSafety.isSymlink(root)) throw IOException("forensics_root_is_symlink")
            if (!root.isDirectory && !root.mkdirs()) throw IOException("forensics_root_create")
            for (directory in listOf(incidents, exports, blackbox, lastboot, capture, helperOut)) {
                if (directory.exists() && FileSafety.isSymlink(directory)) throw IOException("forensics_subdir_symlink:${directory.name}")
                if (!directory.isDirectory && !directory.mkdirs()) throw IOException("forensics_subdir_create:${directory.name}")
            }
        }
    }

    /** Bytes currently charged: scan (minus open reservations' paths) + open reservations + external. */
    fun chargedBytes(): Long = synchronized(lock) { chargedLocked() }

    /**
     * How many full passes over the producer list (each one lists every producer directory, including the
     * shared-storage root) and how many recursive scans of the forensics root this Store has done. Plain
     * counters for measurement; nothing decides on them.
     */
    @Volatile
    var producerScanPasses = 0L
        private set

    @Volatile
    var rootScans = 0L
        private set

    fun externalBytes(): Long = countedExternal.sumOf { FileSafety.sizeOf(it, blockBytes = blockBytes) } +
        producers.sumOf { maxOf(it.actual(blockBytes), it.bound(blockBytes)) }.also { producerScanPasses++ }

    /**
     * Free-space promise of existing producers: their FULL charge max(actual, bound), not bound - actual.
     * Producers do not take this lock, so an "actual" scanned after the free-space snapshot could already
     * include bytes the snapshot did not see (old available + new actual). Like open reservations, the whole
     * promise is deducted; the realized part is counted twice, bounded by the producers' bounds.
     */
    fun producerPromiseBytes(): Long = producers.sumOf { maxOf(it.actual(blockBytes), it.bound(blockBytes)) }.also { producerScanPasses++ }

    /** Per-producer accounting for the capability report. */
    fun producerReport(): String = producers.joinToString(";") {
        "${it.name}:actual=${it.actual(blockBytes)},bound=${it.bound(blockBytes)},${it.note}"
    }.also { producerScanPasses++ }

    /**
     * For diagnostic text only (capability report, incident metadata, log lines): the value, or the named
     * unknown when a producer scan cannot be completed. Admission never reads this; [reserve] and
     * [checkOutsideBudget] rescan and refuse on their own.
     */
    fun describe(read: () -> Any): Any = try { read() } catch (error: Exception) { "SCAN_UNKNOWN:${error.message}" }

    /**
     * Free-space check for writes that are deliberately OUTSIDE the diagnostic budget (program code such
     * as the helper dex and its VM cache): they must still leave the partition floor intact, after all
     * open promises and producer headroom. Returns null if allowed, else the reason.
     */
    fun checkOutsideBudget(bytes: Long): String? = synchronized(lock) {
        val available = runCatching { freeSpace.availableBytes() }.getOrDefault(-1L)
        if (available < 0) return@synchronized "free_space_unknown"
        // An unknown producer scan is a refusal with its reason, like in reserve; never an exception.
        val outstanding = open.values.sumOf { it.reservedBytes } + try { producerPromiseBytes() } catch (error: Exception) {
            return@synchronized "SCAN_UNKNOWN:${error.javaClass.simpleName}:${error.message}"
        }
        if (available - outstanding - bytes < budget.freeReserveBytes)
            "LOW_SPACE:available=$available outstanding=$outstanding request=$bytes floor=${budget.freeReserveBytes}" else null
    }

    /**
     * Reserves [bytes] for [ownedPaths] (which must be inside [root]). Evicts lower-priority owned
     * data if needed; refuses (never partially grants) when the budget or free-space floor would be
     * crossed. Refusals are remembered in [lastRefusal] for the incident/capability record.
     */
    fun reserve(bytes: Long, ownedPaths: List<File>, purpose: String, evictable: Boolean = true): ReservationResult {
        if (bytes <= 0 || bytes > budget.limitBytes) return refuse(RefusalReason.INVALID_REQUEST, "bytes=$bytes")
        ownedPaths.forEach { if (!isInside(it)) return refuse(RefusalReason.INVALID_REQUEST, "path_outside:${it.name}") }
        synchronized(lock) {
            if (!root.isDirectory) return refuse(RefusalReason.STORE_UNAVAILABLE, "root_missing")
            var attempt = try { check(bytes) } catch (error: Exception) {
                return refuse(RefusalReason.STORE_UNAVAILABLE, "SCAN_UNKNOWN:${error.javaClass.simpleName}:${error.message}")
            }
            if (attempt != null && evictable) {
                try {
                    evictLocked(bytes, ownedPaths)
                    attempt = check(bytes)
                } catch (error: Exception) {
                    return refuse(RefusalReason.STORE_UNAVAILABLE, "SCAN_UNKNOWN:${error.javaClass.simpleName}:${error.message}")
                }
            }
            if (attempt != null) return refuse(attempt.reason, attempt.detail, attempt.freeSpaceUnknown)
            val reservation = Reservation(
                this, nextId++, bytes, ownedPaths.map { it.absoluteFile }, purpose, blockBytes, maxEntriesPerReservation,
            )
            open[reservation.id] = reservation
            return ReservationResult.granted(reservation)
        }
    }

    /**
     * Registers an EXISTING obligation (an unconfirmed writer of an earlier process may still grow its output
     * to [bytes]): unlike [reserve] it is never refused, because the bytes may be written whatever we decide.
     * Registered before any new allocation, it is counted like an open reservation, so every later [reserve]
     * of any category fails closed (quota and free-space floor) while the debt is outstanding. Owned paths
     * keep their files; release only after the writer is confirmed gone.
     */
    fun adoptDebt(bytes: Long, ownedPaths: List<File>, purpose: String): Reservation = synchronized(lock) {
        val reservation = Reservation(
            this, nextId++, bytes.coerceAtLeast(0), ownedPaths.map { it.absoluteFile }, "debt:$purpose", blockBytes, maxEntriesPerReservation,
        )
        open[reservation.id] = reservation
        reservation
    }

    /** Charged bytes above the limit right now (existing debts can exceed it; nothing new is granted then). */
    fun overLimitBytes(): Long = (chargedBytes() - budget.limitBytes).coerceAtLeast(0)

    private class Refused(val reason: RefusalReason, val detail: String, val freeSpaceUnknown: Boolean = false)

    private fun check(bytes: Long): Refused? {
        val charged = chargedLocked()
        if (charged + bytes > budget.limitBytes) {
            return Refused(RefusalReason.QUOTA, "charged=$charged request=$bytes limit=${budget.limitBytes}")
        }
        val available = runCatching { freeSpace.availableBytes() }.getOrDefault(-1L)
        // Not readable is refused like a shortage (the floor cannot be proven) but is marked as unknown.
        if (available < 0) return Refused(RefusalReason.LOW_SPACE, "free_space_unknown", freeSpaceUnknown = true)
        // Conservative by design: subtract the FULL promise of every open reservation. Writers do not
        // hold this lock, so any "already realized" measurement can be paired with a stale snapshot
        // (and the black box truncates/rewrites, so realized size is not monotonic). Since no writer
        // can exceed its reservation, free space after all of them write is >= snapshot - promises
        // - request >= floor in every interleaving. Cost: bytes already written by still-open
        // reservations are counted twice, bounded by those reservations' size.
        // Existing producers' full promise (see producerPromiseBytes) is kept off the floor as well.
        val outstanding = open.values.sumOf { it.reservedBytes } + producerPromiseBytes()
        if (available - outstanding - bytes < budget.freeReserveBytes) {
            return Refused(RefusalReason.LOW_SPACE,
                "available=$available outstanding=$outstanding request=$bytes floor=${budget.freeReserveBytes}")
        }
        return null
    }

    private fun refuse(reason: RefusalReason, detail: String, freeSpaceUnknown: Boolean = false): ReservationResult {
        lastRefusal = "$reason:$detail"
        return ReservationResult.refused(reason, detail, freeSpaceUnknown)
    }

    internal fun releaseReservation(reservation: Reservation) {
        synchronized(lock) { open.remove(reservation.id) }
    }

    internal fun requireOwnedPath(file: File) {
        val open = synchronized(lock) { open.values.toList() }
        val absolute = file.absoluteFile
        val owner = open.any { reservation -> reservation.ownedPaths.any { path -> absolute == path || isAncestor(path, absolute) } }
        if (!owner || !isInside(file)) throw IOException("write_outside_reservation:${file.name}")
    }

    private fun chargedLocked(): Long {
        val excluded = open.values.flatMap { it.ownedPaths }
        val scanned = FileSafety.sizeOf(root, excluded, blockBytes)
        rootScans++
        return scanned + open.values.sumOf { it.reservedBytes } + externalBytes()
    }

    /**
     * Frees space in priority order: exports (copies) → recovered incomplete bundles → committed
     * incidents by ascending priority then age. Never touches paths held by open reservations or
     * [protect], and never deletes outside [OwnedNames].
     */
    private fun evictLocked(needed: Long, protect: List<File>) {
        val held = open.values.flatMap { it.ownedPaths } + protect.map { it.absoluteFile }
        val candidates = ArrayList<Pair<Int, File>>()
        exports.listFiles()?.filter { OwnedNames.export.matches(it.name) }?.forEach { candidates += 0 to it }
        incidents.listFiles()?.filter { OwnedNames.incomplete.matches(it.name) }?.forEach { candidates += 1 to it }
        incidents.listFiles()?.filter { OwnedNames.incident.matches(it.name) }?.forEach { candidates += (10 + IncidentPriority.read(it)) to it }
        val ordered = candidates
            .filter { (_, file) -> !leasedLocked(file) }
            .filter { (_, file) -> held.none { it == file.absoluteFile || isAncestor(it, file.absoluteFile) || isAncestor(file.absoluteFile, it) } }
            .sortedWith(compareBy<Pair<Int, File>> { it.first }.thenBy { it.second.lastModified() }.thenBy { it.second.name })
        for ((_, file) in ordered) {
            if (check(needed) == null) return
            FileSafety.deleteOwned(file)
        }
    }

    /** Deletes committed incidents beyond [maxCount] (lowest priority/oldest first). */
    fun enforceCount(maxCount: Int) {
        synchronized(lock) {
            val committed = incidents.listFiles()?.filter { OwnedNames.incident.matches(it.name) && !leasedLocked(it) }.orEmpty()
            if (committed.size <= maxCount) return
            committed.sortedWith(compareBy<File> { IncidentPriority.read(it) }.thenBy { it.lastModified() }.thenBy { it.name })
                .take(committed.size - maxCount)
                .forEach { FileSafety.deleteOwned(it) }
        }
    }

    /**
     * Startup recovery, rename-only: an in-progress bundle left by a crash/power loss is renamed to
     * `<name>.incomplete` (kept, still charged by the scan); nothing is written into it, so no link
     * can be followed and no byte is added even at full quota or at the free-space floor. A leftover
     * that is itself a symbolic link is unlinked (its target untouched). Half-written exports are
     * removed. The returned notes are for the fixed-size emergency log.
     */
    fun recoverAfterRestart(): List<String> = synchronized(lock) {
        val notes = ArrayList<String>()
        incidents.listFiles()?.filter { OwnedNames.temporary.matches(it.name) }?.forEach { leftover ->
            if (FileSafety.isSymlink(leftover)) {
                leftover.delete()
                notes += "unlinked_symlink:${leftover.name}"
                return@forEach
            }
            val target = File(incidents, leftover.name.removePrefix(".tmp-") + ".incomplete")
            notes += if (!target.exists() && leftover.renameTo(target)) "recovered:${target.name}" else "unrenamable_kept:${leftover.name}"
        }
        exports.listFiles()?.filter { OwnedNames.exportTemporary.matches(it.name) }?.forEach {
            FileSafety.deleteOwned(it)
            notes += "removed_partial_export:${it.name}"
        }
        notes
    }

    /**
     * Read lease on a committed/recovered incident: while held, eviction and count enforcement skip
     * it. The directory stays in the usage scan (it is not an owned path), so it is still charged.
     */
    inner class ReadLease internal constructor(val directory: File) {
        @Volatile var released = false; private set
        fun release() {
            synchronized(lock) {
                if (released) return
                released = true
                val count = (leases[directory] ?: 1) - 1
                if (count <= 0) leases.remove(directory) else leases[directory] = count
            }
        }
    }

    /** Leases [directory] (an `incident-*` or `*.incomplete` entry directly in incidents/). */
    fun leaseForRead(directory: File): ReadLease? = synchronized(lock) {
        val absolute = directory.absoluteFile
        if (absolute.parentFile != incidents.absoluteFile) return null
        if (!(OwnedNames.incident.matches(absolute.name) || OwnedNames.incomplete.matches(absolute.name))) return null
        if (FileSafety.isSymlink(absolute) || !absolute.isDirectory) return null
        leases[absolute] = (leases[absolute] ?: 0) + 1
        ReadLease(absolute)
    }

    private fun leasedLocked(file: File): Boolean = leases.containsKey(file.absoluteFile)

    fun isInside(file: File): Boolean = FileSafety.isInside(root, file)

    private fun isAncestor(ancestor: File, file: File): Boolean {
        var current: File? = file.parentFile
        while (current != null) {
            if (current == ancestor) return true
            current = current.parentFile
        }
        return false
    }
}

/** Exact names this module may create and therefore delete. Anything else is never removed. */
object OwnedNames {
    val incident = Regex("^incident-[0-9]{13}-[0-9]{1,6}$")
    val temporary = Regex("^\\.tmp-incident-[0-9]{13}-[0-9]{1,6}$")
    val incomplete = Regex("^incident-[0-9]{13}-[0-9]{1,6}\\.incomplete$")
    val export = Regex("^incident-[0-9]{13}-[0-9]{1,6}(\\.incomplete)?\\.zip$")
    val exportTemporary = Regex("^incident-[0-9]{13}-[0-9]{1,6}(\\.incomplete)?\\.zip\\.tmp$")
    val segment = Regex("^segment-[AB]\\.bin$")
    val capture = Regex("^capture-[0-9a-f]{32}$")
    val captureClaim = Regex("^capture-[0-9a-f]{32}\\.claim$")
    val helperOutput = Regex("^out-[0-9a-f]{32}$")
    val helperClaim = Regex("^out-[0-9a-f]{32}\\.claim$")
}

/** Retention priority stored in each committed incident (`PRIORITY` file); missing → lowest. */
object IncidentPriority {
    const val RECOVERED_EARLY = 1
    const val RECONNECT_FAILURE = 2
    const val DISCONNECT = 3

    fun read(directory: File): Int = runCatching {
        File(directory, "PRIORITY").takeIf { it.isFile && !FileSafety.isSymlink(it) }?.readText()?.trim()?.toInt()
    }.getOrNull() ?: 0
}

/** Symlink-safe size/delete/containment helpers (java.io.File only, API 18 compatible). */
object FileSafety {
    /** True if [file] is itself a symbolic link (its parent is resolved first). */
    fun isSymlink(file: File): Boolean = try {
        val parent = file.absoluteFile.parentFile?.canonicalFile ?: return false
        File(parent, file.name).canonicalFile != File(parent, file.name).absoluteFile
    } catch (_: IOException) {
        true
    }

    fun isInside(root: File, file: File): Boolean = try {
        val canonicalRoot = root.canonicalFile
        var current: File? = file.absoluteFile
        // Resolve the deepest existing ancestor so not-yet-created files are checked too.
        while (current != null && !current.exists()) current = current.parentFile
        val resolved = current?.canonicalFile ?: return false
        var walk: File? = resolved
        var inside = false
        while (walk != null) {
            if (walk == canonicalRoot) { inside = true; break }
            walk = walk.parentFile
        }
        inside && file.absolutePath.startsWith(root.absolutePath)
    } catch (_: IOException) {
        false
    }

    /**
     * Physical charge of [file]: each regular file is rounded up to whole blocks (at least one, even
     * when empty), each directory and each symlink costs one block; links are never followed.
     */
    fun sizeOf(file: File, excluded: List<File> = emptyList(), blockBytes: Long = FreeSpace.DEFAULT_BLOCK_BYTES): Long {
        val link = isSymlink(file)
        if (!file.exists() && !link) return 0
        if (excluded.any { it == file.absoluteFile }) return 0
        if (link) return blockBytes
        if (file.isFile) return maxOf(1L, (file.length() + blockBytes - 1) / blockBytes) * blockBytes
        return blockBytes + (file.listFiles()?.sumOf { sizeOf(it, excluded, blockBytes) } ?: 0)
    }

    /** Recursive delete that unlinks symlinks instead of following them. */
    fun deleteOwned(file: File): Boolean {
        if (isSymlink(file)) return file.delete()
        if (file.isDirectory) file.listFiles()?.forEach { deleteOwned(it) }
        return file.delete() || !file.exists()
    }
}
