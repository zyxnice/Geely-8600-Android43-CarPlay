package com.shilapi.xcertplay.forensics

import java.lang.ref.WeakReference
import java.net.Socket

/**
 * Live progress of one AirPlay control connection plus its stage events in the shared ring.
 *
 * Threading: every mutator except [eventWriteEnter]/[eventWriteExit] is called only by that
 * connection's control thread, so each field has a single writer. Fields are `@Volatile` so the
 * watchdog (a different thread) reads recent values without locks. The watchdog never writes here,
 * and nothing here blocks, allocates per call, or performs I/O.
 *
 * `partialSinceNs` is the start of the OLDEST incomplete unit: the undecrypted cipher-frame tail and
 * the unparsed RTSP-request tail are tracked separately. A unit's start resets only when that unit
 * completes (a frame decrypts / a request parses) or empties, so a request trickling in through
 * several frames keeps its first-arrival time ("half-frame waiting" cannot be hidden by trickle).
 */
class ControlSessionProbe internal constructor(
    val serial: Int,
    private val ring: StageRing,
    private val clock: () -> Long,
    socket: Socket?,
    /** Installation that created this probe; its close/end signals go only there. */
    internal val owner: ForensicsHub.Installation? = null,
) {
    private val socketReference = WeakReference(socket)
    @Volatile private var threadReference: WeakReference<Thread>? = null

    /** The control socket in this process, for same-process TCP_INFO only. */
    fun socket(): Socket? = socketReference.get()

    /** The control thread, for bounded off-thread stack snapshots only. */
    fun controlThread(): Thread? = threadReference?.get()

    internal fun bindControlThread(thread: Thread) {
        threadReference = WeakReference(thread)
    }

    @Volatile var localPort: Int = -1; private set
    @Volatile var remotePort: Int = -1; private set
    /** Native tid of the control thread; -1 when it could not be read (MISSING). */
    @Volatile var nativeTid: Int = -1; private set
    @Volatile var openedNs: Long = 0; private set
    /** Full 4-tuple captured at open (null = unknown, so /proc attribution reports MISSING). */
    @Volatile var identity: SocketIdentity? = null; internal set

    @Volatile var phase: Int = ControlPhase.NOT_STARTED; private set
    @Volatile var phaseSinceNs: Long = 0; private set

    @Volatile var lastReadReturnNs: Long = 0; private set
    @Volatile var totalReadBytes: Long = 0; private set
    @Volatile var partialBytes: Long = 0; private set
    @Volatile var partialSinceNs: Long = 0; private set
    // Per-unit pending state, written only by the control thread (published via partialBytes/Since).
    private var cipherPendingBytes = 0L
    private var cipherPartialSinceNs = 0L
    private var rtspPendingBytes = 0L
    private var rtspPartialSinceNs = 0L

    @Volatile var handlerCseq: Long = -1; private set
    @Volatile var handlerKind: Int = RequestKind.OTHER; private set
    @Volatile var lastHandlerExitNs: Long = 0; private set
    @Volatile var handlersCompleted: Long = 0; private set

    @Volatile var active: Boolean = false; private set
    @Volatile var activeSinceNs: Long = 0; private set
    @Volatile var closedNs: Long = 0; private set
    @Volatile var closeReason: Int = 0; private set

    /** Event-channel writer (any thread); 0 = not currently writing. */
    @Volatile var eventWriteSinceNs: Long = 0; private set

    /** Reads the session's published phone-clock mapping (volatile reads only, no locks). */
    @Volatile var phoneClockSource: (() -> PhoneClockSnapshot)? = null

    fun phoneClock(): PhoneClockSnapshot? = try {
        phoneClockSource?.invoke()
    } catch (_: Throwable) {
        null
    }

    fun opened(localPort: Int, remotePort: Int, nativeTid: Int) {
        val now = clock()
        this.localPort = localPort
        this.remotePort = remotePort
        this.nativeTid = nativeTid
        openedNs = now
        ring.record(now, serial, ControlStage.SESSION_OPEN, localPort.toLong(), remotePort.toLong(), nativeTid.toLong())
    }

    fun readEnter() {
        val now = clock()
        enterPhase(ControlPhase.READ, now)
        ring.record(now, serial, ControlStage.READ_ENTER)
    }

    fun readReturn(count: Int) {
        val now = clock()
        lastReadReturnNs = now
        if (count > 0) totalReadBytes += count
        enterPhase(ControlPhase.PROCESS, now)
        ring.record(now, serial, ControlStage.READ_RETURN, count.toLong(), totalReadBytes)
    }

    /** [pendingCipherBytes] are encrypted bytes still waiting for the rest of their frame. */
    fun decrypted(plainBytes: Int, pendingCipherBytes: Int) {
        val now = clock()
        ring.record(now, serial, ControlStage.DECRYPT, plainBytes.toLong(), pendingCipherBytes.toLong())
        // Cipher-frame unit: a decrypted frame (plainBytes > 0) ends the old frame tail, so any bytes
        // left belong to a newer frame that started arriving now. The RTSP-request age is untouched.
        cipherPendingBytes = pendingCipherBytes.toLong()
        cipherPartialSinceNs = when {
            pendingCipherBytes <= 0 -> 0L
            plainBytes > 0 || cipherPartialSinceNs == 0L -> now
            else -> cipherPartialSinceNs
        }
        publishPartial()
    }

    /** [pendingBytes] is the unparsed RTSP tail; [cipherPendingBytes] the still-encrypted tail. */
    fun parsed(messages: Int, pendingBytes: Int, cipherPendingBytes: Int) {
        val now = clock()
        ring.record(now, serial, ControlStage.PARSE, messages.toLong(), pendingBytes.toLong())
        // RTSP-request unit: the age resets only when a request completed (messages > 0) or the tail
        // is empty; more plaintext for the same unfinished request keeps the original start time.
        rtspPendingBytes = pendingBytes.toLong()
        rtspPartialSinceNs = when {
            pendingBytes <= 0 -> 0L
            messages > 0 || rtspPartialSinceNs == 0L -> now
            else -> rtspPartialSinceNs
        }
        this.cipherPendingBytes = cipherPendingBytes.toLong()
        if (cipherPendingBytes <= 0) cipherPartialSinceNs = 0L
        publishPartial()
    }

    fun handlerEnter(cseq: Long, kind: Int, bodyLength: Int) {
        val now = clock()
        handlerCseq = cseq
        handlerKind = kind
        enterPhase(ControlPhase.HANDLER, now)
        ring.record(now, serial, ControlStage.HANDLER_ENTER, cseq, kind.toLong(), bodyLength.toLong())
    }

    fun handlerExit(cseq: Long, status: Int, bodyLength: Int) {
        val now = clock()
        lastHandlerExitNs = now
        handlersCompleted++
        enterPhase(ControlPhase.PROCESS, now)
        ring.record(now, serial, ControlStage.HANDLER_EXIT, cseq, status.toLong(), bodyLength.toLong())
    }

    fun writeEnter(bytes: Int) {
        val now = clock()
        enterPhase(ControlPhase.WRITE, now)
        ring.record(now, serial, ControlStage.WRITE_ENTER, bytes.toLong())
    }

    fun writeExit(bytes: Int) {
        val now = clock()
        enterPhase(ControlPhase.PROCESS, now)
        ring.record(now, serial, ControlStage.WRITE_EXIT, bytes.toLong())
    }

    fun flushEnter() {
        val now = clock()
        enterPhase(ControlPhase.FLUSH, now)
        ring.record(now, serial, ControlStage.FLUSH_ENTER)
    }

    fun flushExit() {
        val now = clock()
        enterPhase(ControlPhase.PROCESS, now)
        ring.record(now, serial, ControlStage.FLUSH_EXIT)
    }

    fun writeError(error: Throwable?) {
        ring.record(clock(), serial, ControlStage.WRITE_ERROR, ErrorCode.classify(error).toLong(), phase.toLong())
    }

    fun loopError(error: Throwable?) {
        ring.record(clock(), serial, ControlStage.LOOP_ERROR, ErrorCode.classify(error).toLong(), phase.toLong())
    }

    fun activated() {
        val now = clock()
        if (!active) {
            active = true
            activeSinceNs = now
        }
        ring.record(now, serial, ControlStage.SESSION_ACTIVE)
    }

    /** [errorCode] keeps the raw exception class ([ErrorCode]) next to the close source. */
    fun closed(reason: Int, errorCode: Int = ErrorCode.NONE) {
        val now = clock()
        val previous = phase
        closeReason = reason
        closedNs = now
        enterPhase(ControlPhase.CLOSED, now)
        ring.record(now, serial, ControlStage.CLOSE, reason.toLong(), previous.toLong(), errorCode.toLong())
    }

    fun eventWriteEnter(bytes: Int) {
        val now = clock()
        eventWriteSinceNs = now
        ring.record(now, serial, ControlStage.EVENT_WRITE_ENTER, bytes.toLong())
    }

    fun eventWriteExit(error: Throwable?) {
        eventWriteSinceNs = 0
        ring.record(clock(), serial, ControlStage.EVENT_WRITE_EXIT, ErrorCode.classify(error).toLong())
    }

    /** Point-in-time copy for the detector and incident records; readers only. */
    fun state(): ProbeState = ProbeState(
        serial = serial,
        phase = phase,
        phaseSinceNs = phaseSinceNs,
        partialBytes = partialBytes,
        partialSinceNs = partialSinceNs,
        lastReadReturnNs = lastReadReturnNs,
        totalReadBytes = totalReadBytes,
        lastHandlerExitNs = lastHandlerExitNs,
        handlersCompleted = handlersCompleted,
        handlerCseq = handlerCseq,
        handlerKind = handlerKind,
        openedNs = openedNs,
        active = active,
        activeSinceNs = activeSinceNs,
        closedNs = closedNs,
        closeReason = closeReason,
        eventWriteSinceNs = eventWriteSinceNs,
        localPort = localPort,
        remotePort = remotePort,
        nativeTid = nativeTid,
    )

    private fun enterPhase(next: Int, now: Long) {
        if (phase != next) {
            // Publish the start time before the phase so a reader never pairs a new phase with an
            // older start time (which would overstate how long the new phase has lasted).
            phaseSinceNs = now
            phase = next
        }
    }

    /** Publishes the total pending bytes and the OLDEST active unit start (single writer). */
    private fun publishPartial() {
        val cipherSince = if (cipherPendingBytes > 0) cipherPartialSinceNs else 0L
        val rtspSince = if (rtspPendingBytes > 0) rtspPartialSinceNs else 0L
        partialSinceNs = when {
            cipherSince == 0L -> rtspSince
            rtspSince == 0L -> cipherSince
            else -> minOf(cipherSince, rtspSince)
        }
        partialBytes = cipherPendingBytes + rtspPendingBytes
    }
}

/**
 * Phone clock mapping for aligning car events with phone logs:
 * phone NTP time (ns since 1900-01-01) = System.nanoTime() + [offsetNs]. [synced]=false means the
 * NTP exchange has not converged and the value is only the local wall-clock estimate; [rttNs] is
 * -1 until a sample was accepted.
 */
data class PhoneClockSnapshot(val synced: Boolean, val offsetNs: Long, val rttNs: Long)

/** Immutable reader-side view of [ControlSessionProbe]. */
data class ProbeState(
    val serial: Int,
    val phase: Int,
    val phaseSinceNs: Long,
    val partialBytes: Long,
    val partialSinceNs: Long,
    val lastReadReturnNs: Long,
    val totalReadBytes: Long,
    val lastHandlerExitNs: Long,
    val handlersCompleted: Long,
    val handlerCseq: Long,
    val handlerKind: Int,
    val openedNs: Long,
    val active: Boolean,
    val activeSinceNs: Long,
    val closedNs: Long,
    val closeReason: Int,
    val eventWriteSinceNs: Long,
    val localPort: Int,
    val remotePort: Int,
    val nativeTid: Int,
) {
    fun describe(nowNs: Long): String =
        "session=$serial phase=${ControlPhase.name(phase)} phaseAgeMs=${ageMs(nowNs, phaseSinceNs)} " +
            "partialBytes=$partialBytes partialAgeMs=${ageMs(nowNs, partialSinceNs)} " +
            "lastReadAgeMs=${ageMs(nowNs, lastReadReturnNs)} lastHandlerExitAgeMs=${ageMs(nowNs, lastHandlerExitNs)} " +
            "handlers=$handlersCompleted handlerCseq=$handlerCseq handlerKind=${RequestKind.name(handlerKind)} " +
            "active=$active closed=${closedNs != 0L} localPort=$localPort remotePort=$remotePort " +
            "tid=${if (nativeTid < 0) "MISSING" else nativeTid.toString()}"

    private fun ageMs(now: Long, since: Long): String = if (since == 0L) "none" else ((now - since) / 1_000_000L).toString()
}
