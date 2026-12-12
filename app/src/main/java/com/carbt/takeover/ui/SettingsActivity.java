package com.carbt.takeover.ui;

import android.os.Bundle;
import android.preference.PreferenceActivity;

import com.carbt.takeover.R;

public class SettingsActivity extends PreferenceActivity {
    @SuppressWarnings("deprecation")
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        addPreferencesFromResource(R.xml.settings);
    }
}
