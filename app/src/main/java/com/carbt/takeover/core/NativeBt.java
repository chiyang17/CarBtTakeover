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
        if (Boolean.valueOf(on).equals(isEnabled())) {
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
        log.e("原生蓝牙" + (on ? "开启" : "关闭") + "超时，当前 isEnabled=" + isEnabled());
        return false;
    }

    private static boolean poll(boolean on, VehicleProfile p) {
        int count = Math.max(1, p.timing.nativePollCount);
        for (int i = 0; i < count; i++) {
            if (Boolean.valueOf(on).equals(isEnabled())) return true;
            try { Thread.sleep(p.timing.nativePollMs); } catch (InterruptedException e) { return false; }
        }
        return Boolean.valueOf(on).equals(isEnabled());
    }
}
