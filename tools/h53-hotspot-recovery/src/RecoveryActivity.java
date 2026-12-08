package com.geely.h53.hotspot.recovery;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.concurrent.atomic.AtomicBoolean;

/** Local, deliberate maintenance entry. Launching never changes the hotspot. */
public final class RecoveryActivity extends Activity {
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private TextView status;
    private Button restore;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("热点恢复");
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(24), dp(16), dp(24), dp(24));
        scroll.addView(body);
        addText(body, "恢复原厂热点", 26);
        addText(body, "恢复为 2.4GHz Wi-Fi 热点。\n车机的 4G SIM 上网制式不变。", 20);
        addText(body, "恢复会重启车机，并中断 CarPlay。请完全停车后操作。", 20);
        restore = new Button(this);
        restore.setText("恢复 2.4GHz 并重启车机");
        restore.setTextSize(20);
        restore.setMinHeight(dp(64));
        body.addView(restore, buttonLayout());
        restore.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { confirmRestore(); }
        });
        Button close = new Button(this);
        close.setText("返回");
        close.setTextSize(20);
        close.setMinHeight(dp(64));
        body.addView(close, buttonLayout());
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { finish(); }
        });
        status = addText(body, "正常使用 5GHz 时，无需操作。", 18);
        if (!RootRestore.supported()) {
            restore.setEnabled(false);
            status.setText("此工具仅适用于已部署恢复方案的吉利 8600。请返回。");
        } else {
            restore.setEnabled(false);
            status.setText("正在检查本地恢复入口…");
            new Thread(new Runnable() {
                @Override public void run() {
                    boolean result = false;
                    boolean checked = false;
                    try { result = RootRestore.probe(); checked = true; }
                    catch (Exception failure) { Log.w("H53HotspotRecovery", "Local probe unavailable", failure); }
                    final boolean ready = result;
                    final boolean verified = checked;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (!isFinishing()) {
                                restore.setEnabled(ready && !RUNNING.get());
                                status.setText(ready ? "本地恢复入口已就绪。仅在需要恢复原厂热点时操作。"
                                        : verified ? "本地恢复服务已验证。请在系统部署完成后重新打开。"
                                        : "未能校验本地恢复服务，请联系维护。");
                            }
                        }
                    });
                }
            }, "H53-local-restore-probe").start();
        }
        setContentView(scroll);
    }

    private void confirmRestore() {
        new AlertDialog.Builder(this)
                .setTitle("恢复热点并重启？")
                .setMessage("请确认车辆已完全停稳。继续后会恢复原厂 2.4GHz 热点并重启车机，CarPlay 将暂时断开。")
                .setNegativeButton("取消", null)
                .setPositiveButton("已停车，恢复并重启", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        performRestore();
                    }
                }).show();
    }

    private void performRestore() {
        if (!RUNNING.compareAndSet(false, true)) {
            status.setText("恢复操作仍在处理中，请勿重复操作。");
            return;
        }
        restore.setEnabled(false);
        status.setText("正在校验原厂备份并恢复，请等待车机重启…");
        new Thread(new Runnable() {
            @Override public void run() {
                String message;
                try { message = RootRestore.restore(); }
                catch (Exception failure) {
                    Log.w("H53HotspotRecovery", "Restore response unavailable", failure);
                    message = "未收到恢复完成确认。若车机没有重启，请保持停车并联系维护。";
                }
                final String result = message;
                RUNNING.set(false);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (!isFinishing()) {
                            status.setText(result);
                            restore.setEnabled(RootRestore.supported());
                        }
                    }
                });
            }
        }, "H53-local-hotspot-restore").start();
    }

    private TextView addText(LinearLayout body, String text, int sp) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(sp);
        view.setPadding(0, 0, 0, dp(16));
        body.addView(view);
        return view;
    }

    private LinearLayout.LayoutParams buttonLayout() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(16);
        return params;
    }

    private int dp(int value) { return (int) (value * getResources().getDisplayMetrics().density + 0.5f); }
}
