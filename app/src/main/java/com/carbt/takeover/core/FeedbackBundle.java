package com.carbt.takeover.core;

import android.content.Context;
import android.os.Build;

import com.carbt.takeover.BuildConfig;
import com.carbt.takeover.probe.Prober;
import com.carbt.takeover.profile.ProfileRepository;
import com.carbt.takeover.profile.VehicleProfile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 一键反馈包：把排查需要的东西打成一个 zip，用户只发这一个文件。
 * 内容：概要（版本/车机/当前状态）、重新探测的诊断、当前车型配置、完整操作日志、最近几份 logcat 抓取。
 * zip 内文件名只用 ASCII，避免解压时乱码。只能在后台线程调用（要 root、要几秒到几十秒）。
 */
public final class FeedbackBundle {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int MAX_CAPTURES = 3;

    private FeedbackBundle() {}

    /** 自动抓日志存放目录 */
    public static File autoCaptureDir() {
        return new File(ProfileRepository.sdDir(), "diag/auto");
    }

    /** 自动抓取目录只保留最新几份 */
    public static void pruneAutoCaptures() {
        List<File> caps = listCaptures(autoCaptureDir());
        for (int i = MAX_CAPTURES; i < caps.size(); i++) caps.get(i).delete();
    }

    public static File build(Context c, VehicleProfile profile) throws Exception {
        OpLog log = OpLog.get(c);
        log.i("正在生成反馈包…");
        File outDir = new File(ProfileRepository.sdDir(), "feedback");
        if (!outDir.exists()) outDir.mkdirs();
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String model = Build.MODEL == null ? "unknown" : Build.MODEL.replaceAll("[^A-Za-z0-9_-]+", "_");
        File zip = new File(outDir, "feedback_" + model + "_" + ts + ".zip");

        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zip))) {
            // 00 概要
            StringBuilder sum = new StringBuilder();
            sum.append("# 车机蓝牙接管 反馈包\n");
            sum.append("软件版本：").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE).append(")\n");
            sum.append("生成时间：").append(ts).append('\n');
            sum.append("车机：").append(Build.MANUFACTURER).append(" / ").append(Build.BRAND).append(" / ")
                    .append(Build.MODEL).append(" / ").append(Build.HARDWARE).append('\n');
            sum.append("Android：").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
            sum.append("root 方式：").append(Prefs.rootMethod(c)).append('\n');
            sum.append("开机自启：").append(Prefs.bootEnabled(c)).append("  目标：").append(Prefs.bootTarget(c)).append('\n');
            if (profile != null) {
                sum.append("当前车型：").append(profile.id).append("  ").append(profile.displayName())
                        .append(profile.verified ? "" : "（未验证）").append('\n');
                try {
                    ModeController.Status s = new ModeController(c, profile).readStatus();
                    sum.append("\n## 当前状态\n").append(s.text(profile)).append('\n');
                } catch (Exception e) {
                    sum.append("\n读取状态失败：").append(e).append('\n');
                }
            } else {
                sum.append("当前车型：未选择\n");
            }
            putText(zos, "00_summary.txt", sum.toString());

            // 01 诊断（重新探测一次）
            try {
                Prober.Outcome o = Prober.run(c);
                putFile(zos, "01_probe_diag.txt", Prober.exportDiag(c, o));
            } catch (Exception e) {
                putText(zos, "01_probe_failed.txt", "探测失败：" + e);
            }

            // 02 当前车型配置
            if (profile != null && profile.rawJson != null) {
                putText(zos, "02_profile.json", profile.rawJson);
            }

            // 03 完整操作日志
            File tmp = new File(outDir, ".oplog.tmp");
            try {
                log.exportTo(tmp);
                putFile(zos, "03_oplog.txt", tmp);
            } finally {
                tmp.delete();
            }

            // 04 最近的 logcat 抓取（自动 + 手动，取最新几份）
            List<File> caps = new ArrayList<>();
            caps.addAll(listCaptures(autoCaptureDir()));
            caps.addAll(listCaptures(new File(ProfileRepository.sdDir(), "diag")));
            sortNewestFirst(caps);
            for (int i = 0; i < caps.size() && i < MAX_CAPTURES; i++) {
                putFile(zos, "04_logcat_" + (i + 1) + "_" + caps.get(i).getName(), caps.get(i));
            }
            if (caps.isEmpty()) putText(zos, "04_no_logcat.txt", "没有找到日志抓取文件。");
        }
        log.i("反馈包已生成：" + zip.getAbsolutePath());
        return zip;
    }

    private static List<File> listCaptures(File dir) {
        File[] fs = dir.listFiles();
        List<File> out = new ArrayList<>();
        if (fs == null) return out;
        for (File f : Arrays.asList(fs)) {
            if (f.isFile() && f.getName().startsWith("capture_") && f.getName().endsWith(".txt")) out.add(f);
        }
        sortNewestFirst(out);
        return out;
    }

    private static void sortNewestFirst(List<File> fs) {
        Collections.sort(fs, new Comparator<File>() {
            @Override public int compare(File a, File b) {
                long d = b.lastModified() - a.lastModified();
                return d > 0 ? 1 : d < 0 ? -1 : 0;
            }
        });
    }

    private static void putText(ZipOutputStream zos, String name, String text) throws Exception {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(text.getBytes(UTF8));
        zos.closeEntry();
    }

    private static void putFile(ZipOutputStream zos, String name, File f) throws Exception {
        if (f == null || !f.exists()) return;
        zos.putNextEntry(new ZipEntry(name));
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) zos.write(buf, 0, n);
        }
        zos.closeEntry();
    }
}
