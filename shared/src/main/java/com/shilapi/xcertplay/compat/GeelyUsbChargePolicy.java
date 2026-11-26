package com.shilapi.xcertplay.compat;

import java.io.IOException;

/** Owns the lifetime of a read-only charging-mode cover for one H53 USB enumeration. */
public final class GeelyUsbChargePolicy {
    interface Port {
        void openActualMode() throws Exception;
        State readActual() throws Exception;
        void protect() throws Exception;
        void verifyProtection() throws Exception;
        void ready() throws Exception;
        boolean heartbeat() throws Exception;
        void acknowledge() throws Exception;
        void release() throws Exception;
    }

    /** Mode comes from the original sysfs FD opened before the path is covered. */
    static final class State {
        /** Kernel role readback, with 0 meaning Host on the selected H53 firmware. */
        final String role;
        /** Actual driver mode, cdp or sdp for a data-capable session; dcp is rejected. */
        final String charging;
        /** Original descriptive sysfs power text, interpreted by the existing runtime policy. */
        final String power;
        /** Original protection status text; only the known healthy values are accepted. */
        final String fault;
        /** True only after matching bus, device number, VID/PID and the complete descriptor hash. */
        final boolean sameEnumeration;
        /** Actual USB configuration number as sysfs text, required to be 6 while protected. */
        final String configuration;

        State(String role, String charging, String power, String fault,
                boolean sameEnumeration, String configuration) {
            this.role = role;
            this.charging = charging;
            this.power = power;
            this.fault = fault;
            this.sameEnumeration = sameEnumeration;
            this.configuration = configuration;
        }
    }

    static void requireActive(State state) throws IOException {
        if (!"0".equals(state.role)) throw new IOException("charge_guard_role");
        if (!isDataMode(state.charging)) throw new IOException("charge_guard_real_mode");
        if (!GeelyUsbRuntimePolicy.isPowered(state.power)) throw new IOException("charge_guard_power");
        if (!GeelyUsbRuntimePolicy.isHealthy(state.fault)) throw new IOException("charge_guard_fault");
        if (!state.sameEnumeration || !"6".equals(state.configuration))
            throw new IOException("charge_guard_enumeration");
    }

    static void run(Port port) throws Exception {
        try {
            port.openActualMode();
            State initial = port.readActual();
            requireActive(initial);
            port.protect();
            port.verifyProtection();
            requireUnchanged(port.readActual(), initial.charging);
            port.ready();
            while (port.heartbeat()) {
                requireUnchanged(port.readActual(), initial.charging);
                port.acknowledge();
            }
        } finally {
            port.release();
        }
    }

    static boolean isDataMode(String value) { return "cdp".equals(value) || "sdp".equals(value); }

    private static void requireUnchanged(State state, String expectedMode) throws IOException {
        requireActive(state);
        if (!expectedMode.equals(state.charging)) throw new IOException("charge_guard_real_mode");
    }
}
