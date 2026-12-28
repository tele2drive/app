package com.tele2drive.app;

import android.content.Context;
import android.content.SharedPreferences;

/** Small per-device settings. The password is never stored. */
public final class PrefsStore {
    private static final String NAME = "t2d_prefs";
    private static final String KEY_PHONE = "phone";

    private final SharedPreferences sp;

    public PrefsStore(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public void savePhone(String phone) {
        sp.edit().putString(KEY_PHONE, phone).apply();
    }

    public String phone() {
        return sp.getString(KEY_PHONE, "");
    }

    public boolean getBool(String key, boolean def) {
        return sp.getBoolean(key, def);
    }

    public void setBool(String key, boolean value) {
        // commit(), not apply(): the app may be killed right after (bot-mode restart), so write to disk now.
        sp.edit().putBoolean(key, value).commit();
    }

    public String getString(String key, String def) {
        return sp.getString(key, def);
    }

    public void setString(String key, String value) {
        sp.edit().putString(key, value).commit();
    }
}
