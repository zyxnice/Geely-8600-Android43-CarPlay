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
 * [capture] runs the header-only capture helper through the same bridge ([GeelyPacketCapture]); where
 * the bridge is unusable it is a status-only object reporting the same reason.
 */
class GeelyForensicsBackends(
    private val openBridge: (Context) -> Bridge = { BridgeAdapter(GeelyForensicsBridge.open(it)) },
) : PrivilegedBackends {
    /** Seam over [GeelyForensicsBridge] (Java, final) for host tests. */
    interface Bridge {
        fun status(): String
        fun snapshot(output: File, pid: Int, tids: IntArray, maxBytes: Long, timeoutMillis: Long): String
        /** Capture launcher over the same bridge; [library] is the installed libdiplay_capture.so (root helper only). */
        fun captureLauncher(privateDirectory: File, library: String): GeelyPacketCapture.Launcher
        /** No OEM call of this process in flight (process-wide, across bridge instances). */
        fun writerIdle(): Boolean = GeelyForensicsBridge.flightIdle()
    }

    private class BridgeAdapter(private val bridge: GeelyForensicsBridge) : Bridge {
        override fun status(): String = bridge.status()
        override fun snapshot(output: File, pid: Int, tids: IntArray, maxBytes: Long, timeoutMillis: Long): String =
            bridge.snapshot(output, pid, tids, maxBytes, timeoutMillis)

        override fun captureLauncher(privateDirectory: File, library: String) = object : GeelyPacketCapture.Launcher {
            override fun newNonce(): String = GeelyForensicsBridge.CaptureLease.newNonce()
            override fun lease(nonce: String): GeelyPacketCapture.Lease = LeaseAdapter(GeelyForensicsBridge.CaptureLease(privateDirectory, nonce))
            override fun start(lease: GeelyPacketCapture.Lease, interfaceName: String, segmentBytes: Long, maxSegments: Int,
                controlPort: Int, lifetimeMillis: Long): String =
                bridge.startCapture((lease as LeaseAdapter).lease, interfaceName, segmentBytes, maxSegments, controlPort, library, lifetimeMillis)
            override fun alive(nonce: String): Boolean? = GeelyForensicsBridge.writerAlive(nonce)
        }
    }

    private class LeaseAdapter(val lease: GeelyForensicsBridge.CaptureLease) : GeelyPacketCapture.Lease {
        override fun renew() = lease.renew()
        override fun cancel() = lease.cancel()
    }

    /** Status-only capture for platforms/builds where the helper cannot run; never retries. */
    private class UnavailableCapture(private val reason: String) : ManagedCapture {
        override fun status() = reason
        override fun freeze(): List<File> = emptyList()
        override fun start() {}
        override fun heartbeat() {}
        override fun stop() {}
    }

    private val lock = Any()
    private var opened: Bridge? = null

    /** A bridge that cannot be used; every call reports [reason]. */
    private class Unusable(private val reason: String) : Bridge {
        override fun status() = reason
        override fun snapshot(output: File, pid: Int, tids: IntArray, maxBytes: Long, timeoutMillis: Long) = reason
        override fun captureLauncher(privateDirectory: File, library: String): GeelyPacketCapture.Launcher = error(reason)
    }

    /**
     * One bridge per backends instance (helper asset extracted once; the in-flight slot is process-wide).
     * The helper's program files (dex copy + temporary, VM cache, leases) are code, OUTSIDE the
     * diagnostic cap, but they must not break the partition floor: the asset is at most
     * [PROGRAM_AREA_MARGIN_BYTES]/3 (bridge limit 4 MiB) and the check reserves room for the installed
     * dex, its temporary copy and a VM cache of the same order. This is a floor margin, not a claimed
     * VM-cache bound; the real size is reported in the capabilities (programAreaBytes).
     */
    private fun bridge(context: Context, store: ForensicsStore): Bridge = synchronized(lock) {
        opened ?: run {
            val refusal = store.checkOutsideBudget(PROGRAM_AREA_MARGIN_BYTES)
            if (refusal != null) Unusable("UNAVAILABLE:program_area_$refusal") else openBridge(context)
        }.also { opened = it }
    }

    override fun privileged(context: Context, store: ForensicsStore): PrivilegedEvidence {
        val bridge = bridge(context, store)
        return object : PrivilegedEvidence {
            override fun status(): String = bridge.status()
            override fun snapshot(outputDirectory: File, pid: Int, tids: List<Int>, maxBytes: Long, deadlineMillis: Long): String =
                bridge.snapshot(outputDirectory, pid, tids.toIntArray(), maxBytes, deadlineMillis)
            override fun writerIdle(): Boolean = bridge.writerIdle()
            // The helper's command line carries the output path ".../helper/out-<hex>": search the hex.
            override fun writerAlive(token: String): Boolean? =
                token.removePrefix("out-").takeIf { Regex("[0-9a-f]{32}").matches(it) }?.let { GeelyForensicsBridge.writerAlive(it) }
        }
    }

    override fun writerAlive(token: String): Boolean? =
        token.removePrefix("out-").removePrefix("capture-").takeIf { Regex("[0-9a-f]{32}").matches(it) }?.let { GeelyForensicsBridge.writerAlive(it) }

    private var restoredCapture: List<GeelyPacketCapture.Leftover> = emptyList()

    /** Capture runs of an earlier process become debts before any allocation (handed to the capture later). */
    override fun restoreDebts(context: Context, store: ForensicsStore): List<String> {
        val restored = GeelyPacketCapture.restoreLeftovers(store, ::writerAlive)
        restoredCapture = restored.adopted
        return restored.log
    }

    override fun capture(context: Context, store: ForensicsStore): ManagedCapture {
        val bridge = bridge(context, store)
        val status = bridge.status()
        if (status != "OK") {
            // Restored capture debts stay outstanding (never released without evidence); report them.
            return UnavailableCapture(if (restoredCapture.isEmpty()) status else "$status;restored_capture_debts=${restoredCapture.size}")
        }
        val library = File(context.applicationInfo.nativeLibraryDir ?: "", "libdiplay_capture.so").path
        return GeelyPacketCapture(store, bridge.captureLauncher(privateDirectory(context.filesDir), library), leftovers = restoredCapture)
    }

    companion object {
        /** Floor check for the helper program area (3 x the 4 MiB asset limit), see [bridge]. */
        const val PROGRAM_AREA_MARGIN_BYTES = 12L * 1024 * 1024

        /** Module-owned program files (helper dex, its dalvik-cache, leases): code, not diagnostic data. */
        fun privateDirectory(filesDir: File): File = File(filesDir, "geely-forensics")
    }
}
