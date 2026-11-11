package com.shilapi.xcertplay.transport;

import android.util.Log;

/** Pump-thread-owned diagnostics; no payloads and no work on the consuming thread. */
final class UsbReadTiming {
    static final int RESUBMIT_GAP = 0;
    static final int QUEUE_CALL = 1;
    static final int COMPLETION_WAIT = 2;
    static final int COPY_AND_DELIVER = 3;
    private static final String[] NAMES = {"resubmitGap", "queueCall", "completionObserved", "copyAndDeliver"};
    private final long[] counts = new long[4];
    private final long[] totals = new long[4];
    private final long[] maxima = new long[4];
    private final int endpoint;
    private long started = System.nanoTime();
    private long bytes;
    private int maximumDepth;

    UsbReadTiming(int endpoint) {
        this.endpoint = endpoint;
    }

    void record(int stage, long nanos) {
        if (nanos < 0) return;
        counts[stage]++;
        totals[stage] += nanos;
        maxima[stage] = Math.max(maxima[stage], nanos);
    }

    void delivered(int length, int depth) {
        bytes += length;
        maximumDepth = Math.max(maximumDepth, depth);
    }

    /** Called after submitting the next request so formatting does not extend an idle USB gap. */
    void flush() {
        long now = System.nanoTime();
        if (now - started < 5_000_000_000L) return;
        StringBuilder line = new StringBuilder(256);
        line.append("USB timing endpoint=").append(endpoint)
            .append(" windowMs=").append((now - started) / 1_000_000L)
            .append(" bytes=").append(bytes).append(" maxObservedQueued=").append(maximumDepth);
        for (int i = 0; i < counts.length; i++) {
            line.append(' ').append(NAMES[i]).append("Us=")
                .append(counts[i] == 0 ? 0 : totals[i] / counts[i] / 1000L)
                .append('/').append(maxima[i] / 1000L).append(" n=").append(counts[i]);
            counts[i] = totals[i] = maxima[i] = 0;
        }
        // Diagnostics must never terminate a working transport.
        try { Log.i("DiPlay-UsbTiming", line.toString()); } catch (RuntimeException ignored) { }
        started = now;
        bytes = 0;
        maximumDepth = 0;
    }
}
