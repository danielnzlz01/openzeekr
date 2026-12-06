package com.openzeekr.app.foldable

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.Deps
import com.openzeekr.app.R
import com.openzeekr.app.carbridge.CarBridgeStore
import com.openzeekr.app.carbridge.CarBridgeSyncWorker
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.config.Units
import com.openzeekr.app.parkeddrain.ParkedDrainStore
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.ui.CockpitCard
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.StudioPill
import com.openzeekr.app.ui.syncPillInfo
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Compact **Live Car Status Glance** sidebar shown on the right (`38%`) alongside single-column
 * upstream utility tabs (`Schedule`, `Key`, `Updates`, `AA`, `Settings`) when unfolded.
 *
 * Keeps upstream screens at their natural ~400 dp design width (no giant stretched buttons or
 * awkward black margins) while giving instant visibility into Battery/Range, Lock/Sentry/Mirrors/
 * Temps, Car Sync status, and Parked Drain without burning any background network quota.
 */
@Composable
fun FoldableCarGlancePane(
    deps: Deps,
    snackbar: (String) -> Unit,
    onOpenVehicle: () -> Unit,
    onOpenTelemetry: () -> Unit,
    onOpenParking: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by deps.vehicleState.state.collectAsState()
    val appCfg by deps.config.config.collectAsState()
    val bridgeStore = remember(ctx) { CarBridgeStore.get(ctx) }
    val bridge by bridgeStore.state.collectAsState()
    val live by bridgeStore.liveStatus.collectAsState()
    val ntfyCfg by remember(ctx) { SentryNtfyStore.get(ctx).state }.collectAsState()
    val drainCfg by remember(ctx) { ParkedDrainStore.get(ctx).state }.collectAsState()

    var refreshing by remember { mutableStateOf(false) }

    val elec = status?.additionalVehicleStatus?.electricVehicleStatus
    val safety = status?.additionalVehicleStatus?.drivingSafetyStatus
    val climate = status?.additionalVehicleStatus?.climateStatus
    val basic = status?.basicVehicleStatus

    val liveFresh = live?.takeIf { it.isFresh() }
    val socPct: Int? = liveFresh?.soc
        ?: (elec?.stateOfCharge?.takeIf { it.isNotBlank() } ?: elec?.chargeLevel)?.toFloatOrNull()?.roundToInt()
        ?: live?.soc
    val rangeKm: Int? = liveFresh?.rangeKm?.takeIf { it > 0 }
        ?: elec?.distanceToEmptyOnBatteryOnly?.takeIf { it.isNotBlank() && it != "0" }?.toFloatOrNull()?.roundToInt()
        ?: basic?.distanceToEmpty?.toFloatOrNull()?.roundToInt()
        ?: live?.rangeKm?.takeIf { it > 0 }
    val rangeDisplay = rangeKm?.let { km ->
        val converted = Units.distanceValue(km.toDouble(), appCfg.distanceUnit).roundToInt()
        "$converted ${Units.distanceSuffix(appCfg.distanceUnit)}"
    }

    val charging = elec?.chargingActive == true
    val driving = (basic?.engineStatus?.let { it.isNotBlank() && !it.equals("engine-off", ignoreCase = true) } == true) ||
        (liveFresh?.speedKmh ?: 0) > 0 ||
        (liveFresh?.gear?.let { it != "P" && it.isNotBlank() } == true)
    val statePillText = when {
        charging -> stringResource(R.string.foldable_glance_charging)
        driving -> stringResource(R.string.foldable_glance_driving)
        else -> stringResource(R.string.foldable_glance_parked)
    }
    val statePillColor = when {
        charging -> Brand.energy
        driving -> Brand.accent
        else -> Brand.good
    }

    val locked: Boolean? = liveFresh?.locked ?: safety?.centralLockingStatus?.let { it == "1" } ?: live?.locked
    val sentryCode: Int? = live?.sentry
    val mirrorsFolded: Boolean? = live?.mirrorsFolded
    val anyDoorOpen: Boolean? = live?.anyDoorOpen
    val cabinC: Double? = liveFresh?.cabinC ?: climate?.interiorTemp?.toDoubleOrNull() ?: live?.cabinC
    val outC: Double? = liveFresh?.outC ?: climate?.exteriorTemp?.toDoubleOrNull() ?: live?.outC

    fun refreshLive() {
        if (!ntfyCfg.isConfigured || refreshing) return
        val now = System.currentTimeMillis()
        if (now - bridgeStore.lastTelemetryRefreshTapMs < 5_000L) {
            snackbar(ctx.getString(R.string.telemetry_cooldown_toast))
            return
        }
        bridgeStore.lastTelemetryRefreshTapMs = now
        refreshing = true
        scope.launch {
            val reply = withContext(Dispatchers.IO) {
                val btReply = CarBtBridgeClient.requestLiveStatusWithRaw(ctx, ntfyCfg.topic)
                if (btReply != null) {
                    btReply.copy(status = btReply.status.copy(transport = "bt"))
                } else {
                    SentryNtfyClient.requestLiveStatusWithRaw(ntfyCfg.serverUrl, ntfyCfg.topic)
                        ?.also { CarBtBridgeClient.noteTransport("ntfy") }
                        ?.let { it.copy(status = it.status.copy(transport = "ntfy")) }
                }
            }
            bridgeStore.lastTelemetryRefreshTapMs = System.currentTimeMillis()
            refreshing = false
            if (reply != null) {
                bridgeStore.updateLiveStatus(reply.status, reply.rawJson)
                if (bridgeStore.current().syncRequested) {
                    CarBridgeSyncWorker.flushIfPendingOnCarAwake(ctx)
                }
            } else {
                snackbar(ctx.getString(R.string.live_dash_offline_toast))
            }
        }
    }

    fun triggerSyncNow() {
        bridgeStore.markDirty(requestSync = true)
        CarBridgeSyncWorker.syncNow(ctx, force = true)
        snackbar(ctx.getString(R.string.car_bridge_sync_triggered))
    }

    val cardContent: @Composable () -> Unit = {
        // 1. Live Vehicle Snapshot card
        GlanceCardShell {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    stringResource(R.string.foldable_glance_title),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.muted,
                )
                if (Brand.isStudio) {
                    StudioPill(statePillText, statePillColor)
                } else {
                    Text(statePillText, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = statePillColor)
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = socPct?.let { "$it%" } ?: "—",
                    fontFamily = Brand.display,
                    fontSize = 32.sp,
                    fontWeight = FontWeight.Bold,
                    color = if ((socPct ?: 100) <= 20) Brand.crit else Brand.text,
                )
                if (rangeDisplay != null) {
                    Text(
                        text = rangeDisplay,
                        fontFamily = Brand.display,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Brand.accent,
                        modifier = Modifier.padding(bottom = 5.dp),
                    )
                }
            }

            // 2-column compact status chips
            val chips = buildList {
                locked?.let {
                    add(
                        GlanceChipData(
                            stringResource(R.string.telemetry_lbl_lock),
                            stringResource(if (it) R.string.telemetry_locked else R.string.telemetry_unlocked),
                            if (it) Brand.good else Brand.energy,
                        ),
                    )
                }
                sentryCode?.let { code ->
                    val (lbl, col) = when (code) {
                        4 -> stringResource(R.string.live_dash_sentry_alarm) to Brand.crit
                        3 -> stringResource(R.string.live_dash_sentry_alert) to Brand.energy
                        2 -> stringResource(R.string.live_dash_sentry_armed) to Brand.good
                        1 -> stringResource(R.string.telemetry_sentry_standby) to Brand.accent
                        else -> stringResource(R.string.telemetry_off) to Brand.muted
                    }
                    add(GlanceChipData(stringResource(R.string.telemetry_lbl_sentry), lbl, col))
                }
                mirrorsFolded?.let { folded ->
                    add(
                        GlanceChipData(
                            stringResource(R.string.telemetry_lbl_mirrors),
                            stringResource(if (folded) R.string.telemetry_mirrors_folded else R.string.telemetry_mirrors_open),
                            if (folded) Brand.good else Brand.accent,
                        ),
                    )
                }
                anyDoorOpen?.let { open ->
                    add(
                        GlanceChipData(
                            stringResource(R.string.foldable_glance_doors_lbl),
                            stringResource(if (open) R.string.foldable_glance_doors_open else R.string.foldable_glance_doors_all_closed),
                            if (open) Brand.energy else Brand.good,
                        ),
                    )
                }
                cabinC?.let {
                    add(GlanceChipData(stringResource(R.string.telemetry_lbl_cabin), String.format(Locale.US, "%.1f°C", it), Brand.accent))
                }
                outC?.let {
                    add(GlanceChipData(stringResource(R.string.telemetry_lbl_outside), String.format(Locale.US, "%.1f°C", it), Brand.muted))
                }
            }
            if (chips.isNotEmpty()) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    chips.chunked(2).forEach { pair ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            GlanceMiniChip(pair[0], Modifier.weight(1f))
                            if (pair.size == 2) {
                                GlanceMiniChip(pair[1], Modifier.weight(1f))
                            } else {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }

            if (ntfyCfg.isConfigured) {
                GlanceActionPill(
                    label = stringResource(R.string.telemetry_refresh_btn),
                    icon = Icons.Filled.Refresh,
                    busy = refreshing,
                    tint = Brand.text,
                    onClick = ::refreshLive,
                )
            }
        }

        // 2. Car Sync + Active Parked Drain status card
        if (ntfyCfg.isConfigured || drainCfg.activeSession != null) {
            GlanceCardShell {
                if (ntfyCfg.isConfigured) {
                    val (pillText, pillColor) = syncPillInfo(bridge)
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            stringResource(R.string.car_bridge_sync_title),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Brand.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(end = 6.dp),
                        )
                        if (Brand.isStudio) {
                            StudioPill(pillText, pillColor)
                        } else {
                            Text(pillText, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = pillColor)
                        }
                    }
                    if (bridge.isOutdated || bridge.hasSyncWarning || bridge.pendingSync) {
                        GlanceActionPill(
                            label = stringResource(R.string.car_bridge_sync_now_btn),
                            icon = Icons.Filled.Sync,
                            busy = bridge.syncingNow,
                            tint = Brand.accent,
                            onClick = ::triggerSyncNow,
                        )
                    }
                }
                val activePark = drainCfg.activeSession
                if (activePark != null && drainCfg.enabled) {
                    val elapsed = ParkedDrainStore.formatDuration(activePark.elapsedMs(System.currentTimeMillis()))
                    val lossText = activePark.currentDrainSocPct()?.let { " · -${String.format(Locale.US, "%.0f", it)}%" }.orEmpty()
                    Text(
                        text = "${stringResource(R.string.drain_pill_parked, elapsed)}$lossText",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = Brand.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // 3. Quick Jump card
        GlanceCardShell {
            Text(
                stringResource(R.string.foldable_glance_quick_nav),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = Brand.muted,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                GlanceJumpTile(
                    icon = Icons.Filled.DirectionsCar,
                    label = stringResource(R.string.nav_tab_vehicle),
                    onClick = onOpenVehicle,
                    modifier = Modifier.weight(1f),
                )
                GlanceJumpTile(
                    icon = Icons.Filled.Speed,
                    label = stringResource(R.string.foldable_companion_telemetry),
                    onClick = onOpenTelemetry,
                    modifier = Modifier.weight(1f),
                )
                GlanceJumpTile(
                    icon = Icons.Filled.LocationOn,
                    label = stringResource(R.string.foldable_companion_parking),
                    onClick = onOpenParking,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        cardContent()
    }
}

@Composable
private fun GlanceCardShell(content: @Composable () -> Unit) {
    if (Brand.isStudio) {
        StudioCard(padding = PaddingValues(14.dp), spacing = 10.dp, radius = 20.dp) {
            content()
        }
    } else {
        CockpitCard {
            content()
        }
    }
}

private data class GlanceChipData(
    val label: String,
    val value: String,
    val color: Color,
)

@Composable
private fun GlanceMiniChip(data: GlanceChipData, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(10.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(data.color.copy(alpha = 0.11f))
            .border(0.5.dp, data.color.copy(alpha = 0.22f), shape)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Text(data.label, fontSize = 10.sp, color = Brand.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(data.value, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = data.color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun GlanceActionPill(
    label: String,
    icon: ImageVector,
    busy: Boolean,
    tint: Color,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Brand.surface2)
            .border(1.dp, Brand.cardBorder, shape)
            .clickable(enabled = !busy, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (busy) {
            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = Brand.accent)
        } else {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(15.dp))
        }
        Spacer(Modifier.size(6.dp))
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun GlanceJumpTile(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(Brand.surface2)
            .border(1.dp, Brand.cardBorder, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(icon, contentDescription = label, tint = Brand.accent, modifier = Modifier.size(18.dp))
        Text(label, fontSize = 10.sp, fontWeight = FontWeight.Medium, color = Brand.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
