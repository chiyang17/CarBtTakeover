package com.carbt.takeover.profile;

import java.util.ArrayList;
import java.util.List;

/**
 * 一个车型的全部适配值。代码里不写死任何车型参数，全部来自这里。
 * 对应 assets/profiles/*.json 或用户导入的 JSON，字段说明见 docs/适配新车型.md。
 *
 * 本类不依赖 Android API，方便在电脑上单测。
 */
public class VehicleProfile {

    public String id;              // 唯一标识，小写字母数字下划线，如 geely_gkui19
    public String name;            // 显示名，如 "GKUI19（Android 5.1）"
    public String category;        // 分类（品牌/平台），如 "吉利 Geely"，用于列表分组
    public String platform;        // 说明性：芯片/蓝牙方案
    public String androidVersion;  // 说明性
    public String notes;           // 备注
    public boolean verified;       // 是否经实车验证；未验证的车型切换前会额外提示
    public boolean rollbackOnFail = true; // 切到原生失败时自动执行恢复脚本回到厂家蓝牙
    public boolean nativeOnly;     // 只用原生开关，不做切换（厂家蓝牙走独立模块等情况）

    public List<MatchRule> match = new ArrayList<>();
    public Vendor vendor = new Vendor();
    public NativeStack nativeStack = new NativeStack();
    public Timing timing = new Timing();
    public Scripts scripts = new Scripts();

    /** 运行时字段：builtin = 内置，user = 用户导入 */
    public transient String source = "builtin";
    /** 运行时字段：原始 JSON，用于查看与导出 */
    public transient String rawJson;

    /** 自动识别规则：全部满足才算匹配。 */
    public static class MatchRule {
        public String type;        // prop | package | file
        public String name;        // prop 名
        public String value;       // package 名 / 文件路径
        public String equalsTo;    // prop 等于
        public String contains;    // prop 包含
        public String startsWith;  // prop 前缀
        public boolean notEmpty;   // prop 非空
    }

    /** 厂家蓝牙栈 */
    public static class Vendor {
        public String label = "厂家蓝牙";
        public List<String> packages = new ArrayList<>(); // 切到原生时 pm disable 的包
        public String service;     // init 服务名（getprop init.svc.X / stop / start）
        public String process;     // 进程名（ps 检测）
        public String node;        // 厂家设备节点
        public Driver driver = new Driver();
        /**
         * 切回 / 回滚时不现场启动厂家服务，只恢复配置并提示重启车机。
         * MTK 共用芯片的车（GKUI、亿咖通 FE-6 等）原生碰过芯片后，厂家服务热启动不仅恢复不了，
         * 有的车还会内核崩溃（FE-6 回滚时整机卡死重启）。开机时由系统正常拉起厂家服务。
         */
        public boolean restoreNeedsReboot;
    }

    /** 厂家蓝牙开关的调用方式 */
    public static class Driver {
        public String type = "none";   // nforetek_aidl | shell | none
        // nforetek_aidl
        public String pkg;
        public String cls;
        public String token;
        public int txSetEnable = 5;
        public int txIsEnabled = 16;
        public int txGetState = 17;
        public long bindTimeoutMs = 1500;
        // shell（root 执行）
        public String enableCmd;
        public String disableCmd;
        public String isEnabledCmd;    // 输出 1/true/on 视为已开
    }

    /** 原生蓝牙栈 */
    public static class NativeStack {
        public String service;
        public String process;
        public String node;                  // 原生栈打开的设备节点
        public boolean linkToVendorNode = true; // 优先把 node 链接到 vendor.node
        public int major = -1;               // <0 表示不用 mknod
        public int minor = 0;
        public String owner = "bluetooth";
        public String group = "radio";
        public String mode = "660";
        public boolean removeNodeOnRestore = true;
        public String enableFallbackCmd;     // BluetoothAdapter.enable() 失败时用 root 执行的命令（可空）
        public String disableFallbackCmd;
    }

    public static class Timing {
        public int serviceWaitSec = 10;
        public int scriptTimeoutSec = 60;
        public int nativePollCount = 24;
        public int nativePollMs = 500;
        /** 厂家接口报告“已关闭”后再等几秒：厂家栈是异步断开已连手机、关闭通话语音通道的，没收尾就停服务会让芯片处于异常状态 */
        public int vendorOffSettleSec = 0;
    }

    /**
     * 自定义脚本。detect / switchNative / restoreVendor 非空时整体替换自动生成的脚本；
     * pre / post 系列插入到自动生成脚本的开头 / 结尾（完成标记之前）。
     */
    public static class Scripts {
        public String detect;
        public String switchNative;
        public String restoreVendor;
        public String preSwitchNative;
        public String postSwitchNative;
        public String preRestoreVendor;
        public String postRestoreVendor;
    }

    public boolean hasVendorDriver() {
        return vendor.driver != null && !"none".equals(vendor.driver.type);
    }

    public String displayName() {
        return (category == null ? "" : category + " / ") + (name == null ? id : name);
    }
}
