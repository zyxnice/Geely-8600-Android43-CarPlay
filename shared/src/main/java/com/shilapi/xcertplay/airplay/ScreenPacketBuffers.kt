package com.shilapi.xcertplay.airplay

/** Reader-owned ciphertext scratch. It never escapes to the decoder or asynchronous callbacks. */
internal class ScreenPacketBuffers {
    val header = ByteArray(128)
    private var body = ByteArray(0)

    /** Retain at most 1 MiB per stream; unusually large valid frames use a temporary exact array. */
    fun bodyFor(length: Int): ByteArray {
        require(length >= 0)
        if (length > MAX_RETAINED_BYTES) return ByteArray(length)
        if (body.size < length) {
            var capacity = maxOf(4096, body.size)
            while (capacity < length) capacity *= 2
            body = ByteArray(capacity)
        }
        return body
    }

    private companion object { const val MAX_RETAINED_BYTES = 1024 * 1024 }
}
