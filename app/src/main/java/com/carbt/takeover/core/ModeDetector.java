package com.carbt.takeover.core;

import com.carbt.takeover.profile.VehicleProfile;

/**
 * 模式判定。与原 APK 的逻辑等价（GKUI19 下结果一致），并推广到任意车型：
 * 1. 自定义检测脚本输出 MODE= 时直接采用；
 * 2. 先按 init 服务状态判，再按进程判；
 * 3. 车型没配置厂家包时，忽略“包是否禁用”这一条件。
 */
public final class ModeDetector {

    private ModeDetector() {}

    public static Mode decide(BtState s, VehicleProfile p) {
        if (s.forcedMode != null) {
            if (s.forcedMode.startsWith("native")) return Mode.NATIVE;
            if (s.forcedMode.startsWith("vendor") || s.forcedMode.startsWith("gkui")) return Mode.VENDOR;
            return Mode.UNKNOWN;
        }

        boolean hasPkg = !p.vendor.packages.isEmpty();
        boolean vendorAppOn = !hasPkg || !s.vendorPkgDisabled;
        boolean vendorAppOff = !hasPkg || s.vendorPkgDisabled;

        if (p.vendor.service != null && p.nativeStack.service != null) {
            boolean g = "running".equals(s.vendorSvc);
            boolean m = "running".equals(s.nativeSvc);
            if (vendorAppOn && g && !m) return Mode.VENDOR;
            if (vendorAppOff && m && !g) return Mode.NATIVE;
        }
        if (p.vendor.process != null && p.nativeStack.process != null) {
            boolean gp = s.vendorProc > 0;
            boolean mp = s.nativeProc > 0;
            if (vendorAppOn && gp && !mp) return Mode.VENDOR;
            if (vendorAppOff && mp && !gp) return Mode.NATIVE;
        }
        return Mode.UNKNOWN;
    }
}
