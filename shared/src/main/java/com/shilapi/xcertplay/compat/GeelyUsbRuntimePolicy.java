package com.shilapi.xcertplay.compat;

import java.io.IOException;

/** Fixed, reversible H53 runtime preparation. No persistent properties or arbitrary paths. */
public final class GeelyUsbRuntimePolicy {
    static final String HOST_CONFIG = "accessory,ncm";
    static final String ADB_CONFIG = "accessory,ncm,adb";
    // CDP permits wired data and charging; this target applies only to runtime preparation.
    static final String TARGET_CHARGING_MODE = "cdp";

    /** The always-present root-hub interface is not a downstream attachment. */
    static boolean occupiesOtgBus(String sysfsName) {
        return sysfsName.startsWith("1-") && !sysfsName.startsWith("1-0:");
    }

    interface Port {
        State read() throws Exception;
        void configuration(String value) throws Exception;
        void power(String value) throws Exception;
        void charging(String value) throws Exception;
        void awaitHost() throws Exception;
        void beginRollback();
        void awaitRestored(State original) throws Exception;
        void awaitPowerOff() throws Exception;
        void awaitRoleObservation() throws Exception;
        void awaitRoleSettled() throws Exception;
        boolean readPowered() throws Exception;
    }

    static final class State {
        final String config, appliedConfig, role, charging, power, fault;
        final boolean activeApple;
        final boolean busOccupied;
        // Non-null only for one directly attached 05ac:12a8 device in configuration 2.
        // Includes its enumeration number so a replacement cannot inherit the previous observation.
        final String bootRecoveryDevice;
        // busOccupied includes every downstream node on the OTG bus, even an incomplete or
        // non-Apple device. activeApple only describes the existing CarPlay configuration guard.
        State(String config, String appliedConfig, String role, String charging, String power, String fault,
                boolean activeApple, boolean busOccupied) {
            this(config, appliedConfig, role, charging, power, fault, activeApple, busOccupied, null);
        }
        State(String config, String appliedConfig, String role, String charging, String power, String fault,
                boolean activeApple, boolean busOccupied, String bootRecoveryDevice) {
            this.config = config; this.appliedConfig = appliedConfig; this.role = role; this.charging = charging;
            this.power = power; this.fault = fault; this.activeApple = activeApple;
            this.busOccupied = busOccupied;
            this.bootRecoveryDevice = bootRecoveryDevice;
        }
        boolean powered() { return isPowered(power); }
        boolean ready() { return "0".equals(role) && powered() && TARGET_CHARGING_MODE.equals(charging) && isHealthy(fault); }
    }

    /** Only the observed H53 pre-CarPlay boot state permits detaching an enumerated phone. */
    static boolean stalledBootPhone(State state) {
        return "-1".equals(state.role) && ADB_CONFIG.equals(state.config)
                && ADB_CONFIG.equals(state.appliedConfig) && "cdp".equals(state.charging)
                && state.powered() && isHealthy(state.fault) && state.busOccupied
                && !state.activeApple && state.bootRecoveryDevice != null;
    }

    /** Caller consumes a durable once-per-boot attempt before launching this operation. */
    static String recoverBootRole(Port port) throws Exception {
        State before = port.read();
        if (!stalledBootPhone(before)) throw new IOException("boot_role_state_not_eligible");
        // A normal transient role switch must have a chance to finish without intervention.
        port.awaitRoleObservation();
        State current = port.read();
        if (!stalledBootPhone(current) || !before.bootRecoveryDevice.equals(current.bootRecoveryDevice))
            throw new IOException("boot_role_state_changed");
        boolean powerChanged = false;
        try {
            powerChanged = true;
            port.power("off");
            if (port.readPowered()) throw new IOException("runtime_power_off_readback");
            port.awaitPowerOff();
            port.power("on");
            port.awaitRoleSettled();
            // Do not relax prepare's normal role checks. Recovery is successful only when
            // the kernel reports a real role and the existing preparation verifies readiness.
            prepare(port);
            return "boot-role-recovered";
        } catch (Exception failure) {
            port.beginRollback();
            try {
                if (powerChanged) {
                    port.power("on");
                    if (!port.readPowered()) throw new IOException("runtime_rollback_readback");
                }
            } catch (Exception rollback) { throw new IOException("runtime_rollback_failed", rollback); }
            throw failure;
        }
    }

    /** One caller-budgeted pulse after sustained empty initial discovery, never while a device is active. */
    static String recoverEmptyDiscovery(Port port) throws Exception {
        State before = port.read();
        if (before.busOccupied || before.activeApple) return "device-preserved";
        prepare(port);
        port.awaitRoleObservation();
        State current = port.read();
        if (!emptyRecoveryReady(current)) return "device-preserved";
        boolean chargingChanged = false;
        boolean powerChanged = false;
        try {
            chargingChanged = true;
            port.charging("sdp");
            State sdp = port.read();
            requireEmptyRecoveryState(sdp, true, "sdp");
            if (sdp.busOccupied || sdp.activeApple) {
                finishEmptyRecovery(port);
                return "enumeration-reset";
            }
            powerChanged = true;
            port.power("off");
            if (port.readPowered()) throw new IOException("empty_recovery_power_off");
            port.awaitPowerOff();
            requireEmptyRecoveryState(port.read(), false, "sdp");
            port.power("on");
            // Our off interval has ended. A later off belongs to a newer event,
            // and must not be undone by this attempt's rollback.
            powerChanged = false;
            // Preserve a newly established configuration 6. Initial discovery is
            // otherwise single-flight until this operation restores CDP and returns.
            State observed = port.read();
            requireEmptyRecoveryState(observed, true, "sdp");
            for (int poll = 0; poll < 10 && !observed.busOccupied; poll++) {
                port.awaitRoleObservation();
                observed = port.read();
                requireEmptyRecoveryState(observed, true, "sdp");
            }
            finishEmptyRecovery(port);
            return "enumeration-reset";
        } catch (Exception failure) {
            port.beginRollback();
            try {
                State state = port.read();
                // Do not override a new owner/configuration, mode change or hardware
                // fault merely to roll back. In particular a faulted port stays off.
                if (emptyRecoveryOwned(state)) {
                    if (powerChanged && !state.powered() && !state.busOccupied && !state.activeApple) {
                        port.power("on");
                        state = port.read();
                    }
                    if (chargingChanged && emptyRecoveryOwned(state) && state.powered()
                            && !state.busOccupied && !state.activeApple) {
                        port.charging(TARGET_CHARGING_MODE);
                        requireEmptyRecoveryState(port.read(), true, TARGET_CHARGING_MODE);
                    }
                }
            } catch (Exception rollback) { throw new IOException("empty_recovery_restore_failed", rollback); }
            throw failure;
        }
    }

    private static boolean emptyRecoveryReady(State state) {
        return state.ready() && HOST_CONFIG.equals(state.config) && HOST_CONFIG.equals(state.appliedConfig)
                && !state.busOccupied && !state.activeApple;
    }

    private static boolean emptyRecoveryOwned(State state) {
        return "0".equals(state.role) && HOST_CONFIG.equals(state.config)
                && HOST_CONFIG.equals(state.appliedConfig) && isHealthy(state.fault) && "sdp".equals(state.charging);
    }

    private static void requireEmptyRecoveryState(State state, boolean powered, String charging) throws IOException {
        if (!"0".equals(state.role) || !HOST_CONFIG.equals(state.config) || !HOST_CONFIG.equals(state.appliedConfig)
                || !isHealthy(state.fault) || (powered ? !state.powered() : !isPowerOff(state.power))
                || !charging.equals(state.charging))
            throw new IOException("empty_recovery_state_changed");
    }

    private static void finishEmptyRecovery(Port port) throws Exception {
        State state = port.read();
        requireEmptyRecoveryState(state, true, "sdp");
        // Configuration 2 is already a live USB enumeration. Changing SDP to
        // CDP here can remove it before the app sends the CarPlay request.
        // Leave every newly attached device's data mode intact, not only cfg6.
        if (state.busOccupied || state.activeApple) return;
        port.charging(TARGET_CHARGING_MODE);
        requireEmptyRecoveryState(port.read(), true, TARGET_CHARGING_MODE);
    }

    // H53 sysfs readback is descriptive text, not necessarily the value accepted by writes.
    // Keep exact matches: substring matching could accept a fault message containing "on".
    static boolean isPowered(String value) {
        return "on".equals(value) || "normal/on".equals(value) || "normal, power on".equals(value);
    }

    static boolean isPowerOff(String value) {
        return "off".equals(value) || "normal/off".equals(value) || "normal, power off".equals(value);
    }

    static boolean isHealthy(String value) {
        return "working fine".equals(value) || "working fine.".equals(value);
    }

    static boolean matches(int sdk, String board, String display, boolean optedIn) {
        return optedIn && sdk == 18 && "C3ALFUS".equals(board) && "06.03.08600.H53.00060".equals(display);
    }

    static String prepare(Port port) throws Exception {
        State before = port.read();
        // An already selected CarPlay device may belong to a live session: never reset it.
        if (before.activeApple && "0".equals(before.role)) return "active-preserved";
        validate(before);
        if (before.busOccupied && "0".equals(before.role) && before.powered()
                && ("sdp".equals(before.charging) || TARGET_CHARGING_MODE.equals(before.charging))) return "device-preserved";
        if (before.ready()) return "ready";
        boolean changedConfig = false, changedPower = false, changedCharging = false;
        try {
            if (!"0".equals(before.role) || !HOST_CONFIG.equals(before.config)) {
                changedConfig = true;
                port.configuration(HOST_CONFIG);
                port.awaitHost();
            }
            State host = port.read();
            if (!"0".equals(host.role) || !isHealthy(host.fault)) throw new IOException("host_not_ready");
            if (host.busOccupied && host.powered()
                    && ("sdp".equals(host.charging) || TARGET_CHARGING_MODE.equals(host.charging)))
                return "device-preserved";
            if (!host.powered()) { changedPower = true; port.power("on"); }
            if (!TARGET_CHARGING_MODE.equals(host.charging)) {
                changedCharging = true;
                port.charging(TARGET_CHARGING_MODE);
            }
            if (!port.read().ready()) throw new IOException("runtime_readback");
            return "prepared";
        } catch (Exception failure) {
            // Restore only writes owned by this attempt. A rollback failure remains visible.
            port.beginRollback();
            State rollbackState;
            try { rollbackState = port.read(); }
            catch (Exception unreadable) { throw new IOException("runtime_rollback_failed", unreadable); }
            // A new enumeration supersedes this attempt's configuration/mode
            // ownership. Restoring the older role, mode or power could detach it.
            if (rollbackState.busOccupied || rollbackState.activeApple)
                throw new IOException("runtime_rollback_device_preserved", failure);
            Exception rollbackFailure = null;
            try { if (changedCharging) port.charging(before.charging); }
            catch (Exception rollback) { rollbackFailure = rollback; }
            try { if (changedPower) port.power(before.powered() ? "on" : "off"); }
            catch (Exception rollback) { rollbackFailure = rollback; }
            try { if (changedConfig) port.configuration(before.config); }
            catch (Exception rollback) { rollbackFailure = rollback; }
            try {
                if (changedConfig) port.awaitRestored(before);
                State restored = port.read();
                if ((changedConfig && (!before.config.equals(restored.config) || !before.role.equals(restored.role)))
                        || (changedPower && before.powered() != restored.powered())
                        || (changedCharging && !before.charging.equals(restored.charging)))
                    throw new IOException("runtime_rollback_readback");
            } catch (Exception rollback) { rollbackFailure = rollback; }
            if (rollbackFailure != null) throw new IOException("runtime_rollback_failed", rollbackFailure);
            throw failure;
        }
    }

    private static void validate(State state) throws IOException {
        if (!HOST_CONFIG.equals(state.config) && !ADB_CONFIG.equals(state.config)) throw new IOException("unexpected_usb_config");
        if (!"0".equals(state.role) && !"1".equals(state.role)) throw new IOException("unexpected_usb_role");
        if (!"sdp".equals(state.charging) && !"cdp".equals(state.charging) && !"dcp".equals(state.charging))
            throw new IOException("unexpected_charging_mode");
        if (!state.powered() && !isPowerOff(state.power))
            throw new IOException("unexpected_power_state");
        if (!isHealthy(state.fault)) throw new IOException("otg_power_fault");
    }
}
