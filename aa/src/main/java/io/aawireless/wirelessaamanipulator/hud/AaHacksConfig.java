package io.aawireless.wirelessaamanipulator.hud;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Isolated preferences accessor for OpenZeekr fork Android Auto MITM enhancements (D1–D4, D6).
 * Reads from the shared {@code AA_SETTINGS} file so all AA hacks stay cleanly modularized.
 */
public final class AaHacksConfig {

    public static final String PREFS = "AA_SETTINGS";

    /** D1/D6: Show Waze Arrival Battery % + ETA on the Cluster HUD. */
    public static final String KEY_WAZE_ARRIVAL_SOC = "aa_waze_arrival_soc";
    /** D1: Low arrival SoC warning threshold (%). */
    public static final String KEY_LOW_ARRIVAL_PCT = "aa_low_arrival_soc_pct";
    /** D2: Tight forward alert corridor (+/-30 deg) instead of 5 km / 180 deg. */
    public static final String KEY_SMART_CORRIDOR = "aa_smart_camera_corridor";
    /** D2: Forward chime alert distance in meters. */
    public static final String KEY_ALERT_DIST_M = "aa_camera_alert_dist_m";
    /** D2: Silence fixed-speed camera chimes when below the posted limit. */
    public static final String KEY_OVERSPEED_ONLY = "aa_overspeed_chime_only";
    /** D3: Override AA main display density (DPI). 0 = keep car default. */
    public static final String KEY_DPI_OVERRIDE = "aa_dpi_override";
    /** D4: Opt-in unlock of AA driving restrictions (passenger typing + full list scrolling). */
    public static final String KEY_UNLOCK_DRIVING = "aa_unlock_driving_restrictions";
    /** Experimental: probe WifiBluetoothReceiver + WirelessStartupReceiver on 6288 for 8s on AA >17.3 before DHU 5277 fallback. */
    public static final String KEY_EXPERIMENTAL_AA18_PROBE = "aa_experimental_aa18_bt_probe";
    /** Vehicle battery capacity (kWh) & consumption (Wh/km) synced from OpenZeekr. */
    public static final String KEY_BATTERY_KWH = "aa_battery_kwh";
    public static final String KEY_WH_PER_KM = "aa_wh_per_km";

    public static final int DEFAULT_LOW_ARRIVAL_PCT = 15;
    public static final int DEFAULT_ALERT_DIST_M = 500;
    public static final float DEFAULT_BATTERY_KWH = 100.0f;
    public static final int DEFAULT_WH_PER_KM = 195;

    public static final int[] LOW_ARRIVAL_OPTIONS = {10, 15, 20};
    public static final int[] ALERT_DIST_OPTIONS_M = {300, 500, 800, 1500};
    public static final int[] DPI_OPTIONS = {0, 120, 140, 160, 180, 200, 220};

    private AaHacksConfig() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isWazeArrivalSocEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_WAZE_ARRIVAL_SOC, true);
    }

    public static int getLowArrivalPct(Context ctx) {
        int v = prefs(ctx).getInt(KEY_LOW_ARRIVAL_PCT, DEFAULT_LOW_ARRIVAL_PCT);
        return Math.max(5, Math.min(40, v));
    }

    public static boolean isSmartCorridorEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_SMART_CORRIDOR, true);
    }

    public static int getAlertDistanceMeters(Context ctx) {
        int v = prefs(ctx).getInt(KEY_ALERT_DIST_M, DEFAULT_ALERT_DIST_M);
        return Math.max(150, Math.min(5000, v));
    }

    public static boolean isOverspeedChimeOnly(Context ctx) {
        return prefs(ctx).getBoolean(KEY_OVERSPEED_ONLY, true);
    }

    public static int getDpiOverride(Context ctx) {
        int v = prefs(ctx).getInt(KEY_DPI_OVERRIDE, 0);
        if (v <= 0) return 0;
        return Math.max(100, Math.min(320, v));
    }

    public static boolean isUnlockDrivingEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_UNLOCK_DRIVING, false);
    }

    public static boolean isExperimentalAa18ProbeEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_EXPERIMENTAL_AA18_PROBE, false);
    }

    public static double getBatteryKwh(Context ctx) {
        float v = prefs(ctx).getFloat(KEY_BATTERY_KWH, DEFAULT_BATTERY_KWH);
        return (v >= 40f && v <= 150f) ? v : DEFAULT_BATTERY_KWH;
    }

    public static int getWhPerKm(Context ctx) {
        int v = prefs(ctx).getInt(KEY_WH_PER_KM, DEFAULT_WH_PER_KM);
        return (v >= 100 && v <= 400) ? v : DEFAULT_WH_PER_KM;
    }
}
