package com.carbt.takeover.profile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** JSON ⇄ VehicleProfile。字段名见 docs/适配新车型.md。 */
public final class ProfileJson {

    private static final Pattern ID = Pattern.compile("[a-z0-9_.\\-]{2,64}");
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9_.\\-]+");
    private static final Pattern SAFE_PATH = Pattern.compile("/[A-Za-z0-9_./\\-]+");
    private static final Pattern MODE = Pattern.compile("[0-7]{3,4}");

    private ProfileJson() {}

    public static VehicleProfile parse(String json) throws JSONException {
        JSONObject o = new JSONObject(json);
        VehicleProfile p = new VehicleProfile();
        p.id = o.getString("id").trim();
        p.name = o.getString("name").trim();
        p.category = o.optString("category", "未分类").trim();
        p.platform = optStr(o, "platform");
        p.androidVersion = optStr(o, "androidVersion");
        p.notes = optStr(o, "notes");
        p.verified = o.optBoolean("verified", false);
        p.rollbackOnFail = o.optBoolean("rollbackOnFail", true);
        p.nativeOnly = o.optBoolean("nativeOnly", false);

        JSONArray m = o.optJSONArray("match");
        if (m != null) {
            for (int i = 0; i < m.length(); i++) {
                JSONObject r = m.getJSONObject(i);
                VehicleProfile.MatchRule rule = new VehicleProfile.MatchRule();
                rule.type = r.getString("type");
                rule.name = optStr(r, "name");
                rule.value = optStr(r, "value");
                rule.equalsTo = optStr(r, "equals");
                rule.contains = optStr(r, "contains");
                rule.startsWith = optStr(r, "startsWith");
                rule.notEmpty = r.optBoolean("notEmpty", false);
                p.match.add(rule);
            }
        }

        JSONObject v = o.optJSONObject("vendor");
        if (v != null) {
            p.vendor.label = v.optString("label", p.vendor.label);
            p.vendor.packages = strList(v.optJSONArray("packages"));
            p.vendor.service = optStr(v, "service");
            p.vendor.process = optStr(v, "process");
            p.vendor.node = optStr(v, "node");
            p.vendor.restoreNeedsReboot = v.optBoolean("restoreNeedsReboot", p.vendor.restoreNeedsReboot);
            JSONObject d = v.optJSONObject("driver");
            if (d != null) {
                VehicleProfile.Driver dr = p.vendor.driver;
                dr.type = d.optString("type", "none");
                dr.pkg = optStr(d, "package");
                dr.cls = optStr(d, "class");
                dr.token = optStr(d, "token");
                dr.txSetEnable = d.optInt("txSetEnable", dr.txSetEnable);
                dr.txIsEnabled = d.optInt("txIsEnabled", dr.txIsEnabled);
                dr.txGetState = d.optInt("txGetState", dr.txGetState);
                dr.bindTimeoutMs = d.optLong("bindTimeoutMs", dr.bindTimeoutMs);
                dr.enableCmd = optStr(d, "enableCmd");
                dr.disableCmd = optStr(d, "disableCmd");
                dr.isEnabledCmd = optStr(d, "isEnabledCmd");
            }
        }

        JSONObject n = o.optJSONObject("native");
        if (n != null) {
            VehicleProfile.NativeStack ns = p.nativeStack;
            ns.service = optStr(n, "service");
            ns.process = optStr(n, "process");
            ns.node = optStr(n, "node");
            ns.linkToVendorNode = n.optBoolean("linkToVendorNode", ns.linkToVendorNode);
            ns.major = n.optInt("major", ns.major);
            ns.minor = n.optInt("minor", ns.minor);
            ns.owner = n.optString("owner", ns.owner);
            ns.group = n.optString("group", ns.group);
            ns.mode = n.optString("mode", ns.mode);
            ns.removeNodeOnRestore = n.optBoolean("removeNodeOnRestore", ns.removeNodeOnRestore);
            ns.enableFallbackCmd = optStr(n, "enableFallbackCmd");
            ns.disableFallbackCmd = optStr(n, "disableFallbackCmd");
        }

        JSONObject t = o.optJSONObject("timing");
        if (t != null) {
            p.timing.serviceWaitSec = t.optInt("serviceWaitSec", p.timing.serviceWaitSec);
            p.timing.scriptTimeoutSec = t.optInt("scriptTimeoutSec", p.timing.scriptTimeoutSec);
            p.timing.nativePollCount = t.optInt("nativePollCount", p.timing.nativePollCount);
            p.timing.nativePollMs = t.optInt("nativePollMs", p.timing.nativePollMs);
            p.timing.vendorOffSettleSec = t.optInt("vendorOffSettleSec", p.timing.vendorOffSettleSec);
        }

        JSONObject s = o.optJSONObject("scripts");
        if (s != null) {
            p.scripts.detect = optStr(s, "detect");
            p.scripts.switchNative = optStr(s, "switchNative");
            p.scripts.restoreVendor = optStr(s, "restoreVendor");
            p.scripts.preSwitchNative = optStr(s, "preSwitchNative");
            p.scripts.postSwitchNative = optStr(s, "postSwitchNative");
            p.scripts.preRestoreVendor = optStr(s, "preRestoreVendor");
            p.scripts.postRestoreVendor = optStr(s, "postRestoreVendor");
        }

        p.rawJson = o.toString(2);
        validate(p);
        return p;
    }

    /**
     * 校验会进入 root 脚本的字段，只允许安全字符，避免配置文件里混入任意命令。
     * 需要写任意命令的场景请用 scripts.* 字段，那是显式的“自定义脚本”。
     */
    public static void validate(VehicleProfile p) throws JSONException {
        if (!ID.matcher(p.id).matches()) throw new JSONException("id 只能用小写字母、数字、_ . -：" + p.id);
        if (p.name.isEmpty()) throw new JSONException("name 不能为空");
        for (String pkg : p.vendor.packages) checkName("vendor.packages", pkg);
        checkName("vendor.service", p.vendor.service);
        checkName("vendor.process", p.vendor.process);
        checkPath("vendor.node", p.vendor.node);
        checkName("native.service", p.nativeStack.service);
        checkName("native.process", p.nativeStack.process);
        checkPath("native.node", p.nativeStack.node);
        checkName("native.owner", p.nativeStack.owner);
        checkName("native.group", p.nativeStack.group);
        if (!MODE.matcher(p.nativeStack.mode).matches()) throw new JSONException("native.mode 必须是八进制权限，如 660");
        String t = p.vendor.driver.type;
        if (!"none".equals(t) && !"nforetek_aidl".equals(t) && !"shell".equals(t)) {
            throw new JSONException("vendor.driver.type 只支持 nforetek_aidl / shell / none：" + t);
        }
        if ("nforetek_aidl".equals(t) && (p.vendor.driver.pkg == null || p.vendor.driver.cls == null || p.vendor.driver.token == null)) {
            throw new JSONException("nforetek_aidl 需要 package / class / token");
        }
        if (!p.nativeOnly && p.nativeStack.node == null && p.scripts.switchNative == null) {
            throw new JSONException("native.node 未填写，且没有自定义 switchNative 脚本");
        }
    }

    private static void checkName(String field, String v) throws JSONException {
        if (v != null && !SAFE_NAME.matcher(v).matches()) throw new JSONException(field + " 含有不允许的字符：" + v);
    }

    private static void checkPath(String field, String v) throws JSONException {
        if (v != null && (!SAFE_PATH.matcher(v).matches() || v.contains(".."))) throw new JSONException(field + " 不是合法路径：" + v);
    }

    private static String optStr(JSONObject o, String key) {
        if (!o.has(key) || o.isNull(key)) return null;
        String s = o.optString(key, null);
        return (s == null || s.trim().isEmpty()) ? null : s;
    }

    private static List<String> strList(JSONArray a) throws JSONException {
        List<String> out = new ArrayList<>();
        if (a == null) return out;
        for (int i = 0; i < a.length(); i++) {
            String s = a.getString(i).trim();
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }
}
