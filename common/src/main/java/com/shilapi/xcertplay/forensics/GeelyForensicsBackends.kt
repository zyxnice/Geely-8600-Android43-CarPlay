package com.shilapi.xcertplay.forensics

import android.content.Context
import com.shilapi.xcertplay.compat.GeelyForensicsBridge
import java.io.File

/**
 * Real privileged backends for the verified H53 head unit.
 *
 * [privileged] wraps the fixed forensics root helper ([GeelyForensicsBridge]); on any other platform,
 * without the OEM bridge or without the helper asset, the bridge reports `UNAVAILABLE:<reason>` and
 * every snapshot request returns that same text (recorded as DEGRADED, never as success).
 * [capture] (header-only packets) is provided by S7.
 */
class GeelyForensicsBackends(
    private val openBridge: (Context) -> Bridge = { BridgeAdapter(GeelyForensicsBridge.open(it)) },
) : PrivilegedBackends {
    /** Seam over [GeelyForensicsBridge] (Java, final) for host tests. */
    interface Bridge {
        fun status(): String
        fun snapshot(output: File, pid: Int, tids: IntArray, maxBytes: Long, timeoutMillis: Long): String
    }

    private class BridgeAdapter(private val bridge: GeelyForensicsBridge) : Bridge {
        override fun status(): String = bridge.status()
        override fun snapshot(output: File, pid: Int, tids: IntArray, maxBytes: Long, timeoutMillis: Long): String =
            bridge.snapshot(output, pid, tids, maxBytes, timeoutMillis)
    }

    override fun privileged(context: Context, store: ForensicsStore): PrivilegedEvidence {
        val bridge = openBridge(context)
        return object : PrivilegedEvidence {
            override fun status(): String = bridge.status()
            override fun snapshot(outputDirectory: File, pid: Int, tids: List<Int>, maxBytes: Long, deadlineMillis: Long): String =
                bridge.snapshot(outputDirectory, pid, tids.toIntArray(), maxBytes, deadlineMillis)
        }
    }

    override fun capture(context: Context, store: ForensicsStore): ManagedCapture? = null

    companion object {
        /** Module-owned program files (helper dex, its dalvik-cache, leases): counted, never deleted by the store. */
        fun privateDirectory(filesDir: File): File = File(filesDir, "geely-forensics")
    }
}
