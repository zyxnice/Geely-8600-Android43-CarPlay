package com.shilapi.xcertplay.compat;

import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;

/** Fixed helper launcher for the H53 OEM text bridge; never exposes arbitrary shell execution. */
final class GeelyUsbOemBridge {
    private static final String TAG = "GeelyUsbOemBridge";
    private static final String TOKEN = "com.neusoft.c3alfus.projectservice.IUsbProtectService";
    private static final int SEND_SHELL_COMMAND = 0x16;

    boolean isAvailable() {
        try { return service() != null; }
        catch (Exception failure) {
            Log.w(TAG, "OEM usbprotect lookup unavailable: " + failure.getClass().getSimpleName());
            return false;
        }
    }

    /** Caller runs on a daemon worker: OEM Binder may block until the helper's hard deadline. */
    void start(File helperDex, File runtimeDirectory, GeelyUsbFdHelper.Request request) throws IOException {
        String command = buildCommand(helperDex, runtimeDirectory, request);
        execute(command);
    }

    void startChargeGuard(File helperDex, File runtimeDirectory, GeelyUsbFdHelper.Request request, long deadline) throws IOException {
        String command = buildChargeGuardCommand(helperDex, runtimeDirectory, request, deadline);
        if (!execute(command).contains("GEELY_CHARGE_LAUNCHED"))
            throw new IOException("charge_launcher_response");
    }

    static String buildChargeGuardCommand(File helperDex, File runtimeDirectory,
            GeelyUsbFdHelper.Request request, long deadline) throws IOException {
        if (request == null || request.configuration != 0 || deadline <= 0) throw new IOException("charge_launcher_arguments");
        String[] identity = request.arguments();
        String[] arguments = new String[identity.length + 1];
        System.arraycopy(identity, 0, arguments, 0, identity.length);
        arguments[identity.length] = Long.toString(deadline);
        // native-commond uses popen/fread. Detach every standard FD before
        // backgrounding, so a session-long helper cannot hold its Binder call.
        String command = buildHelperCommand(helperDex, runtimeDirectory, GeelyUsbChargeHelper.ENTRY_POINT,
                arguments) + " </dev/null >/dev/null & echo GEELY_CHARGE_LAUNCHED";
        if (command.getBytes(GeelyUsbFdHelper.UTF8).length + 1 > 900)
            throw new IOException("oem_command_limit");
        return command;
    }

    String prepareRuntime(File helperDex, File runtimeDirectory, long deadline, File lease, String nonce,
            String operation) throws IOException {
        if (!GeelyUsbRuntimeHelper.validOperation(operation)) throw new IOException("runtime_arguments");
        if (!lease.getCanonicalFile().getParentFile().equals(helperDex.getCanonicalFile().getParentFile())
                || !nonce.matches("[a-f0-9]{32}") || !lease.getName().equals("runtime-" + nonce + ".lease"))
            throw new IOException("runtime_lease_path");
        String result = execute(buildHelperCommand(helperDex, runtimeDirectory,
                GeelyUsbRuntimeHelper.ENTRY_POINT, new String[] {Long.toString(deadline), lease.getCanonicalPath(), nonce,
                        operation}));
        return parseRuntimeResult(result);
    }

    /** Parses the runtime helper's captured stdout. Separated so the symptom seen on the car
     * (runtime_no_verified_response) is unit-reproducible. The helper always self-normalises its failure
     * reason to [a-z_], so this generic outcome means NO recognised GEELY_RUNTIME line was captured at all
     * (empty or garbled) — i.e. the helper never printed a token (e.g. an Error escaped its catch, or the
     * deadline watchdog halted it). The message now carries a bounded, secret-free discriminator so the
     * next parked-car run distinguishes "empty output" from "non-empty but unparsed". */
    static String parseRuntimeResult(String result) throws IOException {
        String captured = result == null ? "" : result;
        java.util.regex.Matcher ok = java.util.regex.Pattern.compile(
                "GEELY_RUNTIME_OK:(ready|prepared|active-preserved|boot-role-recovered|device-preserved|enumeration-reset)").matcher(captured);
        if (ok.find()) return ok.group(1);
        java.util.regex.Matcher failure = java.util.regex.Pattern.compile("GEELY_RUNTIME_FAILED:([a-z_]{1,64})").matcher(captured);
        if (failure.find()) throw new IOException(failure.group(1));
        throw new IOException("runtime_no_verified_response:" + (captured.isEmpty() ? "empty" : "unparsed_" + captured.length()));
    }

    /** Fixed VPN protocol: no caller-selected package, UID, shell command, or service name. */
    String restoreVpn(File helperDex, File runtimeDirectory, long deadline, File lease, String nonce, String boot) throws IOException {
        if (!lease.getCanonicalFile().getParentFile().equals(helperDex.getCanonicalFile().getParentFile())
                || !nonce.matches("[a-f0-9]{32}") || !lease.getName().equals("vpn-" + nonce + ".lease")
                || !GeelyVpnConsentPolicy.validBootId(boot)) throw new IOException("vpn_lease_path");
        String result = execute(buildHelperCommand(helperDex, runtimeDirectory, GeelyVpnConsentHelper.ENTRY_POINT,
                new String[] {Long.toString(deadline), lease.getCanonicalPath(), nonce, boot}));
        java.util.regex.Matcher ok = java.util.regex.Pattern.compile("GEELY_VPN_OK:(restored|already_prepared)").matcher(result);
        if (ok.find()) return ok.group(1);
        java.util.regex.Matcher failure = java.util.regex.Pattern.compile("GEELY_VPN_FAILED:([a-z_]{1,64})").matcher(result);
        throw new IOException(failure.find() ? failure.group(1) : "vpn_no_verified_response");
    }

    /** Fixed current-enumeration NIC-UP protocol; no caller-selected command or filesystem target. */
    String enableKernelNcm(File helperDex, File runtimeDirectory, long deadline, File lease, String nonce,
            String boot, GeelyKernelNcmUpPolicy.Request request) throws IOException {
        if (request == null || !lease.getCanonicalFile().getParentFile().equals(helperDex.getCanonicalFile().getParentFile())
                || !nonce.matches("[a-f0-9]{32}") || !lease.getName().equals("ncm-" + nonce + ".lease")
                || !GeelyVpnConsentPolicy.validBootId(boot)) throw new IOException("ncm_arguments");
        String[] identity = request.arguments();
        String[] arguments = new String[4 + identity.length];
        arguments[0] = Long.toString(deadline);
        arguments[1] = lease.getCanonicalPath();
        arguments[2] = nonce;
        arguments[3] = boot;
        System.arraycopy(identity, 0, arguments, 4, identity.length);
        String result = execute(buildHelperCommand(helperDex, runtimeDirectory, GeelyKernelNcmUpHelper.ENTRY_POINT, arguments));
        java.util.regex.Matcher ok = java.util.regex.Pattern.compile("GEELY_NCM_OK:(enabled|already-up)").matcher(result);
        if (ok.find()) return ok.group(1);
        java.util.regex.Matcher failed = java.util.regex.Pattern.compile("GEELY_NCM_FAILED:([a-z_]{1,64})").matcher(result);
        throw new IOException(failed.find() ? failed.group(1) : "ncm_no_verified_response");
    }

    /** Package-private for {@link GeelyForensicsBridge}'s fixed helper command; protocol unchanged. */
    String execute(String command) throws IOException {
        Parcel input = Parcel.obtain();
        Parcel output = Parcel.obtain();
        try {
            IBinder binder = service();
            if (binder == null) throw new IOException("oem_service_missing");
            input.writeInterfaceToken(TOKEN);
            input.writeByteArray((command + "\u0000").getBytes(GeelyUsbFdHelper.UTF8));
            if (!binder.transact(SEND_SHELL_COMMAND, input, output, 0)) throw new IOException("oem_transaction_rejected");
            output.readException();
            byte[] result = output.createByteArray();
            if (result != null) {
                java.util.regex.Matcher failed = java.util.regex.Pattern.compile(
                        "GEELY_USB_HELPER_FAILED:([a-z_]{1,64})").matcher(new String(result, GeelyUsbFdHelper.UTF8));
                if (failed.find()) throw new IOException("oem_helper_" + failed.group(1));
            }
            // A successful text transaction is not proof of successful root FD access.
            Log.d(TAG, "OEM helper invocation returned textBytes=" + (result == null ? -1 : result.length));
            return result == null ? "" : new String(result, GeelyUsbFdHelper.UTF8);
        } catch (SecurityException denied) {
            throw new IOException("oem_bridge_denied", denied);
        } catch (Exception failure) {
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("oem_bridge_daemon_failure", failure);
        } finally {
            output.recycle();
            input.recycle();
        }
    }

    private static IBinder service() throws Exception {
        Class<?> manager = Class.forName("android.os.ServiceManager");
        Method method = manager.getDeclaredMethod("getService", String.class);
        return (IBinder) method.invoke(null, "usbprotect");
    }

    static String buildCommand(File helperDex, File runtimeDirectory, GeelyUsbFdHelper.Request request) throws IOException {
        if (request == null) throw new IOException("helper_arguments");
        return buildHelperCommand(helperDex, runtimeDirectory, GeelyUsbFdHelper.ENTRY_POINT, request.arguments());
    }

    private static String buildHelperCommand(File helperDex, File runtimeDirectory, String entryPoint, String[] arguments) throws IOException {
        if (helperDex == null || runtimeDirectory == null) throw new IOException("helper_arguments");
        File dex = helperDex.getCanonicalFile();
        File runtime = runtimeDirectory.getCanonicalFile();
        if (!dex.getName().equals("helper.dex") || !runtime.getName().equals("runtime")
                || !dex.getParentFile().equals(runtime.getParentFile())
                || !dex.getParentFile().getName().equals("geely-usb")) throw new IOException("helper_private_path");
        StringBuilder command = new StringBuilder("ANDROID_DATA=");
        command.append(shellQuote(runtime.getPath()));
        command.append(" CLASSPATH=").append(shellQuote(dex.getPath()));
        command.append(" /system/bin/app_process /system/bin ").append(entryPoint);
        for (String argument : arguments) command.append(' ').append(shellQuote(argument));
        command.append(" 2>/dev/null");
        if (command.toString().getBytes(GeelyUsbFdHelper.UTF8).length + 1 > 900) throw new IOException("oem_command_limit");
        return command.toString();
    }

    static String shellQuote(String value) throws IOException {
        if (value == null || value.indexOf('\u0000') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new IOException("shell_argument");
        }
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
