package com.carbt.takeover.profile;

import android.content.Context;
import android.os.Environment;

import com.carbt.takeover.core.OpLog;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 车型配置仓库。
 * - 内置：assets/profiles/*.json
 * - 用户导入：filesDir/profiles/*.json（同 id 覆盖内置）
 * - SD 卡投放目录：/sdcard/CarBtTakeover/profiles/*.json（手动“扫描导入”）
 */
public final class ProfileRepository {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    public static final String SD_DIR = "CarBtTakeover";

    private ProfileRepository() {}

    public static File userDir(Context c) {
        File d = new File(c.getFilesDir(), "profiles");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static File sdDir() {
        File d = new File(Environment.getExternalStorageDirectory(), SD_DIR);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static List<VehicleProfile> loadAll(Context c) {
        Map<String, VehicleProfile> byId = new LinkedHashMap<>();
        try {
            String[] names = c.getAssets().list("profiles");
            if (names != null) {
                for (String n : names) {
                    if (!n.endsWith(".json")) continue;
                    try (InputStream in = c.getAssets().open("profiles/" + n)) {
                        VehicleProfile p = ProfileJson.parse(readAll(in));
                        p.source = "builtin";
                        byId.put(p.id, p);
                    } catch (Exception e) {
                        OpLog.get(c).w("内置车型 " + n + " 解析失败：" + e.getMessage());
                    }
                }
            }
        } catch (IOException e) {
            OpLog.get(c).w("读取内置车型失败：" + e.getMessage());
        }
        File[] files = userDir(c).listFiles();
        if (files != null) {
            for (File f : files) {
                if (!f.getName().endsWith(".json")) continue;
                try (InputStream in = new FileInputStream(f)) {
                    VehicleProfile p = ProfileJson.parse(readAll(in));
                    p.source = "user";
                    byId.put(p.id, p);
                } catch (Exception e) {
                    OpLog.get(c).w("导入车型 " + f.getName() + " 解析失败：" + e.getMessage());
                }
            }
        }
        List<VehicleProfile> list = new ArrayList<>(byId.values());
        Collections.sort(list, new Comparator<VehicleProfile>() {
            @Override public int compare(VehicleProfile a, VehicleProfile b) {
                int r = a.category.compareTo(b.category);
                return r != 0 ? r : a.name.compareTo(b.name);
            }
        });
        return list;
    }

    public static VehicleProfile find(Context c, String id) {
        if (id == null) return null;
        for (VehicleProfile p : loadAll(c)) if (p.id.equals(id)) return p;
        return null;
    }

    /** 按分类分组，保持排序。 */
    public static LinkedHashMap<String, List<VehicleProfile>> grouped(List<VehicleProfile> list) {
        LinkedHashMap<String, List<VehicleProfile>> g = new LinkedHashMap<>();
        for (VehicleProfile p : list) {
            List<VehicleProfile> l = g.get(p.category);
            if (l == null) { l = new ArrayList<>(); g.put(p.category, l); }
            l.add(p);
        }
        return g;
    }

    /** 校验并保存为用户车型，返回解析结果。 */
    public static VehicleProfile importJson(Context c, String json) throws Exception {
        VehicleProfile p = ProfileJson.parse(json);
        File out = new File(userDir(c), p.id + ".json");
        try (FileOutputStream fo = new FileOutputStream(out)) {
            fo.write(p.rawJson.getBytes(UTF8));
        }
        p.source = "user";
        OpLog.get(c).i("已导入车型：" + p.displayName() + "（" + p.id + "）");
        return p;
    }

    /** 扫描 /sdcard/CarBtTakeover/profiles/ 下的 json 全部导入，返回 [成功数, 失败数]。 */
    public static int[] importFromSd(Context c) {
        File dir = new File(sdDir(), "profiles");
        if (!dir.exists()) dir.mkdirs();
        int ok = 0, fail = 0;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (!f.getName().endsWith(".json")) continue;
                try (InputStream in = new FileInputStream(f)) {
                    importJson(c, readAll(in));
                    ok++;
                } catch (Exception e) {
                    fail++;
                    OpLog.get(c).w("导入 " + f.getName() + " 失败：" + e.getMessage());
                }
            }
        }
        return new int[]{ok, fail};
    }

    public static boolean deleteUser(Context c, String id) {
        return new File(userDir(c), id + ".json").delete();
    }

    /** 导出到 /sdcard/CarBtTakeover/export/<id>.json，返回文件路径。 */
    public static File exportToSd(VehicleProfile p) throws IOException {
        File dir = new File(sdDir(), "export");
        if (!dir.exists()) dir.mkdirs();
        File out = new File(dir, p.id + ".json");
        try (FileOutputStream fo = new FileOutputStream(out)) {
            fo.write(p.rawJson.getBytes(UTF8));
        }
        return out;
    }

    public static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return new String(bo.toByteArray(), UTF8);
    }
}
