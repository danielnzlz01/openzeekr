package com.openzeekr.app.hud

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.openzeekr.app.ui.PersistentCollapsibleDrawer
import com.openzeekr.app.ui.SectionHeader
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.StudioCardTitle
import com.openzeekr.app.ui.StudioDivider
import com.openzeekr.app.ui.StudioPage
import com.openzeekr.app.ui.StudioPageHeader
import com.openzeekr.app.ui.StudioPill
import com.openzeekr.app.ui.UiCollapseStore
import com.openzeekr.app.ui.theme.Brand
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
 * Dedicated fork-owned AR-HUD tab screen (Studio & Classic themes).
 * Controls Zeekr Shortcut Car's Radxa BT HUD (codec, bitrate cap, geometry, appearance) and
 * Mirror HUD preset live over Bluetooth RFCOMM with automatic `ntfy` fallback, keeping the
 * upstream `:aa` module and `AndroidAutoScreen` / `AndroidAutoStudio` untouched.
 */
@Composable
fun WindshieldHudTabScreen(modifier: Modifier = Modifier) {
    if (Brand.isStudio) {
        StudioPage(modifier) {
            StudioPageHeader(stringResource(R.string.whud_tab_heading))
            WindshieldHudCard()
            RadxaHealthAndOtaCard()
        }
    } else {
        Column(
            modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = stringResource(R.string.whud_tab_heading),
                fontWeight = FontWeight.Bold,
                fontSize = 22.sp,
                color = MaterialTheme.colorScheme.onSurface,
            )
            WindshieldHudCard()
            RadxaHealthAndOtaCard()
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun WindshieldHudCard(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var activeProfile by remember { mutableStateOf(WindshieldHudConfig.getActiveProfile(ctx)) }
    val initProfile = remember(ctx, activeProfile) { WindshieldHudConfig.loadProfile(ctx, activeProfile) }
    var posXPct by remember { mutableIntStateOf(initProfile.posXPct) }
    var posYPct by remember { mutableIntStateOf(initProfile.posYPct) }
    var widthPct by remember { mutableIntStateOf(initProfile.widthPct) }
    var heightPct by remember { mutableIntStateOf(initProfile.heightPct) }
    var mapZoomPct by remember { mutableIntStateOf(initProfile.mapZoomPct) }
    var cropFocusYPct by remember { mutableIntStateOf(initProfile.cropFocusYPct) }
    var opacityPct by remember { mutableIntStateOf(initProfile.opacityPct) }
    var nightPct by remember { mutableIntStateOf(initProfile.nightBrightnessPct) }
    var blackCrush by remember { mutableIntStateOf(initProfile.blackCrush) }
    var brightnessBoostDayPct by remember { mutableIntStateOf(initProfile.brightnessBoostDayPct) }
    var brightnessBoostNightPct by remember { mutableIntStateOf(initProfile.brightnessBoostNightPct) }
    var edgeFadePct by remember { mutableIntStateOf(initProfile.edgeFadePct) }

    var radxaCodec by remember { mutableStateOf(WindshieldHudConfig.getRadxaCodec(ctx)) }
    var radxaBitrateKbps by remember { mutableIntStateOf(WindshieldHudConfig.getRadxaBitrateKbps(ctx)) }

    var syncState by remember { mutableStateOf(HudRemoteSyncState.IDLE) }
    val btPushJob = remember { arrayOfNulls<Job>(1) }

    val hasTopic = remember(ctx) {
        SentryNtfyStore.isValidTopic(SentryNtfyStore.get(ctx).current().topic)
    }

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
        opacityPct = v.opacityPct
        nightPct = v.nightBrightnessPct
        blackCrush = v.blackCrush
        brightnessBoostDayPct = v.brightnessBoostDayPct
        brightnessBoostNightPct = v.brightnessBoostNightPct
        edgeFadePct = v.edgeFadePct
    }

    fun persistCurrentSlidersToActiveProfile() {
        WindshieldHudConfig.saveProfile(
            ctx,
            activeProfile,
            WindshieldHudConfig.ProfileValues(
                posXPct = posXPct,
                posYPct = posYPct,
                widthPct = widthPct,
                heightPct = heightPct,
                mapZoomPct = mapZoomPct,
                cropFocusYPct = cropFocusYPct,
                opacityPct = opacityPct,
                nightBrightnessPct = nightPct,
                blackCrush = blackCrush,
                brightnessBoostDayPct = brightnessBoostDayPct,
                brightnessBoostNightPct = brightnessBoostNightPct,
                edgeFadePct = edgeFadePct,
            ),
        )
    }

    fun pushHudConfigToCar(
        overrideConfigJson: String? = null,
        immediate: Boolean = false,
    ) {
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

    fun saveAndPush(immediate: Boolean = false) {
        persistCurrentSlidersToActiveProfile()
        pushHudConfigToCar(immediate = immediate)
    }

    val (pillLabel, pillColor) = when {
        !hasTopic -> stringResource(R.string.whud_status_no_token) to Brand.energy
        activeProfile == WindshieldHudConfig.PROFILE_MIRROR_HUD ->
            stringResource(R.string.whud_status_mirror_hud) to Brand.accent
        else -> stringResource(R.string.whud_status_bt_mirror) to Brand.accent
    }

    val content: @Composable () -> Unit = {
        if (!hasTopic) {
            Text(
                text = stringResource(R.string.whud_no_token_hint),
                fontSize = 11.5.sp,
                color = Brand.energy,
                fontWeight = FontWeight.Medium,
            )
        }

        // Independent auto-loading car preset profile selector (BT HUD vs Mirror HUD)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HudChip(
                label = stringResource(R.string.whud_profile_bt_hud),
                selected = activeProfile == WindshieldHudConfig.PROFILE_BT_HUD,
                modifier = Modifier.weight(1f),
                onClick = { loadProfileIntoState(WindshieldHudConfig.PROFILE_BT_HUD) },
            )
            HudChip(
                label = stringResource(R.string.whud_profile_mirror_hud),
                selected = activeProfile == WindshieldHudConfig.PROFILE_MIRROR_HUD,
                modifier = Modifier.weight(1f),
                onClick = { loadProfileIntoState(WindshieldHudConfig.PROFILE_MIRROR_HUD) },
            )
        }

        // Radxa BT Stream quality controls (live-synced to car -> Radxa over BT RFCOMM)
        if (activeProfile == WindshieldHudConfig.PROFILE_BT_HUD) {
            if (Brand.isStudio) StudioDivider()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.whud_radxa_stream_title),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.text,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HudChip(
                        label = stringResource(R.string.whud_radxa_codec_jpeg),
                        selected = radxaCodec == WindshieldHudConfig.RADXA_CODEC_JPEG,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            if (radxaCodec != WindshieldHudConfig.RADXA_CODEC_JPEG) {
                                radxaCodec = WindshieldHudConfig.RADXA_CODEC_JPEG
                                WindshieldHudConfig.setRadxaCodec(ctx, radxaCodec)
                                pushHudConfigToCar(immediate = true)
                            }
                        },
                    )
                    HudChip(
                        label = stringResource(R.string.whud_radxa_codec_h264),
                        selected = radxaCodec == WindshieldHudConfig.RADXA_CODEC_H264,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            if (radxaCodec != WindshieldHudConfig.RADXA_CODEC_H264) {
                                radxaCodec = WindshieldHudConfig.RADXA_CODEC_H264
                                WindshieldHudConfig.setRadxaCodec(ctx, radxaCodec)
                                pushHudConfigToCar(immediate = true)
                            }
                        },
                    )
                }
                val linkPct = ((radxaBitrateKbps * 100f) / 950f).roundToInt().coerceIn(1, 100)
                HudSliderRow(
                    label = stringResource(R.string.whud_radxa_bitrate_label),
                    value = radxaBitrateKbps,
                    range = WindshieldHudConfig.RADXA_BITRATE_MIN_KBPS..WindshieldHudConfig.RADXA_BITRATE_MAX_KBPS,
                    step = WindshieldHudConfig.RADXA_BITRATE_STEP_KBPS,
                    valueText = stringResource(R.string.whud_radxa_bitrate_fmt, radxaBitrateKbps, linkPct),
                    onValueChange = { v ->
                        val snapped = WindshieldHudConfig.snapRadxaBitrateKbps(v)
                        if (snapped != radxaBitrateKbps) {
                            radxaBitrateKbps = snapped
                        }
                    },
                    onValueChangeFinished = {
                        val snapped = WindshieldHudConfig.snapRadxaBitrateKbps(radxaBitrateKbps)
                        radxaBitrateKbps = snapped
                        WindshieldHudConfig.setRadxaBitrateKbps(ctx, snapped)
                        pushHudConfigToCar(immediate = true)
                    },
                )
            }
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
        PersistentCollapsibleDrawer(
            storageKey = UiCollapseStore.KEY_AA_WHUD_GEOM,
            title = stringResource(R.string.whud_geom_drawer_title),
            summary = geomSummary,
            defaultExpanded = false,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val visibleActive = posXPct == 50 && posYPct == 0 && widthPct == 100 &&
                    heightPct == 100 && mapZoomPct == 100 && cropFocusYPct == 72
                val compactActive = posXPct == 50 && posYPct == -30 && widthPct == 100 &&
                    heightPct == 70 && mapZoomPct == 100 && cropFocusYPct == 72
                HudChip(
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
                        saveAndPush(immediate = true)
                    },
                )
                HudChip(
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
                        saveAndPush(immediate = true)
                    },
                )
            }

            HudSliderRow(
                label = stringResource(R.string.whud_pos_x_label),
                value = posXPct,
                range = 0..100,
                valueText = "$posXPct%",
                onValueChange = { posXPct = it },
                onValueChangeFinished = { saveAndPush() },
            )
            HudSliderRow(
                label = stringResource(R.string.whud_pos_y_label),
                value = posYPct,
                range = -100..100,
                valueText = posYStr,
                onValueChange = { posYPct = it },
                onValueChangeFinished = { saveAndPush() },
            )
            HudSliderRow(
                label = stringResource(R.string.whud_width_label),
                value = widthPct,
                range = 20..100,
                valueText = "$widthPct%",
                onValueChange = { widthPct = it },
                onValueChangeFinished = { saveAndPush() },
            )
            HudSliderRow(
                label = stringResource(R.string.whud_height_label),
                value = heightPct,
                range = 30..100,
                valueText = "$heightPct%",
                onValueChange = { heightPct = it },
                onValueChangeFinished = { saveAndPush() },
            )
            HudSliderRow(
                label = stringResource(R.string.whud_zoom_label),
                value = mapZoomPct,
                range = 60..220,
                valueText = "$mapZoomPct%",
                onValueChange = { mapZoomPct = it },
                onValueChangeFinished = { saveAndPush() },
            )
            HudSliderRow(
                label = stringResource(R.string.whud_crop_focus_label),
                value = cropFocusYPct,
                range = 0..100,
                valueText = "$cropFocusYPct%",
                onValueChange = { cropFocusYPct = it },
                onValueChangeFinished = { saveAndPush() },
            )
        }

        val visualSummary = stringResource(
            R.string.whud_visual_drawer_summary_fmt,
            opacityPct,
            nightPct,
            brightnessBoostDayPct,
            brightnessBoostNightPct,
            edgeFadePct,
        )
        PersistentCollapsibleDrawer(
            storageKey = UiCollapseStore.KEY_AA_WHUD_VISUAL,
            title = stringResource(R.string.whud_visual_drawer_title),
            summary = visualSummary,
            defaultExpanded = false,
        ) {
            HudSliderRow(
                label = stringResource(R.string.whud_opacity_label),
                value = opacityPct,
                range = 30..100,
                valueText = "$opacityPct%",
                onValueChange = { opacityPct = it },
                onValueChangeFinished = { saveAndPush() },
            )
            HudSliderRow(
                label = stringResource(R.string.whud_night_label),
                value = nightPct,
                range = 20..100,
                valueText = "$nightPct%",
                onValueChange = { nightPct = it },
                onValueChangeFinished = { saveAndPush() },
            )
            HudSliderRow(
                label = stringResource(R.string.whud_brightness_boost_day_label),
                value = brightnessBoostDayPct,
                range = 100..180,
                valueText = "$brightnessBoostDayPct%",
                onValueChange = { brightnessBoostDayPct = it },
                onValueChangeFinished = { saveAndPush() },
            )
            HudSliderRow(
                label = stringResource(R.string.whud_brightness_boost_night_label),
                value = brightnessBoostNightPct,
                range = 100..180,
                valueText = "$brightnessBoostNightPct%",
                onValueChange = { brightnessBoostNightPct = it },
                onValueChangeFinished = { saveAndPush() },
            )
            HudSliderRow(
                label = stringResource(R.string.whud_crush_label),
                value = blackCrush,
                range = 0..100,
                valueText = if (blackCrush == 0) stringResource(R.string.whud_crush_off) else "$blackCrush%",
                onValueChange = { blackCrush = it },
                onValueChangeFinished = { saveAndPush() },
            )
            HudSliderRow(
                label = stringResource(R.string.whud_edge_fade_label),
                value = edgeFadePct,
                range = 0..30,
                valueText = "$edgeFadePct%",
                onValueChange = { edgeFadePct = it },
                onValueChangeFinished = { saveAndPush() },
            )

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
                        pushHudConfigToCar(immediate = true)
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
                    .clickable { pushHudConfigToCar(immediate = true) }
                    .padding(horizontal = 8.dp, vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.whud_sync_now_btn),
                    fontSize = 12.sp,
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
                                pushHudConfigToCar(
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
                                pushHudConfigToCar(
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
                        stringResource(R.string.whud_header_sub_bt_mirror),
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
                Text(pillLabel, fontSize = 11.sp, color = pillColor, fontWeight = FontWeight.SemiBold)
            }
            Text(
                text = stringResource(R.string.whud_header_sub_bt_mirror),
                fontSize = 11.5.sp,
                color = Brand.muted,
            )
            content()
        }
    }
}

@Composable
private fun HudChip(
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
            .border(
                width = if (selected) 1.dp else 0.7.dp,
                color = if (selected) Brand.accent else Brand.cardBorder,
                shape = shape,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 11.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) Brand.accent else Brand.text,
            maxLines = 1,
        )
    }
}

@Composable
private fun HudSliderRow(
    label: String,
    value: Int,
    range: IntRange,
    valueText: String,
    step: Int = 1,
    onValueChange: (Int) -> Unit,
    onValueChangeFinished: () -> Unit,
) {
    val stepsCount = if (step > 1) ((range.last - range.first) / step - 1).coerceAtLeast(0) else 0
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = label, fontSize = 11.5.sp, color = Brand.muted, fontWeight = FontWeight.Medium)
            Text(text = valueText, fontSize = 11.5.sp, color = Brand.accent, fontWeight = FontWeight.SemiBold)
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { onValueChange(it.roundToInt()) },
            onValueChangeFinished = onValueChangeFinished,
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = stepsCount,
            colors = SliderDefaults.colors(
                thumbColor = Brand.accent,
                activeTrackColor = Brand.accent,
                inactiveTrackColor = Brand.surface2,
            ),
        )
    }
}
