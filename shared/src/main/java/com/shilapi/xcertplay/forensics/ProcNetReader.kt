package com.shilapi.xcertplay.forensics

import java.io.File

/**
 * One row of /proc/net/tcp or /proc/net/tcp6, keeping only numeric socket state.
 *
 * Columns (Linux `tcp4_seq_show`): sl local rem st tx_queue:rx_queue tr:tm->when retrnsmt uid
 * timeout inode, then for full sockets: refcount pointer rto ato (quickack<<1|pingpong) cwnd ssthresh.
 * The trailing fields vary by kernel/socket state; absent ones are null (reported as MISSING),
 * never 0. `retransmits` is icsk_retransmits (consecutive unacknowledged RTO retransmissions).
 * Timer, rto and ato values are clock_t ticks (USER_HZ, usually 100/s) as printed by the kernel.
 */
data class TcpRow(
    val family: Int,
    val localPort: Int,
    val remotePort: Int,
    val state: Int,
    val txQueue: Long,
    val rxQueue: Long,
    val timerActive: Int,
    val timerTicks: Long,
    val retransmits: Long,
    val uid: Int,
    val timeoutProbes: Long,
    val inode: Long,
    val rtoTicks: Long?,
    val atoTicks: Long?,
    val quickAck: Long?,
    val cwnd: Long?,
    val ssthresh: Long?,
) {
    fun csv(timeNs: Long): String = listOf(
        timeNs, family, localPort, remotePort, stateName(state), txQueue, rxQueue, timerActive, timerTicks,
        retransmits, uid, timeoutProbes, inode, opt(rtoTicks), opt(atoTicks), opt(quickAck), opt(cwnd), opt(ssthresh),
    ).joinToString(",")

    private fun opt(value: Long?) = value?.toString() ?: "MISSING"

    companion object {
        const val CSV_HEADER = "monotonic_ns,family,local_port,remote_port,state,tx_queue,rx_queue,timer,timer_ticks," +
            "retransmits,uid,timeout_probes,inode,rto_ticks,ato_ticks,quickack,cwnd,ssthresh"

        fun stateName(state: Int): String = when (state) {
            1 -> "ESTABLISHED"; 2 -> "SYN_SENT"; 3 -> "SYN_RECV"; 4 -> "FIN_WAIT1"; 5 -> "FIN_WAIT2"
            6 -> "TIME_WAIT"; 7 -> "CLOSE"; 8 -> "CLOSE_WAIT"; 9 -> "LAST_ACK"; 10 -> "LISTEN"; 11 -> "CLOSING"
            else -> "STATE_$state"
        }
    }
}

object ProcNetParser {
    /** Parses a /proc/net/tcp{,6} table; malformed lines are skipped and counted. */
    fun parseTcp(text: String, family: Int): Pair<List<TcpRow>, Int> {
        val rows = ArrayList<TcpRow>()
        var malformed = 0
        for (line in text.lineSequence().drop(1)) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val row = parseTcpLine(trimmed, family)
            if (row == null) malformed++ else rows.add(row)
        }
        return rows to malformed
    }

    private fun parseTcpLine(line: String, family: Int): TcpRow? = try {
        val fields = line.split(Regex("\\s+"))
        // fields[0]="N:", [1]=local "ADDR:PORT", [2]=remote, [3]=st, [4]=tx:rx, [5]=tr:when, [6]=retrnsmt,
        // [7]=uid, [8]=timeout, [9]=inode, [10..]=optional.
        val localPort = fields[1].substringAfterLast(':').toInt(16)
        val remotePort = fields[2].substringAfterLast(':').toInt(16)
        val queues = fields[4].split(':')
        val timer = fields[5].split(':')
        fun optional(index: Int): Long? = fields.getOrNull(index)?.let { value ->
            if (index == 11) null else value.toLongOrNull() ?: value.toLongOrNull(16)
        }
        TcpRow(
            family = family,
            localPort = localPort,
            remotePort = remotePort,
            state = fields[3].toInt(16),
            txQueue = queues[0].toLong(16),
            rxQueue = queues[1].toLong(16),
            timerActive = timer[0].toInt(16),
            timerTicks = timer[1].toLong(16),
            retransmits = fields[6].toLong(16),
            uid = fields[7].toInt(),
            timeoutProbes = fields[8].toLong(),
            inode = fields[9].toLong(),
            // [10]=refcount, [11]=pointer (hex address, intentionally ignored), [12]=rto, [13]=ato,
            // [14]=quickack/pingpong, [15]=cwnd, [16]=ssthresh (-1 while in slow start).
            rtoTicks = optional(12),
            atoTicks = optional(13),
            quickAck = optional(14),
            cwnd = optional(15),
            ssthresh = optional(16),
        )
    } catch (_: RuntimeException) {
        null
    }

    /**
     * Parses /proc/net/snmp or /proc/net/netstat: pairs of "Prefix: names" / "Prefix: values" lines.
     * Returns "Prefix.Name" -> value.
     */
    fun parseCounters(text: String): Map<String, Long> {
        val result = LinkedHashMap<String, Long>()
        val lines = text.lineSequence().filter { it.isNotBlank() }.toList()
        var index = 0
        while (index + 1 < lines.size) {
            val names = lines[index].split(Regex("\\s+"))
            val values = lines[index + 1].split(Regex("\\s+"))
            if (names.firstOrNull() == values.firstOrNull() && names.size == values.size) {
                val prefix = names[0].removeSuffix(":")
                for (column in 1 until names.size) {
                    values[column].toLongOrNull()?.let { result["$prefix.${names[column]}"] = it }
                }
                index += 2
            } else {
                index++
            }
        }
        return result
    }

    /** State char and wchan-relevant fields from /proc/<pid>/task/<tid>/stat. */
    fun parseThreadStat(text: String): ThreadStat? {
        val close = text.lastIndexOf(')')
        if (close < 0 || close + 2 >= text.length) return null
        val rest = text.substring(close + 2).trim().split(' ')
        // rest[0]=state, rest[11]=utime, rest[12]=stime (fields 3, 14, 15 of stat(5)).
        return ThreadStat(
            state = rest[0].firstOrNull() ?: return null,
            utimeTicks = rest.getOrNull(11)?.toLongOrNull(),
            stimeTicks = rest.getOrNull(12)?.toLongOrNull(),
        )
    }
}

data class ThreadStat(val state: Char, val utimeTicks: Long?, val stimeTicks: Long?)

/** Reads the kernel tables from [procRoot] (host tests point this at a temporary directory). */
class ProcNetReader(private val procRoot: File = File("/proc")) {
    fun tcpRows(): Evidence<List<TcpRow>> {
        val v4 = EvidenceFiles.readText(File(procRoot, "net/tcp"))
        val v6 = EvidenceFiles.readText(File(procRoot, "net/tcp6"))
        if (!v4.ok && !v6.ok) return Evidence.fail(v4.status, "tcp=${v4.status}:${v4.detail} tcp6=${v6.status}:${v6.detail}")
        val rows = ArrayList<TcpRow>()
        var malformed = 0
        v4.value?.let { parsed -> ProcNetParser.parseTcp(parsed, 4).let { rows += it.first; malformed += it.second } }
        v6.value?.let { parsed -> ProcNetParser.parseTcp(parsed, 6).let { rows += it.first; malformed += it.second } }
        return Evidence.ok(rows, "tcp=${v4.status} tcp6=${v6.status} malformed=$malformed")
    }

    fun counters(): Evidence<Map<String, Long>> {
        val snmp = EvidenceFiles.readText(File(procRoot, "net/snmp"))
        val netstat = EvidenceFiles.readText(File(procRoot, "net/netstat"))
        if (!snmp.ok && !netstat.ok) {
            return Evidence.fail(snmp.status, "snmp=${snmp.status}:${snmp.detail} netstat=${netstat.status}:${netstat.detail}")
        }
        val merged = LinkedHashMap<String, Long>()
        snmp.value?.let { merged.putAll(ProcNetParser.parseCounters(it)) }
        netstat.value?.let { merged.putAll(ProcNetParser.parseCounters(it)) }
        return Evidence.ok(merged, "snmp=${snmp.status} netstat=${netstat.status}")
    }

    fun threadStat(tid: Int): Evidence<ThreadStat> {
        if (tid < 0) return Evidence.fail(EvidenceStatus.MISSING, "tid_unknown")
        val text = EvidenceFiles.readText(File(procRoot, "self/task/$tid/stat"))
        val value = text.value ?: return Evidence.fail(text.status, text.detail)
        return ProcNetParser.parseThreadStat(value)?.let { Evidence.ok(it) } ?: Evidence.fail(EvidenceStatus.INVALID, "unparsable")
    }

    fun threadWchan(tid: Int): Evidence<String> {
        if (tid < 0) return Evidence.fail(EvidenceStatus.MISSING, "tid_unknown")
        val text = EvidenceFiles.readText(File(procRoot, "self/task/$tid/wchan"), 256)
        return if (text.ok) Evidence.ok(text.value!!.trim()) else Evidence.fail(text.status, text.detail)
    }

    fun bootId(): Evidence<String> {
        val text = EvidenceFiles.readText(File(procRoot, "sys/kernel/random/boot_id"), 128)
        return if (text.ok) Evidence.ok(text.value!!.trim()) else Evidence.fail(text.status, text.detail)
    }

    fun raw(relative: String, limit: Int = EvidenceFiles.DEFAULT_LIMIT): Evidence<String> =
        EvidenceFiles.readText(File(procRoot, relative), limit)
}
