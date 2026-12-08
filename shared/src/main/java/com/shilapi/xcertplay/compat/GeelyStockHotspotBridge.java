package com.shilapi.xcertplay.compat;

import android.content.Context;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Explicit settings-only bridge. No receiver, startup callback, radio switch or automatic write. */
public final class GeelyStockHotspotBridge {
    private static final AtomicBoolean FLIGHT = new AtomicBoolean();
    private static final SecureRandom RANDOM = new SecureRandom();
    interface Transport {
        String execute(String command) throws IOException;
    }

    public static final class Result {
        /** Verified status or an unavailable diagnostic snapshot; null for a successful action without readback. */
        public final GeelyStockHotspotPolicy.Snapshot snapshot;
        /** Empty for a normal read; otherwise a stable result/reason code, never raw root output. */
        public final String message;
        /** A verified request was sent, not proof that a new boot or CarPlay acceptance has occurred. */
        public final boolean rebootRequested;
        Result(GeelyStockHotspotPolicy.Snapshot snapshot, String message, boolean rebootRequested) {
            this.snapshot = snapshot;
            this.message = message;
            this.rebootRequested = rebootRequested;
        }
    }

    private GeelyStockHotspotBridge() { }

    public static boolean supported() {
        return GeelyStockHotspotPolicy.platform(Build.VERSION.SDK_INT, Build.BOARD, Build.DISPLAY);
    }

    public static boolean busy() { return FLIGHT.get(); }
    static boolean reserve() { return FLIGHT.compareAndSet(false, true); }

    /** Runs on the settings worker. Callers may not queue a second request after a timed-out writer. */
    public static Result perform(Context context, GeelyStockHotspotPolicy.Action action) {
        if (!supported()) return failure("unsupported_firmware");
        if (!reserve()) return failure("operation_in_progress");
        boolean handedOff = false;
        File lease = null;
        try {
            if (!context.getFilesDir().getCanonicalPath().equals("/data/data/" + GeelyStockHotspotPolicy.PACKAGE + "/files"))
                throw new IOException("private_directory");
            final GeelyUsbOemBridge oem = new GeelyUsbOemBridge();
            if (!oem.isAvailable()) throw new IOException("oem_service_missing");
            File directory = new File(GeelyStockHotspotPolicy.PRIVATE);
            prepare(context, directory);
            String nonce = nonce();
            lease = new File(directory, "request-" + nonce + ".lease");
            if (!lease.createNewFile()) throw new IOException("lease_exists");
            FileOutputStream write = new FileOutputStream(lease);
            try {
                write.write(nonce.getBytes("US-ASCII"));
                write.getFD().sync();
            } finally {
                write.close();
            }
            lease.setReadable(false, false);
            lease.setReadable(true, true);
            lease.setWritable(false, false);
            lease.setWritable(true, true);
            String boot = readText(new File("/proc/sys/kernel/random/boot_id"), 64);
            long deadline = SystemClock.elapsedRealtime() + GeelyStockHotspotPolicy.WINDOW_MS;
            String[] arguments = {action.wire, Integer.toString(Process.myUid()), Integer.toString(Process.myPid()),
                    nonce, boot, Long.toString(deadline)};
            GeelyStockHotspotPolicy.request(arguments, SystemClock.elapsedRealtime());
            StringBuilder command = new StringBuilder("ANDROID_DATA=");
            command.append(GeelyUsbOemBridge.shellQuote(new File(directory, "runtime").getPath()));
            command.append(" CLASSPATH=").append(GeelyUsbOemBridge.shellQuote(new File(directory, "helper.dex").getPath()));
            command.append(" /system/bin/app_process /system/bin ").append(GeelyStockHotspotHelper.ENTRY);
            for (String argument : arguments) command.append(' ').append(GeelyUsbOemBridge.shellQuote(argument));
            command.append(" 2>/dev/null");
            if (command.toString().getBytes("UTF-8").length + 1 > 900) throw new IOException("command_limit");
            handedOff = true;
            String raw = callOwned(new Transport() {
                @Override public String execute(String fixedCommand) throws IOException {
                    return oem.execute(fixedCommand);
                }
            }, command.toString(), lease, GeelyStockHotspotPolicy.WINDOW_MS + 2000L);
            if (raw == null) return failure("empty_response");
            if (action == GeelyStockHotspotPolicy.Action.STATUS)
                return new Result(GeelyStockHotspotPolicy.parse(raw), "", false);
            boolean reboot = raw.contains("H53_STOCK5G_REBOOT_REQUESTED") || raw.contains("H53_RESTORE_REBOOT");
            if (reboot) return new Result(null, "reboot_requested", true);
            if (raw.contains("H53_STOCK5G_ALREADY_CONFIGURED")) return new Result(null, "already_configured", false);
            int marker = raw.indexOf("H53_STOCK5G_FAILED:");
            if (marker >= 0) {
                String reason = raw.substring(marker + 19).split("\\s", 2)[0];
                if (reason.matches("[a-z_]{1,64}")) return failure(reason);
            }
            return failure("no_verified_response");
        } catch (InterruptedException interrupted) {
            // An interrupted caller must revoke the pre-arm lease just like timeout.
            if (lease != null) lease.delete();
            Thread.currentThread().interrupt();
            return failure("writer_unconfirmed");
        } catch (Exception failure) {
            String reason = failure.getMessage();
            return failure(reason != null && reason.matches("[a-z_]{1,64}") ? reason : "bridge_failed");
        } finally {
            if (!handedOff) {
                if (lease != null) lease.delete();
                FLIGHT.set(false);
            }
        }
    }

    /** Requires a reserved flight; cancellation revokes the lease without declaring a child dead. */
    static String callOwned(final Transport transport, final String command, final File lease, long waitMillis)
            throws IOException, InterruptedException {
        final AtomicReference<String> output = new AtomicReference<String>();
        final AtomicReference<Throwable> error = new AtomicReference<Throwable>();
        final CountDownLatch done = new CountDownLatch(1);
        Thread worker = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    output.set(transport.execute(command));
                } catch (Throwable failure) {
                    error.set(failure);
                } finally {
                    lease.delete();
                    // Only an actual Binder return releases the process-wide flight.
                    FLIGHT.set(false);
                    done.countDown();
                }
            }
        }, "h53-stock-hotspot-binder");
        worker.setDaemon(true);
        try {
            worker.start();
        } catch (Throwable failure) {
            lease.delete();
            FLIGHT.set(false);
            throw new IOException("thread_start");
        }
        try {
            if (!done.await(waitMillis, TimeUnit.MILLISECONDS)) {
                lease.delete();
                throw new IOException("writer_unconfirmed");
            }
        } catch (InterruptedException interrupted) {
            lease.delete();
            throw interrupted;
        }
        if (error.get() != null) throw new IOException("bridge_failed");
        return output.get();
    }

    private static Result failure(String reason) {
        return new Result(GeelyStockHotspotPolicy.Snapshot.unavailable(reason), reason, false);
    }

    private static void prepare(Context context, File directory) throws Exception {
        if (!directory.getCanonicalFile().equals(directory.getAbsoluteFile())) throw new IOException("private_path_alias");
        if (!directory.isDirectory() && !directory.mkdir()) throw new IOException("private_directory");
        directory.setReadable(false, false);
        directory.setReadable(true, true);
        directory.setWritable(false, false);
        directory.setWritable(true, true);
        directory.setExecutable(false, false);
        directory.setExecutable(true, true);
        GeelyStockHotspotHelper.checkPath(directory, Process.myUid(), true);
        File runtime = new File(directory, "runtime");
        if (!runtime.getCanonicalFile().equals(runtime.getAbsoluteFile())) throw new IOException("runtime_alias");
        if (!runtime.isDirectory() && !runtime.mkdir()) throw new IOException("runtime");
        runtime.setReadable(false, false);
        runtime.setReadable(true, true);
        runtime.setWritable(false, false);
        runtime.setWritable(true, true);
        runtime.setExecutable(false, false);
        runtime.setExecutable(true, true);
        GeelyStockHotspotHelper.checkPath(runtime, Process.myUid(), true);
        // Android 4.3 app_process needs this before VM startup, even before main() can validate STATUS.
        File cache = prepareDalvikCache(runtime);
        GeelyStockHotspotHelper.checkPath(cache, Process.myUid(), true);
        for (String name : new String[] {"helper.dex", "maintenance.sh", "legacy-shim.sh", "hook-wrapper.sh"}) {
            File destination = new File(directory, name);
            if (!destination.getCanonicalFile().equals(destination.getAbsoluteFile())) throw new IOException("asset_alias");
            if (destination.exists()) GeelyStockHotspotHelper.checkPath(destination, Process.myUid(), false);
            InputStream input = context.getAssets().open("geely-stock-hotspot/" + name);
            byte[] content;
            try {
                java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) >= 0) {
                    if (bytes.size() + count > 512 * 1024) throw new IOException("asset_size");
                    bytes.write(buffer, 0, count);
                }
                content = bytes.toByteArray();
            } finally {
                input.close();
            }
            boolean same = destination.isFile() && java.util.Arrays.equals(content, readBytes(destination, 512 * 1024));
            if (!same) {
                if (destination.exists() && !destination.delete()) throw new IOException("asset_replace");
                if (!destination.createNewFile()) throw new IOException("asset_create");
                FileOutputStream output = new FileOutputStream(destination);
                try {
                    output.write(content);
                    output.getFD().sync();
                } finally {
                    output.close();
                }
            }
            destination.setReadable(false, false);
            destination.setReadable(true, true);
            destination.setWritable(false, false);
            destination.setWritable(true, true);
        }
    }

    /** Private VM cache belongs to the App, just like its runtime parent; never accept a path alias. */
    static File prepareDalvikCache(File runtime) throws IOException {
        File cache = new File(runtime, "dalvik-cache");
        if (!cache.getCanonicalFile().equals(cache.getAbsoluteFile())) throw new IOException("dalvik_cache_alias");
        if (!cache.isDirectory() && !cache.mkdir()) throw new IOException("dalvik_cache");
        cache.setReadable(false, false);
        cache.setReadable(true, true);
        cache.setWritable(false, false);
        cache.setWritable(true, true);
        cache.setExecutable(false, false);
        cache.setExecutable(true, true);
        return cache;
    }

    private static byte[] readBytes(File file, int limit) throws IOException {
        FileInputStream input = new FileInputStream(file);
        try {
            java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                if (output.size() + count > limit) throw new IOException("read_size");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        } finally {
            input.close();
        }
    }

    private static String readText(File file, int limit) throws IOException {
        return new String(readBytes(file, limit), "UTF-8").trim();
    }

    private static String nonce() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        StringBuilder text = new StringBuilder(32);
        for (byte value : bytes) text.append(String.format(java.util.Locale.US, "%02x", value & 255));
        return text.toString();
    }
}
