package com.shilapi.xcertplay.forensics

/**
 * Periodic read-only TCP evidence for open control connections: matching /proc/net/tcp rows,
 * snmp/netstat counter deltas, same-process TCP_INFO and the control thread's kernel state.
 *
 * Runs only on the forensics worker. Anomaly triggers (T4) require the condition in
 * [consecutive] successive samples; a single queue value is never treated as a conclusion, and an
 * empty rx queue is not taken as "nothing arrived" (out-of-order data and user-space buffering are
 * invisible there). Triggers only open an incident; interpretation happens offline.
 */
class ControlTcpSampler(
    private val reader: ProcNetReader = ProcNetReader(),
    private val tcpInfo: TcpInfoProbe = TcpInfoProbe(),
    private val appUid: Int = currentUid(),
    private val consecutive: Int = 3,
    private val rttAnomalyUs: Long = 1_000_000L,
) {
    private val streaks = HashMap<Pair<Int, String>, Int>()
    private val fired = HashSet<Pair<Int, String>>()
    private val lastReadSeen = HashMap<Int, Long>()
    private var previousCounters: Map<String, Long>? = null

    data class Sample(
        val timeNs: Long,
        val tcpRows: List<String>,
        val tcpStatus: String,
        val tcpInfoRows: List<String>,
        val tcpInfoStatus: List<String>,
        val counterDeltas: Map<String, Long>,
        val counterStatus: String,
        val threadStates: List<String>,
        val triggers: List<ForensicTrigger>,
    )

    fun sample(probes: List<ControlSessionProbe>, nowNs: Long): Sample {
        val rowsEvidence = reader.tcpRows()
        val rows = rowsEvidence.value.orEmpty()
        val tcpRows = ArrayList<String>()
        val infoRows = ArrayList<String>()
        val infoStatus = ArrayList<String>()
        val threadStates = ArrayList<String>()
        val triggers = ArrayList<ForensicTrigger>()

        for (probe in probes) {
            val state = probe.state()
            val match = attribute(probe.identity, rows, rowsEvidence.ok)
            val row = match.value
            if (row != null) tcpRows += "session=${state.serial}," + row.csv(nowNs)
            else tcpRows += "session=${state.serial},${match.status}:${match.detail}"
            val info = tcpInfo.read(probe.socket(), probe.identity)
            if (info.ok) infoRows += "session=${state.serial}," + info.value!!.csv(nowNs)
            infoStatus += "session=${state.serial} tcp_info=${info.status}${if (info.detail.isEmpty()) "" else ":" + info.detail}"
            val stat = reader.threadStat(state.nativeTid)
            val wchan = reader.threadWchan(state.nativeTid)
            threadStates += "session=${state.serial} tid=${state.nativeTid} stat=" +
                (stat.value?.let { "${it.state} utime=${it.utimeTicks ?: "MISSING"} stime=${it.stimeTicks ?: "MISSING"}" }
                    ?: "${stat.status}:${stat.detail}") +
                " wchan=" + (wchan.value ?: "${wchan.status}:${wchan.detail}")
            triggers += anomalies(state, row, info.value, nowNs)
        }
        val liveSerials = probes.map { it.serial }.toSet()
        streaks.keys.retainAll { it.first in liveSerials }
        fired.retainAll { it.first in liveSerials }
        lastReadSeen.keys.retainAll(liveSerials)

        val countersEvidence = reader.counters()
        val deltas = LinkedHashMap<String, Long>()
        countersEvidence.value?.let { current ->
            previousCounters?.let { previous ->
                for ((key, value) in current) {
                    val before = previous[key] ?: continue
                    if (value != before && key.startsWith("Tcp")) deltas[key] = value - before
                }
            }
            previousCounters = current
        }
        return Sample(
            timeNs = nowNs,
            tcpRows = tcpRows,
            tcpStatus = "${rowsEvidence.status}:${rowsEvidence.detail}",
            tcpInfoRows = infoRows,
            tcpInfoStatus = infoStatus,
            counterDeltas = deltas,
            counterStatus = "${countersEvidence.status}:${countersEvidence.detail}",
            threadStates = threadStates,
            triggers = triggers,
        )
    }

    /**
     * The row of THIS socket: same normalized local and remote address and ports (and app uid when
     * known). No candidate → MISSING; several → INVALID (ambiguous); unknown identity → MISSING.
     * Never "first row with the same ports".
     */
    internal fun attribute(identity: SocketIdentity?, rows: List<TcpRow>, tableRead: Boolean): Evidence<TcpRow> {
        if (!tableRead) return Evidence.fail(EvidenceStatus.MISSING, "tcp_table_unreadable")
        if (identity == null) return Evidence.fail(EvidenceStatus.MISSING, "socket_identity_unknown")
        val candidates = rows.filter {
            identity.matches(it.localAddress, it.localPort, it.remoteAddress, it.remotePort) && (appUid < 0 || it.uid == appUid)
        }
        return when (candidates.size) {
            0 -> Evidence.fail(EvidenceStatus.MISSING, "no_row_for=$identity")
            1 -> Evidence.ok(candidates.single())
            else -> Evidence.fail(EvidenceStatus.INVALID, "ambiguous_rows=${candidates.size} for=$identity")
        }
    }

    private fun anomalies(state: ProbeState, row: TcpRow?, info: TcpInfo?, now: Long): List<ForensicTrigger> {
        if (state.closedNs != 0L) return emptyList()
        val readAdvanced = lastReadSeen.put(state.serial, state.lastReadReturnNs).let { it == null || it != state.lastReadReturnNs }
        val conditions = linkedMapOf(
            "retransmitting" to ((row?.retransmits ?: 0L) > 0L || (info?.retransmits ?: 0) > 0),
            "tx_queue_stuck" to ((row?.txQueue ?: 0L) > 0L),
            "rx_queue_unread" to ((row?.rxQueue ?: 0L) > 0L && !readAdvanced),
            "rtt_high" to ((info?.rttUs ?: 0L) >= rttAnomalyUs),
        )
        val result = ArrayList<ForensicTrigger>()
        for ((name, present) in conditions) {
            val key = state.serial to name
            if (!present) {
                streaks.remove(key)
                fired.remove(key)
                continue
            }
            val streak = (streaks[key] ?: 0) + 1
            streaks[key] = streak
            if (streak >= consecutive && fired.add(key)) {
                result += ForensicTrigger(
                    TriggerKind.TCP_ANOMALY, now, state.serial,
                    "$name samples=$streak txQueue=${row?.txQueue ?: "MISSING"} rxQueue=${row?.rxQueue ?: "MISSING"} " +
                        "retransmits=${row?.retransmits ?: "MISSING"} rttUs=${info?.rttUs ?: "MISSING"}",
                )
            }
        }
        return result
    }

    companion object {
        fun currentUid(): Int = try {
            android.os.Process.myUid()
        } catch (_: Throwable) {
            -1
        }
    }
}
