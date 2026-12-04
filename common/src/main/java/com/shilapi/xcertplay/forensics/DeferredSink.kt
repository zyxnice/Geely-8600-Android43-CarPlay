package com.shilapi.xcertplay.forensics

import java.util.ArrayDeque

/**
 * The sink a runtime generation installs SYNCHRONOUSLY at launch (memory only: no disk, no Binder), so a
 * control session accepted while the store/backends are still being prepared already gets its probe and
 * its stage events in the ring. Sink calls made before [attach] are buffered (at most [capacity], then
 * counted as dropped) and replayed in order to the recorder; afterwards calls are forwarded directly.
 * If the generation exits before attaching, [discard] drops the buffer and reports how much.
 * Business threads only take a short lock to append a small object; nothing blocks on I/O.
 */
class DeferredSink(private val capacity: Int = DEFAULT_CAPACITY) : ForensicsSink {
    private val lock = Any()
    private val pending = ArrayDeque<(ForensicsSink) -> Unit>()
    @Volatile private var target: ForensicsSink? = null
    @Volatile private var discarded = false
    @Volatile var dropped = 0L; private set
    @Volatile var replayed = 0L; private set

    private fun deliver(call: (ForensicsSink) -> Unit) {
        target?.let { return call(it) }
        synchronized(lock) {
            target?.let { return call(it) }
            if (discarded) { dropped++; return }
            if (pending.size >= capacity) { dropped++; return }
            pending.addLast(call)
        }
    }

    /** Replays the buffer into [sink] (in order) and forwards everything after it. Worker thread. */
    fun attach(sink: ForensicsSink) {
        synchronized(lock) {
            while (pending.isNotEmpty()) {
                runCatching { pending.removeFirst()(sink) }
                replayed++
            }
            target = sink
        }
    }

    /** Generation ended before attaching: drop (and count) what was buffered. */
    fun discard(): Long = synchronized(lock) {
        discarded = true
        dropped += pending.size
        pending.clear()
        dropped
    }

    override fun onControlOpened(probe: ControlSessionProbe) = deliver { it.onControlOpened(probe) }
    override fun onControlClosed(probe: ControlSessionProbe) = deliver { it.onControlClosed(probe) }
    override fun onMediaWindow(label: String, readMaxMs: Long, interArrivalMaxMs: Long, ended: Boolean) =
        deliver { it.onMediaWindow(label, readMaxMs, interArrivalMaxMs, ended) }
    override fun onConnectionEvent(message: String) = deliver { it.onConnectionEvent(message) }
    override fun onMediaRouteEvent(message: String) = deliver { it.onMediaRouteEvent(message) }
    override fun onSessionEnded(probe: ControlSessionProbe?, source: String?, reason: String?) =
        deliver { it.onSessionEnded(probe, source, reason) }
    override fun onTrigger(trigger: ForensicTrigger) = deliver { it.onTrigger(trigger) }

    companion object {
        const val DEFAULT_CAPACITY = 1024
    }
}
