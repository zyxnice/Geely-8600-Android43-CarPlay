package com.shilapi.xcertplay.forensics

import java.io.FileDescriptor
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * JNI entry points in the independent `libdiplay_forensics.so` (never in the protected media libs).
 * Both calls are read-only queries on a descriptor owned by THIS process; they set no socket option.
 */
object TcpInfoNative {
    @Volatile private var loadState: Evidence<Unit>? = null

    /** Loads the library once; result is cached and reported as capability status. */
    @JvmStatic
    @Synchronized
    fun load(): Evidence<Unit> {
        loadState?.let { return it }
        val result = try {
            System.loadLibrary("diplay_forensics")
            Evidence.ok(Unit)
        } catch (error: UnsatisfiedLinkError) {
            Evidence.fail(EvidenceStatus.MISSING, "library:${error.message ?: "unsatisfied"}")
        } catch (error: SecurityException) {
            Evidence.fail(EvidenceStatus.DENIED, "library:security")
        }
        loadState = result
        return result
    }

    /**
     * One pinned sample (see `forensics_socket.c`): dup([fd]); on the dup verify SOCK_STREAM, family,
     * normalized local address+port and remote address+port against the expected 16-byte addresses and
     * ports; only then getsockopt(TCP_INFO) on the SAME dup; close the dup. The business descriptor is
     * not used after dup, its options are not changed and it is never closed here.
     *
     * Returns the TCP_INFO length (>= 0) or a negative code: -errno, or [IDENTITY_MISMATCH],
     * [NOT_STREAM], [FAMILY_UNSUPPORTED]. [actual] receives [family, sockType, localPort, remotePort].
     */
    @JvmStatic external fun nativeSample(
        fd: Int,
        expectedLocal: ByteArray,
        expectedLocalPort: Int,
        expectedRemote: ByteArray,
        expectedRemotePort: Int,
        tcpInfo: ByteArray,
        actual: IntArray,
    ): Int

    const val IDENTITY_MISMATCH = -100_001
    const val NOT_STREAM = -100_002
    const val FAMILY_UNSUPPORTED = -100_003
}

/** Parsed `struct tcp_info` (linux/tcp.h). Fields past the kernel-returned length are null. */
data class TcpInfo(
    val bytes: Int,
    val state: Int,
    val caState: Int,
    val retransmits: Int,
    val probes: Int,
    val backoff: Int,
    val options: Int,
    val sndWscale: Int,
    val rcvWscale: Int,
    val rtoUs: Long?,
    val atoUs: Long?,
    val sndMss: Long?,
    val rcvMss: Long?,
    val unacked: Long?,
    val sacked: Long?,
    val lost: Long?,
    val retrans: Long?,
    val fackets: Long?,
    val lastDataSentMs: Long?,
    val lastAckSentMs: Long?,
    val lastDataRecvMs: Long?,
    val lastAckRecvMs: Long?,
    val pmtu: Long?,
    val rcvSsthresh: Long?,
    val rttUs: Long?,
    val rttvarUs: Long?,
    val sndSsthresh: Long?,
    val sndCwnd: Long?,
    val advmss: Long?,
    val reordering: Long?,
    val rcvRttUs: Long?,
    val rcvSpace: Long?,
    val totalRetrans: Long?,
) {
    fun csv(timeNs: Long): String = listOf<Any?>(
        timeNs, bytes, state, caState, retransmits, probes, backoff, options, sndWscale, rcvWscale, rtoUs, atoUs,
        sndMss, rcvMss, unacked, sacked, lost, retrans, fackets, lastDataSentMs, lastAckSentMs, lastDataRecvMs,
        lastAckRecvMs, pmtu, rcvSsthresh, rttUs, rttvarUs, sndSsthresh, sndCwnd, advmss, reordering, rcvRttUs,
        rcvSpace, totalRetrans,
    ).joinToString(",") { it?.toString() ?: "MISSING" }

    companion object {
        const val CSV_HEADER = "monotonic_ns,bytes,state,ca_state,retransmits,probes,backoff,options,snd_wscale," +
            "rcv_wscale,rto_us,ato_us,snd_mss,rcv_mss,unacked,sacked,lost,retrans,fackets,last_data_sent_ms," +
            "last_ack_sent_ms,last_data_recv_ms,last_ack_recv_ms,pmtu,rcv_ssthresh,rtt_us,rttvar_us,snd_ssthresh," +
            "snd_cwnd,advmss,reordering,rcv_rtt_us,rcv_space,total_retrans"

        /** Little-endian (ARM/x86 Android) `struct tcp_info`: 8 x u8 then u32 fields from offset 8. */
        fun parse(raw: ByteArray, length: Int): TcpInfo? {
            if (length < 8 || length > raw.size) return null
            val buffer = ByteBuffer.wrap(raw, 0, length).order(ByteOrder.LITTLE_ENDIAN)
            fun u8(offset: Int) = raw[offset].toInt() and 0xff
            fun u32(offset: Int): Long? = if (offset + 4 <= length) buffer.getInt(offset).toLong() and 0xffffffffL else null
            val wscale = u8(6)
            return TcpInfo(
                bytes = length, state = u8(0), caState = u8(1), retransmits = u8(2), probes = u8(3),
                backoff = u8(4), options = u8(5), sndWscale = wscale and 0x0f, rcvWscale = (wscale ushr 4) and 0x0f,
                rtoUs = u32(8), atoUs = u32(12), sndMss = u32(16), rcvMss = u32(20), unacked = u32(24),
                sacked = u32(28), lost = u32(32), retrans = u32(36), fackets = u32(40),
                lastDataSentMs = u32(44), lastAckSentMs = u32(48), lastDataRecvMs = u32(52), lastAckRecvMs = u32(56),
                pmtu = u32(60), rcvSsthresh = u32(64), rttUs = u32(68), rttvarUs = u32(72), sndSsthresh = u32(76),
                sndCwnd = u32(80), advmss = u32(84), reordering = u32(88), rcvRttUs = u32(92), rcvSpace = u32(96),
                totalRetrans = u32(100),
            )
        }
    }
}

/**
 * Same-process TCP_INFO for a control socket.
 *
 * Ownership: the integer descriptor of THIS process's [Socket] is pinned by one native call that
 * dup()s it and performs the full 4-tuple identity check and the TCP_INFO read on that same dup.
 * If the business socket closes and its number is reused before the dup, the dup refers to the other
 * socket: a different 4-tuple fails the identity check (INVALID). The 4-tuple is NOT a unique id across
 * connection generations (a new connection may reuse the same tuple), so the Java socket's closed
 * state is checked again after the native call: if it closed at any point, the sample is refused as
 * INVALID("closed_during_sample") rather than attributed to the old probe. After the dup, reuse of the
 * number cannot affect the sample. Pinning keeps the original socket's open file description alive only for the duration of
 * that call (non-blocking syscalls); a concurrent business close() still returns at once and the
 * final release happens when the call closes its dup.
 */
class TcpInfoProbe(
    private val native: Native = Native.Jni,
    /** Same-process descriptor lookup; injectable because host JDK module rules block the reflection. */
    private val descriptor: (Socket) -> Int? = ::descriptorOf,
) {
    interface Native {
        fun load(): Evidence<Unit>
        fun sample(fd: Int, expected: SocketIdentity, tcpInfo: ByteArray, actual: IntArray): Int

        object Jni : Native {
            override fun load() = TcpInfoNative.load()
            override fun sample(fd: Int, expected: SocketIdentity, tcpInfo: ByteArray, actual: IntArray): Int =
                TcpInfoNative.nativeSample(
                    fd, expected.localAddress, expected.localPort, expected.remoteAddress, expected.remotePort, tcpInfo, actual,
                )
        }
    }

    /** [expected] is the identity captured at open; the live socket must still carry it. */
    fun read(socket: Socket?, expected: SocketIdentity? = SocketIdentity.of(socket)): Evidence<TcpInfo> {
        if (socket == null) return Evidence.fail(EvidenceStatus.MISSING, "socket_released")
        if (socket.isClosed) return Evidence.fail(EvidenceStatus.MISSING, "socket_closed")
        if (expected == null) return Evidence.fail(EvidenceStatus.MISSING, "socket_identity_unknown")
        val loaded = native.load()
        if (!loaded.ok) return Evidence.fail(loaded.status, loaded.detail)
        val fd = descriptor(socket) ?: return Evidence.fail(EvidenceStatus.MISSING, "fd_unavailable")
        val raw = ByteArray(256)
        val actual = IntArray(4)
        val result = try {
            native.sample(fd, expected, raw, actual)
        } catch (error: Throwable) {
            return Evidence.fail(EvidenceStatus.ERROR, "sample:${error.javaClass.simpleName}")
        }
        // Same-generation guard: an identical 4-tuple on a reused descriptor would pass the native check.
        if (socket.isClosed) return Evidence.fail(EvidenceStatus.INVALID, "closed_during_sample")
        return when {
            result >= 0 -> TcpInfo.parse(raw, result)?.let { Evidence.ok(it) } ?: Evidence.fail(EvidenceStatus.INVALID, "short=$result")
            result == TcpInfoNative.IDENTITY_MISMATCH -> Evidence.fail(
                EvidenceStatus.INVALID,
                "fd_identity_mismatch expected=$expected actualFamily=${actual[0]} actualLocalPort=${actual[2]} actualRemotePort=${actual[3]}",
            )
            result == TcpInfoNative.NOT_STREAM -> Evidence.fail(EvidenceStatus.INVALID, "fd_not_stream type=${actual[1]}")
            result == TcpInfoNative.FAMILY_UNSUPPORTED -> Evidence.fail(EvidenceStatus.INVALID, "fd_family=${actual[0]}")
            else -> Evidence.fail(errnoStatus(-result), "errno=${-result}")
        }
    }

    companion object {
        private fun errnoStatus(errno: Int): EvidenceStatus = when (errno) {
            1, 13 -> EvidenceStatus.DENIED
            92, 95 -> EvidenceStatus.MISSING // ENOPROTOOPT / EOPNOTSUPP: option unsupported
            9 -> EvidenceStatus.INVALID // EBADF: descriptor already closed
            else -> EvidenceStatus.ERROR
        }
        /** Android 4.3 libcore: Socket.impl (PlainSocketImpl).fd -> FileDescriptor.descriptor. */
        fun descriptorOf(socket: Socket): Int? = try {
            val implField = Socket::class.java.getDeclaredField("impl").apply { isAccessible = true }
            val impl = implField.get(socket) ?: return null
            var type: Class<*>? = impl.javaClass
            var descriptor: FileDescriptor? = null
            while (type != null && descriptor == null) {
                descriptor = type.declaredFields.firstOrNull { it.type == FileDescriptor::class.java }
                    ?.apply { isAccessible = true }?.get(impl) as? FileDescriptor
                type = type.superclass
            }
            descriptor?.let(::intOf)
        } catch (_: Throwable) {
            null
        }

        private fun intOf(descriptor: FileDescriptor): Int? {
            for (name in arrayOf("descriptor", "fd")) {
                try {
                    val field = FileDescriptor::class.java.getDeclaredField(name).apply { isAccessible = true }
                    val value = field.getInt(descriptor)
                    if (value >= 0) return value
                } catch (_: Throwable) {
                }
            }
            return null
        }
    }
}
