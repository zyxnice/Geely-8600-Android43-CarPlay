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
    /** After cancelling (lease deleted), how long to wait for the helper's exit to be confirmed. */
    static final long CONFIRM_GRACE_MS = 2_000L;
    private static final SecureRandom RANDOM = new SecureRandom();
    /**
     * ONE in-flight OEM call per process, shared by every Bridge instance and runtime generation: a
     * Binder call that never returns keeps it busy, so no further waiting threads are ever created.
     */
    private static final AtomicBoolean FLIGHT = new AtomicBoolean();
    private static final Object IDLE = new Object();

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

    /** The verified H53 build (API 18 / C3ALFUS / 06.03.08600.H53.00060) the forensics module runs on. */
    public static boolean platformSupported() {
        return GeelyForensicsPolicy.platform(Build.VERSION.SDK_INT, Build.BOARD, Build.DISPLAY);
    }

    /**
     * Requests one snapshot into [output] (an open incident's helper directory). Returns
     * {@code OK:<summary>}, {@code DEGRADED:<summary> first_failure=..}, {@code FAILED:<reason>},
     * {@code TIMEOUT:writer_stopped} (cancelled, exit confirmed), {@code TIMEOUT:writer_unconfirmed}
     * (cancelled, exit NOT confirmed: the directory may still change), {@code SKIPPED:<reason>},
     * {@code UNAVAILABLE:<reason>} or {@code ERROR:<reason>}; never throws.
     */
    public String snapshot(File output, int pid, int[] tids, long maxBytes, long timeoutMillis) {
        if (!"OK".equals(status)) return status;
        if (!FLIGHT.compareAndSet(false, true)) return "SKIPPED:bridge_busy";
        boolean handedOff = false;
        File lease = null;
        try {
            long window = Math.max(MIN_WINDOW_MS, Math.min(timeoutMillis, GeelyForensicsPolicy.MAX_WINDOW_MS));
            long deadline = clock.elapsedRealtime() + window;
            String nonce = nonce();
            int[] bounded = tids.length > GeelyForensicsPolicy.MAX_TIDS ? java.util.Arrays.copyOf(tids, GeelyForensicsPolicy.MAX_TIDS) : tids;
            // No link anywhere on the path (canonical == absolute); the wire form is the given '/'-path, which the
            // protocol's exact pattern must match (identical to the canonical path on the device).
            if (!output.getCanonicalFile().equals(output.getAbsoluteFile())) throw new IOException("forensics_output_path");
            GeelyForensicsPolicy.Snapshot request = new GeelyForensicsPolicy.Snapshot(deadline, nonce, bootId,
                    appUid, pid, bounded, output,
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
                        done.countDown();
                        endFlight();
                    }
                }
            }, "geely-forensics-bridge");
            call.setDaemon(true);
            handedOff = true;
            call.start();
            long wait = deadline - clock.elapsedRealtime() + WAIT_MARGIN_MS;
            boolean interrupted = false;
            boolean finished;
            try { finished = done.await(Math.max(0, wait), TimeUnit.MILLISECONDS); }
            catch (InterruptedException stop) { interrupted = true; finished = false; }
            if (!finished) {
                // Cancel: the helper re-checks the lease before EVERY file it creates. Then wait a bounded
                // grace for the call to return (the OEM daemon returns only after the child exited).
                lease.delete();
                boolean stopped = awaitLatch(done, CONFIRM_GRACE_MS);
                if (interrupted) Thread.currentThread().interrupt();
                return stopped ? "TIMEOUT:writer_stopped" : "TIMEOUT:writer_unconfirmed";
            }
            if (interrupted) Thread.currentThread().interrupt();
            Object value = result.get();
            // The Binder call failed: the helper child's exit is NOT observed (only its own hard deadline bounds it).
            if (value instanceof Throwable) return "ERROR:transport_" + GeelyForensicsPolicy.reason((Throwable) value, "failure");
            return parse((String) value);
        } catch (Exception failure) {
            return "ERROR:" + GeelyForensicsPolicy.reason(failure, failure.getClass().getSimpleName());
        } finally {
            if (!handedOff) {
                if (lease != null) lease.delete();
                endFlight();
            }
        }
    }

    private static boolean awaitLatch(CountDownLatch latch, long millis) {
        long end = System.nanoTime() + millis * 1_000_000L;
        boolean interrupted = false;
        try {
            for (;;) {
                long left = end - System.nanoTime();
                try { return latch.await(Math.max(0, left), TimeUnit.NANOSECONDS); }
                catch (InterruptedException stop) { interrupted = true; }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void endFlight() {
        synchronized (IDLE) {
            FLIGHT.set(false);
            IDLE.notifyAll();
        }
    }

    /** True when no OEM call of this process is in flight (a previous helper's exit was observed). */
    public static boolean flightIdle() { return !FLIGHT.get(); }

    /** Waits up to [millis] for the process-wide flight to end. */
    public static boolean awaitIdle(long millis) {
        long end = System.nanoTime() + millis * 1_000_000L;
        synchronized (IDLE) {
            while (FLIGHT.get()) {
                long left = (end - System.nanoTime()) / 1_000_000L;
                if (left <= 0) return false;
                try { IDLE.wait(left); } catch (InterruptedException stop) { Thread.currentThread().interrupt(); return !FLIGHT.get(); }
            }
            return true;
        }
    }

    /**
     * Starts header-only capture into files/forensics/capture/capture-<nonce> (created by the app). Writes the
     * lease, runs the synchronous "capture-check" (validation only, writes nothing), then launches the detached
     * loop. Returns:
     * <ul>
     * <li>{@code LAUNCHED} - the shell reported the detached start; RUNNING is NOT implied: the caller
     *     confirms it from the nonce-tagged status.txt;</li>
     * <li>{@code LAUNCH_UNCONFIRMED:<reason>} - the launch call did not confirm; a writer MAY exist (the lease
     *     is cancelled; the caller must confirm its absence with {@link #writerAlive} before releasing);</li>
     * <li>anything else - nothing was launched (lease cancelled).</li>
     * </ul>
     */
    public String startCapture(CaptureLease lease, String interfaceName, long segmentBytes, int maxSegments, int controlPort,
            String library, long lifetimeMillis) {
        if (!"OK".equals(status)) return status;
        try {
            GeelyForensicsPolicy.Capture check = new GeelyForensicsPolicy.Capture(GeelyForensicsPolicy.Capture.CHECK,
                    lease.nonce, bootId, appUid, interfaceName, segmentBytes, new File(library), lifetimeMillis, controlPort, maxSegments);
            GeelyForensicsPolicy.Capture.parse(check.arguments()); // local pre-check, same rules as the helper
            GeelyForensicsPolicy.Capture run = new GeelyForensicsPolicy.Capture(GeelyForensicsPolicy.Capture.RUN,
                    lease.nonce, bootId, appUid, interfaceName, segmentBytes, new File(library), lifetimeMillis, controlPort, maxSegments);
            final String checkCommand = command(GeelyForensicsCapture.ENTRY_POINT, check.arguments(), "");
            final String launchCommand = captureLaunchCommand(run.arguments());
            lease.renew();
            String checked = call(checkCommand, GeelyForensicsPolicy.MAX_WINDOW_MS);
            if (!checked.contains(GeelyForensicsPolicy.CAPTURE_READY_TOKEN)) {
                lease.cancel();
                if (checked.startsWith("SKIPPED")) return checked;
                return checked.startsWith("TIMEOUT") || checked.startsWith("ERROR")
                        ? "CHECK_" + checked : parse(checked).replace("OK:", "FAILED:unexpected_");
            }
            String launched = call(launchCommand, MIN_WINDOW_MS);
            if (launched.startsWith("SKIPPED:")) { lease.cancel(); return launched; } // never sent
            if (!launched.contains(GeelyForensicsPolicy.CAPTURE_LAUNCHED_TOKEN)) {
                lease.cancel();
                String reason = launched.startsWith("TIMEOUT") || launched.startsWith("ERROR") ? launched.replace(':', '_') : "no_token";
                return "LAUNCH_UNCONFIRMED:" + reason;
            }
            return "LAUNCHED";
        } catch (Exception failure) {
            lease.cancel();
            return "ERROR:" + GeelyForensicsPolicy.reason(failure, failure.getClass().getSimpleName());
        }
    }

    /**
     * Is a helper process carrying [nonce] in its command line alive? Scans /proc/[pid]/cmdline. Returns TRUE on
     * a match, FALSE only if every existing process was readable and none matched, and null (UNKNOWN, never
     * "dead") if /proc cannot be listed or any still-existing process's command line could not be read.
     */
    public static Boolean writerAlive(String nonce) { return writerAlive(new File("/proc"), nonce); }

    /** Reads one /proc/<pid>/cmdline; a seam so a denied read can be tested deterministically on any host. */
    interface CmdlineReader { byte[] read(File cmdline); }

    static final CmdlineReader FILE_READER = new CmdlineReader() {
        @Override public byte[] read(File cmdline) { return GeelyForensicsSnapshot.readFile(cmdline, 4096).data; }
    };

    static Boolean writerAlive(File proc, String nonce) { return writerAlive(proc, nonce, FILE_READER); }

    static Boolean writerAlive(File proc, String nonce, CmdlineReader reader) {
        if (nonce == null || !GeelyForensicsPolicy.NONCE.matcher(nonce).matches()) return Boolean.FALSE;
        String[] entries = proc.list();
        if (entries == null) return null;
        byte[] needle = nonce.getBytes(GeelyForensicsSnapshot.UTF8);
        boolean unknown = false;
        for (String entry : entries) {
            if (!entry.matches("[0-9]{1,9}")) continue;
            File process = new File(proc, entry);
            byte[] data = reader.read(new File(process, "cmdline"));
            if (data != null) {
                if (contains(data, needle)) return Boolean.TRUE;
            } else if (process.exists()) {
                // A live process we cannot inspect could be the writer: never conclude "gone" from it.
                unknown = true;
            } // else: the process exited between listing and reading
        }
        return unknown ? null : Boolean.FALSE;
    }

    private static boolean contains(byte[] haystack, byte[] needle) {
        outer:
        for (int start = 0; start + needle.length <= haystack.length; start++) {
            for (int index = 0; index < needle.length; index++) if (haystack[start + index] != needle[index]) continue outer;
            return true;
        }
        return false;
    }

    /** Bounded single-flight raw call; returns the raw output, or TIMEOUT:/SKIPPED:/ERROR: text. */
    private String call(final String command, long waitMillis) {
        if (!FLIGHT.compareAndSet(false, true)) return "SKIPPED:bridge_busy";
        final AtomicReference<Object> result = new AtomicReference<Object>();
        final CountDownLatch done = new CountDownLatch(1);
        Thread worker = new Thread(new Runnable() {
            @Override public void run() {
                try { result.set(transport.execute(command)); }
                catch (Throwable failure) { result.set(failure); }
                finally { done.countDown(); endFlight(); }
            }
        }, "geely-forensics-bridge");
        worker.setDaemon(true);
        try {
            worker.start();
        } catch (Throwable failure) {
            endFlight();
            return "ERROR:thread_start";
        }
        boolean finished;
        try { finished = done.await(waitMillis + WAIT_MARGIN_MS, TimeUnit.MILLISECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); finished = false; }
        if (!finished) return "TIMEOUT:bridge_wait";
        Object value = result.get();
        if (value instanceof Throwable) return "ERROR:" + GeelyForensicsPolicy.reason((Throwable) value, value.getClass().getSimpleName());
        return value == null ? "" : (String) value;
    }

    /**
     * App side of the capture lease: fixed-width "<nonce> <19-digit counter>\n" rewritten IN PLACE (the
     * helper keeps the file open; a rename would hide renewals from it). Cancel truncates first, so
     * an open descriptor sees the cancellation at once, then unlinks.
     */
    public static final class CaptureLease {
        final String nonce;
        private final File file;
        private long counter;
        private boolean cancelled;

        public CaptureLease(File privateDirectory, String nonce) throws IOException {
            if (!GeelyForensicsPolicy.NONCE.matcher(nonce).matches()) throw new IOException("forensics_nonce");
            this.nonce = nonce;
            this.file = new File(privateDirectory, "capture-" + nonce + ".lease");
        }

        public static String newNonce() { return nonce(); }

        public File file() { return file; }

        public synchronized void renew() throws IOException {
            if (cancelled) throw new IOException("forensics_cancelled");
            counter++;
            String text = nonce + " " + String.format(java.util.Locale.US, "%019d", counter) + "\n";
            java.io.RandomAccessFile output = new java.io.RandomAccessFile(file, "rw");
            try {
                output.seek(0);
                output.write(text.getBytes("US-ASCII"));
            } finally { output.close(); }
        }

        public synchronized void cancel() {
            cancelled = true;
            try {
                java.io.RandomAccessFile output = new java.io.RandomAccessFile(file, "rw");
                try { output.setLength(0); } finally { output.close(); }
            } catch (IOException ignored) {
                // Absent or unwritable: deletion below still ends it, the helper then times out (10 s).
            }
            file.delete();
        }

        public synchronized long counter() { return counter; }
    }

    boolean inFlightForTest() { return FLIGHT.get(); }

    static String parse(String output) {
        String captured = output == null ? "" : output;
        String summary = "(files=[0-9]{1,3} bytes=[0-9]{1,9} items=[0-9]{1,3} truncated=[0-9]{1,3} skipped=[0-9]{1,3}";
        Matcher ok = Pattern.compile(Pattern.quote(GeelyForensicsPolicy.OK_TOKEN) + summary + ")").matcher(captured);
        if (ok.find()) return "OK:" + ok.group(1);
        Matcher degraded = Pattern.compile(Pattern.quote(GeelyForensicsPolicy.DEGRADED_TOKEN) + summary
                + " first_failure=[A-Za-z0-9_.-]{1,64}:[a-z_]{1,48})").matcher(captured);
        if (degraded.find()) return "DEGRADED:" + degraded.group(1);
        Matcher failed = Pattern.compile(Pattern.quote(GeelyForensicsPolicy.FAILED_TOKEN) + "([a-z_]{1,64})").matcher(captured);
        if (failed.find()) return "FAILED:" + failed.group(1);
        return "FAILED:no_verified_response_" + (captured.isEmpty() ? "empty" : "unparsed_" + captured.length());
    }

    /** Fixed command form; every argument is single-quoted, and the whole line must fit the OEM limit. */
    static String command(String[] arguments) throws IOException {
        return command(GeelyForensicsHelper.ENTRY_POINT, arguments, "");
    }

    /** Detached capture launch: every standard FD is detached so the Binder call returns at once. */
    static String captureLaunchCommand(String[] arguments) throws IOException {
        return command(GeelyForensicsCapture.ENTRY_POINT, arguments,
                " </dev/null >/dev/null & echo " + GeelyForensicsPolicy.CAPTURE_LAUNCHED_TOKEN);
    }

    static String command(String entryPoint, String[] arguments, String suffix) throws IOException {
        if (!GeelyForensicsHelper.ENTRY_POINT.equals(entryPoint) && !GeelyForensicsCapture.ENTRY_POINT.equals(entryPoint))
            throw new IOException("helper_entry_point");
        StringBuilder command = new StringBuilder("ANDROID_DATA=");
        command.append(GeelyUsbOemBridge.shellQuote(GeelyForensicsPolicy.PRIVATE_DIRECTORY + "/runtime"));
        command.append(" CLASSPATH=").append(GeelyUsbOemBridge.shellQuote(GeelyForensicsPolicy.PRIVATE_DIRECTORY + "/helper.dex"));
        command.append(" /system/bin/app_process /system/bin ").append(entryPoint);
        for (String argument : arguments) command.append(' ').append(GeelyUsbOemBridge.shellQuote(argument));
        command.append(" 2>/dev/null").append(suffix);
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
            if (file.getName().matches("(snapshot|capture)-[a-f0-9]{32}\\.lease") && file.isFile()) file.delete();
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
