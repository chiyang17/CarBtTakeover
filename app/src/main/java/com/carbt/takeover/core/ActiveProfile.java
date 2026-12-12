package com.carbt.takeover.core;

import android.content.Context;

import com.carbt.takeover.profile.ProfileMatcher;
import com.carbt.takeover.profile.ProfileRepository;
import com.carbt.takeover.profile.VehicleProfile;

import java.util.List;

/** 当前使用的车型：用户选择的优先；没选且开启了自动识别，则按规则匹配并记住。 */
public final class ActiveProfile {

    private ActiveProfile() {}

    public static VehicleProfile resolve(Context c) {
        List<VehicleProfile> all = ProfileRepository.loadAll(c);
        String id = Prefs.profileId(c);
        if (id != null) {
            for (VehicleProfile p : all) if (p.id.equals(id)) return p;
            OpLog.get(c).w("已选车型 " + id + " 不存在（可能被删除）");
        }
        if (Prefs.autoMatch(c)) {
            VehicleProfile m = ProfileMatcher.bestMatch(c, all);
            if (m != null) {
                OpLog.get(c).i("自动识别车型：" + m.displayName());
                Prefs.setProfileId(c, m.id);
                return m;
            }
        }
        return null;
    }
}
