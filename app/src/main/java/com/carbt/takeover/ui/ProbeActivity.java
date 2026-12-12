package com.carbt.takeover.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.View;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.carbt.takeover.R;
import com.carbt.takeover.core.ModeController;
import com.carbt.takeover.core.Prefs;
import com.carbt.takeover.probe.ProbeAnalyzer;
import com.carbt.takeover.probe.Prober;
import com.carbt.takeover.profile.ProfileRepository;
import com.carbt.takeover.profile.VehicleProfile;

import org.json.JSONObject;

import java.io.File;

/** 通用适配：只读探测 → 自动分类 → 导出诊断包 / 导入草稿配置 */
public class ProbeActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private View cardKind;
    private TextView tvKind, tvResult;
    private Button btnProbe, btnDiag, btnDraft;
    private volatile Prober.Outcome outcome;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_probe);
        com.carbt.takeover.core.RootShell.init(this);
        cardKind = findViewById(R.id.cardKind);
        tvKind = (TextView) findViewById(R.id.tvKind);
        tvResult = (TextView) findViewById(R.id.tvResult);
        btnProbe = (Button) findViewById(R.id.btnProbe);
        btnDiag = (Button) findViewById(R.id.btnDiag);
        btnDraft = (Button) findViewById(R.id.btnDraft);
        btnDiag.setEnabled(false);
        btnDraft.setEnabled(false);

        btnProbe.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { probe(); }
        });
        btnDiag.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { exportDiag(); }
        });
        btnDraft.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showDraft(); }
        });
        tvResult.setText("点“开始探测”。首次会弹出 root 授权，请允许。");
    }

    private void probe() {
        if (ModeController.isBusy()) {
            toast("有切换操作正在进行，请稍后再探测");
            return;
        }
        btnProbe.setEnabled(false);
        tvKind.setText("探测中…");
        badge(0xFF333333);
        new Thread(new Runnable() {
            @Override public void run() {
                final Prober.Outcome o = Prober.run(ProbeActivity.this);
                outcome = o;
                ui.post(new Runnable() { @Override public void run() { show(o); } });
            }
        }, "probe").start();
    }

    private void show(Prober.Outcome o) {
        btnProbe.setEnabled(true);
        btnDiag.setEnabled(true);
        if (o.error != null) {
            tvKind.setText("探测失败");
            badge(0xFF7A2323);
            tvResult.setText(o.error + "\n\n" + (o.shell == null ? "" : o.shell.describe()));
            btnDraft.setEnabled(false);
            return;
        }
        ProbeAnalyzer.Analysis a = o.analysis;
        tvKind.setText(a.kind.title);
        int color;
        switch (a.kind) {
            case MTK_SHARED: case NATIVE_FREE: color = 0xFF1E7D4F; break;
            case UART_MODULE_SOC_FREE: case UART_MODULE: case UNKNOWN: color = 0xFF8A5A12; break;
            default: color = 0xFF7A2323;
        }
        badge(color);
        tvResult.setText(a.text() + (a.draftJson != null ? "\n可点“导入草稿配置”查看并导入。" : "\n这种情况不生成草稿，建议导出诊断包。"));
        btnDraft.setEnabled(a.draftJson != null);
    }

    private void exportDiag() {
        final Prober.Outcome o = outcome;
        if (o == null) return;
        new Thread(new Runnable() {
            @Override public void run() {
                String msg;
                try {
                    File f = Prober.exportDiag(ProbeActivity.this, o);
                    msg = "已导出：" + f.getAbsolutePath();
                } catch (Exception e) {
                    msg = "导出失败：" + e.getMessage();
                }
                final String m = msg;
                ui.post(new Runnable() { @Override public void run() { toast(m); } });
            }
        }).start();
    }

    private void showDraft() {
        final Prober.Outcome o = outcome;
        if (o == null || o.analysis == null || o.analysis.draftJson == null) return;
        String pretty;
        try {
            pretty = new JSONObject(o.analysis.draftJson).toString(2);
        } catch (Exception e) {
            pretty = o.analysis.draftJson;
        }
        TextView tv = new TextView(this);
        tv.setText("请先核对，尤其是 vendor.packages（会被禁用的应用）和 vendor.service（会被停止的服务）。\n\n" + pretty);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTextIsSelectable(true);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad, pad, pad);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("草稿配置（未验证）")
                .setView(sv)
                .setPositiveButton("导入并使用", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        try {
                            VehicleProfile p = ProfileRepository.importJson(ProbeActivity.this, o.analysis.draftJson);
                            Prefs.setProfileId(ProbeActivity.this, p.id);
                            toast("已导入并选择：" + p.displayName());
                            finish();
                        } catch (Exception e) {
                            toast("导入失败：" + e.getMessage());
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void badge(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(16 * getResources().getDisplayMetrics().density);
        cardKind.setBackground(g);
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
}
