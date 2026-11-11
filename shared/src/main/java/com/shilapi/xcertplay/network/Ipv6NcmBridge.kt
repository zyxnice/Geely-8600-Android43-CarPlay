package com.shilapi.xcertplay.network

import android.os.ParcelFileDescriptor
import android.util.Log
import com.shilapi.xcertplay.transport.EthernetIpv6Codec
import com.shilapi.xcertplay.transport.NcmUsbBridge
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Moves IPv6 packets between an Android VpnService tun and the iPhone NCM Ethernet link.
 *
 * NCM carries Ethernet frames while the tun is a layer-3 device, so this bridge strips and
 * restores the Ethernet II header. Link-local neighbor discovery stays in the Android kernel,
 * mirroring LIVI's reliance on the host kernel for NDP on its TAP interface.
 */
class Ipv6NcmBridge(
    private val ncm: NcmUsbBridge,
    private val tun: ParcelFileDescriptor,
    private val hostMac: ByteArray,
    private val onError: (Throwable) -> Unit,
) : Closeable {
    init {
        require(hostMac.size == EthernetIpv6Codec.MAC_BYTES) { "hostMac must be 6 bytes" }
    }

    @Volatile
    private var peerMac: ByteArray? = null
    private var loggedInbound = false
    private var loggedOutbound = false
    private var loggedWaitingForPeer = false
    private var inboundLogBudget = 16
    private var outboundLogBudget = 24
    private val running = AtomicBoolean(false)
    private lateinit var ncmToTunThread: Thread
    private lateinit var tunToNcmThread: Thread

    fun start() {
        check(running.compareAndSet(false, true)) { "bridge is already started" }
        ncmToTunThread = Thread(::runNcmToTun, "ncm-ipv6-in").apply {
            isDaemon = true
            start()
        }
        tunToNcmThread = Thread(::runTunToNcm, "ncm-ipv6-out").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        ncm.close()
        VpnTunnelCompat.closeQuietly(tun)
        join(ncmToTunThread)
        join(tunToNcmThread)
    }

    private fun runNcmToTun() {
        val output = FileOutputStream(tun.fileDescriptor)
        val timing = NcmInboundTiming()
        try {
            while (running.get()) {
                var stopped = false
                val receiveStartedNs = System.nanoTime()
                ncm.consumeFrame(READ_TIMEOUT_MILLIS) { frame, offset, length ->
                    val deliveredNs = System.nanoTime()
                    val ipv6 = EthernetIpv6Codec.parseIpv6View(frame, offset, length) ?: return@consumeFrame
                    peerMac = ipv6.sourceMac
                    if (!loggedInbound) {
                        loggedInbound = true
                        Log.i(
                            TAG,
                            "ncm first inbound ipv6 bytes=${ipv6.payloadLength} " +
                                "peer=${ipv6.sourceMac.macString()}",
                        )
                    }
                    if (inboundLogBudget > 0) {
                        inboundLogBudget--
                        Log.i(TAG, "ncm inbound ${frame.summary(ipv6.payloadOffset, ipv6.payloadLength)}")
                    }
                    val writeStartedNs = System.nanoTime()
                    if (!VpnTunnelCompat.write(output, frame, ipv6.payloadOffset, ipv6.payloadLength) { running.get() }) {
                        stopped = true
                    }
                    timing.packet(ipv6.payloadLength, deliveredNs - receiveStartedNs,
                        System.nanoTime() - writeStartedNs, writeStartedNs - deliveredNs)
                }
                timing.flush()
                if (stopped) return
            }
        } catch (error: IOException) {
            if (running.get()) onError(error)
        } catch (error: RuntimeException) {
            if (running.get()) onError(error)
        }
    }

    private fun runTunToNcm() {
        val buffer = ByteArray(TUN_READ_BYTES)
        var readinessReader: LegacyTunReader? = null
        try {
            readinessReader = LegacyTunReader.open(tun)
            val input = if (readinessReader == null) FileInputStream(tun.fileDescriptor) else null
            while (running.get()) {
                val length = readinessReader?.read(buffer) { running.get() }
                    ?: VpnTunnelCompat.read(checkNotNull(input), buffer) { running.get() }
                if (length == -1) {
                    if (running.get()) onError(IOException("NCM IPv6 tunnel closed"))
                    return
                }
                // Ordinary TCP/UDP packets borrow this worker's TUN buffer until synchronous send
                // returns. NDP repair retains its private copy and existing checksum semantics.
                val ipv6 = if (EthernetIpv6Codec.isNeighborAdvertisement(buffer, length)) {
                    EthernetIpv6Codec.addNeighborAdvertisementTargetMac(buffer.copyOf(length), hostMac)
                } else buffer
                val ipv6Length = if (ipv6 === buffer) length else ipv6.size
                if (ipv6Length != length) {
                    Log.i(TAG, "ncm added target-link-layer option to neighbor advertisement")
                }
                if (outboundLogBudget > 0) {
                    outboundLogBudget--
                    Log.i(TAG, "ncm outbound ${ipv6.summary(0, ipv6Length)}")
                }
                val multicastMac = EthernetIpv6Codec.multicastDestinationMac(ipv6, ipv6Length)
                val mac = multicastMac ?: peerMac
                if (mac == null) {
                    if (!loggedWaitingForPeer) {
                        loggedWaitingForPeer = true
                        Log.i(TAG, "ncm deferred outbound unicast bytes=$length until peer MAC is learned")
                    }
                    continue
                }
                if (!loggedOutbound) {
                    loggedOutbound = true
                    Log.i(
                        TAG,
                        "ncm first outbound ipv6 bytes=$length destination=${mac.macString()} multicast=${multicastMac != null}",
                    )
                }
                ncm.sendIpv6(hostMac, mac, ipv6, ipv6Length, WRITE_TIMEOUT_MILLIS)
            }
        } catch (error: IOException) {
            if (running.get()) onError(error)
        } catch (error: RuntimeException) {
            if (running.get()) onError(error)
        } finally {
            runCatching { readinessReader?.close() }
        }
    }

    private fun join(thread: Thread) {
        if (thread === Thread.currentThread()) return
        try {
            thread.join(JOIN_TIMEOUT_MILLIS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (thread.isAlive) thread.interrupt()
    }

    private fun ByteArray.macString(): String =
        joinToString(":") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun ByteArray.summary(offset: Int, payloadBytes: Int = size - offset): String {
        if (payloadBytes < 40) return "truncated bytes=$payloadBytes"
        val source = InetAddress.getByAddress(copyOfRange(offset + 8, offset + 24)).hostAddress
        val destination = InetAddress.getByAddress(copyOfRange(offset + 24, offset + 40)).hostAddress
        val nextHeader = this[offset + 6].toInt() and 0xff
        val detail = when {
            nextHeader == 6 && payloadBytes >= 44 -> " tcp=${u16(offset + 40)}->${u16(offset + 42)}"
            nextHeader == 17 && payloadBytes >= 44 -> " udp=${u16(offset + 40)}->${u16(offset + 42)}"
            nextHeader == 58 && payloadBytes >= 41 -> " icmp6=${this[offset + 40].toInt() and 0xff}"
            else -> ""
        }
        return "bytes=$payloadBytes src=$source dst=$destination next=$nextHeader$detail"
    }

    private fun ByteArray.u16(offset: Int): Int =
        ((this[offset].toInt() and 0xff) shl 8) or (this[offset + 1].toInt() and 0xff)

    private companion object {
        const val TAG = "xcertplay-usb"
        const val READ_TIMEOUT_MILLIS = 1_000L
        const val WRITE_TIMEOUT_MILLIS = 2_000
        const val TUN_READ_BYTES = 4_096
        const val JOIN_TIMEOUT_MILLIS = 2_000L
    }
}
