package com.shilapi.xcertplay.compat;

import java.io.IOException;
import java.io.File;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import org.junit.Test;
import static org.junit.Assert.*;

public class GeelyFiveGhzPreparationTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void previousProcessLeaseOrControllerLockBlocksEvenUnavailableFallback() throws Exception {
        File directory = temporary.newFolder("private");
        File lock = new File(temporary.getRoot(), "global.lock");
        GeelyFiveGhzPreparation.requireIdle(lock, directory);
        File oldLease = new File(directory, "prepare-0123456789abcdef0123456789abcdef.lease");
        assertTrue(oldLease.createNewFile());
        try { GeelyFiveGhzPreparation.requireIdle(lock, directory); fail(); } catch (IOException expected) { }
        assertTrue("unknown previous lease preserved", oldLease.exists());
        assertTrue(oldLease.delete());
        assertTrue(lock.mkdir());
        try { GeelyFiveGhzPreparation.requireIdle(lock, directory); fail(); } catch (IOException expected) { }
        assertTrue(lock.exists());
    }
    @Test public void onlyCompletionReceiptCanReleaseConnection() throws Exception {
        assertFalse(GeelyFiveGhzPreparation.hasCompletion(""));
        assertFalse(GeelyFiveGhzPreparation.hasCompletion("GEELY_FIVEGHZ_DONE:READY:149\nGEELY_FIVEGHZ_DONE:READY:149\n"));
        assertTrue(GeelyFiveGhzPreparation.hasCompletion("GEELY_FIVEGHZ_DONE:UNSAFE:expired\n"));
        assertEquals("READY:149", GeelyFiveGhzPreparation.completed("GEELY_FIVEGHZ_DONE:READY:149\n"));
        assertEquals("FALLBACK:6:switch_failed", GeelyFiveGhzPreparation.completed("GEELY_FIVEGHZ_DONE:FALLBACK:6:switch_failed\r\n"));
        for (String raw : new String[] {"READY:149", "", "GEELY_FIVEGHZ_DONE:READY:6", "GEELY_FIVEGHZ_DONE:UNSAFE:baseline",
                "GEELY_FIVEGHZ_DONE:READY:149\nGEELY_FIVEGHZ_DONE:READY:149"}) {
            try { GeelyFiveGhzPreparation.completed(raw); fail(raw); } catch (IOException expected) { }
        }
    }
    @Test public void commandHasOnlyFixedPrivateEntrypointAndValidatedArguments() throws Exception {
        String command = GeelyFiveGhzPreparation.command(GeelyFiveGhzHelper.DIRECTORY + "/helper.dex",
                "0123456789abcdef0123456789abcdef", "f29e8792-b717-4a74-a9ef-d36b0321865c", 123456);
        assertTrue(command.contains("com.shilapi.xcertplay.compat.GeelyFiveGhzHelper"));
        assertFalse(command.contains(" &"));
        assertTrue(command.length() < 900);
        try {
            GeelyFiveGhzPreparation.command("/tmp/helper.dex", "x;reboot", "boot", 1);
            fail();
        } catch (IOException expected) { }
    }
}
