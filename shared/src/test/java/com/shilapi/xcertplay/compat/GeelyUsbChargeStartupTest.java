package com.shilapi.xcertplay.compat;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class GeelyUsbChargeStartupTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void cancellationAfterAcceptClosesSocketAndRevokesLease() throws Exception {
        File lease = temporary.newFile();
        GeelyUsbChargeStartup startup = new GeelyUsbChargeStartup(lease, 100);
        Socket socket = new Socket();
        startup.attach(socket, 1);
        startup.cancel();
        assertTrue(socket.closed);
        assertFalse(lease.exists());
        rejectsHandoff(startup, 2);
    }

    @Test public void readyAtOrAfterDeadlineCannotTransferSocket() throws Exception {
        for (long now : new long[] {100, 101}) {
            GeelyUsbChargeStartup startup = new GeelyUsbChargeStartup(temporary.newFile(), 100);
            Socket socket = new Socket();
            startup.attach(socket, 99);
            rejectsHandoff(startup, now);
            startup.cancel();
            assertTrue(socket.closed);
        }
    }

    @Test public void acceptAfterCancellationImmediatelyClosesSocket() throws Exception {
        GeelyUsbChargeStartup startup = new GeelyUsbChargeStartup(temporary.newFile(), 100);
        startup.cancel();
        Socket socket = new Socket();
        try { startup.attach(socket, 1); fail(); } catch (IOException expected) { }
        assertTrue(socket.closed);
    }

    @Test public void concurrentReadyAndCancelHaveExactlyOneSocketOwner() throws Exception {
        for (int iteration = 0; iteration < 40; iteration++) {
            final GeelyUsbChargeStartup startup = new GeelyUsbChargeStartup(temporary.newFile(), 100);
            final Socket socket = new Socket();
            startup.attach(socket, 1);
            final CountDownLatch ready = new CountDownLatch(1);
            final AtomicBoolean transferred = new AtomicBoolean();
            Thread worker = new Thread(new Runnable() {
                @Override public void run() {
                    try { ready.await(); startup.handoff(2); transferred.set(true); }
                    catch (IOException expectedCancellation) { }
                    catch (InterruptedException failure) { throw new AssertionError(failure); }
                }
            });
            worker.start();
            ready.countDown();
            startup.cancel();
            worker.join(2000);
            assertFalse(worker.isAlive());
            assertEquals(!transferred.get(), socket.closed);
            if (transferred.get()) socket.close();
        }
    }

    @Test public void rootRejectsExpiredFutureOrRevokedStartupLease() throws Exception {
        GeelyUsbChargeStartup.requireLease(1, 8001, true);
        for (long deadline : new long[] {1, 0, 8002}) {
            try { GeelyUsbChargeStartup.requireLease(1, deadline, true); fail(); }
            catch (IOException expected) { assertEquals("charge_start_expired", expected.getMessage()); }
        }
        try { GeelyUsbChargeStartup.requireLease(1, 2, false); fail(); }
        catch (IOException expected) { assertEquals("charge_start_cancelled", expected.getMessage()); }
    }

    private static void rejectsHandoff(GeelyUsbChargeStartup startup, long now) throws Exception {
        try { startup.handoff(now); fail(); } catch (IOException expected) { }
    }

    private static final class Socket implements Closeable {
        volatile boolean closed;
        @Override public void close() { closed = true; }
    }
}
