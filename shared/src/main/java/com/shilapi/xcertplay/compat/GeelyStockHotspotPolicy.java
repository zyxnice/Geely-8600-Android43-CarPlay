package com.shilapi.xcertplay.compat;

import java.io.IOException;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Fixed maintenance protocol and disk/boot/RF state; preferences are never evidence of success. */
public final class GeelyStockHotspotPolicy {
    public static final String PACKAGE = "com.shihab.diplay.repair1.geely8600";
    public static final String PRIVATE = "/data/data/" + PACKAGE + "/files/geely-stock-hotspot";
    public static final String ROOT = "/data/local/geely-stock5g-20261208";
    public static final long WINDOW_MS = 25000L;
    static final Pattern NONCE = Pattern.compile("[0-9a-f]{32}");
    static final Pattern BOOT = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    public enum Action {
        STATUS("status"), ENABLE("enable"), RESTORE("restore"), REBOOT("reboot");
        final String wire;
        Action(String wire) { this.wire = wire; }
    }

    public enum State {
        STOCK, PENDING_REBOOT, ACTIVE, RF_UNKNOWN, UNSUPPORTED, BUSY, ROLLED_BACK, RECOVERY_REQUIRED
    }

    private GeelyStockHotspotPolicy() { }

    public static boolean platform(int sdk, String board, String display) {
        return sdk == 18 && "C3ALFUS".equals(board) && "06.03.08600.H53.00060".equals(display);
    }

    static Action action(String value) throws IOException {
        for (Action action : Action.values()) if (action.wire.equals(value)) return action;
        throw new IOException("unknown_action");
    }

    static void request(String[] args, long now) throws IOException {
        if (args == null || args.length != 6) throw new IOException("arguments");
        action(args[0]);
        if (!args[1].matches("1[0-9]{4}") || !args[2].matches("[1-9][0-9]{0,8}"))
            throw new IOException("caller");
        if (!NONCE.matcher(args[3]).matches() || !BOOT.matcher(args[4]).matches())
            throw new IOException("identity");
        if (!args[5].matches("[0-9]{1,16}")) throw new IOException("deadline");
        long deadline = Long.parseLong(args[5]);
        if (deadline <= now || deadline - now > WINDOW_MS) throw new IOException("expired");
    }

    /** An immutable snapshot. actualPrimary/width are known only while the AP and radio are up. */
    public static final class Snapshot {
        /** State derived from verified disk/transaction/RF fields; never read from preferences. */
        public final State state;
        /** Exact netd SHA-256, or empty when no supported file version was verified. */
        public final String diskHash;
        /** Root phase: none/preparing/armed/awaiting-boot/recovering/committed/manual-restored/
         * rolled-back/restore-failed/aborted-before-install; empty if unavailable, unknown phases refuse writes. */
        public final String phase;
        /** Actual primary RF channel; zero means the active AP/radio could not be verified. */
        public final int actualPrimary;
        /** Actual RF bandwidth in MHz (20/40); zero means unknown, not a configured default. */
        public final int widthMhz;
        /** True only when the on-disk file equals the exact 5GHz candidate, not proof of active RF. */
        public final boolean fiveGhzWritten;
        /** Whether a new 5GHz trial may be offered; the helper still revalidates before writing. */
        public final boolean canEnable;
        /** Whether verified version/recovery facts permit offering the fixed factory restore action. */
        public final boolean canRestore;
        /** True only for a root-verified pending reboot capability; a disk/RF mismatch alone is insufficient. */
        public final boolean canReboot;
        /** Stable diagnostic reason code, empty on a verified normal state; not user-facing copy. */
        public final String reason;

        private Snapshot(State state, String hash, String phase, int primary, int width, String reason) {
            this(state, hash, phase, primary, width, reason, false);
        }

        private Snapshot(State state, String hash, String phase, int primary, int width, String reason, boolean recoveryAllowed) {
            this(state, hash, phase, primary, width, reason, recoveryAllowed, false);
        }

        private Snapshot(State state, String hash, String phase, int primary, int width, String reason,
                boolean recoveryAllowed, boolean rebootAllowed) {
            this.state = state;
            this.diskHash = hash;
            this.phase = phase;
            actualPrimary = primary;
            widthMhz = width;
            fiveGhzWritten = GeelyStockHotspotPatch.FIVE_GHZ.equals(hash);
            boolean idle = state != State.BUSY && state != State.UNSUPPORTED && state != State.RECOVERY_REQUIRED;
            canEnable = idle && state != State.PENDING_REBOOT && !fiveGhzWritten;
            canRestore = (idle && fiveGhzWritten) || (state == State.RECOVERY_REQUIRED && recoveryAllowed);
            canReboot = state == State.PENDING_REBOOT && rebootAllowed;
            this.reason = reason;
        }

        private Snapshot(Snapshot value, Properties fields) {
            state = value.state;
            diskHash = value.diskHash;
            phase = value.phase;
            actualPrimary = value.actualPrimary;
            widthMhz = value.widthMhz;
            fiveGhzWritten = value.fiveGhzWritten;
            canEnable = value.canEnable && "1".equals(fields.getProperty("canEnable"));
            canRestore = value.canRestore && "1".equals(fields.getProperty("canRestore"));
            canReboot = value.canReboot;
            reason = value.reason;
        }

        public static Snapshot unavailable(String reason) {
            return new Snapshot(State.UNSUPPORTED, "", "", 0, 0, reason);
        }
    }

    /** Parse only a complete helper frame. Unframed timeout/error output cannot become success. */
    public static Snapshot parse(String output) {
        try {
            String begin = "H53_STOCK5G_BEGIN\n";
            String end = "\nH53_STOCK5G_END";
            if (output == null || output.length() > 16000) return Snapshot.unavailable("response");
            int first = output.indexOf(begin);
            int last = first < 0 ? -1 : output.indexOf(end, first + begin.length());
            if (first < 0 || last < 0 || output.indexOf(begin, first + begin.length()) >= 0)
                return Snapshot.unavailable("no_verified_response");
            Properties fields = new Properties();
            for (String line : output.substring(first + begin.length(), last).split("\n")) {
                int separator = line.indexOf('=');
                if (separator <= 0) return Snapshot.unavailable("response_fields");
                String key = line.substring(0, separator);
                if (!key.matches("[a-zA-Z]{1,16}") || fields.containsKey(key))
                    return Snapshot.unavailable("response_fields");
                fields.setProperty(key, line.substring(separator + 1));
            }
            if (!"1".equals(fields.getProperty("protocol")) || !BOOT.matcher(fields.getProperty("boot", "")).matches())
                return Snapshot.unavailable("response_identity");
            return classify(fields);
        } catch (Exception failure) {
            return Snapshot.unavailable("response_invalid");
        }
    }

    static Snapshot classify(Properties fields) {
        return new Snapshot(classifyState(fields), fields);
    }

    private static Snapshot classifyState(Properties fields) {
        String hash = fields.getProperty("disk", "");
        String phase = fields.getProperty("phase", "none");
        if (!(GeelyStockHotspotPatch.ORIGINAL.equals(hash) || GeelyStockHotspotPatch.FIVE_GHZ.equals(hash)))
            return Snapshot.unavailable("unknown_netd");
        boolean sameBoot = BOOT.matcher(fields.getProperty("boot", "")).matches()
                && fields.getProperty("boot").equals(fields.getProperty("install"));
        boolean recoveryAllowed = "1".equals(fields.getProperty("recoverable"));
        boolean incomplete = "preparing".equals(phase) || "armed".equals(phase) || "recovering".equals(phase)
                || "restore-failed".equals(phase) || "awaiting-boot".equals(phase);
        if (!"1".equals(fields.getProperty("busy")) && incomplete && recoveryAllowed
                && (!sameBoot || !"awaiting-boot".equals(phase)))
            return new Snapshot(State.RECOVERY_REQUIRED, hash, phase, 0, 0, "interrupted_transaction", true);
        if ("1".equals(fields.getProperty("busy")) || "preparing".equals(phase) || "armed".equals(phase)
                || "recovering".equals(phase))
            return new Snapshot(State.BUSY, hash, phase, 0, 0, "transaction");
        if ("restore-failed".equals(phase) || "1".equals(fields.getProperty("recovery")))
            return new Snapshot(State.RECOVERY_REQUIRED, hash, phase, 0, 0, "local_recovery", recoveryAllowed);
        if (("awaiting-boot".equals(phase) && sameBoot) || "1".equals(fields.getProperty("finalizing")))
            return new Snapshot(State.PENDING_REBOOT, hash, phase, 0, 0, "restart_required", false,
                    "1".equals(fields.getProperty("canReboot")));
        if ("rolled-back".equals(phase) && GeelyStockHotspotPatch.ORIGINAL.equals(hash))
            return new Snapshot(State.ROLLED_BACK, hash, phase, 0, 0, "previous_attempt_restored");
        if (!("none".equals(phase) || "committed".equals(phase) || "manual-restored".equals(phase)
                || "rolled-back".equals(phase) || "aborted-before-install".equals(phase)))
            return new Snapshot(State.RECOVERY_REQUIRED, hash, phase, 0, 0, "unknown_transaction");
        int[] radio = radio(fields.getProperty("rf", ""), "1".equals(fields.getProperty("ap"))
                && "1".equals(fields.getProperty("up")));
        boolean five = GeelyStockHotspotPatch.FIVE_GHZ.equals(hash);
        if (radio[0] == 0) return new Snapshot(State.RF_UNKNOWN, hash, phase, 0, 0, "radio_unknown");
        if (five && (radio[0] == 149 || radio[0] == 153 || radio[0] == 157 || radio[0] == 161 || radio[0] == 165))
            return new Snapshot(State.ACTIVE, hash, phase, radio[0], radio[1], "");
        if (!five && radio[0] > 14)
            return new Snapshot(State.RF_UNKNOWN, hash, phase, radio[0], radio[1], "disk_radio_differ");
        if (five) return new Snapshot(State.PENDING_REBOOT, hash, phase, radio[0], radio[1], "disk_radio_differ",
                false, "1".equals(fields.getProperty("canReboot")));
        return new Snapshot(State.STOCK, hash, phase, radio[0], radio[1], "");
    }

    /** Broadcom legacy chanspec: 149l/0xd897 is primary149, center151, 40MHz. */
    static int[] radio(String value, boolean activeAp) {
        if (!activeAp) return new int[] {0, 0};
        Matcher leading = Pattern.compile("^\\s*([0-9]{1,3})([lu]?)(?:\\s|$).*").matcher(value);
        if (!leading.matches()) return new int[] {0, 0};
        int channel = Integer.parseInt(leading.group(1));
        if (channel < 1 || channel > 165) return new int[] {0, 0};
        Matcher hex = Pattern.compile(".*0x([0-9a-fA-F]{4}).*").matcher(value);
        int width = leading.group(2).length() == 1 ? 40 : 20;
        if (hex.matches()) {
            int spec = Integer.parseInt(hex.group(1), 16);
            int bandwidth = spec & 0x3800;
            if (bandwidth == 0x1800) width = 40;
            else if (bandwidth == 0x1000) width = 20;
            else return new int[] {0, 0};
        }
        return new int[] {channel, width};
    }
}
