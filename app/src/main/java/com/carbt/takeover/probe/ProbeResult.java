package com.carbt.takeover.probe;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 探测输出解析。不依赖 Android API，可在电脑上测试。 */
public class ProbeResult {

    public static class DevNode {
        public String name;      // 完整路径 /dev/xxx
        public char type;        // c b l - d
        public int major = -1;
        public int minor = -1;
        public String linkTarget;
        public String raw;

        @Override public String toString() { return raw; }
    }

    public static class BtProc {
        public int pid;
        public String cmd;           // 进程名（cmdline）
        public List<String> devs = new ArrayList<>();  // 打开的 /dev 节点
    }

    public String raw = "";
    public final Map<String, List<String>> sections = new LinkedHashMap<>();
    public final Map<String, String> props = new LinkedHashMap<>();
    public final Map<String, String> services = new LinkedHashMap<>();   // init.svc.X -> 状态
    public final List<String> psLines = new ArrayList<>();
    public final Map<String, DevNode> devs = new LinkedHashMap<>();      // 路径 -> 节点
    public final Map<Integer, String> charMajors = new LinkedHashMap<>(); // /proc/devices 字符设备
    public final Set<String> packages = new LinkedHashSet<>();
    public final Set<String> disabledPackages = new LinkedHashSet<>();
    public final List<String> hal = new ArrayList<>();
    public final List<String> libbt = new ArrayList<>();
    public final List<BtProc> btProcs = new ArrayList<>();
    public final List<String> initRc = new ArrayList<>();
    public final List<String> rfkill = new ArrayList<>();

    private static final Pattern PROP = Pattern.compile("^\\[(.+?)\\]:\\s*\\[(.*)\\]$");
    private static final Pattern MAJMIN = Pattern.compile("(\\d+),\\s*(\\d+)");
    private static final Pattern DEVLINE = Pattern.compile("^\\s*(\\d+)\\s+(\\S+)\\s*$");

    public static ProbeResult parse(String output) {
        ProbeResult r = new ProbeResult();
        r.raw = output == null ? "" : output;
        String cur = null;
        for (String line : r.raw.split("\n")) {
            String l = line.replace("\r", "");
            if (l.startsWith("### ")) {
                cur = l.substring(4).trim();
                if (!r.sections.containsKey(cur)) r.sections.put(cur, new ArrayList<String>());
                continue;
            }
            if (cur != null && !l.trim().isEmpty()) r.sections.get(cur).add(l);
        }

        for (String l : r.sec("GETPROP")) {
            Matcher m = PROP.matcher(l.trim());
            if (!m.matches()) continue;
            r.props.put(m.group(1), m.group(2));
            if (m.group(1).startsWith("init.svc.")) r.services.put(m.group(1).substring(9), m.group(2));
        }
        r.psLines.addAll(r.sec("PS"));
        for (String l : r.sec("DEV")) {
            DevNode d = parseLs(l, "/dev/");
            if (d != null) r.devs.put(d.name, d);
        }
        boolean inChar = false;
        for (String l : r.sec("PROC_DEVICES")) {
            if (l.startsWith("Character")) { inChar = true; continue; }
            if (l.startsWith("Block")) { inChar = false; continue; }
            if (!inChar) continue;
            Matcher m = DEVLINE.matcher(l);
            if (m.matches()) r.charMajors.put(Integer.parseInt(m.group(1)), m.group(2));
        }
        for (String l : r.sec("PKG_ALL")) if (l.startsWith("package:")) r.packages.add(l.substring(8).trim());
        for (String l : r.sec("PKG_DISABLED")) if (l.startsWith("package:")) r.disabledPackages.add(l.substring(8).trim());
        r.hal.addAll(r.sec("HAL"));
        r.libbt.addAll(r.sec("LIBBT"));
        r.initRc.addAll(r.sec("INIT_RC"));
        r.rfkill.addAll(r.sec("RFKILL"));

        BtProc curProc = null;
        boolean awaitCmd = false;
        for (String l : r.sec("FD")) {
            if (awaitCmd && curProc != null) {
                // cmdline 以 \0 分隔参数
                curProc.cmd = l.replace('\0', ' ').trim();
                awaitCmd = false;
                continue;
            }
            if (l.startsWith("PID ")) {
                String rest = l.substring(4).trim();
                int sp = rest.indexOf(' ');
                curProc = new BtProc();
                try {
                    curProc.pid = Integer.parseInt(sp > 0 ? rest.substring(0, sp) : rest);
                } catch (NumberFormatException e) {
                    curProc.pid = -1;
                }
                curProc.cmd = sp > 0 ? rest.substring(sp + 1).trim() : "";
                awaitCmd = sp < 0;   // 新格式：PID 行只有数字，下一行是进程名
                r.btProcs.add(curProc);
                continue;
            }
            int arrow = l.indexOf("-> ");
            if (curProc != null && arrow > 0) {
                String target = l.substring(arrow + 3).trim();
                if (target.startsWith("/dev/") && !curProc.devs.contains(target)) curProc.devs.add(target);
            }
        }
        return r;
    }

    /** 兼容 toolbox（无链接数列）和 GNU ls -l 两种格式 */
    static DevNode parseLs(String line, String dirPrefix) {
        String l = line.trim();
        if (l.isEmpty() || l.startsWith("total")) return null;
        char t = l.charAt(0);
        if ("cbl-dps".indexOf(t) < 0) return null;
        DevNode d = new DevNode();
        d.type = t;
        d.raw = l;
        String namePart = l;
        if (t == 'l') {
            int arrow = l.indexOf(" -> ");
            if (arrow < 0) return null;
            d.linkTarget = l.substring(arrow + 4).trim();
            namePart = l.substring(0, arrow);
        }
        String[] tok = namePart.trim().split("\\s+");
        String name = tok[tok.length - 1];
        d.name = name.startsWith("/") ? name : dirPrefix + name;
        if (t == 'c' || t == 'b') {
            Matcher m = MAJMIN.matcher(l);
            if (m.find()) {
                d.major = Integer.parseInt(m.group(1));
                d.minor = Integer.parseInt(m.group(2));
            }
        }
        return d;
    }

    public List<String> sec(String name) {
        List<String> l = sections.get(name);
        return l == null ? new ArrayList<String>() : l;
    }

    public boolean processRunning(String name) {
        for (String l : psLines) {
            String[] tok = l.trim().split("\\s+");
            String last = tok[tok.length - 1];
            if (last.equals(name) || last.endsWith("/" + name)) return true;
        }
        return false;
    }

    public String prop(String key) {
        String v = props.get(key);
        return v == null ? "" : v;
    }
}
