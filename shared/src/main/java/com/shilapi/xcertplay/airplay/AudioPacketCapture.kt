package com.shilapi.xcertplay.airplay

import android.util.Log
import java.io.Closeable
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Diagnostic capture for the encrypted UDP datagrams and decrypted RTP packets of one audio
 * stream. The caller must opt in by supplying a capture directory.
 *
 * File format:
 *   bytes 0..7: "XCAUDIO1"
 *   int32 version
 *   int32 stream type
 *   int64 wall-clock start time (milliseconds)
 *   repeated records:
 *     int32 wire length
 *     int32 decrypted RTP length, or -1 when authentication failed
 *     int32 RTP sample position, or -1 when unavailable
 *     int64 monotonic timestamp (nanoseconds)
 *     int32 UTF-8 error length
 *     wire bytes
 *     decrypted RTP bytes when length >= 0
 *     UTF-8 error bytes
 */
class AudioPacketCapture(
    directory: File,
    private val streamType: Int,
    private val maxPackets: Int = 512,
    private val maxBytes: Long = 16L * 1024L * 1024L,
    provider: AudioCaptureOutputProvider? = null,
    audioType: String = "",
) : Closeable {
    private val closed = AtomicBoolean(false)
    private var packets = 0
    private var bytesWritten: Long = (MAGIC.size + HEADER_BYTES).toLong()
    private var output: DataOutputStream? = null
    private var packetsBeforeAdmission = 0

    @Volatile var file: File = File(directory, "audio-capture-unavailable-type-$streamType.xcap")
        private set

    init {
        if (provider == null) Log.w(TAG, "audio capture refused type=$streamType reason=budget_provider_unavailable")
        else try {
            require(maxBytes >= MAGIC.size + HEADER_BYTES)
            // SETUP/listen must continue while the incident disk worker is busy. No packet queue:
            // only future packets after readiness are captured, with the omitted count reported.
            provider.request(directory, streamType, audioType, maxBytes, ::acceptOutput)
        } catch (error: Exception) {
            Log.w(TAG, "audio capture request failed type=$streamType", error)
        }
    }

    @Synchronized private fun acceptOutput(opened: AudioCaptureOutput?) {
        if (opened == null) {
            Log.w(TAG, "audio capture refused type=$streamType reason=budget_provider_refused")
            return
        }
        if (closed.get()) {
            // Late ready after teardown stays on the provider's worker; never resurrect this stream.
            runCatching { opened.stream.close() }.onFailure { Log.w(TAG, "late audio capture close failed type=$streamType", it) }
            return
        }
        file = opened.file
        try {
            output = DataOutputStream(opened.stream).also {
                it.write(MAGIC)
                it.writeInt(VERSION)
                it.writeInt(streamType)
                it.writeLong(System.currentTimeMillis())
                it.flush()
            }
            Log.i(TAG, "audio capture started type=$streamType file=${file.absolutePath} skippedBeforeAdmission=$packetsBeforeAdmission")
        } catch (error: Exception) {
            runCatching { opened.stream.close() }
            Log.w(TAG, "audio capture could not open type=$streamType", error)
        }
    }

    fun record(
        wire: ByteArray,
        rtp: ByteArray?,
        sample: Int?,
        error: Throwable?,
    ) {
        if (closed.get()) return
        synchronized(this) {
            if (closed.get() || packets >= maxPackets) return
            val output = output
            if (output == null) {
                if (packetsBeforeAdmission < Int.MAX_VALUE) packetsBeforeAdmission++
                return
            }
            val errorBytes = error?.message?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
            val recordBytes = 4L * 4 + 8 + wire.size + (rtp?.size ?: 0) + errorBytes.size
            if (bytesWritten + recordBytes > maxBytes) {
                close()
                return
            }
            try {
                output.writeInt(wire.size)
                output.writeInt(rtp?.size ?: -1)
                output.writeInt(sample ?: -1)
                output.writeLong(System.nanoTime())
                output.writeInt(errorBytes.size)
                output.write(wire)
                if (rtp != null) output.write(rtp)
                output.write(errorBytes)
                packets += 1
                bytesWritten += recordBytes
                if (packets % FLUSH_INTERVAL_PACKETS == 0) output.flush()
                if (packets >= maxPackets) close()
            } catch (failure: Exception) {
                Log.w(TAG, "audio capture write failed type=$streamType", failure)
                close()
            }
        }
    }

    @Synchronized override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val output = output
        try {
            // A failed flush still closes: the provider's stream releases its file and keeps its own account
            // of the unconfirmed bytes. Skipping close here left the descriptor open until the runtime stopped.
            try {
                output?.flush()
            } catch (error: Exception) {
                Log.w(TAG, "audio capture flush failed type=$streamType", error)
            }
            output?.close()
        } catch (error: Exception) {
            Log.w(TAG, "audio capture close failed type=$streamType", error)
        } finally {
            if (output != null) {
                Log.i(
                    TAG,
                    "audio capture stopped type=$streamType packets=$packets " +
                        "bytes=$bytesWritten file=${file.absolutePath} skippedBeforeAdmission=$packetsBeforeAdmission",
                )
            }
        }
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val VERSION = 1
        const val HEADER_BYTES = 16
        const val FLUSH_INTERVAL_PACKETS = 16
        val MAGIC = "XCAUDIO1".toByteArray(Charsets.US_ASCII)
    }
}
