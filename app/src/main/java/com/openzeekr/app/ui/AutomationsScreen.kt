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
) {
    if (Brand.isStudio) {
        StudioPage(modifier) {
            StudioPageHeader(
                stringResource(R.string.nav_tab_automations),
                stringResource(R.string.automations_subtitle),
            )
            CarBridgeSyncCard(snackbar = snackbar)
            SmartReadyToDriveSection(snackbar = snackbar)
            AutoSunshadeSection(deps, snackbar)
            CabinOverheatSection(deps, snackbar)
            ValetModeSection(deps, snackbar)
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
            SmartReadyToDriveSection(snackbar = snackbar)
            AutoSunshadeSection(deps, snackbar)
            CabinOverheatSection(deps, snackbar)
            ValetModeSection(deps, snackbar)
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

    val (pillText, pillColor) = syncPillInfo(bridge)
    val detailLine = syncDetailLine(bridge)

    fun triggerSync() {
        bridgeStore.markDirty()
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
                Text(detailLine, fontSize = 12.5.sp, color = if (bridge.pendingSync) Brand.energy else Brand.muted)
                StudioButton(
                    text = stringResource(R.string.car_bridge_sync_now_btn),
                    modifier = Modifier.fillMaxWidth(),
                    style = StudioButtonStyle.Tonal,
                    busy = bridge.syncingNow,
                    onClick = ::triggerSync,
                )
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
                            color = if (bridge.pendingSync) Brand.energy else Brand.muted,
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
    snackbar: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val bridgeStore = remember(ctx) { CarBridgeStore.get(ctx) }
    val bridge by bridgeStore.state.collectAsState()
    val ntfyCfg by remember(ctx) { SentryNtfyStore.get(ctx).state }.collectAsState()

    fun updateAndSync(transform: (CarBridgeConfig) -> CarBridgeConfig) {
        bridgeStore.updateCarSetting(transform = transform)
        if (ntfyCfg.isConfigured) {
            CarBridgeSyncWorker.syncNow(ctx, force = true)
            snackbar(ctx.getString(R.string.car_bridge_sync_triggered))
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
                onCheckedChange = { on -> updateAndSync { it.copy(defaultComfortOnConnect = on) } },
            )
            StudioDivider()
            StudioSwitchRow(
                title = stringResource(R.string.rtd_climate_handoff_title),
                checked = bridge.preserveSmartClimateHandoff,
                subtitle = stringResource(R.string.rtd_climate_handoff_sub),
                onCheckedChange = { on -> updateAndSync { it.copy(preserveSmartClimateHandoff = on) } },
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
                        onCheckedChange = { on -> updateAndSync { it.copy(defaultComfortOnConnect = on) } },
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
                        onCheckedChange = { on -> updateAndSync { it.copy(preserveSmartClimateHandoff = on) } },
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
    bridge.pendingSync -> stringResource(R.string.car_bridge_sync_pill_pending) to Brand.energy
    bridge.isSynced -> stringResource(R.string.car_bridge_sync_pill_synced) to Brand.good
    else -> stringResource(R.string.car_bridge_sync_pill_idle) to Brand.muted
}

@Composable
internal fun syncDetailLine(bridge: CarBridgeConfig): String {
    val ctx = LocalContext.current
    return when {
        bridge.syncingNow -> stringResource(R.string.car_bridge_sync_triggered)
        bridge.pendingSync -> {
            val reason = bridge.lastSyncError.ifBlank { ctx.getString(R.string.car_bridge_sync_waiting_car) }
            stringResource(R.string.car_bridge_sync_status_pending, reason)
        }
        bridge.lastSyncedAtMs > 0L -> {
            val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(bridge.lastSyncedAtMs))
            stringResource(R.string.car_bridge_sync_status_synced, timeStr)
        }
        else -> stringResource(R.string.car_bridge_sync_status_never)
    }
}
