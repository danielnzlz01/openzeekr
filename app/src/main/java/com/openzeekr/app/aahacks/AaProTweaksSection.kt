package com.openzeekr.app.aahacks

import android.content.Context
import android.content.Intent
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.openzeekr.app.ui.GhostButton
import com.openzeekr.app.ui.SectionHeader
import com.openzeekr.app.ui.StudioButton
import com.openzeekr.app.ui.StudioButtonStyle
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.StudioCardTitle
import com.openzeekr.app.ui.StudioDivider
import com.openzeekr.app.ui.StudioSwitchRow
import com.openzeekr.app.ui.brandSwitchColors
import com.openzeekr.app.ui.theme.Brand
import io.aawireless.wirelessaamanipulator.hud.AaHacksConfig

/**
 * Dual-theme (Studio & Classic) Android Auto Pro Tweaks & Waze EV HUD card (D1, D2, D3, D4, D6).
 * Reads and writes directly to `AA_SETTINGS` via [AaHacksConfig].
 */
@Composable
fun AaProTweaksSection(
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val prefs = remember(ctx) { ctx.getSharedPreferences(AaHacksConfig.PREFS, Context.MODE_PRIVATE) }

    var wazeArrivalSoc by remember { mutableStateOf(AaHacksConfig.isWazeArrivalSocEnabled(ctx)) }
    var lowArrivalPct by remember { mutableIntStateOf(AaHacksConfig.getLowArrivalPct(ctx)) }
    var smartCorridor by remember { mutableStateOf(AaHacksConfig.isSmartCorridorEnabled(ctx)) }
    var alertDistM by remember { mutableIntStateOf(AaHacksConfig.getAlertDistanceMeters(ctx)) }
    var overspeedOnly by remember { mutableStateOf(AaHacksConfig.isOverspeedChimeOnly(ctx)) }
    var dpiOverride by remember { mutableIntStateOf(AaHacksConfig.getDpiOverride(ctx)) }
    var unlockDriving by remember { mutableStateOf(AaHacksConfig.isUnlockDrivingEnabled(ctx)) }

    var markType by remember { mutableStateOf("fixed_speed") }
    var markSpeed by remember { mutableIntStateOf(80) }
    var markedCount by remember { mutableIntStateOf(AaHacksBridge.countMarkedCameras(ctx)) }
    var feedback by remember { mutableStateOf<String?>(null) }

    fun shareMarkedCsv() {
        val csv = AaHacksBridge.readMarkedCamerasCsv(ctx)
        if (csv.isBlank()) return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_SUBJECT, "manual_mx.csv (OpenZeekr)")
            putExtra(Intent.EXTRA_TEXT, csv)
        }
        runCatching {
            ctx.startActivity(Intent.createChooser(intent, ctx.getString(R.string.aa_hacks_share_cameras_btn)))
        }
    }

    val content: @Composable () -> Unit = {
        // D1 / D6: Waze Arrival Battery % + Cluster ETA HUD
        AaHackSwitchRow(
            title = stringResource(R.string.aa_hacks_waze_arrival_title),
            subtitle = stringResource(R.string.aa_hacks_waze_arrival_sub),
            checked = wazeArrivalSoc,
            onCheckedChange = { on ->
                wazeArrivalSoc = on
                prefs.edit().putBoolean(AaHacksConfig.KEY_WAZE_ARRIVAL_SOC, on).apply()
            },
        )
        if (wazeArrivalSoc) {
            Text(
                text = stringResource(R.string.aa_hacks_low_arrival_label),
                fontSize = 11.5.sp,
                color = Brand.muted,
                fontWeight = FontWeight.Medium,
            )
            ChipChoiceRow(
                items = AaHacksConfig.LOW_ARRIVAL_OPTIONS.map { it to "$it%" },
                selected = lowArrivalPct,
                onSelect = { pct ->
                    lowArrivalPct = pct
                    prefs.edit().putInt(AaHacksConfig.KEY_LOW_ARRIVAL_PCT, pct).apply()
                },
            )
        }

        if (Brand.isStudio) StudioDivider()

        // D2: Smart Forward Corridor & Overspeed-Only Camera Chime
        AaHackSwitchRow(
            title = stringResource(R.string.aa_hacks_corridor_title),
            subtitle = stringResource(R.string.aa_hacks_corridor_sub),
            checked = smartCorridor,
            onCheckedChange = { on ->
                smartCorridor = on
                prefs.edit().putBoolean(AaHacksConfig.KEY_SMART_CORRIDOR, on).apply()
            },
        )
        if (smartCorridor) {
            ChipChoiceRow(
                items = AaHacksConfig.ALERT_DIST_OPTIONS_M.map { m ->
                    m to if (m >= 1000) String.format(java.util.Locale.US, "%.1f km", m / 1000.0) else "${m} m"
                },
                selected = alertDistM,
                onSelect = { m ->
                    alertDistM = m
                    prefs.edit().putInt(AaHacksConfig.KEY_ALERT_DIST_M, m).apply()
                },
            )
        }
        AaHackSwitchRow(
            title = stringResource(R.string.aa_hacks_overspeed_title),
            subtitle = stringResource(R.string.aa_hacks_overspeed_sub),
            checked = overspeedOnly,
            onCheckedChange = { on ->
                overspeedOnly = on
                prefs.edit().putBoolean(AaHacksConfig.KEY_OVERSPEED_ONLY, on).apply()
            },
        )

        if (Brand.isStudio) StudioDivider()

        // D3: Main-Screen DPI Scaling Override
        Text(
            text = stringResource(R.string.aa_hacks_dpi_title),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = Brand.text,
        )
        Text(
            text = stringResource(R.string.aa_hacks_dpi_sub),
            fontSize = 11.5.sp,
            color = Brand.muted,
        )
        val defaultLabel = stringResource(R.string.aa_hacks_dpi_default)
        ChipChoiceRow(
            items = AaHacksConfig.DPI_OPTIONS.take(4).map { d -> d to if (d == 0) defaultLabel else "$d" },
            selected = dpiOverride,
            onSelect = { d ->
                dpiOverride = d
                prefs.edit().putInt(AaHacksConfig.KEY_DPI_OVERRIDE, d).apply()
            },
        )
        ChipChoiceRow(
            items = AaHacksConfig.DPI_OPTIONS.drop(4).map { d -> d to "$d" },
            selected = dpiOverride,
            onSelect = { d ->
                dpiOverride = d
                prefs.edit().putInt(AaHacksConfig.KEY_DPI_OVERRIDE, d).apply()
            },
        )

        if (Brand.isStudio) StudioDivider()

        // D4: Opt-in Unlock Driving Restrictions (Passenger Typing & Full Scroll)
        AaHackSwitchRow(
            title = stringResource(R.string.aa_hacks_unlock_driving_title),
            subtitle = stringResource(R.string.aa_hacks_unlock_driving_sub),
            checked = unlockDriving,
            onCheckedChange = { on ->
                unlockDriving = on
                prefs.edit().putBoolean(AaHacksConfig.KEY_UNLOCK_DRIVING, on).apply()
            },
        )

        if (Brand.isStudio) StudioDivider()

        // D2 Helper: 1-Tap Mark Camera GPS for mexico-open-streetcameras/data/manual_mx.csv
        Text(
            text = stringResource(R.string.aa_hacks_mark_cam_title),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = Brand.text,
        )
        Text(
            text = stringResource(R.string.aa_hacks_mark_cam_sub, markedCount),
            fontSize = 11.5.sp,
            color = Brand.muted,
        )
        ChipChoiceRow(
            items = listOf(
                "fixed_speed" to stringResource(R.string.aa_hacks_cam_type_speed),
                "redlight" to stringResource(R.string.aa_hacks_cam_type_redlight),
            ),
            selected = markType,
            onSelect = { markType = it },
        )
        ChipChoiceRow(
            items = listOf(40, 50, 60, 80, 90).map { it to "$it" },
            selected = markSpeed,
            onSelect = { markSpeed = it },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val markClick = {
                val saved = AaHacksBridge.markCurrentCamera(ctx, markType, markSpeed)
                if (saved != null) {
                    markedCount = AaHacksBridge.countMarkedCameras(ctx)
                    feedback = ctx.getString(R.string.aa_hacks_mark_cam_ok, saved.maxspeed)
                } else {
                    feedback = ctx.getString(R.string.aa_hacks_mark_cam_no_gps)
                }
            }
            if (Brand.isStudio) {
                StudioButton(
                    text = stringResource(R.string.aa_hacks_mark_cam_btn),
                    modifier = Modifier.weight(1f),
                    style = StudioButtonStyle.Tonal,
                    onClick = markClick,
                )
                if (markedCount > 0) {
                    StudioButton(
                        text = stringResource(R.string.aa_hacks_share_cameras_btn),
                        style = StudioButtonStyle.Outline,
                        onClick = ::shareMarkedCsv,
                    )
                }
            } else {
                GhostButton(
                    text = stringResource(R.string.aa_hacks_mark_cam_btn),
                    modifier = Modifier.weight(1f),
                    tint = Brand.accent,
                    onClick = markClick,
                )
                if (markedCount > 0) {
                    GhostButton(
                        text = stringResource(R.string.aa_hacks_share_cameras_btn),
                        onClick = ::shareMarkedCsv,
                    )
                }
            }
        }
        feedback?.let { msg ->
            Text(text = msg, fontSize = 11.5.sp, color = Brand.accent, fontWeight = FontWeight.Medium)
        }
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        WindshieldHudSection()
        if (Brand.isStudio) {
            StudioCard {
                StudioCardTitle(
                    stringResource(R.string.aa_hacks_header),
                    stringResource(R.string.aa_hacks_header_sub),
                )
                content()
            }
        } else {
            CockpitCard {
                SectionHeader(stringResource(R.string.aa_hacks_header))
                Text(stringResource(R.string.aa_hacks_header_sub), fontSize = 11.5.sp, color = Brand.muted)
                content()
            }
        }
        AaDiagLogSection()
    }
}

@Composable
private fun AaHackSwitchRow(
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
private fun <T> ChipChoiceRow(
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
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    fontSize = 11.5.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                    color = if (active) Brand.accent else Brand.text,
                    maxLines = 1,
                )
            }
        }
    }
}
