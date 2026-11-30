package com.shilapi.xcertplay.compat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;

/** Reaps each mount child before the caller can verify cleanup or release the singleton. */
final class GeelyUsbChargeCommand {
    static void run(final java.lang.Process child, long timeoutMs) throws Exception {
        final AtomicReference<Exception> error = new AtomicReference<Exception>();
        Thread waiter = new Thread(new Runnable() {
            @Override public void run() {
                boolean interrupted = false;
                try {
                    ByteArrayOutputStream text = new ByteArrayOutputStream();
                    byte[] buffer = new byte[1024];
                    int count;
                    while ((count = child.getInputStream().read(buffer)) != -1) {
                        if (text.size() + count > 8192) throw new IOException("charge_mount_output_limit");
                        text.write(buffer, 0, count);
                    }
                    if (child.waitFor() != 0)
                        throw new IOException("charge_mount_command:" + text.toString("UTF-8"));
                } catch (Exception failure) {
                    error.set(failure);
                    child.destroy();
                } finally {
                    // destroy() is asynchronous. Even on timeout/read failure, do not
                    // let a late mount outlive cleanup and create a cover afterwards.
                    for (;;) {
                        try { child.waitFor(); break; }
                        catch (InterruptedException stopping) { interrupted = true; child.destroy(); }
                    }
                    try { child.getInputStream().close(); } catch (IOException ignored) { }
                    try { child.getErrorStream().close(); } catch (IOException ignored) { }
                    try { child.getOutputStream().close(); } catch (IOException ignored) { }
                    if (interrupted) Thread.currentThread().interrupt();
                }
            }
        }, "geely-charge-mount");
        waiter.setDaemon(true);
        waiter.start();
        boolean interrupted = false;
        boolean timedOut = false;
        try { waiter.join(timeoutMs); timedOut = waiter.isAlive(); }
        catch (InterruptedException stopping) { interrupted = true; }
        if (timedOut || interrupted) {
            child.destroy();
            // A kernel-stuck child keeps this root owner occupied; releasing the
            // singleton early would permit an unowned, delayed mount operation.
            while (waiter.isAlive()) {
                try { waiter.join(); }
                catch (InterruptedException stopping) { interrupted = true; child.destroy(); }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedException("charge_mount_interrupted");
        }
        if (timedOut) throw new IOException("charge_mount_timeout");
        if (error.get() != null) throw error.get();
    }
}
