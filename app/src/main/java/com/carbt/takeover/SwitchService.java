package com.carbt.takeover;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

import com.carbt.takeover.core.ActiveProfile;
import com.carbt.takeover.core.ModeController;
import com.carbt.takeover.core.OpLog;
import com.carbt.takeover.core.Prefs;
import com.carbt.takeover.profile.VehicleProfile;

/**
 * 开机自动切换。和原 APK 不同：不在固定 5 秒后杀进程，而是等整个流程结束后 stopSelf()。
 */
public class SwitchService extends Service {

    public static final String ACTION_BOOT = "com.carbt.takeover.BOOT_SWITCH";

    public static void startBoot(Context c) {
        Intent i = new Intent(c, SwitchService.class);
        i.setAction(ACTION_BOOT);
        c.startService(i);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, final int startId) {
        com.carbt.takeover.core.RootShell.init(this);
        if (intent == null || !ACTION_BOOT.equals(intent.getAction())) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    runBoot();
                } finally {
                    stopSelf(startId);
                }
            }
        }, "boot-switch").start();
        return START_NOT_STICKY;
    }

    private void runBoot() {
        OpLog log = OpLog.get(this);
        int delay = Prefs.bootDelaySec(this);
        String target = Prefs.bootTarget(this);
        log.i("开机自启：目标=" + target + " 延迟=" + delay + "s");
        try { Thread.sleep(delay * 1000L); } catch (InterruptedException ignore) {}

        // 上次切换中途车机重启了（卡死）：这次开机不再自动切换
        if (ModeController.checkInterruptedSwitch(this) != null) {
            log.w("开机自启：上次切换时车机重启了，本次不自动切换");
            return;
        }
        VehicleProfile p = ActiveProfile.resolve(this);
        if (p == null) {
            log.e("开机自启：没有选择车型，也无法自动识别，已跳过");
            return;
        }
        if (Prefs.profileCrashed(this, p.id)) {
            log.w("开机自启：车型 " + p.id + " 切换时卡死过，不自动切换（请在 App 里手动确认后再试）");
            return;
        }
        ModeController mc = new ModeController(this, p);
        ModeController.Result r = "vendor".equals(target)
                ? mc.switchToVendor(false, Prefs.bootEnableBt(this))
                : mc.switchToNative(Prefs.bootEnableBt(this));
        log.i("开机自启结果：" + r);
        // 开机自动切原生失败、且需要重启才能恢复原车蓝牙：关掉开机自启，否则每次开机都会重复失败
        if (!r.ok && r.needReboot) {
            Prefs.setBootEnabled(this, false);
            log.w("开机自启切换失败，已自动关闭开机自启，避免每次开机重复失败。重启车机即可恢复" + p.vendor.label);
        }
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
