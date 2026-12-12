package com.carbt.takeover.profile;

import android.content.Context;
import android.content.pm.PackageManager;

import java.io.File;
import java.lang.reflect.Method;
import java.util.List;

/** 根据 match 规则自动识别当前车机属于哪个车型（无需 root）。 */
public final class ProfileMatcher {

    private ProfileMatcher() {}

    /** 返回规则全部满足、且规则数最多的车型；都不满足返回 null。没有规则的车型不参与自动识别。 */
    public static VehicleProfile bestMatch(Context c, List<VehicleProfile> list) {
        VehicleProfile best = null;
        int bestScore = 0;
        for (VehicleProfile p : list) {
            if (p.match.isEmpty()) continue;
            boolean all = true;
            for (VehicleProfile.MatchRule r : p.match) {
                if (!matches(c, r)) { all = false; break; }
            }
            if (all && p.match.size() > bestScore) {
                best = p;
                bestScore = p.match.size();
            }
        }
        return best;
    }

    public static boolean matches(Context c, VehicleProfile.MatchRule r) {
        if ("package".equals(r.type)) {
            return r.value != null && packageInstalled(c, r.value);
        }
        if ("file".equals(r.type)) {
            return r.value != null && new File(r.value).exists();
        }
        if ("prop".equals(r.type)) {
            String v = getProp(r.name);
            if (r.notEmpty && v.isEmpty()) return false;
            if (r.equalsTo != null && !r.equalsTo.equals(v)) return false;
            if (r.contains != null && !v.contains(r.contains)) return false;
            if (r.startsWith != null && !v.startsWith(r.startsWith)) return false;
            return true;
        }
        return false;
    }

    @SuppressWarnings("deprecation")
    private static boolean packageInstalled(Context c, String pkg) {
        try {
            // 包含被 pm disable 的包
            c.getPackageManager().getApplicationInfo(pkg,
                    PackageManager.GET_DISABLED_COMPONENTS | PackageManager.GET_UNINSTALLED_PACKAGES);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    public static String getProp(String name) {
        if (name == null) return "";
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            Object v = get.invoke(null, name, "");
            return v == null ? "" : v.toString().trim();
        } catch (Throwable t) {
            return "";
        }
    }
}
