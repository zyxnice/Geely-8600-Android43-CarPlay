package com.shilapi.xcertplay.compat;

import java.io.File;
import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Fixed argument protocol of the forensics root helper. Pure Java (host-testable, API-18 safe).
 *
 * Nothing here is caller-selectable beyond values that are fully validated: the mode is one of a
 * fixed set, every path must equal one exact private-path form, the platform must be the verified
 * H53 build, the time window is at most {@link #MAX_WINDOW_MS}, and output limits are capped by the
 * constants below (the app's own accounting reserves at least as much before calling).
 */
final class GeelyForensicsPolicy {
    static final String PACKAGE = "com.shihab.diplay.repair1.geely8600";
    static final String APP_FILES = "/data/data/" + PACKAGE + "/files";
    static final String PRIVATE_DIRECTORY = APP_FILES + "/geely-forensics";
    static final long MAX_BYTES = 4L * 1024 * 1024;
    static final int MAX_FILES = 32;
    static final long MAX_WINDOW_MS = 10_000L;
    static final int MAX_TIDS = 16;
    static final String OK_TOKEN = "GEELY_FORENSICS_OK:";
    static final String FAILED_TOKEN = "GEELY_FORENSICS_FAILED:";

    static final Pattern NONCE = Pattern.compile("[a-f0-9]{32}");
    static final Pattern BOOT_ID = Pattern.compile("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}");
    /** The ONLY writable target: a helper directory inside an open (uncommitted) incident bundle. */
    static final Pattern SNAPSHOT_OUTPUT = Pattern.compile(
            Pattern.quote(APP_FILES + "/forensics/incidents/") + "\\.tmp-incident-[0-9]{13}-[0-9]{1,6}/(early|final)/helper");

    private GeelyForensicsPolicy() { }

    static boolean platform(int sdk, String board, String display) {
        return sdk == 18 && "C3ALFUS".equals(board) && "06.03.08600.H53.00060".equals(display);
    }

    static File lease(String nonce) { return new File(PRIVATE_DIRECTORY, "snapshot-" + nonce + ".lease"); }

    /** Parsed and validated snapshot request (argument order is the wire protocol). */
    static final class Snapshot {
        static final String MODE = "snapshot";
        static final int ARGUMENTS = 11;
        final long deadline;
        final File lease;
        final String nonce;
        final String boot;
        final int appUid;
        final int pid;
        final int[] tids;
        final File output;
        final long maxBytes;
        final int maxFiles;

        Snapshot(long deadline, String nonce, String boot, int appUid, int pid, int[] tids, File output,
                long maxBytes, int maxFiles) {
            this.deadline = deadline;
            this.lease = lease(nonce);
            this.nonce = nonce;
            this.boot = boot;
            this.appUid = appUid;
            this.pid = pid;
            this.tids = tids;
            this.output = output;
            this.maxBytes = maxBytes;
            this.maxFiles = maxFiles;
        }

        String[] arguments() {
            StringBuilder tidText = new StringBuilder();
            for (int tid : tids) { if (tidText.length() > 0) tidText.append(','); tidText.append(tid); }
            return new String[] {MODE, Long.toString(deadline), lease.getPath(), nonce, boot, Integer.toString(appUid),
                    Integer.toString(pid), tids.length == 0 ? "-" : tidText.toString(), output.getPath(),
                    Long.toString(maxBytes), Integer.toString(maxFiles)};
        }

        /** Validates everything that does not need the live system; throws with a [a-z_] reason. */
        static Snapshot parse(String[] arguments, long nowElapsed) throws IOException {
            if (arguments == null || arguments.length != ARGUMENTS || !MODE.equals(arguments[0]))
                throw new IOException("forensics_arguments");
            long deadline = number(arguments[1], 16, "forensics_deadline");
            if (deadline <= nowElapsed || deadline - nowElapsed > MAX_WINDOW_MS) throw new IOException("forensics_expired");
            String nonce = arguments[3];
            if (!NONCE.matcher(nonce).matches()) throw new IOException("forensics_nonce");
            if (!lease(nonce).getPath().equals(arguments[2])) throw new IOException("forensics_lease_path");
            if (!BOOT_ID.matcher(arguments[4]).matches()) throw new IOException("forensics_boot_id");
            long appUid = number(arguments[5], 6, "forensics_app_uid");
            if (appUid < 10000 || appUid > 19999) throw new IOException("forensics_app_uid");
            long pid = number(arguments[6], 9, "forensics_pid");
            if (pid <= 1) throw new IOException("forensics_pid");
            int[] tids = tids(arguments[7]);
            if (!SNAPSHOT_OUTPUT.matcher(arguments[8]).matches()) throw new IOException("forensics_output_path");
            long maxBytes = number(arguments[9], 9, "forensics_max_bytes");
            long maxFiles = number(arguments[10], 3, "forensics_max_files");
            if (maxBytes <= GeelyForensicsSnapshot.STATUS_RESERVE || maxBytes > MAX_BYTES) throw new IOException("forensics_max_bytes");
            if (maxFiles < 2 || maxFiles > MAX_FILES) throw new IOException("forensics_max_files");
            return new Snapshot(deadline, nonce, arguments[4], (int) appUid, (int) pid, tids, new File(arguments[8]),
                    maxBytes, (int) maxFiles);
        }
    }

    static int[] tids(String text) throws IOException {
        if ("-".equals(text)) return new int[0];
        if (text == null || !text.matches("[0-9]{1,9}(,[0-9]{1,9}){0," + (MAX_TIDS - 1) + "}")) throw new IOException("forensics_tids");
        String[] parts = text.split(",");
        int[] tids = new int[parts.length];
        for (int index = 0; index < parts.length; index++) {
            tids[index] = Integer.parseInt(parts[index]);
            if (tids[index] <= 0) throw new IOException("forensics_tids");
            for (int earlier = 0; earlier < index; earlier++)
                if (tids[earlier] == tids[index]) throw new IOException("forensics_tids");
        }
        return tids;
    }

    private static long number(String text, int digits, String reason) throws IOException {
        if (text == null || !text.matches("[0-9]{1," + digits + "}")) throw new IOException(reason);
        return Long.parseLong(text);
    }

    /** First "Uid:" field (real uid) of /proc/<pid>/status text, or -1. */
    static int realUid(String status) {
        if (status == null) return -1;
        for (String line : status.split("\n")) {
            if (!line.startsWith("Uid:")) continue;
            String[] fields = line.substring(4).trim().split("\\s+");
            return fields.length > 0 && fields[0].matches("[0-9]{1,9}") ? Integer.parseInt(fields[0]) : -1;
        }
        return -1;
    }

    /** Reduces any failure text to the protocol's [a-z_]{1,64} reason form. */
    static String reason(Throwable failure, String fallback) {
        String reason = failure == null ? null : failure.getMessage();
        return reason != null && reason.matches("[a-z_]{1,64}") ? reason : fallback;
    }
}
