package com.carbt.takeover;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.carbt.takeover.core.Prefs;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        if (!Prefs.bootEnabled(c)) return;
        SwitchService.startBoot(c);
    }
}
