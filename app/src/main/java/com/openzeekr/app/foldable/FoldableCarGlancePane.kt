package com.openzeekr.app.foldable

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import com.openzeekr.app.carbridge.FieldSource
import com.openzeekr.app.carbridge.SourcedValue
import com.openzeekr.app.carbridge.TelemetryMerger
import com.openzeekr.app.config.Units
import com.openzeekr.app.parkeddrain.ParkedDrainStore
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.sentryntfy.SentryNtfyWorker
import com.openzeekr.app.ui.CockpitCard
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.StudioPill
import com.openzeekr.app.ui.syncPillInfo
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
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
    val cloudCtrl by deps.vehicleState.controlState.collectAsState()
    val cloudCtrlTsMs by deps.vehicleState.controlStateUpdatedAtMs.collectAsState()
    val appCfg by deps.config.config.collectAsState()
    val bridgeStore = remember(ctx) { CarBridgeStore.get(ctx) }
    val bridge by bridgeStore.state.collectAsState()
    val live by bridgeStore.liveStatus.collectAsState()
    val ntfyCfg by remember(ctx) { SentryNtfyStore.get(ctx).state }.collectAsState()
    val drainCfg by remember(ctx) { ParkedDrainStore.get(ctx).state }.collectAsState()

    androidx.compose.runtime.LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            runCatching { deps.vehicleState.refreshControlState() }
        }
    }

    var refreshing by remember { mutableStateOf(false) }

    val nowMs = System.currentTimeMillis()
    val merged = remember(live, status, cloudCtrl, cloudCtrlTsMs, nowMs) {
        TelemetryMerger.merge(
            car = live,
            cloud = status,
            nowMs = nowMs,
            cloudControlState = cloudCtrl,
            cloudControlStateTsMs = cloudCtrlTsMs,
        )
    }
    val elec = status?.additionalVehicleStatus?.electricVehicleStatus
    val basic = status?.basicVehicleStatus

    val socPct: Int? = merged.soc?.value
    val rangeKm: Int? = merged.rangeKm?.value
    val rangeDisplay = rangeKm?.let { km ->
        val converted = Units.distanceValue(km.toDouble(), appCfg.distanceUnit).roundToInt()
        "$converted ${Units.distanceSuffix(appCfg.distanceUnit)}"
    }

    val charging = elec?.chargingActive == true
    val driving = (basic?.engineStatus?.let { it.isNotBlank() && !it.equals("engine-off", ignoreCase = true) } == true) ||
        (merged.carIsLive && (live?.speedKmh ?: 0) > 0) ||
        (merged.carIsLive && live?.gear?.let { it != "P" && it.isNotBlank() } == true)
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

    fun refreshLive() {
        if (refreshing) return
        val now = System.currentTimeMillis()
        if (now - bridgeStore.lastTelemetryRefreshTapMs < 5_000L) {
            snackbar(ctx.getString(R.string.telemetry_cooldown_toast))
            return
        }
        bridgeStore.lastTelemetryRefreshTapMs = now
        refreshing = true
        scope.launch {
            if (!ntfyCfg.isConfigured) {
                val cloudOk = withContext(Dispatchers.IO) {
                    coroutineScope {
                        val sJob = async { runCatching { deps.vehicleState.refresh() } }
                        val cJob = async { runCatching { deps.vehicleState.refreshControlState() } }
                        sJob.await(); cJob.await()
                    }
                    deps.vehicleState.lastError == null && deps.vehicleState.state.value != null
                }
                bridgeStore.lastTelemetryRefreshTapMs = System.currentTimeMillis()
                refreshing = false
                snackbar(
                    ctx.getString(
                        if (cloudOk) R.string.telemetry_refresh_cloud_only else R.string.telemetry_refresh_both_offline,
                    ),
                )
                return@launch
            }

            val btReply = withContext(Dispatchers.IO) {
                CarBtBridgeClient.requestLiveStatusWithRaw(ctx, ntfyCfg.topic)
                    ?.let { it.copy(status = it.status.copy(transport = "bt")) }
            }
            if (btReply != null) {
                bridgeStore.updateLiveStatus(btReply.status, btReply.rawJson)
                if (bridgeStore.current().syncRequested) {
                    CarBridgeSyncWorker.flushIfPendingOnCarAwake(ctx)
                }
                launch(Dispatchers.IO) {
                    runCatching { deps.vehicleState.refresh() }
                    runCatching { deps.vehicleState.refreshControlState() }
                }
                bridgeStore.lastTelemetryRefreshTapMs = System.currentTimeMillis()
                refreshing = false
                snackbar(ctx.getString(R.string.telemetry_refresh_live_fmt, "BT"))
                return@launch
            }

            val (ntfyReply, cloudOk) = withContext(Dispatchers.IO) {
                coroutineScope {
                    val carJob = async {
                        SentryNtfyClient.requestLiveStatusWithRaw(ntfyCfg.serverUrl, ntfyCfg.topic)
                            ?.also { CarBtBridgeClient.noteTransport("ntfy") }
                            ?.let { it.copy(status = it.status.copy(transport = "ntfy")) }
                    }
                    val cloudJob = async {
                        runCatching { deps.vehicleState.refresh() }
                        deps.vehicleState.lastError == null && deps.vehicleState.state.value != null
                    }
                    val ctrlJob = async {
                        runCatching { deps.vehicleState.refreshControlState() }
                    }
                    val carRes = carJob.await()
                    val cOk = cloudJob.await()
                    ctrlJob.await()
                    carRes to cOk
                }
            }
            if (ntfyReply != null) {
                bridgeStore.updateLiveStatus(ntfyReply.status, ntfyReply.rawJson)
                if (bridgeStore.current().syncRequested) {
                    CarBridgeSyncWorker.flushIfPendingOnCarAwake(ctx)
                }
                bridgeStore.lastTelemetryRefreshTapMs = System.currentTimeMillis()
                refreshing = false
                snackbar(ctx.getString(R.string.telemetry_refresh_live_fmt, "ntfy"))
                return@launch
            }

            val passive = withContext(Dispatchers.IO) {
                val polled = SentryNtfyClient.pollMessages(ntfyCfg.serverUrl, ntfyCfg.topic, "12h").getOrNull()
                if (!polled.isNullOrEmpty()) {
                    SentryNtfyWorker.ingestSilentCarMessages(ctx, polled)
                } else {
                    SentryNtfyWorker.PassiveIngestResult()
                }
            }
            bridgeStore.lastTelemetryRefreshTapMs = System.currentTimeMillis()
            refreshing = false
            val latestCar = bridgeStore.currentLiveStatus()
            val carClock = latestCar?.let {
                SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(CarBridgeStore.effectiveTimestampMs(it)))
            }
            val msg = when {
                cloudOk && passive.statusUpdated && passive.statusIsParkSnap && carClock != null ->
                    ctx.getString(R.string.telemetry_refresh_cloud_park_fmt, carClock)
                cloudOk && carClock != null ->
                    ctx.getString(R.string.telemetry_refresh_cloud_cached_fmt, carClock)
                cloudOk ->
                    ctx.getString(R.string.telemetry_refresh_cloud_only)
                passive.statusUpdated && carClock != null ->
                    ctx.getString(R.string.telemetry_refresh_cloud_park_fmt, carClock)
                else ->
                    ctx.getString(R.string.telemetry_refresh_both_offline)
            }
            snackbar(msg)
        }
    }

    fun triggerSyncNow() {
        bridgeStore.markDirty(requestSync = true)
        CarBridgeSyncWorker.syncNow(ctx, force = true)
        snackbar(ctx.getString(R.string.car_bridge_sync_triggered))
    }

    fun glanceTag(sv: SourcedValue<*>?): Pair<String, Color>? {
        if (sv == null) return null
        return when (sv.source) {
            FieldSource.CLOUD_LIVE -> ctx.getString(R.string.telemetry_tag_cloud) to Brand.accent
            FieldSource.CAR_LIVE -> null
            FieldSource.CAR_CACHED -> {
                val clock = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(sv.timestampMs))
                val label = if (merged.carIsParkSnap) {
                    ctx.getString(R.string.telemetry_tag_park_fmt, clock)
                } else {
                    clock
                }
                label to Brand.energy
            }
        }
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
                merged.locked?.let { sv ->
                    val tag = glanceTag(sv)
                    add(
                        GlanceChipData(
                            stringResource(R.string.telemetry_lbl_lock),
                            stringResource(if (sv.value) R.string.telemetry_locked else R.string.telemetry_unlocked),
                            if (sv.value) Brand.good else Brand.energy,
                            sourceTag = tag?.first,
                            sourceTagColor = tag?.second,
                            cached = sv.source == FieldSource.CAR_CACHED,
                        ),
                    )
                }
                merged.sentry?.let { sv ->
                    val (lbl, col) = when (sv.value) {
                        4 -> stringResource(R.string.live_dash_sentry_alarm) to Brand.crit
                        3 -> stringResource(R.string.live_dash_sentry_alert) to Brand.energy
                        2 -> stringResource(R.string.live_dash_sentry_armed) to Brand.good
                        1 -> stringResource(R.string.telemetry_sentry_standby) to Brand.accent
                        else -> stringResource(R.string.telemetry_off) to Brand.muted
                    }
                    val tag = glanceTag(sv)
                    add(
                        GlanceChipData(
                            stringResource(R.string.telemetry_lbl_sentry),
                            lbl,
                            col,
                            sourceTag = tag?.first,
                            sourceTagColor = tag?.second,
                            cached = sv.source == FieldSource.CAR_CACHED,
                        ),
                    )
                }
                merged.mirrorsFolded?.let { sv ->
                    val tag = glanceTag(sv)
                    add(
                        GlanceChipData(
                            stringResource(R.string.telemetry_lbl_mirrors),
                            stringResource(if (sv.value) R.string.telemetry_mirrors_folded else R.string.telemetry_mirrors_open),
                            if (sv.value) Brand.good else Brand.accent,
                            sourceTag = tag?.first,
                            sourceTagColor = tag?.second,
                            cached = sv.source == FieldSource.CAR_CACHED,
                        ),
                    )
                }
                merged.anyDoorOpen?.let { sv ->
                    val tag = glanceTag(sv)
                    add(
                        GlanceChipData(
                            stringResource(R.string.foldable_glance_doors_lbl),
                            stringResource(if (sv.value) R.string.foldable_glance_doors_open else R.string.foldable_glance_doors_all_closed),
                            if (sv.value) Brand.energy else Brand.good,
                            sourceTag = tag?.first,
                            sourceTagColor = tag?.second,
                            cached = sv.source == FieldSource.CAR_CACHED,
                        ),
                    )
                }
                merged.cabinC?.let { sv ->
                    val tag = glanceTag(sv)
                    add(
                        GlanceChipData(
                            stringResource(R.string.telemetry_lbl_cabin),
                            String.format(Locale.US, "%.1f°C", sv.value),
                            Brand.accent,
                            sourceTag = tag?.first,
                            sourceTagColor = tag?.second,
                            cached = sv.source == FieldSource.CAR_CACHED,
                        ),
                    )
                }
                merged.outC?.let { sv ->
                    val tag = glanceTag(sv)
                    add(
                        GlanceChipData(
                            stringResource(R.string.telemetry_lbl_outside),
                            String.format(Locale.US, "%.1f°C", sv.value),
                            Brand.muted,
                            sourceTag = tag?.first,
                            sourceTagColor = tag?.second,
                            cached = sv.source == FieldSource.CAR_CACHED,
                        ),
                    )
                }
            }
            if (chips.isNotEmpty()) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    chips.chunked(2).forEach { pair ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .height(IntrinsicSize.Min),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            GlanceMiniChip(pair[0], Modifier.weight(1f).fillMaxHeight())
                            if (pair.size == 2) {
                                GlanceMiniChip(pair[1], Modifier.weight(1f).fillMaxHeight())
                            } else {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }

            // Compact dual-source timestamp line
            val srcParts = buildList {
                if (merged.cloudAvailable) {
                    val cTime = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(merged.cloudTimestampMs))
                    add("${stringResource(R.string.telemetry_tag_cloud)} $cTime")
                }
                if (merged.carStatus != null && merged.carTimestampMs > 0L) {
                    val carTime = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(merged.carTimestampMs))
                    val prefix = when {
                        merged.carIsLive -> if (merged.carTransport == "bt") "BT" else "ntfy"
                        merged.carIsParkSnap -> stringResource(R.string.telemetry_pill_park_snap)
                        else -> stringResource(R.string.telemetry_src_car_lbl).substringBefore(" ")
                    }
                    add("$prefix $carTime")
                }
            }
            if (srcParts.isNotEmpty()) {
                Text(
                    text = srcParts.joinToString("  ·  "),
                    fontSize = 10.5.sp,
                    color = Brand.muted,
                    maxLines = 2,
                    lineHeight = 14.sp,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            GlanceActionPill(
                label = stringResource(R.string.telemetry_refresh_btn),
                icon = Icons.Filled.Refresh,
                busy = refreshing,
                tint = Brand.text,
                onClick = ::refreshLive,
            )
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
                            lineHeight = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Brand.text,
                            maxLines = 2,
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
                        lineHeight = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = Brand.muted,
                        maxLines = 2,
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
    val sourceTag: String? = null,
    val sourceTagColor: Color? = null,
    val cached: Boolean = false,
)

@Composable
private fun GlanceMiniChip(data: GlanceChipData, modifier: Modifier = Modifier) {
    val bgAlpha = if (data.cached) 0.06f else 0.11f
    val borderAlpha = if (data.cached) 0.14f else 0.22f
    val valColor = if (data.cached) data.color.copy(alpha = 0.80f) else data.color
    val shape = RoundedCornerShape(10.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(data.color.copy(alpha = bgAlpha))
            .border(0.5.dp, data.color.copy(alpha = borderAlpha), shape)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                data.label,
                fontSize = 10.sp,
                lineHeight = 12.5.sp,
                color = Brand.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                data.value,
                fontSize = 12.sp,
                lineHeight = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = valColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!data.sourceTag.isNullOrBlank()) {
            Text(
                data.sourceTag,
                fontSize = 8.5.sp,
                lineHeight = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = (data.sourceTagColor ?: Brand.muted).copy(alpha = 0.9f),
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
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
