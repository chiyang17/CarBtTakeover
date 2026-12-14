package com.carbt.takeover.core;

import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * App 内一键抓 logcat + dmesg，用于排查切换/开蓝牙失败。
 * 开始：清空 logcat 并用 root 后台录制到 /sdcard 文件；结束：杀掉 logcat、追加 dmesg。
 * root 走 RootShell（su 或 mtk-su 自动适配）。只能在后台线程调用 start/stop。
 */
public final class LogcatCapture {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Pattern PID = Pattern.compile("CAPTURE_PID=(\\d+)");

    private static LogcatCapture instance;

    private Process proc;      // 持有的 root 会话（内含后台 logcat，wait 住）
    private Thread drain;      // 读 stdout，解析 logcat 的 pid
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

    /** 等后台 logcat 真正跑起来（拿到 pid）。mtk-su 启动较慢，不等的话操作开头的日志会漏。 */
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
        String path = file.getAbsolutePath().replace("'", "'\\''");

        // 录制脚本：清空旧日志 → 后台 logcat 直接落盘 → 回报 pid → wait 住（保持 root 会话存活）
        File cap = new File(dir, "._cap.sh");
        String script =
                "echo '# CarBtTakeover 抓取 " + ts + " " + Build.MODEL + " / " + Build.VERSION.RELEASE + "' > '" + path + "'\n" +
                "logcat -c 2>/dev/null\n" +
                "logcat -b main -b system -b radio -v time -f '" + path + "' 2>>'" + path + "' &\n" +
                "echo CAPTURE_PID=$!\n" +
                "wait\n";
        try (FileOutputStream fo = new FileOutputStream(cap)) {
            fo.write(script.getBytes(UTF8));
        } catch (Exception e) {
            return "写入录制脚本失败：" + e.getMessage();
        }
        String capPath = cap.getAbsolutePath().replace("'", "'\\''");

        // mtk-su 和 su 一样是交互式 root shell：启动后从 stdin 喂命令（不是 -c），mtk-su 还要在自身目录下运行
        String[] argv;
        File workDir = null;
        if ("mtksu".equals(RootShell.currentMethod())) {
            String exec = RootShell.prepareMtksu();
            if (exec == null) return "未找到 mtk-su，请放到 " + RootShell.MTKSU_PATH + " 并赋可执行权限";
            argv = new String[]{exec};
            workDir = new File(exec).getParentFile();
        } else {
            String su = RootShell.findSu(60);
            if (su == null) return "没有可用的 root（su）";
            argv = new String[]{su};
        }
        String stdin = "sh '" + capPath + "'\n";

        try {
            ProcessBuilder pb = new ProcessBuilder(argv).redirectErrorStream(true);
            if (workDir != null) pb.directory(workDir);
            proc = pb.start();
            OutputStream os = proc.getOutputStream();
            os.write(stdin.getBytes(UTF8));
            os.flush();
            os.close();
        } catch (Exception e) {
            proc = null;
            return "启动失败：" + e.getMessage();
        }

        logcatPid = null;
        running = true;
        final Process p = proc;
        drain = new Thread(new Runnable() {
            @Override public void run() {
                try (InputStream in = p.getInputStream()) {
                    byte[] buf = new byte[1024];
                    StringBuilder sb = new StringBuilder();
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        sb.append(new String(buf, 0, n, UTF8));
                        if (logcatPid == null) {
                            Matcher m = PID.matcher(sb);
                            if (m.find()) logcatPid = m.group(1);
                        }
                        if (sb.length() > 4096) sb.delete(0, sb.length() - 1024);
                    }
                } catch (Exception ignore) {}
            }
        }, "capture-drain");
        drain.setDaemon(true);
        drain.start();
        return null;
    }

    /** 结束录制，追加 dmesg，返回文件。 */
    public synchronized File stop() {
        if (!running) return file;
        running = false;
        // 1) 杀掉后台 logcat（按 pid，兜底再按名字），用 RootShell（su/mtk-su 自动）
        StringBuilder k = new StringBuilder();
        if (logcatPid != null) {
            k.append("kill ").append(logcatPid).append(" 2>/dev/null; sleep 1; kill -9 ").append(logcatPid).append(" 2>/dev/null\n");
        }
        k.append("for q in $(ps 2>/dev/null | grep '[l]ogcat' | while read a b c; do echo $b; done); do kill -9 $q 2>/dev/null; done\n");
        RootShell.runScript(k.toString(), 15);
        // 2) 关掉我们持有的 root 会话
        try { if (proc != null) proc.destroy(); } catch (Exception ignore) {}
        try { if (drain != null) drain.join(1500); } catch (Exception ignore) {}
        // 3) 追加 dmesg
        if (file != null) {
            String path = file.getAbsolutePath().replace("'", "'\\''");
            RootShell.runScript("echo '' >> '" + path + "'; echo '===== dmesg =====' >> '" + path + "'; dmesg >> '" + path + "' 2>/dev/null", 20);
        }
        File f = file;
        proc = null; drain = null; logcatPid = null;
        return f;
    }
}
