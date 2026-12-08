package com.shilapi.xcertplay.compat;

import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * API18 root entry point. Validates fixed caller/boot/lease and asset bytes, then launches the
 * fixed transactional payload. It never accepts caller-selected shell, paths, firmware or target.
 */
public final class GeelyStockHotspotHelper {
    static final String ENTRY = "com.shilapi.xcertplay.compat.GeelyStockHotspotHelper";
    private static volatile java.lang.Process child;

    private GeelyStockHotspotHelper() { }

    public static void main(String[] args) {
        final long hardEnd = SystemClock.elapsedRealtime() + GeelyStockHotspotPolicy.WINDOW_MS + 4000L;
        Thread guard = new Thread(new Runnable() {
            @Override public void run() {
                while (SystemClock.elapsedRealtime() < hardEnd) {
                    try {
                        Thread.sleep(100L);
                    } catch (InterruptedException ignored) {
                        // The fixed hard deadline still applies after an interrupt.
                    }
                }
                java.lang.Process running = child;
                if (running != null) running.destroy();
                // If a kernel operation is uninterruptible, its root lock stays in place.
                // No later request may infer that this writer exited merely from a timeout.
                Runtime.getRuntime().halt(3);
            }
        }, "h53-stock-hotspot-expiry");
        guard.setDaemon(true);
        guard.start();
        File original = null;
        File target = null;
        try {
            GeelyStockHotspotPolicy.request(args, SystemClock.elapsedRealtime());
            if (Process.myUid() != 0 || !GeelyStockHotspotPolicy.platform(Build.VERSION.SDK_INT, Build.BOARD, Build.DISPLAY))
                throw new IOException("platform");
            int caller = Integer.parseInt(args[1]);
            int pid = Integer.parseInt(args[2]);
            String nonce = args[3];
            long deadline = Long.parseLong(args[5]);
            File directory = new File(GeelyStockHotspotPolicy.PRIVATE);
            checkPath(directory, caller, true);
            String boot = text(new File("/proc/sys/kernel/random/boot_id"), 64);
            if (!args[4].equals(boot)) throw new IOException("boot_changed");
            String status = text(new File("/proc/" + pid + "/status"), 8192);
            String command = text(new File("/proc/" + pid + "/cmdline"), 512);
            if (!realUid(status, caller) || !(command.equals(GeelyStockHotspotPolicy.PACKAGE)
                    || command.startsWith(GeelyStockHotspotPolicy.PACKAGE + "\0")
                    || command.startsWith(GeelyStockHotspotPolicy.PACKAGE + ":")))
                throw new IOException("caller_identity");
            File lease = new File(directory, "request-" + nonce + ".lease");
            checkPath(lease, caller, false);
            if (!nonce.equals(text(lease, 64))) throw new IOException("cancelled");
            verify(directory, "maintenance.sh", GeelyStockHotspotAssets.SCRIPT, caller);
            verify(directory, "legacy-shim.sh", GeelyStockHotspotAssets.SHIM, caller);
            verify(directory, "hook-wrapper.sh", GeelyStockHotspotAssets.WRAPPER, caller);
            GeelyStockHotspotPolicy.Action action = GeelyStockHotspotPolicy.action(args[0]);
            if (action == GeelyStockHotspotPolicy.Action.ENABLE || action == GeelyStockHotspotPolicy.Action.RESTORE) {
                File inService = new File("/system/bin/netd");
                checkPath(inService, 0, false);
                byte[] bytes = read(inService, GeelyStockHotspotPatch.SIZE);
                byte[] stock = GeelyStockHotspotPatch.transform(bytes, false);
                byte[] desired = GeelyStockHotspotPatch.transform(bytes, action == GeelyStockHotspotPolicy.Action.ENABLE);
                String[] entries = directory.list();
                if (entries == null) throw new IOException("private_directory");
                int inputs = 0;
                for (String entry : entries) if (entry.endsWith(".bin")) inputs++;
                if (inputs >= 16) throw new IOException("input_evidence_budget");
                File originalPath = new File(directory, "original-" + nonce + ".bin");
                exclusive(originalPath, stock);
                original = originalPath;
                File targetPath = new File(directory, "target-" + nonce + ".bin");
                exclusive(targetPath, desired);
                target = targetPath;
            }
            // Cancellation is effective up to the durable transaction's arm boundary.
            if (SystemClock.elapsedRealtime() >= deadline || !nonce.equals(text(lease, 64)))
                throw new IOException("expired_or_cancelled");
            List<String> argv = new ArrayList<String>();
            argv.add("/system/bin/sh");
            argv.add(directory.getPath() + "/maintenance.sh");
            argv.add(action.wire);
            argv.add(nonce);
            argv.add(Long.toString(deadline / 1000L));
            argv.add(GeelyStockHotspotAssets.SCRIPT);
            argv.add(GeelyStockHotspotAssets.SHIM);
            argv.add(GeelyStockHotspotAssets.WRAPPER);
            final java.lang.Process process = new ProcessBuilder(argv).redirectErrorStream(true).start();
            child = process;
            final AtomicReference<byte[]> response = new AtomicReference<byte[]>();
            final AtomicReference<Throwable> error = new AtomicReference<Throwable>();
            Thread reader = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        response.set(readStream(process.getInputStream(), 16000));
                    } catch (Throwable failure) {
                        error.set(failure);
                    }
                }
            }, "h53-stock-hotspot-output");
            reader.setDaemon(true);
            reader.start();
            boolean stopped = waitFor(process, deadline);
            if (!stopped) {
                process.destroy();
                stopped = waitFor(process, SystemClock.elapsedRealtime() + 2000L);
                if (!stopped) throw new IOException("writer_unconfirmed");
                throw new IOException("operation_timeout");
            }
            child = null;
            reader.join(1000L);
            if (reader.isAlive() || error.get() != null || response.get() == null) throw new IOException("response");
            String output = new String(response.get(), "UTF-8");
            if (process.exitValue() != 0) throw new IOException("transaction_refused");
            System.out.print(output);
            if (!output.endsWith("\n")) System.out.println();
        } catch (Throwable failure) {
            String reason = failure.getMessage();
            if (reason == null || !reason.matches("[a-z_]{1,64}")) reason = failure.getClass().getSimpleName().toLowerCase(java.util.Locale.US);
            System.out.println("H53_STOCK5G_FAILED:" + reason);
        } finally {
            // Never remove inputs underneath a child whose exit has not been observed.
            if (child == null) {
                if (original != null) original.delete();
                if (target != null) target.delete();
            }
        }
    }

    private static boolean waitFor(java.lang.Process process, long end) throws InterruptedException {
        for (;;) {
            try {
                process.exitValue();
                return true;
            } catch (IllegalThreadStateException running) {
                // Keep observing this exact child until its deadline.
            }
            if (SystemClock.elapsedRealtime() >= end) return false;
            Thread.sleep(25L);
        }
    }

    private static boolean realUid(String status, int uid) {
        for (String line : status.split("\n")) {
            if (line.startsWith("Uid:")) {
                String[] ids = line.substring(4).trim().split("\\s+");
                return ids.length == 4 && Integer.toString(uid).equals(ids[0]);
            }
        }
        return false;
    }

    private static void verify(File directory, String name, String sha, int owner) throws Exception {
        File file = new File(directory, name);
        checkPath(file, owner, false);
        if (!sha.equals(GeelyStockHotspotPatch.digest(read(file, 60000)))) throw new IOException("asset_hash");
    }

    /** API18 hidden libcore lstat, used by the already shipped forensics helper too. */
    static void checkPath(File file, int uid, boolean directory) throws Exception {
        if (!file.getCanonicalFile().equals(file.getAbsoluteFile())) throw new IOException("path_alias");
        Object os = Class.forName("libcore.io.Libcore").getField("os").get(null);
        Object stat = os.getClass().getMethod("lstat", String.class).invoke(os, file.getPath());
        int owner = stat.getClass().getField("st_uid").getInt(stat);
        int mode = stat.getClass().getField("st_mode").getInt(stat);
        long links = stat.getClass().getField("st_nlink").getLong(stat);
        int kind = mode & 0170000;
        if (owner != uid || (mode & 0022) != 0 || kind != (directory ? 0040000 : 0100000)
                || (!directory && links != 1)) throw new IOException("path_metadata");
    }

    private static String text(File file, int limit) throws Exception {
        return new String(read(file, limit), "UTF-8").trim();
    }

    private static byte[] read(File file, int limit) throws IOException {
        FileInputStream input = new FileInputStream(file);
        try {
            return readStream(input, limit);
        } finally {
            input.close();
        }
    }

    private static byte[] readStream(java.io.InputStream input, int limit) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[2048];
        int count;
        while ((count = input.read(buffer)) >= 0) {
            if (bytes.size() + count > limit) throw new IOException("input_too_large");
            bytes.write(buffer, 0, count);
        }
        return bytes.toByteArray();
    }

    private static void exclusive(File file, byte[] bytes) throws Exception {
        Object os = Class.forName("libcore.io.Libcore").getField("os").get(null);
        Class<?> constants = Class.forName("libcore.io.OsConstants");
        int flags = constants.getField("O_WRONLY").getInt(null) | constants.getField("O_CREAT").getInt(null)
                | constants.getField("O_EXCL").getInt(null) | constants.getField("O_NOFOLLOW").getInt(null);
        Method open = os.getClass().getMethod("open", String.class, Integer.TYPE, Integer.TYPE);
        FileDescriptor descriptor = (FileDescriptor) open.invoke(os, file.getPath(), flags, 0600);
        FileOutputStream output = new FileOutputStream(descriptor);
        try {
            output.write(bytes);
            output.getFD().sync();
        } finally {
            output.close();
        }
        checkPath(file, 0, false);
    }
}
