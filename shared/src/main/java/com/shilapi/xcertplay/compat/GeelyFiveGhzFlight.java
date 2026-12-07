package com.shilapi.xcertplay.compat;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Owns an OEM writer across cancellation and runtime generations; never queues another writer. */
final class GeelyFiveGhzFlight {
    interface Transport { String execute() throws IOException; }
    interface Clock { long now(); }
    private final AtomicBoolean active = new AtomicBoolean();

    boolean acquire() { return active.compareAndSet(false, true); }
    void undispatched() { active.set(false); }

    String call(final Transport transport, GeelyFiveGhzPreparation.Cancellation cancellation,
            Clock clock, long deadline, final File lease) throws IOException {
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<Object> result = new AtomicReference<Object>();
        Thread worker = new Thread(new Runnable() {
            @Override public void run() {
                try { result.set(transport.execute()); }
                catch (Throwable failure) { result.set(failure); }
                finally {
                    lease.delete();
                    Object value = result.get();
                    // Binder return/error alone does not prove the root process has exited.
                    if (value instanceof String && GeelyFiveGhzPreparation.hasCompletion((String) value)) active.set(false);
                    done.countDown();
                }
            }
        }, "geely-fiveghz-prepare");
        worker.setDaemon(true);
        try { worker.start(); }
        catch (RuntimeException failure) { active.set(false); lease.delete(); throw failure; }
        try {
            while (!done.await(50L, TimeUnit.MILLISECONDS)) {
                if (cancellation.cancelled()) throw new IOException("fiveghz_cancelled");
                if (clock.now() >= deadline) throw new IOException("fiveghz_writer_unconfirmed");
            }
            if (cancellation.cancelled()) throw new IOException("fiveghz_cancelled");
            Object value = result.get();
            if (!(value instanceof String)) throw new IOException("fiveghz_writer_unconfirmed");
            return GeelyFiveGhzPreparation.completed((String) value);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("fiveghz_cancelled", interrupted);
        } finally { lease.delete(); }
    }
}
