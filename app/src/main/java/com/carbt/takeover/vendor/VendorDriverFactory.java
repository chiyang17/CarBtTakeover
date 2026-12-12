package com.carbt.takeover.vendor;

import android.content.Context;

import com.carbt.takeover.profile.VehicleProfile;

/** 按车型的 vendor.driver.type 选择实现。新增厂家方案：写一个 VendorBtDriver 实现并在这里注册。 */
public final class VendorDriverFactory {

    private VendorDriverFactory() {}

    public static VendorBtDriver create(Context c, VehicleProfile p) {
        VehicleProfile.Driver d = p.vendor.driver;
        String type = d == null ? "none" : d.type;
        if ("nforetek_aidl".equals(type)) return new NforetekAidlDriver(c, d);
        if ("shell".equals(type)) return new ShellVendorDriver(d);
        return new NoneDriver();
    }

    /** 车型未提供厂家开关：只做服务级切换 */
    public static class NoneDriver implements VendorBtDriver {
        @Override public String name() { return "none"; }
        @Override public boolean supported() { return false; }
        @Override public boolean setEnabled(boolean on) throws DriverException { throw new DriverException("该车型没有配置厂家蓝牙开关"); }
        @Override public boolean isEnabled() throws DriverException { throw new DriverException("该车型没有配置厂家蓝牙开关"); }
        @Override public Integer getState() { return null; }
    }
}
