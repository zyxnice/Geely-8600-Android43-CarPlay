package com.shilapi.xcertplay.compat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class GeelyUsbChargePolicyTest {
    @Test public void verifiesActualModeBeforeAndAfterCoverAndReleasesOnStop() throws Exception {
        Fake port = new Fake();
        GeelyUsbChargePolicy.run(port);
        assertEquals(Arrays.asList("actual", "read", "protect", "verify", "read", "ready",
                "heartbeat", "read", "ack", "heartbeat", "release"), port.calls);
    }

    @Test public void rejectsEveryUnsafeInitialStateBeforeInstallingCover() throws Exception {
        for (int field = 0; field < 6; field++) {
            Fake port = new Fake();
            port.state = invalid(field);
            try { GeelyUsbChargePolicy.run(port); fail("field=" + field); }
            catch (IOException expected) { assertTrue(expected.getMessage().startsWith("charge_guard_")); }
            assertFalse(port.calls.contains("protect"));
            assertEquals("release", port.calls.get(port.calls.size() - 1));
        }
    }

    @Test public void realModeChangeCannotBeHiddenByCdpCover() throws Exception {
        Fake port = new Fake();
        port.afterProtect = invalid(1);
        try { GeelyUsbChargePolicy.run(port); fail(); }
        catch (IOException expected) { assertEquals("charge_guard_real_mode", expected.getMessage()); }
        assertFalse(port.calls.contains("ready"));
        assertEquals("release", port.calls.get(port.calls.size() - 1));
    }

    @Test public void establishedSdpSessionKeepsItsExistingDataMode() throws Exception {
        Fake port = new Fake();
        port.state = new GeelyUsbChargePolicy.State("0", "sdp", "on", "working fine.", true, "6");
        GeelyUsbChargePolicy.run(port);
        assertTrue(port.calls.contains("ack"));
        assertEquals("release", port.calls.get(port.calls.size() - 1));
    }

    @Test public void switchingBetweenTwoDataModesStillReleasesTheGuard() throws Exception {
        Fake port = new Fake();
        port.afterProtect = new GeelyUsbChargePolicy.State("0", "sdp", "on", "working fine.", true, "6");
        try { GeelyUsbChargePolicy.run(port); fail(); }
        catch (IOException expected) { assertEquals("charge_guard_real_mode", expected.getMessage()); }
        assertFalse(port.calls.contains("ready"));
    }

    @Test public void disconnectDuringHeartbeatReleasesBeforeAnotherAck() throws Exception {
        Fake port = new Fake();
        port.afterReady = invalid(4);
        try { GeelyUsbChargePolicy.run(port); fail(); }
        catch (IOException expected) { assertEquals("charge_guard_enumeration", expected.getMessage()); }
        assertFalse(port.calls.contains("ack"));
        assertEquals("release", port.calls.get(port.calls.size() - 1));
    }

    @Test public void partiallyInstalledCoverAndUnreadableStateAreReleased() throws Exception {
        for (String operation : Arrays.asList("actual", "read", "protect", "verify", "ready", "heartbeat", "ack")) {
            Fake port = new Fake();
            port.failure = operation;
            try { GeelyUsbChargePolicy.run(port); fail(operation); }
            catch (IOException expected) { assertEquals(operation, expected.getMessage()); }
            assertEquals("release", port.calls.get(port.calls.size() - 1));
        }
    }

    private static GeelyUsbChargePolicy.State invalid(int field) {
        return new GeelyUsbChargePolicy.State(field == 0 ? "1" : "0", field == 1 ? "dcp" : "cdp",
                field == 2 ? "off" : "normal, power on", field == 3 ? "fault" : "working fine.",
                field != 4, field == 5 ? "2" : "6");
    }

    private static final class Fake implements GeelyUsbChargePolicy.Port {
        final List<String> calls = new ArrayList<>();
        GeelyUsbChargePolicy.State state = invalid(-1);
        GeelyUsbChargePolicy.State afterProtect;
        GeelyUsbChargePolicy.State afterReady;
        String failure;
        int beats;

        void call(String operation) throws IOException {
            calls.add(operation);
            if (operation.equals(failure)) throw new IOException(operation);
        }
        @Override public void openActualMode() throws IOException { call("actual"); }
        @Override public GeelyUsbChargePolicy.State readActual() throws IOException { call("read"); return state; }
        @Override public void protect() throws IOException {
            call("protect");
            if (afterProtect != null) state = afterProtect;
        }
        @Override public void verifyProtection() throws IOException { call("verify"); }
        @Override public void ready() throws IOException {
            call("ready");
            if (afterReady != null) state = afterReady;
        }
        @Override public boolean heartbeat() throws IOException { call("heartbeat"); return beats++ == 0; }
        @Override public void acknowledge() throws IOException { call("ack"); }
        @Override public void release() throws IOException { call("release"); }
    }
}
