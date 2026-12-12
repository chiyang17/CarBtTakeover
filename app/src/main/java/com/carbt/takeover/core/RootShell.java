package com.carbt.takeover.core;

import android.content.Context;
import android.os.Environment;

import com.carbt.takeover.profile.ProfileRepository;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;

/**
 * root 执行。支持两种方式：
 *  - su：常规永久 root（Magisk/SuperSU 等），查找 su 二进制。
 *  - mtksu：临时 root（mtk-su，CVE-2020-0069），二进制由用户上传到 /sdcard/CarBtTakeover/mtk-su。
 * 方式由 Prefs.rootMethod 决定。必须在后台线程调用。
 */
public final class RootShell {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String[] CANDIDATES = {
            "/system/xbin/su", "/system/bin/su", "/sbin/su", "/su/bin/su", "/system/sbin/su", "su"
    };
    public static final String MTKSU_NAME = "mtk-su";   // 放在 /sdcard/CarBtTakeover/ 下
    private static volatile String suPath;
    private static volatile String mtksuExec;           // 拷贝到 filesDir 后的可执行路径
    private static volatile Context appCtx;

    private RootShell() {}

    /** 任一入口 Activity/Service 启动时调用一次，供 mtk-su 拷贝二进制、读取设置用。 */
    public static void init(Context c) {
        if (appCtx == null && c != null) appCtx = c.getApplicationContext();
    }

    private static String method() {
        return appCtx == null ? "su" : Prefs.rootMethod(appCtx);
    }

    public static class Result {
        public int exitCode = -1;
        public String out = "";
        public String err = "";
        public boolean timedOut;
        public String error;   // 启动失败等

        public boolean ok() { return error == null && !timedOut && exitCode == 0; }

        public String describe() {
            StringBuilder sb = new StringBuilder();
            sb.append("exit=").append(exitCode);
            if (timedOut) sb.append(" 超时");
            if (error != null) sb.append(" 错误=").append(error);
            if (!out.isEmpty()) sb.append("\n[stdout]\n").append(out.trim());
            if (!err.isEmpty()) sb.append("\n[stderr]\n").append(err.trim());
            return sb.toString();
        }
    }

    /**
     * 查找可用的 su，结果缓存。首次调用会触发车机的 su 授权弹窗，timeoutSec 要留出用户点击时间。
     */
    public static synchronized String findSu(int timeoutSec) {
        if (suPath != null) return suPath;
        for (String c : CANDIDATES) {
            if (!"su".equals(c) && !new File(c).exists()) continue;
            Result r = exec(new String[]{c, "-c", "id"}, null, timeoutSec);
            if (r.exitCode == 0 && r.out.contains("uid=0")) {
                suPath = c;
                return c;
            }
        }
        return null;
    }

    public static String currentMethod() { return method(); }

    /** mtk-su 源文件（用户上传位置） */
    public static File mtksuSource() {
        return new File(new File(Environment.getExternalStorageDirectory(), ProfileRepository.SD_DIR), MTKSU_NAME);
    }

    /** 把 mtk-su 拷到可执行目录并赋权，返回可执行路径；失败返回 null。 */
    public static synchronized String prepareMtksu() {
        if (appCtx == null) return null;
        if (mtksuExec != null && new File(mtksuExec).exists()) return mtksuExec;
        File src = mtksuSource();
        if (!src.exists() || src.length() == 0) return null;
        File dst = new File(appCtx.getFilesDir(), MTKSU_NAME);
        try (FileInputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(dst)) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
        } catch (IOException e) {
            return null;
        }
        dst.setReadable(true, false);
        dst.setExecutable(true, false);
        mtksuExec = dst.getAbsolutePath();
        return mtksuExec;
    }

    /** 确认 root 可用。成功返回 null，失败返回原因（给界面提示）。 */
    public static String ensureRoot(int timeoutSec) {
        if ("mtksu".equals(method())) {
            String exec = prepareMtksu();
            if (exec == null) return "未找到 mtk-su，请上传到 /sdcard/" + ProfileRepository.SD_DIR + "/" + MTKSU_NAME;
            Result r = exec(new String[]{exec, "-c", "id"}, null, timeoutSec);
            if (r.exitCode == 0 && r.out.contains("uid=0")) return null;
            return "mtk-su 提权失败（可能不支持该机型）：" + r.describe();
        }
        return findSu(timeoutSec) == null ? "没有可用的 root，或授权被拒绝" : null;
    }

    public static Result runScript(String script, int timeoutSec) {
        if ("mtksu".equals(method())) {
            String exec = prepareMtksu();
            if (exec == null) {
                Result r = new Result();
                r.error = "未找到 mtk-su，请上传到 /sdcard/" + ProfileRepository.SD_DIR + "/" + MTKSU_NAME;
                return r;
            }
            File sf = new File(appCtx.getFilesDir(), "._run.sh");
            try (FileOutputStream fo = new FileOutputStream(sf)) {
                fo.write(script.getBytes(UTF8));
            } catch (IOException e) {
                Result r = new Result();
                r.error = "写入临时脚本失败：" + e.getMessage();
                return r;
            }
            return exec(new String[]{exec, "-c", "sh '" + sf.getAbsolutePath() + "'"}, null, timeoutSec);
        }
        String su = findSu(60);
        if (su == null) {
            Result r = new Result();
            r.error = "没有可用的 root（su）";
            return r;
        }
        return exec(new String[]{su}, script + "\nexit\n", timeoutSec);
    }

    public static Result exec(String[] cmd, String stdin, int timeoutSec) {
        final Result r = new Result();
        final Process p;
        try {
            p = new ProcessBuilder(cmd).start();
        } catch (IOException e) {
            r.error = e.getMessage();
            return r;
        }
        final StringBuilder out = new StringBuilder();
        final StringBuilder err = new StringBuilder();
        Thread to = pump(p.getInputStream(), out);
        Thread te = pump(p.getErrorStream(), err);
        try {
            OutputStream os = p.getOutputStream();
            if (stdin != null) os.write(stdin.getBytes(UTF8));
            os.flush();
            os.close();
        } catch (IOException ignore) {
            // su 可能在授权被拒后立即退出
        }

        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        while (true) {
            try {
                r.exitCode = p.exitValue();
                break;
            } catch (IllegalThreadStateException running) {
                if (System.currentTimeMillis() > deadline) {
                    r.timedOut = true;
                    p.destroy();
                    break;
                }
                try { Thread.sleep(100); } catch (InterruptedException e) { p.destroy(); r.error = "被中断"; break; }
            }
        }
        try { to.join(1500); te.join(1500); } catch (InterruptedException ignore) {}
        synchronized (out) { r.out = out.toString(); }
        synchronized (err) { r.err = err.toString(); }
        return r;
    }

    private static Thread pump(final InputStream in, final StringBuilder sink) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                byte[] buf = new byte[2048];
                int n;
                try {
                    while ((n = in.read(buf)) > 0) {
                        synchronized (sink) { sink.append(new String(buf, 0, n, UTF8)); }
                    }
                } catch (IOException ignore) {
                } finally {
                    try { in.close(); } catch (IOException ignore) {}
                }
            }
        }, "su-pump");
        t.setDaemon(true);
        t.start();
        return t;
    }
}
