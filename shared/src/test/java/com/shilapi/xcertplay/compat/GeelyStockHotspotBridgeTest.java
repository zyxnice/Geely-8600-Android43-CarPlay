package com.shilapi.xcertplay.compat;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

/** Binder scheduling contract only; this does not simulate successful vehicle writes. */
public class GeelyStockHotspotBridgeTest {
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void coldRuntimeCreatesCacheBeforeHelperVmStartsAndReentryPreservesIt() throws Exception {
        File runtime = temporary.newFolder("runtime");
        File cache = new File(runtime, "dalvik-cache");
        assertFalse(cache.exists());
        assertEquals(cache, GeelyStockHotspotBridge.prepareDalvikCache(runtime));
        assertTrue(cache.isDirectory());
        File compiled = new File(cache, "compiled.dex");
        assertTrue(compiled.createNewFile());
        assertEquals(cache, GeelyStockHotspotBridge.prepareDalvikCache(runtime));
        assertTrue(compiled.isFile());
    }

    @Test
    public void cacheFileCollisionIsRejectedWithoutRemovingEvidence() throws Exception {
        File runtime = temporary.newFolder("runtime-collision");
        File occupied = new File(runtime, "dalvik-cache");
        assertTrue(occupied.createNewFile());
        try {
            GeelyStockHotspotBridge.prepareDalvikCache(runtime);
            fail("file collision must refuse helper startup");
        } catch (IOException expected) {
            assertEquals("dalvik_cache", expected.getMessage());
        }
        assertTrue(occupied.isFile());
    }

    @Test
    public void runtimeAliasCannotCreateCache() throws Exception {
        File runtime = temporary.newFolder("runtime-alias");
        File aliased = new File(runtime, "../runtime-alias");
        try {
            GeelyStockHotspotBridge.prepareDalvikCache(aliased);
            fail("aliased private runtime must be rejected");
        } catch (IOException expected) {
            assertEquals("dalvik_cache_alias", expected.getMessage());
        }
        assertFalse(new File(runtime, "dalvik-cache").exists());
    }

    @Test
    public void interruptRevokesLeaseBeforeLateBinderMayArm() throws Exception {
        final File lease = temporary.newFile("request.lease");
        final File wouldWrite = new File(temporary.getRoot(), "late-write");
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicReference<Throwable> outcome = new AtomicReference<Throwable>();
        assertTrue(GeelyStockHotspotBridge.reserve());
        Thread caller = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    GeelyStockHotspotBridge.callOwned(new GeelyStockHotspotBridge.Transport() {
                        @Override public String execute(String command) throws IOException {
                            entered.countDown();
                            try {
                                if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("test_timeout");
                            } catch (InterruptedException failure) {
                                throw new IOException(failure);
                            }
                            if (lease.exists()) wouldWrite.createNewFile();
                            return "completed";
                        }
                    }, "fixed-command", lease, 5000L);
                } catch (Throwable failure) {
                    outcome.set(failure);
                }
            }
        });
        caller.start();
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        caller.interrupt();
        caller.join(2000L);
        assertFalse(caller.isAlive());
        assertTrue(outcome.get() instanceof InterruptedException);
        assertFalse(lease.exists());
        assertTrue(GeelyStockHotspotBridge.busy());
        assertFalse(GeelyStockHotspotBridge.reserve());
        release.countDown();
        awaitIdle();
        assertFalse(wouldWrite.exists());
    }

    @Test
    public void timeoutKeepsFlightReservedUntilBinderReallyReturns() throws Exception {
        final File lease = temporary.newFile("request-timeout.lease");
        final CountDownLatch release = new CountDownLatch(1);
        assertTrue(GeelyStockHotspotBridge.reserve());
        try {
            GeelyStockHotspotBridge.callOwned(new GeelyStockHotspotBridge.Transport() {
                @Override public String execute(String command) throws IOException {
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException failure) {
                        throw new IOException(failure);
                    }
                    return "complete";
                }
            }, "fixed-command", lease, 20L);
            fail("timeout expected");
        } catch (IOException expected) {
            assertEquals("writer_unconfirmed", expected.getMessage());
        }
        assertFalse(lease.exists());
        assertTrue(GeelyStockHotspotBridge.busy());
        assertFalse(GeelyStockHotspotBridge.reserve());
        release.countDown();
        awaitIdle();
    }

    @Test
    public void leaseRevocationDoesNotUndoAlreadyArmedLocalTransaction() throws Exception {
        final File lease = temporary.newFile("request-armed.lease");
        final AtomicBoolean durableArmed = new AtomicBoolean();
        final CountDownLatch armed = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final AtomicBoolean completed = new AtomicBoolean();
        assertTrue(GeelyStockHotspotBridge.reserve());
        Thread caller = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    GeelyStockHotspotBridge.callOwned(new GeelyStockHotspotBridge.Transport() {
                        @Override public String execute(String command) throws IOException {
                            durableArmed.set(lease.exists());
                            armed.countDown();
                            try {
                                finish.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException failure) {
                                throw new IOException(failure);
                            }
                            completed.set(durableArmed.get());
                            return "completed";
                        }
                    }, "fixed-command", lease, 5000L);
                } catch (Exception expected) {
                    // The caller disappears; the independently armed owner remains responsible.
                }
            }
        });
        caller.start();
        assertTrue(armed.await(2, TimeUnit.SECONDS));
        caller.interrupt();
        caller.join(2000L);
        assertFalse(lease.exists());
        finish.countDown();
        awaitIdle();
        assertTrue(completed.get());
    }

    private static void awaitIdle() throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (GeelyStockHotspotBridge.busy() && System.nanoTime() < end) Thread.sleep(5L);
        assertFalse(GeelyStockHotspotBridge.busy());
    }
}
