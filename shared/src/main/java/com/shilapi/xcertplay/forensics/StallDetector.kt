package com.shilapi.xcertplay.forensics

/** Why an incident was (or would be) opened. Names are persisted in incident metadata. */
enum class TriggerKind {
    /** Active session, thread waiting in read with no partial data, no completed request recently. */
    CONTROL_PROGRESS_STALL,
    /** Incomplete request bytes (encrypted frame tail or RTSP body) waiting too long. */
    PARTIAL_FRAME_WAIT,
    /** Thread inside a request handler too long. */
    HANDLER_STALL,
    /** Thread writing/flushing a response too long. */
    WRITE_STALL,
    /** Thread decrypting/parsing already-read bytes too long. */
    PROCESSING_STALL,
    /** Event-channel command write blocked too long. */
    EVENT_WRITE_STALL,
    /** A control connection was accepted but made no progress before the session became active. */
    RECONNECT_SETUP_STALL,
    /** Wi-Fi join was requested but no control connection was accepted in time. */
    RECONNECT_NO_ACCEPT,
    /** Media receive window maxima above threshold (raised by the runtime from stats windows). */
    MEDIA_GAP,
    /** TCP sampler anomaly (retransmits/queues/zero window), raised by the runtime sampler. */
    TCP_ANOMALY,
    /** Session ended (EOF/RST/local close) — fallback trigger. */
    SESSION_END,
}

data class ForensicTrigger(
    val kind: TriggerKind,
    val atNs: Long,
    /** Control session serial or -1 for connection-level/media triggers. */
    val session: Int,
    val detail: String,
)

/** Detection thresholds (initial values; tunable after on-car measurement). */
data class DetectorThresholds(
    val progressStallNs: Long = 4_000_000_000L,
    val partialFrameNs: Long = 1_500_000_000L,
    val handlerNs: Long = 1_000_000_000L,
    val writeNs: Long = 1_000_000_000L,
    val processNs: Long = 1_000_000_000L,
    val eventWriteNs: Long = 1_000_000_000L,
    val setupStallNs: Long = 5_000_000_000L,
    val noAcceptNs: Long = 8_000_000_000L,
)

/**
 * Pure, edge-triggered evaluation of published probe state. Not thread-safe: owned by the single
 * watchdog thread. A (session, kind) pair fires once per episode and may fire again only after the
 * condition has cleared, so a long stall produces one trigger, not one per tick.
 */
class StallDetector(private val thresholds: DetectorThresholds = DetectorThresholds()) {
    private val firing = HashSet<Pair<Int, TriggerKind>>()

    fun evaluate(states: List<ProbeState>, nowNs: Long, connection: ConnectionView = ConnectionView.NONE): List<ForensicTrigger> {
        val current = HashMap<Pair<Int, TriggerKind>, String>()
        for (state in states) {
            if (state.closedNs != 0L) continue
            conditions(state, nowNs).forEach { (kind, detail) -> current[state.serial to kind] = detail }
        }
        connectionCondition(states, nowNs, connection)?.let { current[-1 to TriggerKind.RECONNECT_NO_ACCEPT] = it }

        val fired = ArrayList<ForensicTrigger>()
        for ((key, detail) in current) {
            if (firing.add(key)) fired.add(ForensicTrigger(key.second, nowNs, key.first, detail))
        }
        firing.retainAll(current.keys)
        return fired
    }

    private fun conditions(state: ProbeState, now: Long): List<Pair<TriggerKind, String>> {
        val result = ArrayList<Pair<TriggerKind, String>>(2)
        val phaseAge = if (state.phaseSinceNs == 0L) 0L else now - state.phaseSinceNs
        when (state.phase) {
            ControlPhase.HANDLER -> if (phaseAge > thresholds.handlerNs) result.add(TriggerKind.HANDLER_STALL to state.describe(now))
            ControlPhase.WRITE, ControlPhase.FLUSH ->
                if (phaseAge > thresholds.writeNs) result.add(TriggerKind.WRITE_STALL to state.describe(now))
            ControlPhase.PROCESS -> if (phaseAge > thresholds.processNs) result.add(TriggerKind.PROCESSING_STALL to state.describe(now))
        }
        if (state.partialBytes > 0 && state.partialSinceNs != 0L && now - state.partialSinceNs > thresholds.partialFrameNs) {
            result.add(TriggerKind.PARTIAL_FRAME_WAIT to state.describe(now))
        }
        val lastProgress = maxOf(state.lastHandlerExitNs, state.activeSinceNs, state.openedNs)
        if (state.active && state.phase == ControlPhase.READ && state.partialBytes == 0L &&
            now - lastProgress > thresholds.progressStallNs
        ) {
            result.add(TriggerKind.CONTROL_PROGRESS_STALL to state.describe(now))
        }
        if (!state.active && state.openedNs != 0L && now - maxOf(state.lastHandlerExitNs, state.openedNs) > thresholds.setupStallNs) {
            result.add(TriggerKind.RECONNECT_SETUP_STALL to state.describe(now))
        }
        if (state.eventWriteSinceNs != 0L && now - state.eventWriteSinceNs > thresholds.eventWriteNs) {
            result.add(TriggerKind.EVENT_WRITE_STALL to state.describe(now))
        }
        return result
    }

    private fun connectionCondition(states: List<ProbeState>, now: Long, connection: ConnectionView): String? {
        val waitingSince = connection.waitingForJoinSinceNs
        if (waitingSince == 0L || now - waitingSince <= thresholds.noAcceptNs) return null
        val acceptedAfter = states.any { it.openedNs >= waitingSince } || connection.lastAcceptNs >= waitingSince
        if (acceptedAfter) return null
        return "waitingForWifiJoinMs=${(now - waitingSince) / 1_000_000L} noControlAccept=true"
    }
}

/** Connection-attempt facts the watchdog cannot read from probes. */
data class ConnectionView(val waitingForJoinSinceNs: Long, val lastAcceptNs: Long) {
    companion object {
        val NONE = ConnectionView(0L, 0L)
    }
}
