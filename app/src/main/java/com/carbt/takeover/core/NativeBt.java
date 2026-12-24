package com.carbt.takeover.core;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothProfile;

import com.carbt.takeover.profile.VehicleProfile;

/** Android 原生蓝牙开关。enable()/disable() 只是发请求，必须轮询确认。 */
public final class NativeBt {

    private NativeBt() {}

    public static BluetoothAdapter adapter() {
        try {
            return BluetoothAdapter.getDefaultAdapter();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 本机原生蓝牙的名字（手机搜索时看到的）。读不到或为空返回 null */
    public static String name() {
        BluetoothAdapter a = adapter();
        if (a == null) return null;
        try {
            String n = a.getName();
            return n == null || n.trim().isEmpty() ? null : n.trim();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 蓝牙规范里名称最长 248 字节（UTF-8，一个汉字占 3 字节） */
    public static final int MAX_NAME_BYTES = 248;

    /**
     * 修改原生蓝牙名称，等系统真正改好再返回（最多约 4 秒）。蓝牙必须是开着的。
     * setName() 只是发请求，返回 true 不代表已经生效。只能在后台线程调用。
     */
    public static boolean renameAndWait(String name) {
        BluetoothAdapter a = adapter();
        if (a == null || !Boolean.TRUE.equals(isEnabled())) return false;
        try {
            if (!a.setName(name)) return false;
        } catch (Throwable t) {
            return false;
        }
        for (int i = 0; i < 20; i++) {
            if (name.equals(name())) return true;
            try { Thread.sleep(200); } catch (InterruptedException e) { return false; }
        }
        return name.equals(name());
    }

    /** null = 没有适配器（原生栈不可用） */
    public static Boolean isEnabled() {
        BluetoothAdapter a = adapter();
        if (a == null) return null;
        try {
            return a.isEnabled();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 是否已经彻底关闭（STATE_OFF）。不能用 !isEnabled() 代替：isEnabled() 只在 STATE_ON 时为 true，
     * “正在关闭 / 正在打开”时也返回 false，这时芯片还在上下电，强杀 mtkbt 可能让内核驱动崩溃、车机重启。
     */
    public static boolean isFullyOff() {
        BluetoothAdapter a = adapter();
        if (a == null) return true;
        try {
            return a.getState() == BluetoothAdapter.STATE_OFF;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean reached(boolean on) {
        return on ? Boolean.TRUE.equals(isEnabled()) : isFullyOff();
    }

    /** 是否有设备通过 A2DP / 免提连接中 */
    public static boolean hasConnectedDevice() {
        BluetoothAdapter a = adapter();
        if (a == null) return false;
        try {
            if (!a.isEnabled()) return false;
            return a.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED
                    || a.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 开/关并等待状态生效。失败时如果车型配置了 fallback 命令，再用 root 试一次。 */
    public static boolean setEnabledAndWait(boolean on, VehicleProfile p, OpLog log) {
        BluetoothAdapter a = adapter();
        if (a == null) {
            log.e("原生蓝牙：BluetoothAdapter 为空，原生栈不可用");
            return false;
        }
        if (reached(on)) {
            log.i("原生蓝牙已经是" + (on ? "开启" : "关闭") + "状态");
            return true;
        }
        boolean requested;
        try {
            requested = on ? a.enable() : a.disable();
        } catch (Throwable t) {
            log.w("原生蓝牙 " + (on ? "enable" : "disable") + "() 异常：" + t);
            requested = false;
        }
        log.i("原生蓝牙 " + (on ? "enable" : "disable") + "() 返回 " + requested);
        if (requested && poll(on, p)) return true;

        String fallback = on ? p.nativeStack.enableFallbackCmd : p.nativeStack.disableFallbackCmd;
        if (fallback != null) {
            log.w("改用车型配置的 root 命令：" + fallback);
            RootShell.Result r = RootShell.runScript(fallback, 20);
            log.i("fallback 结果：" + r.describe());
            if (poll(on, p)) return true;
        }
        log.e("原生蓝牙" + (on ? "开启" : "关闭") + "超时，当前 state=" + stateText(a));
        return false;
    }

    private static boolean poll(boolean on, VehicleProfile p) {
        int count = Math.max(1, p.timing.nativePollCount);
        for (int i = 0; i < count; i++) {
            if (reached(on)) return true;
            try { Thread.sleep(p.timing.nativePollMs); } catch (InterruptedException e) { return false; }
        }
        return reached(on);
    }

    private static String stateText(BluetoothAdapter a) {
        try {
            int s = a.getState();
            switch (s) {
                case BluetoothAdapter.STATE_OFF: return "已关闭";
                case BluetoothAdapter.STATE_TURNING_ON: return "正在打开";
                case BluetoothAdapter.STATE_ON: return "已开启";
                case BluetoothAdapter.STATE_TURNING_OFF: return "正在关闭";
                default: return String.valueOf(s);
            }
        } catch (Throwable t) {
            return "未知";
        }
    }
}
