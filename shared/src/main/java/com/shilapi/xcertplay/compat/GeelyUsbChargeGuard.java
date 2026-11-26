package com.shilapi.xcertplay.compat;

import android.content.Context;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Application owner of one H53 wired-session charging guard and its stop acknowledgement. */
public final class GeelyUsbChargeGuard implements Closeable {
    public interface FailureListener { void onFailure(IOException failure); }
    private static final String TAG = "GeelyUsbCharge";
    private static final Object OWNER_LOCK = new Object();
    private static final int START_TIMEOUT_MS = 8000;
    private static GeelyUsbChargeGuard owner;
    private final Context context;
    private final CountDownLatch startFinished = new CountDownLatch(1);
    private volatile boolean closing;
    private volatile boolean started;
    private volatile Thread heartbeat;
    private volatile LocalServerSocket startingServer;
    private volatile GeelyUsbChargeStartup startup;
    private volatile boolean released = true;

    public GeelyUsbChargeGuard(Context context) { this.context = context.getApplicationContext(); }

    public void start(final GeelyUsbIdentity identity, final FailureListener listener) throws IOException {
        if (!GeelyUsbRuntimeRecovery.isEnabled(context)) return;
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IOException("charge_guard_on_ui_thread");
        synchronized (this) {
            if (closing || started) throw new IOException("charge_guard_lifecycle");
            started = true;
        }
        LocalServerSocket server = null;
        LocalSocket socket = null;
        Thread deadline = null;
        try {
            claimOwner();
            final GeelyUsbFdHelper.Request request = new GeelyUsbFdHelper.Request(
                    "geely_usb_" + nonce(), nonce(), Process.myUid(), identity, 0);
            final File dex = new GeelyUsbFdBroker(context).prepareHelper();
            final GeelyUsbChargeStartup attempt = new GeelyUsbChargeStartup(
                    GeelyUsbChargeStartup.lease(request.nonce), SystemClock.elapsedRealtime() + START_TIMEOUT_MS);
            FileOutputStream lease = new FileOutputStream(attempt.lease);
            try { lease.write(request.nonce.getBytes(GeelyUsbFdHelper.UTF8)); }
            finally { lease.close(); }
            synchronized (this) {
                startup = attempt;
                if (closing) { attempt.cancel(); throw new IOException("charge_guard_cancelled"); }
            }
            server = new LocalServerSocket(request.socketName);
            startingServer = server;
            final LocalServerSocket pending = server;
            deadline = new Thread(new Runnable() {
                @Override public void run() {
                    try { Thread.sleep(Math.max(1, attempt.deadline - SystemClock.elapsedRealtime())); }
                    catch (InterruptedException completed) { return; }
                    attempt.cancel();
                    closeServer(pending);
                }
            }, "geely-charge-start-deadline");
            deadline.setDaemon(true);
            deadline.start();
            final AtomicReference<IOException> launchFailure = new AtomicReference<IOException>();
            Thread launcher = new Thread(new Runnable() {
                @Override public void run() {
                    try { new GeelyUsbOemBridge().startChargeGuard(dex, new File(dex.getParentFile(), "runtime"), request, attempt.deadline); }
                    catch (IOException failure) { launchFailure.set(failure); attempt.cancel(); closeServer(pending); }
                }
            }, "geely-charge-launch");
            launcher.setDaemon(true);
            launcher.start();
            try { socket = server.accept(); }
            catch (IOException failure) {
                if (launchFailure.get() != null) throw launchFailure.get();
                throw new IOException("charge_guard_start_timeout", failure);
            }
            attempt.attach(socket, SystemClock.elapsedRealtime());
            socket.setSoTimeout(GeelyUsbChargeHelper.SOCKET_TIMEOUT_MS);
            if (socket.getPeerCredentials().getUid() != 0) throw new IOException("charge_guard_peer_uid");
            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            DataInputStream input = new DataInputStream(GeelyUsbFdHelper.inputWithoutDescriptors(socket));
            released = false;
            GeelyUsbFdHelper.writeRequest(output, request);
            output.flush();
            if (input.read() != 1) throw failure(input, "charge_guard_not_armed");
            if (!request.matches(GeelyUsbFdHelper.readRequest(input, request.socketName, request.appUid)))
                throw new IOException("charge_guard_reply_identity");
            final LocalSocket connected = socket;
            Thread worker = new Thread(new Runnable() {
                @Override public void run() { keepAlive(connected, listener); }
            }, "geely-charge-heartbeat");
            worker.setDaemon(true);
            synchronized (this) {
                if (closing) throw new IOException("charge_guard_cancelled");
                attempt.handoff(SystemClock.elapsedRealtime());
                heartbeat = worker;
                socket = null;
                worker.start();
            }
            Log.i(TAG, "Wired charging guard verified device=" + identity.sysfsName);
        } finally {
            if (deadline != null) deadline.interrupt();
            GeelyUsbChargeStartup attempt = startup;
            if (attempt != null) {
                attempt.cancel();
                if (attempt.lease.exists() && !attempt.lease.delete()) Log.w(TAG, "Startup lease retained");
            }
            startingServer = null;
            closeServer(server);
            if (socket != null) try { socket.close(); } catch (IOException ignored) { }
            if (heartbeat == null) clearOwner();
            startFinished.countDown();
        }
    }

    private void claimOwner() throws IOException {
        GeelyUsbChargeGuard previous;
        synchronized (OWNER_LOCK) { previous = owner; }
        if (previous != null && previous != this) {
            if (!previous.closing || !previous.awaitReleased()) throw new IOException("charge_guard_busy");
        }
        synchronized (OWNER_LOCK) {
            if (owner != null && owner != this) throw new IOException("charge_guard_busy");
            if (closing) throw new IOException("charge_guard_cancelled");
            owner = this;
        }
    }

    private void keepAlive(LocalSocket socket, FailureListener listener) {
        IOException failure = null;
        try {
            DataInputStream input = new DataInputStream(GeelyUsbFdHelper.inputWithoutDescriptors(socket));
            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            while (!closing) {
                output.writeByte(1);
                output.flush();
                if (input.read() != 1) throw failure(input, "charge_guard_lost");
                try { Thread.sleep(1000); }
                catch (InterruptedException stopping) {
                    if (!closing) throw new IOException("charge_guard_interrupted", stopping);
                }
            }
            stopRoot(input, output);
        } catch (IOException error) {
            failure = error;
            Log.e(TAG, "Wired charging guard ended: " + error.getMessage(), error);
        } finally {
            try { socket.close(); } catch (IOException ignored) { }
            clearOwner();
        }
        if (failure != null && !closing && listener != null) listener.onFailure(failure);
    }

    private void stopRoot(DataInputStream input, DataOutputStream output) throws IOException {
        output.writeByte(0);
        output.flush();
        int status = input.read();
        if (status != 2) throw failure(input, "charge_guard_release_unconfirmed");
        released = true;
        Log.i(TAG, "Wired charging guard removal acknowledged");
    }

    private static IOException failure(DataInputStream input, String fallback) {
        try { return new IOException(fallback + ":" + input.readUTF()); }
        catch (IOException unreadable) { return new IOException(fallback, unreadable); }
    }

    /** UI-safe cancellation. The heartbeat worker performs STOP and waits for actual unmount. */
    @Override public void close() {
        synchronized (this) { closing = true; }
        GeelyUsbChargeStartup attempt = startup;
        if (attempt != null) attempt.cancel();
        closeServer(startingServer);
        Thread worker = heartbeat;
        if (worker != null) worker.interrupt();
    }

    /** Called only from teardown/USB workers, never from the UI thread. */
    public boolean awaitReleased() {
        if (!started) return true;
        long until = SystemClock.elapsedRealtime() + START_TIMEOUT_MS;
        try {
            if (!startFinished.await(START_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return false;
            Thread worker = heartbeat;
            if (worker == null) return released;
            long remaining = until - SystemClock.elapsedRealtime();
            if (remaining > 0) worker.join(remaining);
            return !worker.isAlive() && released;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void clearOwner() {
        synchronized (OWNER_LOCK) { if (owner == this) owner = null; }
    }

    static boolean preparationAllowed() {
        synchronized (OWNER_LOCK) { return owner == null; }
    }

    private static String nonce() { return UUID.randomUUID().toString().replace("-", ""); }

    private static void closeServer(LocalServerSocket server) {
        if (server != null) try { server.close(); } catch (IOException ignored) { }
    }
}
