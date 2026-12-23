package com.carbt.takeover.core;

import android.content.Context;

import com.carbt.takeover.profile.VehicleProfile;
import com.carbt.takeover.vendor.VendorBtDriver;
import com.carbt.takeover.vendor.VendorDriverFactory;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 切换状态机。所有方法阻塞，只能在后台线程调用；同一时间只允许一个操作。
 *
 * 切到原生：检测 → (厂家模式) 厂家接口关蓝牙并确认 → 切换脚本 → 复核模式 → 开原生蓝牙
 * 切回厂家：(有连接则拒绝) → 关原生蓝牙并确认 → 恢复脚本 → 复核模式 → 厂家接口开蓝牙并确认
 * 每一步确认失败重试 3 次（间隔 1/2/3 秒），仍失败就中止，不继续后续步骤。
 */
public class ModeController {

    public interface Progress { void onStage(String stage); }

    public static class Result {
        public final boolean ok;
        public final String stage;
        public final String message;
        /** 需要重启车机才能恢复原车蓝牙（切回/回滚时没有现场启动厂家服务） */
        public final boolean needReboot;

        Result(boolean ok, String stage, String message) { this(ok, stage, message, false); }

        Result(boolean ok, String stage, String message, boolean needReboot) {
            this.ok = ok;
            this.stage = stage;
            this.message = message;
            this.needReboot = needReboot;
        }

        static Result ok(String msg) { return new Result(true, "done", msg); }
        static Result fail(String stage, String msg) { return new Result(false, stage, msg); }

        @Override public String toString() { return (ok ? "成功" : "失败[" + stage + "]") + "：" + message; }
    }

    public static class Status {
        public Mode mode = Mode.UNKNOWN;
        public BtState state;
        public Boolean vendorEnabled;   // null = 不可用
        public String vendorError;
        public Integer vendorCode;
        public Boolean nativeEnabled;   // null = 无适配器
        public String rootError;

        public String text(VehicleProfile p) {
            StringBuilder sb = new StringBuilder();
            sb.append("当前模式：").append(mode.label).append('\n');
            sb.append(p.vendor.label).append("（厂家接口）：")
                    .append(vendorEnabled == null ? "不可用" + (vendorError == null ? "" : "（" + vendorError + "）") : (vendorEnabled ? "开" : "关"));
            if (vendorCode != null) sb.append("  状态码=").append(vendorCode);
            sb.append('\n');
            sb.append("原生蓝牙（BluetoothAdapter）：").append(nativeEnabled == null ? "无适配器" : (nativeEnabled ? "开" : "关")).append('\n');
            if (rootError != null) sb.append("root：").append(rootError).append('\n');
            if (state != null) sb.append("—— 底层 ——\n").append(state.summary());
            return sb.toString();
        }
    }

    private static final AtomicBoolean BUSY = new AtomicBoolean(false);

    private final VehicleProfile p;
    private final OpLog log;
    private final VendorBtDriver vendor;
    private final Context ctx;
    private Progress progress;
    private boolean scriptRan;
    private boolean scriptStuck;   // 脚本超时且没能确认结束

    public ModeController(Context c, VehicleProfile p) {
        this.p = p;
        this.ctx = c.getApplicationContext();
        this.log = OpLog.get(c);
        this.vendor = VendorDriverFactory.create(c, p);
        RootShell.init(c);
    }

    public ModeController setProgress(Progress pr) { this.progress = pr; return this; }

    public static boolean isBusy() { return BUSY.get(); }

    // ================================================================ 查询

    public BtState detect() throws RootException {
        RootShell.Result r = RootShell.runScript(ScriptBuilder.detect(p), 30);
        if (r.error != null) throw new RootException(r.error);
        if (r.timedOut) throw new RootException("检测脚本超时");
        return BtState.parse(r.out);
    }

    public Status readStatus() {
        Status s = new Status();
        try {
            s.state = detect();
            s.mode = ModeDetector.decide(s.state, p);
        } catch (RootException e) {
            s.rootError = e.getMessage();
        }
        if (vendor.supported() && nativeUsedThisBoot()) {
            // 绑定厂家服务会把厂家蓝牙程序拉起来。原生用过芯片后，连“只读状态”也不能碰它
            s.vendorError = VENDOR_LOCKED;
        } else if (vendor.supported()) {
            try {
                s.vendorEnabled = vendor.isEnabled();
                s.vendorCode = vendor.getState();
            } catch (VendorBtDriver.DriverException e) {
                s.vendorError = e.getMessage();
            }
        } else {
            s.vendorError = "未配置";
        }
        s.nativeEnabled = NativeBt.isEnabled();
        return s;
    }

    private static final String VENDOR_LOCKED = "本次开机原生蓝牙用过蓝牙芯片，重启车机后才能使用";

    /** 本次开机原生用过芯片：App 不再调用厂家接口（绑定、开关都会拉起厂家蓝牙程序，可能导致车机重启） */
    private boolean nativeUsedThisBoot() { return Prefs.nativeUsed(ctx, bootId()); }

    /**
     * 执行切换 / 恢复脚本。超时时 destroy() 只能结束 su 客户端，root 下的脚本还会继续跑，
     * 之后再执行回滚就成了两个脚本同时操作芯片。所以让脚本先报出自己的 pid，超时后用 root 杀掉并确认。
     */
    private RootShell.Result runSwitchScript(String script) {
        scriptStuck = false;
        RootShell.Result r = RootShell.runScript("echo SCRIPT_PID=$$\n" + script,
                Math.max(MIN_SWITCH_TIMEOUT_SEC, p.timing.scriptTimeoutSec));
        if (r.out.contains("STEP=restart_native_service") || r.out.contains("NATIVE_USED_THIS_BOOT=1")) {
            Prefs.markNativeUsed(ctx, bootId());
        }
        if (r.timedOut) scriptStuck = !killScript(r.out);
        return r;
    }

    /** 脚本里各步等待加起来最多约 80 秒，超时必须比它长，否则会在切换中途把脚本掐断 */
    private static final int MIN_SWITCH_TIMEOUT_SEC = 120;

    /** 返回 true = 确认脚本已经不在运行 */
    private boolean killScript(String out) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("SCRIPT_PID=(\\d+)").matcher(out);
        if (!m.find()) {
            log.e("脚本超时，且没有拿到脚本 pid，无法确认它是否还在运行");
            return false;
        }
        String pid = m.group(1);
        RootShell.Result k = RootShell.runScript(killScriptCmd(pid), 15);
        boolean gone = k.out.contains("SCRIPT_GONE");
        log.w("脚本超时，结束残留脚本 pid=" + pid + "：" + (gone ? "已结束" : "未能确认结束"));
        return gone;
    }

    /** 只剩僵尸（State: Z，父进程还没回收）也算已结束 */
    static String killScriptCmd(String pid) {
        return "kill -9 " + pid + " 2>/dev/null; sleep 1\n"
                + "if [ -d /proc/" + pid + " ] && ! grep 'State:.*Z' /proc/" + pid + "/status >/dev/null 2>&1; "
                + "then echo SCRIPT_ALIVE; else echo SCRIPT_GONE; fi";
    }

    /** 停原生服务前先让原生蓝牙彻底关闭。返回 false = 还在开关过程中，这时不能动 mtkbt */
    private boolean ensureNativeOff() {
        if (NativeBt.isFullyOff()) return true;
        stage("等待原生蓝牙完全关闭");
        if (!NativeBt.setEnabledAndWait(false, p, log)) return false;
        sleep(1000);   // 给芯片下电留点余量
        return NativeBt.isFullyOff();
    }

    // ================================================================ 操作入口

    public Result switchToNative(boolean enableAfter) {
        return guarded("切换到原生蓝牙", () -> {
            if (p.nativeOnly) return fail("native_only", "该车型配置为“仅原生开关”，不支持切换");
            beginInflight();
            try {
                scriptRan = false;
                Result r;
                try {
                    r = doSwitchToNative(enableAfter);
                } catch (Exception e) {
                    // 脚本执行后出异常也要能回滚
                    r = fail(e instanceof RootException ? "root" : "exception", String.valueOf(e.getMessage()));
                }
                if (!r.ok && scriptRan && p.rollbackOnFail) r = rollback(r);
                if (r.ok) Prefs.clearProfileCrashed(ctx, p.id);   // 成功过一次，取消“卡死过”的提醒
                return r;
            } finally {
                endInflight();
            }
        });
    }

    public Result switchToVendor(boolean force, boolean enableAfter) {
        return guarded("切回" + p.vendor.label, () -> {
            if (p.nativeOnly) return fail("native_only", "该车型配置为“仅原生开关”，不支持切换");
            beginInflight();
            try {
                return doSwitchToVendor(force, enableAfter);
            } finally {
                endInflight();
            }
        });
    }

    // ================================================================ 卡死记录
    // 车机卡死后 App 没机会再判断，所以切换前先同步写一笔“切换进行中”，正常结束再擦掉。
    // 下次启动发现记录还在、且已经换了一次开机（boot_id 不同），说明上次切换中途车机重启了（卡死 / 内核崩溃）。

    private void beginInflight() {
        Prefs.setInflight(ctx, p.id + "|" + bootId() + "|" + android.os.SystemClock.elapsedRealtime());
    }

    private void endInflight() {
        Prefs.setInflight(ctx, null);
    }

    /** /proc/sys/kernel/random/boot_id：每次开机不同，普通 App 可读 */
    static String bootId() {
        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader("/proc/sys/kernel/random/boot_id"))) {
            String s = br.readLine();
            return s == null ? "" : s.trim();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 上次切换是否因车机重启而中断。是：记下该车型“切换时卡死过”、关闭开机自启，返回车型 id；否则返回 null。
     * App 启动和开机自启时调用。
     */
    public static String checkInterruptedSwitch(Context c) {
        String v = Prefs.inflight(c);
        if (v == null) return null;
        Prefs.setInflight(c, null);
        String[] parts = v.split("\\|", -1);
        if (parts.length < 3) return null;
        String id = parts[0], bootThen = parts[1];
        long elapsedThen;
        try { elapsedThen = Long.parseLong(parts[2]); } catch (NumberFormatException e) { elapsedThen = 0; }
        String bootNow = bootId();
        boolean rebooted = (!bootThen.isEmpty() && !bootNow.isEmpty())
                ? !bootThen.equals(bootNow)
                : android.os.SystemClock.elapsedRealtime() < elapsedThen;
        if (!rebooted) return null;   // 同一次开机里 App 被杀，不算卡死
        Prefs.markProfileCrashed(c, id);
        Prefs.setBootEnabled(c, false);
        OpLog.get(c).w("检测到上次切换没有完成车机就重启了（车型 " + id + "，可能卡死了）。已关闭开机自启；以后切换这款车前会先提醒");
        return id;
    }

    public Result setVendorBt(boolean on) {
        return guarded((on ? "打开" : "关闭") + p.vendor.label, () -> doSetVendor(on));
    }

    public Result setNativeBt(boolean on) {
        return guarded((on ? "打开" : "关闭") + "原生蓝牙", () -> {
            stage("原生蓝牙" + (on ? "开启" : "关闭") + "中");
            return NativeBt.setEnabledAndWait(on, p, log)
                    ? Result.ok("原生蓝牙已" + (on ? "开启" : "关闭"))
                    : Result.fail("native_bt", "原生蓝牙操作未生效，详见日志");
        });
    }

    // ================================================================ 流程

    private Result doSwitchToNative(boolean enableAfter) throws Exception {
        Result root = checkRoot();
        if (root != null) return root;

        stage("检测当前模式");
        BtState st = detect();
        Mode mode = ModeDetector.decide(st, p);
        log.i("切换前状态（" + mode.label + "）\n" + st.summary());

        if (mode != Mode.NATIVE) {
            if (vendor.supported() && nativeUsedThisBoot()) {
                log.w("跳过厂家接口：" + VENDOR_LOCKED);
            } else if (vendor.supported()) {
                stage("通过厂家接口关闭" + p.vendor.label);
                try {
                    boolean accepted = st.vendorPkgDisabled ? vendor.setEnabled(false) : vendorOffWithRetry();
                    log.i(vendor.name() + " setEnabled(false) 接受=" + accepted);
                    boolean off = confirm("厂家蓝牙已关闭", () -> !vendor.isEnabled());
                    if (!off && mode == Mode.VENDOR) {
                        return fail("vendor_off", p.vendor.label + "关闭未确认，已中止（避免直接停服务导致硬件状态异常）");
                    }
                    // 厂家接口“已关闭”只是开关状态变了，厂家栈还在异步断开已连的手机、关闭通话语音通道。
                    // FE-6 上断开一部已连手机要 4 秒多，没收尾就停服务、再让原生接手，芯片会处于异常状态。
                    int settle = p.timing.vendorOffSettleSec;
                    if (off && settle > 0) {
                        stage("等待" + p.vendor.label + "断开设备、释放芯片（" + settle + " 秒）");
                        Thread.sleep(settle * 1000L);
                    }
                } catch (VendorBtDriver.DriverException e) {
                    // 厂家接口不可用（例如厂家蓝牙组件已损坏、绑定就崩溃）时，没法先“正常关闭”厂家蓝牙。
                    // 不再中止：直接做服务级切换。切换脚本会先确认厂家进程全部退出、芯片节点无人占用才启动原生，
                    // 不满足就中止并回滚，不会出现两边同时驱动芯片。
                    log.w("厂家接口不可用，跳过“接口关闭”，直接做服务级切换（" + mode.label + "）：" + e.getMessage());
                }
            } else {
                log.w("该车型未配置厂家开关，直接进行服务级切换");
            }

            // 切换脚本会重启 mtkbt：原生蓝牙必须先处于彻底关闭状态
            if (!ensureNativeOff()) {
                if (nativeUsedThisBoot()) {
                    return fail("native_busy", "原生蓝牙一直没有完全关闭，继续切换可能让车机重启，已中止。请重启车机后再试");
                }
                log.w("原生蓝牙没有回到关闭状态，但本次开机还没有接管过芯片，继续切换");
            }

            stage("执行切换脚本");
            scriptRan = true;
            RootShell.Result r = runSwitchScript(ScriptBuilder.switchNative(p));
            log.i("切换脚本输出：\n" + r.describe());
            if (!r.out.contains(ScriptBuilder.MARK_NATIVE)) {
                return fail("script", "切换脚本未完成：" + firstError(r));
            }

            stage("复核模式");
            final Mode[] last = {Mode.UNKNOWN};
            boolean isNative = confirm("模式 = 原生", () -> {
                last[0] = ModeDetector.decide(detect(), p);
                return last[0] == Mode.NATIVE;
            });
            if (!isNative) return fail("verify", "脚本执行后模式仍为 " + last[0].label);
        } else {
            log.i("已经是原生模式，跳过切换");
        }

        if (!enableAfter) return Result.ok("已切换到原生蓝牙");

        sleep(1000);
        stage("打开原生蓝牙");
        if (!NativeBt.setEnabledAndWait(true, p, log)) {
            return fail("native_on", "已切到原生，但原生蓝牙打不开");
        }
        return Result.ok("已切换到原生蓝牙并开启");
    }

    /**
     * 切到原生失败后自动回到厂家蓝牙。只要切换脚本执行过（哪怕中途失败），系统就可能处在半切换状态，
     * 回滚能让用户不重启车机就恢复原车蓝牙。回滚本身失败时只记录，不再重试。
     */
    private Result rollback(Result original) {
        log.w("切换失败，开始自动回滚到" + p.vendor.label);
        stage("切换失败，自动回滚中");
        try {
            if (scriptStuck) {
                return new Result(false, original.stage, original.message + "；切换脚本卡住且无法结束，为避免车机卡死没有自动回滚。"
                        + "请重启车机，再点“切回" + p.vendor.label + "”", true);
            }
            // 打开超时不等于没在打开：可能还停在“正在打开”，这时强杀 mtkbt 会让芯片初始化中断
            boolean nativeOff = ensureNativeOff();
            if (!nativeOff && p.scripts.restoreVendor != null) {
                return new Result(false, original.stage, original.message + "；原生蓝牙没有完全关闭，为避免车机卡死没有自动回滚。"
                        + "请重启车机，再点“切回" + p.vendor.label + "”", true);
            }
            if (!nativeOff) log.w("原生蓝牙没有完全关闭，回滚时不停原生服务、不启动厂家服务，等重启恢复");
            RootShell.Result r = runSwitchScript(ScriptBuilder.restoreVendor(p, nativeOff));
            log.i("回滚脚本输出：\n" + r.describe());
            if (!r.out.contains(ScriptBuilder.MARK_VENDOR)) {
                return fail(original.stage, original.message + "；自动回滚也失败（" + firstError(r) + "），请重启车机恢复");
            }
            if (p.vendor.restoreNeedsReboot || r.out.contains("REBOOT_REQUIRED=1")) {
                return new Result(false, original.stage, original.message + "；已撤销切换（为避免车机卡死，没有现场重启"
                        + p.vendor.label + "），请重启车机恢复" + p.vendor.label, true);
            }
            Mode m = ModeDetector.decide(detect(), p);
            if (m != Mode.VENDOR) {
                return fail(original.stage, original.message + "；已执行回滚，但模式为 " + m.label + "，建议重启车机");
            }
            if (vendor.supported()) {
                boolean on = confirm(p.vendor.label + "已开启", () -> {
                    if (vendor.isEnabled()) return true;
                    vendor.setEnabled(true);
                    return vendor.isEnabled();
                });
                if (!on) log.w("回滚后" + p.vendor.label + "未能自动打开，可手动打开");
            }
            return fail(original.stage, original.message + "；已自动回滚到" + p.vendor.label);
        } catch (Exception e) {
            return fail(original.stage, original.message + "；回滚出错：" + e.getMessage() + "，请重启车机恢复");
        }
    }

    private Result doSwitchToVendor(boolean force, boolean enableAfter) throws Exception {
        Result root = checkRoot();
        if (root != null) return root;

        if (!force && NativeBt.hasConnectedDevice()) {
            return fail("connected", "原生蓝牙有设备连接中，未切换。断开后再试，或手动强制切换");
        }

        boolean nativeOff = ensureNativeOff();
        if (!nativeOff && p.scripts.restoreVendor != null) {
            return fail("native_off", "原生蓝牙关闭未完成，已中止");   // 自定义脚本会做什么不可知，不冒险执行
        }
        if (!nativeOff) log.w("原生蓝牙没有完全关闭，只恢复配置，不停原生服务、不启动厂家服务，等重启恢复");

        stage("执行恢复脚本");
        RootShell.Result r = runSwitchScript(ScriptBuilder.restoreVendor(p, nativeOff));
        log.i("恢复脚本输出：\n" + r.describe());
        // 恢复脚本刚 pm enable 了厂家包，允许厂家接口重新尝试绑定
        com.carbt.takeover.vendor.NforetekAidlDriver.resetBreaker();
        if (!r.out.contains(ScriptBuilder.MARK_VENDOR)) {
            return fail("script", "恢复脚本未完成：" + firstError(r));
        }
        if (p.vendor.restoreNeedsReboot || r.out.contains("REBOOT_REQUIRED=1")) {
            return new Result(true, "done", "已恢复" + p.vendor.label + "的配置。原生蓝牙用过蓝牙芯片，需要重启车机，"
                    + p.vendor.label + "才能正常恢复", true);
        }

        stage("复核模式");
        final Mode[] last = {Mode.UNKNOWN};
        boolean isVendor = confirm("模式 = 厂家", () -> {
            last[0] = ModeDetector.decide(detect(), p);
            return last[0] == Mode.VENDOR;
        });
        if (!isVendor) return fail("verify", "脚本执行后模式仍为 " + last[0].label);

        if (!enableAfter || !vendor.supported()) return Result.ok("已切回" + p.vendor.label);

        stage("通过厂家接口打开" + p.vendor.label);
        // 厂家服务刚启动，绑定可能要等一会儿，所以放进确认循环
        boolean on = confirm(p.vendor.label + "已开启", () -> {
            if (vendor.isEnabled()) return true;
            vendor.setEnabled(true);
            return vendor.isEnabled();
        });
        if (!on) return fail("vendor_on", "已切回，但" + p.vendor.label + "打开未确认");
        return Result.ok("已切回" + p.vendor.label + "并开启");
    }

    /**
     * 开机时系统很忙，厂家服务第一次绑定常常超时。直接放弃就会跳过“正常关闭”、在手机还连着时强杀厂家服务，
     * 所以隔几秒再试一次。只多试一次：厂家程序本身损坏时，每次绑定都会让它崩溃一次。
     */
    private boolean vendorOffWithRetry() throws VendorBtDriver.DriverException {
        try {
            return vendor.setEnabled(false);
        } catch (VendorBtDriver.DriverException e) {
            log.w("厂家接口第一次调用失败，5 秒后再试一次：" + e.getMessage());
            sleep(5000);
            return vendor.setEnabled(false);
        }
    }

    private Result doSetVendor(boolean on) throws Exception {
        if (!vendor.supported()) return fail("vendor_api", "该车型没有配置厂家蓝牙开关");
        if (nativeUsedThisBoot()) return fail("vendor_locked", VENDOR_LOCKED);
        stage((on ? "打开" : "关闭") + p.vendor.label);
        try {
            boolean accepted = vendor.setEnabled(on);
            log.i(vendor.name() + " setEnabled(" + on + ") 接受=" + accepted);
        } catch (VendorBtDriver.DriverException e) {
            return fail("vendor_api", e.getMessage() + "（如果当前是原生模式，请先切回厂家模式）");
        }
        boolean ok = confirm(p.vendor.label + (on ? "已开" : "已关"), () -> vendor.isEnabled() == on);
        return ok ? Result.ok(p.vendor.label + "已" + (on ? "开启" : "关闭"))
                : fail("vendor_verify", p.vendor.label + "状态未变化");
    }

    // ================================================================ 工具

    private interface Body { Result run() throws Exception; }

    private interface Check { boolean ok() throws Exception; }

    public static class RootException extends Exception {
        public RootException(String m) { super(m); }
    }

    private Result guarded(String title, Body body) {
        if (!BUSY.compareAndSet(false, true)) {
            return Result.fail("busy", "已有操作在进行中");
        }
        long t0 = System.currentTimeMillis();
        log.i("==== 开始：" + title + "  车型=" + p.displayName() + " (" + p.id + ")");
        Result res;
        try {
            res = body.run();
        } catch (RootException e) {
            res = Result.fail("root", e.getMessage());
        } catch (Exception e) {
            res = Result.fail("exception", e.toString());
        } finally {
            BUSY.set(false);
        }
        long sec = (System.currentTimeMillis() - t0) / 1000;
        if (res.ok) {
            log.i("==== 完成：" + title + "（" + sec + "s）" + res.message);
        } else {
            log.e("==== 失败：" + title + "（" + sec + "s）阶段=" + res.stage + " " + res.message);
            dumpAllLayers();
        }
        stage(res.ok ? "完成" : "失败：" + res.message);
        return res;
    }

    private Result checkRoot() {
        stage("检查 root（首次会弹出授权，请点允许）");
        String err = RootShell.ensureRoot(60);
        if (err != null) return fail("root", err);
        log.i("root 可用（" + RootShell.currentMethod() + "）");
        return null;
    }

    /** 立即检查一次，失败再重试 3 次，间隔 1/2/3 秒 */
    private boolean confirm(String what, Check check) {
        for (int attempt = 0; attempt <= 3; attempt++) {
            try {
                if (check.ok()) {
                    log.i("确认通过：" + what + (attempt > 0 ? "（第 " + attempt + " 次重试）" : ""));
                    return true;
                }
            } catch (Exception e) {
                log.w("确认 " + what + " 出错：" + e.getMessage());
            }
            if (attempt < 3) sleep((attempt + 1) * 1000L);
        }
        log.e("确认失败：" + what);
        return false;
    }

    private void dumpAllLayers() {
        try {
            Status s = readStatus();
            log.i("失败时各层状态：\n" + s.text(p));
        } catch (Exception e) {
            log.w("读取失败时状态出错：" + e);
        }
    }

    private Result fail(String stage, String msg) { return Result.fail(stage, msg); }

    private static String firstError(RootShell.Result r) {
        if (r.error != null) return r.error;
        if (r.timedOut) return "脚本超时";
        for (String l : r.out.split("\n")) {
            if (l.contains("_ERR=")) return l.trim();
        }
        return "exit=" + r.exitCode;
    }

    private void stage(String s) {
        log.i("阶段：" + s);
        if (progress != null) progress.onStage(s);
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignore) {}
    }
}
