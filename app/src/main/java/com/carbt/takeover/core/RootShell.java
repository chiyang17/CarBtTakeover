package com.carbt.takeover.core;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * root 执行。支持两种方式：
 *  - su：常规永久 root（Magisk/SuperSU 等），查找 su 二进制。
 *  - mtksu：临时 root（mtk-su，CVE-2020-0069），用户自行放到 /data/local/tmp/mtk-su，软件只调用不拷贝。
 * 方式由 Prefs.rootMethod 决定。必须在后台线程调用。
 *
 * 只提权一次：整个 App 进程只保持一个常驻 root 会话（一个交互式 root shell）。第一次用时启动并提权，
 * 之后的检测 / 切换 / 回滚 / 抓日志都把脚本喂给同一个会话，不再反复拉起 mtk-su。mtk-su 每次启动都要
 * 重新利用漏洞提权，而提权本身就可能让车机崩溃——反复提权是之前「卡死」的一个来源。
 *
 * 每条脚本用 ( … ) 子壳包起来执行：脚本里的 `exit N` 只结束子壳，不会关掉会话；子壳结束后再 echo 一个
 * 唯一结束标记带上 $?，据此回收输出和退出码。
 */
public final class RootShell {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String[] CANDIDATES = {
            "/system/xbin/su", "/system/bin/su", "/sbin/su", "/su/bin/su", "/system/sbin/su", "su"
    };
    public static final String MTKSU_NAME = "mtk-su";
    // 用户自行放置并赋可执行权限（adb push + chmod 755），软件只调用，不负责拷贝
    public static final String MTKSU_PATH = "/data/local/tmp/mtk-su";
    private static volatile String suPath;
    private static volatile Context appCtx;

    private RootShell() {}

    /** 任一入口 Activity/Service 启动时调用一次，供读取设置（root 方式）用。 */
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
        public boolean stuck;  // 超时后没能确认结束残留脚本（调用方据此决定是否冒险回滚）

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
     * 用一次性的 `su -c id` 探测（不占用常驻会话）。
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

    /** 本次常驻会话实际使用的方式（可能因自动兜底而与设置不同）。没有会话时返回设置值。 */
    public static String effectiveMethod() { return Session.effective != null ? Session.effective : method(); }

    /**
     * 直接使用用户放在 /data/local/tmp/mtk-su 的二进制（软件不负责拷贝）。
     * 存在则返回其路径；不存在返回 null。
     */
    public static String prepareMtksu() {
        File f = new File(MTKSU_PATH);
        if (!f.exists() || f.length() == 0) return null;
        try { f.setExecutable(true, false); } catch (Throwable ignore) {}
        return MTKSU_PATH;
    }

    /** 确认 root 可用（启动常驻会话，提权一次）。成功返回 null，失败返回原因（给界面提示）。 */
    public static String ensureRoot(int timeoutSec) {
        return Session.ensure(timeoutSec);
    }

    /** 把脚本喂给常驻 root 会话执行。会话还没建立时先建立（提权一次）。 */
    public static Result runScript(String script, int timeoutSec) {
        return Session.run(script, timeoutSec);
    }

    /** 关闭常驻会话（一般不用；用户切换提权方式时调用，让下次按新方式重新提权）。 */
    public static void closeSession() { Session.close(); }

    // ------------------------------------------------------------------ 常驻 root 会话

    /**
     * 一个常驻的交互式 root shell。所有 runScript 串行喂给它。方法都在 LOCK 下执行，保证同一时间只有
     * 一条脚本在跑；ModeController 的 BUSY 也保证切换期间不会并发，但抓日志、读状态可能来自别的线程，
     * 所以这里再加一层串行。
     */
    private static final class Session {
        private static final Object LOCK = new Object();
        private static final String END = "__CARBT_END_";

        private static Process proc;
        private static OutputStream stdin;
        private static Thread reader;
        private static final StringBuilder buf = new StringBuilder();
        private static volatile boolean alive;
        static volatile String effective;   // 实际使用的方式 su / mtksu
        private static long seq;
        private static String token = "";

        static String ensure(int timeoutSec) {
            synchronized (LOCK) { return start(Math.max(timeoutSec, 30)); }
        }

        static void close() {
            synchronized (LOCK) { kill(); }
        }

        private static final Pattern SCRIPT_PID = Pattern.compile("SCRIPT_PID=(\\d+)");

        static Result run(String script, int timeoutSec) {
            synchronized (LOCK) {
                for (int attempt = 0; attempt < 2; attempt++) {
                    String err = start(Math.max(timeoutSec, 30));
                    if (err != null) { Result r = new Result(); r.error = err; return r; }

                    long id = ++seq;
                    String marker = END + token + "_" + id + "__";
                    reset();
                    // 脚本作为后台作业跑：会话 shell echo 出作业 pid 后立刻空闲，超时时能在同一会话里把它杀掉，
                    // 不用销毁整条会话（否则回滚又要重新提权）。EXIT trap 保证脚本里的 exit N 也能回收退出码。
                    String payload = "{ trap 'echo " + marker + " $?' EXIT\n" + script + "\n} &\necho SCRIPT_PID=$!\n";
                    try {
                        stdin.write(payload.getBytes(UTF8));
                        stdin.flush();
                    } catch (IOException e) {
                        // 会话已断，重启后重试（仅当还没产出输出时，避免把切到一半的脚本重放一遍）
                        kill();
                        if (attempt == 0) continue;
                        Result r = new Result(); r.error = "root 会话写入失败：" + e.getMessage(); return r;
                    }

                    String pid = null;
                    long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
                    while (true) {
                        if (pid == null) {
                            Matcher pm = SCRIPT_PID.matcher(snapshot());
                            if (pm.find()) pid = pm.group(1);
                        }
                        String done = tryTake(marker);
                        if (done != null) return finish(done);
                        if (!alive) {
                            boolean hadOutput = stripPid(snapshot()).trim().length() > 0;
                            String out = snapshot();
                            kill();
                            if (!hadOutput && attempt == 0) break;   // 会话启动就断且没跑过东西：重启重试
                            Result r = new Result(); r.error = "root 会话中断"; r.out = stripPid(out); return r;
                        }
                        if (System.currentTimeMillis() > deadline) {
                            Result r = new Result();
                            r.timedOut = true;
                            r.out = stripPid(snapshot());
                            r.stuck = !killJob(pid);   // 杀掉卡住的后台作业，会话留着给回滚
                            return r;
                        }
                        try { Thread.sleep(50); } catch (InterruptedException e) {
                            Result r = new Result(); r.error = "被中断"; kill(); return r;
                        }
                    }
                }
                Result r = new Result(); r.error = "root 会话无法建立"; return r;
            }
        }

        private static Result finish(String done) {
            Result r = new Result();
            int sp = done.lastIndexOf(' ');
            try { r.exitCode = Integer.parseInt(done.substring(sp + 1).trim()); }
            catch (RuntimeException ex) { r.exitCode = 0; }
            r.out = stripPid(done.substring(0, sp < 0 ? done.length() : sp));
            return r;
        }

        /** 去掉我们自己插进去的 SCRIPT_PID=... 那一行，调用方看不到它 */
        private static String stripPid(String s) {
            return s.replaceAll("(?m)^SCRIPT_PID=\\d+\\r?\\n?", "");
        }

        /**
         * 杀掉超时卡住的后台作业（在同一会话里执行，不销毁会话）。返回 true = 确认已不在运行。
         * 只剩僵尸（父还没回收）也算已结束。拿不到 pid 时无法确认。
         */
        private static boolean killJob(String pid) {
            if (pid == null) return false;
            long id = ++seq;
            String marker = END + token + "_" + id + "__";
            reset();
            String cmd = "kill -9 " + pid + " 2>/dev/null; sleep 1\n"
                    + "if [ -d /proc/" + pid + " ] && ! grep 'State:.*Z' /proc/" + pid + "/status >/dev/null 2>&1; "
                    + "then echo SCRIPT_ALIVE; else echo SCRIPT_GONE; fi\n"
                    + "echo " + marker + " $?\n";
            try {
                stdin.write(cmd.getBytes(UTF8));
                stdin.flush();
            } catch (IOException e) {
                kill();
                return false;
            }
            long deadline = System.currentTimeMillis() + 15000L;
            while (true) {
                String done = tryTake(marker);
                if (done != null) return done.contains("SCRIPT_GONE");
                if (!alive) { kill(); return false; }
                if (System.currentTimeMillis() > deadline) { kill(); return false; }
                try { Thread.sleep(50); } catch (InterruptedException e) { kill(); return false; }
            }
        }

        /** 启动会话并提权（已存活则直接返回）。返回 null 成功，否则错误原因。只在 LOCK 下调用。 */
        private static String start(int timeoutSec) {
            if (alive && proc != null) return null;
            kill();

            // 自动识别：按设置优先，不可用时自动兜底到另一种，省得用户手动纠结 su / mtk-su
            String[] argv;
            File workDir = null;
            String want = method();
            String mtk = prepareMtksu();   // 非空 = mtk-su 二进制已就位
            if ("mtksu".equals(want)) {
                if (mtk != null) {
                    argv = new String[]{mtk}; workDir = new File(mtk).getParentFile(); effective = "mtksu";
                } else {
                    String su = findSu(timeoutSec);
                    if (su == null) return "未找到 mtk-su（" + MTKSU_PATH + "），也没有可用的 su";
                    argv = new String[]{su}; effective = "su";   // 设了 mtk-su 但没放二进制，有 su 就用 su
                }
            } else {
                String su = findSu(timeoutSec);
                if (su != null) {
                    argv = new String[]{su}; effective = "su";
                } else if (mtk != null) {
                    argv = new String[]{mtk}; workDir = new File(mtk).getParentFile(); effective = "mtksu"; // su 没有，自动用已放好的 mtk-su
                } else {
                    return "没有可用的 root：没找到 su，也没有放 mtk-su（" + MTKSU_PATH + "）";
                }
            }

            try {
                ProcessBuilder pb = new ProcessBuilder(argv).redirectErrorStream(true);
                if (workDir != null) pb.directory(workDir);
                proc = pb.start();
                stdin = proc.getOutputStream();
            } catch (IOException e) {
                proc = null;
                return "启动 root 会话失败：" + e.getMessage();
            }
            buf.setLength(0);
            alive = true;
            token = Long.toHexString(System.nanoTime());
            startReader();

            // 握手：确认拿到 uid=0，同时把 mtk-su 启动时的横幅等噪声吃掉
            long id = ++seq;
            String marker = END + token + "_" + id + "__";
            try {
                stdin.write(("id; echo " + marker + " $?\n").getBytes(UTF8));
                stdin.flush();
            } catch (IOException e) {
                kill();
                return "root 会话握手失败：" + e.getMessage();
            }
            long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
            while (true) {
                String done = tryTake(marker);
                if (done != null) {
                    if (done.contains("uid=0")) return null;
                    kill();
                    return ("mtksu".equals(effective) ? "mtk-su 提权失败（可能不支持该机型）：" : "root 授权失败：")
                            + done.trim();
                }
                if (!alive) { String o = snapshot(); kill(); return "root 会话启动即退出：" + o.trim(); }
                if (System.currentTimeMillis() > deadline) { kill(); return "root 提权超时"; }
                try { Thread.sleep(50); } catch (InterruptedException e) { kill(); return "被中断"; }
            }
        }

        private static void startReader() {
            final Process p = proc;
            reader = new Thread(new Runnable() {
                @Override public void run() {
                    byte[] b = new byte[2048];
                    int n;
                    try (InputStream in = p.getInputStream()) {
                        while ((n = in.read(b)) > 0) {
                            synchronized (buf) { buf.append(new String(b, 0, n, UTF8)); }
                        }
                    } catch (IOException ignore) {
                    } finally {
                        alive = false;   // 进程 stdout 关闭 = shell 结束
                    }
                }
            }, "root-session");
            reader.setDaemon(true);
            reader.start();
        }

        /** 缓冲里出现结束标记则取出标记前的输出 + 标记后到行尾的退出码（形如 "...output... 0"），否则返回 null。 */
        private static String tryTake(String marker) {
            synchronized (buf) {
                int i = buf.indexOf(marker);
                if (i < 0) return null;
                int codeStart = i + marker.length();
                int nl = buf.indexOf("\n", codeStart);
                if (nl < 0) return null;   // 退出码那行还没收全，等下一轮
                String code = buf.substring(codeStart, nl).trim();
                String out = buf.substring(0, i);
                buf.delete(0, nl + 1);     // 这条命令的内容消费掉，余下留给下一条
                return out + " " + code;
            }
        }

        private static String snapshot() {
            synchronized (buf) { return buf.toString(); }
        }

        private static void reset() {
            synchronized (buf) { buf.setLength(0); }
        }

        private static void kill() {
            alive = false;
            try { if (stdin != null) stdin.close(); } catch (IOException ignore) {}
            try { if (proc != null) proc.destroy(); } catch (Exception ignore) {}
            try { if (reader != null) reader.join(1000); } catch (InterruptedException ignore) {}
            proc = null; stdin = null; reader = null;
            synchronized (buf) { buf.setLength(0); }
        }
    }

    // ------------------------------------------------------------------ 一次性执行（供 findSu 探测用）

    public static Result exec(String[] cmd, String stdin, int timeoutSec) {
        return exec(cmd, stdin, timeoutSec, null);
    }

    public static Result exec(String[] cmd, String stdin, int timeoutSec, File workDir) {
        final Result r = new Result();
        final Process p;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (workDir != null) pb.directory(workDir);
            p = pb.start();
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
