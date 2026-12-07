package com.shilapi.xcertplay.compat;

import android.content.Context;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Fixed, cancellable pre-session preparation. A hung OEM call blocks all subsequent attempts. */
public final class GeelyFiveGhzPreparation {
    private static final GeelyFiveGhzFlight FLIGHT = new GeelyFiveGhzFlight();
    private static final SecureRandom RANDOM = new SecureRandom();
    public interface Cancellation { boolean cancelled(); }

    private GeelyFiveGhzPreparation() { }

    /**
     * READY:<channel> or FALLBACK:<original channel>:<reason>, only after helper completion.
     * UNAVAILABLE means no command was dispatched; the caller must verify the current AP itself.
     * Throws on cancellation, busy/unconfirmed writer or an unsafe radio state: never start a session
     * while an old helper might still change its channel.
     */
    public static String prepare(Context context, Cancellation cancellation) throws IOException {
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IOException("fiveghz_main_thread");
        if (!FLIGHT.acquire()) throw new IOException("fiveghz_writer_busy");
        File lease = null;
        boolean launched = false;
        try {
            if (cancellation.cancelled()) throw new IOException("fiveghz_cancelled");
            requireIdle(new File("/data/local/tmp/geely-csa.lock"), new File(GeelyFiveGhzHelper.DIRECTORY));
            if (Build.VERSION.SDK_INT != 18 || !"C3ALFUS".equals(Build.BOARD)
                    || !"06.03.08600.H53.00060".equals(Build.DISPLAY)) return "UNAVAILABLE";
            File directory = new File(GeelyFiveGhzHelper.DIRECTORY);
            if (!directory.getParentFile().getCanonicalFile().equals(context.getFilesDir().getCanonicalFile())
                    || !directory.getCanonicalFile().equals(directory)) return "UNAVAILABLE";
            final GeelyUsbOemBridge transport = new GeelyUsbOemBridge();
            if (!transport.isAvailable()) return "UNAVAILABLE";
            File dex;
            String boot;
            try {
                dex = extract(context, directory);
                boot = GeelyFiveGhzHelper.text(new File("/proc/sys/kernel/random/boot_id"), 128);
                if (!boot.matches("[a-f0-9-]{36}")) return "UNAVAILABLE";
            } catch (IOException unavailable) { return "UNAVAILABLE"; }
            String nonce = nonce();
            long deadline = SystemClock.elapsedRealtime() + GeelyFiveGhzHelper.WINDOW_MS;
            lease = new File(directory, "prepare-" + nonce + ".lease");
            FileOutputStream output = new FileOutputStream(lease);
            try { output.write(nonce.getBytes(GeelyFiveGhzHelper.UTF8)); }
            finally { output.close(); }
            if (cancellation.cancelled()) throw new IOException("fiveghz_cancelled");
            final String command = command(dex.getAbsolutePath(), nonce, boot, deadline);
            launched = true;
            return FLIGHT.call(new GeelyFiveGhzFlight.Transport() {
                @Override public String execute() throws IOException { return transport.execute(command); }
            }, cancellation, new GeelyFiveGhzFlight.Clock() {
                @Override public long now() { return SystemClock.elapsedRealtime(); }
            }, deadline + 2_000L, lease);
        } finally {
            if (lease != null) lease.delete();
            // If Binder is hung, its worker ALONE releases FLIGHT when it actually returns.
            if (!launched) FLIGHT.undispatched();
        }
    }

    static String completed(String raw) throws IOException {
        Matcher token = Pattern.compile("(?m)^GEELY_FIVEGHZ_DONE:([^\\r\\n]+)\\r?$").matcher(raw);
        if (!token.find()) throw new IOException("fiveghz_writer_unconfirmed");
        String value = token.group(1);
        if (token.find()) throw new IOException("fiveghz_protocol");
        if (value.matches("READY:(149|153|157|161|165)")
                || value.matches("FALLBACK:([1-9]|1[0-3]):(not_allowed|switch_failed)")) return value;
        throw new IOException("fiveghz_unsafe:" + (value.matches("UNSAFE:[a-z_]{1,48}") ? value : "protocol"));
    }

    static boolean hasCompletion(String raw) {
        Matcher token = Pattern.compile("(?m)^GEELY_FIVEGHZ_DONE:(?:READY:[0-9]{1,3}|FALLBACK:[0-9]{1,2}:[a-z_]+|UNSAFE:[a-z_]+)\\r?$").matcher(raw);
        return token.find() && !token.find();
    }

    static void requireIdle(File controllerLock, File directory) throws IOException {
        File parent = controllerLock.getParentFile();
        // Android /data/local/tmp may be 0771: known-path traversal is sufficient; listing it is not.
        if (!parent.isDirectory() || !parent.canExecute() || controllerLock.exists())
            throw new IOException("fiveghz_writer_busy");
        if (!directory.exists()) return;
        File[] entries = directory.listFiles();
        if (entries == null) throw new IOException("fiveghz_writer_unknown");
        // The App may have died AFTER dispatch but BEFORE the helper took the global lock.
        // This pre-dispatch lease survives that gap. Never delete a previous process's lease.
        for (File entry : entries) {
            if (entry.getName().matches("prepare-[a-f0-9]{32}\\.lease"))
                throw new IOException("fiveghz_writer_busy");
        }
    }

    static String command(String dex, String nonce, String boot, long deadline) throws IOException {
        if (!dex.equals(GeelyFiveGhzHelper.DIRECTORY + "/helper.dex")
                || !nonce.matches("[a-f0-9]{32}") || !boot.matches("[a-f0-9-]{36}") || deadline <= 0)
            throw new IOException("fiveghz_arguments");
        return "ANDROID_DATA=" + GeelyUsbOemBridge.shellQuote(GeelyFiveGhzHelper.DIRECTORY + "/runtime")
                + " CLASSPATH=" + GeelyUsbOemBridge.shellQuote(dex)
                + " /system/bin/app_process /system/bin com.shilapi.xcertplay.compat.GeelyFiveGhzHelper "
                + nonce + " " + boot + " " + deadline + " 2>/dev/null";
    }

    private static File extract(Context context, File directory) throws IOException {
        if ((!directory.isDirectory() && !directory.mkdir()) || directory.getUsableSpace() < 12L * 1024 * 1024)
            throw new IOException("fiveghz_storage");
        File runtime = new File(directory, "runtime");
        if ((!runtime.isDirectory() && !runtime.mkdir()) || !runtime.getCanonicalFile().equals(runtime))
            throw new IOException("fiveghz_runtime");
        byte[] bytes = GeelyFiveGhzHelper.readLimited(context.getAssets().open("geely-fiveghz/helper.dex"), 1024 * 1024);
        if (bytes.length < 8 || !Arrays.equals(Arrays.copyOf(bytes, 8), new byte[] {'d','e','x','\n','0','3','5',0}))
            throw new IOException("fiveghz_dex");
        File dex = new File(directory, "helper.dex");
        if (!dex.getCanonicalFile().equals(dex)) throw new IOException("fiveghz_path");
        FileOutputStream output = new FileOutputStream(dex);
        try { output.write(bytes); } finally { output.close(); }
        return dex;
    }

    private static String nonce() {
        byte[] bytes = new byte[16]; RANDOM.nextBytes(bytes);
        StringBuilder hex = new StringBuilder();
        for (byte value : bytes) hex.append(String.format(java.util.Locale.US, "%02x", value & 255));
        return hex.toString();
    }
}
