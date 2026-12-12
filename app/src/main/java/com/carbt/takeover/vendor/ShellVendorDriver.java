package com.carbt.takeover.vendor;

import com.carbt.takeover.core.RootShell;
import com.carbt.takeover.profile.VehicleProfile;

/**
 * 通用驱动：用 root 执行车型配置里的命令控制厂家蓝牙。
 * 适合厂家提供了广播 / service call / 属性开关的车机，例如：
 *   "enableCmd": "am broadcast -a com.xxx.bt.ENABLE"
 *   "isEnabledCmd": "getprop persist.xxx.bt.on"
 */
public class ShellVendorDriver implements VendorBtDriver {

    private final VehicleProfile.Driver cfg;

    public ShellVendorDriver(VehicleProfile.Driver cfg) { this.cfg = cfg; }

    @Override public String name() { return "shell"; }

    @Override public boolean supported() { return cfg.enableCmd != null && cfg.disableCmd != null; }

    @Override
    public boolean setEnabled(boolean on) throws DriverException {
        String cmd = on ? cfg.enableCmd : cfg.disableCmd;
        if (cmd == null) throw new DriverException("未配置 " + (on ? "enableCmd" : "disableCmd"));
        RootShell.Result r = RootShell.runScript(cmd, 20);
        if (!r.ok()) throw new DriverException("命令失败：" + r.describe());
        return true;
    }

    @Override
    public boolean isEnabled() throws DriverException {
        if (cfg.isEnabledCmd == null) throw new DriverException("未配置 isEnabledCmd");
        RootShell.Result r = RootShell.runScript(cfg.isEnabledCmd, 20);
        if (!r.ok()) throw new DriverException("查询失败：" + r.describe());
        String[] lines = r.out.trim().split("\n");
        String last = lines[lines.length - 1].trim().toLowerCase();
        return last.equals("1") || last.equals("true") || last.equals("on") || last.equals("enabled");
    }

    @Override public Integer getState() { return null; }
}
