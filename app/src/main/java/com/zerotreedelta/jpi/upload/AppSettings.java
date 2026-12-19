package com.zerotreedelta.jpi.upload;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.preference.PreferenceManager;

/** Typed view of the settings screen (keys in strings.xml; existing keys kept for upgrades). */
final class AppSettings {

    private final Context ctx;
    private final SharedPreferences p;

    AppSettings(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.p = PreferenceManager.getDefaultSharedPreferences(this.ctx);
    }

    private String s(int key) {
        String v = p.getString(ctx.getString(key), null);
        return v == null || v.trim().isEmpty() ? null : v.trim();
    }

    boolean fastBaud() { return p.getBoolean(ctx.getString(R.string.pref_jpi_speed_key), true); }

    int baud() { return fastBaud() ? 19200 : 9600; }

    int recordIntervalSec() {
        try {
            int v = Integer.parseInt(s(R.string.pref_jpi_interval_key));
            return v >= 1 && v <= 600 ? v : 6;
        } catch (RuntimeException e) {
            return 6;
        }
    }

    boolean savvyEnabled() { return p.getBoolean(ctx.getString(R.string.pref_savvy_enabled_key), true); }

    String savvyToken() { return s(R.string.pref_savvy_api_token_key); }

    String savvyAircraftId() { return s(R.string.pref_savvy_aircraft_key); }

    boolean savvyReady() { return savvyEnabled() && savvyToken() != null && savvyAircraftId() != null; }

    boolean flystoEnabled() { return p.getBoolean(ctx.getString(R.string.pref_flysto_enabled_key), false); }

    String flystoToken() { return s(R.string.pref_flysto_token_key); }

    /** Tail number picked from the FlySto aircraft list (null = use the tail in the JPI header). */
    String flystoTail() { return s(R.string.pref_flysto_aircraft_key); }

    boolean renameG5AfterUpload() { return p.getBoolean(ctx.getString(R.string.pref_g5_rename_key), false); }

    Double startFuelGal() {
        try {
            return Double.valueOf(s(R.string.pref_start_fuel_key));
        } catch (RuntimeException e) {
            return null;
        }
    }
}
