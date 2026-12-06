package com.openzeekr.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.Deps
import com.openzeekr.app.R
import com.openzeekr.app.autosunshade.AutoSunshadeSection
import com.openzeekr.app.carbridge.CarBridgeConfig
import com.openzeekr.app.carbridge.CarBridgeStore
import com.openzeekr.app.carbridge.CarBridgeSyncWorker
import com.openzeekr.app.overheat.CabinOverheatSection
import com.openzeekr.app.parkgate.ValetModeSection
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.ui.theme.Brand
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Dedicated **Automations** tab grouping all car-synced and background routines:
 *  - Confirmed Car Bridge Sync status (with BT / wakeup catch-up)
 *  - Smart Ready-to-Drive (default Comfort drive mode + persistent Smart Heat/Cool HVAC handoff)
 *  - Auto Sunshade (Sunrise / Sunset + Cloudy daylight)
 *  - Safe-Zone Cabin Overheat Protection
 *  - Manual Valet Mode & ParkGate guard
 */
@Composable
fun AutomationsScreen(
    deps: Deps,
    snackbar: (String) -> Unit,
    modifier: Modifier = Modifier,
    showPageHeader: Boolean = true,
) {
    val gridSpacing = if (Brand.isStudio) 12.dp else 16.dp
    val balancedCards: @Composable () -> Unit = {
        // Independent masonry columns matched by combined height (~1030 dp left vs ~1050 dp right)
        // so expanding Cabin Overheat or Auto Sunshade never creates a blank gap in the other column.
        com.openzeekr.app.foldable.AdaptiveTwoColumns(
            left = listOf(
                { SmartReadyToDriveSection(snackbar = snackbar) },
                { AutoSunshadeSection(deps, snackbar) },
            ),
            right = listOf(
                { CabinOverheatSection(deps, snackbar) },
                { ValetModeSection(deps, snackbar) },
            ),
            spacing = gridSpacing,
        )
    }
    if (Brand.isStudio) {
        StudioPage(modifier) {
            if (showPageHeader) {
                StudioPageHeader(
                    stringResource(R.string.nav_tab_automations),
                    stringResource(R.string.automations_subtitle),
                )
            }
            CarBridgeSyncCard(snackbar = snackbar)
            balancedCards()
        }
    } else {
        Column(
            modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            CarBridgeSyncCard(snackbar = snackbar)
            balancedCards()
            Spacer(Modifier.size(8.dp))
        }
    }
}

@Composable
internal fun CarBridgeSyncCard(
    snackbar: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val bridgeStore = remember(ctx) { CarBridgeStore.get(ctx) }
    val bridge by bridgeStore.state.collectAsState()
    val ntfyCfg by remember(ctx) { SentryNtfyStore.get(ctx).state }.collectAsState()

    androidx.compose.runtime.LaunchedEffect(Unit) {
        bridgeStore.recomputeDirtyState(ctx)
    }

    val (pillText, pillColor) = syncPillInfo(bridge)
    val detailLine = syncDetailLine(bridge)
    val detailColor = when {
        bridge.syncingNow -> Brand.accent
        bridge.isOutdated -> Brand.crit
        bridge.hasSyncWarning -> Brand.energy
        bridge.isSynced && bridge.lastSyncedAtMs > 0L -> Brand.good
        else -> Brand.muted
    }

    fun triggerSync() {
        bridgeStore.markDirty(requestSync = true)
        CarBridgeSyncWorker.syncNow(ctx, force = true)
        snackbar(ctx.getString(R.string.car_bridge_sync_triggered))
    }

    if (Brand.isStudio) {
        StudioCard(modifier) {
            StudioCardTitle(
                stringResource(R.string.car_bridge_sync_title),
                stringResource(R.string.car_bridge_sync_sub),
            ) {
                if (ntfyCfg.isConfigured) {
                    StudioPill(pillText, pillColor)
                }
            }
            if (!ntfyCfg.isConfigured) {
                StudioNote(stringResource(R.string.car_bridge_sync_not_configured), icon = Icons.Outlined.Info)
            } else {
                androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val inlineWide = maxWidth.value.toInt() >= com.openzeekr.app.foldable.FoldableMetrics.TWO_COLUMN_PANE_DP
                    if (inlineWide) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                detailLine,
                                fontSize = 12.5.sp,
                                color = detailColor,
                                fontWeight = if (bridge.isOutdated || bridge.hasSyncWarning) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier.weight(1f),
                            )
                            StudioButton(
                                text = stringResource(R.string.car_bridge_sync_now_btn),
                                style = if (bridge.isOutdated || bridge.hasSyncWarning) StudioButtonStyle.Primary else StudioButtonStyle.Tonal,
                                busy = bridge.syncingNow,
                                onClick = ::triggerSync,
                            )
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                detailLine,
                                fontSize = 12.5.sp,
                                color = detailColor,
                                fontWeight = if (bridge.isOutdated || bridge.hasSyncWarning) FontWeight.SemiBold else FontWeight.Normal,
                            )
                            StudioButton(
                                text = stringResource(R.string.car_bridge_sync_now_btn),
                                modifier = Modifier.fillMaxWidth(),
                                style = if (bridge.isOutdated || bridge.hasSyncWarning) StudioButtonStyle.Primary else StudioButtonStyle.Tonal,
                                busy = bridge.syncingNow,
                                onClick = ::triggerSync,
                            )
                        }
                    }
                }
            }
        }
    } else {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeader(stringResource(R.string.car_bridge_sync_title))
            CockpitCard {
                if (!ntfyCfg.isConfigured) {
                    Text(stringResource(R.string.car_bridge_sync_not_configured), fontSize = 12.sp, color = Brand.muted)
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            detailLine,
                            fontSize = 12.sp,
                            color = detailColor,
                            fontWeight = if (bridge.isOutdated || bridge.hasSyncWarning) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                        )
                        Text(pillText, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = pillColor)
                    }
                    GhostButton(
                        text = if (bridge.syncingNow) stringResource(R.string.car_bridge_sync_pill_syncing)
                        else stringResource(R.string.car_bridge_sync_now_btn),
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !bridge.syncingNow,
                        onClick = ::triggerSync,
                    )
                }
            }
        }
    }
}

@Composable
internal fun SmartReadyToDriveSection(
    @Suppress("UNUSED_PARAMETER") snackbar: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val bridgeStore = remember(ctx) { CarBridgeStore.get(ctx) }
    val bridge by bridgeStore.state.collectAsState()

    fun updateLocal(transform: (CarBridgeConfig) -> CarBridgeConfig) {
        bridgeStore.updateCarSetting(transform = transform)
        bridgeStore.recomputeDirtyState(ctx)
    }

    @Composable
    fun PresetChipRow(
        label: String,
        options: List<Pair<Int, String>>,
        selected: Int,
        onSelect: (Int) -> Unit,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = 2.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(label, fontSize = 11.5.sp, color = Brand.muted, fontWeight = FontWeight.Medium)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                options.forEach { (value, text) ->
                    val isSelected = value == selected
                    if (Brand.isStudio) {
                        StudioChoiceChip(
                            text = text,
                            selected = isSelected,
                            onClick = { onSelect(value) },
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        ClassicChoiceChip(
                            text = text,
                            selected = isSelected,
                            onClick = { onSelect(value) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }

    val ventOptions = CarBridgeStore.SEAT_VENT_PRESETS_C.map { c -> c to stringResource(R.string.rtd_temp_c_chip, c) }
    val heatOptions = CarBridgeStore.SEAT_HEAT_PRESETS_C.map { c -> c to stringResource(R.string.rtd_temp_c_chip, c) }
    val massageOptions = CarBridgeStore.MASSAGE_DELAY_PRESETS_MIN.map { min ->
        min to if (min == 0) {
            stringResource(R.string.rtd_massage_immediate)
        } else {
            stringResource(R.string.rtd_massage_min_chip, min)
        }
    }

    if (Brand.isStudio) {
        StudioCard(modifier) {
            StudioCardTitle(
                stringResource(R.string.rtd_title),
                stringResource(R.string.rtd_sub),
            )
            StudioSwitchRow(
                title = stringResource(R.string.rtd_comfort_title),
                checked = bridge.defaultComfortOnConnect,
                subtitle = stringResource(R.string.rtd_comfort_sub),
                onCheckedChange = { on -> updateLocal { it.copy(defaultComfortOnConnect = on) } },
            )
            StudioDivider()
            StudioSwitchRow(
                title = stringResource(R.string.rtd_climate_handoff_title),
                checked = bridge.preserveSmartClimateHandoff,
                subtitle = stringResource(R.string.rtd_climate_handoff_sub),
                onCheckedChange = { on -> updateLocal { it.copy(preserveSmartClimateHandoff = on) } },
            )
            StudioDivider()
            StudioSwitchRow(
                title = stringResource(R.string.rtd_keep_recirc_title),
                checked = bridge.keepRecircOnAcOff,
                subtitle = stringResource(R.string.rtd_keep_recirc_sub),
                onCheckedChange = { on -> updateLocal { it.copy(keepRecircOnAcOff = on) } },
            )
            StudioDivider()
            StudioSwitchRow(
                title = stringResource(R.string.rtd_seat_vent_title),
                checked = bridge.autoSeatVentEnabled,
                subtitle = stringResource(R.string.rtd_seat_vent_sub),
                onCheckedChange = { on -> updateLocal { it.copy(autoSeatVentEnabled = on) } },
            )
            if (bridge.autoSeatVentEnabled) {
                PresetChipRow(
                    label = stringResource(R.string.rtd_seat_vent_threshold),
                    options = ventOptions,
                    selected = bridge.autoSeatVentMinC,
                    onSelect = { c -> updateLocal { it.copy(autoSeatVentMinC = c) } },
                )
            }
            StudioDivider()
            StudioSwitchRow(
                title = stringResource(R.string.rtd_seat_heat_title),
                checked = bridge.autoSeatHeatEnabled,
                subtitle = stringResource(R.string.rtd_seat_heat_sub),
                onCheckedChange = { on -> updateLocal { it.copy(autoSeatHeatEnabled = on) } },
            )
            if (bridge.autoSeatHeatEnabled || bridge.autoSteerHeatEnabled) {
                PresetChipRow(
                    label = stringResource(R.string.rtd_seat_heat_threshold),
                    options = heatOptions,
                    selected = bridge.autoSeatHeatMaxC,
                    onSelect = { c -> updateLocal { it.copy(autoSeatHeatMaxC = c) } },
                )
            }
            StudioDivider()
            StudioSwitchRow(
                title = stringResource(R.string.rtd_steer_heat_title),
                checked = bridge.autoSteerHeatEnabled,
                subtitle = stringResource(R.string.rtd_steer_heat_sub),
                onCheckedChange = { on -> updateLocal { it.copy(autoSteerHeatEnabled = on) } },
            )
            StudioDivider()
            StudioSwitchRow(
                title = stringResource(R.string.rtd_driver_massage_title),
                checked = bridge.autoDriverMassageEnabled,
                subtitle = stringResource(R.string.rtd_driver_massage_sub),
                onCheckedChange = { on -> updateLocal { it.copy(autoDriverMassageEnabled = on) } },
            )
            if (bridge.autoDriverMassageEnabled) {
                PresetChipRow(
                    label = stringResource(R.string.rtd_massage_delay_label),
                    options = massageOptions,
                    selected = bridge.autoMassageDelayMin,
                    onSelect = { m -> updateLocal { it.copy(autoMassageDelayMin = m) } },
                )
            }
        }
    } else {
        @Composable
        fun ClassicToggle(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text(subtitle, fontSize = 11.5.sp, color = Brand.muted)
                }
                Switch(
                    checked = checked,
                    onCheckedChange = onChange,
                    colors = brandSwitchColors(Brand.good),
                )
            }
        }
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeader(stringResource(R.string.rtd_title))
            CockpitCard {
                ClassicToggle(
                    title = stringResource(R.string.rtd_comfort_title),
                    subtitle = stringResource(R.string.rtd_comfort_sub),
                    checked = bridge.defaultComfortOnConnect,
                    onChange = { on -> updateLocal { it.copy(defaultComfortOnConnect = on) } },
                )
                ClassicToggle(
                    title = stringResource(R.string.rtd_climate_handoff_title),
                    subtitle = stringResource(R.string.rtd_climate_handoff_sub),
                    checked = bridge.preserveSmartClimateHandoff,
                    onChange = { on -> updateLocal { it.copy(preserveSmartClimateHandoff = on) } },
                )
                ClassicToggle(
                    title = stringResource(R.string.rtd_keep_recirc_title),
                    subtitle = stringResource(R.string.rtd_keep_recirc_sub),
                    checked = bridge.keepRecircOnAcOff,
                    onChange = { on -> updateLocal { it.copy(keepRecircOnAcOff = on) } },
                )
                ClassicToggle(
                    title = stringResource(R.string.rtd_seat_vent_title),
                    subtitle = stringResource(R.string.rtd_seat_vent_sub),
                    checked = bridge.autoSeatVentEnabled,
                    onChange = { on -> updateLocal { it.copy(autoSeatVentEnabled = on) } },
                )
                if (bridge.autoSeatVentEnabled) {
                    PresetChipRow(
                        label = stringResource(R.string.rtd_seat_vent_threshold),
                        options = ventOptions,
                        selected = bridge.autoSeatVentMinC,
                        onSelect = { c -> updateLocal { it.copy(autoSeatVentMinC = c) } },
                    )
                }
                ClassicToggle(
                    title = stringResource(R.string.rtd_seat_heat_title),
                    subtitle = stringResource(R.string.rtd_seat_heat_sub),
                    checked = bridge.autoSeatHeatEnabled,
                    onChange = { on -> updateLocal { it.copy(autoSeatHeatEnabled = on) } },
                )
                if (bridge.autoSeatHeatEnabled || bridge.autoSteerHeatEnabled) {
                    PresetChipRow(
                        label = stringResource(R.string.rtd_seat_heat_threshold),
                        options = heatOptions,
                        selected = bridge.autoSeatHeatMaxC,
                        onSelect = { c -> updateLocal { it.copy(autoSeatHeatMaxC = c) } },
                    )
                }
                ClassicToggle(
                    title = stringResource(R.string.rtd_steer_heat_title),
                    subtitle = stringResource(R.string.rtd_steer_heat_sub),
                    checked = bridge.autoSteerHeatEnabled,
                    onChange = { on -> updateLocal { it.copy(autoSteerHeatEnabled = on) } },
                )
                ClassicToggle(
                    title = stringResource(R.string.rtd_driver_massage_title),
                    subtitle = stringResource(R.string.rtd_driver_massage_sub),
                    checked = bridge.autoDriverMassageEnabled,
                    onChange = { on -> updateLocal { it.copy(autoDriverMassageEnabled = on) } },
                )
                if (bridge.autoDriverMassageEnabled) {
                    PresetChipRow(
                        label = stringResource(R.string.rtd_massage_delay_label),
                        options = massageOptions,
                        selected = bridge.autoMassageDelayMin,
                        onSelect = { m -> updateLocal { it.copy(autoMassageDelayMin = m) } },
                    )
                }
            }
        }
    }
}

@Composable
private fun StudioChoiceChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(10.dp)
    val bg = if (selected) Brand.accent.copy(alpha = 0.18f) else Brand.surface2
    val border = if (selected) Brand.accent else Brand.cardBorder
    val fg = if (selected) Brand.accent else Brand.muted
    Box(
        modifier = modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, border, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = fg,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun ClassicChoiceChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    StudioChoiceChip(text = text, selected = selected, onClick = onClick, modifier = modifier)
}

@Composable
internal fun syncPillInfo(bridge: CarBridgeConfig): Pair<String, androidx.compose.ui.graphics.Color> = when {
    bridge.syncingNow -> stringResource(R.string.car_bridge_sync_pill_syncing) to Brand.accent
    bridge.isOutdated -> stringResource(R.string.car_bridge_sync_pill_outdated) to Brand.crit
    bridge.hasSyncWarning -> stringResource(R.string.car_bridge_sync_pill_pending) to Brand.energy
    bridge.isSynced && bridge.lastSyncedAtMs > 0L -> stringResource(R.string.car_bridge_sync_pill_synced) to Brand.good
    else -> stringResource(R.string.car_bridge_sync_pill_idle) to Brand.muted
}

@Composable
internal fun syncDetailLine(bridge: CarBridgeConfig): String {
    val ctx = LocalContext.current
    val bridgeStore = remember(ctx) { CarBridgeStore.get(ctx) }
    return when {
        bridge.syncingNow -> stringResource(R.string.car_bridge_sync_triggered)
        bridge.isOutdated -> {
            val sinceMs = if (bridge.outdatedSinceMs > 0L) bridge.outdatedSinceMs else bridge.lastSyncAttemptAtMs
            val timeStr = if (sinceMs > 0L) SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(sinceMs)) else "—"
            val changedNames = bridgeStore.changedSectionIds(ctx).map { id ->
                when (id) {
                    CarBridgeStore.SEC_SUNSHADE -> ctx.getString(R.string.car_bridge_sec_sunshade)
                    CarBridgeStore.SEC_RTD -> ctx.getString(R.string.car_bridge_sec_rtd)
                    CarBridgeStore.SEC_DETER -> ctx.getString(R.string.car_bridge_sec_deter)
                    CarBridgeStore.SEC_VALET -> ctx.getString(R.string.car_bridge_sec_valet)
                    CarBridgeStore.SEC_AUTOSENTRY -> ctx.getString(R.string.car_bridge_sec_autosentry)
                    else -> id
                }
            }
            val base = if (changedNames.isNotEmpty()) {
                stringResource(R.string.car_bridge_sync_status_outdated_sections, timeStr, changedNames.joinToString(", "))
            } else {
                stringResource(R.string.car_bridge_sync_status_outdated, timeStr)
            }
            if (bridge.syncRequested && bridge.lastSyncError.isNotBlank()) {
                "$base · ${bridge.lastSyncError}"
            } else {
                base
            }
        }
        bridge.hasSyncWarning -> {
            val reason = bridge.lastSyncError.ifBlank { stringResource(R.string.car_bridge_sync_waiting_car) }
            if (bridge.lastSyncedAtMs > 0L) {
                val lastStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(bridge.lastSyncedAtMs))
                stringResource(R.string.car_bridge_sync_status_retry_failed, lastStr, reason)
            } else {
                stringResource(R.string.car_bridge_sync_status_pending, reason)
            }
        }
        bridge.lastSyncedAtMs > 0L -> {
            val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(bridge.lastSyncedAtMs))
            stringResource(R.string.car_bridge_sync_status_synced, timeStr)
        }
        else -> stringResource(R.string.car_bridge_sync_status_never)
    }
}
