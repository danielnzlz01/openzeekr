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
    public static final String KEY_POS_X_PCT = "aa_whud_pos_x_pct";
    public static final String KEY_POS_Y_PCT = "aa_whud_pos_y_pct";
    public static final String KEY_WIDTH_PCT = "aa_whud_width_pct";
    public static final String KEY_HEIGHT_PCT = "aa_whud_height_pct";
    public static final String KEY_MAP_ZOOM_PCT = "aa_whud_map_zoom_pct";
    public static final String KEY_CLUSTER_DPI = "aa_whud_cluster_dpi";
    public static final String KEY_WIDESCREEN_CLUSTER = "aa_whud_widescreen_cluster";
    /** Keep Zeekr cluster mini-map active on svc#21 even when no route is set in Waze. */
    public static final String KEY_ALWAYS_CLUSTER_MAP = "aa_whud_always_cluster_map";
    public static final String KEY_CROP_FOCUS_Y_PCT = "aa_whud_crop_focus_y_pct";
    public static final String KEY_MAIN_PAN_X_PCT = "aa_whud_main_pan_x_pct";
    public static final String KEY_OPACITY_PCT = "aa_whud_opacity_pct";
    public static final String KEY_NIGHT_PCT = "aa_whud_night_pct";
    public static final String KEY_BLACK_CRUSH = "aa_whud_black_crush";
    public static final String KEY_BRIGHTNESS_BOOST_PCT = "aa_whud_brightness_boost_pct";
    public static final String KEY_BRIGHTNESS_BOOST_DAY_PCT = KEY_BRIGHTNESS_BOOST_PCT;
    public static final String KEY_BRIGHTNESS_BOOST_NIGHT_PCT = "aa_whud_brightness_boost_night_pct";
    public static final String KEY_EDGE_FADE_PCT = "aa_whud_edge_fade_pct";
    public static final String KEY_AUTO_FADE_BLINDSPOT = "aa_whud_auto_fade_blindspot";
    public static final String KEY_ONLY_WHILE_NAV = "aa_whud_only_while_nav";
    public static final String KEY_SHOW_ARRIVAL = "aa_whud_show_arrival";
    public static final String KEY_SHOW_CAMERAS = "aa_whud_show_cameras";
    public static final String KEY_PREVIEW_PILLS = "aa_whud_preview_pills";
    public static final String KEY_POS_Y_SIGNED_V2 = "aa_whud_pos_y_signed_v2";
    /** Derived 32-hex SHA-256 auth token (never stores raw ntfy topic). */
    public static final String KEY_AUTH_TOKEN = "aa_whud_auth_token";
    public static final String KEY_ACTIVE_PROFILE = "aa_whud_active_profile";

    /** Independent HUD geometry/visual preset profiles matching zeekr-shortcut-car HudNavConfig. */
    public static final String PROFILE_BT_HUD = "bt_hud";
    public static final String PROFILE_MIRROR_HUD = "mirror_hud";

    public static final int DEFAULT_POS_X_PCT = 50;
    public static final int DEFAULT_POS_Y_PCT = -23;
    public static final int DEFAULT_WIDTH_PCT = 100;
    public static final int DEFAULT_HEIGHT_PCT = 70;
    public static final int DEFAULT_MAP_ZOOM_PCT = 100;
    /** Disabled: always preserve Zeekr's native svc#21 DPI (154/193). */
    public static final int DEFAULT_CLUSTER_DPI = 0;
    /** Exact 3.02:1 widescreen vertical letterbox margin (148px top + 148px bottom -> 1280x424). */
    public static final int WIDESCREEN_HEIGHT_MARGIN = 296;
    public static final int DEFAULT_CROP_FOCUS_Y_PCT = 72;
    public static final int DEFAULT_MAIN_PAN_X_PCT = 50;
    public static final int DEFAULT_OPACITY_PCT = 100;
    public static final int DEFAULT_NIGHT_PCT = 100;
    public static final int DEFAULT_BLACK_CRUSH = 55;
    public static final int DEFAULT_BRIGHTNESS_BOOST_DAY_PCT = 100;
    public static final int DEFAULT_BRIGHTNESS_BOOST_NIGHT_PCT = 158;
    public static final int DEFAULT_BRIGHTNESS_BOOST_PCT = DEFAULT_BRIGHTNESS_BOOST_DAY_PCT;
    public static final int DEFAULT_EDGE_FADE_PCT = 0;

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

    public static int clampPosXPct(int v) {
        return Math.max(0, Math.min(100, v));
    }

    public static int clampPosYPct(int v) {
        return Math.max(-100, Math.min(100, v));
    }

    public static int clampWidthPct(int v) {
        return Math.max(20, Math.min(100, v));
    }

    public static int clampHeightPct(int v) {
        return Math.max(30, Math.min(100, v));
    }

    public static int clampMainPanXPct(int v) {
        return Math.max(0, Math.min(100, v));
    }

    public static int clampBrightnessBoostPct(int v) {
        return Math.max(100, Math.min(180, v));
    }

    public static int getPosXPct(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (p.contains(KEY_POS_X_PCT)) {
            return clampPosXPct(p.getInt(KEY_POS_X_PCT, DEFAULT_POS_X_PCT));
        }
        String pos = getPosition(ctx);
        if (POS_LEFT.equals(pos)) return 16;
        if (POS_RIGHT.equals(pos)) return 88;
        return DEFAULT_POS_X_PCT;
    }

    public static int getPosYPct(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (p.contains(KEY_POS_Y_PCT)) {
            if (!p.getBoolean(KEY_POS_Y_SIGNED_V2, false)) {
                int legacy = p.getInt(KEY_POS_Y_PCT, 50);
                int migrated = clampPosYPct((legacy - 50) * 2);
                p.edit()
                        .putInt(KEY_POS_Y_PCT, migrated)
                        .putBoolean(KEY_POS_Y_SIGNED_V2, true)
                        .apply();
                return migrated;
            }
            return clampPosYPct(p.getInt(KEY_POS_Y_PCT, DEFAULT_POS_Y_PCT));
        }
        String vert = getVertical(ctx);
        if (VERT_TOP.equals(vert)) return -35;
        if (VERT_LOW.equals(vert)) return 35;
        return DEFAULT_POS_Y_PCT;
    }

    public static int getWidthPct(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (p.contains(KEY_WIDTH_PCT)) {
            return clampWidthPct(p.getInt(KEY_WIDTH_PCT, DEFAULT_WIDTH_PCT));
        }
        String sz = getSize(ctx);
        if (SIZE_COMPACT.equals(sz)) return 26;
        if (SIZE_LARGE.equals(sz)) return 62;
        return DEFAULT_WIDTH_PCT;
    }

    public static int getHeightPct(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (p.contains(KEY_HEIGHT_PCT)) {
            return clampHeightPct(p.getInt(KEY_HEIGHT_PCT, DEFAULT_HEIGHT_PCT));
        }
        String sz = getSize(ctx);
        if (SIZE_COMPACT.equals(sz)) return 52;
        if (SIZE_LARGE.equals(sz)) return 86;
        return DEFAULT_HEIGHT_PCT;
    }

    public static int getMapZoomPct(Context ctx) {
        return Math.max(60, Math.min(220, prefs(ctx).getInt(KEY_MAP_ZOOM_PCT, DEFAULT_MAP_ZOOM_PCT)));
    }

    /** Always disabled (0 = native Zeekr svc#21 DPI 154/193). */
    public static int getClusterDpi(Context ctx) {
        return 0;
    }

    /** Opt-in 3.0:1 panoramic cluster stream (VIDEO_1280x720 + height_margin=296 -> 1280x424). */
    public static boolean isWidescreenClusterEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_WIDESCREEN_CLUSTER, false);
    }

    /** Always keep Waze mini-map active on Zeekr's instrument cluster even when no route is set. */
    public static boolean isAlwaysClusterMapEnabled(Context ctx) {
        return true;
    }

    public static int getCropFocusYPct(Context ctx) {
        return Math.max(0, Math.min(100, prefs(ctx).getInt(KEY_CROP_FOCUS_Y_PCT, DEFAULT_CROP_FOCUS_Y_PCT)));
    }

    public static int getMainPanXPct(Context ctx) {
        return clampMainPanXPct(prefs(ctx).getInt(KEY_MAIN_PAN_X_PCT, DEFAULT_MAIN_PAN_X_PCT));
    }

    public static int getOpacityPct(Context ctx) {
        return Math.max(30, Math.min(100, prefs(ctx).getInt(KEY_OPACITY_PCT, DEFAULT_OPACITY_PCT)));
    }

    public static int getNightBrightnessPct(Context ctx) {
        return Math.max(20, Math.min(100, prefs(ctx).getInt(KEY_NIGHT_PCT, DEFAULT_NIGHT_PCT)));
    }

    public static int getBlackCrush(Context ctx) {
        return Math.max(0, Math.min(100, prefs(ctx).getInt(KEY_BLACK_CRUSH, DEFAULT_BLACK_CRUSH)));
    }

    public static int getBrightnessBoostDayPct(Context ctx) {
        return clampBrightnessBoostPct(prefs(ctx).getInt(KEY_BRIGHTNESS_BOOST_DAY_PCT, DEFAULT_BRIGHTNESS_BOOST_DAY_PCT));
    }

    public static int getBrightnessBoostNightPct(Context ctx) {
        return clampBrightnessBoostPct(prefs(ctx).getInt(KEY_BRIGHTNESS_BOOST_NIGHT_PCT, DEFAULT_BRIGHTNESS_BOOST_NIGHT_PCT));
    }

    /** Backwards-compatible alias for daytime brightness boost. */
    public static int getBrightnessBoostPct(Context ctx) {
        return getBrightnessBoostDayPct(ctx);
    }

    public static int getEdgeFadePct(Context ctx) {
        return Math.max(0, Math.min(30, prefs(ctx).getInt(KEY_EDGE_FADE_PCT, DEFAULT_EDGE_FADE_PCT)));
    }

    /** Disabled: SideView blind-spot cameras now render strictly in front of the Waze HUD. */
    public static boolean isAutoFadeOnBlindSpot(Context ctx) {
        return false;
    }

    public static boolean isOnlyWhileNavigating(Context ctx) {
        return false;
    }

    public static boolean isShowArrivalPill(Context ctx) {
        return false;
    }

    public static boolean isShowCameraAlerts(Context ctx) {
        return false;
    }

    public static boolean isPreviewPills(Context ctx) {
        return false;
    }

    public static String getAuthToken(Context ctx) {
        String s = prefs(ctx).getString(KEY_AUTH_TOKEN, "");
        return s == null ? "" : s.trim();
    }

    public static void setAuthToken(Context ctx, String token) {
        prefs(ctx).edit().putString(KEY_AUTH_TOKEN, token == null ? "" : token.trim()).apply();
    }

    /** Resets granular layout & visual sliders to tuned Zeekr 7X Visible HUD (1:1) defaults. */
    public static void resetLayoutDefaults(Context ctx) {
        prefs(ctx).edit()
                .putString(KEY_CROP_PRESET, CROP_SPLIT_LEFT_RAIL)
                .putInt(KEY_POS_X_PCT, DEFAULT_POS_X_PCT)
                .putInt(KEY_POS_Y_PCT, DEFAULT_POS_Y_PCT)
                .putBoolean(KEY_POS_Y_SIGNED_V2, true)
                .putInt(KEY_WIDTH_PCT, DEFAULT_WIDTH_PCT)
                .putInt(KEY_HEIGHT_PCT, DEFAULT_HEIGHT_PCT)
                .putInt(KEY_MAP_ZOOM_PCT, DEFAULT_MAP_ZOOM_PCT)
                .putInt(KEY_CROP_FOCUS_Y_PCT, DEFAULT_CROP_FOCUS_Y_PCT)
                .putInt(KEY_MAIN_PAN_X_PCT, DEFAULT_MAIN_PAN_X_PCT)
                .putInt(KEY_OPACITY_PCT, DEFAULT_OPACITY_PCT)
                .putInt(KEY_NIGHT_PCT, DEFAULT_NIGHT_PCT)
                .putInt(KEY_BLACK_CRUSH, DEFAULT_BLACK_CRUSH)
                .putInt(KEY_BRIGHTNESS_BOOST_DAY_PCT, DEFAULT_BRIGHTNESS_BOOST_DAY_PCT)
                .putInt(KEY_BRIGHTNESS_BOOST_NIGHT_PCT, DEFAULT_BRIGHTNESS_BOOST_NIGHT_PCT)
                .putInt(KEY_EDGE_FADE_PCT, DEFAULT_EDGE_FADE_PCT)
                .apply();
    }

    /** Legacy 13-arg JSON builder overload kept for existing unit tests. */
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
        return buildConfigJson(
                enabled,
                cropPreset,
                position,
                size,
                vertical,
                DEFAULT_POS_X_PCT,
                DEFAULT_POS_Y_PCT,
                DEFAULT_WIDTH_PCT,
                DEFAULT_HEIGHT_PCT,
                DEFAULT_MAP_ZOOM_PCT,
                DEFAULT_CROP_FOCUS_Y_PCT,
                DEFAULT_MAIN_PAN_X_PCT,
                opacityPct,
                nightBrightnessPct,
                blackCrush,
                DEFAULT_BRIGHTNESS_BOOST_DAY_PCT,
                DEFAULT_BRIGHTNESS_BOOST_NIGHT_PCT,
                edgeFadePct,
                autoFadeOnBlindSpot,
                onlyWhileNavigating,
                showArrivalPill,
                showCameraAlerts,
                false
        );
    }

    /** 19-arg JSON builder overload kept for backward compatibility. */
    public static String buildConfigJson(
            boolean enabled,
            String cropPreset,
            String position,
            String size,
            String vertical,
            int posXPct,
            int posYPct,
            int widthPct,
            int heightPct,
            int cropFocusYPct,
            int opacityPct,
            int nightBrightnessPct,
            int blackCrush,
            int edgeFadePct,
            boolean autoFadeOnBlindSpot,
            boolean onlyWhileNavigating,
            boolean showArrivalPill,
            boolean showCameraAlerts,
            boolean previewPills
    ) {
        return buildConfigJson(
                enabled,
                cropPreset,
                position,
                size,
                vertical,
                posXPct,
                posYPct,
                widthPct,
                heightPct,
                DEFAULT_MAP_ZOOM_PCT,
                cropFocusYPct,
                DEFAULT_MAIN_PAN_X_PCT,
                opacityPct,
                nightBrightnessPct,
                blackCrush,
                DEFAULT_BRIGHTNESS_BOOST_DAY_PCT,
                DEFAULT_BRIGHTNESS_BOOST_NIGHT_PCT,
                edgeFadePct,
                autoFadeOnBlindSpot,
                onlyWhileNavigating,
                showArrivalPill,
                showCameraAlerts,
                previewPills
        );
    }

    /** 20-arg JSON builder overload kept for backward compatibility. */
    public static String buildConfigJson(
            boolean enabled,
            String cropPreset,
            String position,
            String size,
            String vertical,
            int posXPct,
            int posYPct,
            int widthPct,
            int heightPct,
            int mapZoomPct,
            int cropFocusYPct,
            int opacityPct,
            int nightBrightnessPct,
            int blackCrush,
            int edgeFadePct,
            boolean autoFadeOnBlindSpot,
            boolean onlyWhileNavigating,
            boolean showArrivalPill,
            boolean showCameraAlerts,
            boolean previewPills
    ) {
        return buildConfigJson(
                enabled,
                cropPreset,
                position,
                size,
                vertical,
                posXPct,
                posYPct,
                widthPct,
                heightPct,
                mapZoomPct,
                cropFocusYPct,
                DEFAULT_MAIN_PAN_X_PCT,
                opacityPct,
                nightBrightnessPct,
                blackCrush,
                DEFAULT_BRIGHTNESS_BOOST_DAY_PCT,
                DEFAULT_BRIGHTNESS_BOOST_NIGHT_PCT,
                edgeFadePct,
                autoFadeOnBlindSpot,
                onlyWhileNavigating,
                showArrivalPill,
                showCameraAlerts,
                previewPills
        );
    }

    /** 22-arg JSON builder overload kept for backward compatibility (single brightnessBoostPct -> day boost). */
    public static String buildConfigJson(
            boolean enabled,
            String cropPreset,
            String position,
            String size,
            String vertical,
            int posXPct,
            int posYPct,
            int widthPct,
            int heightPct,
            int mapZoomPct,
            int cropFocusYPct,
            int mainPanXPct,
            int opacityPct,
            int nightBrightnessPct,
            int blackCrush,
            int brightnessBoostPct,
            int edgeFadePct,
            boolean autoFadeOnBlindSpot,
            boolean onlyWhileNavigating,
            boolean showArrivalPill,
            boolean showCameraAlerts,
            boolean previewPills
    ) {
        return buildConfigJson(
                enabled,
                cropPreset,
                position,
                size,
                vertical,
                posXPct,
                posYPct,
                widthPct,
                heightPct,
                mapZoomPct,
                cropFocusYPct,
                mainPanXPct,
                opacityPct,
                nightBrightnessPct,
                blackCrush,
                brightnessBoostPct,
                DEFAULT_BRIGHTNESS_BOOST_NIGHT_PCT,
                edgeFadePct,
                autoFadeOnBlindSpot,
                onlyWhileNavigating,
                showArrivalPill,
                showCameraAlerts,
                previewPills
        );
    }

    /** Pure JSON builder matching Zeekr Shortcut Car's {@code HudNavConfig.fromJson}. */
    public static String buildConfigJson(
            boolean enabled,
            String cropPreset,
            String position,
            String size,
            String vertical,
            int posXPct,
            int posYPct,
            int widthPct,
            int heightPct,
            int mapZoomPct,
            int cropFocusYPct,
            int mainPanXPct,
            int opacityPct,
            int nightBrightnessPct,
            int blackCrush,
            int brightnessBoostDayPct,
            int brightnessBoostNightPct,
            int edgeFadePct,
            boolean autoFadeOnBlindSpot,
            boolean onlyWhileNavigating,
            boolean showArrivalPill,
            boolean showCameraAlerts,
            boolean previewPills
    ) {
        int dayBoost = clampBrightnessBoostPct(brightnessBoostDayPct);
        int nightBoost = clampBrightnessBoostPct(brightnessBoostNightPct);
        return "{"
                + "\"enabled\":" + enabled
                + ",\"cropPreset\":\"" + escapeJson(cropPreset) + "\""
                + ",\"position\":\"" + escapeJson(position) + "\""
                + ",\"size\":\"" + escapeJson(size) + "\""
                + ",\"vertical\":\"" + escapeJson(vertical) + "\""
                + ",\"posXPct\":" + clampPosXPct(posXPct)
                + ",\"posYPct\":" + clampPosYPct(posYPct)
                + ",\"widthPct\":" + clampWidthPct(widthPct)
                + ",\"heightPct\":" + clampHeightPct(heightPct)
                + ",\"mapZoomPct\":" + mapZoomPct
                + ",\"cropFocusYPct\":" + cropFocusYPct
                + ",\"mainPanXPct\":" + clampMainPanXPct(mainPanXPct)
                + ",\"opacityPct\":" + opacityPct
                + ",\"nightBrightnessPct\":" + nightBrightnessPct
                + ",\"blackCrush\":" + blackCrush
                + ",\"brightnessBoostPct\":" + dayBoost
                + ",\"brightnessBoostDayPct\":" + dayBoost
                + ",\"brightnessBoostNightPct\":" + nightBoost
                + ",\"edgeFadePct\":" + edgeFadePct
                + ",\"autoFadeOnBlindSpot\":" + autoFadeOnBlindSpot
                + ",\"onlyWhileNavigating\":" + onlyWhileNavigating
                + ",\"showArrivalPill\":" + showArrivalPill
                + ",\"showCameraAlerts\":" + showCameraAlerts
                + ",\"previewPills\":" + previewPills
                + ",\"widescreenMarginH\":" + WIDESCREEN_HEIGHT_MARGIN
                + "}";
    }

    public static String toConfigJson(Context ctx) {
        return buildConfigJson(
                isEnabled(ctx),
                getCropPreset(ctx),
                getPosition(ctx),
                getSize(ctx),
                getVertical(ctx),
                getPosXPct(ctx),
                getPosYPct(ctx),
                getWidthPct(ctx),
                getHeightPct(ctx),
                getMapZoomPct(ctx),
                getCropFocusYPct(ctx),
                getMainPanXPct(ctx),
                getOpacityPct(ctx),
                getNightBrightnessPct(ctx),
                getBlackCrush(ctx),
                getBrightnessBoostDayPct(ctx),
                getBrightnessBoostNightPct(ctx),
                getEdgeFadePct(ctx),
                false,
                false,
                false,
                false,
                false
        );
    }

    /** Immutable snapshot of geometry & visual sliders for an independent HUD mode profile. */
    public static final class ProfileValues {
        public final int posXPct;
        public final int posYPct;
        public final int widthPct;
        public final int heightPct;
        public final int mapZoomPct;
        public final int cropFocusYPct;
        public final int mainPanXPct;
        public final int opacityPct;
        public final int nightBrightnessPct;
        public final int blackCrush;
        public final int brightnessBoostDayPct;
        public final int brightnessBoostNightPct;
        public final int edgeFadePct;

        public ProfileValues(
                int posXPct,
                int posYPct,
                int widthPct,
                int heightPct,
                int mapZoomPct,
                int cropFocusYPct,
                int mainPanXPct,
                int opacityPct,
                int nightBrightnessPct,
                int blackCrush,
                int brightnessBoostDayPct,
                int brightnessBoostNightPct,
                int edgeFadePct
        ) {
            this.posXPct = clampPosXPct(posXPct);
            this.posYPct = clampPosYPct(posYPct);
            this.widthPct = clampWidthPct(widthPct);
            this.heightPct = clampHeightPct(heightPct);
            this.mapZoomPct = Math.max(60, Math.min(220, mapZoomPct));
            this.cropFocusYPct = Math.max(0, Math.min(100, cropFocusYPct));
            this.mainPanXPct = clampMainPanXPct(mainPanXPct);
            this.opacityPct = Math.max(30, Math.min(100, opacityPct));
            this.nightBrightnessPct = Math.max(20, Math.min(100, nightBrightnessPct));
            this.blackCrush = Math.max(0, Math.min(100, blackCrush));
            this.brightnessBoostDayPct = clampBrightnessBoostPct(brightnessBoostDayPct);
            this.brightnessBoostNightPct = clampBrightnessBoostPct(brightnessBoostNightPct);
            this.edgeFadePct = Math.max(0, Math.min(30, edgeFadePct));
        }
    }

    public static String normalizeProfile(String profile) {
        return PROFILE_MIRROR_HUD.equalsIgnoreCase(profile) ? PROFILE_MIRROR_HUD : PROFILE_BT_HUD;
    }

    public static String getActiveProfile(Context ctx) {
        return normalizeProfile(prefs(ctx).getString(KEY_ACTIVE_PROFILE, PROFILE_BT_HUD));
    }

    public static void setActiveProfile(Context ctx, String profile) {
        prefs(ctx).edit().putString(KEY_ACTIVE_PROFILE, normalizeProfile(profile)).apply();
    }

    /** Returns the tuned Zeekr 7X factory baseline for BT HUD (Radxa) or Mirror HUD. */
    public static ProfileValues defaultsForProfile(String profile) {
        if (PROFILE_MIRROR_HUD.equalsIgnoreCase(profile)) {
            return new ProfileValues(
                    50, -23, 91, 70, 97, 100, 50,
                    100, 100, 19, 100, 158, 0
            );
        }
        return new ProfileValues(
                50, -27, 100, 100, 100, 72, 50,
                100, 100, 38, 100, 109, 0
        );
    }

    private static String pKey(String profile, String baseKey) {
        return baseKey + "__" + normalizeProfile(profile);
    }

    public static ProfileValues loadProfile(Context ctx, String profile) {
        String p = normalizeProfile(profile);
        ProfileValues d = defaultsForProfile(p);
        SharedPreferences sp = prefs(ctx);
        return new ProfileValues(
                sp.getInt(pKey(p, KEY_POS_X_PCT), d.posXPct),
                sp.getInt(pKey(p, KEY_POS_Y_PCT), d.posYPct),
                sp.getInt(pKey(p, KEY_WIDTH_PCT), d.widthPct),
                sp.getInt(pKey(p, KEY_HEIGHT_PCT), d.heightPct),
                sp.getInt(pKey(p, KEY_MAP_ZOOM_PCT), d.mapZoomPct),
                sp.getInt(pKey(p, KEY_CROP_FOCUS_Y_PCT), d.cropFocusYPct),
                sp.getInt(pKey(p, KEY_MAIN_PAN_X_PCT), d.mainPanXPct),
                sp.getInt(pKey(p, KEY_OPACITY_PCT), d.opacityPct),
                sp.getInt(pKey(p, KEY_NIGHT_PCT), d.nightBrightnessPct),
                sp.getInt(pKey(p, KEY_BLACK_CRUSH), d.blackCrush),
                sp.getInt(pKey(p, KEY_BRIGHTNESS_BOOST_DAY_PCT), d.brightnessBoostDayPct),
                sp.getInt(pKey(p, KEY_BRIGHTNESS_BOOST_NIGHT_PCT), d.brightnessBoostNightPct),
                sp.getInt(pKey(p, KEY_EDGE_FADE_PCT), d.edgeFadePct)
        );
    }

    public static void saveProfile(Context ctx, String profile, ProfileValues v) {
        if (v == null) return;
        String p = normalizeProfile(profile);
        prefs(ctx).edit()
                .putInt(pKey(p, KEY_POS_X_PCT), v.posXPct)
                .putInt(pKey(p, KEY_POS_Y_PCT), v.posYPct)
                .putInt(pKey(p, KEY_WIDTH_PCT), v.widthPct)
                .putInt(pKey(p, KEY_HEIGHT_PCT), v.heightPct)
                .putInt(pKey(p, KEY_MAP_ZOOM_PCT), v.mapZoomPct)
                .putInt(pKey(p, KEY_CROP_FOCUS_Y_PCT), v.cropFocusYPct)
                .putInt(pKey(p, KEY_MAIN_PAN_X_PCT), v.mainPanXPct)
                .putInt(pKey(p, KEY_OPACITY_PCT), v.opacityPct)
                .putInt(pKey(p, KEY_NIGHT_PCT), v.nightBrightnessPct)
                .putInt(pKey(p, KEY_BLACK_CRUSH), v.blackCrush)
                .putInt(pKey(p, KEY_BRIGHTNESS_BOOST_DAY_PCT), v.brightnessBoostDayPct)
                .putInt(pKey(p, KEY_BRIGHTNESS_BOOST_NIGHT_PCT), v.brightnessBoostNightPct)
                .putInt(pKey(p, KEY_EDGE_FADE_PCT), v.edgeFadePct)
                .apply();
    }

    public static ProfileValues resetProfileDefaults(Context ctx, String profile) {
        ProfileValues d = defaultsForProfile(profile);
        saveProfile(ctx, profile, d);
        return d;
    }

    /** Builds a profile-tagged {@code hud_cfg} JSON payload routed independently on zeekr-shortcut-car. */
    public static String toConfigJsonForProfile(Context ctx, String profile) {
        String p = normalizeProfile(profile);
        ProfileValues v = loadProfile(ctx, p);
        String base = buildConfigJson(
                isEnabled(ctx),
                getCropPreset(ctx),
                getPosition(ctx),
                getSize(ctx),
                getVertical(ctx),
                v.posXPct,
                v.posYPct,
                v.widthPct,
                v.heightPct,
                v.mapZoomPct,
                v.cropFocusYPct,
                v.mainPanXPct,
                v.opacityPct,
                v.nightBrightnessPct,
                v.blackCrush,
                v.brightnessBoostDayPct,
                v.brightnessBoostNightPct,
                v.edgeFadePct,
                false,
                false,
                false,
                false,
                false
        );
        // Inject "profile":"bt_hud"|"mirror_hud" cleanly before the closing brace
        if (base.endsWith("}")) {
            return base.substring(0, base.length() - 1) + ",\"profile\":\"" + p + "\"}";
        }
        return base;
    }

    static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
