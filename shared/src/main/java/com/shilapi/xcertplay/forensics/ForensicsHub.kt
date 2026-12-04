package com.shilapi.xcertplay.forensics

import android.util.Log
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Receiver of forensic signals. Every method is called on a business thread (control, media,
 * controller) and therefore MUST return quickly without blocking or doing I/O; implementations
 * hand work to their own bounded queue. [ForensicsHub] isolates business code from any exception.
 */
interface ForensicsSink {
    fun onControlOpened(probe: ControlSessionProbe) {}
    fun onControlClosed(probe: ControlSessionProbe) {}
    /** A media receive window finished; values are the window maxima (ms). */
    fun onMediaWindow(label: String, readMaxMs: Long, interArrivalMaxMs: Long, ended: Boolean) {}
    /** Connection attempt diagnostics (controller stage text, already redacted by its producer). */
    fun onConnectionEvent(message: String) {}
    /** Existing Bluetooth media lease actions (release/restore), recorded only. */
    fun onMediaRouteEvent(message: String) {}
    /** AirPlay session termination with the existing evidence classification names. */
    fun onSessionEnded(probe: ControlSessionProbe?, source: String?, reason: String?) {}
    /** Watchdog trigger (see [StallDetector]). */
    fun onTrigger(trigger: ForensicTrigger) {}
}

/**
 * Process-wide seam between the AirPlay transport and the forensics runtime (common module).
 *
 * When nothing is installed (USB-only builds without the runtime, quiet builds, host tests that do
 * not opt in) every entry point is a volatile read and an immediate return, and [openControl]
 * returns null so call sites use `probe?.x()`. This is an explicit "not installed" state, recorded
 * by the runtime's capability report, not a placeholder that pretends to collect.
 */
object ForensicsHub {
    private const val TAG = "DiPlayForensics"

    /**
     * One runtime generation. It owns its ring, its registry of open probes and its sink. A probe
     * keeps the installation that created it, so a session opened under A reports its close/end to A
     * even after B is installed; it is never re-routed to B (A's runtime ignores signals after stop).
     */
    class Installation internal constructor(
        val ring: StageRing,
        val clock: () -> Long,
        val sink: ForensicsSink,
    ) {
        internal val probes = CopyOnWriteArrayList<ControlSessionProbe>()

        /** Open control connections created under this installation (readers only). */
        fun openProbes(): List<ControlSessionProbe> = probes.toList()
    }

    private val installation = AtomicReference<Installation?>(null)
    private val serials = AtomicInteger()

    @JvmStatic
    fun install(sink: ForensicsSink, ring: StageRing = StageRing(), clock: () -> Long = System::nanoTime): Installation {
        val created = Installation(ring, clock, sink)
        installation.set(created)
        return created
    }

    /**
     * Removes [expected] only if it is still current (atomic compare-and-set). A stale owner's
     * uninstall therefore cannot clear a newer installation; it only empties its own registry.
     */
    @JvmStatic
    fun uninstall(expected: Installation) {
        installation.compareAndSet(expected, null)
        expected.probes.clear()
    }

    @JvmStatic
    fun current(): Installation? = installation.get()

    /** Open control connections of the current installation (readers only). */
    @JvmStatic
    fun openProbes(): List<ControlSessionProbe> = installation.get()?.openProbes().orEmpty()

    /** Called once per control connection, on its control thread, before the read loop. */
    @JvmStatic
    fun openControl(socket: Socket?): ControlSessionProbe? {
        val active = installation.get() ?: return null
        return try {
            val probe = ControlSessionProbe(serials.incrementAndGet(), active.ring, active.clock, socket, active)
            probe.bindControlThread(Thread.currentThread())
            probe.identity = SocketIdentity.of(socket)
            probe.opened(socket?.localPort ?: -1, socket?.port ?: -1, ThreadIds.currentNativeTid())
            active.probes.add(probe)
            active.sink.onControlOpened(probe)
            probe
        } catch (error: Throwable) {
            Log.w(TAG, "forensic control probe unavailable: ${error.javaClass.simpleName}")
            null
        }
    }

    @JvmStatic
    fun closeControl(probe: ControlSessionProbe?, reason: Int, errorCode: Int = ErrorCode.NONE) {
        if (probe == null) return
        guard {
            probe.closed(reason, errorCode)
            val owner = probe.owner ?: return@guard
            owner.probes.remove(probe)
            owner.sink.onControlClosed(probe)
        }
    }

    @JvmStatic
    fun mediaWindow(label: String, readMaxMs: Long, interArrivalMaxMs: Long, ended: Boolean) {
        val active = installation.get() ?: return
        guard { active.sink.onMediaWindow(label, readMaxMs, interArrivalMaxMs, ended) }
    }

    /**
     * The AirPlay control listener port (preferred 7000; the controller publishes the fallback it bound).
     * The capture keeps only TCP with this car-side port.
     */
    @Volatile var controlListenerPort: Int = 7000

    @JvmStatic
    fun connectionEvent(message: String) {
        val active = installation.get() ?: return
        guard { active.sink.onConnectionEvent(message) }
    }

    @JvmStatic
    fun mediaRouteEvent(message: String) {
        val active = installation.get() ?: return
        guard { active.sink.onMediaRouteEvent(message) }
    }

    /** Routed to the probe's own installation when known; otherwise to the current one. */
    @JvmStatic
    fun sessionEnded(probe: ControlSessionProbe?, source: String?, reason: String?) {
        val target = if (probe != null) probe.owner ?: return else installation.get() ?: return
        guard { target.sink.onSessionEnded(probe, source, reason) }
    }

    private inline fun guard(block: () -> Unit) {
        try {
            block()
        } catch (error: Throwable) {
            // Forensics must never break the transport; the sink records its own drop counters.
            Log.w(TAG, "forensic signal dropped: ${error.javaClass.simpleName}")
        }
    }
}

/** Native thread id of the caller; -1 means MISSING (host JVM or unavailable API). */
object ThreadIds {
    @JvmStatic
    fun currentNativeTid(): Int = try {
        android.os.Process.myTid()
    } catch (_: Throwable) {
        -1
    }
}
