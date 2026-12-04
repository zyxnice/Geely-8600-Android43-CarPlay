package com.shilapi.xcertplay.compat;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * Read-only evidence collection for {@link GeelyForensicsHelper} snapshot mode, in two phases:
 *
 * 1. {@link #collect} runs as root and only READS (/proc files, fixed read-only tools) into memory.
 *    Nothing is written to disk in this phase.
 * 2. {@link #persist} runs after the helper dropped to the app uid, so every file is created with the
 *    app's own permissions: a link planted in the app-owned output directory gains nothing.
 *
 * Hard limits are enforced by this writer itself, not only by the caller's accounting: at most
 * {@code maxFiles} files (one kept for {@code helper-status.txt}) and {@code maxBytes} bytes in total,
 * collection stops at the local deadline. Sources are copied raw and only truncated at the budget;
 * every item's outcome (OK / MISSING / DENIED_OR_UNREADABLE / TIMEOUT / TRUNCATED_*) is listed.
 * Pure Java 8 against API-18 stubs: no Kotlin, no AndroidX.
 */
final class GeelyForensicsSnapshot {
    static final Charset UTF8 = Charset.forName("UTF-8");
    static final String STATUS_FILE = "helper-status.txt";
    /** Space kept back so the status file can always be written. */
    static final int STATUS_RESERVE = 8 * 1024;
    static final int THREAD_FILE_LIMIT = 64 * 1024;
    static final int PROC_NET_FILE_LIMIT = 512 * 1024;

    static final String[] THREAD_FILES = {"stack", "wchan", "stat", "status", "syscall"};
    static final String[] PROC_NET_FILES = {"tcp", "tcp6", "snmp", "netstat", "dev", "wireless", "arp", "route"};
    static final String[][] COMMANDS = {
        {"dmesg.txt", "/system/bin/dmesg"},
        {"logcat-main-system.txt", "/system/bin/logcat", "-d", "-v", "threadtime", "-b", "main", "-b", "system"},
        {"dumpsys-wifi.txt", "/system/bin/dumpsys", "wifi"},
    };

    /** Environment seam (real: /proc and /system/bin; tests: temp directories and fakes). */
    interface Env {
        File procRoot();
        /** Runs a fixed command, reading at most {@code limitBytes}; never past {@code deadlineNanos}. */
        Result run(String[] command, long deadlineNanos, int limitBytes);
        long nanoTime();
    }

    /** Creates one new file without following links (real: O_CREAT|O_EXCL|O_NOFOLLOW). */
    interface Writer {
        OutputStream create(File file) throws IOException;
    }

    static final class Result {
        final String status;
        final byte[] output;
        Result(String status, byte[] output) { this.status = status; this.output = output; }
    }

    static final class Item {
        final String name;
        final byte[] data;
        final String status;
        Item(String name, byte[] data, String status) { this.name = name; this.data = data; this.status = status; }
    }

    private final Env env;
    private final long maxBytes;
    private final int maxFiles;
    private final long deadlineNanos;
    private final List<Item> items = new ArrayList<Item>();
    private final List<String> skipped = new ArrayList<String>();
    private long collected;

    GeelyForensicsSnapshot(Env env, long maxBytes, int maxFiles, long deadlineNanos) {
        if (maxBytes <= STATUS_RESERVE || maxFiles < 2) throw new IllegalArgumentException("limits");
        this.env = env;
        this.maxBytes = maxBytes;
        this.maxFiles = maxFiles;
        this.deadlineNanos = deadlineNanos;
    }

    /** Phase 1 (root, read-only): gathers items into memory within the byte/file/time limits. */
    void collect(int pid, int[] tids) {
        File proc = env.procRoot();
        for (int tid : tids) {
            if (expired("thread-" + tid + ".txt")) continue;
            ByteArrayOutputStream thread = new ByteArrayOutputStream();
            boolean partial = false;
            for (String name : THREAD_FILES) {
                File source = new File(proc, pid + "/task/" + tid + "/" + name);
                append(thread, "== " + name + "\n");
                Read read = readFile(source, THREAD_FILE_LIMIT);
                if (read.data == null) { append(thread, "STATUS " + read.status + "\n"); partial = true; }
                else {
                    thread.write(read.data, 0, read.data.length);
                    append(thread, "OK".equals(read.status) ? "\n" : "\nSTATUS " + read.status + "\n");
                }
            }
            add("thread-" + tid + ".txt", thread.toByteArray(), partial ? "PARTIAL" : "OK");
        }
        // Small, high-value sources first: a log flood must not starve /proc/net of budget.
        if (!expired("proc-net.txt")) {
            ByteArrayOutputStream net = new ByteArrayOutputStream();
            boolean partial = false;
            for (String name : PROC_NET_FILES) {
                Read read = readFile(new File(proc, "net/" + name), PROC_NET_FILE_LIMIT);
                append(net, "== /proc/net/" + name + "\n");
                if (read.data == null) { append(net, "STATUS " + read.status + "\n"); partial = true; }
                else {
                    net.write(read.data, 0, read.data.length);
                    if (!"OK".equals(read.status)) append(net, "STATUS " + read.status + "\n");
                }
            }
            add("proc-net.txt", net.toByteArray(), partial ? "PARTIAL" : "OK");
        }
        for (String[] spec : COMMANDS) {
            String name = spec[0];
            if (expired(name)) continue;
            String[] command = new String[spec.length - 1];
            System.arraycopy(spec, 1, command, 0, command.length);
            Result result = env.run(command, deadlineNanos, remaining());
            add(name, result.output == null ? new byte[0] : result.output, result.status);
        }
    }

    /**
     * Phase 2 (app uid): writes the collected items, then the status file. Returns the summary body
     * ("files=N bytes=M items=K") for the stdout token.
     */
    String persist(File output, Writer writer, String preamble) {
        StringBuilder status = new StringBuilder(preamble);
        for (String line : skipped) status.append(line).append('\n');
        int files = 0;
        long written = 0;
        for (Item item : items) {
            if (files >= maxFiles - 1) {
                status.append(item.name).append(" SKIPPED max_files=").append(maxFiles).append('\n');
                continue;
            }
            long room = maxBytes - STATUS_RESERVE - written;
            int count = (int) Math.max(0, Math.min(item.data.length, room));
            String outcome = write(writer, new File(output, item.name), item.data, count);
            if (outcome.equals("written")) { files++; written += count; }
            status.append(item.name).append(' ').append(item.status)
                    .append(count < item.data.length ? ";TRUNCATED_BUDGET" : "")
                    .append(" bytes=").append(count).append(" source_bytes=").append(item.data.length)
                    .append(' ').append(outcome).append('\n');
        }
        byte[] text = status.toString().getBytes(UTF8);
        int count = (int) Math.max(0, Math.min(text.length, maxBytes - written));
        if (files < maxFiles && write(writer, new File(output, STATUS_FILE), text, count).equals("written")) {
            files++;
            written += count;
        }
        return "files=" + files + " bytes=" + written + " items=" + items.size();
    }

    long collectedBytes() { return collected; }
    List<Item> items() { return items; }

    private boolean expired(String name) {
        if (env.nanoTime() < deadlineNanos) return false;
        skipped.add(name + " SKIPPED deadline");
        return true;
    }

    private int remaining() {
        long room = maxBytes - STATUS_RESERVE - collected;
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, room));
    }

    private void add(String name, byte[] data, String status) {
        if (items.size() >= maxFiles - 1) {
            skipped.add(name + " SKIPPED max_files=" + maxFiles);
            return;
        }
        int count = Math.min(data.length, remaining());
        byte[] kept = data;
        String outcome = status;
        if (count < data.length) {
            kept = new byte[count];
            System.arraycopy(data, 0, kept, 0, count);
            outcome = status + ";TRUNCATED_BUDGET";
        }
        collected += kept.length;
        items.add(new Item(name, kept, outcome));
    }

    private static String write(Writer writer, File file, byte[] data, int count) {
        OutputStream stream = null;
        try {
            stream = writer.create(file);
            stream.write(data, 0, count);
            stream.flush();
            stream.close();
            stream = null;
            return "written";
        } catch (IOException failure) {
            String reason = failure.getMessage();
            return "WRITE_ERROR:" + (reason != null && reason.matches("[a-z_]{1,64}") ? reason : failure.getClass().getSimpleName());
        } finally {
            if (stream != null) try { stream.close(); } catch (IOException ignored) { }
        }
    }

    private static void append(ByteArrayOutputStream buffer, String text) {
        byte[] bytes = text.getBytes(UTF8);
        buffer.write(bytes, 0, bytes.length);
    }

    static final class Read {
        final byte[] data;
        final String status;
        Read(byte[] data, String status) { this.data = data; this.status = status; }
    }

    /** Raw bounded read; failure is MISSING or DENIED_OR_UNREADABLE, never an empty success. */
    static Read readFile(File file, int limit) {
        InputStream input = null;
        try {
            input = new FileInputStream(file);
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int count;
            boolean truncated = false;
            while ((count = input.read(chunk)) != -1) {
                int room = limit - buffer.size();
                if (count > room) { buffer.write(chunk, 0, room); truncated = true; break; }
                buffer.write(chunk, 0, count);
            }
            return new Read(buffer.toByteArray(), truncated ? "TRUNCATED_SOURCE_LIMIT" : "OK");
        } catch (IOException failure) {
            return new Read(null, file.exists() ? "DENIED_OR_UNREADABLE" : "MISSING");
        } finally {
            if (input != null) try { input.close(); } catch (IOException ignored) { }
        }
    }
}
