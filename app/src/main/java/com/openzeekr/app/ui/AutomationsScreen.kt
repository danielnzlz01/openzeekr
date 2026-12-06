package com.openzeekr.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
        // Pair short cards together on top and tall cards (Auto Sunshade + Valet) side-by-side
        // underneath so neither column ever ends early leaving a large blank void when scrolled.
        com.openzeekr.app.foldable.AdaptivePairedRow(
            first = { SmartReadyToDriveSection(snackbar = snackbar) },
            second = { CabinOverheatSection(deps, snackbar) },
            spacing = gridSpacing,
        )
        com.openzeekr.app.foldable.AdaptivePairedRow(
            first = { AutoSunshadeSection(deps, snackbar) },
            second = { ValetModeSection(deps, snackbar) },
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
        }
    } else {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeader(stringResource(R.string.rtd_title))
            CockpitCard {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.rtd_comfort_title), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(stringResource(R.string.rtd_comfort_sub), fontSize = 11.5.sp, color = Brand.muted)
                    }
                    Switch(
                        checked = bridge.defaultComfortOnConnect,
                        onCheckedChange = { on -> updateLocal { it.copy(defaultComfortOnConnect = on) } },
                        colors = brandSwitchColors(Brand.good),
                    )
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.rtd_climate_handoff_title), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(stringResource(R.string.rtd_climate_handoff_sub), fontSize = 11.5.sp, color = Brand.muted)
                    }
                    Switch(
                        checked = bridge.preserveSmartClimateHandoff,
                        onCheckedChange = { on -> updateLocal { it.copy(preserveSmartClimateHandoff = on) } },
                        colors = brandSwitchColors(Brand.good),
                    )
                }
            }
        }
    }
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
