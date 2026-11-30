package com.shilapi.xcertplay.compat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class GeelyUsbEmptyRecoveryTest {
    @Test public void unsuccessfulEmptyDiscoveryStillRemainsSdpAndNeverEnablesCdp() throws Exception {
        Fake port = new Fake(); port.arrivalAtObservation = Integer.MAX_VALUE;
        GeelyUsbRuntimePolicy.recoverEmptyDiscovery(port);
        assertEquals("sdp", port.charging);
        assertFalse(port.writes.contains("cdp"));
    }

    @Test public void newlyEnumeratedPhoneKeepsSdpUntilCarPlaySelectsItsConfiguration() throws Exception {
        Fake port = new Fake();
        assertEquals("enumeration-reset", GeelyUsbRuntimePolicy.recoverEmptyDiscovery(port));
        assertEquals(Arrays.asList("sdp", "off", "settle", "on"), port.writes);
        assertEquals("sdp", port.charging);
        assertTrue(port.powered);
        assertTrue(port.device);
    }

    @Test public void existingDevicesAndActiveCarPlayArePreserved() throws Exception {
        for (boolean active : new boolean[] {false, true}) {
            Fake port = new Fake();
            port.device = true;
            port.active = active;
            assertEquals("device-preserved", GeelyUsbRuntimePolicy.recoverEmptyDiscovery(port));
            assertTrue(port.writes.isEmpty());
        }
    }

    @Test public void laterPreparationPreservesAnEnumeratedPhoneStillInSdp() throws Exception {
        Fake port = new Fake();
        port.device = true;
        port.charging = "sdp";
        assertEquals("device-preserved", GeelyUsbRuntimePolicy.prepare(port));
        assertTrue(port.writes.isEmpty());
        assertEquals("sdp", port.charging);
    }

    @Test public void deviceAppearingDuringSecondObservationPreventsPulse() throws Exception {
        Fake port = new Fake();
        port.arrivalAtObservation = 1;
        assertEquals("device-preserved", GeelyUsbRuntimePolicy.recoverEmptyDiscovery(port));
        assertEquals(Arrays.asList("sdp"), port.writes);
    }

    @Test public void missingDeviceDoesNotCauseAnUnboundedWait() throws Exception {
        Fake port = new Fake();
        port.arrivalAtObservation = Integer.MAX_VALUE;
        assertEquals("enumeration-reset", GeelyUsbRuntimePolicy.recoverEmptyDiscovery(port));
        assertEquals(11, port.observations);
        assertEquals("sdp", port.charging);
        assertTrue(port.powered);
    }

    @Test public void failureAfterPowerOffRestoresOwnedPowerAndMode() throws Exception {
        Fake port = new Fake();
        port.failSettle = true;
        try { GeelyUsbRuntimePolicy.recoverEmptyDiscovery(port); fail(); }
        catch (IOException expected) { assertEquals("settle_failed", expected.getMessage()); }
        assertTrue(port.powered);
        assertEquals("sdp", port.charging);
        assertTrue(port.rollback);
    }

    @Test public void faultPreventsAnyRecoveryWrite() throws Exception {
        Fake port = new Fake();
        port.fault = "overcurrent";
        try { GeelyUsbRuntimePolicy.recoverEmptyDiscovery(port); fail(); }
        catch (IOException expected) { assertEquals("otg_power_fault", expected.getMessage()); }
        assertTrue(port.writes.isEmpty());
    }

    @Test public void faultDuringPowerOffDoesNotTurnPowerBackOn() throws Exception {
        Fake port = new Fake();
        port.faultDuringSettle = true;
        rejectsChangedState(port);
        assertFalse(port.powered);
        assertFalse(port.writes.contains("on"));
        assertEquals("sdp", port.charging);
    }

    @Test public void roleConfigPowerAndFaultDriftDuringObservationStopFurtherModeWrites() throws Exception {
        for (String drift : new String[] {"role", "config", "power", "fault"}) {
            Fake port = new Fake();
            port.drift = drift;
            rejectsChangedState(port);
            assertEquals(Arrays.asList("sdp", "off", "settle", "on"), port.writes);
            assertEquals("sdp", port.charging);
        }
    }

    @Test public void activeCarPlayAppearingAfterPulseRetainsItsDataMode() throws Exception {
        Fake port = new Fake();
        port.activeOnArrival = true;
        assertEquals("enumeration-reset", GeelyUsbRuntimePolicy.recoverEmptyDiscovery(port));
        assertEquals("sdp", port.charging);
        assertEquals(Arrays.asList("sdp", "off", "settle", "on"), port.writes);
    }

    @Test public void failedInitialSdpReadbackIsNotReportedAsRecoverySuccess() throws Exception {
        Fake port = new Fake();
        port.arrivalAtObservation = Integer.MAX_VALUE;
        port.rejectSdp = true;
        try { GeelyUsbRuntimePolicy.recoverEmptyDiscovery(port); fail(); }
        catch (IOException expected) { assertEquals("runtime_readback", expected.getMessage()); }
    }

    private static void rejectsChangedState(Fake port) throws Exception {
        try { GeelyUsbRuntimePolicy.recoverEmptyDiscovery(port); fail(); }
        catch (IOException expected) { assertTrue(expected.getMessage().startsWith("empty_recovery_")); }
    }

    private static final class Fake implements GeelyUsbRuntimePolicy.Port {
        final List<String> writes = new ArrayList<>();
        String config = "accessory,ncm";
        String charging = "cdp";
        String fault = "working fine.";
        String role = "0";
        String drift;
        boolean powered = true;
        boolean device;
        boolean active;
        boolean rollback;
        boolean failSettle;
        boolean faultDuringSettle;
        boolean activeOnArrival;
        boolean rejectSdp;
        int observations;
        int arrivalAtObservation = 3;

        @Override public GeelyUsbRuntimePolicy.State read() {
            return new GeelyUsbRuntimePolicy.State(config, config, role, charging,
                    powered ? "normal, power on" : "normal, power off", fault, active, device);
        }
        @Override public void configuration(String value) { config = value; writes.add(value); }
        @Override public void power(String value) { powered = "on".equals(value); writes.add(value); }
        @Override public void charging(String value) { if (!rejectSdp || !"sdp".equals(value)) charging = value; writes.add(value); }
        @Override public void awaitHost() { }
        @Override public void beginRollback() { rollback = true; }
        @Override public void awaitRestored(GeelyUsbRuntimePolicy.State original) { }
        @Override public void awaitPowerOff() throws IOException {
            writes.add("settle");
            if (failSettle) throw new IOException("settle_failed");
            if (faultDuringSettle) fault = "overcurrent";
        }
        @Override public void awaitRoleObservation() {
            if (++observations == arrivalAtObservation) { device = true; active = activeOnArrival; }
            if (observations == 2) {
                if ("role".equals(drift)) role = "1";
                if ("config".equals(drift)) config = "accessory,ncm,adb";
                if ("power".equals(drift)) powered = false;
                if ("fault".equals(drift)) fault = "overcurrent";
            }
        }
        @Override public void awaitRoleSettled() { }
        @Override public boolean readPowered() { return powered; }
    }
}
