package com.shilapi.xcertplay.compat;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * App side of the forensics root helper: one fixed command form through the OEM bridge, never an
 * arbitrary shell string. Single-flight (a second request while one is in flight is SKIPPED, never
 * queued) and bounded: the caller waits at most deadline + {@link #WAIT_MARGIN_MS}. If the wait ends
 * first, the lease is deleted at once (the helper re-checks it before writing anything) and the
 * result is {@code TIMEOUT:...}; the in-flight flag is only released when the Binder call returns.
 *
 * Uses its own asset {@code geely-forensics/helper.dex} and directory {@code files/geely-forensics};
 * the existing {@code geely-usb} helper and protocols are untouched.
 */
public final class GeelyForensicsBridge {
    public static final String ASSET = "geely-forensics/helper.dex";
    static final long WAIT_MARGIN_MS = 1_000L;
    static final long MIN_WINDOW_MS = 2_000L;
    static final int MAX_ASSET_BYTES = 4 * 1024 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();

    interface Transport {
        String execute(String command) throws IOException;
    }

    interface Clock {
        long elapsedRealtime();
    }

    interface Assets {
        InputStream open(String name) throws IOException;
    }

    private final File privateDirectory;
    private final Transport transport;
    private final Clock clock;
    private final String bootId;
    private final int appUid;
    private final String status;
    private final AtomicBoolean inFlight = new AtomicBoolean();

    GeelyForensicsBridge(File privateDirectory, Transport transport, Clock clock, String bootId, int appUid, String status) {
        this.privateDirectory = privateDirectory;
        this.transport = transport;
        this.clock = clock;
        this.bootId = bootId;
        this.appUid = appUid;
        this.status = status;
    }

    /**
     * Real factory: H53 build, exact private path, OEM bridge present, helper asset extracted.
     * Never throws; an unusable bridge reports why in {@link #status()}.
     */
    public static GeelyForensicsBridge open(final Context context) {
        Clock clock = new Clock() { @Override public long elapsedRealtime() { return SystemClock.elapsedRealtime(); } };
        final GeelyUsbOemBridge oem = new GeelyUsbOemBridge();
        Transport transport = new Transport() { @Override public String execute(String command) throws IOException { return oem.execute(command); } };
        File directory = new File(GeelyForensicsPolicy.PRIVATE_DIRECTORY);
        String status;
        String boot = null;
        try {
            if (!GeelyForensicsPolicy.platform(Build.VERSION.SDK_INT, Build.BOARD, Build.DISPLAY)) throw new IOException("not_h53");
            if (!context.getFilesDir().getCanonicalPath().equals(GeelyForensicsPolicy.APP_FILES)) throw new IOException("files_dir_mismatch");
            if (!oem.isAvailable()) throw new IOException("oem_service_missing");
            prepare(directory, new Assets() { @Override public InputStream open(String name) throws IOException { return context.getAssets().open(name); } });
            GeelyForensicsSnapshot.Read read = GeelyForensicsSnapshot.readFile(new File("/proc/sys/kernel/random/boot_id"), 64);
            boot = read.data == null ? null : new String(read.data, GeelyForensicsSnapshot.UTF8).trim();
            if (boot == null || !GeelyForensicsPolicy.BOOT_ID.matcher(boot).matches()) throw new IOException("boot_id");
            status = "OK";
        } catch (Exception failure) {
            status = "UNAVAILABLE:" + GeelyForensicsPolicy.reason(failure, failure.getClass().getSimpleName());
        }
        return new GeelyForensicsBridge(directory, transport, clock, boot, android.os.Process.myUid(), status);
    }

    public String status() { return status; }

    /**
     * Requests one snapshot into [output] (an open incident's helper directory). Returns
     * {@code OK:<summary>}, {@code FAILED:<reason>}, {@code TIMEOUT:<reason>}, {@code SKIPPED:<reason>},
     * {@code UNAVAILABLE:<reason>} or {@code ERROR:<reason>}; never throws.
     */
    public String snapshot(File output, int pid, int[] tids, long maxBytes, long timeoutMillis) {
        if (!"OK".equals(status)) return status;
        if (!inFlight.compareAndSet(false, true)) return "SKIPPED:bridge_busy";
        boolean handedOff = false;
        File lease = null;
        try {
            long window = Math.max(MIN_WINDOW_MS, Math.min(timeoutMillis, GeelyForensicsPolicy.MAX_WINDOW_MS));
            long deadline = clock.elapsedRealtime() + window;
            String nonce = nonce();
            int[] bounded = tids.length > GeelyForensicsPolicy.MAX_TIDS ? java.util.Arrays.copyOf(tids, GeelyForensicsPolicy.MAX_TIDS) : tids;
            GeelyForensicsPolicy.Snapshot request = new GeelyForensicsPolicy.Snapshot(deadline, nonce, bootId,
                    appUid, pid, bounded, output.getCanonicalFile(),
                    Math.min(maxBytes, GeelyForensicsPolicy.MAX_BYTES), GeelyForensicsPolicy.MAX_FILES);
            // Reject locally whatever the helper would reject (path form, limits, window).
            GeelyForensicsPolicy.Snapshot.parse(request.arguments(), clock.elapsedRealtime());
            final String command = command(request.arguments());
            lease = new File(privateDirectory, "snapshot-" + nonce + ".lease");
            writeLease(lease, nonce);
            final File ownedLease = lease;
            final AtomicReference<Object> result = new AtomicReference<Object>();
            final CountDownLatch done = new CountDownLatch(1);
            Thread call = new Thread(new Runnable() {
                @Override public void run() {
                    try { result.set(transport.execute(command)); }
                    catch (Throwable failure) { result.set(failure); }
                    finally {
                        ownedLease.delete();
                        inFlight.set(false);
                        done.countDown();
                    }
                }
            }, "geely-forensics-bridge");
            call.setDaemon(true);
            handedOff = true;
            call.start();
            long wait = deadline - clock.elapsedRealtime() + WAIT_MARGIN_MS;
            boolean finished;
            try { finished = done.await(Math.max(0, wait), TimeUnit.MILLISECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); finished = false; }
            if (!finished) {
                // Cancel: the helper re-checks the lease before it creates any file.
                lease.delete();
                return "TIMEOUT:bridge_wait";
            }
            Object value = result.get();
            if (value instanceof Throwable) return "ERROR:" + GeelyForensicsPolicy.reason((Throwable) value, value.getClass().getSimpleName());
            return parse((String) value);
        } catch (Exception failure) {
            return "ERROR:" + GeelyForensicsPolicy.reason(failure, failure.getClass().getSimpleName());
        } finally {
            if (!handedOff) {
                if (lease != null) lease.delete();
                inFlight.set(false);
            }
        }
    }

    boolean inFlightForTest() { return inFlight.get(); }

    static String parse(String output) {
        String captured = output == null ? "" : output;
        Matcher ok = Pattern.compile(Pattern.quote(GeelyForensicsPolicy.OK_TOKEN) + "(files=[0-9]{1,3} bytes=[0-9]{1,9} items=[0-9]{1,3})").matcher(captured);
        if (ok.find()) return "OK:" + ok.group(1);
        Matcher failed = Pattern.compile(Pattern.quote(GeelyForensicsPolicy.FAILED_TOKEN) + "([a-z_]{1,64})").matcher(captured);
        if (failed.find()) return "FAILED:" + failed.group(1);
        return "FAILED:no_verified_response_" + (captured.isEmpty() ? "empty" : "unparsed_" + captured.length());
    }

    /** Fixed command form; every argument is single-quoted, and the whole line must fit the OEM limit. */
    static String command(String[] arguments) throws IOException {
        StringBuilder command = new StringBuilder("ANDROID_DATA=");
        command.append(GeelyUsbOemBridge.shellQuote(GeelyForensicsPolicy.PRIVATE_DIRECTORY + "/runtime"));
        command.append(" CLASSPATH=").append(GeelyUsbOemBridge.shellQuote(GeelyForensicsPolicy.PRIVATE_DIRECTORY + "/helper.dex"));
        command.append(" /system/bin/app_process /system/bin ").append(GeelyForensicsHelper.ENTRY_POINT);
        for (String argument : arguments) command.append(' ').append(GeelyUsbOemBridge.shellQuote(argument));
        command.append(" 2>/dev/null");
        if (command.toString().getBytes(GeelyForensicsSnapshot.UTF8).length + 1 > 900) throw new IOException("oem_command_limit");
        return command.toString();
    }

    /** Extracts the independent helper asset to {@code <directory>/helper.dex} (+ runtime/dalvik-cache). */
    static File prepare(File directory, Assets assets) throws IOException {
        if (!directory.isDirectory() && !directory.mkdir()) throw new IOException("helper_directory");
        if (!directory.getCanonicalFile().equals(directory.getAbsoluteFile())) throw new IOException("helper_directory_path");
        File runtime = new File(directory, "runtime");
        if (!runtime.isDirectory() && !runtime.mkdir()) throw new IOException("helper_runtime");
        File cache = new File(runtime, "dalvik-cache");
        if (!cache.isDirectory() && !cache.mkdir()) throw new IOException("helper_dalvik_cache");
        if (!cache.getCanonicalFile().equals(cache.getAbsoluteFile())) throw new IOException("helper_runtime_path");
        // A lease left by a killed process authorizes nothing (its deadline passed) but is removed.
        File[] stale = directory.listFiles();
        if (stale != null) for (File file : stale)
            if (file.getName().matches("snapshot-[a-f0-9]{32}\\.lease") && file.isFile()) file.delete();
        File dex = new File(directory, "helper.dex");
        File temporary = new File(directory, "helper.dex.tmp");
        try {
            InputStream input = assets.open(ASSET);
            try {
                FileOutputStream output = new FileOutputStream(temporary);
                try {
                    byte[] buffer = new byte[8192];
                    int count;
                    int total = 0;
                    byte[] header = new byte[8];
                    while ((count = input.read(buffer)) != -1) {
                        if (count == 0 || count > MAX_ASSET_BYTES - total) throw new IOException("helper_asset_limit");
                        for (int index = 0; index < count && total + index < 8; index++) header[total + index] = buffer[index];
                        output.write(buffer, 0, count);
                        total += count;
                    }
                    if (total < 8 || !new String(header, "US-ASCII").equals("dex\n035\u0000")) throw new IOException("helper_asset_format");
                    output.getFD().sync();
                } finally { output.close(); }
            } finally { input.close(); }
            if (!temporary.renameTo(dex)) throw new IOException("helper_asset_install");
            return dex;
        } finally {
            if (temporary.exists()) temporary.delete();
        }
    }

    private static void writeLease(File lease, String nonce) throws IOException {
        FileOutputStream output = new FileOutputStream(lease);
        try {
            output.write(nonce.getBytes("US-ASCII"));
            output.getFD().sync();
        } finally { output.close(); }
    }

    private static String nonce() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        StringBuilder hex = new StringBuilder(32);
        for (byte value : bytes) hex.append(Character.forDigit((value >> 4) & 0xf, 16)).append(Character.forDigit(value & 0xf, 16));
        return hex.toString();
    }
}
