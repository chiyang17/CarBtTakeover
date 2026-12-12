package com.carbt.takeover.core;

public enum Mode {
    VENDOR("厂家蓝牙"),
    NATIVE("原生蓝牙"),
    UNKNOWN("未知/混合");

    public final String label;

    Mode(String label) { this.label = label; }
}
