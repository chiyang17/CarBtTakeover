package com.carbt.takeover.probe;

import android.bluetooth.BluetoothAdapter;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Build;

import com.carbt.takeover.BuildConfig;
import com.carbt.takeover.core.OpLog;
import com.carbt.takeover.core.Prefs;
import com.carbt.takeover.core.RootShell;
import com.carbt.takeover.profile.ProfileRepository;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** 执行探测（root，只读）、收集 App 侧信息、分析，并能导出诊断包。只能在后台线程调用。 */
public final class Prober {

    public static class Outcome {
        public RootShell.Result shell;
        public ProbeResult result;
        public ProbeAnalyzer.AppSide app;
        public ProbeAnalyzer.Analysis analysis;
        public String error;
        /** 到底有没有原生蓝牙。拿不到 root 时也有（只用 App 自己能查到的信息） */
        public NativeCheck nativeCheck;
        public long time;
    }

    private static final Pattern CANDIDATE_PKG = Pattern.compile("(?i).*(nfore|goc|bt|blue).*");

    private Prober() {}

    public static Outcome run(Context c) {
        Outcome o = new Outcome();
        o.time = System.currentTimeMillis();
        OpLog log = OpLog.get(c);
        log.i("==== 开始探测（只读，不修改系统）");
        o.shell = RootShell.runScript(ProbeScript.build(), 60);
        if (o.shell.error != null || o.shell.timedOut) {
            o.error = o.shell.error != null ? o.shell.error : "探测脚本超时";
            log.e("探测失败：" + o.error);
            o.app = appSide(c, new ProbeResult(), o.time);
            o.nativeCheck = NativeCheck.evaluate(null, o.app, new java.util.ArrayList<String>(), false, false);
            return o;
        }
        o.result = ProbeResult.parse(o.shell.out);
        boolean pkgsFromApp = fillPackagesIfEmpty(c, o.result);
        o.app = appSide(c, o.result, o.time);
        o.app.packagesFromApp = pkgsFromApp;
        o.analysis = ProbeAnalyzer.analyze(o.result, o.app);
        o.nativeCheck = o.analysis.nativeCheck;
        log.i("探测结论：" + o.nativeCheck.verdict.title + "；" + o.analysis.kind.title);
        return o;
    }

    /** 不需要 root 的快速判断：只看蓝牙程序和系统接口，芯片/驱动留到完整探测（点卡片时）。 */
    public static NativeCheck quickNativeCheck(Context c) {
        ProbeAnalyzer.AppSide a = appSide(c, new ProbeResult(), System.currentTimeMillis());
        return NativeCheck.evaluate(null, a, new java.util.ArrayList<String>(), false, false);
    }

    static ProbeAnalyzer.AppSide appSide(Context c, ProbeResult r, long time) {
        ProbeAnalyzer.AppSide a = new ProbeAnalyzer.AppSide();
        a.selfPackage = c.getPackageName();
        a.timestamp = new SimpleDateFormat("yyyyMMddHHmm", Locale.US).format(new Date(time));
        try {
            BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
            a.adapterPresent = ad != null;
            a.adapterOn = ad != null && ad.isEnabled();
        } catch (Throwable t) {
            a.adapterPresent = false;
        }
        Map<String, String> nf = new LinkedHashMap<>();
        PackageManager pm = c.getPackageManager();
        for (String pkg : r.packages) {
            if (!CANDIDATE_PKG.matcher(pkg).matches()) continue;
            try {
                @SuppressWarnings("deprecation")
                PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SERVICES | PackageManager.GET_DISABLED_COMPONENTS);
                if (pi.services == null) continue;
                for (ServiceInfo si : pi.services) {
                    if (si.name != null && si.name.endsWith("NfServiceBluetooth")) nf.put(pkg, si.name);
                }
            } catch (Exception ignore) {
            }
        }
        a.nforetekServices = nf;
        checkNativeBtProgram(c, a);
        return a;
    }

    /**
     * 老系统（如东软 4.3 车机）在 root 下跑 pm 可能什么都不输出，包列表为空会导致分析误判。
     * 这时改用 App 自己的 PackageManager 读取（不需要 root），被禁用的包也能读到。
     */
    @SuppressWarnings("deprecation")
    static boolean fillPackagesIfEmpty(Context c, ProbeResult r) {
        if (!r.packages.isEmpty()) return false;
        try {
            List<ApplicationInfo> apps = c.getPackageManager().getInstalledApplications(
                    PackageManager.GET_DISABLED_COMPONENTS | PackageManager.GET_UNINSTALLED_PACKAGES);
            for (ApplicationInfo ai : apps) {
                r.packages.add(ai.packageName);
                if (!ai.enabled) r.disabledPackages.add(ai.packageName);
            }
            return !r.packages.isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 原生蓝牙能不能打开，首先要有一个能响应 android.bluetooth.IBluetooth 的服务
     * （标准系统里是 com.android.bluetooth 的 AdapterService），系统蓝牙管理服务就是绑定它来开蓝牙的。
     * 找不到或被禁用时，enable() 会返回 true 但什么都不发生。安卓 4.2 起才有这个独立程序。
     */
    @SuppressWarnings("deprecation")
    static void checkNativeBtProgram(Context c, ProbeAnalyzer.AppSide a) {
        if (Build.VERSION.SDK_INT < 17) return;
        try {
            PackageManager pm = c.getPackageManager();
            Intent i = new Intent("android.bluetooth.IBluetooth");
            List<ResolveInfo> all = pm.queryIntentServices(i, PackageManager.GET_DISABLED_COMPONENTS);
            for (ResolveInfo ri : all) {
                if (ri.serviceInfo == null) continue;
                String name = ri.serviceInfo.packageName + "/" + ri.serviceInfo.name;
                if (isServiceEnabled(pm, ri.serviceInfo)) a.nativeBtEnabled.add(name);
                else a.nativeBtDisabled.add(name);
            }
            // 有的系统 queryIntentServices 不返回被禁用的组件，单独看一下标准蓝牙程序
            try {
                ApplicationInfo ai = pm.getApplicationInfo("com.android.bluetooth", PackageManager.GET_DISABLED_COMPONENTS
                        | PackageManager.GET_UNINSTALLED_PACKAGES);
                a.stdBtApp = ai.enabled ? "enabled" : "disabled";
                if (!ai.enabled && a.nativeBtEnabled.isEmpty() && a.nativeBtDisabled.isEmpty()) {
                    a.nativeBtDisabled.add("com.android.bluetooth（整个程序被禁用）");
                }
            } catch (PackageManager.NameNotFoundException e) {
                a.stdBtApp = "missing";
            }
            a.nativeBtChecked = true;
        } catch (Throwable t) {
            a.nativeBtChecked = false;
        }
    }

    private static boolean isServiceEnabled(PackageManager pm, ServiceInfo si) {
        if (si.applicationInfo != null && !si.applicationInfo.enabled) return false;
        int st = pm.getComponentEnabledSetting(new ComponentName(si.packageName, si.name));
        if (st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                || st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER) return false;
        if (st == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) return true;
        return si.enabled;   // 默认状态，看清单里的声明
    }

    /** 诊断包：设备信息 + 结论 + 原始探测输出 + 最近日志，写到 /sdcard/CarBtTakeover/diag/ */
    public static File exportDiag(Context c, Outcome o) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("# 车机蓝牙接管 诊断包\n");
        sb.append("软件版本：").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE).append(")\n");
        sb.append("时间：").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(o.time))).append('\n');
        sb.append("Build：").append(Build.MANUFACTURER).append(" / ").append(Build.BRAND).append(" / ").append(Build.MODEL)
                .append(" / ").append(Build.DEVICE).append(" / ").append(Build.HARDWARE).append('\n');
        sb.append("Android：").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("指纹：").append(Build.FINGERPRINT).append('\n');
        sb.append("当前选择的车型：").append(String.valueOf(Prefs.profileId(c))).append('\n');
        if (o.app != null) {
            sb.append("原生适配器：").append(o.app.adapterPresent).append('\n');
            sb.append("nForeTek 服务组件：").append(o.app.nforetekServices).append('\n');
            sb.append("原生蓝牙程序：").append(o.app.nativeBtChecked
                    ? "启用 " + o.app.nativeBtEnabled + "，被禁用 " + o.app.nativeBtDisabled : "未检查").append('\n');
            if (o.app.packagesFromApp) sb.append("包列表：root 下 pm 没有输出，改由 App 读取\n");
        }
        sb.append('\n');
        if (o.error != null) {
            sb.append("探测错误：").append(o.error).append("\n\n");
            if (o.nativeCheck != null) sb.append(o.nativeCheck.text()).append('\n');
        }
        if (o.analysis != null) {
            sb.append("## 自动分析\n").append(o.analysis.text()).append('\n');
            if (o.analysis.draftJson != null) sb.append("## 草稿配置\n").append(o.analysis.draftJson).append("\n\n");
        }
        if (o.shell != null) {
            sb.append("## 原始探测输出\n").append(o.shell.out).append('\n');
            if (!o.shell.err.isEmpty()) sb.append("## stderr\n").append(o.shell.err).append('\n');
        }
        sb.append("## 最近日志\n").append(OpLog.get(c).recentText());

        File dir = new File(ProfileRepository.sdDir(), "diag");
        if (!dir.exists()) dir.mkdirs();
        String model = Build.MODEL == null ? "unknown" : Build.MODEL.replaceAll("[^A-Za-z0-9_-]+", "_");
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(o.time));
        File out = new File(dir, "diag_" + model + "_" + ts + ".txt");
        try (FileOutputStream fo = new FileOutputStream(out)) {
            fo.write(sb.toString().getBytes(Charset.forName("UTF-8")));
        }
        OpLog.get(c).i("诊断包已导出：" + out.getAbsolutePath());
        return out;
    }
}
