package com.shilapi.xcertplay.compat;

import android.os.Build;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.security.MessageDigest;

/** Fixed API18 root entry: one pre-session wl CSA; never restarts an AP or changes persistent files. */
public final class GeelyFiveGhzHelper implements GeelyFiveGhzPolicy.Port {
    static final String DIRECTORY = "/data/data/com.shihab.diplay.repair1.geely8600/files/geely-fiveghz";
    static final Charset UTF8 = Charset.forName("UTF-8");
    static final long WINDOW_MS = 20_000L;
    private static final File LOCK = new File("/data/local/tmp/geely-csa.lock");
    private final File lease;
    private final String nonce;
    private final String boot;
    private final long deadline;
    private volatile java.lang.Process child;

    private GeelyFiveGhzHelper(File lease, String nonce, String boot, long deadline) {
        this.lease = lease;
        this.nonce = nonce;
        this.boot = boot;
        this.deadline = deadline;
    }

    public static void main(String[] args) {
        String result = "UNSAFE:helper_failed";
        GeelyFiveGhzHelper helper = null;
        boolean ownsLock = false;
        try {
            if (args.length != 3 || !args[0].matches("[a-f0-9]{32}")
                    || !args[1].matches("[a-f0-9-]{36}") || !args[2].matches("[0-9]{1,16}"))
                throw new IOException("arguments");
            helper = new GeelyFiveGhzHelper(new File(DIRECTORY, "prepare-" + args[0] + ".lease"),
                    args[0], args[1], Long.parseLong(args[2]));
            helper.guard();
            // Same exclusion as the standalone trial. Never steal/remove an unknown or stale lock.
            if (!LOCK.mkdir()) throw new IOException("controller_busy");
            ownsLock = true;
            if (!"89021e88de41ca0278a2811b0ca72b09bf93a2fb2c706371bc93bb4758843c83".equals(digest(new File("/system/bin/wl"))))
                throw new IOException("wl_identity");
            final GeelyFiveGhzHelper running = helper;
            Thread watchdog = new Thread(new Runnable() {
                @Override public void run() {
                    try { Thread.sleep(WINDOW_MS + 3_000L); } catch (InterruptedException ignored) { }
                    // Do not kill the timeout monitor and orphan a possible wl child. Its own
                    // two-second timeout remains responsible for reaping the command. No completion
                    // token / lock release on forced VM exit, so the App cannot start a session.
                    Runtime.getRuntime().halt(2);
                }
            }, "geely-fiveghz-deadline");
            watchdog.setDaemon(true);
            watchdog.start();
            result = GeelyFiveGhzPolicy.prepare(helper);
        } catch (Exception failure) {
            String reason = failure.getMessage();
            result = "UNSAFE:" + (reason != null && reason.matches("[a-z_]{1,48}") ? reason : "helper_failed");
        } finally {
            if (helper != null && helper.child != null) helper.child.destroy();
            if (ownsLock && !LOCK.delete()) result = "UNSAFE:lock_release";
        }
        // Emitted only AFTER the last foreground command and lock release; no deferred mutation.
        System.out.println("GEELY_FIVEGHZ_DONE:" + result);
        System.exit(0);
    }

    @Override public void guard() throws Exception {
        long now = SystemClock.elapsedRealtime();
        if (android.os.Process.myUid() != 0 || Build.VERSION.SDK_INT != 18 || !"C3ALFUS".equals(Build.BOARD)
                || !"06.03.08600.H53.00060".equals(Build.DISPLAY)) throw new IOException("platform");
        if (now >= deadline || deadline - now > WINDOW_MS) throw new IOException("expired");
        if (!lease.getCanonicalFile().equals(lease) || !nonce.equals(text(lease, 128))) throw new IOException("cancelled");
        if (!boot.equals(text(new File("/proc/sys/kernel/random/boot_id"), 128))) throw new IOException("boot_changed");
    }

    @Override public GeelyFiveGhzPolicy.State read() throws Exception {
        guard();
        int channel = GeelyFiveGhzPolicy.channel(wl("channel"));
        boolean chanspec = GeelyFiveGhzPolicy.chanspecMatches(channel, wl("chanspec"));
        String country = wl("country");
        String channels = wl("channels");
        String ap = wl("ap").trim();
        String state = command("/system/bin/service", "call", "wifi", "30");
        String operstate = text(new File("/sys/class/net/wlan0/operstate"), 64);
        String index = text(new File("/sys/class/net/wlan0/ifindex"), 32);
        String daemon = hostapdIdentity();
        boolean healthy = chanspec && "1".equals(ap) && state.contains("00000000 0000000d")
                && ("up".equals(operstate) || "unknown".equals(operstate)) && index.matches("[0-9]+")
                && !daemon.isEmpty();
        String identity = boot + ":" + index + ":" + daemon + ":" + digest(new File("/data/misc/wifi/hostapd.conf"));
        guard();
        return new GeelyFiveGhzPolicy.State(channel, healthy,
                GeelyFiveGhzPolicy.allowed(country, channels), identity);
    }

    @Override public void switchOnce() throws Exception {
        guard();
        // The tested 149/20 MHz candidate; no user-supplied command, interface, country or destination.
        command("/system/bin/wl", "-i", "wlan0", "csa", "1", "3", "5g149/20");
    }

    @Override public void settle() throws Exception {
        for (int i = 0; i < 20; i++) { guard(); Thread.sleep(100L); }
    }

    private String wl(String operation) throws Exception {
        return command("/system/bin/wl", "-i", "wlan0", operation);
    }

    private String command(String... argv) throws Exception {
        guard();
        String[] bounded = new String[argv.length + 6];
        bounded[0] = "/system/bin/busybox"; bounded[1] = "timeout";
        bounded[2] = "-t"; bounded[3] = "2"; bounded[4] = "-s"; bounded[5] = "9";
        System.arraycopy(argv, 0, bounded, 6, argv.length);
        java.lang.Process process = new ProcessBuilder(bounded).redirectErrorStream(true).start();
        child = process;
        try {
            String output = new String(readLimited(process.getInputStream(), 32 * 1024), UTF8);
            if (process.waitFor() != 0) throw new IOException("command_failed");
            return output;
        } finally {
            // The foreground timeout child must be reaped before any next read or result token.
            process.waitFor();
            process.destroy();
            child = null;
        }
    }

    private static String hostapdIdentity() throws IOException {
        File[] processes = new File("/proc").listFiles();
        if (processes == null) throw new IOException("proc_unknown");
        String identity = "";
        for (File process : processes) {
            if (!process.getName().matches("[0-9]+")) continue;
            String stat;
            try { stat = text(new File(process, "stat"), 4096); }
            catch (IOException disappeared) { if (process.exists()) throw disappeared; else continue; }
            String[] parts = stat.split("\\s+");
            if (parts.length < 22 || !"(hostapd)".equals(parts[1])) continue;
            if ("Z".equals(parts[2]) || !identity.isEmpty()) throw new IOException("hostapd_ambiguous");
            identity = parts[0] + ":" + parts[21];
        }
        return identity;
    }

    static byte[] readLimited(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        try {
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > limit) throw new IOException("output_limit");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        } finally { input.close(); }
    }

    static String text(File file, int limit) throws IOException {
        return new String(readLimited(new FileInputStream(file), limit), UTF8).trim();
    }

    private static String digest(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        FileInputStream input = new FileInputStream(file);
        try {
            byte[] buffer = new byte[8192]; int count; int total = 0;
            while ((count = input.read(buffer)) != -1) {
                total += count;
                if (total > 4 * 1024 * 1024) throw new IOException("file_limit");
                digest.update(buffer, 0, count);
            }
        } finally { input.close(); }
        StringBuilder hex = new StringBuilder();
        for (byte value : digest.digest()) hex.append(String.format(java.util.Locale.US, "%02x", value & 255));
        return hex.toString();
    }
}
