package com.carbt.takeover.core;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.Context;

import java.lang.reflect.Method;

/**
 * 原生蓝牙的搜索/配对/连接封装。用于系统设置被删、无法配对的车机，让 App 自己能配对。
 *
 * 搜索(startDiscovery)和配对(createBond)只需 BLUETOOTH / BLUETOOTH_ADMIN，普通应用即可，
 * 且在 Android 5.x(API<23) 上扫描不需要定位权限。
 * 连接 A2DP/HFP、设为可被发现、配对确认用的是隐藏 API，走反射，失败不影响搜索和配对。
 */
public final class BtManager {

    private final Context ctx;
    private final BluetoothAdapter adapter;
    private BluetoothProfile a2dp;
    private BluetoothProfile headset;

    public BtManager(Context c) {
        this.ctx = c.getApplicationContext();
        this.adapter = BluetoothAdapter.getDefaultAdapter();
        bindProfiles();
    }

    public boolean available() { return adapter != null; }

    public boolean isEnabled() {
        try { return adapter != null && adapter.isEnabled(); } catch (Throwable t) { return false; }
    }

    public boolean enable() {
        try { return adapter != null && adapter.enable(); } catch (Throwable t) { return false; }
    }

    public java.util.Set<BluetoothDevice> bonded() {
        try { return adapter.getBondedDevices(); } catch (Throwable t) { return new java.util.HashSet<>(); }
    }

    // ------------------------------------------------------------------ 搜索

    public boolean startDiscovery() {
        try {
            if (adapter.isDiscovering()) adapter.cancelDiscovery();
            return adapter.startDiscovery();
        } catch (Throwable t) { return false; }
    }

    public void cancelDiscovery() {
        try { if (adapter.isDiscovering()) adapter.cancelDiscovery(); } catch (Throwable ignore) {}
    }

    public boolean isDiscovering() {
        try { return adapter.isDiscovering(); } catch (Throwable t) { return false; }
    }

    // ------------------------------------------------------------------ 配对

    public boolean createBond(BluetoothDevice d) {
        try {
            cancelDiscovery();
            // createBond() 在 API 19 才是公开方法，4.3(API18) 用反射，兼容两者
            Method m = d.getClass().getMethod("createBond");
            Object r = m.invoke(d);
            return !(r instanceof Boolean) || (Boolean) r;
        } catch (Throwable t) { return false; }
    }

    public boolean removeBond(BluetoothDevice d) {
        try {
            Method m = d.getClass().getMethod("removeBond");
            Object r = m.invoke(d);
            return r instanceof Boolean && (Boolean) r;
        } catch (Throwable t) { return false; }
    }

    /** 配对请求自动确认（系统弹窗被删时用）。需要隐藏 API，部分 ROM 需系统权限，可能失败。 */
    public boolean autoConfirmPairing(BluetoothDevice d, int passkey) {
        boolean ok = true;
        try {
            Method set = d.getClass().getMethod("setPairingConfirmation", boolean.class);
            set.invoke(d, Boolean.TRUE);
        } catch (Throwable t) {
            ok = false;
        }
        return ok;
    }

    // ------------------------------------------------------------------ 可被发现

    /** 让车机可被手机搜到。隐藏 API，无系统权限时可能抛异常；返回是否成功。 */
    public boolean setDiscoverable(int seconds) {
        try {
            int mode = BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE;
            Method m = adapter.getClass().getMethod("setScanMode", int.class, int.class);
            Object r = m.invoke(adapter, mode, seconds);
            return !(r instanceof Boolean) || (Boolean) r;
        } catch (Throwable t) {
            // 退一步：只带时长的旧签名
            try {
                Method m2 = adapter.getClass().getMethod("setScanMode", int.class);
                m2.invoke(adapter, BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE);
                return true;
            } catch (Throwable t2) {
                return false;
            }
        }
    }

    public boolean isDiscoverable() {
        try {
            return adapter.getScanMode() == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE;
        } catch (Throwable t) { return false; }
    }

    // ------------------------------------------------------------------ 连接 A2DP / HFP

    private void bindProfiles() {
        if (adapter == null) return;
        try {
            adapter.getProfileProxy(ctx, new BluetoothProfile.ServiceListener() {
                @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    if (profile == BluetoothProfile.A2DP) a2dp = proxy;
                    else if (profile == BluetoothProfile.HEADSET) headset = proxy;
                }
                @Override public void onServiceDisconnected(int profile) {
                    if (profile == BluetoothProfile.A2DP) a2dp = null;
                    else if (profile == BluetoothProfile.HEADSET) headset = null;
                }
            }, BluetoothProfile.A2DP);
            adapter.getProfileProxy(ctx, new BluetoothProfile.ServiceListener() {
                @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    if (profile == BluetoothProfile.HEADSET) headset = proxy;
                }
                @Override public void onServiceDisconnected(int profile) {
                    if (profile == BluetoothProfile.HEADSET) headset = null;
                }
            }, BluetoothProfile.HEADSET);
        } catch (Throwable ignore) {}
    }

    /** 主动连接设备的音乐(A2DP)与通话(HFP)。返回尝试了几个 profile。 */
    public int connect(BluetoothDevice d) {
        int n = 0;
        if (profileConnect(a2dp, d)) n++;
        if (profileConnect(headset, d)) n++;
        return n;
    }

    public int disconnect(BluetoothDevice d) {
        int n = 0;
        if (profileDisconnect(a2dp, d)) n++;
        if (profileDisconnect(headset, d)) n++;
        return n;
    }

    /** 设备在任一 profile 上是否已连接 */
    public boolean isConnected(BluetoothDevice d) {
        return profileState(a2dp, d) == BluetoothProfile.STATE_CONNECTED
                || profileState(headset, d) == BluetoothProfile.STATE_CONNECTED;
    }

    private boolean profileConnect(BluetoothProfile proxy, BluetoothDevice d) {
        if (proxy == null) return false;
        try {
            Method m = proxy.getClass().getMethod("connect", BluetoothDevice.class);
            Object r = m.invoke(proxy, d);
            return !(r instanceof Boolean) || (Boolean) r;
        } catch (Throwable t) { return false; }
    }

    private boolean profileDisconnect(BluetoothProfile proxy, BluetoothDevice d) {
        if (proxy == null) return false;
        try {
            Method m = proxy.getClass().getMethod("disconnect", BluetoothDevice.class);
            Object r = m.invoke(proxy, d);
            return !(r instanceof Boolean) || (Boolean) r;
        } catch (Throwable t) { return false; }
    }

    private int profileState(BluetoothProfile proxy, BluetoothDevice d) {
        if (proxy == null) return BluetoothProfile.STATE_DISCONNECTED;
        try { return proxy.getConnectionState(d); } catch (Throwable t) { return BluetoothProfile.STATE_DISCONNECTED; }
    }

    public void close() {
        try { if (a2dp != null) adapter.closeProfileProxy(BluetoothProfile.A2DP, a2dp); } catch (Throwable ignore) {}
        try { if (headset != null) adapter.closeProfileProxy(BluetoothProfile.HEADSET, headset); } catch (Throwable ignore) {}
    }

    public static String bondStateText(int s) {
        switch (s) {
            case BluetoothDevice.BOND_BONDED: return "已配对";
            case BluetoothDevice.BOND_BONDING: return "配对中";
            default: return "未配对";
        }
    }
}
