package com.carbt.takeover.probe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 根据探测结果判断这台车机属于哪种蓝牙结构，并在有把握时生成车型草稿 JSON。
 * 不依赖 Android API，可在电脑上测试。
 *
 * 目前只对 MTK combo 芯片（stpbt）这一类生成可切换的草稿，因为这条路已在 GKUI 上验证过。
 * 其他结构只给出判断和建议，配合诊断包人工分析，避免用猜出来的参数去停系统服务。
 */
public final class ProbeAnalyzer {

    public enum Kind {
        MTK_SHARED("共用 MTK 蓝牙芯片", "厂家蓝牙和原生蓝牙用的是同一块 MTK 芯片，可以切换（和 GKUI 同类）"),
        UART_MODULE_SOC_FREE("独立蓝牙模块 + SoC 蓝牙可能空闲", "厂家蓝牙走串口独立模块，SoC 自带的 MTK 蓝牙没被占用，可以直接试着打开原生蓝牙（不需要切换），但 SoC 蓝牙可能没接天线"),
        NO_NATIVE_STACK("没有可用的原生蓝牙程序", "系统里找不到能用的原生蓝牙程序（缺失或被禁用，常见于厂家改过系统的车机），“打开原生蓝牙”不会生效，这不是切换能解决的"),
        DUAL_RADIO("两套独立蓝牙","厂家蓝牙用的是串口外挂模块，原生蓝牙有自己独立的芯片，两者不共用硬件。不需要切换，直接打开原生蓝牙即可，厂家蓝牙照常可用"),
        UART_MODULE("厂家蓝牙走串口","厂家蓝牙进程占用了串口。可能是独立蓝牙模块（原生蓝牙无法使用，需要 USB 蓝牙），也可能是串口连接的蓝牙芯片（可以切换，但需要人工分析）"),
        NO_NATIVE("没有原生蓝牙栈", "系统里没有 Android 原生蓝牙的 HAL 和适配器，软件无法接管"),
        NATIVE_FREE("原生蓝牙未被占用", "没有发现厂家蓝牙占用硬件，可以直接用“原生蓝牙 开”试试"),
        UNKNOWN("无法判断", "特征不明显，请导出诊断包人工分析");

        public final String title;
        public final String desc;

        Kind(String t, String d) { title = t; desc = d; }
    }

    /** App 侧（需要 Android API）提供的信息 */
    public static class AppSide {
        public boolean adapterPresent;
        /** 原生蓝牙当前是否已打开 */
        public boolean adapterOn;
        public String selfPackage = "com.carbt.takeover";
        /** 含有 nForeTek 蓝牙服务组件的包 -> 服务类名 */
        public Map<String, String> nforetekServices;
        public String timestamp = "000000000000";  // yyyyMMddHHmm，用于草稿 id
        /** root 脚本没拿到包列表（老系统上 pm 可能失败），改用 App 自己读取 */
        public boolean packagesFromApp;
        /** 是否检查过原生蓝牙程序（安卓 4.2+ 才有独立的蓝牙程序） */
        public boolean nativeBtChecked;
        /** 能响应 android.bluetooth.IBluetooth 的服务（启用中 / 被禁用），格式 包名/类名 */
        public final List<String> nativeBtEnabled = new ArrayList<>();
        public final List<String> nativeBtDisabled = new ArrayList<>();
        /** 标准蓝牙程序 com.android.bluetooth：missing / disabled / enabled，未检查为 null */
        public String stdBtApp;
    }

    public static class Analysis {
        public Kind kind = Kind.UNKNOWN;
        public final List<String> findings = new ArrayList<>();  // 依据
        public final List<String> advice = new ArrayList<>();    // 建议
        public String draftJson;                                  // 可生成时非空
        public NativeCheck nativeCheck;                           // 到底有没有原生蓝牙

        public String text() {
            StringBuilder sb = new StringBuilder();
            if (nativeCheck != null) sb.append(nativeCheck.text()).append("\n");
            sb.append("蓝牙结构：").append(kind.title).append('\n').append(kind.desc).append("\n\n");
            sb.append("依据：\n");
            for (String f : findings) sb.append("· ").append(f).append('\n');
            if (!advice.isEmpty()) {
                sb.append("\n建议：\n");
                for (String a : advice) sb.append("· ").append(a).append('\n');
            }
            return sb.toString();
        }
    }

    static final Pattern BT_KW = Pattern.compile("(?i).*(bt|blue|goc|nfore|hci).*");
    static final Pattern STRONG_VENDOR_PKG = Pattern.compile("(?i).*(nforetek|goodocom|gocsdk|\\.goc\\.|\\.goc$).*");
    static final Pattern WEAK_BT_PKG = Pattern.compile("(?i).*(bluetooth|\\.bt\\.|\\.bt$|btphone|btmusic).*");
    static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9_.\\-]+");
    static final Set<String> NATIVE_SERVICES = new HashSet<>(Arrays.asList("mtkbt", "bluetoothd", "hciattach"));
    static final Set<String> NATIVE_PROCS = new HashSet<>(Arrays.asList(
            "mtkbt", "bluetoothd", "hciattach", "com.android.bluetooth", "com.mediatek.bluetooth"));
    /** 原生蓝牙 HAL 的 init 服务，如 vendor.bluetooth-1-0、vendor.bluetooth.audio-2-0。不是厂家服务 */
    static final Pattern NATIVE_HAL_SVC = Pattern.compile("(?i).*bluetooth.*\\d+[-_.]\\d+.*");
    /** 原生蓝牙芯片专用的设备节点（非 MTK）：展锐 ttyBT0、btif、hci0、Realtek rtkbt_dev 等 */
    static final Pattern NATIVE_RADIO_NODE = Pattern.compile("(?i)/dev/(ttybt\\d*|sprd_?bt\\w*|btif|hci\\d+|rtkbt_dev|ttyhci\\w*)");

    private ProbeAnalyzer() {}

    public static Analysis analyze(ProbeResult r, AppSide app) {
        Analysis a = new Analysis();

        // ---------- 1. 收集特征
        Integer stpMajor = null;
        for (Map.Entry<Integer, String> e : r.charMajors.entrySet()) {
            if (e.getValue().toLowerCase().contains("stpbt")) { stpMajor = e.getKey(); break; }
        }
        ProbeResult.DevNode stpbt = r.devs.get("/dev/stpbt");
        if (stpMajor == null) {
            for (ProbeResult.DevNode d : r.devs.values()) {
                if (d.type == 'c' && d.name.toLowerCase().endsWith("stpbt")) { stpMajor = d.major; break; }
            }
        }
        boolean mtk = r.services.containsKey("mtkbt") || stpMajor != null || stpbt != null;

        // 厂家进程：蓝牙相关、非原生、非本软件，且打开了蓝牙硬件类节点
        List<ProbeResult.BtProc> holders = new ArrayList<>();
        boolean holdsStp = false, holdsTty = false;
        Set<String> heldStpNodes = new LinkedHashSet<>();
        for (ProbeResult.BtProc p : r.btProcs) {
            String base = basename(p.cmd);
            if (NATIVE_PROCS.contains(base) || isNativeHalProc(base)
                    || base.equals(app.selfPackage) || base.startsWith(app.selfPackage + ":")) continue;
            boolean any = false;
            for (String dev : p.devs) {
                if (isStpNode(dev, stpMajor, r)) { holdsStp = true; any = true; heldStpNodes.add(dev); }
                else if (isTty(dev)) { holdsTty = true; any = true; }
                else if (isBtHw(dev)) { any = true; }
            }
            if (any) {
                holders.add(p);
                a.findings.add("进程 " + p.cmd + "（pid " + p.pid + "）占用 " + p.devs);
            }
        }

        // 厂家服务候选（原生 HAL 服务单独记）
        List<String> vendorSvcs = new ArrayList<>();
        List<String> halSvcs = new ArrayList<>();
        for (Map.Entry<String, String> e : r.services.entrySet()) {
            String n = e.getKey();
            if (NATIVE_HAL_SVC.matcher(n).matches()) { halSvcs.add(n); continue; }
            if (NATIVE_SERVICES.contains(n) || !BT_KW.matcher(n).matches() || !SAFE_NAME.matcher(n).matches()) continue;
            if ("running".equals(e.getValue())) vendorSvcs.add(0, n); else vendorSvcs.add(n);
        }
        // 与占用硬件的进程同名的服务优先
        String vendorSvc = null;
        for (String s : vendorSvcs) {
            for (ProbeResult.BtProc p : holders) if (basename(p.cmd).equals(s)) { vendorSvc = s; break; }
            if (vendorSvc != null) break;
        }
        if (vendorSvc == null && !vendorSvcs.isEmpty()) vendorSvc = vendorSvcs.get(0);

        // 厂家包
        List<String> strongPkgs = new ArrayList<>();
        List<String> weakPkgs = new ArrayList<>();
        for (String pkg : r.packages) {
            if (pkg.equals(app.selfPackage) || pkg.startsWith("com.android.bluetooth")) continue;
            if (STRONG_VENDOR_PKG.matcher(pkg).matches()
                    || (app.nforetekServices != null && app.nforetekServices.containsKey(pkg))) strongPkgs.add(pkg);
            else if (WEAK_BT_PKG.matcher(pkg).matches()) weakPkgs.add(pkg);
        }

        boolean nativeHal = !r.hal.isEmpty();
        boolean vendorPkgDisabled = false;
        for (String p : strongPkgs) if (r.disabledPackages.contains(p)) vendorPkgDisabled = true;

        // 原生蓝牙有没有自己的硬件：专用节点存在且没被厂家进程占用，或 HAL 在跑且 SoC 集成了无线芯片
        Set<String> heldByVendor = new HashSet<>();
        for (ProbeResult.BtProc p : holders) heldByVendor.addAll(p.devs);
        List<String> nativeNodes = new ArrayList<>();
        for (ProbeResult.DevNode d : r.devs.values()) {
            if (d.type == 'c' && NATIVE_RADIO_NODE.matcher(d.name).matches() && !heldByVendor.contains(d.name)) {
                nativeNodes.add(d.name);
            }
        }
        boolean halRunning = false;
        for (String s : halSvcs) {
            if ("running".equals(r.services.get(s)) && !s.toLowerCase().contains("audio")) halRunning = true;
        }
        String wcn = r.prop("ro.vendor.wcn.hardware.product");
        boolean nativeIndependent = (app.adapterPresent || nativeHal)
                && (!nativeNodes.isEmpty() || (halRunning && !wcn.isEmpty()));

        a.findings.add("Android " + r.prop("ro.build.version.release") + "，型号 " + r.prop("ro.product.model")
                + "，平台 " + r.prop("ro.board.platform") + r.prop("ro.hardware").replaceAll("^(.+)$", " / $1"));
        a.findings.add("原生蓝牙适配器：" + (app.adapterPresent ? "存在" : "不存在") + "；蓝牙 HAL：" + (nativeHal ? r.hal.size() + " 个" : "未找到"));
        if (mtk) a.findings.add("发现 MTK 蓝牙特征：" + (r.services.containsKey("mtkbt") ? "mtkbt 服务(" + r.services.get("mtkbt") + ") " : "")
                + (stpMajor != null ? "stpbt 主设备号 " + stpMajor + " " : "") + (stpbt != null ? "/dev/stpbt 存在" : "/dev/stpbt 不存在"));
        if (!vendorSvcs.isEmpty()) {
            StringBuilder sb = new StringBuilder("蓝牙相关 init 服务：");
            for (String s : vendorSvcs) sb.append(s).append('(').append(r.services.get(s)).append(") ");
            a.findings.add(sb.toString().trim());
        }
        if (!halSvcs.isEmpty()) {
            StringBuilder sb = new StringBuilder("原生蓝牙 HAL 服务：");
            for (String s : halSvcs) sb.append(s).append('(').append(r.services.get(s)).append(") ");
            a.findings.add(sb.toString().trim());
        }
        if (!nativeNodes.isEmpty()) a.findings.add("原生蓝牙专用节点（没被厂家占用）：" + nativeNodes);
        if (!wcn.isEmpty()) a.findings.add("SoC 集成的无线芯片：" + wcn);
        if (!strongPkgs.isEmpty()) a.findings.add("厂家蓝牙应用：" + strongPkgs);
        if (!weakPkgs.isEmpty()) a.findings.add("其他可能相关的应用（未自动使用）：" + weakPkgs);
        if (holders.isEmpty()) a.findings.add("没有发现非原生进程占用蓝牙硬件节点");

        // ---------- 2. 分类
        if (mtk) {
            if (holdsStp || (vendorSvc != null && !holdsTty && !holders.isEmpty())) {
                a.kind = Kind.MTK_SHARED;
            } else if (holdsTty) {
                a.kind = Kind.UART_MODULE_SOC_FREE;
            } else if (vendorSvc != null && vendorPkgDisabled) {
                // 厂家应用被禁用、厂家服务停着：多半是已经切到原生模式
                a.kind = Kind.MTK_SHARED;
                a.findings.add("厂家蓝牙应用已被禁用，可能当前已是原生模式，按共用芯片处理");
            } else if (vendorSvc != null && "running".equals(r.services.get(vendorSvc))) {
                a.kind = Kind.MTK_SHARED;
                a.findings.add("没有读到进程的设备占用信息，根据运行中的厂家服务 " + vendorSvc + " 推断为共用芯片");
            } else {
                a.kind = Kind.NATIVE_FREE;
            }
        } else if (!app.adapterPresent && !nativeHal && r.libbt.isEmpty()) {
            a.kind = Kind.NO_NATIVE;
        } else if (holdsTty && nativeIndependent) {
            a.kind = Kind.DUAL_RADIO;
        } else if (holdsTty) {
            a.kind = Kind.UART_MODULE;
        } else if (holders.isEmpty() && (vendorSvc == null || !"running".equals(r.services.get(vendorSvc)))) {
            a.kind = Kind.NATIVE_FREE;
        } else {
            a.kind = Kind.UNKNOWN;
        }

        // 原生蓝牙程序：系统蓝牙管理服务要绑定它才能开蓝牙。找不到可用的服务、且标准蓝牙程序缺失或被禁用时，
        // 上面的结论都不成立（开原生蓝牙不会生效）。标准程序在但查不到服务的，只记录，不改结论，避免误伤厂家改过的正常系统。
        if (app.nativeBtChecked) {
            if (!app.nativeBtEnabled.isEmpty()) {
                a.findings.add("原生蓝牙程序：" + app.nativeBtEnabled);
            } else {
                String std = "enabled".equals(app.stdBtApp) ? "已安装、启用"
                        : "disabled".equals(app.stdBtApp) ? "被禁用" : "未安装";
                a.findings.add("没找到能用的原生蓝牙服务（android.bluetooth.IBluetooth）；标准蓝牙程序 com.android.bluetooth："
                        + std + (app.nativeBtDisabled.isEmpty() ? "" : "；被禁用的：" + app.nativeBtDisabled));
                if (!"enabled".equals(app.stdBtApp)) a.kind = Kind.NO_NATIVE_STACK;
            }
        }
        if (app.packagesFromApp) a.findings.add("root 下 pm 没有输出软件包列表，已改由 App 读取");

        a.nativeCheck = NativeCheck.evaluate(r, app, nativeNodes, mtk, a.kind == Kind.MTK_SHARED);

        // ---------- 3. 建议与草稿
        switch (a.kind) {
            case MTK_SHARED:
                a.draftJson = buildMtkDraft(r, app, vendorSvc, holders, heldStpNodes, stpMajor, strongPkgs, a);
                a.advice.add("已生成草稿配置（未验证）。导入后按“适配新车型”文档第三节逐步测试；切换失败会自动回滚");
                a.advice.add("先核对草稿里的 vendor.packages：会被 pm disable 的包必须确实是厂家蓝牙应用");
                break;
            case UART_MODULE_SOC_FREE:
                a.advice.add("可以导入“仅原生开关”草稿，只用原生蓝牙开关试试，不做切换");
                a.advice.add("如果原生蓝牙能打开但搜不到设备，说明 SoC 蓝牙没接天线，只能用 USB 蓝牙");
                a.advice.add("导出诊断包发给开发者确认");
                a.draftJson = buildNativeOnlyDraft(r, app, a, "厂家蓝牙走独立串口模块，SoC 蓝牙可能空闲。只建议使用原生蓝牙开关，不要切换。");
                break;
            case NO_NATIVE_STACK: {
                String disabledPkg = "disabled".equals(app.stdBtApp) ? "com.android.bluetooth"
                        : app.nativeBtDisabled.isEmpty() ? null : pkgOf(app.nativeBtDisabled.get(0));
                if (disabledPkg != null) {
                    a.advice.add("原生蓝牙程序被禁用了。可以用 root 执行：pm enable " + disabledPkg + " ，然后重启车机，再探测一次");
                    a.advice.add("启用后它可能和原车蓝牙抢同一块硬件，重新探测会告诉你需不需要切换");
                } else {
                    a.advice.add("这台车机的系统里没有原生蓝牙程序，原生蓝牙在这台上用不了；插 USB 蓝牙也不会生效");
                    a.advice.add("原车蓝牙不受影响，照常使用");
                }
                a.advice.add("需要进一步确认的话，导出诊断包发给开发者");
                break;
            }
            case DUAL_RADIO:
                a.advice.add("点“直接打开原生蓝牙”试一下，不会停厂家蓝牙，也不改任何系统文件");
                a.advice.add("打开后手机会搜到两个蓝牙：一个是厂家模块，一个是原生蓝牙（名字见 dumpsys 里的 name）");
                a.advice.add("如果能打开但搜不到设备，可能原生芯片的蓝牙没接天线，导出诊断包发给开发者");
                a.advice.add("能用的话点“导入草稿”，以后在主界面用原生蓝牙开关");
                a.draftJson = buildNativeOnlyDraft(r, app, a, "厂家蓝牙走串口外挂模块，原生蓝牙有独立芯片。不需要切换，只用原生蓝牙开关。");
                break;
            case UART_MODULE:
                a.advice.add("导出诊断包，看占用的串口和 init.rc 里的服务定义来判断是独立模块还是蓝牙芯片");
                a.advice.add("如果是独立模块（常见 GOC 等 AT 指令模块），原生蓝牙无法使用，需要 USB 蓝牙适配器");
                break;
            case NO_NATIVE:
                a.advice.add("系统固件没有原生蓝牙，软件层面无法接管");
                break;
            case NATIVE_FREE:
                a.advice.add("可以导入“仅原生开关”草稿，直接试着打开原生蓝牙");
                a.draftJson = buildNativeOnlyDraft(r, app, a, "探测时未发现厂家蓝牙占用硬件。只使用原生蓝牙开关。");
                break;
            default:
                a.advice.add("导出诊断包发给开发者分析");
        }
        return a;
    }

    // ------------------------------------------------------------------ 草稿

    private static String buildMtkDraft(ProbeResult r, AppSide app, String vendorSvc, List<ProbeResult.BtProc> holders,
                                        Set<String> heldStpNodes, Integer stpMajor, List<String> pkgs, Analysis a) {
        // 厂家节点：优先厂家进程实际打开的 stpbt 类节点，其次同主设备号的其他节点
        String vendorNode = null;
        for (String n : heldStpNodes) if (!n.equals("/dev/stpbt")) { vendorNode = n; break; }
        if (vendorNode == null && stpMajor != null) {
            for (ProbeResult.DevNode d : r.devs.values()) {
                if (d.type == 'c' && d.major == stpMajor && !d.name.equals("/dev/stpbt")) { vendorNode = d.name; break; }
            }
        }
        int minor = 0;
        if (stpMajor != null) {
            ProbeResult.DevNode ref = vendorNode != null ? r.devs.get(vendorNode) : r.devs.get("/dev/stpbt");
            if (ref != null && ref.minor >= 0) minor = ref.minor;
        }

        String vendorProc = null;
        if (vendorSvc != null && r.processRunning(vendorSvc)) vendorProc = vendorSvc;
        if (vendorProc == null) {
            for (ProbeResult.BtProc p : holders) {
                String b = basename(p.cmd);
                if (SAFE_NAME.matcher(b).matches()) { vendorProc = b; break; }
            }
        }
        if (vendorProc == null) vendorProc = vendorSvc;

        // 只有确切是 GKUI 那套组件，才启用 nForeTek AIDL；令牌错了会导致切换中止
        String driverPkg = null, driverCls = null;
        if (app.nforetekServices != null) {
            String cls = app.nforetekServices.get("com.nforetek.bt");
            if ("com.nforetek.bt.service.NfServiceBluetooth".equals(cls)) { driverPkg = "com.nforetek.bt"; driverCls = cls; }
        }

        String model = r.prop("ro.product.model");
        String release = r.prop("ro.build.version.release");
        J j = new J();
        j.o();
        j.k("id").s(draftId(model, app.timestamp));
        j.k("name").s("自动探测：" + (model.isEmpty() ? "未知型号" : model) + (release.isEmpty() ? "" : "（Android " + release + "）"));
        j.k("category").s("通用（自动探测）");
        j.k("platform").s("MTK combo（stpbt）" + (r.prop("ro.board.platform").isEmpty() ? "" : " / " + r.prop("ro.board.platform")));
        j.k("androidVersion").s(release);
        j.k("verified").b(false);
        j.k("rollbackOnFail").b(true);
        j.k("notes").s("由探测自动生成，未经验证。" + (driverPkg == null ? "未识别到可用的厂家开关接口，切换时会直接停厂家服务。" : ""));

        j.k("match").a();
        if (!model.isEmpty()) { j.o(); j.k("type").s("prop"); j.k("name").s("ro.product.model"); j.k("equals").s(model); j.c(); }
        if (!release.isEmpty()) { j.o(); j.k("type").s("prop"); j.k("name").s("ro.build.version.release"); j.k("equals").s(release); j.c(); }
        if (vendorNode != null) { j.o(); j.k("type").s("file"); j.k("value").s(vendorNode); j.c(); }
        j.ca();

        j.k("vendor").o();
        j.k("label").s("原车蓝牙");
        j.k("packages").a();
        for (String p : pkgs) if (SAFE_NAME.matcher(p).matches()) j.s(p);
        j.ca();
        if (vendorSvc != null) j.k("service").s(vendorSvc);
        if (vendorProc != null) j.k("process").s(vendorProc);
        if (vendorNode != null) j.k("node").s(vendorNode);
        // MTK 共用芯片：原生用过芯片后不能现场重启厂家服务（会恢复失败，有的车内核崩溃），切回/回滚改为恢复配置 + 重启
        j.k("restoreNeedsReboot").b(true);
        j.k("driver").o();
        if (driverPkg != null) {
            j.k("type").s("nforetek_aidl");
            j.k("package").s(driverPkg);
            j.k("class").s(driverCls);
            j.k("token").s("com.nforetek.bt.aidl.INfCommandBluetooth");
            j.k("txSetEnable").n(5);
            j.k("txIsEnabled").n(16);
            j.k("txGetState").n(17);
        } else {
            j.k("type").s("none");
        }
        j.c();
        j.c();

        j.k("native").o();
        if (r.services.containsKey("mtkbt")) { j.k("service").s("mtkbt"); j.k("process").s("mtkbt"); }
        j.k("node").s("/dev/stpbt");
        j.k("linkToVendorNode").b(vendorNode != null);
        j.k("major").n(stpMajor == null ? -1 : stpMajor);
        j.k("minor").n(minor);
        j.k("owner").s("bluetooth");
        j.k("group").s("radio");
        j.k("mode").s("660");
        j.k("removeNodeOnRestore").b(true);
        j.c();

        j.k("timing").o();
        j.k("serviceWaitSec").n(10);
        j.k("scriptTimeoutSec").n(60);
        j.k("nativePollCount").n(40);
        j.k("vendorOffSettleSec").n(6);
        j.c();
        j.c();

        if (vendorSvc == null) a.advice.add("没找到厂家 init 服务，草稿里 vendor.service 为空，切换可能无效，需要人工补充");
        if (vendorNode == null) a.advice.add("没找到厂家设备节点，草稿将直接用 mknod 创建 /dev/stpbt");
        if (pkgs.isEmpty()) a.advice.add("没找到厂家蓝牙应用包，切换时不会禁用任何应用；如果厂家应用会自动拉起服务，需要手动补充 vendor.packages");
        return j.toString();
    }

    /** 不切换、只用原生开关的草稿：不配置任何厂家服务，切换脚本相当于空操作 */
    private static String buildNativeOnlyDraft(ProbeResult r, AppSide app, Analysis a, String note) {
        String model = r.prop("ro.product.model");
        String release = r.prop("ro.build.version.release");
        J j = new J();
        j.o();
        j.k("id").s(draftId(model, app.timestamp) + "_native");
        j.k("name").s("仅原生开关：" + (model.isEmpty() ? "未知型号" : model));
        j.k("category").s("通用（自动探测）");
        j.k("androidVersion").s(release);
        j.k("verified").b(false);
        j.k("nativeOnly").b(true);
        j.k("notes").s("由探测自动生成。" + note);
        j.k("match").a().ca();
        j.k("vendor").o().k("label").s("原车蓝牙").k("packages").a().ca().k("driver").o().k("type").s("none").c().c();
        // nativeOnly：界面禁用切换，只用原生开关；检测直接报告原生
        // 系统接口 enable() 被厂家固件拦住时，用 root 命令兜底（svc 适用于 Android 6+，cmd 适用于较新系统）
        j.k("native").o()
                .k("enableFallbackCmd").s("svc bluetooth enable 2>/dev/null || cmd bluetooth_manager enable")
                .k("disableFallbackCmd").s("svc bluetooth disable 2>/dev/null || cmd bluetooth_manager disable")
                .c();
        j.k("scripts").o();
        j.k("detect").s("echo MODE=native");
        j.c();
        j.c();
        return j.toString();
    }

    // ------------------------------------------------------------------ 工具

    static String draftId(String model, String ts) {
        String m = model.toLowerCase().replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
        if (m.isEmpty()) m = "unknown";
        if (m.length() > 30) m = m.substring(0, 30);
        return "auto_" + m + "_" + ts;
    }

    static String basename(String cmd) {
        if (cmd == null) return "";
        String c = cmd.trim();
        int sp = c.indexOf(' ');
        if (sp > 0) c = c.substring(0, sp);
        int sl = c.lastIndexOf('/');
        return sl >= 0 ? c.substring(sl + 1) : c;
    }

    /** "包名/类名" 或 "包名（说明）" → 包名 */
    static String pkgOf(String entry) {
        String s = entry;
        int i = s.indexOf('/');
        if (i > 0) s = s.substring(0, i);
        i = s.indexOf('（');
        if (i > 0) s = s.substring(0, i);
        return s.trim();
    }

    /** 原生蓝牙 HAL 进程，如 android.hardware.bluetooth@1.0-service.unisoc */
    static boolean isNativeHalProc(String base) {
        return base.startsWith("android.hardware.bluetooth") || base.contains("bluetooth@");
    }

    static boolean isStpNode(String dev, Integer stpMajor, ProbeResult r) {
        if (dev.toLowerCase().contains("stpbt")) return true;
        ProbeResult.DevNode d = r.devs.get(dev);
        return stpMajor != null && d != null && d.type == 'c' && d.major == stpMajor;
    }

    static boolean isTty(String dev) {
        return dev.startsWith("/dev/tty") && !dev.equals("/dev/tty");
    }

    static boolean isBtHw(String dev) {
        String d = dev.toLowerCase();
        return d.contains("hci") || d.contains("goc") || d.contains("rfcomm") || d.matches("/dev/.*bt.*");
    }

    /** 极简 JSON 写入器（只给草稿用） */
    static final class J {
        private final StringBuilder sb = new StringBuilder();
        private final ArrayList<Boolean> first = new ArrayList<>();
        private boolean afterKey;

        private void sep() {
            if (afterKey) { afterKey = false; return; }
            int top = first.size() - 1;
            if (top < 0) return;
            if (!first.get(top)) sb.append(',');
            first.set(top, false);
        }

        J o() { sep(); sb.append('{'); first.add(true); return this; }
        J c() { sb.append('}'); first.remove(first.size() - 1); return this; }
        J a() { sep(); sb.append('['); first.add(true); return this; }
        J ca() { sb.append(']'); first.remove(first.size() - 1); return this; }
        J k(String key) { sep(); str(key); sb.append(':'); afterKey = true; return this; }
        J s(String v) { sep(); str(v); return this; }
        J n(int v) { sep(); sb.append(v); return this; }
        J b(boolean v) { sep(); sb.append(v); return this; }

        private void str(String v) {
            sb.append('"');
            for (char ch : v.toCharArray()) {
                switch (ch) {
                    case '"': sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch)); else sb.append(ch);
                }
            }
            sb.append('"');
        }

        @Override public String toString() { return sb.toString(); }
    }
}
