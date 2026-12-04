package com.shilapi.xcertplay.forensics

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray

/**
 * Fixed-size, lock-free, multi-writer ring of numeric stage events.
 *
 * Concurrency contract (slot ownership, no waiting):
 * - Writers (the AirPlay control thread, event-channel writers) claim a unique sequence with one
 *   atomic increment. The slot stamp is `seq + 1` when published, `-(seq + 1)` while writer `seq`
 *   owns it, and 0 when never used.
 * - A writer may fill the slot only after winning a CAS from a published/empty stamp OLDER than its
 *   own sequence to its busy marker. If the slot is busy (another writer is mid-write) or already
 *   holds a newer generation (this writer was lapped while paused), the writer does not touch the
 *   fields: the event is dropped and counted in [droppedByContention]. A lapped writer therefore can
 *   never overwrite a newer event, and two writers never fill the same slot concurrently.
 * - The owner stores the fields with ordered stores and publishes `seq + 1`. A reader accepts a slot
 *   only if the stamp it reads before and after copying equals the expected `seq + 1`; any writer
 *   must first change the stamp to its own busy marker before touching fields, and sequences are
 *   unique, so an unchanged stamp proves the copied fields belong to that one event.
 * - When writers lap the reader, the oldest events are lost by design; [snapshot] reports how many
 *   sequences were overwritten or dropped so a gap is visible instead of silently absent.
 *
 * Memory is preallocated once (capacity × 6 longs); recording never allocates or blocks.
 */
class StageRing(capacityPowerOfTwo: Int = DEFAULT_CAPACITY) {
    init {
        require(capacityPowerOfTwo >= 16 && Integer.bitCount(capacityPowerOfTwo) == 1) {
            "capacity must be a power of two >= 16"
        }
    }

    val capacity: Int = capacityPowerOfTwo
    private val mask = capacityPowerOfTwo - 1L
    private val slots = AtomicLongArray(capacityPowerOfTwo * FIELDS)
    private val next = AtomicLong(0)
    private val contention = AtomicLong(0)

    /**
     * Test-only interleaving hook (null in production; one plain field read per record). Called with
     * [HOOK_CLAIMED] after the sequence is claimed and [HOOK_OWNED] after the slot is owned and half
     * of the fields are stored, so tests can pause a writer at either point deterministically.
     */
    @JvmField internal var testHook: ((point: Int, sequence: Long) -> Unit)? = null

    /** Total events ever claimed (not all are still retained). */
    val written: Long get() = next.get()

    /** Events dropped because their slot was busy or already held a newer generation. */
    val droppedByContention: Long get() = contention.get()

    fun record(timeNs: Long, session: Int, stage: Int, a: Long = 0, b: Long = 0, c: Long = 0) {
        val sequence = next.getAndIncrement()
        val base = ((sequence and mask) * FIELDS).toInt()
        val hook = testHook
        hook?.invoke(HOOK_CLAIMED, sequence)
        val mine = sequence + 1
        // Bounded: each failed CAS means the stamp changed; re-evaluate once more, then give up.
        var attempts = 0
        while (true) {
            val stamp = slots.get(base)
            if (stamp < 0 || stamp >= mine || attempts >= 2) {
                contention.incrementAndGet()
                return
            }
            if (slots.compareAndSet(base, stamp, -mine)) break
            attempts++
        }
        slots.lazySet(base + 1, timeNs)
        slots.lazySet(base + 2, (session.toLong() shl 32) or (stage.toLong() and 0xffffffffL))
        hook?.invoke(HOOK_OWNED, sequence)
        slots.lazySet(base + 3, a)
        slots.lazySet(base + 4, b)
        slots.lazySet(base + 5, c)
        slots.lazySet(base, mine)
    }

    /**
     * Copies retained events with `timeNs >= sinceNs` in sequence order. Safe to call from any
     * thread concurrently with writers; never blocks them.
     */
    fun snapshot(sinceNs: Long = Long.MIN_VALUE): Snapshot {
        val end = next.get()
        val start = maxOf(0L, end - capacity)
        val events = ArrayList<StageEvent>()
        var torn = 0
        for (sequence in start until end) {
            val base = ((sequence and mask) * FIELDS).toInt()
            val before = slots.get(base)
            if (before != sequence + 1) {
                torn++
                continue
            }
            val time = slots.get(base + 1)
            val header = slots.get(base + 2)
            val a = slots.get(base + 3)
            val b = slots.get(base + 4)
            val c = slots.get(base + 5)
            if (slots.get(base) != before) {
                torn++
                continue
            }
            if (time < sinceNs) continue
            events.add(StageEvent(sequence, time, (header ushr 32).toInt(), header.toInt(), a, b, c))
        }
        // Coverage of [sinceNs, now]: complete only if nothing was ever overwritten, or the oldest
        // retained event is not newer than the window start. An unreadable oldest slot is not proof.
        val oldest = if (start < end) oldestTime(start) else null
        val covered = start == 0L || (oldest != null && oldest <= sinceNs)
        return Snapshot(
            events, droppedBeforeWindow = start, unreadableSlots = torn, writtenTotal = end,
            droppedByContention = contention.get(), oldestRetainedNs = oldest, windowCovered = covered,
        )
    }

    private fun oldestTime(sequence: Long): Long? {
        val base = ((sequence and mask) * FIELDS).toInt()
        val before = slots.get(base)
        if (before != sequence + 1) return null
        val time = slots.get(base + 1)
        return if (slots.get(base) == before) time else null
    }

    data class Snapshot(
        val events: List<StageEvent>,
        /** Sequences older than the ring capacity that were overwritten before this copy. */
        val droppedBeforeWindow: Long,
        /** Window sequences not readable: being written, dropped by contention, or newer generation. */
        val unreadableSlots: Int,
        val writtenTotal: Long,
        /** Cumulative events a writer dropped instead of touching a busy/newer slot. */
        val droppedByContention: Long,
        /** Time of the oldest event still in the ring (null if none or unreadable). */
        val oldestRetainedNs: Long? = null,
        /** True only if no event of the requested window was overwritten (otherwise: a gap). */
        val windowCovered: Boolean = true,
    )

    companion object {
        const val DEFAULT_CAPACITY = 16384
        internal const val HOOK_CLAIMED = 1
        internal const val HOOK_OWNED = 2
        private const val FIELDS = 6
    }
}

data class StageEvent(
    val sequence: Long,
    val timeNs: Long,
    val session: Int,
    val stage: Int,
    val a: Long,
    val b: Long,
    val c: Long,
) {
    fun csv(): String = "$sequence,$timeNs,$session,${ControlStage.name(stage)},$a,$b,$c"

    companion object {
        const val CSV_HEADER = "sequence,monotonic_ns,session,stage,a,b,c"
    }
}
