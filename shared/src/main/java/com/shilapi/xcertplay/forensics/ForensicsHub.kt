package com.shilapi.xcertplay.forensics

import android.util.Log
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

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

    class Installation internal constructor(
        val ring: StageRing,
        val clock: () -> Long,
        val sink: ForensicsSink,
    )

    @Volatile private var installation: Installation? = null
    private val probes = CopyOnWriteArrayList<ControlSessionProbe>()
    private val serials = AtomicInteger()

    @JvmStatic
    fun install(sink: ForensicsSink, ring: StageRing = StageRing(), clock: () -> Long = System::nanoTime): Installation {
        val created = Installation(ring, clock, sink)
        installation = created
        return created
    }

    /** Removes [expected] only if it is still the current installation (stale owners are ignored). */
    @JvmStatic
    fun uninstall(expected: Installation) {
        if (installation === expected) {
            installation = null
            probes.clear()
        }
    }

    @JvmStatic
    fun current(): Installation? = installation

    /** Open control connections in this process (readers only). */
    @JvmStatic
    fun openProbes(): List<ControlSessionProbe> = probes.toList()

    /** Called once per control connection, on its control thread, before the read loop. */
    @JvmStatic
    fun openControl(socket: Socket?): ControlSessionProbe? {
        val active = installation ?: return null
        return try {
            val probe = ControlSessionProbe(serials.incrementAndGet(), active.ring, active.clock, socket)
            probe.bindControlThread(Thread.currentThread())
            probe.opened(socket?.localPort ?: -1, socket?.port ?: -1, ThreadIds.currentNativeTid())
            probes.add(probe)
            active.sink.onControlOpened(probe)
            probe
        } catch (error: Throwable) {
            Log.w(TAG, "forensic control probe unavailable: ${error.javaClass.simpleName}")
            null
        }
    }

    @JvmStatic
    fun closeControl(probe: ControlSessionProbe?, reason: Int) {
        if (probe == null) return
        guard {
            probe.closed(reason)
            probes.remove(probe)
            installation?.sink?.onControlClosed(probe)
        }
    }

    @JvmStatic
    fun mediaWindow(label: String, readMaxMs: Long, interArrivalMaxMs: Long, ended: Boolean) {
        val active = installation ?: return
        guard { active.sink.onMediaWindow(label, readMaxMs, interArrivalMaxMs, ended) }
    }

    @JvmStatic
    fun connectionEvent(message: String) {
        val active = installation ?: return
        guard { active.sink.onConnectionEvent(message) }
    }

    @JvmStatic
    fun mediaRouteEvent(message: String) {
        val active = installation ?: return
        guard { active.sink.onMediaRouteEvent(message) }
    }

    @JvmStatic
    fun sessionEnded(probe: ControlSessionProbe?, source: String?, reason: String?) {
        val active = installation ?: return
        guard { active.sink.onSessionEnded(probe, source, reason) }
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
