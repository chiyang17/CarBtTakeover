package com.carbt.takeover.core;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;

/** su 查找与脚本执行。必须在后台线程调用。 */
public final class RootShell {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String[] CANDIDATES = {
            "/system/xbin/su", "/system/bin/su", "/sbin/su", "/su/bin/su", "/system/sbin/su", "su"
    };
    private static volatile String suPath;

    private RootShell() {}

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

    public static Result runScript(String script, int timeoutSec) {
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
