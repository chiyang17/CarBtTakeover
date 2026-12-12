package com.carbt.takeover.core;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/** 操作日志：写文件（1MB 轮转）+ 内存缓存最近 400 行给界面。 */
public final class OpLog {

    public interface Listener { void onLine(String line); }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final long MAX_BYTES = 1024 * 1024;
    private static final int MAX_LINES = 400;
    private static volatile OpLog instance;

    private final File file;
    private final File oldFile;
    private final ArrayDeque<String> recent = new ArrayDeque<>();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US);

    private OpLog(Context c) {
        file = new File(c.getFilesDir(), "op_log.txt");
        oldFile = new File(c.getFilesDir(), "op_log.1.txt");
    }

    public static OpLog get(Context c) {
        if (instance == null) {
            synchronized (OpLog.class) {
                if (instance == null) instance = new OpLog(c.getApplicationContext());
            }
        }
        return instance;
    }

    public void i(String msg) { write("I", msg); }
    public void w(String msg) { write("W", msg); }
    public void e(String msg) { write("E", msg); }

    public synchronized void write(String level, String msg) {
        String line = fmt.format(new Date()) + " " + level + " " + msg;
        recent.addLast(line);
        while (recent.size() > MAX_LINES) recent.removeFirst();
        try {
            if (file.length() > MAX_BYTES) {
                oldFile.delete();
                file.renameTo(oldFile);
            }
            try (OutputStream os = new FileOutputStream(file, true)) {
                os.write((line + "\n").getBytes(UTF8));
            }
        } catch (IOException ignore) {
        }
        final String l = line;
        main.post(new Runnable() {
            @Override public void run() {
                for (Listener li : listeners) li.onLine(l);
            }
        });
    }

    public synchronized String recentText() {
        StringBuilder sb = new StringBuilder();
        for (String l : recent) sb.append(l).append('\n');
        return sb.toString();
    }

    public void addListener(Listener l) { listeners.add(l); }
    public void removeListener(Listener l) { listeners.remove(l); }

    public synchronized void clear() {
        recent.clear();
        file.delete();
        oldFile.delete();
    }

    /** 合并旧日志与当前日志导出到目标文件 */
    public synchronized void exportTo(File out) throws IOException {
        try (OutputStream os = new FileOutputStream(out)) {
            for (File f : new File[]{oldFile, file}) {
                if (!f.exists()) continue;
                try (InputStream in = new FileInputStream(f)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                }
            }
        }
    }
}
