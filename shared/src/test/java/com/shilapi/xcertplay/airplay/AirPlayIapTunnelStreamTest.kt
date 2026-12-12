package com.shilapi.xcertplay.airplay

import com.shilapi.xcertplay.transport.Iap2LinkChannel
import com.shilapi.xcertplay.transport.Iap2LinkEngine
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AirPlayIapTunnelStreamTest {
    @Test
    fun type130LinkCanReplyWithoutWaitingForMoreTunnelInput() {
        val outbound = LinkedBlockingQueue<ByteArray>()
        val key = ByteArray(32)
        testSession().use { session ->
            val bridge = AirPlayIapTunnelStream(session, IapTunnel(key)) { data, _ -> outbound.add(data) }
            Socket(InetAddress.getByName("127.0.0.1"), bridge.listen()).use { socket ->
                Iap2LinkChannel.openTunnel(bridge).use { link ->
                    val peer = Iap2LinkEngine()
                    peer.start(wiredInitiator = true, nowMillis = 0)
                    peer.feed(checkNotNull(outbound.poll(2, TimeUnit.SECONDS)), 1)
                    // Send a real encrypted APTransportPackage "comm" record over the loopback tunnel.
                    val sync = peer.takeOutput()
                    val size = 32 + sync.size
                    val record = ByteBuffer.allocate(size).putInt(size).putInt(16, 0x636f6d6d).array()
                    sync.copyInto(record, 32)
                    val header = byteArrayOf(size.toByte(), (size ushr 8).toByte())
                    val sealed = AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonce64(0), record, header)
                    socket.getOutputStream().write(header + sealed)
                    assertTrue(link.awaitReady(2_000))
                    peer.feed(checkNotNull(outbound.poll(2, TimeUnit.SECONDS)), 2)
                    assertTrue(peer.writable())
                    val waits = List(5) { index ->
                        val started = System.nanoTime()
                        assertTrue(link.sendControl(byteArrayOf(index.toByte())))
                        val response = checkNotNull(outbound.poll(2, TimeUnit.SECONDS))
                        val waitMs = (System.nanoTime() - started) / 1_000_000.0
                        assertEquals(10, response[7].toInt())
                        assertEquals(index, response[9].toInt())
                        waitMs
                    }
                    println("Type 130 send-to-event waits in ms: $waits")
                    assertTrue("Tunnel still waits for input: $waits", waits.sorted()[2] < 70)
                }
            }
        }
    }

    @Test
    fun inputConnectionCloseKeepsEventChannelAvailableForOutboundIap() {
        val sent = mutableListOf<ByteArray>()
        val session = testSession()
        val bridge = AirPlayIapTunnelStream(
            session = session,
            tunnel = IapTunnel(ByteArray(32)),
            sendCommand = { data, _ ->
                sent += data.copyOf()
                true
            },
        )

        try {
            val port = bridge.listen()
            Socket(InetAddress.getByName("127.0.0.1"), port).use { }

            val payload = byteArrayOf(1, 2, 3)
            bridge.send(payload)

            assertTrue(sent.size == 1)
            assertArrayEquals(payload, sent.single())
        } finally {
            bridge.close()
            session.close()
        }
    }

    @Test
    fun ipv6ListenerAcceptsIpv6Loopback() {
        val bridge = AirPlayIapTunnelStream(
            session = testSession(),
            tunnel = IapTunnel(
                readKey = ByteArray(32),
                bindAddress = InetAddress.getByName("::"),
            ),
            sendCommand = { _, _ -> true },
        )

        try {
            val port = bridge.listen()
            Socket(InetAddress.getByName("::1"), port).use { }
        } finally {
            bridge.close()
        }
    }

    private fun testSession(): AirPlaySession = AirPlaySession(
        socket = Socket(),
        config = AirPlayConfig(
            deviceName = "test",
            deviceId = "02:00:00:00:00:02",
            btMac = "02:00:00:00:00:01",
            sourceVersion = "1.0",
            main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
        ),
        identity = AirPlayIdentity.generate(),
        pairings = PairingStore(),
        mfi = null,
        listener = object : AirPlaySessionListener {},
        media = object : AirPlayMediaHandler {},
    )

}
