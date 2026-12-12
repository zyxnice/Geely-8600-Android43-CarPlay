package com.shilapi.xcertplay.transport

import java.io.Closeable

/**
 * A blocking, ordered, full-duplex byte stream.
 *
 * [recv] returns `null` on timeout or a local wakeup and an empty array after the peer has
 * ended its output. Implementations may split or coalesce writes arbitrarily. Calls belong on a
 * worker thread, never Android's main thread.
 */
interface BlockingDuplexByteStream : Closeable {
    fun send(data: ByteArray)

    fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray?

    override fun close()
}

/** A single reader can be woken for outbound work without closing or interrupting the stream. */
internal interface WakeableDuplexByteStream : BlockingDuplexByteStream {
    /** Coalesce notifications until the current or next empty receive. Never call back into the link. */
    fun wakeReceiver()
}
