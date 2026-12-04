package com.shilapi.xcertplay.forensics

import java.net.InetAddress
import java.net.Socket

/**
 * Full TCP endpoint identity of one socket, used to attribute /proc rows and TCP_INFO samples.
 *
 * Addresses are normalized to 16 bytes: IPv4 becomes the IPv4-mapped IPv6 form (::ffff:a.b.c.d), so
 * an AF_INET socket, an AF_INET6 socket carrying v4-mapped addresses (common on Android libcore), a
 * /proc/net/tcp row and a /proc/net/tcp6 row all compare equal exactly when the 4-tuple is equal.
 */
class SocketIdentity(
    val localAddress: ByteArray,
    val localPort: Int,
    val remoteAddress: ByteArray,
    val remotePort: Int,
) {
    init {
        require(localAddress.size == 16 && remoteAddress.size == 16) { "normalized addresses are 16 bytes" }
    }

    fun matches(local: ByteArray?, localPort: Int, remote: ByteArray?, remotePort: Int): Boolean =
        local != null && remote != null && this.localPort == localPort && this.remotePort == remotePort &&
            localAddress.contentEquals(local) && remoteAddress.contentEquals(remote)

    override fun toString(): String = "${text(localAddress)}:$localPort->${text(remoteAddress)}:$remotePort"

    companion object {
        /** Identity of a connected socket in this process, or null if any part is unknown. */
        fun of(socket: Socket?): SocketIdentity? {
            if (socket == null || !socket.isConnected) return null
            val local = normalize(socket.localAddress) ?: return null
            val remote = normalize(socket.inetAddress) ?: return null
            if (socket.localPort <= 0 || socket.port <= 0) return null
            return SocketIdentity(local, socket.localPort, remote, socket.port)
        }

        fun normalize(address: InetAddress?): ByteArray? = address?.address?.let(::normalize)

        fun normalize(raw: ByteArray): ByteArray? = when (raw.size) {
            16 -> raw.copyOf()
            4 -> ByteArray(16).also { mapped ->
                mapped[10] = 0xff.toByte()
                mapped[11] = 0xff.toByte()
                System.arraycopy(raw, 0, mapped, 12, 4)
            }
            else -> null
        }

        fun text(normalized: ByteArray?): String {
            if (normalized == null || normalized.size != 16) return "UNKNOWN"
            val mapped = (0 until 10).all { normalized[it] == 0.toByte() } &&
                normalized[10] == 0xff.toByte() && normalized[11] == 0xff.toByte()
            return if (mapped) (12 until 16).joinToString(".") { (normalized[it].toInt() and 0xff).toString() }
            else (0 until 16 step 2).joinToString(":") {
                Integer.toHexString(((normalized[it].toInt() and 0xff) shl 8) or (normalized[it + 1].toInt() and 0xff))
            }
        }
    }
}
