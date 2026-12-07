package com.shilapi.xcertplay.compat;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/** Real Java workers/latches; tests transport ownership, not simulated RF success. */
public class GeelyFiveGhzFlightTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private final GeelyFiveGhzFlight.Clock clock = () -> System.nanoTime() / 1_000_000L;

    @Test public void cancellationRevokesLeaseButDoesNotReleaseHungWriter() throws Exception {
        GeelyFiveGhzFlight flight = new GeelyFiveGhzFlight();
        File lease = temporary.newFile();
        CountDownLatch entered = new CountDownLatch(1), finish = new CountDownLatch(1), returned = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicReference<Throwable> unexpected = new AtomicReference<>();
        assertTrue(flight.acquire());
        Thread caller = new Thread(() -> {
            try {
                flight.call(() -> {
                    entered.countDown();
                    try { if (!finish.await(3, TimeUnit.SECONDS)) throw new IOException("test_timeout"); }
                    catch (InterruptedException error) { throw new IOException(error); }
                    return "GEELY_FIVEGHZ_DONE:UNSAFE:cancelled\n";
                }, cancelled::get, clock, clock.now() + 3000, lease);
                fail("cancelled caller returned success");
            } catch (IOException expected) { }
            catch (Throwable failure) { unexpected.set(failure); }
            finally { returned.countDown(); }
        });
        caller.start();
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        cancelled.set(true);
        assertTrue(returned.await(2, TimeUnit.SECONDS));
        assertNull(unexpected.get());
        assertFalse(lease.exists());
        assertFalse(flight.acquire());
        finish.countDown();
        long deadline = clock.now() + 2000;
        boolean acquired = false;
        while (!acquired && clock.now() < deadline) { acquired = flight.acquire(); if (!acquired) Thread.sleep(10); }
        assertTrue("only completion releases writer", acquired);
    }

    @Test public void binderErrorAndMissingReceiptRemainBusy() throws Exception {
        for (boolean throwError : new boolean[] {false, true}) {
            GeelyFiveGhzFlight flight = new GeelyFiveGhzFlight();
            File lease = temporary.newFile();
            assertTrue(flight.acquire());
            try {
                flight.call(() -> { if (throwError) throw new IOException("binder"); return ""; },
                        () -> false, clock, clock.now() + 1000, lease);
                fail();
            } catch (IOException expected) { }
            assertFalse(flight.acquire());
            assertFalse(lease.exists());
        }
    }

    @Test public void timeoutNeverQueuesAnotherWriter() throws Exception {
        GeelyFiveGhzFlight flight = new GeelyFiveGhzFlight();
        File lease = temporary.newFile();
        CountDownLatch finish = new CountDownLatch(1);
        assertTrue(flight.acquire());
        try {
            flight.call(() -> {
                try { finish.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                return "GEELY_FIVEGHZ_DONE:UNSAFE:expired\n";
            }, () -> false, clock, clock.now() + 60, lease);
            fail();
        } catch (IOException expected) {
            assertEquals("fiveghz_writer_unconfirmed", expected.getMessage());
        } finally {
            assertFalse(flight.acquire());
            finish.countDown();
        }
        assertFalse(lease.exists());
    }
}
