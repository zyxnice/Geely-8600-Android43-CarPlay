package com.shilapi.xcertplay

import android.os.SystemClock
import android.util.Log

internal object UsbConnectionTiming {
    const val EXTRA_CLICK_NS = "com.shilapi.xcertplay.USB_CONNECT_CLICK_NS"
    private const val TAG = "DiPlayUsbTiming"

    fun record(event: String, clickNs: Long = 0L, generation: Int = 0) {
        val now = SystemClock.elapsedRealtimeNanos()
        val sinceClickMs = if (clickNs in 1..now) (now - clickNs) / 1_000_000 else -1L
        Log.i(TAG, "event=$event elapsedNs=$now clickNs=$clickNs sinceClickMs=$sinceClickMs generation=$generation")
    }
}
