package com.shilapi.xcertplay.network

import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.locks.LockSupport

/** One outbound worker owns this duplicated descriptor until its bounded poll loop exits. */
internal class LegacyTunReader private constructor(
    private val descriptor: ParcelFileDescriptor,
) : Closeable {
    private val input = ParcelFileDescriptor.AutoCloseInputStream(descriptor)

    fun read(buffer: ByteArray, running: () -> Boolean): Int {
        while (running()) {
            val ready = LegacyTunPoll.readable(descriptor.fd, 100)
            if (!running()) return -1
            if (ready < 0) throw IOException("TUN readiness failed errno=${-ready}")
            if (ready == 0) continue
            // A readiness indication is advisory. Preserve EAGAIN handling for rare races.
            val length = VpnTunnelCompat.readNonBlocking(input, buffer, running)
            if (length != 0) return length
            // Some vendor TUNs report readable while registration still produces an empty read.
            LockSupport.parkNanos(VpnTunnelCompat.WOULD_BLOCK_BACKOFF_NANOS)
        }
        return -1
    }

    override fun close() = input.close()

    companion object {
        fun open(tun: ParcelFileDescriptor): LegacyTunReader? {
            if (Build.VERSION.SDK_INT != 18 || Build.BOARD != "C3ALFUS" ||
                !Build.DISPLAY.startsWith("06.03.08600")) return null
            try {
                LegacyTunPoll.ensureLoaded()
            } catch (error: LinkageError) {
                Log.w("DiPlay-UsbTiming", "TUN readiness unavailable; retaining legacy read", error)
                return null
            }
            // Only this worker closes the duplicate. Closing the original TUN cannot make its
            // descriptor number get reused underneath poll; running is checked every 100ms.
            val owned = ParcelFileDescriptor.dup(tun.fileDescriptor)
            return try {
                LegacyTunReader(owned).also { Log.i("DiPlay-UsbTiming", "TUN readiness enabled timeoutMs=100") }
            } catch (error: Exception) {
                owned.close()
                throw error
            }
        }
    }
}

internal object LegacyTunPoll {
    init { System.loadLibrary("legacy_tun_poll") }
    // Resolve the JNI method before publishing a reader; -1 never accesses a real descriptor.
    fun ensureLoaded() { readable(-1, 1) }
    external fun readable(fd: Int, timeoutMillis: Int): Int
}
