package com.shilapi.xcertplay.compat;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;

/** Fixed root child whose mount lifetime is tied to an authenticated wired-session socket. */
public final class GeelyUsbChargeHelper implements GeelyUsbChargePolicy.Port {
    static final String ENTRY_POINT = "com.shilapi.xcertplay.compat.GeelyUsbChargeHelper";
    static final int SOCKET_TIMEOUT_MS = 5000;
    private static final String TAG = "GeelyUsbCharge";
    private static final String OTG = "/sys/class/otg_peripheral/";
    private final GeelyUsbFdHelper.Request request;
    private final DataInputStream input;
    private final DataOutputStream output;
    private final File directory;
    private final File source;
    private final int appPid;
    private final long startupDeadline;
    private final File startupLease;
    private FileInputStream actualMode;
    private GeelyUsbChargeMounts.Entry installed;
    private GeelyUsbChargeMounts.Entry installedSource;
    private boolean mounted;
    private boolean sourceMounted;
    private boolean createdDirectory;
    private long lastHeartbeat;
    private int writerPid;
    private String protectedMode;
    private boolean armed;

    private GeelyUsbChargeHelper(LocalSocket socket, GeelyUsbFdHelper.Request request, long deadline) throws IOException {
        this.request = request;
        startupDeadline = deadline;
        startupLease = GeelyUsbChargeStartup.lease(request.nonce);
        input = new DataInputStream(GeelyUsbFdHelper.inputWithoutDescriptors(socket));
        output = new DataOutputStream(socket.getOutputStream());
        appPid = socket.getPeerCredentials().getPid();
        directory = new File(GeelyUsbChargeMounts.DIRECTORY, "charge-" + request.nonce);
        source = new File(directory, "mode");
        if (!directory.getCanonicalFile().equals(directory) || !source.getCanonicalFile().equals(source))
            throw new IOException("charge_private_path");
    }

    public static void main(String[] arguments) {
        LocalServerSocket singleton = null;
        LocalSocket socket = null;
        GeelyUsbChargeHelper helper = null;
        try {
            if (arguments.length != 12 || !arguments[11].matches("[0-9]{1,16}"))
                throw new IOException("charge_arguments");
            GeelyUsbFdHelper.Request expected = GeelyUsbFdHelper.Request.parse(Arrays.copyOf(arguments, 11));
            long deadline = Long.parseLong(arguments[11]);
            if (expected.configuration != 0 || expected.identity.busNumber != 1
                    || Process.myUid() != 0 || !GeelyUsbRuntimePolicy.matches(
                            Build.VERSION.SDK_INT, Build.BOARD, Build.DISPLAY, true))
                throw new IOException("charge_platform_guard");
            // The singleton is held until cleanup is verified. A rejected instance must
            // never remove mounts belonging to an older, still-live helper.
            socket = new LocalSocket();
            socket.connect(new LocalSocketAddress(expected.socketName, LocalSocketAddress.Namespace.ABSTRACT));
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            if (socket.getPeerCredentials().getUid() != expected.appUid) throw new IOException("charge_app_uid");
            DataInputStream input = new DataInputStream(GeelyUsbFdHelper.inputWithoutDescriptors(socket));
            if (!expected.matches(GeelyUsbFdHelper.readRequest(input, expected.socketName, expected.appUid)))
                throw new IOException("charge_request_identity");
            singleton = new LocalServerSocket("geely_usb_charge_guard");
            helper = new GeelyUsbChargeHelper(socket, expected, deadline);
            helper.requireStartup();
            removeOrphan();
            GeelyUsbChargePolicy.run(helper);
            // STOPPED acknowledges actual unmount, not merely receipt of STOP.
            helper.output.writeByte(2);
            helper.output.flush();
        } catch (Exception failure) {
            Log.e(TAG, "USB charging guard ended: " + failure.getMessage(), failure);
            if (socket != null) {
                try {
                    DataOutputStream output = new DataOutputStream(socket.getOutputStream());
                    output.writeByte(0);
                    output.writeUTF(failure.getMessage() == null ? "charge_guard_failed" : failure.getMessage());
                    output.flush();
                } catch (IOException disconnected) { Log.d(TAG, "Guard peer already closed"); }
            }
        } finally {
            if (helper != null && helper.actualMode != null) {
                try { helper.actualMode.close(); } catch (IOException failure) { Log.w(TAG, "Real-mode FD close failed", failure); }
            }
            if (socket != null) try { socket.close(); } catch (IOException ignored) { }
            if (singleton != null) try { singleton.close(); } catch (IOException ignored) { }
        }
    }

    @Override public void openActualMode() throws Exception {
        requireStartup();
        // Resolve every participating namespace before creating a cover, so a
        // failed verification cannot omit the OEM writer from cleanup checks.
        writerPid = systemServerPid();
        requireUncovered(appPid);
        requireUncovered(writerPid);
        GeelyUsbChargeMounts mounts = mounts(Process.myPid());
        if (!new File(GeelyUsbChargeMounts.TARGET).getCanonicalPath().equals(GeelyUsbChargeMounts.TARGET))
            throw new IOException("charge_target_alias");
        if (mounts.cover() != null || !"sysfs".equals(mounts.containing(GeelyUsbChargeMounts.TARGET).type))
            throw new IOException("charge_original_sysfs");
        actualMode = new FileInputStream(GeelyUsbChargeMounts.TARGET);
        // sysfs re-runs driver show at offset zero. Never replace a failed FD read
        // with a read through the covered path, which only contains shadow data.
        protectedMode = readActualMode();
        if (!GeelyUsbChargePolicy.isDataMode(protectedMode)) throw new IOException("charge_initial_mode");
    }

    @Override public GeelyUsbChargePolicy.State readActual() throws Exception {
        boolean same = false;
        String configuration = "";
        try {
            File device = GeelyUsbFdHelper.verifySysfs(request.identity);
            configuration = GeelyUsbRuntimeHelper.text(new File(device, "bConfigurationValue").getPath());
            same = true;
        } catch (IOException changed) { Log.w(TAG, "Guard target changed: " + changed.getMessage()); }
        return new GeelyUsbChargePolicy.State(
                GeelyUsbRuntimeHelper.text("/proc/driver/usbroleswitch/0/mode"), readActualMode(),
                GeelyUsbRuntimeHelper.text(OTG + "power"), GeelyUsbRuntimeHelper.text(OTG + "pin_fault/status"),
                same, configuration);
    }

    private String readActualMode() throws IOException {
        if (actualMode == null) throw new IOException("charge_real_fd_absent");
        actualMode.getChannel().position(0);
        return new String(GeelyUsbFdHelper.readLimited(actualMode, 128), "US-ASCII").trim();
    }

    @Override public void protect() throws Exception {
        requireStartup();
        if (directory.exists() || !directory.mkdir()) throw new IOException("charge_directory");
        createdDirectory = true;
        sourceMounted = true;
        command("/system/bin/busybox", "mount", "-t", "tmpfs", "-o", "size=4k,mode=755,nosuid,nodev,noexec",
                "geely-usb-charge-" + request.nonce, directory.getPath());
        installedSource = mounts(Process.myPid()).privateSource(directory.getPath());
        if (installedSource == null) throw new IOException("charge_source_mount_absent");
        requireStartup();
        FileOutputStream file = new FileOutputStream(source);
        try { file.write((protectedMode + "\n").getBytes("US-ASCII")); }
        finally { file.close(); }
        if (!source.setReadable(true, false)) throw new IOException("charge_source_permissions");
        // A bind-remount changes only the helper's mount flags on this kernel.
        // Make this dedicated 4 KiB filesystem read-only BEFORE propagation;
        // its shared superblock enforces EROFS in the OEM writer namespace too.
        command("/system/bin/busybox", "mount", "-o", "remount,ro,nosuid,nodev,noexec",
                "geely-usb-charge-" + request.nonce, directory.getPath());
        requireStartup();
        mounted = true;
        command("/system/bin/busybox", "mount", "-o", "bind", source.getPath(), GeelyUsbChargeMounts.TARGET);
        installed = mounts(Process.myPid()).cover();
    }

    @Override public void verifyProtection() throws Exception {
        if (!armed) requireStartup();
        GeelyUsbChargeMounts own = mounts(Process.myPid());
        GeelyUsbChargeMounts.Entry cover = own.cover();
        GeelyUsbChargeMounts.Entry backing = own.privateSource(directory.getPath());
        if (backing == null || !backing.superReadOnly() || installedSource == null
                || !installedSource.id.equals(backing.id) || !installedSource.device.equals(backing.device))
            throw new IOException("charge_source_mount_changed");
        if (cover == null || !cover.readOnly() || !source.getPath().equals(own.ownedSource(cover)))
            throw new IOException("charge_cover_readback");
        if (installed != null && !installed.id.equals(cover.id))
            throw new IOException("charge_cover_replaced");
        if (!protectedMode.equals(GeelyUsbRuntimeHelper.text(source.getPath())))
            throw new IOException("charge_source_changed");
        if (own.containing(GeelyUsbChargeMounts.DIRECTORY).readOnly() || own.containing("/sys").readOnly())
            throw new IOException("charge_parent_mount_changed");
        if (!GeelyUsbChargeMounts.same(cover, mounts(appPid).cover()))
            throw new IOException("charge_app_namespace");
        if (writerPid != systemServerPid() || !GeelyUsbChargeMounts.same(cover, mounts(writerPid).cover()))
            throw new IOException("charge_writer_namespace");
        installed = cover;
    }

    @Override public void ready() throws Exception {
        requireStartup();
        armed = true;
        output.writeByte(1);
        GeelyUsbFdHelper.writeRequest(output, request);
        output.flush();
        lastHeartbeat = SystemClock.elapsedRealtime();
        Log.i(TAG, "USB charging guard armed mode=" + protectedMode + " device=" + request.identity.sysfsName);
    }

    @Override public boolean heartbeat() throws Exception {
        int value = input.read();
        if (value == -1 || value == 0) return false;
        if (value != 1 || SystemClock.elapsedRealtime() - lastHeartbeat > SOCKET_TIMEOUT_MS)
            throw new IOException("charge_heartbeat");
        lastHeartbeat = SystemClock.elapsedRealtime();
        return true;
    }

    @Override public void acknowledge() throws Exception {
        verifyProtection();
        output.writeByte(1);
        output.flush();
    }

    @Override public void release() throws Exception {
        if (mounted) {
            GeelyUsbChargeMounts table = mounts(Process.myPid());
            GeelyUsbChargeMounts.Entry current = table.cover();
            if (current != null) {
                if (!source.getPath().equals(table.ownedSource(current))
                        || (installed != null && !installed.id.equals(current.id)))
                    throw new IOException("charge_cleanup_ownership");
                command("/system/bin/busybox", "umount", GeelyUsbChargeMounts.TARGET);
            }
            if (mounts(Process.myPid()).cover() != null) throw new IOException("charge_cleanup_remaining");
            requireUncovered(appPid);
            if (writerPid != 0) requireUncovered(writerPid);
            mounted = false;
            Log.i(TAG, "USB charging guard released mode=" + protectedMode);
        }
        if (sourceMounted) {
            releaseSource(directory, installedSource, appPid, writerPid);
            sourceMounted = false;
        }
        if (createdDirectory) {
            if (source.exists() && !source.delete()) throw new IOException("charge_source_cleanup");
            if (directory.exists() && !directory.delete()) throw new IOException("charge_directory_cleanup");
        }
    }

    static void cleanupIdle() throws Exception {
        LocalServerSocket singleton;
        try { singleton = new LocalServerSocket("geely_usb_charge_guard"); }
        catch (IOException busy) { throw new IOException("charge_guard_busy", busy); }
        try { removeOrphan(); }
        finally { singleton.close(); }
    }

    private static void removeOrphan() throws Exception {
        GeelyUsbChargeMounts table = mounts(Process.myPid());
        GeelyUsbChargeMounts.Entry old = table.cover();
        if (old != null) {
            File oldSource = new File(table.ownedSource(old));
            if (!oldSource.getCanonicalFile().equals(oldSource)) throw new IOException("charge_orphan_path");
            command("/system/bin/busybox", "umount", GeelyUsbChargeMounts.TARGET);
            if (mounts(Process.myPid()).cover() != null) throw new IOException("charge_orphan_remaining");
            requireUncovered(systemServerPid());
            releaseSource(oldSource.getParentFile(), null, 0, systemServerPid());
            if (oldSource.exists() && !oldSource.delete()) Log.w(TAG, "Old guard source retained");
            if (!oldSource.getParentFile().delete()) Log.w(TAG, "Old guard directory retained");
            Log.w(TAG, "Removed orphan owned USB charging cover");
        }
        // A crash between mounting the private source and binding the target
        // leaves no target cover. Reclaim only exact nonce/label-owned sources.
        // A cover confined to the writer namespace is not ours to dismantle,
        // and must also block RuntimeHelper's subsequent configuration writes.
        requireUncovered(systemServerPid());
        for (GeelyUsbChargeMounts.Entry orphan : mounts(Process.myPid()).privateSources()) {
            File oldDirectory = new File(orphan.path);
            if (!oldDirectory.getCanonicalFile().equals(oldDirectory)) throw new IOException("charge_orphan_path");
            releaseSource(oldDirectory, orphan, 0, systemServerPid());
            if (!oldDirectory.delete()) Log.w(TAG, "Old source directory retained");
        }
        requireUncovered(systemServerPid());
    }

    private static void releaseSource(File directory, GeelyUsbChargeMounts.Entry expected,
            int appPid, int writerPid) throws Exception {
        GeelyUsbChargeMounts.Entry current = mounts(Process.myPid()).privateSource(directory.getPath());
        if (current != null) {
            if (expected != null && (!expected.id.equals(current.id) || !expected.device.equals(current.device)))
                throw new IOException("charge_source_cleanup_ownership");
            command("/system/bin/busybox", "umount", directory.getPath());
        }
        for (int pid : new int[] {Process.myPid(), appPid, writerPid}) {
            if (pid != 0 && new File("/proc/" + pid).exists()
                    && mounts(pid).mountedAt(directory.getPath()) != null)
                throw new IOException("charge_source_cleanup_remaining");
        }
    }

    private static GeelyUsbChargeMounts mounts(int pid) throws IOException {
        FileInputStream input = new FileInputStream("/proc/" + pid + "/mountinfo");
        try { return new GeelyUsbChargeMounts(new String(GeelyUsbFdHelper.readLimited(input, 512 * 1024), "UTF-8")); }
        finally { input.close(); }
    }

    private static void requireUncovered(int pid) throws IOException {
        if (new File("/proc/" + pid).exists() && mounts(pid).cover() != null)
            throw new IOException("charge_namespace_cleanup_remaining");
    }

    private static int systemServerPid() throws IOException {
        File[] processes = new File("/proc").listFiles();
        if (processes == null) throw new IOException("charge_process_listing");
        int found = 0;
        for (File process : processes) {
            if (!process.getName().matches("[1-9][0-9]*")) continue;
            try {
                FileInputStream input = new FileInputStream(new File(process, "cmdline"));
                String name;
                try {
                    byte[] firstArgument = new byte[128];
                    int length = input.read(firstArgument);
                    name = length <= 0 ? "" : new String(firstArgument, 0, length, "UTF-8").split("\u0000", 2)[0];
                }
                finally { input.close(); }
                if (!"system_server".equals(name)) continue;
                if (found != 0) throw new IOException("charge_process_ambiguous");
                found = Integer.parseInt(process.getName());
            } catch (java.io.FileNotFoundException exited) { /* /proc entries may exit during enumeration. */ }
        }
        if (found == 0) throw new IOException("charge_writer_absent");
        return found;
    }

    private static void command(String... arguments) throws Exception {
        GeelyUsbChargeCommand.run(new ProcessBuilder(arguments).redirectErrorStream(true).start(), 2500);
    }

    private void requireStartup() throws IOException {
        GeelyUsbChargeStartup.requireLease(SystemClock.elapsedRealtime(), startupDeadline,
                startupLease.isFile() && request.nonce.equals(GeelyUsbRuntimeHelper.text(startupLease.getPath())));
    }
}
