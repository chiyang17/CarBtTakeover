package com.carbt.takeover.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import com.carbt.takeover.BuildConfig;
import com.carbt.takeover.R;
import com.carbt.takeover.core.ActiveProfile;
import com.carbt.takeover.core.FeedbackBundle;
import com.carbt.takeover.core.Mode;
import com.carbt.takeover.core.LogcatCapture;
import com.carbt.takeover.core.ModeController;
import com.carbt.takeover.core.NativeBt;
import com.carbt.takeover.core.OpLog;
import com.carbt.takeover.core.Prefs;
import com.carbt.takeover.core.RootShell;
import com.carbt.takeover.probe.NativeCheck;
import com.carbt.takeover.probe.Prober;
import com.carbt.takeover.profile.ProfileRepository;
import com.carbt.takeover.profile.VehicleProfile;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity implements OpLog.Listener {

    /** 所有 root / 绑定 / 轮询都在这个单线程里做，UI 线程不阻塞 */
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();

    private final Handler ui = new Handler(Looper.getMainLooper());
    private VehicleProfile profile;

    private View cardMode, cardProgress, cardNative, nativeDot, advancedBox;
    private Button btnPrimary, btnAdvanced;
    private TextView tvProfile, tvMode, tvModeHint, tvBtName, tvStage, tvState, tvLog, tvVendorSection, tvNativeValue, tvNativeDetail;
    private volatile Prober.Outcome lastProbe;   // 完整探测（带芯片，需 root）
    private volatile NativeCheck lastQuick;      // 快速判断（无 root）
    private boolean nativeChecking;
    private Button btnToggleState, btnToggleLog;
    private Button[] actionButtons;
    private Mode lastMode = Mode.UNKNOWN;   // 最近一次检测到的模式，用于智能决定“打开原生蓝牙”的行为
    private boolean stateExpanded, logExpanded;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_main);
        if (getActionBar() != null) getActionBar().setSubtitle("v" + BuildConfig.VERSION_NAME);
        com.carbt.takeover.core.RootShell.init(this);
        cardMode = findViewById(R.id.cardMode);
        cardNative = findViewById(R.id.cardNative);
        advancedBox = findViewById(R.id.advancedBox);
        btnPrimary = (Button) findViewById(R.id.btnPrimary);
        btnAdvanced = (Button) findViewById(R.id.btnAdvanced);
        btnPrimary.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (profile != null) confirmSwitch(lastMode != Mode.NATIVE); }
        });
        btnAdvanced.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean show = advancedBox.getVisibility() != View.VISIBLE;
                advancedBox.setVisibility(show ? View.VISIBLE : View.GONE);
                btnAdvanced.setText(show ? "高级操作（手动切换 / 开关） ▴" : "高级操作（手动切换 / 开关） ▾");
            }
        });
        nativeDot = findViewById(R.id.nativeDot);
        tvNativeValue = (TextView) findViewById(R.id.tvNativeValue);
        tvNativeDetail = (TextView) findViewById(R.id.tvNativeDetail);
        cardNative.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onNativeCardTap(); }
        });
        cardProgress = findViewById(R.id.cardProgress);
        tvProfile = (TextView) findViewById(R.id.tvProfile);
        tvMode = (TextView) findViewById(R.id.tvMode);
        tvModeHint = (TextView) findViewById(R.id.tvModeHint);
        tvBtName = (TextView) findViewById(R.id.tvBtName);
        tvBtName.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { renameDialog(); }
        });
        tvStage = (TextView) findViewById(R.id.tvStage);
        tvState = (TextView) findViewById(R.id.tvState);
        tvLog = (TextView) findViewById(R.id.tvLog);
        tvVendorSection = (TextView) findViewById(R.id.tvVendorSection);
        btnToggleState = (Button) findViewById(R.id.btnToggleState);
        btnToggleLog = (Button) findViewById(R.id.btnToggleLog);

        findViewById(R.id.btnProfile).setOnClickListener(open(ProfileListActivity.class));
        findViewById(R.id.btnBt).setOnClickListener(open(BluetoothActivity.class));
        findViewById(R.id.btnProbe).setOnClickListener(open(ProbeActivity.class));
        findViewById(R.id.btnSettings).setOnClickListener(open(SettingsActivity.class));
        findViewById(R.id.btnHelp).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showHelp(); }
        });

        Button toNative = (Button) findViewById(R.id.btnToNative);
        Button toVendor = (Button) findViewById(R.id.btnToVendor);
        Button vOn = (Button) findViewById(R.id.btnVendorOn);
        Button vOff = (Button) findViewById(R.id.btnVendorOff);
        Button nOn = (Button) findViewById(R.id.btnNativeOn);
        Button nOff = (Button) findViewById(R.id.btnNativeOff);
        Button refresh = (Button) findViewById(R.id.btnRefresh);
        actionButtons = new Button[]{toNative, toVendor, vOn, vOff, nOn, nOff, refresh};

        toNative.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { confirmSwitch(true); }
        });
        toVendor.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { confirmSwitch(false); }
        });
        vOn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { run(Op.VENDOR_ON); }
        });
        vOff.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { run(Op.VENDOR_OFF); }
        });
        nOn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                // 已是原生模式才直接 enable；否则先做完整切换（建节点/起 mtkbt），再开——
                // 否则从厂家/混合状态直接 enable 永远失败
                if (lastMode == Mode.NATIVE) run(Op.NATIVE_ON);
                else confirmSwitch(true);
            }
        });
        nOff.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { run(Op.NATIVE_OFF); }
        });
        refresh.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { refreshStatus(); }
        });
        cardMode.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (profile != null && !ModeController.isBusy()) refreshStatus(); }
        });
        findViewById(R.id.btnExport).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { exportLog(); }
        });
        findViewById(R.id.btnClear).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { OpLog.get(MainActivity.this).clear(); tvLog.setText(""); }
        });
        btnToggleState.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                stateExpanded = !stateExpanded;
                tvState.setVisibility(stateExpanded ? View.VISIBLE : View.GONE);
                btnToggleState.setText(stateExpanded ? "收起" : "展开");
            }
        });
        btnToggleLog.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                logExpanded = !logExpanded;
                tvLog.setVisibility(logExpanded ? View.VISIBLE : View.GONE);
                btnToggleLog.setText(logExpanded ? "收起" : "展开");
            }
        });
        findViewById(R.id.btnCapture).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleCapture(); }
        });
        findViewById(R.id.btnFeedback).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { exportFeedback(); }
        });

        String crashedId = ModeController.checkInterruptedSwitch(this);
        if (crashedId != null) showCrashDetected();
        else maybeShowFirstRunGuide();
    }

    // ------------------------------------------------------------------ 卡死保护

    /** 上次切换没完成车机就重启了：说明情况、提示恢复原车蓝牙 */
    private void showCrashDetected() {
        new AlertDialog.Builder(this)
                .setTitle("上次切换时车机重启了")
                .setMessage("上次切换没有完成，车机就重启了（可能卡死了）。\n\n"
                        + "为了防止再次发生：已关闭开机自启；以后在这款车上切换前，会先提醒你确认。\n\n"
                        + "原车蓝牙现在可能还处在被停用的状态。建议先点“恢复原车蓝牙”，再点“导出反馈包”发给开发者。")
                .setPositiveButton("恢复原车蓝牙", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (profile == null) { toast("请先选择车型"); return; }
                        run(Op.TO_VENDOR, true);
                    }
                })
                .setNegativeButton("稍后", null)
                .setCancelable(false)
                .show();
    }

    // ------------------------------------------------------------------ 反馈包

    private void exportFeedback() {
        if (ModeController.isBusy()) { toast("有操作正在进行，完成后再导出"); return; }
        if (LogcatCapture.get().isRunning()) { toast("请先点“结束并保存日志”，再导出反馈包"); return; }
        final Button b = (Button) findViewById(R.id.btnFeedback);
        b.setEnabled(false);
        b.setText("正在生成反馈包…（约 10–30 秒）");
        final VehicleProfile p = profile;
        WORKER.execute(new Runnable() {
            @Override public void run() {
                File f = null;
                String err = null;
                try {
                    f = FeedbackBundle.build(MainActivity.this, p);
                } catch (Exception e) {
                    err = e.getMessage();
                    OpLog.get(MainActivity.this).e("反馈包生成失败：" + e);
                }
                final File out = f;
                final String error = err;
                ui.post(new Runnable() { @Override public void run() {
                    b.setEnabled(true);
                    b.setText("导出反馈包（出问题时发给开发者）");
                    if (out == null) {
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("生成失败")
                                .setMessage(String.valueOf(error))
                                .setPositiveButton("好", null)
                                .show();
                    } else {
                        showFeedbackDone(out);
                    }
                }});
            }
        });
    }

    private void showFeedbackDone(final File f) {
        new AlertDialog.Builder(this)
                .setTitle("反馈包已生成")
                .setMessage("文件位置：\n" + f.getAbsolutePath()
                        + "\n\n把这个 zip 文件发给开发者就行（用文件管理器分享，或拷到 U 盘）。"
                        + "\n\n里面有：车机型号与系统版本、蓝牙探测结果、当前车型配置、操作记录、最近几次切换时的系统日志。"
                        + "系统日志里可能带有蓝牙设备的名称和地址。")
                .setPositiveButton("好", null)
                .setNeutralButton("分享…", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        try {
                            Intent send = new Intent(Intent.ACTION_SEND);
                            send.setType("application/zip");
                            send.putExtra(Intent.EXTRA_STREAM, android.net.Uri.fromFile(f));
                            startActivity(Intent.createChooser(send, "发送反馈包"));
                        } catch (Exception e) {
                            toast("这台车机没有可用的分享应用，请用文件管理器找到上面的文件");
                        }
                    }
                })
                .show();
    }

    // ------------------------------------------------------------------ 帮助 / 首次引导

    /** 首次打开弹一次简短引导；之后只能从「帮助」进入 */
    private void maybeShowFirstRunGuide() {
        if (Prefs.guideShown(this)) return;
        Prefs.setGuideShown(this);
        new AlertDialog.Builder(this)
                .setTitle("欢迎使用车机蓝牙接管")
                .setMessage(
                        "简单说：它把车机蓝牙换成安卓原生蓝牙，让蓝牙能像手机一样正常配对、连接、放歌、打电话。需要 root。\n\n"
                        + "最常用就两个按钮：\n"
                        + "·「切到原生蓝牙」— 让蓝牙能正常用\n"
                        + "·「切回厂家蓝牙」— 还原车机出厂的样子\n\n"
                        + "第一次用：先点上方「车型」选你的车；列表里没有就点「通用探测」。\n\n"
                        + "不懂的按钮，随时点右上角「帮助 ?」。")
                .setPositiveButton("开始使用", null)
                .setNegativeButton("查看帮助", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { showHelp(); }
                })
                .setCancelable(false)
                .show();
    }

    /** 帮助：场景 + 每个按钮做什么 + 出问题怎么办 */
    private void showHelp() {
        String vendor = profile != null ? profile.vendor.label : "厂家蓝牙";
        String msg =
                "【这个 App 做什么】\n"
                + "车机蓝牙本来由" + vendor + "程序管着，功能常被阉割。本工具把同一块蓝牙硬件交给安卓原生蓝牙，"
                + "这样就能正常配对、连接、放歌、打电话。需要 root。\n\n"
                + "【我该点哪个？】\n"
                + "· 想让蓝牙能正常连手机 → 点「切到原生蓝牙」\n"
                + "· 想还原成车机出厂样子 → 点「切回" + vendor + "」（部分车机要重启）\n"
                + "· 第一次用 → 先点上方「车型」选车；没有你的车就点「通用探测」\n\n"
                + "【按钮说明】\n"
                + "· 切到原生蓝牙：停掉" + vendor + "，换成安卓原生蓝牙（最常用）\n"
                + "· 切回" + vendor + "：恢复车机原来的蓝牙\n"
                + "· 原生 / 厂家 的「开·关」：只是开关当前这套蓝牙，不做切换。平时不用管，调试才用\n"
                + "· 刷新 / 点状态卡片：重新读当前是哪套蓝牙在用\n\n"
                + "【连不上或切换失败怎么办】\n"
                + "切换和开蓝牙时，App 会自动记录日志。出问题后点下方「导出反馈包」，"
                + "把生成的 zip 文件发给开发者就行。\n"
                + "实在不行，重启车机一般能恢复到切换前。";
        new AlertDialog.Builder(this)
                .setTitle("使用帮助")
                .setMessage(msg)
                .setPositiveButton("知道了", null)
                .show();
    }

    private void toggleCapture() {
        final LogcatCapture cap = LogcatCapture.get();
        final boolean starting = !cap.isRunning();
        final Button b = (Button) findViewById(R.id.btnCapture);
        b.setEnabled(false);
        b.setText(starting ? "正在开始…" : "正在保存…");
        WORKER.execute(new Runnable() {
            @Override public void run() {
                if (starting) {
                    final String err = cap.start(new File(ProfileRepository.sdDir(), "diag"));
                    ui.post(new Runnable() { @Override public void run() {
                        b.setEnabled(true);
                        updateCaptureBtn();
                        if (err != null) toast("开始失败：" + err);
                        else toast("已开始抓日志。去做切换/开蓝牙，完成后回来点“结束并保存”");
                    }});
                } else {
                    final File f = cap.stop();
                    ui.post(new Runnable() { @Override public void run() {
                        b.setEnabled(true);
                        updateCaptureBtn();
                        toast(f != null ? "已保存：" + f.getAbsolutePath() : "已停止");
                    }});
                }
            }
        });
    }

    private void updateCaptureBtn() {
        Button b = (Button) findViewById(R.id.btnCapture);
        boolean r = LogcatCapture.get().isRunning();
        b.setText(r ? "■ 结束并保存日志" : "开始抓日志（操作前点）");
        setBg(b, r ? 0xFFEF4444 : 0xFF1F2F41, 14);
        b.setTextColor(r ? 0xFFFFFFFF : 0xFFECF2F8);
    }

    private View.OnClickListener open(final Class<?> cls) {
        return new View.OnClickListener() {
            @Override public void onClick(View v) { startActivity(new Intent(MainActivity.this, cls)); }
        };
    }

    @Override
    protected void onResume() {
        super.onResume();
        OpLog log = OpLog.get(this);
        log.addListener(this);
        tvLog.setText(log.recentText());
        updateCaptureBtn();
        IntentFilter f = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        f.addAction(BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED);
        registerReceiver(btNameReceiver, f);
        updateBtName();
        loadProfileThenRefresh();
        quickNative();   // 进首页只做无 root 的快速判断，不弹授权；芯片等点卡片再用 root 查
    }

    @Override
    protected void onPause() {
        super.onPause();
        OpLog.get(this).removeListener(this);
        try { unregisterReceiver(btNameReceiver); } catch (IllegalArgumentException ignore) {}
    }

    @Override
    public void onLine(String line) {
        tvLog.append(line + "\n");
        CharSequence t = tvLog.getText();
        if (t.length() > 60000) tvLog.setText(t.subSequence(t.length() - 40000, t.length()));
    }

    // ------------------------------------------------------------------ 车型

    private void loadProfileThenRefresh() {
        WORKER.execute(new Runnable() {
            @Override public void run() {
                final VehicleProfile p = ActiveProfile.resolve(MainActivity.this);
                ui.post(new Runnable() {
                    @Override public void run() {
                        profile = p;
                        bindProfile();
                        if (p != null) refreshStatus();
                    }
                });
            }
        });
    }

    private void bindProfile() {
        boolean has = profile != null;
        boolean busy = ModeController.isBusy();
        if (has) {
            tvProfile.setText(profile.displayName() + (profile.verified ? "" : "  · 未验证"));
            tvVendorSection.setText(profile.vendor.label + "开关" + (profile.hasVendorDriver() ? "" : "（该车型未配置）"));
            ((Button) findViewById(R.id.btnToVendor)).setText("切回" + profile.vendor.label);
        } else {
            tvProfile.setText("未选择");
            tvMode.setText("未选择车型");
            tvModeHint.setText("列表里没有你的车，点“通用探测”，看看有没有原生蓝牙");
            badge(0xFF2A3B4D);
        }
        setButtonsEnabled(has && !busy);
        boolean vendorOk = has && !busy && profile.hasVendorDriver();
        dim(R.id.btnVendorOn, vendorOk);
        dim(R.id.btnVendorOff, vendorOk);
        boolean canSwitch = has && !busy && !profile.nativeOnly;
        dim(R.id.btnToNative, canSwitch);
        dim(R.id.btnToVendor, canSwitch);
        updatePrimary();
    }

    // ------------------------------------------------------------------ 操作

    private enum Op { TO_NATIVE, TO_VENDOR, VENDOR_ON, VENDOR_OFF, NATIVE_ON, NATIVE_OFF }

    private void confirmSwitch(final boolean toNative) {
        if (profile == null) return;
        if (toNative && Prefs.profileCrashed(this, profile.id)) {
            new AlertDialog.Builder(this)
                    .setTitle("⚠ 这款车切换时卡死过")
                    .setMessage("在这款车型（" + profile.displayName() + "）上，之前切换到原生蓝牙时车机卡死重启过，"
                            + "原因可能还没有完全解决。\n\n再试有可能再次卡死，需要重启车机才能恢复。确定要再试吗？")
                    .setPositiveButton("仍然切换", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { showSwitchConfirm(true); }
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        showSwitchConfirm(toNative);
    }

    private void showSwitchConfirm(final boolean toNative) {
        StringBuilder msg = new StringBuilder();
        msg.append(toNative
                ? "将停用" + profile.vendor.label + "，由 Android 原生蓝牙接管同一块蓝牙硬件。"
                : "将关闭原生蓝牙并恢复" + profile.vendor.label + "。");
        if (toNative) msg.append("\n\n开始前请先关掉手机蓝牙，等车机显示已断开：手机连着时切换，更容易让车机卡死重启。");
        msg.append("\n\n过程需要 root，约 10–60 秒，期间请勿操作蓝牙。");
        if (toNative && profile.rollbackOnFail) msg.append("\n切换失败会自动撤销切换；部分车机撤销后要重启车机，原车蓝牙才能恢复。");
        if (!profile.verified) msg.append("\n\n⚠ 该车型配置未验证，参数可能不对。出问题时重启车机即可恢复。");
        new AlertDialog.Builder(this)
                .setTitle(toNative ? "切换到原生蓝牙" : "切回" + profile.vendor.label)
                .setMessage(msg)
                .setPositiveButton("开始", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (!toNative && checkConnectedFirst()) return;
                        run(toNative ? Op.TO_NATIVE : Op.TO_VENDOR, false);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private boolean checkConnectedFirst() {
        if (!NativeBt.hasConnectedDevice()) return false;
        new AlertDialog.Builder(this)
                .setTitle("有设备正在连接")
                .setMessage("原生蓝牙当前有设备连接中（音频/免提），切换会中断连接。仍要切换吗？")
                .setPositiveButton("强制切换", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { run(Op.TO_VENDOR, true); }
                })
                .setNegativeButton("取消", null)
                .show();
        return true;
    }

    private void run(Op op) { run(op, false); }

    private void run(final Op op, final boolean force) {
        if (profile == null) return;
        if (ModeController.isBusy()) {
            toast("已有操作在进行中");
            return;
        }
        final VehicleProfile p = profile;
        // 切换和「开」操作最容易出问题：自动在后台抓日志，失败了直接导出反馈包就行，不用用户记得先点开始
        final boolean autoCapture = op == Op.TO_NATIVE || op == Op.TO_VENDOR
                || op == Op.NATIVE_ON || op == Op.VENDOR_ON;
        setBusy(true, "准备中…");
        WORKER.execute(new Runnable() {
            @Override public void run() {
                LogcatCapture cap = LogcatCapture.get();
                boolean capStarted = false;
                if (autoCapture && !cap.isRunning()) {   // 用户正在手动抓取时不重复抓
                    ui.post(new Runnable() { @Override public void run() { tvStage.setText("开始记录日志…"); } });
                    String err = cap.start(FeedbackBundle.autoCaptureDir());
                    if (err == null) {
                        capStarted = true;
                        cap.awaitStarted(8000);
                    } else {
                        OpLog.get(MainActivity.this).w("自动抓日志未能启动：" + err);
                    }
                }
                ModeController mc = new ModeController(MainActivity.this, p).setProgress(new ModeController.Progress() {
                    @Override public void onStage(final String stage) {
                        ui.post(new Runnable() { @Override public void run() { tvStage.setText(stage); } });
                    }
                });
                final ModeController.Result r;
                switch (op) {
                    case TO_NATIVE: r = mc.switchToNative(true); break;
                    case TO_VENDOR: r = mc.switchToVendor(force, true); break;
                    case VENDOR_ON: r = mc.setVendorBt(true); break;
                    case VENDOR_OFF: r = mc.setVendorBt(false); break;
                    case NATIVE_ON: r = mc.setNativeBt(true); break;
                    default: r = mc.setNativeBt(false); break;
                }
                final ModeController.Status s = mc.readStatus();
                if (capStarted) {
                    ui.post(new Runnable() { @Override public void run() { tvStage.setText("保存日志…"); } });
                    File f = cap.stop();
                    FeedbackBundle.pruneAutoCaptures();
                    if (f != null) OpLog.get(MainActivity.this).i("本次操作日志已自动保存：" + f.getAbsolutePath());
                }
                ui.post(new Runnable() {
                    @Override public void run() {
                        setBusy(false, null);
                        showStatus(s);
                        bindProfile();
                        fullNative();   // 切换成功后 root 已在手，顺便做完整判断（谁在工作可能变了）
                        // 切回厂家蓝牙成功后，提示可选重启（部分车机切回后需重启才能完全恢复）
                        if (op == Op.TO_VENDOR && r.ok) {
                            // 开机自启若开着且目标是原生，重启后会又被切回原生——顺手关掉
                            boolean bootDisabled = disableBootTakeoverIfNeeded();
                            promptRebootAfterRestore(r, bootDisabled);
                        } else if (r.needReboot) {
                            // 切换失败已撤销，但没有现场重启厂家服务：必须重启车机才能恢复原车蓝牙
                            promptRebootAfterRollback(r);
                        } else if (op == Op.TO_NATIVE && r.ok) {
                            showNativeSuccess();
                        } else resultDialog(r);
                    }
                });
            }
        });
    }

    /** 切到原生成功：大字显示蓝牙名 + 一键去配对 / 一键开机自动切，省得用户不知道下一步 */
    private void showNativeSuccess() {
        String name = NativeBt.name();
        StringBuilder msg = new StringBuilder();
        if (name != null) msg.append("蓝牙名称：").append(name).append("\n\n");
        msg.append("现在用手机搜索这个名字并配对、连接。车机这边没有系统蓝牙设置时，可点下面「去配对手机」。");
        msg.append("\n\n切换不是永久的，重启车机会恢复原车蓝牙。");
        boolean bootOn = Prefs.bootEnabled(this) && "native".equals(Prefs.bootTarget(this));
        boolean canBoot = profile != null && !profile.nativeOnly && !bootOn;
        if (bootOn) msg.append("已开启开机自动切到原生蓝牙，重启后也会自动切。");
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("✅ 已切到原生蓝牙")
                .setMessage(msg)
                .setPositiveButton("去配对手机", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        startActivity(new Intent(MainActivity.this, BluetoothActivity.class));
                    }
                })
                .setNegativeButton("知道了", null);
        if (canBoot) {
            b.setNeutralButton("以后开机自动切", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) {
                    Prefs.setBootEnabled(MainActivity.this, true);
                    Prefs.setBootTarget(MainActivity.this, "native");
                    toast("已设为：开机自动切到原生蓝牙（可在设置里关闭）");
                }
            });
        }
        b.show();
    }

    private void resultDialog(ModeController.Result r) {
        if (r.ok) {
            toast(r.message);
        } else {
            new AlertDialog.Builder(this)
                    .setTitle("操作未成功")
                    .setMessage(r.message + "\n\n可展开下方“状态详情”和“日志”查看具体原因。")
                    .setPositiveButton("好", null)
                    .show();
        }
    }

    /** 若开机自启开着且目标是原生蓝牙，切回厂家后重启会又被切回原生——关掉它。
     *  返回是否执行了关闭（用于提示用户）。 */
    private boolean disableBootTakeoverIfNeeded() {
        if (Prefs.bootEnabled(this) && "native".equals(Prefs.bootTarget(this))) {
            Prefs.setBootEnabled(this, false);
            return true;
        }
        return false;
    }

    /** 切回厂家蓝牙成功后调用：提示可选重启。部分车机（如 GKUI）切回后，
     *  厂家蓝牙需要重启车机重新初始化芯片才能完全恢复，故给出建议但不强制。 */
    private void promptRebootAfterRestore(ModeController.Result r, boolean bootDisabled) {
        String label = profile != null ? profile.vendor.label : "厂家蓝牙";
        StringBuilder msg = new StringBuilder(r.message);
        if (bootDisabled) {
            msg.append("\n\n已同时关闭「开机自动切换到原生蓝牙」，否则重启后会又被切回原生。")
               .append("以后想恢复自动接管，去设置里重新打开即可。");
        }
        if (r.needReboot) {
            msg.append("\n\n现在").append(label).append("还没有启动，重启车机后会自动恢复。是否现在重启？");
        } else {
            msg.append("\n\n部分车机切回后，").append(label).append("需要重启车机才能完全恢复（蓝牙芯片重新初始化）。")
               .append("如果").append(label).append("暂时搜不到/连不上设备，重启一次即可。是否现在重启？");
        }
        new AlertDialog.Builder(this)
                .setTitle("已切回" + label)
                .setMessage(msg)
                .setPositiveButton("立即重启", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { doReboot(); }
                })
                .setNegativeButton("稍后手动重启", null)
                .show();
    }

    /** 切原生失败、已撤销切换但没现场重启厂家服务（避免车机卡死）：提示重启 */
    private void promptRebootAfterRollback(ModeController.Result r) {
        String label = profile != null ? profile.vendor.label : "厂家蓝牙";
        new AlertDialog.Builder(this)
                .setTitle("切换失败，需要重启车机")
                .setMessage(r.message + "\n\n" + label + "要重启车机后才会恢复，在那之前车机蓝牙用不了。"
                        + "\n\n如果方便，先点主界面的「导出反馈包」发给开发者，再重启。是否现在重启？")
                .setPositiveButton("立即重启", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { doReboot(); }
                })
                .setNegativeButton("稍后（先导出反馈包）", null)
                .setCancelable(false)
                .show();
    }

    private void doReboot() {
        toast("正在重启车机…");
        WORKER.execute(new Runnable() {
            @Override public void run() {
                // reboot 会直接触发重启，进程随即被终止，一般收不到返回结果
                RootShell.runScript("sync; reboot || svc power reboot || setprop sys.powerctl reboot", 12);
            }
        });
    }

    /**
     * 判断并在首页显示「这台车到底有没有原生蓝牙」。独立于车型，没选车型也能用。
     * 在后台跑一次只读探测（复用同一个 root 会话，不额外提权）。force=false 时已检测过就直接用缓存。
     */
    /** 进首页的快速判断：不需要 root，只看蓝牙程序和系统接口。已有完整结果就直接用。 */
    private void quickNative() {
        if (nativeChecking) return;
        if (lastProbe != null) { showNative(lastProbe.nativeCheck, false); return; }
        if (lastQuick != null) { showNative(lastQuick, true); return; }
        tvNativeValue.setText("检测中…");
        tvNativeDetail.setText("正在读取蓝牙程序 / 系统接口");
        setDot(0xFF6B7A8D);
        WORKER.execute(new Runnable() {
            @Override public void run() {
                final NativeCheck c = Prober.quickNativeCheck(MainActivity.this);
                ui.post(new Runnable() { @Override public void run() {
                    lastQuick = c;
                    if (lastProbe == null) showNative(c, true);
                }});
            }
        });
    }

    /** 完整判断：用 root 把芯片/驱动也查出来。点卡片或切换后调用（这时才需要授权）。 */
    private void fullNative() {
        if (nativeChecking) return;
        if (ModeController.isBusy()) { toast("正在切换中，完成后再检测"); return; }
        nativeChecking = true;
        tvNativeValue.setText("检测中…（需要 root）");
        tvNativeDetail.setText("正在读取蓝牙程序 / 接口 / 驱动 / 芯片");
        setDot(0xFF6B7A8D);
        WORKER.execute(new Runnable() {
            @Override public void run() {
                final Prober.Outcome o = Prober.run(MainActivity.this);
                ui.post(new Runnable() { @Override public void run() {
                    nativeChecking = false;
                    lastProbe = o;
                    showNative(o.nativeCheck, false);
                }});
            }
        });
    }

    private void showNative(NativeCheck c, boolean quick) {
        if (c == null) { tvNativeValue.setText("未检测"); tvNativeDetail.setText("轻触检测"); setDot(0xFF6B7A8D); return; }
        tvNativeValue.setText(c.verdict.title);
        int color = c.verdict.level == NativeCheck.Level.GOOD ? 0xFF22C55E
                : c.verdict.level == NativeCheck.Level.BAD ? 0xFFEF4444 : 0xFFF59E0B;
        tvNativeValue.setTextColor(color);
        setDot(color);
        tvNativeDetail.setText(quick ? "轻触用 root 确认芯片、看能不能用" : "轻触查看详情 / 重新检测");
    }

    private void setDot(int color) { setBg(nativeDot, color, 6); }

    /** 点卡片：有完整结果就弹详情（可重新检测），否则用 root 做一次完整检测 */
    private void onNativeCardTap() {
        if (ModeController.isBusy()) { toast("正在切换中，完成后再检测"); return; }
        final Prober.Outcome o = lastProbe;
        if (o == null || o.nativeCheck == null) { fullNative(); return; }
        new AlertDialog.Builder(this)
                .setTitle("有没有原生蓝牙")
                .setMessage(o.nativeCheck.text()
                        + (o.error != null ? "\n探测未完成（多半是没有 root）：" + o.error : ""))
                .setPositiveButton("好", null)
                .setNeutralButton("重新检测", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { fullNative(); }
                })
                .show();
    }

    private void refreshStatus() {
        if (profile == null) return;
        // 开机自启正在后台切换时，读状态会绑定厂家服务、把刚关掉的厂家蓝牙又拉起来
        if (ModeController.isBusy()) { tvModeHint.setText("正在切换中，完成后轻触刷新"); return; }
        final VehicleProfile p = profile;
        tvModeHint.setText("读取中…");
        WORKER.execute(new Runnable() {
            @Override public void run() {
                final ModeController.Status s = new ModeController(MainActivity.this, p).readStatus();
                ui.post(new Runnable() { @Override public void run() { showStatus(s); } });
            }
        });
    }

    /** 蓝牙开关或改名后，首页的名称跟着变，不用手动刷新 */
    private final BroadcastReceiver btNameReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { updateBtName(); }
    };

    /** 原生蓝牙开着时，在首页显示它的名字（手机要搜的就是这个）。只用系统接口，不需要 root */
    private void updateBtName() {
        if (!Boolean.TRUE.equals(NativeBt.isEnabled())) {
            tvBtName.setVisibility(View.GONE);
            return;
        }
        String name = NativeBt.name();
        tvBtName.setText((name != null ? "原生蓝牙名称：" + name : "原生蓝牙已开，但读不到名称") + "  ✎ 改名");
        tvBtName.setVisibility(View.VISIBLE);
    }

    private void renameDialog() {
        if (ModeController.isBusy()) { toast("正在切换中，完成后再改名"); return; }
        final EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        String now = NativeBt.name();
        if (now != null) { et.setText(now); et.setSelection(et.length()); }
        new AlertDialog.Builder(this)
                .setTitle("修改原生蓝牙名称")
                .setMessage("手机搜索时会看到这个名字。只改原生蓝牙，不影响原车蓝牙。\n已配对的手机可能还显示旧名字，重新连接或重新配对后会更新。")
                .setView(et)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { rename(et.getText().toString().trim()); }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void rename(final String name) {
        if (name.isEmpty()) { toast("名称不能为空，没有修改"); return; }
        if (name.getBytes(java.nio.charset.Charset.forName("UTF-8")).length > NativeBt.MAX_NAME_BYTES) {
            toast("名称太长，没有修改");
            return;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                final boolean ok = NativeBt.renameAndWait(name);
                OpLog.get(MainActivity.this).i("修改原生蓝牙名称：" + (ok ? "成功，" + name : "没有生效"));
                ui.post(new Runnable() { @Override public void run() {
                    updateBtName();
                    toast(ok ? "蓝牙名称已改为：" + name : "改名没有生效，请确认原生蓝牙开着，再试一次");
                } });
            }
        }, "bt-rename").start();
    }

    private void showStatus(ModeController.Status s) {
        updateBtName();
        if (profile == null) return;
        lastMode = s.mode;
        tvState.setText(s.text(profile));
        if (!stateExpanded) { /* 保持折叠，内容已更新 */ }
        if (s.rootError != null) {
            lastMode = Mode.UNKNOWN;
            tvMode.setText("无法检测");
            tvModeHint.setText(s.rootError);
            badge(0xFF7A2323);
            return;
        }
        String label = s.mode == Mode.VENDOR ? profile.vendor.label : s.mode.label;
        tvMode.setText(label);
        updatePrimary();
        switch (s.mode) {
            case NATIVE: badge(0xFF1E7D4F); break;
            case VENDOR: badge(0xFF245C9E); break;
            default: badge(0xFF8A5A12);
        }
        if (s.mode == Mode.UNKNOWN && !profile.nativeOnly) {
            // 半切换状态：两边蓝牙都可能用不了，引导用户做完整切换或切回
            tvModeHint.setText("半切换状态：请点“切到原生蓝牙”或“切回" + profile.vendor.label + "”");
            return;
        }
        StringBuilder hint = new StringBuilder();
        if (s.nativeEnabled != null) hint.append("原生 ").append(s.nativeEnabled ? "开" : "关");
        if (s.vendorEnabled != null) hint.append("  ").append(profile.vendor.label).append(' ').append(s.vendorEnabled ? "开" : "关");
        hint.append("  · 轻触刷新");
        tvModeHint.setText(hint.toString());
    }

    private void badge(int color) { setBg(cardMode, color, 18); }

    /** 智能主按钮：原生模式→恢复原车；其它→让蓝牙能用。没选车型 / 仅原生开关的车型不显示。 */
    private void updatePrimary() {
        boolean show = profile != null && !profile.nativeOnly;
        btnPrimary.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        boolean toVendor = lastMode == Mode.NATIVE;
        btnPrimary.setText(toVendor ? "恢复原车蓝牙" : "让蓝牙能正常用");
        setBg(btnPrimary, toVendor ? 0xFF3B82F6 : 0xFF1E7D4F, 14);
        btnPrimary.setTextColor(0xFFFFFFFF);
        btnPrimary.setEnabled(!ModeController.isBusy());
        btnPrimary.setAlpha(ModeController.isBusy() ? 0.45f : 1f);
    }

    private void setBg(View v, int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusDp * getResources().getDisplayMetrics().density);
        v.setBackground(g);
    }

    private void setBusy(boolean busy, String stage) {
        cardProgress.setVisibility(busy ? View.VISIBLE : View.GONE);
        if (stage != null) tvStage.setText(stage);
        if (busy) {
            setButtonsEnabled(false);
            findViewById(R.id.btnVendorOn).setEnabled(false);
            findViewById(R.id.btnVendorOff).setEnabled(false);
            findViewById(R.id.btnToNative).setEnabled(false);
            findViewById(R.id.btnToVendor).setEnabled(false);
            btnPrimary.setEnabled(false); btnPrimary.setAlpha(0.45f);
        } else {
            bindProfile();
        }
    }

    private void setButtonsEnabled(boolean en) {
        for (Button b : actionButtons) {
            b.setEnabled(en);
            b.setAlpha(en ? 1f : 0.45f);
        }
    }

    private void dim(int id, boolean en) {
        View v = findViewById(id);
        v.setEnabled(en);
        v.setAlpha(en ? 1f : 0.45f);
    }

    private void exportLog() {
        try {
            File dir = new File(ProfileRepository.sdDir(), "logs");
            if (!dir.exists()) dir.mkdirs();
            String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            File out = new File(dir, "log_" + ts + ".txt");
            OpLog.get(this).exportTo(out);
            toast("已导出：" + out.getAbsolutePath());
        } catch (Exception e) {
            toast("导出失败：" + e.getMessage());
        }
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
}
