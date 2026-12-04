package com.shilapi.xcertplay.compat;

import android.os.Build;
import android.os.Process;
import java.io.File;
import java.io.IOException;

/**
 * Fixed root entry for header-only capture (helper dex only; started through the OEM bridge).
 *
 * "capture-check" validates everything (uid 0, H53, fixed protocol, boot id, live lease, exact
 * app-owned capture directory, system-installed library) and loads the library, then prints
 * {@code GEELY_FORENSICS_CAPTURE_READY} or a failure token and exits. "capture" repeats the same checks
 * and runs the native loop, which drops to the app uid before it opens any output file and ends when the
 * app stops renewing the lease (10 s), cancels it, or the lifetime ends. A halt backstop bounds the
 * process even if the native loop misbehaves. No system setting, interface or socket of another
 * process is changed.
 */
public final class GeelyForensicsCapture {
    static final String ENTRY_POINT = "com.shilapi.xcertplay.compat.GeelyForensicsCapture";

    private GeelyForensicsCapture() { }

    static native int nativeRun(String interfaceName, String directory, String lease, String nonce, int appUid,
            int controlPort, long segmentBytes, int maxSegments, long leaseTimeoutMs, long maxLifetimeMs, byte[] reason);

    public static void main(String[] arguments) {
        final long backstop = arguments.length == GeelyForensicsPolicy.Capture.ARGUMENTS
                && arguments[9].matches("[0-9]{1,9}") ? Long.parseLong(arguments[9]) + 60_000L : 15_000L;
        Thread watchdog = new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(Math.min(backstop, GeelyForensicsPolicy.MAX_LIFETIME_MS + 60_000L)); }
                catch (InterruptedException ignored) { }
                Runtime.getRuntime().halt(4);
            }
        }, "geely-forensics-capture-backstop");
        watchdog.setDaemon(true);
        watchdog.start();
        String line;
        try {
            if (Process.myUid() != 0 || !GeelyForensicsPolicy.platform(Build.VERSION.SDK_INT, Build.BOARD, Build.DISPLAY))
                throw new IOException("forensics_platform_guard");
            GeelyForensicsPolicy.Capture request = GeelyForensicsPolicy.Capture.parse(arguments);
            verify(request);
            System.load(request.library.getPath());
            if (GeelyForensicsPolicy.Capture.CHECK.equals(request.mode)) {
                line = GeelyForensicsPolicy.CAPTURE_READY_TOKEN;
            } else {
                byte[] reason = new byte[64];
                int result = nativeRun(request.interfaceName, request.directory.getPath(), request.lease.getPath(),
                        request.nonce, request.appUid, request.controlPort, request.segmentBytes, request.maxSegments,
                        GeelyForensicsPolicy.CAPTURE_LEASE_TIMEOUT_MS, request.maxLifetimeMs, reason);
                line = (result == 0 ? GeelyForensicsPolicy.OK_TOKEN : GeelyForensicsPolicy.FAILED_TOKEN) + reason(reason);
            }
        } catch (Throwable failure) {
            line = GeelyForensicsPolicy.FAILED_TOKEN + GeelyForensicsPolicy.reason(failure, "forensics_capture_failure");
        }
        System.out.println(line);
        System.out.flush();
        System.exit(0);
    }

    private static void verify(GeelyForensicsPolicy.Capture request) throws Exception {
        if (!request.boot.equals(text("/proc/sys/kernel/random/boot_id"))) throw new IOException("forensics_boot_changed");
        if (!GeelyForensicsPolicy.validCaptureLease(text(request.lease.getPath()) + "\n", request.nonce)
                || !request.lease.getCanonicalFile().equals(request.lease)) throw new IOException("forensics_cancelled");
        File directory = request.directory;
        if (!directory.getCanonicalFile().equals(directory) || !directory.isDirectory()) throw new IOException("forensics_output_path");
        Stat owner = stat(directory);
        if (owner.uid != request.appUid) throw new IOException("forensics_output_owner");
        File library = request.library;
        if (!library.getCanonicalFile().equals(library) || !library.isFile()) throw new IOException("forensics_library_path");
        Stat lib = stat(library);
        // Installed by the package manager: system/root owned and not writable by group or others,
        // so the app uid cannot replace code that is loaded into a root process.
        if ((lib.uid != 1000 && lib.uid != 0) || (lib.mode & 0022) != 0) throw new IOException("forensics_library_owner");
        Stat parent = stat(library.getParentFile());
        if ((parent.uid != 1000 && parent.uid != 0) || (parent.mode & 0022) != 0) throw new IOException("forensics_library_owner");
    }

    private static String reason(byte[] bytes) {
        int length = 0;
        while (length < bytes.length && bytes[length] != 0) length++;
        String text = new String(bytes, 0, length, GeelyForensicsSnapshot.UTF8);
        return text.matches("[a-z_]{1,64}") ? text : "capture_stopped";
    }

    private static String text(String path) throws IOException {
        GeelyForensicsSnapshot.Read read = GeelyForensicsSnapshot.readFile(new File(path), 128);
        if (read.data == null) throw new IOException("forensics_cancelled");
        return new String(read.data, GeelyForensicsSnapshot.UTF8).trim();
    }

    static final class Stat {
        final int uid;
        final int mode;
        Stat(int uid, int mode) { this.uid = uid; this.mode = mode; }
    }

    /** API 18: libcore.io.Libcore.os.lstat (never follows a final link). */
    private static Stat stat(File file) throws Exception {
        Object os = Class.forName("libcore.io.Libcore").getField("os").get(null);
        Object stat = os.getClass().getMethod("lstat", String.class).invoke(os, file.getPath());
        return new Stat(stat.getClass().getField("st_uid").getInt(stat), stat.getClass().getField("st_mode").getInt(stat));
    }
}
