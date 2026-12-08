package com.geely.h53.hotspot.recovery;

import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.Charset;

/** Fixed, local-only command using the existing H53 OEM bridge protocol. */
final class RootRestore {
    private static final String TOKEN = "com.neusoft.c3alfus.projectservice.IUsbProtectService";
    private static final String COMMAND = "/system/bin/sh /data/local/geely-stock5g-20261208/persistent-install.sh manual-restore";
    private static final String PROBE = "if [ \"$(/system/bin/busybox id -u)\" = 0 ]; then echo H53_PROBE_UID0; "
            + "if [ -r /data/local/geely-stock5g-20261208/persistent-install.sh ]; then "
            + "case \"$(cat /data/local/geely-stock5g-20261208/phase)\" in "
            + "committed|manual-restored) echo H53_PROBE_READY;; esac; fi; fi";

    static boolean supported() {
        return Build.VERSION.SDK_INT == 18 && "C3ALFUS".equals(Build.BOARD)
                && "06.03.08600.H53.00060".equals(Build.DISPLAY);
    }

    static String restore() throws Exception {
        String result = invoke(COMMAND);
        // These are root script receipts, not proof that the following reboot completed.
        if (result.contains("H53_RESTORE_REBOOT"))
            return "已写回原厂配置并请求重启。若车机未重启，可再次操作。";
        if (result.contains("H53_RESTORE_ALREADY_ORIGINAL"))
            return "车机已使用原厂配置，无需再次恢复。";
        if (result.contains("H53_RESTORE_NOT_READY"))
            return "系统部署尚未完成，请稍后再使用恢复工具。";
        throw new IOException("root_restore_unconfirmed");
    }

    /** Read-only UID/readiness probe; launching the tool never restores or reboots. */
    static boolean probe() throws Exception {
        String result = invoke(PROBE);
        if (!result.contains("H53_PROBE_UID0")) throw new IOException("root_probe_unconfirmed");
        boolean ready = result.contains("H53_PROBE_READY");
        Log.i("H53HotspotRecovery", "Local OEM probe uid0=true ready=" + ready);
        return ready;
    }

    private static String invoke(String command) throws Exception {
        if (!supported()) throw new IOException("unsupported_head_unit");
        Method method = Class.forName("android.os.ServiceManager").getDeclaredMethod("getService", String.class);
        IBinder binder = (IBinder) method.invoke(null, "usbprotect");
        if (binder == null) throw new IOException("oem_bridge_unavailable");
        Parcel input = Parcel.obtain();
        Parcel output = Parcel.obtain();
        try {
            input.writeInterfaceToken(TOKEN);
            input.writeByteArray((command + "\u0000").getBytes(Charset.forName("UTF-8")));
            if (!binder.transact(0x16, input, output, 0)) throw new IOException("oem_bridge_rejected");
            output.readException();
            byte[] bytes = output.createByteArray();
            return bytes == null ? "" : new String(bytes, Charset.forName("UTF-8"));
        } finally {
            output.recycle();
            input.recycle();
        }
    }
}
