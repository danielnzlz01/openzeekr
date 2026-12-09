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
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Dual-theme (Studio & Classic) Phase E Windshield AR-HUD ("Dream Setup") control card.
 * Projects Waze Always-Dark live map + Arrival SoC % / ETA + Mexico Fotocívicas / Police pills
 * over the car's 5 GHz AA Wi-Fi link onto Zeekr 7X Display 3 (`1440x480`) via Zeekr Shortcut Car.
 * Every slider and toggle persists to `AA_SETTINGS` and pushes a live `TYPE_CONFIG` update.
 */
@Composable
fun WindshieldHudSection(
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val prefs = remember(ctx) { ctx.getSharedPreferences(WindshieldHudConfig.PREFS, Context.MODE_PRIVATE) }

    var enabled by remember { mutableStateOf(WindshieldHudConfig.isEnabled(ctx)) }
    var cropPreset by remember { mutableStateOf(WindshieldHudConfig.getCropPreset(ctx)) }
    var posXPct by remember { mutableIntStateOf(WindshieldHudConfig.getPosXPct(ctx)) }
    var posYPct by remember { mutableIntStateOf(WindshieldHudConfig.getPosYPct(ctx)) }
    var widthPct by remember { mutableIntStateOf(WindshieldHudConfig.getWidthPct(ctx)) }
    var heightPct by remember { mutableIntStateOf(WindshieldHudConfig.getHeightPct(ctx)) }
    var cropFocusYPct by remember { mutableIntStateOf(WindshieldHudConfig.getCropFocusYPct(ctx)) }
    var opacityPct by remember { mutableIntStateOf(WindshieldHudConfig.getOpacityPct(ctx)) }
    var nightPct by remember { mutableIntStateOf(WindshieldHudConfig.getNightBrightnessPct(ctx)) }
    var blackCrush by remember { mutableIntStateOf(WindshieldHudConfig.getBlackCrush(ctx)) }
    var edgeFadePct by remember { mutableIntStateOf(WindshieldHudConfig.getEdgeFadePct(ctx)) }
    var autoFadeBlindSpot by remember { mutableStateOf(WindshieldHudConfig.isAutoFadeOnBlindSpot(ctx)) }
    var onlyWhileNav by remember { mutableStateOf(WindshieldHudConfig.isOnlyWhileNavigating(ctx)) }
    var showArrival by remember { mutableStateOf(WindshieldHudConfig.isShowArrivalPill(ctx)) }
    var showCameras by remember { mutableStateOf(WindshieldHudConfig.isShowCameraAlerts(ctx)) }
    var previewPills by remember { mutableStateOf(WindshieldHudConfig.isPreviewPills(ctx)) }

    var hasToken by remember { mutableStateOf(AaHacksBridge.syncWindshieldAuthToken(ctx)) }
    var statusCode by remember { mutableStateOf(WindshieldHudStreamer.getStatusCode()) }
    var statusSource by remember { mutableStateOf(WindshieldHudStreamer.getStatusSource()) }

    LaunchedEffect(enabled) {
        hasToken = AaHacksBridge.syncWindshieldAuthToken(ctx)
        while (true) {
            statusCode = WindshieldHudStreamer.getStatusCode()
            statusSource = WindshieldHudStreamer.getStatusSource()
            delay(2000L)
        }
    }

    fun applyAndPush(edit: android.content.SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply(edit).apply()
        hasToken = AaHacksBridge.syncWindshieldAuthToken(ctx)
        WindshieldHudStreamer.pushLiveConfig(ctx)
    }

    val (pillLabel, pillColor) = when {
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

    val content: @Composable () -> Unit = {
        WhudSwitchRow(
            title = stringResource(R.string.whud_enable_title),
            subtitle = stringResource(R.string.whud_enable_sub),
            checked = enabled,
            onCheckedChange = { on ->
                enabled = on
                applyAndPush { putBoolean(WindshieldHudConfig.KEY_ENABLED, on) }
            },
        )

        if (enabled) {
            if (!hasToken) {
                Text(
                    text = stringResource(R.string.whud_no_token_hint),
                    fontSize = 11.5.sp,
                    color = Brand.energy,
                    fontWeight = FontWeight.Medium,
                )
            }

            if (Brand.isStudio) StudioDivider()

            // Map Crop Preset (default: Split-Screen Left Rail for Waze on bigger left pane)
            WhudSubLabel(stringResource(R.string.whud_crop_label))
            WhudChipRow(
                items = listOf(
                    WindshieldHudConfig.CROP_SPLIT_LEFT_RAIL to stringResource(R.string.whud_crop_split_left),
                    WindshieldHudConfig.CROP_SPLIT_BOTTOM_DOCK to stringResource(R.string.whud_crop_split_bottom),
                ),
                selected = cropPreset,
                onSelect = { v ->
                    cropPreset = v
                    applyAndPush { putString(WindshieldHudConfig.KEY_CROP_PRESET, v) }
                },
            )
            WhudChipRow(
                items = listOf(
                    WindshieldHudConfig.CROP_FULL_LEFT_RAIL to stringResource(R.string.whud_crop_full_left),
                    WindshieldHudConfig.CROP_FULL_BOTTOM_DOCK to stringResource(R.string.whud_crop_full_bottom),
                ),
                selected = cropPreset,
                onSelect = { v ->
                    cropPreset = v
                    applyAndPush { putString(WindshieldHudConfig.KEY_CROP_PRESET, v) }
                },
            )

            if (Brand.isStudio) StudioDivider()

            // Granular Live Geometry & Crop Sliders across full Display 3 (1440x480)
            WhudSliderRow(
                label = stringResource(R.string.whud_pos_x_label),
                value = posXPct,
                range = 0..100,
                valueText = "$posXPct%",
                onValueChange = { v ->
                    if (v != posXPct) {
                        posXPct = v
                        applyAndPush { putInt(WindshieldHudConfig.KEY_POS_X_PCT, v) }
                    }
                },
            )
            WhudSliderRow(
                label = stringResource(R.string.whud_pos_y_label),
                value = posYPct,
                range = 0..100,
                valueText = "$posYPct%",
                onValueChange = { v ->
                    if (v != posYPct) {
                        posYPct = v
                        applyAndPush { putInt(WindshieldHudConfig.KEY_POS_Y_PCT, v) }
                    }
                },
            )
            WhudSliderRow(
                label = stringResource(R.string.whud_width_label),
                value = widthPct,
                range = 20..95,
                valueText = "$widthPct%",
                onValueChange = { v ->
                    if (v != widthPct) {
                        widthPct = v
                        applyAndPush { putInt(WindshieldHudConfig.KEY_WIDTH_PCT, v) }
                    }
                },
            )
            WhudSliderRow(
                label = stringResource(R.string.whud_height_label),
                value = heightPct,
                range = 30..98,
                valueText = "$heightPct%",
                onValueChange = { v ->
                    if (v != heightPct) {
                        heightPct = v
                        applyAndPush { putInt(WindshieldHudConfig.KEY_HEIGHT_PCT, v) }
                    }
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
                        applyAndPush { putInt(WindshieldHudConfig.KEY_CROP_FOCUS_Y_PCT, v) }
                    }
                },
            )

            if (Brand.isStudio) StudioDivider()

            // Granular Visual Appearance Sliders
            WhudSliderRow(
                label = stringResource(R.string.whud_opacity_label),
                value = opacityPct,
                range = 30..100,
                valueText = "$opacityPct%",
                onValueChange = { v ->
                    if (v != opacityPct) {
                        opacityPct = v
                        applyAndPush { putInt(WindshieldHudConfig.KEY_OPACITY_PCT, v) }
                    }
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
                        applyAndPush { putInt(WindshieldHudConfig.KEY_NIGHT_PCT, v) }
                    }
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
                        applyAndPush { putInt(WindshieldHudConfig.KEY_BLACK_CRUSH, v) }
                    }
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
                        applyAndPush { putInt(WindshieldHudConfig.KEY_EDGE_FADE_PCT, v) }
                    }
                },
            )

            // Reset layout/visual sliders to tuned Zeekr 7X defaults
            val resetShape = RoundedCornerShape(10.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(resetShape)
                    .background(Brand.surface2)
                    .border(0.7.dp, Brand.cardBorder, resetShape)
                    .clickable {
                        WindshieldHudConfig.resetLayoutDefaults(ctx)
                        cropPreset = WindshieldHudConfig.getCropPreset(ctx)
                        posXPct = WindshieldHudConfig.getPosXPct(ctx)
                        posYPct = WindshieldHudConfig.getPosYPct(ctx)
                        widthPct = WindshieldHudConfig.getWidthPct(ctx)
                        heightPct = WindshieldHudConfig.getHeightPct(ctx)
                        cropFocusYPct = WindshieldHudConfig.getCropFocusYPct(ctx)
                        opacityPct = WindshieldHudConfig.getOpacityPct(ctx)
                        nightPct = WindshieldHudConfig.getNightBrightnessPct(ctx)
                        blackCrush = WindshieldHudConfig.getBlackCrush(ctx)
                        edgeFadePct = WindshieldHudConfig.getEdgeFadePct(ctx)
                        WindshieldHudStreamer.pushLiveConfig(ctx)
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

            if (Brand.isStudio) StudioDivider()

            // Behavior toggles & independent vector pills
            WhudSwitchRow(
                title = stringResource(R.string.whud_autofade_blindspot_title),
                subtitle = stringResource(R.string.whud_autofade_blindspot_sub),
                checked = autoFadeBlindSpot,
                onCheckedChange = { on ->
                    autoFadeBlindSpot = on
                    applyAndPush { putBoolean(WindshieldHudConfig.KEY_AUTO_FADE_BLINDSPOT, on) }
                },
            )
            WhudSwitchRow(
                title = stringResource(R.string.whud_only_nav_title),
                subtitle = stringResource(R.string.whud_only_nav_sub),
                checked = onlyWhileNav,
                onCheckedChange = { on ->
                    onlyWhileNav = on
                    applyAndPush { putBoolean(WindshieldHudConfig.KEY_ONLY_WHILE_NAV, on) }
                },
            )
            WhudSwitchRow(
                title = stringResource(R.string.whud_show_arrival_title),
                subtitle = stringResource(R.string.whud_show_arrival_sub),
                checked = showArrival,
                onCheckedChange = { on ->
                    showArrival = on
                    applyAndPush { putBoolean(WindshieldHudConfig.KEY_SHOW_ARRIVAL, on) }
                },
            )
            WhudSwitchRow(
                title = stringResource(R.string.whud_show_cameras_title),
                subtitle = stringResource(R.string.whud_show_cameras_sub),
                checked = showCameras,
                onCheckedChange = { on ->
                    showCameras = on
                    applyAndPush { putBoolean(WindshieldHudConfig.KEY_SHOW_CAMERAS, on) }
                },
            )
            WhudSwitchRow(
                title = stringResource(R.string.whud_preview_pills_title),
                subtitle = stringResource(R.string.whud_preview_pills_sub),
                checked = previewPills,
                onCheckedChange = { on ->
                    previewPills = on
                    applyAndPush { putBoolean(WindshieldHudConfig.KEY_PREVIEW_PILLS, on) }
                },
            )
        }
    }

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
                        stringResource(R.string.whud_header_sub),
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
            Text(stringResource(R.string.whud_header_sub), fontSize = 11.5.sp, color = Brand.muted)
            content()
        }
    }
}

@Composable
private fun WhudSubLabel(text: String) {
    Text(
        text = text,
        fontSize = 11.5.sp,
        color = Brand.muted,
        fontWeight = FontWeight.Medium,
    )
}

@Composable
private fun WhudSliderRow(
    label: String,
    value: Int,
    range: IntRange,
    valueText: String,
    onValueChange: (Int) -> Unit,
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
private fun <T> WhudChipRow(
    items: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items.forEach { (value, label) ->
            val active = value == selected
            val shape = RoundedCornerShape(10.dp)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(shape)
                    .background(if (active) Brand.tint(Brand.accent) else Brand.surface2)
                    .border(
                        width = if (active) 1.2.dp else 0.7.dp,
                        color = if (active) Brand.accent else Brand.cardBorder,
                        shape = shape,
                    )
                    .clickable { onSelect(value) }
                    .padding(vertical = 7.dp, horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    fontSize = 11.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                    color = if (active) Brand.accent else Brand.text,
                    maxLines = 1,
                )
            }
        }
    }
}
