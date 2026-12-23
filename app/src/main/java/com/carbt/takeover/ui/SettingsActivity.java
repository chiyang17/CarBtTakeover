package com.carbt.takeover.ui;

import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.preference.Preference;
import android.preference.PreferenceActivity;
import android.preference.PreferenceManager;

import com.carbt.takeover.R;
import com.carbt.takeover.core.Prefs;
import com.carbt.takeover.core.RootShell;
import com.carbt.takeover.probe.Prober;

@SuppressWarnings("deprecation")
public class SettingsActivity extends PreferenceActivity
        implements SharedPreferences.OnSharedPreferenceChangeListener {

    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        addPreferencesFromResource(R.xml.settings);
        com.carbt.takeover.core.RootShell.init(this);
        PreferenceManager.getDefaultSharedPreferences(this).registerOnSharedPreferenceChangeListener(this);

        Preference test = findPreference("root_test");
        if (test != null) {
            test.setOnPreferenceClickListener(new Preference.OnPreferenceClickListener() {
                @Override public boolean onPreferenceClick(Preference p) { selfCheck(); return true; }
            });
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        PreferenceManager.getDefaultSharedPreferences(this).unregisterOnSharedPreferenceChangeListener(this);
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sp, String key) {
        // 改了提权方式：关掉旧的常驻 root 会话，下次操作时按新方式重新提权一次
        if (Prefs.ROOT_METHOD.equals(key)) RootShell.closeSession();
    }

    /** 一键自检：测 root 能不能用、实际用的哪种方式、这台车有没有原生蓝牙。切换前先点这个最稳。 */
    private void selfCheck() {
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("自检中…")
                .setMessage("正在测试 root 并读取蓝牙状态，首次会弹授权，请允许。")
                .setCancelable(false)
                .show();
        new Thread(new Runnable() {
            @Override public void run() {
                final StringBuilder sb = new StringBuilder();
                String err = RootShell.ensureRoot(60);
                if (err != null) {
                    sb.append("❌ root 不可用\n").append(err);
                    sb.append("\n\n设置里当前提权方式：").append("mtksu".equals(Prefs.rootMethod(SettingsActivity.this)) ? "mtk-su" : "su");
                    sb.append("\n（su 和 mtk-su 现在会自动互相兜底：有哪个用哪个。mtk-su 需要把二进制放到 ")
                      .append(RootShell.MTKSU_PATH).append("）");
                } else {
                    sb.append("✅ root 可用，实际用的是：")
                      .append("mtksu".equals(RootShell.effectiveMethod()) ? "mtk-su（临时提权）" : "su（常规 root）");
                    try {
                        Prober.Outcome o = Prober.run(SettingsActivity.this);
                        sb.append("\n\n有没有原生蓝牙：")
                          .append(o.nativeCheck != null ? o.nativeCheck.verdict.title : "未知");
                        if (o.error == null && o.analysis != null) {
                            sb.append("\n蓝牙结构：").append(o.analysis.kind.title);
                        } else if (o.error != null) {
                            sb.append("\n（探测未完成：").append(o.error).append("）");
                        }
                    } catch (Throwable t) {
                        sb.append("\n\n读取蓝牙状态出错：").append(t.getMessage());
                    }
                }
                ui.post(new Runnable() {
                    @Override public void run() {
                        try { dlg.dismiss(); } catch (Throwable ignore) {}
                        new AlertDialog.Builder(SettingsActivity.this)
                                .setTitle("自检结果")
                                .setMessage(sb.toString())
                                .setPositiveButton("好", null)
                                .show();
                    }
                });
            }
        }, "self-check").start();
    }
}
