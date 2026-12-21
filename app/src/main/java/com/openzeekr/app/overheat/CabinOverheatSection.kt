package com.openzeekr.app.overheat

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.Deps
import com.openzeekr.app.R
import com.openzeekr.app.autosunshade.AutoSunshadeStore
import com.openzeekr.app.autosunshade.SolarCalculator
import com.openzeekr.app.btautosentry.BtAutoSentryLocation
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.ui.CockpitCard
import com.openzeekr.app.ui.GhostButton
import com.openzeekr.app.ui.SectionHeader
import com.openzeekr.app.ui.StudioButton
import com.openzeekr.app.ui.StudioButtonStyle
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.StudioCardTitle
import com.openzeekr.app.ui.StudioDivider
import com.openzeekr.app.ui.StudioNote
import com.openzeekr.app.ui.StudioPill
import com.openzeekr.app.ui.StudioSlider
import com.openzeekr.app.ui.StudioSwitchRow
import com.openzeekr.app.ui.brandSwitchColors
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

/**
 * Self-contained Schedule-tab card for Two-Stage Cabin Overheat Protection (Trusted-Area Window
 * Vent + Public-Lot Sealed A/C).
 */
@Composable
fun CabinOverheatSection(
    deps: Deps,
    snackbar: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(ctx) { CabinOverheatStore.get(ctx) }
    val cfg by store.state.collectAsState()
    val appCfg by deps.config.config.collectAsState()
    val sunshadeCfg by remember(ctx) { AutoSunshadeStore.get(ctx) }.state.collectAsState()
    val vehicleStatus by deps.vehicleState.state.collectAsState()
    var checking by remember { mutableStateOf(false) }
    val (tuningExpanded, toggleTuningExpanded) = com.openzeekr.app.ui.rememberPersistentExpanded(
        com.openzeekr.app.ui.UiCollapseStore.KEY_AUTO_OVERHEAT_TUNING,
        false,
    )
    val tuningSummary = remember(cfg.safeZoneVentEnabled, cfg.ventThresholdC, cfg.acThresholdC, cfg.minSocPct) {
        if (cfg.safeZoneVentEnabled) {
            "${cfg.ventThresholdC}°C · ${cfg.acThresholdC}°C · ${cfg.minSocPct}%"
        } else {
            "${cfg.acThresholdC}°C · ${cfg.minSocPct}%"
        }
    }

    fun runManualCheck() {
        if (checking) return
        checking = true
        scope.launch {
            try {
                val summary = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    CabinOverheatWorker.runCheck(ctx, deps, isManual = true)
                }
                if (summary.isNotBlank()) snackbar(summary)
            } finally {
                checking = false
            }
        }
    }
    val daylightLabel = remember(
        sunshadeCfg.cachedLat,
        sunshadeCfg.cachedLon,
        sunshadeCfg.amCloseElevDeg,
        sunshadeCfg.pmOpenElevDeg,
        vehicleStatus?.basicVehicleStatus?.position,
    ) {
        val carCoords = BtAutoSentryLocation.extractTrustedCarCoords(vehicleStatus?.basicVehicleStatus?.position)
        val lat = carCoords?.first ?: sunshadeCfg.cachedLat ?: Double.NaN
        val lon = carCoords?.second ?: sunshadeCfg.cachedLon ?: Double.NaN
        val today = SolarCalculator.computeDayByElevation(
            date = LocalDate.now(),
            zone = ZoneId.systemDefault(),
            latDeg = lat,
            lonDeg = lon,
            amCloseElevDeg = sunshadeCfg.amCloseElevDeg,
            pmOpenElevDeg = sunshadeCfg.pmOpenElevDeg,
        )
        val fmt = DateTimeFormatter.ofPattern("HH:mm")
        ctx.getString(R.string.overheat_daylight_window, today.sunrise.format(fmt), today.sunset.format(fmt))
    }

    fun applyEnabled(on: Boolean) {
        store.update { it.copy(enabled = on) }
        if (on) {
            if (!AutoSunshadeStore.get(ctx).isCarBtCurrentlyConnected(ctx)) {
                CabinOverheatWorker.startParkedWatch(ctx)
            }
        } else {
            CabinOverheatWorker.stopParkedWatch(ctx)
            CabinOverheatWorker.cancelUrgentClose(ctx)
            com.openzeekr.app.resilience.AutomationStatusNotifier.dismiss(ctx, CabinOverheatWorker.NOTIF_ID_RESULT)
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        applyEnabled(true)
    }

    fun setEnabled(on: Boolean) {
        if (on) {
            val missing = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    !BtAutoSentryStore.hasBluetoothConnectPermission(ctx)
                ) {
                    add(Manifest.permission.BLUETOOTH_CONNECT)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    !com.openzeekr.app.resilience.AutomationStatusNotifier.canPost(ctx)
                ) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            if (missing.isNotEmpty()) {
                permLauncher.launch(missing.toTypedArray())
                return
            }
        }
        applyEnabled(on)
    }

    if (Brand.isStudio) {
        StudioCard(modifier) {
            StudioCardTitle(
                stringResource(R.string.overheat_title),
                stringResource(R.string.overheat_sub),
            ) {
                StudioPill(
                    stringResource(if (cfg.enabled) R.string.vehicle_state_on else R.string.sec_off),
                    if (cfg.enabled) Brand.good else Brand.muted,
                )
            }

            StudioSwitchRow(
                title = stringResource(R.string.overheat_toggle),
                checked = cfg.enabled,
                subtitle = cfg.lastSummary.ifBlank { if (cfg.enabled) null else daylightLabel },
                onCheckedChange = ::setEnabled,
            )

            if (cfg.enabled) {
                Text(daylightLabel, fontSize = 11.5.sp, color = Brand.muted)
                StudioDivider()
                StudioSwitchRow(
                    title = stringResource(R.string.overheat_safe_vent_title),
                    checked = cfg.safeZoneVentEnabled,
                    subtitle = stringResource(R.string.overheat_safe_vent_sub),
                    onCheckedChange = { on -> store.update { it.copy(safeZoneVentEnabled = on) } },
                )

                if (cfg.safeZoneVentEnabled && appCfg.sentryExclusionZones.isEmpty()) {
                    StudioNote(stringResource(R.string.overheat_no_safe_zones_note), icon = Icons.Outlined.Shield)
                }

                com.openzeekr.app.ui.CollapsibleTuningDrawer(
                    title = stringResource(R.string.overheat_tuning_drawer_title),
                    summary = tuningSummary,
                    expanded = tuningExpanded,
                    onToggle = toggleTuningExpanded,
                ) {
                    if (cfg.safeZoneVentEnabled) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    stringResource(R.string.overheat_vent_thresh_label),
                                    fontSize = 12.5.sp,
                                    color = Brand.muted,
                                )
                                Text("${cfg.ventThresholdC} °C", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Brand.text)
                            }
                            StudioSlider(
                                value = cfg.ventThresholdC.toFloat(),
                                onValueChange = { v -> store.update { it.copy(ventThresholdC = v.roundToInt()) } },
                                valueRange = CabinOverheatStore.MIN_VENT_C.toFloat()..CabinOverheatStore.MAX_VENT_C.toFloat(),
                                steps = 9,
                            )
                        }
                    }

                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                stringResource(R.string.overheat_ac_thresh_label),
                                fontSize = 12.5.sp,
                                color = Brand.muted,
                            )
                            Text("${cfg.acThresholdC} °C", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Brand.accent)
                        }
                        StudioSlider(
                            value = cfg.acThresholdC.toFloat(),
                            onValueChange = { v -> store.update { it.copy(acThresholdC = v.roundToInt()) } },
                            valueRange = CabinOverheatStore.MIN_AC_C.toFloat()..CabinOverheatStore.MAX_AC_C.toFloat(),
                            steps = 9,
                        )
                    }

                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                stringResource(R.string.overheat_soc_floor_label),
                                fontSize = 12.5.sp,
                                color = Brand.muted,
                            )
                            Text("${cfg.minSocPct}%", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Brand.text)
                        }
                        StudioSlider(
                            value = cfg.minSocPct.toFloat(),
                            onValueChange = { v -> store.update { it.copy(minSocPct = (v / 5f).roundToInt() * 5) } },
                            valueRange = CabinOverheatStore.MIN_SOC_FLOOR.toFloat()..CabinOverheatStore.MAX_SOC_FLOOR.toFloat(),
                            steps = 4,
                        )
                    }
                }

                StudioButton(
                    text = stringResource(if (checking) R.string.overheat_checking_toast else R.string.overheat_check_now),
                    modifier = Modifier.fillMaxWidth(),
                    style = StudioButtonStyle.Tonal,
                    busy = checking,
                    enabled = !checking,
                    onClick = ::runManualCheck,
                )
            }
        }
    } else {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeader(stringResource(R.string.overheat_title))
            CockpitCard {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.overheat_toggle), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            cfg.lastSummary.ifBlank { stringResource(R.string.overheat_sub) },
                            color = Brand.muted,
                            fontSize = 11.5.sp,
                        )
                    }
                    Switch(checked = cfg.enabled, onCheckedChange = ::setEnabled, colors = brandSwitchColors(Brand.good))
                }
                if (cfg.enabled) {
                    Text(daylightLabel, color = Brand.muted, fontSize = 11.sp)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.overheat_safe_vent_title), fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                            Text(stringResource(R.string.overheat_safe_vent_sub), color = Brand.muted, fontSize = 11.sp)
                        }
                        Switch(
                            checked = cfg.safeZoneVentEnabled,
                            onCheckedChange = { on -> store.update { it.copy(safeZoneVentEnabled = on) } },
                            colors = brandSwitchColors(),
                        )
                    }
                    if (cfg.safeZoneVentEnabled && appCfg.sentryExclusionZones.isEmpty()) {
                        Text(
                            stringResource(R.string.overheat_no_safe_zones_note),
                            fontSize = 11.sp,
                            color = Brand.energy,
                        )
                    }
                    com.openzeekr.app.ui.CollapsibleTuningDrawer(
                        title = stringResource(R.string.overheat_tuning_drawer_title),
                        summary = tuningSummary,
                        expanded = tuningExpanded,
                        onToggle = toggleTuningExpanded,
                    ) {
                        if (cfg.safeZoneVentEnabled) {
                            Text("${stringResource(R.string.overheat_vent_thresh_label)}: ${cfg.ventThresholdC} °C", fontSize = 12.sp, color = Brand.muted)
                            Slider(
                                value = cfg.ventThresholdC.toFloat(),
                                onValueChange = { v -> store.update { it.copy(ventThresholdC = v.roundToInt()) } },
                                valueRange = CabinOverheatStore.MIN_VENT_C.toFloat()..CabinOverheatStore.MAX_VENT_C.toFloat(),
                                steps = 9,
                            )
                        }
                        Text("${stringResource(R.string.overheat_ac_thresh_label)}: ${cfg.acThresholdC} °C", fontSize = 12.sp, color = Brand.muted)
                        Slider(
                            value = cfg.acThresholdC.toFloat(),
                            onValueChange = { v -> store.update { it.copy(acThresholdC = v.roundToInt()) } },
                            valueRange = CabinOverheatStore.MIN_AC_C.toFloat()..CabinOverheatStore.MAX_AC_C.toFloat(),
                            steps = 9,
                        )
                        Text("${stringResource(R.string.overheat_soc_floor_label)}: ${cfg.minSocPct}%", fontSize = 12.sp, color = Brand.muted)
                        Slider(
                            value = cfg.minSocPct.toFloat(),
                            onValueChange = { v -> store.update { it.copy(minSocPct = (v / 5f).roundToInt() * 5) } },
                            valueRange = CabinOverheatStore.MIN_SOC_FLOOR.toFloat()..CabinOverheatStore.MAX_SOC_FLOOR.toFloat(),
                            steps = 4,
                        )
                    }
                    GhostButton(
                        stringResource(if (checking) R.string.overheat_checking_toast else R.string.overheat_check_now),
                        Modifier.fillMaxWidth(),
                        enabled = !checking,
                    ) {
                        runManualCheck()
                    }
                }
            }
        }
    }
}
