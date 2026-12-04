package com.shilapi.xcertplay.compat;

import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Fixed one-shot root child started through the OEM bridge (see {@link GeelyForensicsBridge}).
 *
 * Snapshot mode, in order: hard-halt watchdog; uid 0 + verified H53 build; fixed-protocol argument
 * validation ({@link GeelyForensicsPolicy}); private lease carrying the nonce; current kernel boot id;
 * target pid is DiPlay (real uid + process name); output directory is the exact empty app-owned helper
 * directory of an open incident. Then read-only collection into memory as root, lease re-check, drop
 * to the app uid, and only then file creation (O_EXCL|O_NOFOLLOW). Never changes system state.
 * Prints exactly one {@code GEELY_FORENSICS_OK:} or {@code GEELY_FORENSICS_FAILED:<reason>} line.
 */
public final class GeelyForensicsHelper {
    static final String ENTRY_POINT = "com.shilapi.xcertplay.compat.GeelyForensicsHelper";
    /** Kept from the deadline for the uid drop and the in-memory → file write phase. */
    static final long WRITE_RESERVE_MS = 1_000L;

    private static volatile long haltAtElapsed;

    private GeelyForensicsHelper() { }

    public static void main(String[] arguments) {
        haltAtElapsed = SystemClock.elapsedRealtime() + GeelyForensicsPolicy.MAX_WINDOW_MS + 1_000L;
        Thread watchdog = new Thread(new Runnable() {
            @Override public void run() {
                for (;;) {
                    long left = haltAtElapsed - SystemClock.elapsedRealtime();
                    if (left <= 0) Runtime.getRuntime().halt(3);
                    try { Thread.sleep(Math.min(left, 200L)); } catch (InterruptedException ignored) { }
                }
            }
        }, "geely-forensics-expiry");
        watchdog.setDaemon(true);
        watchdog.start();
        String line;
        try {
            if (Process.myUid() != 0 || !GeelyForensicsPolicy.platform(Build.VERSION.SDK_INT, Build.BOARD, Build.DISPLAY))
                throw new IOException("forensics_platform_guard");
            if (arguments.length == 0 || !GeelyForensicsPolicy.Snapshot.MODE.equals(arguments[0]))
                throw new IOException("forensics_mode");
            GeelyForensicsPolicy.Snapshot request = GeelyForensicsPolicy.Snapshot.parse(arguments, SystemClock.elapsedRealtime());
            haltAtElapsed = request.deadline;
            line = token(snapshot(request));
        } catch (Throwable failure) {
            line = GeelyForensicsPolicy.FAILED_TOKEN + GeelyForensicsPolicy.reason(failure, "forensics_helper_failure");
        }
        System.out.println(line);
        System.out.flush();
        System.exit(0);
    }

    /**
     * OK only if the status file and at least one evidence file were written without any failure;
     * DEGRADED keeps the first failure; FAILED when cancelled, the status file failed, or nothing was
     * written. Never reports an unwritten result as success.
     */
    static String token(GeelyForensicsSnapshot.Persisted result) {
        if (result.cancelled) return GeelyForensicsPolicy.FAILED_TOKEN + "forensics_cancelled";
        if (!result.statusWritten) return GeelyForensicsPolicy.FAILED_TOKEN + "status_write_" + result.statusFailure;
        if (result.items > 0 && result.evidenceFiles() == 0) return GeelyForensicsPolicy.FAILED_TOKEN + "no_evidence_written";
        if (result.failures > 0) return GeelyForensicsPolicy.DEGRADED_TOKEN + result.summary() + " first_failure=" + result.firstFailure;
        return GeelyForensicsPolicy.OK_TOKEN + result.summary();
    }

    private static GeelyForensicsSnapshot.Persisted snapshot(final GeelyForensicsPolicy.Snapshot request) throws Exception {
        verifyLease(request);
        String boot = text("/proc/sys/kernel/random/boot_id", 64);
        if (!request.boot.equals(boot)) throw new IOException("forensics_boot_changed");
        if (GeelyForensicsPolicy.realUid(text("/proc/" + request.pid + "/status", 4096)) != request.appUid)
            throw new IOException("forensics_pid_uid");
        String name = text("/proc/" + request.pid + "/cmdline", 256);
        if (!(name.equals(GeelyForensicsPolicy.PACKAGE) || name.startsWith(GeelyForensicsPolicy.PACKAGE + "\u0000")
                || name.startsWith(GeelyForensicsPolicy.PACKAGE + ":"))) throw new IOException("forensics_pid_name");
        File output = request.output;
        if (!output.getCanonicalFile().equals(output) || !output.isDirectory()) throw new IOException("forensics_output_path");
        String[] existing = output.list();
        if (existing == null || existing.length != 0) throw new IOException("forensics_output_not_empty");
        if (ownerUid(output) != request.appUid) throw new IOException("forensics_output_owner");

        long budgetMs = request.deadline - SystemClock.elapsedRealtime() - WRITE_RESERVE_MS;
        if (budgetMs <= 0) throw new IOException("forensics_expired");
        GeelyForensicsSnapshot snapshot = new GeelyForensicsSnapshot(new RealEnv(), request.maxBytes, request.maxFiles,
                System.nanoTime() + budgetMs * 1_000_000L);
        snapshot.collect(request.pid, request.tids);

        // The app deletes the lease when it stops waiting: then nothing may be written any more.
        verifyLease(request);
        dropTo(request.appUid);
        // Sampled AFTER the drop (supplementary groups are not cleared on API 18 Java; recorded as found).
        String groups = statusLine("/proc/self/status", "Groups:");
        String preamble = "mode=snapshot uid=" + Process.myUid() + " groups_after_drop=" + groups
                + " pid=" + request.pid + " tids=" + request.tids.length + " collected_bytes=" + snapshot.collectedBytes() + "\n";
        // Re-checked before every file: a cancelled request stops creating files at once.
        return snapshot.persist(output, NoFollowWriter.INSTANCE, preamble, new GeelyForensicsSnapshot.Guard() {
            @Override public boolean proceed() {
                try { verifyLease(request); return true; }
                catch (IOException cancelled) { return false; }
            }
        });
    }

    static void verifyLease(GeelyForensicsPolicy.Snapshot request) throws IOException {
        if (SystemClock.elapsedRealtime() >= request.deadline) throw new IOException("forensics_expired");
        File lease = request.lease;
        if (!lease.getCanonicalFile().equals(lease) || !lease.isFile()) throw new IOException("forensics_cancelled");
        if (!request.nonce.equals(text(lease.getPath(), 64))) throw new IOException("forensics_cancelled");
    }

    private static String text(String path, int limit) throws IOException {
        GeelyForensicsSnapshot.Read read = GeelyForensicsSnapshot.readFile(new File(path), limit);
        if (read.data == null) throw new IOException("forensics_read_" + (read.status.startsWith("MISSING") ? "missing" : "denied"));
        return new String(read.data, GeelyForensicsSnapshot.UTF8).trim();
    }

    private static String statusLine(String path, String prefix) {
        try {
            for (String line : text(path, 4096).split("\n"))
                if (line.startsWith(prefix)) return line.substring(prefix.length()).trim().replace('\t', ' ').replace(' ', ',');
            return "UNKNOWN_MISSING";
        } catch (IOException failure) {
            return "UNKNOWN_UNREADABLE";
        }
    }

    /** API 18: libcore.io.Libcore.os.lstat(path).st_uid (hidden but present on the verified build). */
    private static int ownerUid(File file) throws Exception {
        Object os = libcoreOs();
        Object stat = os.getClass().getMethod("lstat", String.class).invoke(os, file.getPath());
        return stat.getClass().getField("st_uid").getInt(stat);
    }

    private static Object libcoreOs() throws Exception {
        return Class.forName("libcore.io.Libcore").getField("os").get(null);
    }

    private static void dropTo(int uid) throws Exception {
        int gid = (Integer) Process.class.getDeclaredMethod("setGid", Integer.TYPE).invoke(null, uid);
        int user = (Integer) Process.class.getDeclaredMethod("setUid", Integer.TYPE).invoke(null, uid);
        if (gid != 0 || user != 0 || Process.myUid() != uid) throw new IOException("forensics_uid_drop");
    }

    /** O_WRONLY|O_CREAT|O_EXCL|O_NOFOLLOW, mode 0600, as the (already dropped) app uid. */
    static final class NoFollowWriter implements GeelyForensicsSnapshot.Writer {
        static final NoFollowWriter INSTANCE = new NoFollowWriter();

        @Override public OutputStream create(File file) throws IOException {
            try {
                Object os = libcoreOs();
                Class<?> constants = Class.forName("libcore.io.OsConstants");
                int flags = flag(constants, "O_WRONLY") | flag(constants, "O_CREAT") | flag(constants, "O_EXCL")
                        | flag(constants, "O_NOFOLLOW");
                Method open = os.getClass().getMethod("open", String.class, Integer.TYPE, Integer.TYPE);
                FileDescriptor descriptor = (FileDescriptor) open.invoke(os, file.getPath(), flags, 0600);
                return new FileOutputStream(descriptor) {
                    @Override public void close() throws IOException {
                        try { closeDescriptor(descriptor); } finally { super.close(); }
                    }
                };
            } catch (java.lang.reflect.InvocationTargetException failure) {
                throw new IOException("create_refused");
            } catch (IOException failure) {
                throw failure;
            } catch (Exception failure) {
                throw new IOException("create_unsupported");
            }
        }

        private static int flag(Class<?> constants, String name) throws Exception {
            Field field = constants.getField(name);
            return field.getInt(null);
        }

        /** FileOutputStream(FileDescriptor) does not own the descriptor: close it explicitly. */
        private static void closeDescriptor(FileDescriptor descriptor) throws IOException {
            try {
                Object os = libcoreOs();
                os.getClass().getMethod("close", FileDescriptor.class).invoke(os, descriptor);
            } catch (Exception failure) {
                throw new IOException("close_failed");
            }
        }
    }

    /** Fixed read-only tools: bounded output, one deadline, exitValue polling (no waitFor(timeout) on API 18). */
    static final class RealEnv implements GeelyForensicsSnapshot.Env {
        @Override public File procRoot() { return new File("/proc"); }
        @Override public long nanoTime() { return System.nanoTime(); }

        @Override public GeelyForensicsSnapshot.Result run(String[] command, long deadlineNanos, int limitBytes) {
            final java.lang.Process child;
            try {
                child = new ProcessBuilder(command).redirectErrorStream(true).start();
            } catch (IOException failure) {
                return new GeelyForensicsSnapshot.Result(new File(command[0]).exists() ? "START_DENIED" : "MISSING", null);
            }
            final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            final AtomicBoolean truncated = new AtomicBoolean();
            final int limit = limitBytes;
            Thread reader = new Thread(new Runnable() {
                @Override public void run() {
                    byte[] chunk = new byte[8192];
                    try {
                        InputStream input = child.getInputStream();
                        int count;
                        while ((count = input.read(chunk)) != -1) {
                            synchronized (buffer) {
                                int room = limit - buffer.size();
                                if (count > room) {
                                    buffer.write(chunk, 0, Math.max(0, room));
                                    truncated.set(true);
                                    child.destroy();
                                    return;
                                }
                                buffer.write(chunk, 0, count);
                            }
                        }
                    } catch (IOException ignored) {
                        // Stream closed by destroy(): the status below already says why.
                    }
                }
            }, "geely-forensics-read");
            reader.setDaemon(true);
            reader.start();
            Integer exit = null;
            while (exit == null && System.nanoTime() < deadlineNanos) {
                try { exit = child.exitValue(); }
                catch (IllegalThreadStateException running) {
                    try { Thread.sleep(20); } catch (InterruptedException ignored) { }
                }
            }
            if (exit == null) child.destroy();
            try { reader.join(200); } catch (InterruptedException ignored) { }
            byte[] output;
            synchronized (buffer) { output = buffer.toByteArray(); }
            String status = truncated.get() ? "TRUNCATED_LIMIT" : exit == null ? "TIMEOUT" : exit == 0 ? "OK" : "EXIT_" + exit;
            return new GeelyForensicsSnapshot.Result(status, output);
        }
    }
}
