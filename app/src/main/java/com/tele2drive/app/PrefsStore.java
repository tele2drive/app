package com.tele2drive.app;

import android.content.Context;
import android.content.SharedPreferences;

/** Small per-device settings. Nothing secret lives here: the password never gets stored. */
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
}
