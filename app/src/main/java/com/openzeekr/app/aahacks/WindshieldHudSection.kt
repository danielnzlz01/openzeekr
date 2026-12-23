package com.openzeekr.app.aahacks

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.R
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.ui.CockpitCard
import com.openzeekr.app.ui.SectionHeader
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.StudioCardTitle
import com.openzeekr.app.ui.StudioDivider
import com.openzeekr.app.ui.StudioPill
import com.openzeekr.app.ui.StudioSwitchRow
import com.openzeekr.app.ui.brandSwitchColors
import com.openzeekr.app.ui.theme.Brand
import io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig
import io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private enum class HudRemoteSyncState {
    IDLE,
    SYNCING,
    SYNCED_BT,
    SYNCED_NTFY,
    FAILED,
}

/**
 * Dual-theme (Studio & Classic) Phase E Windshield AR-HUD ("Dream Setup") control card.
 * Projects Waze Always-Dark live map + Arrival SoC % / ETA + Mexico Fotocívicas / Police pills
 * over the car's 5 GHz AA Wi-Fi link onto Zeekr 7X Display 3 (`1440x480`) via Zeekr Shortcut Car.
 * Every slider and toggle persists to `AA_SETTINGS` and pushes a live `TYPE_CONFIG` update (plus
 * local BT RFCOMM -> automatic `ntfy` fallback `hud_cfg` when AA TCP is idle so Experimental HUD
 * Screen Mirror stays live).
 */
@Composable
fun WindshieldHudSection(
    modifier: Modifier = Modifier,
    aaEnhancementEnabled: Boolean = true,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember(ctx) { ctx.getSharedPreferences(WindshieldHudConfig.PREFS, Context.MODE_PRIVATE) }

    var enabled by remember { mutableStateOf(WindshieldHudConfig.isEnabled(ctx)) }
    var activeProfile by remember { mutableStateOf(WindshieldHudConfig.getActiveProfile(ctx)) }
    val initProfile = remember(ctx, activeProfile) { WindshieldHudConfig.loadProfile(ctx, activeProfile) }
    var posXPct by remember { mutableIntStateOf(initProfile.posXPct) }
    var posYPct by remember { mutableIntStateOf(initProfile.posYPct) }
    var widthPct by remember { mutableIntStateOf(initProfile.widthPct) }
    var heightPct by remember { mutableIntStateOf(initProfile.heightPct) }
    var mapZoomPct by remember { mutableIntStateOf(initProfile.mapZoomPct) }
    var widescreenCluster by remember { mutableStateOf(WindshieldHudConfig.isWidescreenClusterEnabled(ctx)) }
    var cropFocusYPct by remember { mutableIntStateOf(initProfile.cropFocusYPct) }
    var mainPanXPct by remember { mutableIntStateOf(initProfile.mainPanXPct) }
    var opacityPct by remember { mutableIntStateOf(initProfile.opacityPct) }
    var nightPct by remember { mutableIntStateOf(initProfile.nightBrightnessPct) }
    var blackCrush by remember { mutableIntStateOf(initProfile.blackCrush) }
    var brightnessBoostDayPct by remember { mutableIntStateOf(initProfile.brightnessBoostDayPct) }
    var brightnessBoostNightPct by remember { mutableIntStateOf(initProfile.brightnessBoostNightPct) }
    var edgeFadePct by remember { mutableIntStateOf(initProfile.edgeFadePct) }

    fun loadProfileIntoState(profile: String) {
        val norm = WindshieldHudConfig.normalizeProfile(profile)
        activeProfile = norm
        WindshieldHudConfig.setActiveProfile(ctx, norm)
        val v = WindshieldHudConfig.loadProfile(ctx, norm)
        posXPct = v.posXPct
        posYPct = v.posYPct
        widthPct = v.widthPct
        heightPct = v.heightPct
        mapZoomPct = v.mapZoomPct
        cropFocusYPct = v.cropFocusYPct
        mainPanXPct = v.mainPanXPct
        opacityPct = v.opacityPct
        nightPct = v.nightBrightnessPct
        blackCrush = v.blackCrush
        brightnessBoostDayPct = v.brightnessBoostDayPct
        brightnessBoostNightPct = v.brightnessBoostNightPct
        edgeFadePct = v.edgeFadePct
    }

    fun persistCurrentSlidersToActiveProfile() {
        val snap = WindshieldHudConfig.ProfileValues(
            posXPct,
            posYPct,
            widthPct,
            heightPct,
            mapZoomPct,
            cropFocusYPct,
            mainPanXPct,
            opacityPct,
            nightPct,
            blackCrush,
            brightnessBoostDayPct,
            brightnessBoostNightPct,
            edgeFadePct,
        )
        WindshieldHudConfig.saveProfile(ctx, activeProfile, snap)
    }

    var hasToken by remember { mutableStateOf(AaHacksBridge.syncWindshieldAuthToken(ctx)) }
    var statusCode by remember { mutableStateOf(WindshieldHudStreamer.getStatusCode()) }
    var statusSource by remember { mutableStateOf(WindshieldHudStreamer.getStatusSource()) }
    var syncState by remember { mutableStateOf(HudRemoteSyncState.IDLE) }
    val lastPushAtMs = remember { longArrayOf(0L) }
    val btPushJob = remember { arrayOfNulls<Job>(1) }

    LaunchedEffect(enabled, aaEnhancementEnabled) {
        hasToken = AaHacksBridge.syncWindshieldAuthToken(ctx)
        while (true) {
            statusCode = WindshieldHudStreamer.getStatusCode()
            statusSource = WindshieldHudStreamer.getStatusSource()
            delay(2000L)
        }
    }

    fun pushHudConfigToCarIfIdle(
        overrideConfigJson: String? = null,
        immediate: Boolean = false,
    ) {
        if (!immediate && WindshieldHudStreamer.getStatusCode() == WindshieldHudStreamer.STATUS_STREAMING) return
        val ntfyCfg = SentryNtfyStore.get(ctx).current()
        val topic = ntfyCfg.topic
        if (!SentryNtfyStore.isValidTopic(topic)) {
            syncState = HudRemoteSyncState.FAILED
            return
        }
        val cfgJson = overrideConfigJson ?: WindshieldHudConfig.toConfigJsonForProfile(ctx, activeProfile)
        btPushJob[0]?.cancel()
        btPushJob[0] = scope.launch(Dispatchers.IO) {
            if (!immediate) delay(160L)
            syncState = HudRemoteSyncState.SYNCING
            if (immediate) {
                CarBtBridgeClient.resetFailureCooldown()
            }
            val btOk = CarBtBridgeClient.sendHudConfig(ctx, topic, cfgJson)
            if (btOk) {
                syncState = HudRemoteSyncState.SYNCED_BT
                return@launch
            }
            val ntfyOk = SentryNtfyClient.publishHudConfig(
                serverUrl = ntfyCfg.serverUrl,
                topic = topic,
                hudConfigJson = cfgJson,
            ).isSuccess
            syncState = if (ntfyOk) HudRemoteSyncState.SYNCED_NTFY else HudRemoteSyncState.FAILED
        }
    }

    fun applyAndPushImmediate(edit: android.content.SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply(edit).apply()
        persistCurrentSlidersToActiveProfile()
        lastPushAtMs[0] = android.os.SystemClock.elapsedRealtime()
        WindshieldHudStreamer.pushLiveConfig(ctx)
        pushHudConfigToCarIfIdle()
    }

    fun applyAndPushThrottled(edit: android.content.SharedPreferences.Editor.() -> Unit) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastPushAtMs[0] >= 100L) {
            lastPushAtMs[0] = now
            prefs.edit().apply(edit).apply()
            persistCurrentSlidersToActiveProfile()
            WindshieldHudStreamer.pushLiveConfig(ctx)
        }
    }

    val (pillLabel, pillColor) = when {
        !aaEnhancementEnabled -> if (!hasToken) {
            stringResource(R.string.whud_status_no_token) to Brand.energy
        } else {
            stringResource(R.string.whud_status_bt_mirror) to Brand.accent
        }
        !enabled -> stringResource(R.string.whud_status_off) to Brand.muted
        !hasToken || statusCode == WindshieldHudStreamer.STATUS_NO_TOKEN ->
            stringResource(R.string.whud_status_no_token) to Brand.energy
        statusCode == WindshieldHudStreamer.STATUS_STREAMING -> {
            val detail = if (statusSource.isNotBlank()) " · $statusSource" else ""
            (stringResource(R.string.whud_status_streaming) + detail) to Brand.good
        }
        statusCode == WindshieldHudStreamer.STATUS_CONNECTING ->
            stringResource(R.string.whud_status_connecting) to Brand.accent
        else -> stringResource(R.string.whud_status_waiting_aa) to Brand.muted
    }

    val showControls = enabled || !aaEnhancementEnabled

    val content: @Composable () -> Unit = {
        if (aaEnhancementEnabled) {
            WhudSwitchRow(
                title = stringResource(R.string.whud_enable_title),
                subtitle = stringResource(R.string.whud_enable_sub),
                checked = enabled,
                onCheckedChange = { on ->
                    enabled = on
                    if (on) {
                        hasToken = AaHacksBridge.syncWindshieldAuthToken(ctx)
                    }
                    applyAndPushImmediate { putBoolean(WindshieldHudConfig.KEY_ENABLED, on) }
                },
            )
        }

        if (showControls) {
            if (!hasToken) {
                Text(
                    text = stringResource(R.string.whud_no_token_hint),
                    fontSize = 11.5.sp,
                    color = Brand.energy,
                    fontWeight = FontWeight.Medium,
                )
            }

            if (Brand.isStudio && aaEnhancementEnabled) StudioDivider()

            // Independent auto-loading car preset profile selector (BT HUD vs Mirror HUD)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                WhudPresetChip(
                    label = stringResource(R.string.whud_profile_bt_hud),
                    selected = activeProfile == WindshieldHudConfig.PROFILE_BT_HUD,
                    modifier = Modifier.weight(1f),
                    onClick = { loadProfileIntoState(WindshieldHudConfig.PROFILE_BT_HUD) },
                )
                WhudPresetChip(
                    label = stringResource(R.string.whud_profile_mirror_hud),
                    selected = activeProfile == WindshieldHudConfig.PROFILE_MIRROR_HUD,
                    modifier = Modifier.weight(1f),
                    onClick = { loadProfileIntoState(WindshieldHudConfig.PROFILE_MIRROR_HUD) },
                )
            }

            val posYStr = "${if (posYPct > 0) "+" else ""}$posYPct%"
            val geomSummary = stringResource(
                R.string.whud_geom_drawer_summary_fmt,
                posXPct,
                posYStr,
                widthPct,
                heightPct,
                mapZoomPct,
            )
            com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_AA_WHUD_GEOM,
                title = stringResource(R.string.whud_geom_drawer_title),
                summary = geomSummary,
                defaultExpanded = false,
            ) {
                if (aaEnhancementEnabled) {
                    WhudSwitchRow(
                        title = stringResource(R.string.whud_widescreen_title),
                        subtitle = stringResource(R.string.whud_widescreen_sub),
                        checked = widescreenCluster,
                        onCheckedChange = { on ->
                            widescreenCluster = on
                            prefs.edit().putBoolean(WindshieldHudConfig.KEY_WIDESCREEN_CLUSTER, on).apply()
                        },
                    )
                }

                // Quick 1-tap Display 3 visible-glass 1:1 geometry presets (applies to active HUD profile)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val visibleActive = posXPct == 50 && posYPct == 0 && widthPct == 100 &&
                        heightPct == 100 && mapZoomPct == 100 && cropFocusYPct == 72
                    val compactActive = posXPct == 50 && posYPct == -30 && widthPct == 100 &&
                        heightPct == 70 && mapZoomPct == 100 && cropFocusYPct == 72
                    WhudPresetChip(
                        label = stringResource(R.string.whud_preset_full_hud),
                        selected = visibleActive,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            posXPct = 50
                            posYPct = 0
                            widthPct = 100
                            heightPct = 100
                            mapZoomPct = 100
                            cropFocusYPct = 72
                            applyAndPushImmediate {
                                putInt(WindshieldHudConfig.KEY_POS_X_PCT, 50)
                                putInt(WindshieldHudConfig.KEY_POS_Y_PCT, 0)
                                putBoolean(WindshieldHudConfig.KEY_POS_Y_SIGNED_V2, true)
                                putInt(WindshieldHudConfig.KEY_WIDTH_PCT, 100)
                                putInt(WindshieldHudConfig.KEY_HEIGHT_PCT, 100)
                                putInt(WindshieldHudConfig.KEY_MAP_ZOOM_PCT, 100)
                                putInt(WindshieldHudConfig.KEY_CROP_FOCUS_Y_PCT, 72)
                            }
                        },
                    )
                    WhudPresetChip(
                        label = stringResource(R.string.whud_preset_top_strip),
                        selected = compactActive,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            posXPct = 50
                            posYPct = -30
                            widthPct = 100
                            heightPct = 70
                            mapZoomPct = 100
                            cropFocusYPct = 72
                            applyAndPushImmediate {
                                putInt(WindshieldHudConfig.KEY_POS_X_PCT, 50)
                                putInt(WindshieldHudConfig.KEY_POS_Y_PCT, -30)
                                putBoolean(WindshieldHudConfig.KEY_POS_Y_SIGNED_V2, true)
                                putInt(WindshieldHudConfig.KEY_WIDTH_PCT, 100)
                                putInt(WindshieldHudConfig.KEY_HEIGHT_PCT, 70)
                                putInt(WindshieldHudConfig.KEY_MAP_ZOOM_PCT, 100)
                                putInt(WindshieldHudConfig.KEY_CROP_FOCUS_Y_PCT, 72)
                            }
                        },
                    )
                }

                // Position (X/Y), HUD size, zoom & vertical focus (works over BT for Radxa HUD, Mirror & AA)
                WhudSliderRow(
                    label = stringResource(R.string.whud_pos_x_label),
                    value = posXPct,
                    range = 0..100,
                    valueText = "$posXPct%",
                    onValueChange = { v ->
                        if (v != posXPct) {
                            posXPct = v
                            applyAndPushThrottled { putInt(WindshieldHudConfig.KEY_POS_X_PCT, v) }
                        }
                    },
                    onValueChangeFinished = {
                        applyAndPushImmediate { putInt(WindshieldHudConfig.KEY_POS_X_PCT, posXPct) }
                    },
                )
                WhudSliderRow(
                    label = stringResource(R.string.whud_pos_y_label),
                    value = posYPct,
                    range = -100..100,
                    valueText = posYStr,
                    onValueChange = { v ->
                        if (v != posYPct) {
                            posYPct = v
                            applyAndPushThrottled {
                                putInt(WindshieldHudConfig.KEY_POS_Y_PCT, v)
                                putBoolean(WindshieldHudConfig.KEY_POS_Y_SIGNED_V2, true)
                            }
                        }
                    },
                    onValueChangeFinished = {
                        applyAndPushImmediate {
                            putInt(WindshieldHudConfig.KEY_POS_Y_PCT, posYPct)
                            putBoolean(WindshieldHudConfig.KEY_POS_Y_SIGNED_V2, true)
                        }
                    },
                )
                WhudSliderRow(
                    label = stringResource(R.string.whud_width_label),
                    value = widthPct,
                    range = 20..100,
                    valueText = "$widthPct%",
                    onValueChange = { v ->
                        if (v != widthPct) {
                            widthPct = v
                            applyAndPushThrottled { putInt(WindshieldHudConfig.KEY_WIDTH_PCT, v) }
                        }
                    },
                    onValueChangeFinished = {
                        applyAndPushImmediate { putInt(WindshieldHudConfig.KEY_WIDTH_PCT, widthPct) }
                    },
                )
                WhudSliderRow(
                    label = stringResource(R.string.whud_height_label),
                    value = heightPct,
                    range = 30..100,
                    valueText = "$heightPct%",
                    onValueChange = { v ->
                        if (v != heightPct) {
                            heightPct = v
                            applyAndPushThrottled { putInt(WindshieldHudConfig.KEY_HEIGHT_PCT, v) }
                        }
                    },
                    onValueChangeFinished = {
                        applyAndPushImmediate { putInt(WindshieldHudConfig.KEY_HEIGHT_PCT, heightPct) }
                    },
                )
                WhudSliderRow(
                    label = stringResource(R.string.whud_zoom_label),
                    value = mapZoomPct,
                    range = 60..220,
                    valueText = "$mapZoomPct%",
                    onValueChange = { v ->
                        if (v != mapZoomPct) {
                            mapZoomPct = v
                            applyAndPushThrottled { putInt(WindshieldHudConfig.KEY_MAP_ZOOM_PCT, v) }
                        }
                    },
                    onValueChangeFinished = {
                        applyAndPushImmediate { putInt(WindshieldHudConfig.KEY_MAP_ZOOM_PCT, mapZoomPct) }
                    },
                )
                WhudSliderRow(
                    label = stringResource(R.string.whud_crop_focus_label),
                    value = cropFocusYPct,
                    range = 0..100,
                    valueText = "$cropFocusYPct%",
                    onValueChange = { v ->
                        if (v != cropFocusYPct) {
                            cropFocusYPct = v
                            applyAndPushThrottled { putInt(WindshieldHudConfig.KEY_CROP_FOCUS_Y_PCT, v) }
                        }
                    },
                    onValueChangeFinished = {
                        applyAndPushImmediate { putInt(WindshieldHudConfig.KEY_CROP_FOCUS_Y_PCT, cropFocusYPct) }
                    },
                )
                if (aaEnhancementEnabled) {
                    WhudSliderRow(
                        label = stringResource(R.string.whud_main_pan_x_label),
                        value = mainPanXPct,
                        range = 0..100,
                        valueText = "$mainPanXPct%",
                        onValueChange = { v ->
                            if (v != mainPanXPct) {
                                mainPanXPct = v
                                applyAndPushThrottled { putInt(WindshieldHudConfig.KEY_MAIN_PAN_X_PCT, v) }
                            }
                        },
                        onValueChangeFinished = {
                            applyAndPushImmediate { putInt(WindshieldHudConfig.KEY_MAIN_PAN_X_PCT, mainPanXPct) }
                        },
                    )
                }
            }

            val visualSummary = stringResource(
                R.string.whud_visual_drawer_summary_fmt,
                opacityPct,
                nightPct,
                brightnessBoostDayPct,
                brightnessBoostNightPct,
                edgeFadePct,
            )
            com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_AA_WHUD_VISUAL,
                title = stringResource(R.string.whud_visual_drawer_title),
                summary = visualSummary,
                defaultExpanded = false,
            ) {
                // Granular Visual Appearance Sliders
                WhudSliderRow(
                    label = stringResource(R.string.whud_opacity_label),
                    value = opacityPct,
                    range = 30..100,
                    valueText = "$opacityPct%",
                    onValueChange = { v ->
                        if (v != opacityPct) {
                            opacityPct = v
                            applyAndPushThrottled { putInt(WindshieldHudConfig.KEY_OPACITY_PCT, v) }
                        }
                    },
                    onValueChangeFinished = {
                        applyAndPushImmediate { putInt(WindshieldHudConfig.KEY_OPACITY_PCT, opacityPct) }
                    },
                )
                WhudSliderRow(
                    label = stringResource(R.string.whud_night_label),
                    value = nightPct,
                    range = 20..100,
                    valueText = "$nightPct%",
                    onValueChange = { v ->
                        if (v != nightPct) {
                            nightPct = v
                            applyAndPushThrottled { putInt(WindshieldHudConfig.KEY_NIGHT_PCT, v) }
                        }
                    },
                    onValueChangeFinished = {
                        applyAndPushImmediate { putInt(WindshieldHudConfig.KEY_NIGHT_PCT, nightPct) }
                    },
                )
                WhudSliderRow(
                    label = stringResource(R.string.whud_brightness_boost_day_label),
                    value = brightnessBoostDayPct,
                    range = 100..180,
                    valueText = "$brightnessBoostDayPct%",
                    onValueChange = { v ->
                        if (v != brightnessBoostDayPct) {
                            brightnessBoostDayPct = v
                            applyAndPushThrottled { putInt(WindshieldHudConfig.KEY_BRIGHTNESS_BOOST_DAY_PCT, v) }
                        }
                    },
                    onValueChangeFinished = {
                        applyAndPushImmediate { putInt(WindshieldHudConfig.KEY_BRIGHTNESS_BOOST_DAY_PCT, brightnessBoostDayPct) }
                    },
                )
                WhudSliderRow(
                    label = stringResource(R.string.whud_brightness_boost_night_label),
                    value = brightnessBoostNightPct,
                    range = 100..180,
                    valueText = "$brightnessBoostNightPct%",
                    onValueChange = { v ->
                        if (v != brightnessBoostNightPct) {
                            brightnessBoostNightPct = v
                            applyAndPushThrottled { putInt(WindshieldHudConfig.KEY_BRIGHTNESS_BOOST_NIGHT_PCT, v) }
                        }
                    },
                    onValueChangeFinished = {
                        applyAndPushImmediate { putInt(WindshieldHudConfig.KEY_BRIGHTNESS_BOOST_NIGHT_PCT, brightnessBoostNightPct) }
                    },
                )
                WhudSliderRow(
                    label = stringResource(R.string.whud_crush_label),
                    value = blackCrush,
                    range = 0..100,
                    valueText = if (blackCrush == 0) stringResource(R.string.whud_crush_off) else "$blackCrush%",
                    onValueChange = { v ->
                        if (v != blackCrush) {
                            blackCrush = v
                            applyAndPushThrottled { putInt(WindshieldHudConfig.KEY_BLACK_CRUSH, v) }
                        }
                    },
                    onValueChangeFinished = {
                        applyAndPushImmediate { putInt(WindshieldHudConfig.KEY_BLACK_CRUSH, blackCrush) }
                    },
                )
                WhudSliderRow(
                    label = stringResource(R.string.whud_edge_fade_label),
                    value = edgeFadePct,
                    range = 0..30,
                    valueText = "$edgeFadePct%",
                    onValueChange = { v ->
                        if (v != edgeFadePct) {
                            edgeFadePct = v
                            applyAndPushThrottled { putInt(WindshieldHudConfig.KEY_EDGE_FADE_PCT, v) }
                        }
                    },
                    onValueChangeFinished = {
                        applyAndPushImmediate { putInt(WindshieldHudConfig.KEY_EDGE_FADE_PCT, edgeFadePct) }
                    },
                )

                // Reset layout/visual sliders to tuned Zeekr 7X preset for the active profile
                val resetShape = RoundedCornerShape(10.dp)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(resetShape)
                        .background(Brand.surface2)
                        .border(0.7.dp, Brand.cardBorder, resetShape)
                        .clickable {
                            WindshieldHudConfig.resetProfileDefaults(ctx, activeProfile)
                            loadProfileIntoState(activeProfile)
                            WindshieldHudStreamer.pushLiveConfig(ctx)
                            pushHudConfigToCarIfIdle()
                        }
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.whud_reset_layout_btn),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Brand.muted,
                    )
                }
            }

            if (syncState != HudRemoteSyncState.IDLE) {
                val (syncText, syncColor) = when (syncState) {
                    HudRemoteSyncState.SYNCING -> stringResource(R.string.whud_sync_syncing) to Brand.accent
                    HudRemoteSyncState.SYNCED_BT -> stringResource(R.string.whud_sync_ok_bt) to Brand.good
                    HudRemoteSyncState.SYNCED_NTFY -> stringResource(R.string.whud_sync_ok_ntfy) to Brand.good
                    HudRemoteSyncState.FAILED -> stringResource(R.string.whud_sync_failed) to Brand.energy
                    HudRemoteSyncState.IDLE -> "" to Brand.muted
                }
                Text(
                    text = syncText,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = syncColor,
                )
            }

            if (!aaEnhancementEnabled || statusCode != WindshieldHudStreamer.STATUS_STREAMING) {
                val actionShape = RoundedCornerShape(10.dp)
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(actionShape)
                            .background(Brand.accent.copy(alpha = 0.14f))
                            .border(0.8.dp, Brand.accent, actionShape)
                            .clickable { pushHudConfigToCarIfIdle(immediate = true) }
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.whud_sync_now_btn),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Brand.accent,
                            maxLines = 1,
                        )
                    }
                    if (activeProfile == WindshieldHudConfig.PROFILE_MIRROR_HUD) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(actionShape)
                                    .background(Brand.surface2)
                                    .border(0.7.dp, Brand.cardBorder, actionShape)
                                    .clickable {
                                        val savedCanvasJson = CarBtBridgeClient.withSavedMirrorCanvas(
                                            WindshieldHudConfig.toConfigJsonForProfile(
                                                ctx,
                                                WindshieldHudConfig.PROFILE_MIRROR_HUD,
                                            ),
                                        )
                                        pushHudConfigToCarIfIdle(
                                            overrideConfigJson = savedCanvasJson,
                                            immediate = true,
                                        )
                                    }
                                    .padding(horizontal = 8.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = stringResource(R.string.whud_saved_canvas_btn),
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Brand.text,
                                    maxLines = 1,
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(actionShape)
                                    .background(Brand.surface2)
                                    .border(0.7.dp, Brand.cardBorder, actionShape)
                                    .clickable {
                                        val fullCanvasJson = CarBtBridgeClient.withFullScreenMirrorCanvas(
                                            WindshieldHudConfig.toConfigJsonForProfile(
                                                ctx,
                                                WindshieldHudConfig.PROFILE_MIRROR_HUD,
                                            ),
                                        )
                                        pushHudConfigToCarIfIdle(
                                            overrideConfigJson = fullCanvasJson,
                                            immediate = true,
                                        )
                                    }
                                    .padding(horizontal = 8.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = stringResource(R.string.whud_reset_canvas_btn),
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Brand.text,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }

            if (aaEnhancementEnabled) {
                var radxaDiag by remember { mutableStateOf(WindshieldHudStreamer.getDiagnostics()) }
                var testingHudLink by remember { mutableStateOf(false) }
                var probeStatus by remember { mutableStateOf<String?>(null) }
                var probeOk by remember { mutableStateOf<Boolean?>(null) }

                LaunchedEffect(enabled, aaEnhancementEnabled) {
                    while (true) {
                        radxaDiag = WindshieldHudStreamer.getDiagnostics()
                        delay(2000L)
                    }
                }

                val targetText = if (radxaDiag.targetHost.isNotBlank()) {
                    "${radxaDiag.targetHost}:${radxaDiag.port}"
                } else {
                    stringResource(R.string.whud_radxa_no_host)
                }
                val diagSummary = if (radxaDiag.statusCode == WindshieldHudStreamer.STATUS_STREAMING) {
                    "${radxaDiag.liveFps} fps · ${radxaDiag.liveBitrateKbps} kbps"
                } else {
                    targetText
                }

                com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                    storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_AA_WHUD_RADXA,
                    title = stringResource(R.string.whud_radxa_drawer_title),
                    summary = diagSummary,
                    defaultExpanded = false,
                    summaryColor = if (radxaDiag.statusCode == WindshieldHudStreamer.STATUS_STREAMING) Brand.good else Brand.muted,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = stringResource(
                                R.string.whud_radxa_target_fmt,
                                targetText,
                                if (hasToken) stringResource(R.string.whud_radxa_token_ok)
                                else stringResource(R.string.whud_radxa_token_missing),
                            ),
                            fontSize = 11.5.sp,
                            color = Brand.text,
                        )
                        Text(
                            text = stringResource(
                                R.string.whud_radxa_stream_stats_fmt,
                                radxaDiag.statusSource.ifBlank { "—" },
                                radxaDiag.liveFps,
                                radxaDiag.liveBitrateKbps,
                                radxaDiag.droppedFrames,
                            ),
                            fontSize = 11.5.sp,
                            color = Brand.muted,
                        )
                        if (radxaDiag.lastCarStatus.isNotBlank()) {
                            Text(
                                text = stringResource(R.string.whud_radxa_car_status_fmt, radxaDiag.lastCarStatus),
                                fontSize = 11.sp,
                                color = Brand.muted,
                            )
                        }
                        if (!probeStatus.isNullOrBlank()) {
                            Text(
                                text = probeStatus!!,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (probeOk == true) Brand.good else Brand.energy,
                            )
                        }
                        val testShape = RoundedCornerShape(10.dp)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(testShape)
                                .background(Brand.tint(Brand.accent))
                                .border(1.dp, Brand.accent, testShape)
                                .clickable(enabled = !testingHudLink) {
                                    testingHudLink = true
                                    probeStatus = null
                                    probeOk = null
                                    scope.launch(Dispatchers.IO) {
                                        AaHacksBridge.syncWindshieldAuthToken(ctx)
                                        val token = WindshieldHudConfig.getAuthToken(ctx)
                                        val res = WindshieldHudStreamer.probeHudLink(ctx, token)
                                        val msg = if (res.ok) {
                                            ctx.getString(
                                                R.string.whud_radxa_probe_ok_fmt,
                                                res.host,
                                                res.rttMs,
                                                res.carReply,
                                            )
                                        } else {
                                            ctx.getString(
                                                R.string.whud_radxa_probe_fail_fmt,
                                                res.error.ifBlank { "unreachable" },
                                            )
                                        }
                                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                            testingHudLink = false
                                            probeOk = res.ok
                                            probeStatus = msg
                                            radxaDiag = WindshieldHudStreamer.getDiagnostics()
                                        }
                                    }
                                }
                                .padding(vertical = 9.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = stringResource(
                                    if (testingHudLink) R.string.whud_radxa_testing_btn
                                    else R.string.whud_radxa_test_btn,
                                ),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Brand.accent,
                            )
                        }
                    }
                }
            }
        }
    }

    val headerSub = stringResource(
        if (aaEnhancementEnabled) R.string.whud_header_sub else R.string.whud_header_sub_bt_mirror,
    )

    if (Brand.isStudio) {
        StudioCard(modifier) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    StudioCardTitle(
                        stringResource(R.string.whud_header),
                        headerSub,
                    )
                }
                StudioPill(text = pillLabel, color = pillColor)
            }
            content()
        }
    } else {
        CockpitCard(modifier) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionHeader(stringResource(R.string.whud_header))
                Text(
                    text = pillLabel,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = pillColor,
                )
            }
            Text(headerSub, fontSize = 11.5.sp, color = Brand.muted)
            content()
        }
    }
}

@Composable
private fun WhudSliderRow(
    label: String,
    value: Int,
    range: IntRange,
    valueText: String,
    onValueChange: (Int) -> Unit,
    onValueChangeFinished: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                fontSize = 11.5.sp,
                color = Brand.muted,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = valueText,
                fontSize = 11.5.sp,
                color = Brand.accent,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { onValueChange(it.roundToInt().coerceIn(range.first, range.last)) },
            onValueChangeFinished = onValueChangeFinished,
            valueRange = range.first.toFloat()..range.last.toFloat(),
            colors = SliderDefaults.colors(
                thumbColor = Brand.accent,
                activeTrackColor = Brand.accent,
                inactiveTrackColor = Brand.cardBorder,
            ),
        )
    }
}

@Composable
private fun WhudSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    if (Brand.isStudio) {
        StudioSwitchRow(title = title, checked = checked, subtitle = subtitle, onCheckedChange = onCheckedChange)
    } else {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Brand.text)
                Text(subtitle, fontSize = 11.sp, color = Brand.muted)
            }
            Switch(checked = checked, onCheckedChange = onCheckedChange, colors = brandSwitchColors())
        }
    }
}

@Composable
private fun WhudPresetChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(if (selected) Brand.accent.copy(alpha = 0.16f) else Brand.surface2)
            .border(if (selected) 1.dp else 0.7.dp, if (selected) Brand.accent else Brand.cardBorder, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (selected) Brand.accent else Brand.text,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            maxLines = 2,
        )
    }
}
