package io.aawireless.wirelessaamanipulator.hud;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Preferences and JSON serializer for Phase E: Windshield AR-HUD (Waze live mini-map +
 * Arrival SoC / ETA + Mexico Fotocívicas / Police pills on Zeekr 7X Display 3).
 *
 * <p>JSON keys match {@code com.kooo.evcam.hudnav.HudNavConfig} in {@code zeekr-shortcut-car}.</p>
 */
public final class WindshieldHudConfig {

    public static final String PREFS = AaHacksConfig.PREFS;

    public static final String KEY_ENABLED = "aa_whud_enabled";
    public static final String KEY_CROP_PRESET = "aa_whud_crop_preset";
    public static final String KEY_POSITION = "aa_whud_position";
    public static final String KEY_SIZE = "aa_whud_size";
    public static final String KEY_VERTICAL = "aa_whud_vertical";
    public static final String KEY_OPACITY_PCT = "aa_whud_opacity_pct";
    public static final String KEY_NIGHT_PCT = "aa_whud_night_pct";
    public static final String KEY_BLACK_CRUSH = "aa_whud_black_crush";
    public static final String KEY_EDGE_FADE_PCT = "aa_whud_edge_fade_pct";
    public static final String KEY_AUTO_FADE_BLINDSPOT = "aa_whud_auto_fade_blindspot";
    public static final String KEY_ONLY_WHILE_NAV = "aa_whud_only_while_nav";
    public static final String KEY_SHOW_ARRIVAL = "aa_whud_show_arrival";
    public static final String KEY_SHOW_CAMERAS = "aa_whud_show_cameras";
    /** Derived 32-hex SHA-256 auth token (never stores raw ntfy topic). */
    public static final String KEY_AUTH_TOKEN = "aa_whud_auth_token";

    public static final String CROP_SPLIT_LEFT_RAIL = "split_left_rail";
    public static final String CROP_SPLIT_BOTTOM_DOCK = "split_bottom_dock";
    public static final String CROP_FULL_LEFT_RAIL = "full_left_rail";
    public static final String CROP_FULL_BOTTOM_DOCK = "full_bottom_dock";

    public static final String POS_LEFT = "left";
    public static final String POS_CENTER = "center";
    public static final String POS_RIGHT = "right";

    public static final String SIZE_COMPACT = "compact";
    public static final String SIZE_MEDIUM = "medium";
    public static final String SIZE_LARGE = "large";

    public static final String VERT_TOP = "top";
    public static final String VERT_MIDDLE = "middle";
    public static final String VERT_LOW = "low";

    public static final int[] OPACITY_OPTIONS = {65, 85, 100};
    public static final int[] NIGHT_OPTIONS = {40, 60, 80};
    public static final int[] BLACK_CRUSH_OPTIONS = {0, 35, 55, 75};

    private WindshieldHudConfig() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_ENABLED, false);
    }

    public static String getCropPreset(Context ctx) {
        String v = prefs(ctx).getString(KEY_CROP_PRESET, CROP_SPLIT_LEFT_RAIL);
        if (CROP_SPLIT_BOTTOM_DOCK.equals(v) || CROP_FULL_LEFT_RAIL.equals(v) || CROP_FULL_BOTTOM_DOCK.equals(v)) {
            return v;
        }
        return CROP_SPLIT_LEFT_RAIL;
    }

    public static String getPosition(Context ctx) {
        String v = prefs(ctx).getString(KEY_POSITION, POS_CENTER);
        if (POS_LEFT.equals(v) || POS_RIGHT.equals(v)) return v;
        return POS_CENTER;
    }

    public static String getSize(Context ctx) {
        String v = prefs(ctx).getString(KEY_SIZE, SIZE_MEDIUM);
        if (SIZE_COMPACT.equals(v) || SIZE_LARGE.equals(v)) return v;
        return SIZE_MEDIUM;
    }

    public static String getVertical(Context ctx) {
        String v = prefs(ctx).getString(KEY_VERTICAL, VERT_MIDDLE);
        if (VERT_TOP.equals(v) || VERT_LOW.equals(v)) return v;
        return VERT_MIDDLE;
    }

    public static int getOpacityPct(Context ctx) {
        return Math.max(30, Math.min(100, prefs(ctx).getInt(KEY_OPACITY_PCT, 85)));
    }

    public static int getNightBrightnessPct(Context ctx) {
        return Math.max(20, Math.min(100, prefs(ctx).getInt(KEY_NIGHT_PCT, 60)));
    }

    public static int getBlackCrush(Context ctx) {
        return Math.max(0, Math.min(100, prefs(ctx).getInt(KEY_BLACK_CRUSH, 55)));
    }

    public static int getEdgeFadePct(Context ctx) {
        return Math.max(0, Math.min(30, prefs(ctx).getInt(KEY_EDGE_FADE_PCT, 14)));
    }

    public static boolean isAutoFadeOnBlindSpot(Context ctx) {
        return prefs(ctx).getBoolean(KEY_AUTO_FADE_BLINDSPOT, true);
    }

    public static boolean isOnlyWhileNavigating(Context ctx) {
        return prefs(ctx).getBoolean(KEY_ONLY_WHILE_NAV, false);
    }

    public static boolean isShowArrivalPill(Context ctx) {
        return prefs(ctx).getBoolean(KEY_SHOW_ARRIVAL, true);
    }

    public static boolean isShowCameraAlerts(Context ctx) {
        return prefs(ctx).getBoolean(KEY_SHOW_CAMERAS, true);
    }

    public static String getAuthToken(Context ctx) {
        String s = prefs(ctx).getString(KEY_AUTH_TOKEN, "");
        return s == null ? "" : s.trim();
    }

    public static void setAuthToken(Context ctx, String token) {
        prefs(ctx).edit().putString(KEY_AUTH_TOKEN, token == null ? "" : token.trim()).apply();
    }

    /** Pure JSON builder (unit-tested) matching Zeekr Shortcut Car's {@code HudNavConfig.fromJson}. */
    public static String buildConfigJson(
            boolean enabled,
            String cropPreset,
            String position,
            String size,
            String vertical,
            int opacityPct,
            int nightBrightnessPct,
            int blackCrush,
            int edgeFadePct,
            boolean autoFadeOnBlindSpot,
            boolean onlyWhileNavigating,
            boolean showArrivalPill,
            boolean showCameraAlerts
    ) {
        return "{"
                + "\"enabled\":" + enabled
                + ",\"cropPreset\":\"" + escapeJson(cropPreset) + "\""
                + ",\"position\":\"" + escapeJson(position) + "\""
                + ",\"size\":\"" + escapeJson(size) + "\""
                + ",\"vertical\":\"" + escapeJson(vertical) + "\""
                + ",\"opacityPct\":" + opacityPct
                + ",\"nightBrightnessPct\":" + nightBrightnessPct
                + ",\"blackCrush\":" + blackCrush
                + ",\"edgeFadePct\":" + edgeFadePct
                + ",\"autoFadeOnBlindSpot\":" + autoFadeOnBlindSpot
                + ",\"onlyWhileNavigating\":" + onlyWhileNavigating
                + ",\"showArrivalPill\":" + showArrivalPill
                + ",\"showCameraAlerts\":" + showCameraAlerts
                + "}";
    }

    public static String toConfigJson(Context ctx) {
        return buildConfigJson(
                isEnabled(ctx),
                getCropPreset(ctx),
                getPosition(ctx),
                getSize(ctx),
                getVertical(ctx),
                getOpacityPct(ctx),
                getNightBrightnessPct(ctx),
                getBlackCrush(ctx),
                getEdgeFadePct(ctx),
                isAutoFadeOnBlindSpot(ctx),
                isOnlyWhileNavigating(ctx),
                isShowArrivalPill(ctx),
                isShowCameraAlerts(ctx)
        );
    }

    static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
