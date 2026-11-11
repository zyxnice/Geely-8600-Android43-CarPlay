package com.shilapi.xcertplay.airplay

import org.bouncycastle.crypto.InvalidCipherTextException
import org.junit.Assert.*
import org.junit.Test
import com.shilapi.xcertplay.compat.GeelyMediaOptions
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ScreenPacketBuffersTest {
    @Test fun bStreamKeepsDeliveredFramesAcrossFragmentedVariableLengthReads() {
        val key = ByteArray(32)
        val stream = ScreenStream(key, performance = GeelyMediaOptions(stage = "B"))
        // The plain JVM has no Android Log implementation; bypass only the one-time payload log.
        ScreenStream::class.java.getDeclaredField("firstFrameLogged").apply { isAccessible = true }
            .get(stream).let { (it as AtomicBoolean).set(true) }
        val frames = mutableListOf<ByteArray>()
        val ended = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val port = stream.listen(object : ScreenStream.Listener {
            override fun onFrame(naluBytes: ByteArray) { frames.add(naluBytes) }
            override fun onClosed(cause: Throwable?) { failure.set(cause); ended.countDown() }
        })
        val expected = listOf(90000, 1000, 70000).map { ByteArray(it) { 42 } }
        try {
            Socket("127.0.0.1", port).use { socket ->
                expected.forEachIndexed { sequence, plain ->
                    val header = ByteArray(128)
                    val length = plain.size + 16
                    for (index in 0..3) header[index] = (length ushr (index * 8)).toByte()
                    val sealed = AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonce64(sequence.toLong()), plain, header)
                    val output = socket.getOutputStream()
                    output.write(header, 0, 19)
                    output.write(header, 19, 109)
                    for (offset in sealed.indices step 997) output.write(sealed, offset, minOf(997, sealed.size-offset))
                    output.flush()
                }
                socket.shutdownOutput()
                assertTrue(ended.await(5, TimeUnit.SECONDS))
            }
            assertNull(failure.get())
            assertEquals(expected.size, frames.size)
            expected.indices.forEach { assertArrayEquals(expected[it], frames[it]) }
            assertNotSame(frames[0], frames[2])
        } finally { stream.close() }
    }

    @Test fun variableFramesReuseCapacityButOversizeFramesAreNotRetained() {
        val buffers = ScreenPacketBuffers()
        val first = buffers.bodyFor(70000)
        assertSame(first, buffers.bodyFor(1000))
        assertSame(first, buffers.bodyFor(90000))
        val large = buffers.bodyFor(1024 * 1024 + 1)
        assertEquals(1024 * 1024 + 1, large.size)
        assertSame(first, buffers.bodyFor(80000))
        assertNotSame(large, buffers.bodyFor(large.size))
    }

    @Test fun prefixAuthenticationIgnoresTailAndPlaintextSurvivesScratchReuse() {
        val buffers = ScreenPacketBuffers()
        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(12)
        val aad = buffers.header
        val plain = ByteArray(8193) { (it * 3).toByte() }
        val sealed = AirPlayCrypto.chachaSeal(key, nonce, plain, aad)
        val scratch = buffers.bodyFor(sealed.size)
        scratch.fill(85)
        sealed.copyInto(scratch)
        val crypto = MediaFrameCrypto(false)
        val output = crypto.open(key, nonce, scratch, aad, sealed.size)
        assertArrayEquals(plain, output)
        assertEquals(85.toByte(), scratch.last())
        scratch.fill(0)
        assertArrayEquals(plain, output)
        sealed.copyInto(scratch)
        scratch[sealed.lastIndex] = (scratch[sealed.lastIndex].toInt() xor 1).toByte()
        try {
            crypto.open(key, nonce, scratch, aad, sealed.size)
            fail("Altered prefix tag must fail authentication")
        } catch (_: InvalidCipherTextException) { }
        assertEquals(1L, crypto.snapshot().authFailures)
    }

    @Test fun prefixNativeBackendReceivesOriginalBufferAndExactLength() {
        val scratch = ByteArray(4096)
        var calls = 0
        val crypto = MediaFrameCrypto(true, {}, { _, _, _, _ -> error("Full-array backend must not run") },
            { _, _, input, _, length ->
                assertSame(scratch, input)
                assertEquals(90, length)
                calls++
                ByteArray(length - 16)
            })
        assertEquals(74, crypto.open(ByteArray(32), ByteArray(12), scratch, ByteArray(128), 90).size)
        assertEquals(1, calls)
        assertEquals(1L, crypto.snapshot().nativeOpens)
    }

    @Test fun invalidPrefixLengthsAreRejectedBeforeBackendInvocation() {
        val crypto = MediaFrameCrypto(true, {}, { _, _, _, _ -> error("Invalid prefix reached backend") })
        for (length in listOf(-1, 33)) {
            try {
                crypto.open(ByteArray(32), ByteArray(12), ByteArray(32), ByteArray(0), length)
                fail("Invalid prefix accepted")
            } catch (_: IllegalArgumentException) { }
        }
    }
}
