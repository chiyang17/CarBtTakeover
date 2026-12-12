package com.carbt.takeover.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseExpandableListAdapter;
import android.widget.EditText;
import android.widget.ExpandableListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.carbt.takeover.R;
import com.carbt.takeover.core.Prefs;
import com.carbt.takeover.profile.ProfileMatcher;
import com.carbt.takeover.profile.ProfileRepository;
import com.carbt.takeover.profile.VehicleProfile;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 车型列表：按分类分组；支持自动识别、导入（粘贴/文件/SD 卡目录）、查看、导出、删除。 */
public class ProfileListActivity extends Activity {

    private static final int REQ_FILE = 1;

    private ExpandableListView listView;
    private TextView tvHint;
    private final List<String> groups = new ArrayList<>();
    private final List<List<VehicleProfile>> children = new ArrayList<>();
    private Adapter adapter;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_profiles);
        listView = (ExpandableListView) findViewById(R.id.list);
        tvHint = (TextView) findViewById(R.id.tvHint);
        adapter = new Adapter();
        listView.setAdapter(adapter);

        listView.setOnChildClickListener(new ExpandableListView.OnChildClickListener() {
            @Override public boolean onChildClick(ExpandableListView parent, View v, int g, int c, long id) {
                showDetail(children.get(g).get(c));
                return true;
            }
        });

        findViewById(R.id.btnAutoMatch).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { autoMatch(); }
        });
        findViewById(R.id.btnPaste).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pasteImport(); }
        });
        findViewById(R.id.btnFile).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickFile(); }
        });
        findViewById(R.id.btnSd).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sdImport(); }
        });
        reload();
    }

    private void reload() {
        List<VehicleProfile> all = ProfileRepository.loadAll(this);
        LinkedHashMap<String, List<VehicleProfile>> g = ProfileRepository.grouped(all);
        groups.clear();
        children.clear();
        for (Map.Entry<String, List<VehicleProfile>> e : g.entrySet()) {
            groups.add(e.getKey());
            children.add(e.getValue());
        }
        adapter.notifyDataSetChanged();
        for (int i = 0; i < groups.size(); i++) listView.expandGroup(i);
        String cur = Prefs.profileId(this);
        tvHint.setText("共 " + all.size() + " 个车型，" + groups.size() + " 个分类。当前：" + (cur == null ? "未选择" : cur)
                + "\nSD 卡投放目录：" + new File(ProfileRepository.sdDir(), "profiles").getAbsolutePath());
    }

    // ------------------------------------------------------------------ 动作

    private void autoMatch() {
        VehicleProfile m = ProfileMatcher.bestMatch(this, ProfileRepository.loadAll(this));
        if (m == null) {
            toast("没有匹配的车型。可以手动选择，或导入新车型配置");
            return;
        }
        Prefs.setProfileId(this, m.id);
        toast("已识别并选择：" + m.displayName());
        finish();
    }

    private void pasteImport() {
        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        et.setMinLines(8);
        et.setGravity(Gravity.TOP);
        et.setTypeface(Typeface.MONOSPACE);
        et.setHint("把车型 JSON 粘贴到这里");
        new AlertDialog.Builder(this)
                .setTitle("粘贴导入车型")
                .setView(et)
                .setPositiveButton("导入", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { doImport(et.getText().toString()); }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void pickFile() {
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.setType("*/*");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(Intent.createChooser(i, "选择车型 JSON"), REQ_FILE);
        } catch (Exception e) {
            toast("车机上没有文件选择器，请用“扫描SD卡”或“粘贴导入”");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_FILE || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            doImport(ProfileRepository.readAll(in));
        } catch (Exception e) {
            toast("读取文件失败：" + e.getMessage());
        }
    }

    private void sdImport() {
        int[] r = ProfileRepository.importFromSd(this);
        toast("导入成功 " + r[0] + " 个，失败 " + r[1] + " 个" + (r[1] > 0 ? "（原因见主界面日志）" : ""));
        reload();
    }

    private void doImport(String json) {
        try {
            VehicleProfile p = ProfileRepository.importJson(this, json);
            toast("已导入：" + p.displayName());
            reload();
        } catch (Exception e) {
            new AlertDialog.Builder(this).setTitle("导入失败").setMessage(String.valueOf(e.getMessage()))
                    .setPositiveButton("好", null).show();
        }
    }

    private void showDetail(final VehicleProfile p) {
        StringBuilder sb = new StringBuilder();
        sb.append("分类：").append(p.category).append('\n');
        sb.append("ID：").append(p.id).append('\n');
        if (p.platform != null) sb.append("方案：").append(p.platform).append('\n');
        if (p.androidVersion != null) sb.append("Android：").append(p.androidVersion).append('\n');
        sb.append("来源：").append("user".equals(p.source) ? "导入" : "内置").append('\n');
        sb.append("验证：").append(p.verified ? "已实车验证" : "未验证").append('\n');
        sb.append("厂家开关：").append(p.vendor.driver.type).append('\n');
        if (p.notes != null) sb.append("\n").append(p.notes).append('\n');
        sb.append("\n—— 识别规则 ——\n");
        for (VehicleProfile.MatchRule r : p.match) {
            boolean ok = ProfileMatcher.matches(this, r);
            sb.append(ok ? "✓ " : "✗ ").append(r.type).append(' ')
                    .append(r.name != null ? r.name : r.value).append('\n');
        }
        sb.append("\n—— 完整配置 ——\n").append(p.rawJson);

        TextView tv = new TextView(this);
        tv.setText(sb);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTextIsSelectable(true);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad, pad, pad);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(p.name)
                .setView(sv)
                .setPositiveButton("使用此车型", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        Prefs.setProfileId(ProfileListActivity.this, p.id);
                        toast("已选择：" + p.displayName());
                        finish();
                    }
                })
                .setNeutralButton("导出到SD卡", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        try {
                            toast("已导出：" + ProfileRepository.exportToSd(p).getAbsolutePath());
                        } catch (Exception e) {
                            toast("导出失败：" + e.getMessage());
                        }
                    }
                });
        if ("user".equals(p.source)) {
            b.setNegativeButton("删除", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) {
                    ProfileRepository.deleteUser(ProfileListActivity.this, p.id);
                    if (p.id.equals(Prefs.profileId(ProfileListActivity.this))) Prefs.setProfileId(ProfileListActivity.this, null);
                    reload();
                }
            });
        }
        b.show();
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    // ------------------------------------------------------------------ 列表

    private class Adapter extends BaseExpandableListAdapter {
        @Override public int getGroupCount() { return groups.size(); }
        @Override public int getChildrenCount(int g) { return children.get(g).size(); }
        @Override public Object getGroup(int g) { return groups.get(g); }
        @Override public Object getChild(int g, int c) { return children.get(g).get(c); }
        @Override public long getGroupId(int g) { return g; }
        @Override public long getChildId(int g, int c) { return c; }
        @Override public boolean hasStableIds() { return false; }
        @Override public boolean isChildSelectable(int g, int c) { return true; }

        @Override
        public View getGroupView(int g, boolean expanded, View convert, ViewGroup parent) {
            TextView tv = convert instanceof TextView ? (TextView) convert : new TextView(ProfileListActivity.this);
            int pad = dp(12);
            tv.setPadding(dp(40), pad, pad, pad);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setText(groups.get(g) + "（" + children.get(g).size() + "）");
            return tv;
        }

        @Override
        public View getChildView(int g, int c, boolean last, View convert, ViewGroup parent) {
            TextView tv = convert instanceof TextView ? (TextView) convert : new TextView(ProfileListActivity.this);
            VehicleProfile p = children.get(g).get(c);
            int pad = dp(14);
            tv.setPadding(dp(56), pad, pad, pad);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
            boolean current = p.id.equals(Prefs.profileId(ProfileListActivity.this));
            StringBuilder sb = new StringBuilder();
            if (current) sb.append("● ");
            sb.append(p.name);
            sb.append(p.verified ? "  [已验证]" : "  [未验证]");
            if ("user".equals(p.source)) sb.append("  [导入]");
            tv.setText(sb);
            return tv;
        }

        private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }
    }
}
