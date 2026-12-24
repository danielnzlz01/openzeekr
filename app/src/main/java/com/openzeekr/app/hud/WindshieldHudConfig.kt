package com.openzeekr.app.hud

import android.content.Context
import android.content.SharedPreferences
import kotlin.math.roundToInt

/**
 * Isolated preferences and `hud_cfg` JSON serializer for Windshield AR-HUD (Radxa BT HUD &
 * Mirror HUD) on Zeekr 7X Display 3 (`1440×480`).
 *
 * Keeps the existing `"AA_SETTINGS"` SharedPreferences store and per-profile key suffixes so
 * existing tuned BT HUD & Mirror HUD presets migrate seamlessly with zero data loss.
 * JSON keys match `com.kooo.evcam.hudnav.HudNavConfig` and `RadxaHudClient` in `zeekr-shortcut-car`.
 */
object WindshieldHudConfig {

    const val PREFS = "AA_SETTINGS"

    const val KEY_POS_X_PCT = "aa_whud_pos_x_pct"
    const val KEY_POS_Y_PCT = "aa_whud_pos_y_pct"
    const val KEY_POS_Y_SIGNED_V2 = "aa_whud_pos_y_signed_v2"
    const val KEY_WIDTH_PCT = "aa_whud_width_pct"
    const val KEY_HEIGHT_PCT = "aa_whud_height_pct"
    const val KEY_MAP_ZOOM_PCT = "aa_whud_map_zoom_pct"
    const val KEY_CROP_FOCUS_Y_PCT = "aa_whud_crop_focus_y_pct"
    const val KEY_OPACITY_PCT = "aa_whud_opacity_pct"
    const val KEY_NIGHT_PCT = "aa_whud_night_pct"
    const val KEY_BLACK_CRUSH = "aa_whud_black_crush"
    const val KEY_BRIGHTNESS_BOOST_DAY_PCT = "aa_whud_brightness_boost_pct"
    const val KEY_BRIGHTNESS_BOOST_NIGHT_PCT = "aa_whud_brightness_boost_night_pct"
    const val KEY_EDGE_FADE_PCT = "aa_whud_edge_fade_pct"
    const val KEY_ACTIVE_PROFILE = "aa_whud_active_profile"

    const val KEY_RADXA_CODEC = "radxa_hud_codec"
    const val KEY_RADXA_BITRATE_KBPS = "radxa_hud_bitrate_kbps"

    const val PROFILE_BT_HUD = "bt_hud"
    const val PROFILE_MIRROR_HUD = "mirror_hud"

    const val RADXA_CODEC_JPEG = "jpeg"
    const val RADXA_CODEC_H264 = "h264"
    const val RADXA_BITRATE_MIN_KBPS = 150
    const val RADXA_BITRATE_MAX_KBPS = 750
    const val RADXA_BITRATE_STEP_KBPS = 50
    const val RADXA_BITRATE_DEFAULT_KBPS = 350

    data class ProfileValues(
        val posXPct: Int,
        val posYPct: Int,
        val widthPct: Int,
        val heightPct: Int,
        val mapZoomPct: Int,
        val cropFocusYPct: Int,
        val opacityPct: Int,
        val nightBrightnessPct: Int,
        val blackCrush: Int,
        val brightnessBoostDayPct: Int,
        val brightnessBoostNightPct: Int,
        val edgeFadePct: Int,
    ) {
        fun clamped(): ProfileValues = ProfileValues(
            posXPct = clampPosXPct(posXPct),
            posYPct = clampPosYPct(posYPct),
            widthPct = clampWidthPct(widthPct),
            heightPct = clampHeightPct(heightPct),
            mapZoomPct = mapZoomPct.coerceIn(60, 220),
            cropFocusYPct = cropFocusYPct.coerceIn(0, 100),
            opacityPct = opacityPct.coerceIn(30, 100),
            nightBrightnessPct = nightBrightnessPct.coerceIn(20, 100),
            blackCrush = blackCrush.coerceIn(0, 100),
            brightnessBoostDayPct = clampBrightnessBoostPct(brightnessBoostDayPct),
            brightnessBoostNightPct = clampBrightnessBoostPct(brightnessBoostNightPct),
            edgeFadePct = edgeFadePct.coerceIn(0, 30),
        )
    }

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun clampPosXPct(v: Int): Int = v.coerceIn(0, 100)
    fun clampPosYPct(v: Int): Int = v.coerceIn(-100, 100)
    fun clampWidthPct(v: Int): Int = v.coerceIn(20, 100)
    fun clampHeightPct(v: Int): Int = v.coerceIn(30, 100)
    fun clampBrightnessBoostPct(v: Int): Int = v.coerceIn(100, 180)

    fun normalizeProfile(profile: String?): String =
        if (PROFILE_MIRROR_HUD.equals(profile, ignoreCase = true)) PROFILE_MIRROR_HUD else PROFILE_BT_HUD

    fun sanitizeRadxaCodec(codec: String?): String =
        if (RADXA_CODEC_JPEG.equals(codec?.trim(), ignoreCase = true)) RADXA_CODEC_JPEG else RADXA_CODEC_H264

    fun snapRadxaBitrateKbps(kbps: Int): Int {
        val clamped = kbps.coerceIn(RADXA_BITRATE_MIN_KBPS, RADXA_BITRATE_MAX_KBPS)
        val steps = ((clamped - RADXA_BITRATE_MIN_KBPS) / RADXA_BITRATE_STEP_KBPS.toFloat()).roundToInt()
        return (RADXA_BITRATE_MIN_KBPS + steps * RADXA_BITRATE_STEP_KBPS)
            .coerceIn(RADXA_BITRATE_MIN_KBPS, RADXA_BITRATE_MAX_KBPS)
    }

    fun getActiveProfile(ctx: Context): String =
        normalizeProfile(prefs(ctx).getString(KEY_ACTIVE_PROFILE, PROFILE_BT_HUD))

    fun setActiveProfile(ctx: Context, profile: String) {
        prefs(ctx).edit().putString(KEY_ACTIVE_PROFILE, normalizeProfile(profile)).apply()
    }

    fun getRadxaCodec(ctx: Context): String =
        sanitizeRadxaCodec(prefs(ctx).getString(KEY_RADXA_CODEC, RADXA_CODEC_H264))

    fun setRadxaCodec(ctx: Context, codec: String) {
        prefs(ctx).edit().putString(KEY_RADXA_CODEC, sanitizeRadxaCodec(codec)).apply()
    }

    fun getRadxaBitrateKbps(ctx: Context): Int =
        snapRadxaBitrateKbps(prefs(ctx).getInt(KEY_RADXA_BITRATE_KBPS, RADXA_BITRATE_DEFAULT_KBPS))

    fun setRadxaBitrateKbps(ctx: Context, kbps: Int) {
        prefs(ctx).edit().putInt(KEY_RADXA_BITRATE_KBPS, snapRadxaBitrateKbps(kbps)).apply()
    }

    /** Tuned Zeekr 7X factory baseline for BT HUD (Radxa) or Mirror HUD. */
    fun defaultsForProfile(profile: String?): ProfileValues =
        if (PROFILE_MIRROR_HUD.equals(profile, ignoreCase = true)) {
            ProfileValues(
                posXPct = 50,
                posYPct = -23,
                widthPct = 91,
                heightPct = 70,
                mapZoomPct = 97,
                cropFocusYPct = 100,
                opacityPct = 100,
                nightBrightnessPct = 100,
                blackCrush = 19,
                brightnessBoostDayPct = 100,
                brightnessBoostNightPct = 158,
                edgeFadePct = 0,
            )
        } else {
            ProfileValues(
                posXPct = 50,
                posYPct = -27,
                widthPct = 100,
                heightPct = 100,
                mapZoomPct = 100,
                cropFocusYPct = 72,
                opacityPct = 100,
                nightBrightnessPct = 100,
                blackCrush = 38,
                brightnessBoostDayPct = 100,
                brightnessBoostNightPct = 109,
                edgeFadePct = 0,
            )
        }

    private fun pKey(profile: String, baseKey: String): String = "${baseKey}__${normalizeProfile(profile)}"

    fun loadProfile(ctx: Context, profile: String): ProfileValues {
        val p = normalizeProfile(profile)
        val d = defaultsForProfile(p)
        val sp = prefs(ctx)
        return ProfileValues(
            posXPct = sp.getInt(pKey(p, KEY_POS_X_PCT), d.posXPct),
            posYPct = sp.getInt(pKey(p, KEY_POS_Y_PCT), d.posYPct),
            widthPct = sp.getInt(pKey(p, KEY_WIDTH_PCT), d.widthPct),
            heightPct = sp.getInt(pKey(p, KEY_HEIGHT_PCT), d.heightPct),
            mapZoomPct = sp.getInt(pKey(p, KEY_MAP_ZOOM_PCT), d.mapZoomPct),
            cropFocusYPct = sp.getInt(pKey(p, KEY_CROP_FOCUS_Y_PCT), d.cropFocusYPct),
            opacityPct = sp.getInt(pKey(p, KEY_OPACITY_PCT), d.opacityPct),
            nightBrightnessPct = sp.getInt(pKey(p, KEY_NIGHT_PCT), d.nightBrightnessPct),
            blackCrush = sp.getInt(pKey(p, KEY_BLACK_CRUSH), d.blackCrush),
            brightnessBoostDayPct = sp.getInt(pKey(p, KEY_BRIGHTNESS_BOOST_DAY_PCT), d.brightnessBoostDayPct),
            brightnessBoostNightPct = sp.getInt(pKey(p, KEY_BRIGHTNESS_BOOST_NIGHT_PCT), d.brightnessBoostNightPct),
            edgeFadePct = sp.getInt(pKey(p, KEY_EDGE_FADE_PCT), d.edgeFadePct),
        ).clamped()
    }

    fun saveProfile(ctx: Context, profile: String, values: ProfileValues) {
        val p = normalizeProfile(profile)
        val v = values.clamped()
        prefs(ctx).edit()
            .putInt(pKey(p, KEY_POS_X_PCT), v.posXPct)
            .putInt(pKey(p, KEY_POS_Y_PCT), v.posYPct)
            .putBoolean(KEY_POS_Y_SIGNED_V2, true)
            .putInt(pKey(p, KEY_WIDTH_PCT), v.widthPct)
            .putInt(pKey(p, KEY_HEIGHT_PCT), v.heightPct)
            .putInt(pKey(p, KEY_MAP_ZOOM_PCT), v.mapZoomPct)
            .putInt(pKey(p, KEY_CROP_FOCUS_Y_PCT), v.cropFocusYPct)
            .putInt(pKey(p, KEY_OPACITY_PCT), v.opacityPct)
            .putInt(pKey(p, KEY_NIGHT_PCT), v.nightBrightnessPct)
            .putInt(pKey(p, KEY_BLACK_CRUSH), v.blackCrush)
            .putInt(pKey(p, KEY_BRIGHTNESS_BOOST_DAY_PCT), v.brightnessBoostDayPct)
            .putInt(pKey(p, KEY_BRIGHTNESS_BOOST_NIGHT_PCT), v.brightnessBoostNightPct)
            .putInt(pKey(p, KEY_EDGE_FADE_PCT), v.edgeFadePct)
            .apply()
    }

    fun resetProfileDefaults(ctx: Context, profile: String): ProfileValues {
        val d = defaultsForProfile(profile)
        saveProfile(ctx, profile, d)
        return d
    }

    /** Pure `hud_cfg` JSON builder matching Zeekr Shortcut Car's `HudNavConfig.fromJson`. */
    fun buildConfigJson(
        profile: String,
        values: ProfileValues,
        radxaCodec: String? = null,
        radxaBitrateKbps: Int? = null,
    ): String {
        val p = normalizeProfile(profile)
        val v = values.clamped()
        val sb = StringBuilder(384)
        sb.append('{')
            .append("\"enabled\":true")
            .append(",\"profile\":\"").append(p).append('"')
            .append(",\"posXPct\":").append(v.posXPct)
            .append(",\"posYPct\":").append(v.posYPct)
            .append(",\"widthPct\":").append(v.widthPct)
            .append(",\"heightPct\":").append(v.heightPct)
            .append(",\"mapZoomPct\":").append(v.mapZoomPct)
            .append(",\"cropFocusYPct\":").append(v.cropFocusYPct)
            .append(",\"opacityPct\":").append(v.opacityPct)
            .append(",\"nightBrightnessPct\":").append(v.nightBrightnessPct)
            .append(",\"blackCrush\":").append(v.blackCrush)
            .append(",\"brightnessBoostPct\":").append(v.brightnessBoostDayPct)
            .append(",\"brightnessBoostDayPct\":").append(v.brightnessBoostDayPct)
            .append(",\"brightnessBoostNightPct\":").append(v.brightnessBoostNightPct)
            .append(",\"edgeFadePct\":").append(v.edgeFadePct)
            .append(",\"autoFadeOnBlindSpot\":false")
        if (p == PROFILE_BT_HUD) {
            val codec = sanitizeRadxaCodec(radxaCodec)
            val kbps = snapRadxaBitrateKbps(radxaBitrateKbps ?: RADXA_BITRATE_DEFAULT_KBPS)
            sb.append(",\"radxaCodec\":\"").append(codec).append('"')
                .append(",\"radxaBitrateKbps\":").append(kbps)
        }
        sb.append('}')
        return sb.toString()
    }

    /** Builds a profile-tagged `hud_cfg` JSON payload routed independently on `zeekr-shortcut-car`. */
    fun toConfigJsonForProfile(ctx: Context, profile: String): String {
        val p = normalizeProfile(profile)
        val v = loadProfile(ctx, p)
        return if (p == PROFILE_BT_HUD) {
            buildConfigJson(p, v, getRadxaCodec(ctx), getRadxaBitrateKbps(ctx))
        } else {
            buildConfigJson(p, v)
        }
    }
}
