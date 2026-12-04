package com.shilapi.xcertplay.forensics

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray

/**
 * Fixed-size, lock-free, multi-writer ring of numeric stage events.
 *
 * Concurrency contract:
 * - Writers (the AirPlay control thread, event-channel writers) claim a unique sequence with one
 *   atomic increment and then fill their own slot. They never wait for readers or each other.
 * - Each slot carries a stamp. A writer first clears the stamp (volatile store), stores the fields
 *   with ordered stores, then publishes `stamp = sequence + 1` with an ordered store. A reader
 *   accepts a slot only if the stamp it reads before and after copying the fields equals the
 *   expected sequence + 1; otherwise the slot was overwritten mid-copy and is skipped and counted.
 * - When writers lap the reader, the oldest events are lost by design; [snapshot] reports how many
 *   requested sequences were missing so a gap is visible instead of silently absent.
 *
 * Memory is preallocated once (capacity × 6 longs); recording never allocates.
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

    /** Total events ever claimed (not all are still retained). */
    val written: Long get() = next.get()

    fun record(timeNs: Long, session: Int, stage: Int, a: Long = 0, b: Long = 0, c: Long = 0) {
        val sequence = next.getAndIncrement()
        val base = ((sequence and mask) * FIELDS).toInt()
        slots.set(base, 0L)
        slots.lazySet(base + 1, timeNs)
        slots.lazySet(base + 2, (session.toLong() shl 32) or (stage.toLong() and 0xffffffffL))
        slots.lazySet(base + 3, a)
        slots.lazySet(base + 4, b)
        slots.lazySet(base + 5, c)
        slots.lazySet(base, sequence + 1)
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
        return Snapshot(events, droppedBeforeWindow = start, unreadableSlots = torn, writtenTotal = end)
    }

    data class Snapshot(
        val events: List<StageEvent>,
        /** Sequences older than the ring capacity that were overwritten before this copy. */
        val droppedBeforeWindow: Long,
        /** Slots skipped because a writer was overwriting them during the copy. */
        val unreadableSlots: Int,
        val writtenTotal: Long,
    )

    companion object {
        const val DEFAULT_CAPACITY = 16384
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
