package com.shilapi.xcertplay.network

import java.net.DatagramPacket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import javax.jmdns.impl.DNSIncoming
import javax.jmdns.impl.DNSOutgoing
import javax.jmdns.impl.DNSRecord
import javax.jmdns.impl.JmDNSImpl

/**
 * The library's own responder, created through the constructor JmDNS.create uses, with nothing
 * replaced: every override records or pauses and then calls the real method. It notes each message
 * at the moment the library hands it to its socket, which is where the pace of probes, announcements
 * and answers is decided. Sockets, timers, states and tasks are the real ones.
 *
 * The messages are sent. On a host whose multicast route does not stay on loopback they reach that
 * host's network; see InterfaceMdnsStartupTest.
 */
internal class ObservedResponder(address: InetAddress, name: String) : JmDNSImpl(address, name) {
    class Record(val name: String, val ttl: Int)

    class Sent(
        val atNanos: Long,
        val query: Boolean,
        val id: Int,
        val questions: List<String>,
        val authorities: List<String>,
        val answers: List<Record>,
        val toOneReceiver: Boolean,
    )

    override fun send(out: DNSOutgoing) {
        if (!out.isEmpty) {
            log += this to Sent(
                atNanos = System.nanoTime(),
                query = out.isQuery,
                id = out.id,
                questions = out.questions.map { it.name },
                authorities = out.authorities.map { it.name },
                answers = out.answers.map { Record(it.name, it.ttl) },
                toOneReceiver = out.destination != null,
            )
        }
        super.send(out)
    }

    override fun startResponder(incoming: DNSIncoming, addr: InetAddress, port: Int) {
        beforeResponder[this]?.invoke()
        super.startResponder(incoming, addr, port)
    }

    override fun updateRecord(now: Long, rec: DNSRecord, operation: Operation) {
        onRecord[this]?.invoke(rec.name)
        super.updateRecord(now, rec, operation)
    }

    fun sent(): List<Sent> = log.filter { it.first === this }.map { it.second }

    /** Probes carry the name being claimed in the authority section (RFC 6762 section 8.2). */
    fun probesFor(name: String): List<Sent> = sent().filter { it.query && it.authorities.any { claimed -> claimed.equals(name, ignoreCase = true) } }

    /** Unsolicited responses that carry a live record for [name]; a goodbye carries it with TTL 0. */
    fun announcementsOf(name: String): List<Sent> = sent().filter { message ->
        !message.query && !message.toOneReceiver && message.answers.any { it.name.equals(name, ignoreCase = true) && it.ttl > 0 }
    }

    /** Runs once, on the thread handling a query, after its records were examined and before the reply task starts. */
    fun pauseNextQueryBeforeItsReply(pause: () -> Unit) {
        beforeResponder[this] = { beforeResponder.remove(this); pause() }
    }

    /** Runs once, on the thread handling a response, when the record called [name] reaches the cache. */
    fun pauseWhenRecordArrives(name: String, pause: () -> Unit) {
        onRecord[this] = { arrived -> if (arrived.equals(name, ignoreCase = true)) { onRecord.remove(this); pause() } }
    }

    /** What the listener thread does with a response it has read from the socket. */
    fun deliverResponse(message: ByteArray, from: InetAddress) {
        HANDLE_RESPONSE.invoke(this, DNSIncoming(DatagramPacket(message, message.size, from, MDNS_PORT)))
    }

    /** What the listener thread does with a query whose questions do not ask for a direct reply. */
    fun deliverQuery(message: ByteArray, from: InetAddress) {
        HANDLE_QUERY.invoke(this, DNSIncoming(DatagramPacket(message, message.size, from, MDNS_PORT)), group, MDNS_PORT)
    }

    /** What the listener thread does with a query that asks for a reply to its sender. */
    fun deliverQueryWantingDirectReply(message: ByteArray, from: InetAddress, fromPort: Int) {
        HANDLE_QUERY.invoke(this, DNSIncoming(DatagramPacket(message, message.size, from, fromPort)), from, fromPort)
    }

    fun forget() {
        log.removeIf { it.first === this }
        beforeResponder.remove(this)
        onRecord.remove(this)
    }

    // Held outside the instance: the library starts its first probe task inside the constructor, so
    // a message can be sent before a field of this subclass exists.
    private companion object {
        const val MDNS_PORT = 5353
        val log = ConcurrentLinkedQueue<Pair<ObservedResponder, Sent>>()
        val beforeResponder = ConcurrentHashMap<ObservedResponder, () -> Unit>()
        val onRecord = ConcurrentHashMap<ObservedResponder, (String) -> Unit>()
        val HANDLE_RESPONSE = JmDNSImpl::class.java.getDeclaredMethod("handleResponse", DNSIncoming::class.java).apply { isAccessible = true }
        val HANDLE_QUERY = JmDNSImpl::class.java
            .getDeclaredMethod("handleQuery", DNSIncoming::class.java, InetAddress::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
    }
}

/** Builds the few mDNS messages the tests deliver, byte by byte, independently of the library's own writer. */
internal object MdnsMessage {
    private const val CLASS_IN = 1
    private const val TOP_BIT = 0x8000
    private const val TYPE_A = 1
    private const val TYPE_PTR = 12
    private const val TYPE_SRV = 33
    private const val TYPE_ANY = 255
    private const val RESPONSE_AUTHORITATIVE = 0x8400

    /** A probe from another host claiming [name] for [address]: the question, and the record it intends to use. */
    fun probeClaiming(name: String, address: InetAddress): ByteArray =
        header(id = 0, flags = 0, questions = 1, authorities = 1) +
            question(name, TYPE_ANY, wantsDirectReply = false) +
            record(name, TYPE_A, unique = false, data = address.address)

    /** A response in which another host states that [name] is [address]. */
    fun addressResponse(name: String, address: InetAddress): ByteArray =
        header(id = 0, flags = RESPONSE_AUTHORITATIVE, answers = 1) + record(name, TYPE_A, unique = true, data = address.address)

    /** A response in which another host states that it runs [service], on [port] of [host] at [address]. */
    fun serviceResponse(service: String, port: Int, host: String, address: InetAddress): ByteArray =
        header(id = 0, flags = RESPONSE_AUTHORITATIVE, answers = 2) +
            record(service, TYPE_SRV, unique = true, data = u16(0) + u16(0) + u16(port) + name(host)) +
            record(host, TYPE_A, unique = true, data = address.address)

    /** A browse question for [type] that asks for the reply to be sent back to the asker. */
    fun browseWantingDirectReply(id: Int, type: String): ByteArray =
        header(id = id, flags = 0, questions = 1) + question(type, TYPE_PTR, wantsDirectReply = true)

    fun idOf(message: ByteArray): Int = ((message[0].toInt() and 0xff) shl 8) or (message[1].toInt() and 0xff)

    private fun header(id: Int, flags: Int, questions: Int = 0, answers: Int = 0, authorities: Int = 0): ByteArray =
        u16(id) + u16(flags) + u16(questions) + u16(answers) + u16(authorities) + u16(0)

    private fun question(name: String, type: Int, wantsDirectReply: Boolean): ByteArray =
        name(name) + u16(type) + u16(if (wantsDirectReply) CLASS_IN or TOP_BIT else CLASS_IN)

    private fun record(name: String, type: Int, unique: Boolean, data: ByteArray): ByteArray =
        name(name) + u16(type) + u16(if (unique) CLASS_IN or TOP_BIT else CLASS_IN) + u16(0) + u16(120) + u16(data.size) + data

    private fun name(dotted: String): ByteArray =
        dotted.trimEnd('.').split('.').fold(ByteArray(0)) { bytes, label ->
            val text = label.toByteArray(Charsets.UTF_8)
            bytes + byteArrayOf(text.size.toByte()) + text
        } + byteArrayOf(0)

    private fun u16(value: Int): ByteArray = byteArrayOf((value shr 8).toByte(), value.toByte())
}
