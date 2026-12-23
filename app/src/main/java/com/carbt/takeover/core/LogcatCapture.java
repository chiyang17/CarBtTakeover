package com.carbt.takeover.core;

import android.os.Build;

import java.io.File;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * App 内一键抓 logcat + dmesg，用于排查切换/开蓝牙失败。
 * 开始：清空 logcat，在共享 root 会话里把 logcat 甩到后台落盘；结束：杀掉 logcat、追加 dmesg。
 *
 * 不再单独起一个 root 进程：全部走 RootShell 的常驻会话（su / mtk-su 自动适配），这样「抓日志 + 切换」
 * 整个过程和切换脚本共用同一次提权。只能在后台线程调用 start/stop。
 */
public final class LogcatCapture {

    @SuppressWarnings("unused")
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Pattern PID = Pattern.compile("CAPTURE_PID=(\\d+)");

    private static LogcatCapture instance;

    private volatile String logcatPid;
    private volatile boolean running;
    private File file;

    private LogcatCapture() {}

    public static synchronized LogcatCapture get() {
        if (instance == null) instance = new LogcatCapture();
        return instance;
    }

    public boolean isRunning() { return running; }

    public File currentFile() { return file; }

    /** 后台 logcat 是否已经拿到 pid（start 成功后即已拿到）。 */
    public boolean awaitStarted(long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (logcatPid == null && running && System.currentTimeMillis() < end) {
            try { Thread.sleep(100); } catch (InterruptedException e) { break; }
        }
        return logcatPid != null;
    }

    /** 开始录制，返回错误信息；成功返回 null。 */
    public synchronized String start(File dir) {
        if (running) return "已在抓取中";
        if (!dir.exists()) dir.mkdirs();
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        file = new File(dir, "capture_" + ts + ".txt");
        String path = sq(file.getAbsolutePath());

        // 清空旧日志 → 用经典 ( cmd & ) 甩出法把后台 logcat 脱离子壳（reparent 到 init，会话随即空出来继续用）→ 回报 pid。
        // logcat 直接 -f 落盘，不往会话 stdout 写，不干扰后续脚本的输出解析。
        String script =
                "echo '# CarBtTakeover 抓取 " + ts + " " + Build.MODEL + " / " + Build.VERSION.RELEASE + "' > " + path + "\n" +
                "logcat -c 2>/dev/null\n" +
                "( logcat -b main -b system -b radio -v time -f " + path + " 2>>" + path + " & echo CAPTURE_PID=$! )\n";

        logcatPid = null;
        RootShell.Result r = RootShell.runScript(script, 20);
        if (r.error != null) return "启动失败：" + r.error;
        if (r.timedOut) return "启动超时";
        Matcher m = PID.matcher(r.out);
        if (m.find()) logcatPid = m.group(1);
        if (logcatPid == null) return "未能启动后台 logcat：" + r.describe();
        running = true;
        return null;
    }

    /** 结束录制，追加 dmesg，返回文件。 */
    public synchronized File stop() {
        if (!running) return file;
        running = false;
        String path = file == null ? null : sq(file.getAbsolutePath());

        // 杀掉后台 logcat（按 pid，兜底再按名字），再追加 dmesg——都走同一个共享会话，不额外提权
        StringBuilder sb = new StringBuilder();
        if (logcatPid != null) {
            sb.append("kill ").append(logcatPid).append(" 2>/dev/null; sleep 1; kill -9 ")
              .append(logcatPid).append(" 2>/dev/null\n");
        }
        sb.append("for q in $(ps 2>/dev/null | grep '[l]ogcat' | while read a b c; do echo $b; done); do kill -9 $q 2>/dev/null; done\n");
        if (path != null) {
            sb.append("echo '' >> ").append(path).append("\n");
            sb.append("echo '===== dmesg =====' >> ").append(path).append("\n");
            sb.append("dmesg >> ").append(path).append(" 2>/dev/null\n");
        }
        RootShell.runScript(sb.toString(), 20);

        File f = file;
        logcatPid = null;
        return f;
    }

    /** 单引号包裹转义，供脚本拼接 */
    private static String sq(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
