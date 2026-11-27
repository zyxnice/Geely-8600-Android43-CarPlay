package com.shilapi.xcertplay.compat;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Owns only wired discovery preparation; it is never called while streaming or on the UI thread. */
public final class GeelyUsbRuntimeRecovery {
    private static final String TAG = "xcertplay-usb";
    private static final String OPT_IN = "com.shilapi.xcertplay.GEELY_USB_RUNTIME_RECOVERY";
    private static FutureTask<String> inFlight;
    private final Context context;
    private long lastAttempt = -10000;
    private int changes;
    private volatile boolean stopped;
    private volatile File activeLease;
    private String summary = "not-run";
    private long firstEmptyDiscovery = -1;
    private boolean emptyRecoveryAttempted;

    public GeelyUsbRuntimeRecovery(Context context) { this.context = context.getApplicationContext(); }

    public static boolean isEnabled(Context context) {
        try {
            ApplicationInfo app = context.getPackageManager().getApplicationInfo(context.getPackageName(), PackageManager.GET_META_DATA);
            return GeelyUsbRuntimePolicy.matches(Build.VERSION.SDK_INT, Build.BOARD, Build.DISPLAY,
                    app.metaData != null && app.metaData.getBoolean(OPT_IN, false));
        } catch (PackageManager.NameNotFoundException absent) { return false; }
    }

    public void stop() {
        stopped = true;
        revokeLease();
    }

    private void revokeLease() {
        File lease = activeLease;
        if (lease != null && lease.exists() && !lease.delete()) Log.e(TAG, "Could not revoke runtime preparation lease");
    }
    public synchronized String summary() { return summary; }

    /** Returns false during the bounded settle interval; the controller keeps its normal discovery poll. */
    public synchronized boolean prepare() throws IOException {
        if (stopped || Thread.currentThread().isInterrupted()) throw new IOException("runtime_cancelled");
        if (!isEnabled(context)) { summary = "disabled"; return true; }
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IOException("runtime_on_ui_thread");
        if (!GeelyUsbChargeGuard.preparationAllowed()) { summary = "waiting-for-charge-release"; return false; }
        // A previous controller may still be rolling back after its lease was revoked.
        // Do not trust a transient ready snapshot or open a data path until it has exited.
        if (operationPending()) { summary = "waiting-for-previous-operation"; return false; }
        // Host/SDP already satisfies preparation, even if no phone is enumerated yet.
        // An empty device list must not turn this no-op into a delayed power cycle.
        if (locallyReady()) { summary = "ready"; return true; }
        long now = SystemClock.elapsedRealtime();
        if (now - lastAttempt < 5000) return false;
        if (changes >= 3) throw new IOException("USB模式被系统反复切回，请保存连接日志后重试");
        lastAttempt = now;
        return perform(stalledRole() ? "recover-boot-role" : "prepare");
    }

    /** Called only after an actual empty initial-discovery result on the USB worker. */
    public synchronized void initialDiscoveryResult(boolean found) throws IOException {
        if (found) { firstEmptyDiscovery = -1; return; }
        if (stopped || Thread.currentThread().isInterrupted()) throw new IOException("runtime_cancelled");
        if (!isEnabled(context) || emptyRecoveryAttempted || operationPending()
                || !GeelyUsbChargeGuard.preparationAllowed()) return;
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IOException("runtime_on_ui_thread");
        long now = SystemClock.elapsedRealtime();
        if (firstEmptyDiscovery < 0) { firstEmptyDiscovery = now; return; }
        if (now - firstEmptyDiscovery < 2000) return;
        // Consume the attempt before launch. Failure, cancellation or a late USB
        // arrival must not turn discovery polling into repeated power cycles.
        emptyRecoveryAttempted = true;
        lastAttempt = now;
        perform("recover-empty");
    }

    private boolean perform(final String operation) throws IOException {
        final File dex = new GeelyUsbFdBroker(context).prepareHelper();
        final String nonce = java.util.UUID.randomUUID().toString().replace("-", "");
        final File lease = new File(dex.getParentFile(), "runtime-" + nonce + ".lease");
        final long deadline = SystemClock.elapsedRealtime() + 6000;
        Log.i(TAG, "8600 runtime preparation requested operation=" + operation
                + " targetRole=0 targetCharging=" + GeelyUsbRuntimePolicy.TARGET_CHARGING_MODE);
        FutureTask<String> task;
        synchronized (GeelyUsbRuntimeRecovery.class) {
            if (operationPending()) return false;
            if ("recover-boot-role".equals(operation)) claimBootRoleRecovery();
            java.io.FileOutputStream output = new java.io.FileOutputStream(lease);
            try { output.write(nonce.getBytes("US-ASCII")); } finally { output.close(); }
            activeLease = lease;
            if (stopped) { revokeLease(); throw new IOException("runtime_cancelled"); }
            task = new FutureTask<String>(new java.util.concurrent.Callable<String>() {
                @Override public String call() throws Exception {
                    if (stopped) throw new IOException("runtime_cancelled");
                    return new GeelyUsbOemBridge().prepareRuntime(dex, new File(dex.getParentFile(), "runtime"),
                            deadline, lease, nonce, operation);
                }
            });
            inFlight = task;
            Thread worker = new Thread(task, "geely-usb-runtime");
            worker.setDaemon(true);
            worker.start();
        }
        try {
            summary = task.get(8, TimeUnit.SECONDS);
            if ("prepared".equals(summary) || "boot-role-recovered".equals(summary)
                    || "enumeration-reset".equals(summary)) changes++;
            Log.i(TAG, "8600 runtime preparation result=" + summary + " changes=" + changes
                    + " operation=" + operation);
            return true;
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            // Do not cancel the Future: Binder is not interruptible; retain the single-flight guard.
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            summary = "failed:" + cause.getMessage();
            Log.e(TAG, "8600 runtime preparation " + summary, failure);
            throw new IOException("USB自动准备失败：" + cause.getMessage(), failure);
        } finally {
            revokeLease();
        }
    }

    static synchronized boolean operationPending() { return inFlight != null && !inFlight.isDone(); }

    private static boolean stalledRole() throws IOException {
        return "-1".equals(GeelyUsbRuntimeHelper.text("/proc/driver/usbroleswitch/0/mode"));
    }

    private void claimBootRoleRecovery() throws IOException {
        String boot = GeelyUsbRuntimeHelper.text("/proc/sys/kernel/random/boot_id");
        claimBootRoleRecovery(context.getSharedPreferences("geely_usb_runtime", Context.MODE_PRIVATE), boot);
        Log.i(TAG, "8600 boot role recovery claimed; helper will verify exclusive pre-CarPlay phone");
    }

    /** Called under the process-wide operation lock; synchronous persistence fences later controllers. */
    static void claimBootRoleRecovery(android.content.SharedPreferences saved, String boot) throws IOException {
        if (!boot.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            throw new IOException("boot_role_boot_id_invalid");
        if (boot.equals(saved.getString("role_recovery_boot", null)))
            throw new IOException("boot_role_recovery_already_attempted");
        // Persist before the privileged launch: a crash, cancellation or controller restart
        // must never turn this disruptive recovery into a repeating power cycle.
        if (!saved.edit().putString("role_recovery_boot", boot).commit())
            throw new IOException("boot_role_attempt_not_saved");
    }

    private static boolean locallyReady() {
        try {
            String charging = GeelyUsbRuntimeHelper.text("/sys/class/otg_peripheral/charging_mode");
            return "0".equals(GeelyUsbRuntimeHelper.text("/proc/driver/usbroleswitch/0/mode"))
                    && (GeelyUsbRuntimePolicy.TARGET_CHARGING_MODE.equals(charging)
                            || "cdp".equals(charging) && GeelyUsbRuntimeHelper.busOccupied()
                                    && GeelyUsbRuntimeHelper.bootRecoveryDevice() == null)
                    && GeelyUsbRuntimePolicy.isPowered(GeelyUsbRuntimeHelper.text("/sys/class/otg_peripheral/power"))
                    && GeelyUsbRuntimePolicy.isHealthy(GeelyUsbRuntimeHelper.text("/sys/class/otg_peripheral/pin_fault/status"));
        } catch (IOException unavailable) { return false; }
    }
}
