package com.carbt.takeover.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;

/** 设置项。键名与 res/xml/settings.xml 一致。 */
public final class Prefs {

    public static final String PROFILE_ID = "profile_id";
    public static final String AUTO_MATCH = "auto_match";
    public static final String BOOT_ENABLED = "boot_enabled";
    public static final String BOOT_TARGET = "boot_target";        // native | vendor
    public static final String BOOT_DELAY = "boot_delay";          // 秒
    public static final String BOOT_ENABLE_BT = "boot_enable_bt";
    public static final String ROOT_METHOD = "root_method";   // su | mtksu
    public static final String GUIDE_SHOWN = "guide_shown_v1"; // 首次引导是否已显示

    private Prefs() {}

    /** 首次引导是否已经展示过 */
    public static boolean guideShown(Context c) { return sp(c).getBoolean(GUIDE_SHOWN, false); }

    public static void setGuideShown(Context c) { sp(c).edit().putBoolean(GUIDE_SHOWN, true).apply(); }

    /** root 执行方式：su（默认）或 mtksu（临时 root，二进制由用户上传） */
    public static String rootMethod(Context c) {
        String m = sp(c).getString(ROOT_METHOD, "su");
        return "mtksu".equals(m) ? "mtksu" : "su";
    }

    public static SharedPreferences sp(Context c) {
        return PreferenceManager.getDefaultSharedPreferences(c.getApplicationContext());
    }

    public static String profileId(Context c) { return sp(c).getString(PROFILE_ID, null); }

    public static void setProfileId(Context c, String id) { sp(c).edit().putString(PROFILE_ID, id).apply(); }

    public static boolean autoMatch(Context c) { return sp(c).getBoolean(AUTO_MATCH, true); }

    public static boolean bootEnabled(Context c) { return sp(c).getBoolean(BOOT_ENABLED, false); }

    public static void setBootEnabled(Context c, boolean on) { sp(c).edit().putBoolean(BOOT_ENABLED, on).apply(); }

    public static String bootTarget(Context c) { return sp(c).getString(BOOT_TARGET, "native"); }

    public static boolean bootEnableBt(Context c) { return sp(c).getBoolean(BOOT_ENABLE_BT, true); }

    public static int bootDelaySec(Context c) {
        try {
            int v = Integer.parseInt(sp(c).getString(BOOT_DELAY, "10").trim());
            return Math.max(0, Math.min(120, v));
        } catch (NumberFormatException e) {
            return 10;
        }
    }
}
