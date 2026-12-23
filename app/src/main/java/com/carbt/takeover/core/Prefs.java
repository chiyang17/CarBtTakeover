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

    // ---- 卡死记录 ----
    public static final String INFLIGHT = "switch_inflight";           // 车型id|boot_id|elapsedRealtime
    public static final String CRASHED_PROFILES = "crashed_profiles";  // 切换时卡死过的车型 id，逗号分隔

    public static final String NATIVE_USED_BOOT = "native_used_boot";  // 原生用过芯片的那次开机的 boot_id

    /** 同步写入（commit）：写完才去做有风险的切换，车机随后卡死也不会丢 */
    @android.annotation.SuppressLint("ApplySharedPref")
    public static void setInflight(Context c, String v) {
        if (v == null) sp(c).edit().remove(INFLIGHT).commit();
        else sp(c).edit().putString(INFLIGHT, v).commit();
    }

    /** 本次开机原生蓝牙已经用过芯片：记下 boot_id，重启后自动失效 */
    @android.annotation.SuppressLint("ApplySharedPref")
    public static void markNativeUsed(Context c, String bootId) {
        sp(c).edit().putString(NATIVE_USED_BOOT, bootId).commit();
    }

    public static boolean nativeUsed(Context c, String bootId) {
        return !bootId.isEmpty() && bootId.equals(sp(c).getString(NATIVE_USED_BOOT, null));
    }

    public static String inflight(Context c) { return sp(c).getString(INFLIGHT, null); }

    public static boolean profileCrashed(Context c, String id) {
        if (id == null) return false;
        for (String s : sp(c).getString(CRASHED_PROFILES, "").split(",")) if (s.equals(id)) return true;
        return false;
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    public static void markProfileCrashed(Context c, String id) {
        if (id == null || id.isEmpty() || profileCrashed(c, id)) return;
        String cur = sp(c).getString(CRASHED_PROFILES, "");
        sp(c).edit().putString(CRASHED_PROFILES, cur.isEmpty() ? id : cur + "," + id).commit();
    }

    public static void clearProfileCrashed(Context c, String id) {
        if (!profileCrashed(c, id)) return;
        StringBuilder sb = new StringBuilder();
        for (String s : sp(c).getString(CRASHED_PROFILES, "").split(",")) {
            if (s.isEmpty() || s.equals(id)) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(s);
        }
        sp(c).edit().putString(CRASHED_PROFILES, sb.toString()).apply();
    }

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

    public static void setBootTarget(Context c, String t) { sp(c).edit().putString(BOOT_TARGET, t).apply(); }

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
