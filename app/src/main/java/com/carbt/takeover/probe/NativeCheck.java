package com.carbt.takeover.probe;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 直接回答“这台车机到底有没有原生蓝牙”，并逐项列出依据。不依赖 Android API，可在电脑上测试。
 *
 * 原生蓝牙要能用，四样缺一不可：蓝牙程序、系统接口、驱动、芯片。前三样能查准；
 * 芯片只能看有没有痕迹，最终要真正打开一次才算数，所以没打开过时不说“确认”。
 */
public final class NativeCheck {

    public enum Verdict {
        WORKING("有原生蓝牙，正在工作", "已经确认：原生蓝牙现在就是打开的。", Level.GOOD),
        PRESENT("有原生蓝牙", "程序、接口齐全，也找到了蓝牙芯片的痕迹。能不能用，打开一次就知道。", Level.GOOD),
        PRESENT_SHARED("有原生蓝牙，但芯片被原车蓝牙占着", "两边用同一块蓝牙芯片，要先“切到原生蓝牙”才能用，不能直接打开。", Level.GOOD),
        NO_CHIP_FOUND("系统带原生蓝牙，但没找到芯片", "程序和接口都在，但没看到原生蓝牙能用的芯片。可能是没有，也可能是这款芯片还不认识。", Level.UNSURE),
        PROGRAM_PRESENT("系统里有原生蓝牙程序", "程序和系统接口都在，还没用 root 确认芯片。点一下用 root 查芯片、看能不能用。", Level.UNSURE),
        DISABLED("有原生蓝牙，但被停用了", "系统里有原生蓝牙程序，只是被停用，重新启用后才能判断能不能用。", Level.UNSURE),
        ABSENT("没有原生蓝牙", "系统里缺少原生蓝牙必需的部分，软件补不出来。原车蓝牙不受影响。", Level.BAD),
        UNSURE("不能确定有没有原生蓝牙", "查到的信息不够或互相矛盾，请导出诊断包发给开发者。", Level.UNSURE);

        public final String title, desc;
        public final Level level;

        Verdict(String t, String d, Level l) { title = t; desc = d; level = l; }
    }

    public enum Level { GOOD, UNSURE, BAD }

    /** 单项结果：TRUE=有，FALSE=没有，null=查不出来 */
    static final class Item {
        final String name, detail;
        final Boolean ok;

        Item(String name, Boolean ok, String detail) { this.name = name; this.ok = ok; this.detail = detail; }
    }

    public Verdict verdict = Verdict.UNSURE;
    final List<Item> items = new ArrayList<>();

    private static final Pattern NODE_NAME = Pattern.compile("(hci\\d+)\\s*$");

    private NativeCheck() {}

    /**
     * @param r           root 探测结果；拿不到 root 时传 null，只用 App 自己能查到的信息
     * @param nativeNodes 原生蓝牙专用、没被厂家占用的设备节点
     * @param mtk         是否有 MTK 蓝牙芯片特征
     * @param shared      原生和厂家是否共用同一块芯片
     */
    static NativeCheck evaluate(ProbeResult r, ProbeAnalyzer.AppSide app, List<String> nativeNodes, boolean mtk, boolean shared) {
        NativeCheck c = new NativeCheck();

        // 1. 蓝牙程序
        Boolean program;
        boolean disabled = false;
        if (!app.nativeBtChecked) {
            program = null;
            c.add("蓝牙程序", null, "这个安卓版本没有独立的蓝牙程序，或没查到");
        } else if (!app.nativeBtEnabled.isEmpty()) {
            program = true;
            c.add("蓝牙程序", true, ProbeAnalyzer.pkgOf(app.nativeBtEnabled.get(0)));
        } else if (!app.nativeBtDisabled.isEmpty() || "disabled".equals(app.stdBtApp)) {
            program = false;
            disabled = true;
            c.add("蓝牙程序", false, "有，但被停用：" + (app.nativeBtDisabled.isEmpty()
                    ? "com.android.bluetooth" : ProbeAnalyzer.pkgOf(app.nativeBtDisabled.get(0))));
        } else if ("enabled".equals(app.stdBtApp)) {
            program = null;
            c.add("蓝牙程序", null, "com.android.bluetooth 在，但没找到它的蓝牙服务，可能被厂家改过");
        } else {
            program = false;
            c.add("蓝牙程序", false, "没有安装");
        }

        // 2. 系统接口
        c.add("系统接口", app.adapterPresent, app.adapterPresent
                ? (app.adapterOn ? "有，当前已打开" : "有，当前没打开") : "系统没有提供蓝牙适配器");

        // 3. 驱动、4. 芯片：要 root 才查得到
        boolean driver = false;
        List<String> chip = new ArrayList<>();
        if (r == null) {
            c.add("蓝牙驱动", null, "需要 root 才能查");
            c.add("蓝牙芯片", null, "需要 root 才能查");
        } else {
            driver = !r.hal.isEmpty() || !r.libbt.isEmpty();
            c.add("蓝牙驱动", driver, driver ? "找到 " + (r.hal.size() + r.libbt.size()) + " 个相关文件" : "没找到驱动文件");

            if (mtk) chip.add("MTK 蓝牙");
            chip.addAll(nativeNodes);
            for (String l : r.sec("BT_SYS")) {
                Matcher m = NODE_NAME.matcher(l);
                if (m.find()) chip.add(m.group(1));
            }
            for (String l : r.rfkill) {
                if (l.contains(" bluetooth ")) { chip.add("蓝牙电源开关（rfkill）"); break; }
            }
            String wcn = r.prop("ro.vendor.wcn.hardware.product");
            if (!wcn.isEmpty()) chip.add("SoC 集成无线芯片 " + wcn);
            // 没找到不等于没有：不认识的芯片也会走到这里，所以记“查不出来”而不是“没有”
            c.add("蓝牙芯片", chip.isEmpty() ? null : Boolean.TRUE,
                    chip.isEmpty() ? "没看到认识的芯片" : "找到痕迹：" + join(chip) + (shared ? "（原车蓝牙正在用）" : ""));
        }

        if (app.adapterOn) c.verdict = Verdict.WORKING;   // 能打开，说明四样都在，比任何推断都可靠
        else if (disabled) c.verdict = Verdict.DISABLED;
        else if (Boolean.FALSE.equals(program)) c.verdict = Verdict.ABSENT;
        else if (r == null) c.verdict = app.adapterPresent ? Verdict.PROGRAM_PRESENT : Verdict.UNSURE;
        else if (!app.adapterPresent && !driver) c.verdict = Verdict.ABSENT;
        else if (!app.adapterPresent || (program == null && app.nativeBtChecked)) c.verdict = Verdict.UNSURE;
        else if (shared) c.verdict = Verdict.PRESENT_SHARED;
        else if (!chip.isEmpty()) c.verdict = Verdict.PRESENT;
        else c.verdict = Verdict.NO_CHIP_FOUND;
        return c;
    }

    private void add(String name, Boolean ok, String detail) { items.add(new Item(name, ok, detail)); }

    public String text() {
        StringBuilder sb = new StringBuilder();
        sb.append("有没有原生蓝牙：").append(verdict.title).append('\n').append(verdict.desc).append("\n\n");
        for (Item i : items) {
            sb.append(i.ok == null ? "【不确定】" : i.ok ? "【有】" : "【没有】")
                    .append(i.name).append("：").append(i.detail).append('\n');
        }
        return sb.toString();
    }

    private static String join(List<String> l) {
        StringBuilder sb = new StringBuilder();
        for (String s : l) { if (sb.length() > 0) sb.append("、"); sb.append(s); }
        return sb.toString();
    }
}
