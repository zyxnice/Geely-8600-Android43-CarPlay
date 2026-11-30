package com.shilapi.xcertplay.compat;

import org.junit.Test;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import static org.junit.Assert.*;

public final class GeelyUsbRuntimePolicyTest {
    @Test public void newWiredPreparationUsesSdpInsteadOfCdp() throws Exception {
        Fake port = new Fake();
        GeelyUsbRuntimePolicy.prepare(port);
        assertEquals("sdp", port.charge);
        assertFalse(port.calls.contains("charge:cdp"));
    }

    @Test public void emptyHostSdpIsReadyWithoutChangingItsMode() throws Exception {
        Fake port = readyPort(); port.charge = "sdp";
        assertEquals("ready", GeelyUsbRuntimePolicy.prepare(port));
        assertTrue(port.calls.isEmpty());
    }

    @Test public void cdpCarPlayArrivingDuringHostWaitIsNeverConverted() throws Exception {
        Fake port = new Fake(); port.charge = "cdp"; port.power = "on";
        port.activeDuringHost = true;
        assertEquals("active-preserved", GeelyUsbRuntimePolicy.prepare(port));
        assertEquals("[config:accessory,ncm, host]", port.calls.toString());
        assertEquals("cdp", port.charge);
    }

    @Test public void unidentifiedCdpEnumerationIsNeverConverted() throws Exception {
        for (boolean duringHost : new boolean[] {false, true}) {
            Fake port = readyPort(); port.charge = "cdp";
            if (duringHost) {
                port.config = "accessory,ncm,adb"; port.role = "1"; port.attachDuringHost = true;
            } else {
                port.occupied = true;
            }
            assertEquals("device-preserved", GeelyUsbRuntimePolicy.prepare(port));
            assertFalse(port.calls.contains("charge:sdp"));
            assertEquals("cdp", port.charge);
        }
    }

    @Test public void identifiedPreCarPlayPhoneCanMoveFromCdpToSdp() throws Exception {
        Fake port = readyPort(); port.charge = "cdp"; port.occupied = true; port.bootDevice = "1-1:2";
        assertEquals("prepared", GeelyUsbRuntimePolicy.prepare(port));
        assertEquals("[charge:sdp]", port.calls.toString());
        assertEquals("sdp", port.charge);
    }

    @Test public void stalledBootPhoneRecoversPowerThenUsesNormalPreparation() throws Exception {
        Fake port = stalledBootPort(); port.topologyDisappearsOnPowerOff = true;
        assertEquals("boot-role-recovered", GeelyUsbRuntimePolicy.recoverBootRole(port));
        assertEquals("[observe, power:off, discharge, power:on, settle, config:accessory,ncm, host, charge:sdp]",
                port.calls.toString());
        assertTrue(port.read().ready());
    }

    @Test public void bootRecoveryDoesNotRelaxNormalPreparation() throws Exception {
        Fake port = stalledBootPort();
        try { GeelyUsbRuntimePolicy.prepare(port); fail(); }
        catch (IOException expected) { assertEquals("unexpected_usb_role", expected.getMessage()); }
        assertTrue(port.calls.isEmpty());
    }

    @Test public void bootRecoveryRejectsEveryUnverifiedStateWithoutWrites() throws Exception {
        for (int scenario = 0; scenario < 9; scenario++) {
            Fake port = stalledBootPort();
            if (scenario == 0) port.active = true;
            if (scenario == 1) port.bootDevice = null;
            if (scenario == 2) port.role = "0";
            if (scenario == 3) port.config = "accessory,ncm";
            if (scenario == 4) port.charge = "sdp";
            if (scenario == 5) port.power = "off";
            if (scenario == 6) port.fault = "overcurrent";
            if (scenario == 7) port.occupied = false;
            if (scenario == 8) port.appliedOverride = "accessory,ncm";
            try { GeelyUsbRuntimePolicy.recoverBootRole(port); fail("scenario=" + scenario); }
            catch (IOException expected) { assertEquals("boot_role_state_not_eligible", expected.getMessage()); }
            assertTrue(port.calls.isEmpty());
        }
    }

    @Test public void phoneChangeOrNaturalRoleCompletionPreventsBootPowerCycle() throws Exception {
        for (int change = 1; change <= 3; change++) {
            Fake port = stalledBootPort(); port.changeDuringObservation = change;
            try { GeelyUsbRuntimePolicy.recoverBootRole(port); fail(); }
            catch (IOException expected) { assertEquals("boot_role_state_changed", expected.getMessage()); }
            assertEquals("[observe]", port.calls.toString());
        }
    }

    @Test public void bootRoleStillBusyRestoresPowerWithoutForcingMode() throws Exception {
        Fake port = stalledBootPort(); port.roleStaysBusy = true;
        try { GeelyUsbRuntimePolicy.recoverBootRole(port); fail(); }
        catch (IOException expected) { assertEquals("boot_role_still_busy", expected.getMessage()); }
        assertEquals("[observe, power:off, discharge, power:on, settle, power:on]", port.calls.toString());
        assertEquals("-1", port.role);
        assertTrue(port.read().powered());
    }

    @Test public void cancelledBootRecoveryRestoresSupplyAndDoesNotPrepare() throws Exception {
        Fake port = stalledBootPort(); port.cancelDuringDischarge = true;
        try { GeelyUsbRuntimePolicy.recoverBootRole(port); fail(); }
        catch (IOException expected) { assertEquals("runtime_cancelled", expected.getMessage()); }
        assertEquals("[observe, power:off, discharge, power:on]", port.calls.toString());
        assertTrue(port.read().powered());
    }

    @Test public void ignoredBootPowerOffNeverClaimsRecovery() throws Exception {
        Fake port = stalledBootPort(); port.ignorePowerOff = true;
        try { GeelyUsbRuntimePolicy.recoverBootRole(port); fail(); }
        catch (IOException expected) { assertEquals("runtime_power_off_readback", expected.getMessage()); }
        assertEquals("[observe, power:off, power:on]", port.calls.toString());
    }

    @Test public void failedBootSupplyRestoreRemainsExplicit() throws Exception {
        Fake port = stalledBootPort(); port.failPowerOn = true;
        try { GeelyUsbRuntimePolicy.recoverBootRole(port); fail(); }
        catch (IOException expected) { assertEquals("runtime_rollback_failed", expected.getMessage()); }
    }

    private static Fake stalledBootPort() {
        Fake port = new Fake();
        port.role = "-1"; port.charge = "cdp"; port.power = "normal, power on";
        port.occupied = true; port.bootDevice = "1-1:2";
        return port;
    }

    @Test public void rootHubInterfaceDoesNotBlockEmptyOtgRecovery() {
        assertFalse(GeelyUsbRuntimePolicy.occupiesOtgBus("1-0:1.0"));
        assertFalse(GeelyUsbRuntimePolicy.occupiesOtgBus("usb1"));
        assertFalse(GeelyUsbRuntimePolicy.occupiesOtgBus("2-1"));
        assertTrue(GeelyUsbRuntimePolicy.occupiesOtgBus("1-1"));
        assertTrue(GeelyUsbRuntimePolicy.occupiesOtgBus("1-1:1.0"));
        assertTrue(GeelyUsbRuntimePolicy.occupiesOtgBus("1-1.2"));
    }
    @Test public void emptyBusPowerCycleIsNoLongerAnAcceptedHelperOperation() {
        assertTrue(GeelyUsbRuntimeHelper.validOperation("prepare"));
        assertTrue(GeelyUsbRuntimeHelper.validOperation("recover-boot-role"));
        assertFalse(GeelyUsbRuntimeHelper.validOperation("recover-enumeration"));
    }

    private static Fake readyPort() {
        Fake port = new Fake();
        port.config = "accessory,ncm"; port.role = "0"; port.charge = "sdp"; port.power = "on";
        return port;
    }

    @Test public void actualH53SysfsTextPreparesAndThenStaysReady() throws Exception {
        Fake port = new Fake();
        port.power = "normal, power on"; port.fault = "working fine."; port.charge = "cdp";
        assertEquals("prepared", GeelyUsbRuntimePolicy.prepare(port));
        assertEquals("[config:accessory,ncm, host, charge:sdp]", port.calls.toString());
        port.calls.clear();
        assertEquals("ready", GeelyUsbRuntimePolicy.prepare(port));
        assertTrue(port.calls.isEmpty());
    }

    @Test public void descriptiveFaultsAreNotAcceptedBySubstring() throws Exception {
        assertFalse(GeelyUsbRuntimePolicy.isPowered("abnormal, power on"));
        assertFalse(GeelyUsbRuntimePolicy.isHealthy("not working fine."));
        Fake port = new Fake(); port.power = "normal, power on"; port.fault = "overcurrent";
        try { GeelyUsbRuntimePolicy.prepare(port); fail("fault accepted"); }
        catch (IOException expected) { assertEquals("otg_power_fault", expected.getMessage()); }
        assertTrue(port.calls.isEmpty());
    }

    @Test public void coldBootRestoresHostPowerAndSdpWithoutPersistence() throws Exception {
        Fake port = new Fake();
        assertEquals("prepared", GeelyUsbRuntimePolicy.prepare(port));
        assertTrue(port.read().ready());
        assertEquals("config:accessory,ncm,host,power:on,charge:sdp", String.join(",", port.calls));
    }
    @Test public void healthyHostSdpIsReadyWithoutAnyWrites() throws Exception {
        Fake port = readyPort();
        assertEquals("ready", GeelyUsbRuntimePolicy.prepare(port));
        assertTrue(port.calls.isEmpty());
    }
    @Test public void existingHostCdpChangesOnlyChargingToSdp() throws Exception {
        Fake port = readyPort(); port.charge = "cdp";
        assertEquals("prepared", GeelyUsbRuntimePolicy.prepare(port));
        assertEquals("[charge:sdp]", port.calls.toString());
        assertTrue(port.read().ready());
    }
    @Test public void phoneArrivingDuringHostPreparationKeepsItsSdpMode() throws Exception {
        Fake port = new Fake();
        port.charge = "sdp"; port.power = "on"; port.attachDuringHost = true;
        assertEquals("device-preserved", GeelyUsbRuntimePolicy.prepare(port));
        assertEquals("[config:accessory,ncm, host]", port.calls.toString());
        assertEquals("sdp", port.charge);
    }
    @Test public void rollbackDoesNotRestoreDcpOverANewlyArrivedSdpDevice() throws Exception {
        Fake port = readyPort();
        port.charge = "dcp"; port.attachDuringCharge = true; port.cancelDuringCharge = true;
        try { GeelyUsbRuntimePolicy.prepare(port); fail(); }
        catch (IOException expected) { assertEquals("runtime_rollback_device_preserved", expected.getMessage()); }
        assertEquals("[charge:sdp]", port.calls.toString());
        assertEquals("sdp", port.charge);
    }
    @Test public void failedSdpReadbackRestoresOriginalCdpWithoutChangingRoleOrPower() throws Exception {
        Fake port = readyPort(); port.charge = "cdp"; port.ignoreTarget = true;
        try { GeelyUsbRuntimePolicy.prepare(port); fail(); }
        catch (IOException expected) { assertEquals("runtime_readback", expected.getMessage()); }
        assertEquals("[charge:sdp, charge:cdp]", port.calls.toString());
        assertEquals("cdp", port.charge);
        assertEquals("0", port.role);
        assertEquals("on", port.power);
    }
    @Test public void stableWaitingDoesNotRewriteNodes() throws Exception {
        Fake port = new Fake(); GeelyUsbRuntimePolicy.prepare(port); port.calls.clear();
        assertEquals("ready", GeelyUsbRuntimePolicy.prepare(port));
        assertTrue(port.calls.isEmpty());
    }
    @Test public void oemChargingReversionOnlyRepairsCharging() throws Exception {
        Fake port = new Fake(); GeelyUsbRuntimePolicy.prepare(port); port.calls.clear(); port.charge = "dcp";
        GeelyUsbRuntimePolicy.prepare(port);
        assertEquals("[charge:sdp]", port.calls.toString());
    }
    @Test public void selectedCarPlayDeviceIsNeverReset() throws Exception {
        Fake port = new Fake(); port.role = "0"; port.active = true;
        assertEquals("active-preserved", GeelyUsbRuntimePolicy.prepare(port));
        assertTrue(port.calls.isEmpty());
    }
    @Test public void overcurrentAndUnknownStateAreRejectedBeforeWrites() throws Exception {
        for (int scenario = 0; scenario < 4; scenario++) {
            Fake port = new Fake();
            if (scenario == 0) port.fault = "overcurrent";
            if (scenario == 1) port.config = "mtp,adb";
            if (scenario == 2) port.role = "unknown";
            if (scenario == 3) port.power = "fault/off";
            try { GeelyUsbRuntimePolicy.prepare(port); fail("unsafe state accepted"); } catch (IOException expected) { }
            assertTrue(port.calls.isEmpty());
        }
    }
    @Test public void failedHostTransitionRestoresOnlyConfiguration() throws Exception {
        Fake port = new Fake(); port.hostFails = true;
        try { GeelyUsbRuntimePolicy.prepare(port); fail(); } catch (IOException expected) { }
        assertEquals("accessory,ncm,adb", port.config);
        assertEquals("[config:accessory,ncm, host, config:accessory,ncm,adb]", port.calls.toString());
    }
    @Test public void failedReadbackRestoresAllOwnedWrites() throws Exception {
        Fake port = new Fake(); port.ignoreTarget = true;
        try { GeelyUsbRuntimePolicy.prepare(port); fail(); } catch (IOException expected) { }
        assertEquals("accessory,ncm,adb", port.config); assertEquals("dcp", port.charge); assertEquals("off", port.power);
        assertEquals("1", port.role);
    }
    @Test public void platformGuardIsExactAndOptIn() {
        assertTrue(GeelyUsbRuntimePolicy.matches(18, "C3ALFUS", "06.03.08600.H53.00060", true));
        assertFalse(GeelyUsbRuntimePolicy.matches(19, "C3ALFUS", "06.03.08600.H53.00060", true));
        assertFalse(GeelyUsbRuntimePolicy.matches(18, "C3ALFUS", "06.03.08600.H53.00061", true));
        assertFalse(GeelyUsbRuntimePolicy.matches(18, "C3ALFUS", "06.03.08600.H53.00060", false));
        assertFalse(GeelyUsbRuntimePolicy.matches(18, "other", "06.03.08600.H53.00060", true));
    }

    @Test public void cancellationDuringHostWaitPreventsForwardPowerAndChargeWrites() throws Exception {
        Fake port = new Fake(); port.cancelDuringWait = true;
        try { GeelyUsbRuntimePolicy.prepare(port); fail(); } catch (IOException expected) { }
        assertEquals("[config:accessory,ncm, host, config:accessory,ncm,adb]", port.calls.toString());
        assertEquals("accessory,ncm,adb", port.config);
    }
    @Test public void rollbackContinuesAfterItsFirstWriteFails() throws Exception {
        Fake port = new Fake(); port.ignoreTarget = true; port.failChargeRollback = true;
        try { GeelyUsbRuntimePolicy.prepare(port); fail(); }
        catch (IOException expected) { assertEquals("runtime_rollback_failed", expected.getMessage()); }
        assertEquals("off", port.power); assertEquals("accessory,ncm,adb", port.config);
    }
    @Test public void expiredOrRevokedLeaseAllowsOnlyBoundedRollback() throws Exception {
        java.io.File lease = java.io.File.createTempFile("geely-runtime-", ".lease");
        String nonce = "0123456789abcdef0123456789abcdef";
        try {
            java.io.FileOutputStream output = new java.io.FileOutputStream(lease);
            output.write(nonce.getBytes("US-ASCII")); output.close();
            GeelyUsbRuntimeHelper.verifyLease(lease, nonce, 100, 200, false);
            try { GeelyUsbRuntimeHelper.verifyLease(lease, nonce, 201, 200, false); fail(); }
            catch (IOException expected) { assertEquals("runtime_expired", expected.getMessage()); }
            assertTrue(lease.delete());
            try { GeelyUsbRuntimeHelper.verifyLease(lease, nonce, 101, 200, false); fail(); }
            catch (IOException expected) { assertEquals("runtime_cancelled", expected.getMessage()); }
            GeelyUsbRuntimeHelper.verifyLease(lease, nonce, 201, 200, true);
            try { GeelyUsbRuntimeHelper.verifyLease(lease, nonce, 1700, 200, true); fail(); }
            catch (IOException expected) { assertEquals("runtime_expired", expected.getMessage()); }
        } finally { lease.delete(); }
    }
    @Test public void restoredPropertyWithWrongRoleIsNotSuccessfulRollback() throws Exception {
        Fake port = new Fake(); port.ignoreTarget = true; port.ignoreRoleRestore = true;
        try { GeelyUsbRuntimePolicy.prepare(port); fail(); }
        catch (IOException expected) { assertEquals("runtime_rollback_failed", expected.getMessage()); }
        assertEquals("accessory,ncm,adb", port.config); assertEquals("0", port.role);
    }
    @Test public void cancelledPreparationRemainsPendingUntilRollbackCompletes() throws Exception {
        java.lang.reflect.Field pending = GeelyUsbRuntimeRecovery.class.getDeclaredField("inFlight");
        pending.setAccessible(true);
        Object previous = pending.get(null);
        java.util.concurrent.FutureTask<String> rollback = new java.util.concurrent.FutureTask<>(() -> "rolled-back");
        try {
            pending.set(null, rollback);
            assertTrue(GeelyUsbRuntimeRecovery.operationPending());
            rollback.run();
            assertFalse(GeelyUsbRuntimeRecovery.operationPending());
        } finally { pending.set(null, previous); }
    }

    private static final class Fake implements GeelyUsbRuntimePolicy.Port {
        String config = "accessory,ncm,adb", role = "1", charge = "dcp", power = "off", fault = "working fine";
        boolean active, hostFails, ignoreTarget, cancelDuringWait, cancelled, rollback, failChargeRollback, ignoreRoleRestore;
        boolean occupied, cancelDuringDischarge, ignorePowerOff, failPowerOn;
        boolean attachDuringHost, attachDuringCharge, cancelDuringCharge, activeDuringHost;
        boolean roleStaysBusy;
        boolean topologyDisappearsOnPowerOff;
        String bootDevice, appliedOverride;
        int changeDuringObservation;
        List<String> calls = new ArrayList<>();
        public GeelyUsbRuntimePolicy.State read() throws IOException {
            if (cancelled && !rollback) throw new IOException("runtime_cancelled");
            if (topologyDisappearsOnPowerOff && "off".equals(power)) throw new IOException("device_removed");
            String applied = appliedOverride != null ? appliedOverride : config;
            return new GeelyUsbRuntimePolicy.State(config, applied,
                    role, charge, power, fault, active, occupied || active, bootDevice);
        }
        public boolean readPowered() { return GeelyUsbRuntimePolicy.isPowered(power); }
        public void awaitRoleObservation() {
            calls.add("observe");
            if (changeDuringObservation == 1) bootDevice = "1-1:3";
            if (changeDuringObservation == 2) role = "0";
            if (changeDuringObservation == 3) active = true;
        }
        public void awaitRoleSettled() throws IOException {
            calls.add("settle");
            if (roleStaysBusy) throw new IOException("boot_role_still_busy");
            role = "1";
        }
        public void configuration(String value) { calls.add("config:" + value); config = value; }
        public void power(String value) throws IOException {
            calls.add("power:" + value);
            if (failPowerOn && "on".equals(value)) throw new IOException("power_on_failed");
            if (!ignorePowerOff || !"off".equals(value)) power = value;
        }
        public void awaitPowerOff() throws IOException {
            calls.add("discharge");
            if (cancelDuringDischarge) { cancelled = true; throw new IOException("runtime_cancelled"); }
        }
        public void charging(String value) throws IOException {
            calls.add("charge:" + value);
            if (rollback && failChargeRollback) throw new IOException("restore_charge_failed");
            if (!ignoreTarget || !value.equals("sdp")) charge = value;
            if (!rollback && attachDuringCharge) { occupied = true; charge = "sdp"; }
            if (!rollback && cancelDuringCharge) cancelled = true;
        }
        public void awaitHost() throws IOException {
            calls.add("host"); if (hostFails) throw new IOException("host_timeout"); role = "0";
            if (cancelDuringWait) cancelled = true;
            if (attachDuringHost) occupied = true;
            if (activeDuringHost) active = true;
        }
        public void beginRollback() { rollback = true; }
        public void awaitRestored(GeelyUsbRuntimePolicy.State original) {
            if (!ignoreRoleRestore) role = original.role;
        }
    }
}
