package com.shilapi.xcertplay.network

import android.util.Log

/** Owned by ncm-ipv6-in; timings include scheduler delays and never retain packet contents. */
internal class NcmInboundTiming {
    private var started = System.nanoTime()
    private var count = 0L
    private var bytes = 0L
    private var receiveNs = 0L
    private var receiveMaxNs = 0L
    private var writeNs = 0L
    private var writeMaxNs = 0L
    private var otherNs = 0L
    private var otherMaxNs = 0L

    fun packet(length: Int, receiveElapsedNs: Long, writeElapsedNs: Long, otherElapsedNs: Long) {
        count++
        bytes += length
        receiveNs += receiveElapsedNs
        receiveMaxNs = maxOf(receiveMaxNs, receiveElapsedNs)
        writeNs += writeElapsedNs
        writeMaxNs = maxOf(writeMaxNs, writeElapsedNs)
        otherNs += otherElapsedNs
        otherMaxNs = maxOf(otherMaxNs, otherElapsedNs)
    }

    fun flush() {
        val now = System.nanoTime()
        if (now - started < 5_000_000_000L || count == 0L) return
        // receive includes waiting for USB data and parsing; write includes EAGAIN retries.
        runCatching {
            Log.i("DiPlay-UsbTiming", "NCM inbound windowMs=${(now - started) / 1_000_000} " +
                "packets=$count bytes=$bytes receiveUs=${receiveNs / count / 1000}/${receiveMaxNs / 1000} " +
                "tunWriteUs=${writeNs / count / 1000}/${writeMaxNs / 1000} " +
                "dispatchUs=${otherNs / count / 1000}/${otherMaxNs / 1000}")
        }
        started = now
        count = 0; bytes = 0
        receiveNs = 0; receiveMaxNs = 0
        writeNs = 0; writeMaxNs = 0
        otherNs = 0; otherMaxNs = 0
    }
}
