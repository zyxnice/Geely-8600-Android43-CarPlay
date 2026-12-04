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

    /** getsockopt(TCP_INFO) into [out]; returns bytes written or -errno. */
    @JvmStatic external fun nativeTcpInfo(fd: Int, out: ByteArray): Int

    /**
     * getsockname/getpeername/SO_TYPE for [fd]: out = [family, socketType, localPort, remotePort].
     * Returns 0 or -errno.
     */
    @JvmStatic external fun nativeEndpoints(fd: Int, out: IntArray): Int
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
 * FD correctness: the integer descriptor is extracted from the [Socket] object of THIS process and
 * is used only after `getsockname/getpeername` on that descriptor report the same local and remote
 * ports and a stream socket. A descriptor number from another process (or a reused number after the
 * socket closed) therefore yields INVALID("fd_mismatch") instead of another socket's state.
 */
class TcpInfoProbe(
    private val native: Native = Native.Jni,
    /** Same-process descriptor lookup; injectable because host JDK module rules block the reflection. */
    private val descriptor: (Socket) -> Int? = ::descriptorOf,
) {
    interface Native {
        fun load(): Evidence<Unit>
        fun tcpInfo(fd: Int, out: ByteArray): Int
        fun endpoints(fd: Int, out: IntArray): Int

        object Jni : Native {
            override fun load() = TcpInfoNative.load()
            override fun tcpInfo(fd: Int, out: ByteArray) = TcpInfoNative.nativeTcpInfo(fd, out)
            override fun endpoints(fd: Int, out: IntArray) = TcpInfoNative.nativeEndpoints(fd, out)
        }
    }

    fun read(socket: Socket?): Evidence<TcpInfo> {
        if (socket == null) return Evidence.fail(EvidenceStatus.MISSING, "socket_released")
        if (socket.isClosed) return Evidence.fail(EvidenceStatus.MISSING, "socket_closed")
        val loaded = native.load()
        if (!loaded.ok) return Evidence.fail(loaded.status, loaded.detail)
        val fd = descriptor(socket) ?: return Evidence.fail(EvidenceStatus.MISSING, "fd_unavailable")
        val endpoints = IntArray(4)
        val endpointResult = try {
            native.endpoints(fd, endpoints)
        } catch (error: Throwable) {
            return Evidence.fail(EvidenceStatus.ERROR, "endpoints:${error.javaClass.simpleName}")
        }
        if (endpointResult < 0) return Evidence.fail(errnoStatus(-endpointResult), "endpoints_errno=${-endpointResult}")
        if (endpoints[1] != SOCK_STREAM || endpoints[2] != socket.localPort || endpoints[3] != socket.port) {
            return Evidence.fail(
                EvidenceStatus.INVALID,
                "fd_mismatch type=${endpoints[1]} fdLocal=${endpoints[2]} fdRemote=${endpoints[3]} " +
                    "socketLocal=${socket.localPort} socketRemote=${socket.port}",
            )
        }
        val raw = ByteArray(256)
        val length = try {
            native.tcpInfo(fd, raw)
        } catch (error: Throwable) {
            return Evidence.fail(EvidenceStatus.ERROR, "tcp_info:${error.javaClass.simpleName}")
        }
        if (length < 0) return Evidence.fail(errnoStatus(-length), "tcp_info_errno=${-length}")
        return TcpInfo.parse(raw, length)?.let { Evidence.ok(it) } ?: Evidence.fail(EvidenceStatus.INVALID, "short=$length")
    }

    companion object {
        private const val SOCK_STREAM = 1

        private fun errnoStatus(errno: Int): EvidenceStatus = when (errno) {
            1, 13 -> EvidenceStatus.DENIED
            92, 95, 22 -> EvidenceStatus.MISSING // ENOPROTOOPT, EOPNOTSUPP, EINVAL: option unsupported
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
