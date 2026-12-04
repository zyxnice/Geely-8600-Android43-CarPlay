package com.shilapi.xcertplay.forensics

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * One fact observed on a business thread, frozen at the moment it happened: monotonic and wall time are taken
 * by the PRODUCER, values (close reason, serial, ...) are copied then. Replaying it later never re-stamps it.
 */
sealed class Fact(val atNs: Long, val wallMs: Long, val sequence: Long) {
    class ControlOpened(atNs: Long, wallMs: Long, sequence: Long, val serial: Int) : Fact(atNs, wallMs, sequence)
    class ControlClosed(atNs: Long, wallMs: Long, sequence: Long, val serial: Int, val reason: String) : Fact(atNs, wallMs, sequence)
    class MediaWindow(atNs: Long, wallMs: Long, sequence: Long, val label: String, val readMaxMs: Long, val interArrivalMaxMs: Long,
                      val ended: Boolean) : Fact(atNs, wallMs, sequence)
    class Connection(atNs: Long, wallMs: Long, sequence: Long, val message: String) : Fact(atNs, wallMs, sequence)
    class MediaRoute(atNs: Long, wallMs: Long, sequence: Long, val message: String) : Fact(atNs, wallMs, sequence)
    class SessionEnded(atNs: Long, wallMs: Long, sequence: Long, val serial: Int, val source: String?, val reason: String?) : Fact(atNs, wallMs, sequence)
    class Trigger(atNs: Long, wallMs: Long, sequence: Long, val trigger: ForensicTrigger) : Fact(atNs, wallMs, sequence)
}

/**
 * The memory-only front of one runtime generation: the sink the hub calls on business threads. Every call only
 * builds an immutable [Fact] and offers it to a lock-free bounded queue (full: counted drop) - it never takes a
 * lock shared with the consumer and never calls into the recorder, so a stalled diagnostic consumer cannot stall
 * CarPlay. The generation's worker is the single consumer ([drainTo]), before and after the recorder exists.
 */
class ForensicsFront(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val monotonic: () -> Long = System::nanoTime,
    private val wall: () -> Long = System::currentTimeMillis,
) : ForensicsSink {
    private val queue = ConcurrentLinkedQueue<Fact>()
    private val size = AtomicInteger()
    private val sequence = AtomicLong()
    private val droppedCount = AtomicLong()
    private val drainedCount = AtomicLong()
    /** Written only by the single consumer ([drainTo]); volatile for readers. No java.util.function (API 18). */
    @Volatile private var maxDelayNs = 0L
    @Volatile var discarded = false; private set
    /** Wakes the consumer (LockSupport.unpark: never blocks). */
    @Volatile var wakeup: (() -> Unit)? = null

    val dropped: Long get() = droppedCount.get()
    val drained: Long get() = drainedCount.get()
    val pending: Int get() = size.get()
    /** Longest delay between a fact happening and the consumer handing it on. */
    val maxReplayDelayMs: Long get() = maxDelayNs / 1_000_000

    private fun offer(build: (Long, Long, Long) -> Fact) {
        if (discarded || size.incrementAndGet() > capacity) {
            size.decrementAndGet()
            droppedCount.incrementAndGet()
            return
        }
        queue.offer(build(monotonic(), wall(), sequence.incrementAndGet()))
        runCatching { wakeup?.invoke() }
    }

    override fun onControlOpened(probe: ControlSessionProbe) = offer { at, wall, seq -> Fact.ControlOpened(at, wall, seq, probe.serial) }
    override fun onControlClosed(probe: ControlSessionProbe) =
        offer { at, wall, seq -> Fact.ControlClosed(at, wall, seq, probe.serial, CloseReason.name(probe.closeReason)) }
    override fun onMediaWindow(label: String, readMaxMs: Long, interArrivalMaxMs: Long, ended: Boolean) =
        offer { at, wall, seq -> Fact.MediaWindow(at, wall, seq, label, readMaxMs, interArrivalMaxMs, ended) }
    override fun onConnectionEvent(message: String) = offer { at, wall, seq -> Fact.Connection(at, wall, seq, message.take(400)) }
    override fun onMediaRouteEvent(message: String) = offer { at, wall, seq -> Fact.MediaRoute(at, wall, seq, message.take(400)) }
    override fun onSessionEnded(probe: ControlSessionProbe?, source: String?, reason: String?) =
        offer { at, wall, seq -> Fact.SessionEnded(at, wall, seq, probe?.serial ?: -1, source, reason) }
    override fun onTrigger(trigger: ForensicTrigger) = offer { at, wall, seq -> Fact.Trigger(at, wall, seq, trigger) }

    /** Single consumer: hands up to [max] facts, in order, to [consumer]. Returns how many. */
    fun drainTo(consumer: (Fact) -> Unit, max: Int = Int.MAX_VALUE): Int {
        var count = 0
        while (count < max) {
            val fact = queue.poll() ?: break
            size.decrementAndGet()
            val delay = monotonic() - fact.atNs
            if (delay > maxDelayNs) maxDelayNs = delay
            runCatching { consumer(fact) }
            drainedCount.incrementAndGet()
            count++
        }
        return count
    }

    /** The generation ends before a consumer took them: drop and count everything still queued. */
    fun discard(): Long {
        discarded = true
        while (queue.poll() != null) { size.decrementAndGet(); droppedCount.incrementAndGet() }
        return droppedCount.get()
    }

    companion object {
        const val DEFAULT_CAPACITY = 4096
    }
}
