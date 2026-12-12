package com.carbt.takeover.core;

import java.util.LinkedHashMap;
import java.util.Map;

/** 检测脚本输出解析结果。不依赖 Android API。 */
public class BtState {

    public final Map<String, String> fields = new LinkedHashMap<>();
    public String framework = "";   // dumpsys 摘要
    public String raw = "";

    public boolean vendorPkgDisabled;
    public String vendorSvc = "";
    public String nativeSvc = "";
    public int vendorProc;
    public int nativeProc;
    public String vendorNode = "";   // ls -l 的一行，空 = 不存在
    public String nativeNode = "";
    public String forcedMode;        // 自定义脚本可输出 MODE=vendor|native

    public static BtState parse(String output) {
        BtState s = new BtState();
        s.raw = output == null ? "" : output;
        StringBuilder fw = new StringBuilder();
        boolean inFw = false;
        for (String line : s.raw.split("\n")) {
            String l = line.trim();
            if (l.isEmpty()) continue;
            if (ScriptBuilder.FW_MARK.equals(l)) { inFw = true; continue; }
            if (inFw) { fw.append(l).append('\n'); continue; }
            int eq = l.indexOf('=');
            if (eq > 0) s.fields.put(l.substring(0, eq), l.substring(eq + 1).trim());
        }
        s.framework = fw.toString().trim();
        s.vendorPkgDisabled = toInt(s.fields.get("VPKG")) > 0;
        s.vendorSvc = nz(s.fields.get("VSVC"));
        s.nativeSvc = nz(s.fields.get("NSVC"));
        s.vendorProc = toInt(s.fields.get("VPROC"));
        s.nativeProc = toInt(s.fields.get("NPROC"));
        s.vendorNode = nz(s.fields.get("VNODE"));
        s.nativeNode = nz(s.fields.get("NNODE"));
        String m = s.fields.get("MODE");
        s.forcedMode = (m == null || m.isEmpty()) ? null : m.toLowerCase();
        return s;
    }

    /** 节点类型：l=符号链接 c=字符设备 -=普通文件 空=不存在 */
    public static String nodeType(String lsLine) {
        if (lsLine == null || lsLine.isEmpty()) return "";
        return lsLine.substring(0, 1);
    }

    public String summary() {
        StringBuilder sb = new StringBuilder();
        sb.append("厂家包已禁用 VPKG=").append(vendorPkgDisabled ? 1 : 0).append('\n');
        sb.append("厂家服务 VSVC=").append(show(vendorSvc)).append("  进程 VPROC=").append(vendorProc).append('\n');
        sb.append("原生服务 NSVC=").append(show(nativeSvc)).append("  进程 NPROC=").append(nativeProc).append('\n');
        sb.append("厂家节点 VNODE=").append(show(vendorNode)).append('\n');
        sb.append("原生节点 NNODE=").append(show(nativeNode)).append('\n');
        if (forcedMode != null) sb.append("脚本给出 MODE=").append(forcedMode).append('\n');
        if (!framework.isEmpty()) sb.append("framework:\n").append(framework).append('\n');
        return sb.toString();
    }

    private static String show(String s) { return s == null || s.isEmpty() ? "(无)" : s; }

    private static String nz(String s) { return s == null ? "" : s; }

    private static int toInt(String s) {
        if (s == null) return 0;
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return 0; }
    }
}
