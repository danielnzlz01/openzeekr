package com.openzeekr.app.parkgate

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.FilterChip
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
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.resilience.AutomationStatusNotifier
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.StudioDivider
import com.openzeekr.app.ui.StudioNote
import com.openzeekr.app.ui.StudioSwitchRow
import com.openzeekr.app.ui.brandSwitchColors
import com.openzeekr.app.ui.theme.Brand
import java.util.Locale

/**
 * Security-tab UI for Manual Valet Mode & Park Gate extended-wait settings (Plan v3 Part D).
 * Renders both Studio (`Brand.isStudio`) and Classic themes.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ValetModeSection(
    deps: Deps,
    snackbar: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val store = remember(context) { ValetModeStore.get(context) }
    val cfg by store.state.collectAsState()
    val liveStatus by deps.vehicleState.state.collectAsState()

    fun enableValetNow() {
        val cachedOdo = liveStatus?.additionalVehicleStatus?.maintenanceStatus?.odometer
        val label = BtAutoSentryStore.get(context).current().deviceName.ifBlank { "Zeekr" }
        ParkGateWorker.startValetFromUser(
            context = context,
            deviceName = label,
            initialOdometerKm = cachedOdo,
            delaySec = 10,
        )
        snackbar(context.getString(R.string.valet_snackbar_enabled))
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        enableValetNow()
    }

    val onToggleValet: (Boolean) -> Unit = { wantOn ->
        if (wantOn) {
            val missing = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    !BtAutoSentryStore.hasBluetoothConnectPermission(context)
                ) {
                    add(Manifest.permission.BLUETOOTH_CONNECT)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    !AutomationStatusNotifier.canPost(context)
                ) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            if (missing.isNotEmpty()) {
                permLauncher.launch(missing.toTypedArray())
            } else {
                enableValetNow()
            }
        } else {
            ParkGateWorker.stopValetFromUser(
                context = context,
                finalOdometerKm = liveStatus?.additionalVehicleStatus?.maintenanceStatus?.odometer,
            )
            snackbar(context.getString(R.string.valet_snackbar_disabled))
        }
    }

    val active = cfg.activeSession
    val phaseLabel = when (active?.phase) {
        ValetPhase.HANDED -> stringResource(R.string.valet_phase_handed)
        ValetPhase.MOVING -> stringResource(R.string.valet_phase_moving)
        ValetPhase.SETTLED -> stringResource(R.string.valet_phase_settled)
        ValetPhase.SECURED -> stringResource(R.string.valet_phase_secured)
        ValetPhase.FORGOT_LOCK -> stringResource(R.string.valet_phase_forgot_lock)
        ValetPhase.OPEN_PART -> stringResource(R.string.valet_phase_open_part)
        null -> ""
    }

    val kmMoved = if (active?.initialOdometerKm != null && active.lastOdometerKm != null) {
        String.format(Locale.US, "%.1f", (active.lastOdometerKm - active.initialOdometerKm).coerceAtLeast(0.0))
    } else {
        "0.0"
    }

    val bridgeStore = remember(context) { com.openzeekr.app.carbridge.CarBridgeStore.get(context) }
    val bridge by bridgeStore.state.collectAsState()
    val ntfyCfg by remember(context) { com.openzeekr.app.sentryntfy.SentryNtfyStore.get(context).state }.collectAsState()

    fun updateCarValet(transform: (com.openzeekr.app.carbridge.CarBridgeConfig) -> com.openzeekr.app.carbridge.CarBridgeConfig) {
        bridgeStore.updateCarSetting(transform = transform)
        if (ntfyCfg.isConfigured) {
            bridgeStore.recomputeDirtyState(context)
        }
    }

    val valetGeoShort = when {
        bridge.valetGeofenceRadiusM <= 0 -> stringResource(R.string.telemetry_off)
        bridge.valetGeofenceRadiusM >= 1000 && bridge.valetGeofenceRadiusM % 1000 == 0 ->
            stringResource(R.string.valet_geofence_km_chip, bridge.valetGeofenceRadiusM / 1000)
        else -> stringResource(R.string.valet_geofence_m_chip, bridge.valetGeofenceRadiusM)
    }
    val valetDrawerSummary = stringResource(
        R.string.valet_drawer_summary_fmt,
        stringResource(if (cfg.unlockedAction == ValetUnlockedAction.AUTO) R.string.valet_action_auto_short else R.string.valet_action_ask_short),
        cfg.settledDelayMin,
        bridge.valetMaxSpeedKmh,
        valetGeoShort,
    )

    @Composable
    fun StatusBanner() {
        if (active != null) {
            Text(
                text = stringResource(
                    R.string.valet_live_stats,
                    active.movesCount,
                    kmMoved,
                    active.lockedByAppCount,
                    active.sentryAlarmsCount,
                ),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = Brand.good,
            )
        } else if (cfg.lastReturnSummary.isNotBlank()) {
            Text(
                text = stringResource(R.string.valet_last_summary_label, cfg.lastReturnSummary),
                fontSize = 12.sp,
                color = Brand.muted,
            )
        }
    }

    @Composable
    fun SettingsBody() {
        com.openzeekr.app.ui.PersistentCollapsibleDrawer(
            storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_AUTO_VALET_CFG,
            title = stringResource(R.string.valet_drawer_title),
            summary = valetDrawerSummary,
            defaultExpanded = false,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(R.string.valet_unlocked_action_label),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.text,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = cfg.unlockedAction == ValetUnlockedAction.ASK,
                        onClick = { store.update { it.copy(unlockedAction = ValetUnlockedAction.ASK) } },
                        label = { Text(stringResource(R.string.valet_action_ask), fontSize = 12.sp) },
                    )
                    FilterChip(
                        selected = cfg.unlockedAction == ValetUnlockedAction.AUTO,
                        onClick = { store.update { it.copy(unlockedAction = ValetUnlockedAction.AUTO) } },
                        label = { Text(stringResource(R.string.valet_action_auto), fontSize = 12.sp) },
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(R.string.valet_settled_delay_label),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.text,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ValetModeStore.SETTLED_DELAY_OPTIONS_MIN.forEach { mins ->
                        FilterChip(
                            selected = cfg.settledDelayMin == mins,
                            onClick = { store.update { it.copy(settledDelayMin = mins) } },
                            label = { Text(stringResource(R.string.valet_settled_min_chip, mins), fontSize = 12.sp) },
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(R.string.valet_auto_ext_wait_label),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.text,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val options = listOf(
                        30 to R.string.valet_ext_30m,
                        60 to R.string.valet_ext_1h,
                        120 to R.string.valet_ext_2h,
                        180 to R.string.valet_ext_3h,
                    )
                    options.forEach { (mins, resId) ->
                        FilterChip(
                            selected = cfg.autoExtendedWaitMin == mins,
                            onClick = { store.update { it.copy(autoExtendedWaitMin = mins) } },
                            label = { Text(stringResource(resId), fontSize = 12.sp) },
                        )
                    }
                }
            }

            // Offline Car-Side Valet Guard (synced to Zeekr Shortcut via car_cfg)
            StudioDivider()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.valet_car_guard_header),
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.accent,
                )
                Text(
                    stringResource(R.string.valet_car_guard_sub),
                    fontSize = 11.5.sp,
                    color = Brand.muted,
                )

                Text(
                    stringResource(R.string.valet_max_speed_label),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.text,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    com.openzeekr.app.carbridge.CarBridgeStore.VALET_SPEED_PRESETS_KMH.forEach { kmh ->
                        FilterChip(
                            selected = bridge.valetMaxSpeedKmh == kmh,
                            onClick = { updateCarValet { it.copy(valetMaxSpeedKmh = kmh) } },
                            label = { Text(stringResource(R.string.valet_speed_chip, kmh), fontSize = 12.sp) },
                        )
                    }
                }

                Text(
                    stringResource(R.string.valet_geofence_label),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.text,
                )
                Text(
                    stringResource(R.string.valet_geofence_sub),
                    fontSize = 11.sp,
                    color = Brand.muted,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    com.openzeekr.app.carbridge.CarBridgeStore.VALET_GEOFENCE_PRESETS_M.forEach { meters ->
                        val label = when {
                            meters <= 0 -> stringResource(R.string.telemetry_off)
                            meters >= 1000 && meters % 1000 == 0 -> stringResource(R.string.valet_geofence_km_chip, meters / 1000)
                            else -> stringResource(R.string.valet_geofence_m_chip, meters)
                        }
                        FilterChip(
                            selected = bridge.valetGeofenceRadiusM == meters,
                            onClick = { updateCarValet { it.copy(valetGeofenceRadiusM = meters) } },
                            label = { Text(label, fontSize = 12.sp) },
                        )
                    }
                }

                Text(
                    stringResource(R.string.valet_idle_lock_label),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.text,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    com.openzeekr.app.carbridge.CarBridgeStore.VALET_IDLE_PRESETS_MIN.forEach { mins ->
                        FilterChip(
                            selected = bridge.valetAutoLockIdleMin == mins,
                            onClick = { updateCarValet { it.copy(valetAutoLockIdleMin = mins) } },
                            label = { Text(stringResource(R.string.valet_settled_min_chip, mins), fontSize = 12.sp) },
                        )
                    }
                }

                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.valet_enforce_comfort_title), fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                        Text(stringResource(R.string.valet_enforce_comfort_sub), fontSize = 11.sp, color = Brand.muted)
                    }
                    Switch(
                        checked = bridge.valetEnforceComfort,
                        onCheckedChange = { on -> updateCarValet { it.copy(valetEnforceComfort = on) } },
                        colors = brandSwitchColors(Brand.good),
                    )
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.valet_cabin_warn_title), fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                        Text(stringResource(R.string.valet_cabin_warn_sub), fontSize = 11.sp, color = Brand.muted)
                    }
                    Switch(
                        checked = bridge.valetCabinWarnings,
                        onCheckedChange = { on -> updateCarValet { it.copy(valetCabinWarnings = on) } },
                        colors = brandSwitchColors(Brand.good),
                    )
                }
            }

            if (Brand.isStudio) {
                StudioNote(
                    text = stringResource(R.string.valet_card_sub),
                    icon = Icons.Outlined.Info,
                )
            } else {
                Text(stringResource(R.string.valet_card_sub), fontSize = 11.sp, color = Brand.faint)
            }
        }
    }

    val subText = if (active != null) {
        stringResource(R.string.valet_active_sub_on, phaseLabel)
    } else {
        stringResource(R.string.valet_active_sub_off)
    }

    if (Brand.isStudio) {
        StudioCard(modifier = modifier) {
            StudioSwitchRow(
                title = stringResource(R.string.valet_card_title),
                checked = cfg.isValetActive,
                subtitle = subText,
                icon = Icons.Filled.VpnKey,
                onCheckedChange = onToggleValet,
            )
            StatusBanner()
            StudioDivider()
            SettingsBody()
        }
    } else {
        Column(
            modifier = modifier.fillMaxWidth().padding(vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.valet_card_title), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text(subText, color = Brand.muted, fontSize = 12.sp)
                }
                Switch(
                    checked = cfg.isValetActive,
                    onCheckedChange = onToggleValet,
                    colors = brandSwitchColors(Brand.good),
                )
            }
            StatusBanner()
            SettingsBody()
        }
    }
}
