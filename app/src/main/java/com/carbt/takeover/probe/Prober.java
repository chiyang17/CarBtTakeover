package com.carbt.takeover.probe;

import android.bluetooth.BluetoothAdapter;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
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
            return o;
        }
        o.result = ProbeResult.parse(o.shell.out);
        o.app = appSide(c, o.result, o.time);
        o.analysis = ProbeAnalyzer.analyze(o.result, o.app);
        log.i("探测结论：" + o.analysis.kind.title);
        return o;
    }

    static ProbeAnalyzer.AppSide appSide(Context c, ProbeResult r, long time) {
        ProbeAnalyzer.AppSide a = new ProbeAnalyzer.AppSide();
        a.selfPackage = c.getPackageName();
        a.timestamp = new SimpleDateFormat("yyyyMMddHHmm", Locale.US).format(new Date(time));
        try {
            a.adapterPresent = BluetoothAdapter.getDefaultAdapter() != null;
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
        return a;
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
        }
        sb.append('\n');
        if (o.error != null) sb.append("探测错误：").append(o.error).append("\n\n");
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
