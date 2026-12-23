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
import com.carbt.takeover.core.NativeBt;
import com.carbt.takeover.core.OpLog;
import com.carbt.takeover.core.Prefs;
import com.carbt.takeover.probe.NativeCheck;
import com.carbt.takeover.probe.ProbeAnalyzer;
import com.carbt.takeover.probe.Prober;
import com.carbt.takeover.profile.ProfileJson;
import com.carbt.takeover.profile.ProfileRepository;
import com.carbt.takeover.profile.VehicleProfile;

import org.json.JSONObject;

import java.io.File;

/** 通用适配：只读探测 → 自动分类 → 导出诊断包 / 导入草稿配置 */
public class ProbeActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private View cardKind;
    private TextView tvNative, tvKind, tvResult;
    private Button btnProbe, btnDiag, btnDraft, btnNativeOn;
    private volatile Prober.Outcome outcome;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_probe);
        com.carbt.takeover.core.RootShell.init(this);
        cardKind = findViewById(R.id.cardKind);
        tvNative = (TextView) findViewById(R.id.tvNative);
        tvKind = (TextView) findViewById(R.id.tvKind);
        tvResult = (TextView) findViewById(R.id.tvResult);
        btnProbe = (Button) findViewById(R.id.btnProbe);
        btnDiag = (Button) findViewById(R.id.btnDiag);
        btnDraft = (Button) findViewById(R.id.btnDraft);
        btnNativeOn = (Button) findViewById(R.id.btnNativeOn);
        btnNativeOn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openNative(); }
        });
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
        tvNative.setText("探测中…");
        tvKind.setText("");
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
        btnNativeOn.setVisibility(canOpenNativeDirectly(o) ? View.VISIBLE : View.GONE);
        if (o.error != null) {
            showVerdict(o.nativeCheck);
            tvKind.setText("探测没能完成（多半是没有 root），只查到一部分");
            tvResult.setText(o.nativeCheck.text() + "\n探测错误：" + o.error + "\n\n" + (o.shell == null ? "" : o.shell.describe()));
            btnDraft.setEnabled(false);
            return;
        }
        ProbeAnalyzer.Analysis a = o.analysis;
        showVerdict(o.nativeCheck);
        tvKind.setText("蓝牙结构：" + a.kind.title);
        tvResult.setText(a.text() + (a.draftJson != null ? "\n可点“导入草稿配置”查看并导入。" : "\n这种情况不生成草稿，建议导出诊断包。"));
        btnDraft.setEnabled(a.draftJson != null);
    }

    /** 大字直接回答“有没有原生蓝牙” */
    private void showVerdict(NativeCheck c) {
        tvNative.setText(c.verdict.title);
        badge(c.verdict.level == NativeCheck.Level.GOOD ? 0xFF1E7D4F
                : c.verdict.level == NativeCheck.Level.BAD ? 0xFF7A2323 : 0xFF8A5A12);
    }

    /** 这几种结论生成的都是“仅原生开关”草稿：不碰厂家蓝牙，直接开原生是安全的 */
    private static boolean canOpenNativeDirectly(Prober.Outcome o) {
        if (o == null || o.error != null || o.analysis == null || o.analysis.draftJson == null) return false;
        switch (o.analysis.kind) {
            case DUAL_RADIO: case NATIVE_FREE: case UART_MODULE_SOC_FREE: return true;
            default: return false;
        }
    }

    /** 用草稿配置打开原生蓝牙：先走系统接口，被拦住再用 root 命令（svc bluetooth enable） */
    private void openNative() {
        final Prober.Outcome o = outcome;
        if (!canOpenNativeDirectly(o)) return;
        if (ModeController.isBusy()) {
            toast("有切换操作正在进行，请稍后再试");
            return;
        }
        btnNativeOn.setEnabled(false);
        btnNativeOn.setText("正在打开原生蓝牙…（最多约 45 秒）");
        new Thread(new Runnable() {
            @Override public void run() {
                OpLog log = OpLog.get(ProbeActivity.this);
                log.i("==== 探测页：直接打开原生蓝牙");
                boolean ok;
                String err = null;
                try {
                    VehicleProfile p = ProfileJson.parse(o.analysis.draftJson);
                    ok = NativeBt.setEnabledAndWait(true, p, log);
                } catch (Exception e) {
                    ok = false;
                    err = e.getMessage();
                    log.e("打开原生蓝牙出错：" + e);
                }
                String name = null;
                try { if (ok && NativeBt.adapter() != null) name = NativeBt.adapter().getName(); } catch (Throwable ignore) {}
                final boolean success = ok;
                final String btName = name, error = err;
                ui.post(new Runnable() { @Override public void run() {
                    btnNativeOn.setEnabled(true);
                    btnNativeOn.setText("直接打开原生蓝牙");
                    if (success) {
                        probe();   // 重新探测，让上面的结论变成“正在工作”
                        new AlertDialog.Builder(ProbeActivity.this)
                                .setTitle("原生蓝牙已打开")
                                .setMessage((btName != null ? "蓝牙名称：" + btName + "\n\n" : "")
                                        + "现在用手机搜索蓝牙，看能不能搜到这个名字并连上。\n\n"
                                        + "能用的话，点“导入草稿”，以后就能在主界面开关原生蓝牙。\n"
                                        + "能打开但手机搜不到，可能是原生芯片的蓝牙没接天线，请导出诊断包发给开发者。")
                                .setPositiveButton("好", null)
                                .show();
                    } else {
                        new AlertDialog.Builder(ProbeActivity.this)
                                .setTitle("没能打开原生蓝牙")
                                .setMessage((error != null ? "错误：" + error + "\n\n" : "")
                                        + "系统接口和 root 命令都试过了。请回主界面点“导出反馈包”，发给开发者。")
                                .setPositiveButton("好", null)
                                .show();
                    }
                }});
            }
        }, "open-native").start();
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
