package com.shilapi.xcertplay.compat;

import org.junit.Test;
import java.io.IOException;
import java.util.Properties;
import static org.junit.Assert.*;

public class GeelyStockHotspotPolicyTest {
    private static final String BOOT = "01234567-89ab-cdef-0123-456789abcdef";
    private Properties fields(String hash, String phase, String rf) {
        Properties p = new Properties();
        p.setProperty("disk", hash);
        p.setProperty("phase", phase);
        p.setProperty("rf", rf);
        p.setProperty("boot", BOOT);
        p.setProperty("ap", "1");
        p.setProperty("up", "1");
        p.setProperty("canEnable", "1");
        p.setProperty("canRestore", "1");
        return p;
    }
    @Test
    public void realLegacy40MHzChanspec() {
        GeelyStockHotspotPolicy.Snapshot s = GeelyStockHotspotPolicy.classify(fields(GeelyStockHotspotPatch.FIVE_GHZ, "committed", "149l (0xd897)"));
        assertEquals(GeelyStockHotspotPolicy.State.ACTIVE, s.state);
        assertEquals(149, s.actualPrimary);
        assertEquals(40, s.widthMhz);
        assertFalse(s.canEnable);
        assertTrue(s.canRestore);
    }
    @Test
    public void radioOffIsNotUnknownFirmwareAndRestoreRemainsAvailable() {
        Properties p = fields(GeelyStockHotspotPatch.FIVE_GHZ, "committed", "149l (0xd897)");
        p.setProperty("up", "0");
        GeelyStockHotspotPolicy.Snapshot s = GeelyStockHotspotPolicy.classify(p);
        assertEquals(GeelyStockHotspotPolicy.State.RF_UNKNOWN, s.state);
        assertTrue(s.canRestore);
    }
    @Test
    public void sameBootPendingBothDirections() {
        for (String hash : new String[] {GeelyStockHotspotPatch.ORIGINAL,GeelyStockHotspotPatch.FIVE_GHZ}) {
            Properties p = fields(hash, "awaiting-boot", "");
            p.setProperty("install", BOOT);
            GeelyStockHotspotPolicy.Snapshot s = GeelyStockHotspotPolicy.classify(p);
            assertEquals(GeelyStockHotspotPolicy.State.PENDING_REBOOT, s.state);
            assertFalse(s.canEnable);
        }
    }
    @Test
    public void restoredMayEnableAgain() {
        GeelyStockHotspotPolicy.Snapshot s = GeelyStockHotspotPolicy.classify(fields(GeelyStockHotspotPatch.ORIGINAL, "manual-restored", "6 (0x1006)"));
        assertEquals(GeelyStockHotspotPolicy.State.STOCK, s.state);
        assertTrue(s.canEnable);
        assertFalse(s.canRestore);
    }
    @Test
    public void failedRestoreNeverEnablesAnotherWriter() {
        GeelyStockHotspotPolicy.Snapshot s = GeelyStockHotspotPolicy.classify(fields(GeelyStockHotspotPatch.FIVE_GHZ, "restore-failed", "149l (0xd897)"));
        assertEquals(GeelyStockHotspotPolicy.State.RECOVERY_REQUIRED, s.state);
        assertFalse(s.canEnable);
        assertFalse(s.canRestore);
    }
    @Test
    public void unknownPhaseAndHashFailClosed() {
        assertEquals(GeelyStockHotspotPolicy.State.RECOVERY_REQUIRED,GeelyStockHotspotPolicy.classify(fields(GeelyStockHotspotPatch.FIVE_GHZ, "foreign", "")).state);
        assertEquals(GeelyStockHotspotPolicy.State.UNSUPPORTED,GeelyStockHotspotPolicy.classify(fields("unknown", "committed", "149l (0xd897)")).state);
    }
    @Test
    public void completeFrameRequired() {
        assertEquals(GeelyStockHotspotPolicy.State.UNSUPPORTED,GeelyStockHotspotPolicy.parse("disk="+GeelyStockHotspotPatch.FIVE_GHZ).state);
        assertEquals(GeelyStockHotspotPolicy.State.UNSUPPORTED,GeelyStockHotspotPolicy.parse("H53_STOCK5G_BEGIN\ndisk=x").state);
    }
    @Test
    public void invalidInputDoesNotMutateBuffer() {
        byte[] input = new byte[GeelyStockHotspotPatch.SIZE];
        input[0] = 37;
        try {
            GeelyStockHotspotPatch.transform(input, true);
            fail();
        } catch (IOException expected) {
            assertEquals("unknown_netd", expected.getMessage());
        }
        assertEquals(37, input[0]);
    }
    @Test
    public void requestStrictActionAndDeadline() throws Exception {
        String[] args = {"enable", "10036", "123", "0123456789abcdef0123456789abcdef",BOOT, "25000"};
        GeelyStockHotspotPolicy.request(args, 1);
        args[0] = "enable;reboot";
        try {
            GeelyStockHotspotPolicy.request(args, 1);
            fail();
        } catch (IOException expected) {
            assertEquals("unknown_action", expected.getMessage());
        }
        args[0] = "enable";
        args[5] = "50000";
        try {
            GeelyStockHotspotPolicy.request(args, 1);
            fail();
        } catch (IOException expected) {
            assertEquals("expired", expected.getMessage());
        }
    }
    @Test
    public void exactFirmwareGate() {
        assertTrue(GeelyStockHotspotPolicy.platform(18, "C3ALFUS", "06.03.08600.H53.00060"));
        assertFalse(GeelyStockHotspotPolicy.platform(19, "C3ALFUS", "06.03.08600.H53.00060"));
    }
    @Test
    public void interruptedOwnedTransactionHasExplicitFactoryRecovery() {
        Properties p = fields(GeelyStockHotspotPatch.ORIGINAL, "preparing", "");
        p.setProperty("install", "11234567-89ab-cdef-0123-456789abcdef");
        p.setProperty("recoverable", "1");
        GeelyStockHotspotPolicy.Snapshot s = GeelyStockHotspotPolicy.classify(p);
        assertEquals(GeelyStockHotspotPolicy.State.RECOVERY_REQUIRED, s.state);
        assertTrue(s.canRestore);
        assertFalse(s.canEnable);
    }
    @Test
    public void terminalMetadataWithWrappedHookRequiresExplicitRestart() {
        Properties p = fields(GeelyStockHotspotPatch.FIVE_GHZ, "committed", "149l (0xd897)");
        p.setProperty("finalizing", "1");
        p.setProperty("canReboot", "1");
        GeelyStockHotspotPolicy.Snapshot s = GeelyStockHotspotPolicy.classify(p);
        assertEquals(GeelyStockHotspotPolicy.State.PENDING_REBOOT, s.state);
        assertTrue(s.canReboot);
    }
    @Test
    public void legacyDiskRadioMismatchDoesNotInventRebootCapability() {
        GeelyStockHotspotPolicy.Snapshot s = GeelyStockHotspotPolicy.classify(
                fields(GeelyStockHotspotPatch.FIVE_GHZ, "committed", "6 (0x1006)"));
        assertEquals(GeelyStockHotspotPolicy.State.PENDING_REBOOT, s.state);
        assertFalse(s.canReboot);
    }
    @Test
    public void rootCapabilityFailureDoesNotOfferAnImpossibleRestore() {
        Properties p = fields(GeelyStockHotspotPatch.FIVE_GHZ, "committed", "149l (0xd897)");
        p.setProperty("canRestore", "0");
        GeelyStockHotspotPolicy.Snapshot s = GeelyStockHotspotPolicy.classify(p);
        assertEquals(GeelyStockHotspotPolicy.State.ACTIVE, s.state);
        assertFalse(s.canRestore);
    }
}
