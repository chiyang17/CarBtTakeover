package com.carbt.takeover.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import com.carbt.takeover.R;
import com.carbt.takeover.core.ActiveProfile;
import com.carbt.takeover.core.BtManager;
import com.carbt.takeover.core.Mode;
import com.carbt.takeover.core.ModeController;
import com.carbt.takeover.core.ModeDetector;
import com.carbt.takeover.core.OpLog;
import com.carbt.takeover.profile.VehicleProfile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * App 内蓝牙配对界面。用于系统设置被删、无法配对的车机。
 * 搜索 + 配对只用标准 API；连接音乐/通话、可被发现、配对确认用反射，失败不影响配对。
 */
public class BluetoothActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private BtManager bt;
    private OpLog log;

    private TextView tvState;
    private ProgressBar scanSpinner;
    private Button btnScan, btnEnable, btnDiscoverable;
    private DeviceAdapter adapter;

    // address -> device（已配对 + 新发现，去重）
    private final Map<String, BluetoothDevice> devices = new LinkedHashMap<>();

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_bt);
        setTitle("蓝牙设备");
        com.carbt.takeover.core.RootShell.init(this);
        bt = new BtManager(this);
        log = OpLog.get(this);

        tvState = (TextView) findViewById(R.id.tvBtState);
        scanSpinner = (ProgressBar) findViewById(R.id.scanSpinner);
        btnScan = (Button) findViewById(R.id.btnScan);
        btnEnable = (Button) findViewById(R.id.btnBtEnable);
        btnDiscoverable = (Button) findViewById(R.id.btnDiscoverable);

        adapter = new DeviceAdapter();
        ((ListView) findViewById(R.id.list)).setAdapter(adapter);

        btnScan.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleScan(); }
        });
        btnEnable.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!bt.available()) { toast("无蓝牙适配器（当前可能不是原生模式）"); return; }
                enableIfNative();
            }
        });
        btnDiscoverable.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { makeDiscoverable(); }
        });

        ((ListView) findViewById(R.id.list)).setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override public void onItemClick(android.widget.AdapterView<?> p, View v, int pos, long id) {
                showActions((BluetoothDevice) adapter.getItem(pos));
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter();
        f.addAction(BluetoothDevice.ACTION_FOUND);
        f.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        f.addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED);
        f.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        f.addAction(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED);
        f.addAction("android.bluetooth.device.action.PAIRING_REQUEST");
        registerReceiver(receiver, f);
        if (!bt.available()) {
            toast("当前没有原生蓝牙适配器。请先在主界面切到原生蓝牙。");
        }
        loadBonded();
        refreshState();
    }

    @Override
    protected void onPause() {
        super.onPause();
        try { unregisterReceiver(receiver); } catch (Throwable ignore) {}
        bt.cancelDiscovery();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        bt.close();
    }

    /** 厂家蓝牙还占着芯片时直接打开原生，会两边抢同一块芯片：先确认当前是原生模式 */
    private void enableIfNative() {
        if (ModeController.isBusy()) { toast("正在切换中，完成后再试"); return; }
        toast("正在打开蓝牙…");
        new Thread(new Runnable() {
            @Override public void run() {
                String err = null;
                try {
                    VehicleProfile p = ActiveProfile.resolve(BluetoothActivity.this);
                    if (p != null && !p.nativeOnly
                            && ModeDetector.decide(new ModeController(BluetoothActivity.this, p).detect(), p) != Mode.NATIVE) {
                        err = "当前不是原生模式，请先在主界面点“切到原生蓝牙”";
                    }
                } catch (Exception e) {
                    err = "无法确认当前模式，没有打开：" + e.getMessage();
                }
                final String error = err;
                ui.post(new Runnable() { @Override public void run() {
                    if (error != null) { toast(error); return; }
                    bt.enable();
                    ui.postDelayed(new Runnable() { @Override public void run() { refreshState(); } }, 1500);
                }});
            }
        }, "bt-enable").start();
    }

    // ------------------------------------------------------------------ 状态

    private void refreshState() {
        boolean on = bt.isEnabled();
        tvState.setText(!bt.available() ? "无适配器" : on ? (bt.isDiscoverable() ? "已开启 · 可被发现" : "已开启") : "已关闭");
        btnEnable.setEnabled(bt.available() && !on);
        btnEnable.setAlpha(btnEnable.isEnabled() ? 1f : 0.45f);
        btnScan.setEnabled(on);
        btnScan.setAlpha(on ? 1f : 0.45f);
        btnDiscoverable.setEnabled(on);
        btnDiscoverable.setAlpha(on ? 1f : 0.45f);
    }

    private void loadBonded() {
        for (BluetoothDevice d : bt.bonded()) devices.put(d.getAddress(), d);
        adapter.rebuild();
    }

    // ------------------------------------------------------------------ 搜索

    private void toggleScan() {
        if (!bt.isEnabled()) { toast("请先打开蓝牙"); return; }
        if (bt.isDiscovering()) {
            bt.cancelDiscovery();
            return;
        }
        // 清掉上次的新发现，保留已配对
        for (BluetoothDevice d : new ArrayList<>(devices.values())) {
            if (d.getBondState() != BluetoothDevice.BOND_BONDED) devices.remove(d.getAddress());
        }
        adapter.rebuild();
        if (!bt.startDiscovery()) toast("无法启动搜索");
    }

    private void makeDiscoverable() {
        boolean ok = bt.setDiscoverable(300);
        if (ok) {
            toast("已设为可被发现 5 分钟，现在可用手机搜索车机");
        } else {
            new AlertDialog.Builder(this)
                    .setTitle("无法设为可被发现")
                    .setMessage("这台车机不允许普通应用设置蓝牙可见性（需要系统权限）。\n\n"
                            + "变通办法：用手机发起配对——在车机这边点“搜索”找到手机也可以，"
                            + "或在手机蓝牙设置里让手机可被发现，再在这里搜索手机并配对。")
                    .setPositiveButton("好", null).show();
        }
        refreshState();
    }

    // ------------------------------------------------------------------ 设备操作

    private void showActions(final BluetoothDevice d) {
        boolean bonded = d.getBondState() == BluetoothDevice.BOND_BONDED;
        boolean connected = bonded && bt.isConnected(d);
        List<String> items = new ArrayList<>();
        final List<Integer> acts = new ArrayList<>();
        if (!bonded) { items.add("配对"); acts.add(0); }
        if (bonded) { items.add(connected ? "断开连接" : "连接（音乐/通话）"); acts.add(connected ? 2 : 1); }
        if (bonded) { items.add("取消配对"); acts.add(3); }
        items.add("取消"); acts.add(9);

        new AlertDialog.Builder(this)
                .setTitle(nameOf(d))
                .setItems(items.toArray(new CharSequence[0]), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dlg, int which) {
                        switch (acts.get(which)) {
                            case 0:
                                toast(bt.createBond(d) ? "正在配对…" : "配对请求发送失败");
                                break;
                            case 1:
                                int n = bt.connect(d);
                                toast(n > 0 ? "正在连接…" : "连接失败（可能该设备不支持音乐/通话，或 profile 未就绪）");
                                break;
                            case 2:
                                bt.disconnect(d);
                                toast("正在断开…");
                                break;
                            case 3:
                                toast(bt.removeBond(d) ? "已取消配对" : "取消配对失败");
                                break;
                            default:
                        }
                    }
                })
                .show();
    }

    private static String nameOf(BluetoothDevice d) {
        String n = null;
        try { n = d.getName(); } catch (Throwable ignore) {}
        return (n == null || n.isEmpty() ? "未知设备" : n) + "\n" + d.getAddress();
    }

    // ------------------------------------------------------------------ 广播

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            String a = intent.getAction();
            if (a == null) return;
            if (BluetoothDevice.ACTION_FOUND.equals(a)) {
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d != null) { devices.put(d.getAddress(), d); adapter.rebuild(); }
            } else if (BluetoothAdapter.ACTION_DISCOVERY_STARTED.equals(a)) {
                scanSpinner.setVisibility(View.VISIBLE);
                btnScan.setText("停止");
            } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(a)) {
                scanSpinner.setVisibility(View.GONE);
                btnScan.setText("搜索");
            } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(a)) {
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                int state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
                if (d != null) {
                    devices.put(d.getAddress(), d);
                    adapter.rebuild();
                    if (state == BluetoothDevice.BOND_BONDED) toast(safeName(d) + " 配对成功");
                    else if (state == BluetoothDevice.BOND_NONE) log.i("配对结束(未配对/已解除)：" + d.getAddress());
                }
            } else if (BluetoothAdapter.ACTION_SCAN_MODE_CHANGED.equals(a)) {
                refreshState();
            } else if ("android.bluetooth.device.action.PAIRING_REQUEST".equals(a)) {
                // 系统配对弹窗可能被删，尝试自动确认
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                int passkey = intent.getIntExtra("android.bluetooth.device.extra.PAIRING_KEY", -1);
                if (d != null) {
                    boolean ok = bt.autoConfirmPairing(d, passkey);
                    log.i("配对请求自动确认 " + d.getAddress() + " passkey=" + passkey + " ok=" + ok);
                    if (!ok) toast("需要在设备上确认配对（本机无法自动确认）");
                }
            }
        }
    };

    private String safeName(BluetoothDevice d) {
        try { String n = d.getName(); if (n != null && !n.isEmpty()) return n; } catch (Throwable ignore) {}
        return d.getAddress();
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    // ------------------------------------------------------------------ 列表

    private class DeviceAdapter extends BaseAdapter {
        private final List<BluetoothDevice> items = new ArrayList<>();

        void rebuild() {
            items.clear();
            // 已配对在前
            for (BluetoothDevice d : devices.values())
                if (d.getBondState() == BluetoothDevice.BOND_BONDED) items.add(d);
            for (BluetoothDevice d : devices.values())
                if (d.getBondState() != BluetoothDevice.BOND_BONDED) items.add(d);
            notifyDataSetChanged();
        }

        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int p) { return items.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int pos, View convert, ViewGroup parent) {
            LinearLayout row;
            if (convert instanceof LinearLayout) {
                row = (LinearLayout) convert;
            } else {
                row = new LinearLayout(BluetoothActivity.this);
                row.setOrientation(LinearLayout.VERTICAL);
                int pad = dp(14);
                row.setPadding(pad, pad, pad, pad);
                TextView name = new TextView(BluetoothActivity.this);
                name.setId(android.R.id.text1);
                name.setTextColor(0xFFECF2F8);
                name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
                name.setTypeface(Typeface.DEFAULT_BOLD);
                TextView sub = new TextView(BluetoothActivity.this);
                sub.setId(android.R.id.text2);
                sub.setTextColor(0xFF93A7BC);
                sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                row.addView(name);
                row.addView(sub);
            }
            BluetoothDevice d = items.get(pos);
            ((TextView) row.findViewById(android.R.id.text1)).setText(safeName(d));
            String status = BtManager.bondStateText(d.getBondState());
            if (d.getBondState() == BluetoothDevice.BOND_BONDED && bt.isConnected(d)) status += " · 已连接";
            ((TextView) row.findViewById(android.R.id.text2)).setText(d.getAddress() + "   " + status);
            return row;
        }

        private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }
    }
}
