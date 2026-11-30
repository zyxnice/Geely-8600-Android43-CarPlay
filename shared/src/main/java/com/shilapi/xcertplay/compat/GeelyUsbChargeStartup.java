package com.shilapi.xcertplay.compat;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;

/** Serializes cancellation and the transfer of the startup socket to the session worker. */
final class GeelyUsbChargeStartup {
    static final int TIMEOUT_MS = 8000;
    final File lease;
    final long deadline;
    private Closeable pending;
    private boolean cancelled;
    private boolean transferred;

    GeelyUsbChargeStartup(File lease, long deadline) {
        this.lease = lease;
        this.deadline = deadline;
    }

    synchronized void attach(Closeable socket, long now) throws IOException {
        try { requireLive(now); }
        catch (IOException failure) { socket.close(); throw failure; }
        pending = socket;
    }

    synchronized void handoff(long now) throws IOException {
        requireLive(now);
        if (pending == null) throw new IOException("charge_guard_socket_absent");
        transferred = true;
        pending = null;
    }

    synchronized void cancel() {
        if (transferred) return;
        cancelled = true;
        // Revocation also covers a root child that has not connected to the socket yet.
        if (lease.exists()) lease.delete();
        if (pending != null) {
            try { pending.close(); } catch (IOException ignored) { }
            pending = null;
        }
    }

    private void requireLive(long now) throws IOException {
        if (cancelled || transferred || now >= deadline) throw new IOException("charge_guard_start_cancelled");
    }

    static File lease(String nonce) throws IOException {
        if (nonce == null || !nonce.matches("[a-f0-9]{32}")) throw new IOException("charge_start_nonce");
        File file = new File(GeelyUsbChargeMounts.DIRECTORY, "charge-start-" + nonce + ".lease");
        if (!file.getCanonicalFile().equals(file)) throw new IOException("charge_start_path");
        return file;
    }

    static void requireLease(long now, long deadline, boolean valid) throws IOException {
        if (now >= deadline || deadline - now > TIMEOUT_MS) throw new IOException("charge_start_expired");
        if (!valid) throw new IOException("charge_start_cancelled");
    }
}
