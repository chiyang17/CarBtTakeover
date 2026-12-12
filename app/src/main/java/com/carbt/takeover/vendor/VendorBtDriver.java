package com.carbt.takeover.vendor;

/**
 * 厂家蓝牙开关接口。不同车机厂家的私有接口各写一个实现，在 VendorDriverFactory 里按 driver.type 选择。
 * 所有方法都可能阻塞，只能在后台线程调用。
 */
public interface VendorBtDriver {

    class DriverException extends Exception {
        public DriverException(String msg) { super(msg); }
    }

    /** 驱动名，写日志用 */
    String name();

    /** 车型是否配置了厂家开关方式 */
    boolean supported();

    /** 设置开关，返回厂家接口是否接受了请求（不代表已生效） */
    boolean setEnabled(boolean on) throws DriverException;

    boolean isEnabled() throws DriverException;

    /** 厂家状态码，不支持时返回 null */
    Integer getState() throws DriverException;
}
