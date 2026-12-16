package com.openzeekr.app.carbridge

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.DepsHolder
import com.openzeekr.app.R
import com.openzeekr.app.config.SecretsConfig
import com.openzeekr.app.config.Units
import com.openzeekr.app.net.model.VehicleStatusBean
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.sentryntfy.SentryNtfyWorker
import com.openzeekr.app.ui.CockpitCard
import com.openzeekr.app.ui.GhostButton
import com.openzeekr.app.ui.SectionHeader
import com.openzeekr.app.ui.StudioButton
import com.openzeekr.app.ui.StudioButtonStyle
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.StudioCardTitle
import com.openzeekr.app.ui.StudioNote
import com.openzeekr.app.ui.StudioPage
import com.openzeekr.app.ui.StudioPageHeader
import com.openzeekr.app.ui.StudioPill
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Dedicated **Telemetry** tab merging on-demand ECARX car signals (`zeekr-shortcut-car` over
 * Classic BT RFCOMM or `ntfy`, including automatic `park_snap` snapshots) with **Zeekr Cloud**
 * (`deps.vehicleState`), displaying crystal-clear per-source and per-field provenance.
 *
 * Enforces a 5-second active refresh cooldown to protect `ntfy` rate limits while refreshing
 * Zeekr Cloud in parallel and passively checking cached `park_snap` messages (`poll=1`, zero car
 * wake) when cached car data is stale (>2 min).
 */
internal const val TELEMETRY_PASSIVE_POLL_STALE_MS = 2 * 60_000L

internal fun shouldPassivePollOnTelemetryOpen(
    live: CarLiveStatus?,
    nowMs: Long,
): Boolean {
    if (live == null) return true
    val ts = CarBridgeStore.effectiveTimestampMs(live)
    if (ts <= 0L || nowMs < ts) return true
    return (nowMs - ts) >= TELEMETRY_PASSIVE_POLL_STALE_MS
}

@Composable
fun TelemetryScreen(
    snackbar: (String) -> Unit,
    modifier: Modifier = Modifier,
    showPageHeader: Boolean = true,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val deps = remember(ctx) { (ctx.applicationContext as? DepsHolder)?.deps }
    val bridgeStore = remember(ctx) { CarBridgeStore.get(ctx) }
    val bridge by bridgeStore.state.collectAsState()
    val live by bridgeStore.liveStatus.collectAsState()
    val emptyCfgFlow = remember { MutableStateFlow(SecretsConfig()) }
    val appCfg by (deps?.config?.config ?: emptyCfgFlow).collectAsState()
    val rightHandDrive = remember(appCfg.countryCode) {
        appCfg.countryCode.uppercase(Locale.ROOT) in TELEMETRY_RHD_COUNTRIES
    }
    val emptyCloudFlow = remember { MutableStateFlow<VehicleStatusBean?>(null) }
    val cloudStatus by (deps?.vehicleState?.state ?: emptyCloudFlow).collectAsState()
    val emptyCtrlFlow = remember { MutableStateFlow<Map<String, String>?>(null) }
    val cloudCtrl by (deps?.vehicleState?.controlState ?: emptyCtrlFlow).collectAsState()
    val emptyCtrlTsFlow = remember { MutableStateFlow(0L) }
    val cloudCtrlTsMs by (deps?.vehicleState?.controlStateUpdatedAtMs ?: emptyCtrlTsFlow).collectAsState()
    val ntfyCfg by remember(ctx) { SentryNtfyStore.get(ctx).state }.collectAsState()
    val valetCfg by remember(ctx) { com.openzeekr.app.parkgate.ValetModeStore.get(ctx).state }.collectAsState()

    LaunchedEffect(Unit) {
        bridgeStore.recomputeDirtyState(ctx)
        withContext(Dispatchers.IO) {
            runCatching { deps?.vehicleState?.refreshControlState() }
            if (ntfyCfg.isConfigured && shouldPassivePollOnTelemetryOpen(bridgeStore.currentLiveStatus(), System.currentTimeMillis())) {
                val polled = runCatching {
                    SentryNtfyClient.pollMessages(ntfyCfg.serverUrl, ntfyCfg.topic, "12h").getOrNull()
                }.getOrNull()
                if (!polled.isNullOrEmpty()) {
                    SentryNtfyWorker.ingestSilentCarMessages(ctx, polled)
                }
            }
        }
    }

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(live?.receivedAtMs, cloudStatus?.updateTime, cloudCtrlTsMs) {
        nowMs = System.currentTimeMillis()
        if (live != null || cloudStatus != null) {
            while (true) {
                delay(15_000L)
                nowMs = System.currentTimeMillis()
            }
        }
    }

    val merged = remember(live, cloudStatus, cloudCtrl, cloudCtrlTsMs, rightHandDrive, valetCfg.isValetActive, nowMs) {
        TelemetryMerger.merge(
            car = live,
            cloud = cloudStatus,
            nowMs = nowMs,
            cloudControlState = cloudCtrl,
            cloudControlStateTsMs = cloudCtrlTsMs,
            rightHandDrive = rightHandDrive,
            localValetActive = valetCfg.isValetActive,
        )
    }

    var refreshing by remember { mutableStateOf(false) }
    var showQuickActions by remember { mutableStateOf(false) }

    fun refreshTelemetry() {
        if (refreshing || bridge.syncingNow) return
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
                    val vs = deps?.vehicleState ?: return@withContext false
                    coroutineScope {
                        val sJob = async { runCatching { vs.refresh() } }
                        val cJob = async { runCatching { vs.refreshControlState() } }
                        sJob.await(); cJob.await()
                    }
                    vs.lastError == null && vs.state.value != null
                }
                bridgeStore.lastTelemetryRefreshTapMs = System.currentTimeMillis()
                nowMs = System.currentTimeMillis()
                refreshing = false
                snackbar(
                    ctx.getString(
                        if (cloudOk) R.string.telemetry_refresh_cloud_only else R.string.telemetry_refresh_both_offline,
                    ),
                )
                return@launch
            }

            // 1. Try local Classic BT RFCOMM first (instant, zero cellular data)
            val btReply = withContext(Dispatchers.IO) {
                CarBtBridgeClient.requestLiveStatusWithRaw(
                    context = ctx,
                    topic = ntfyCfg.topic,
                )?.let { it.copy(status = it.status.copy(transport = "bt")) }
            }
            if (btReply != null) {
                bridgeStore.updateLiveStatus(btReply.status, btReply.rawJson)
                if (bridgeStore.current().syncRequested) {
                    CarBridgeSyncWorker.flushIfPendingOnCarAwake(ctx)
                }
                // Best-effort non-blocking Cloud refresh alongside fresh BT data
                launch(Dispatchers.IO) {
                    runCatching { deps?.vehicleState?.refresh() }
                    runCatching { deps?.vehicleState?.refreshControlState() }
                }
                bridgeStore.lastTelemetryRefreshTapMs = System.currentTimeMillis()
                nowMs = System.currentTimeMillis()
                refreshing = false
                snackbar(ctx.getString(R.string.telemetry_refresh_live_fmt, "BT"))
                return@launch
            }

            // 2. Car BT unreachable -> ping Car via ntfy AND refresh Zeekr Cloud in parallel
            val (ntfyReply, cloudOk) = withContext(Dispatchers.IO) {
                coroutineScope {
                    val carJob = async {
                        SentryNtfyClient.requestLiveStatusWithRaw(
                            serverUrl = ntfyCfg.serverUrl,
                            topic = ntfyCfg.topic,
                        )?.also { CarBtBridgeClient.noteTransport("ntfy") }
                            ?.let { it.copy(status = it.status.copy(transport = "ntfy")) }
                    }
                    val cloudJob = async {
                        val vs = deps?.vehicleState ?: return@async false
                        runCatching { vs.refresh() }
                        vs.lastError == null && vs.state.value != null
                    }
                    val ctrlJob = async {
                        runCatching { deps?.vehicleState?.refreshControlState() }
                    }
                    val cOk = cloudJob.await()
                    ctrlJob.await()
                    val carRes = carJob.await()
                    carRes to cOk
                }
            }

            if (ntfyReply != null) {
                bridgeStore.updateLiveStatus(ntfyReply.status, ntfyReply.rawJson)
                if (bridgeStore.current().syncRequested) {
                    CarBridgeSyncWorker.flushIfPendingOnCarAwake(ctx)
                }
                bridgeStore.lastTelemetryRefreshTapMs = System.currentTimeMillis()
                nowMs = System.currentTimeMillis()
                refreshing = false
                snackbar(ctx.getString(R.string.telemetry_refresh_live_fmt, "ntfy"))
                return@launch
            }

            // 3. Car asleep/offline -> also check ntfy cache for any newer park_snap or trip delta
            val passive = withContext(Dispatchers.IO) {
                val polled = SentryNtfyClient.pollMessages(ntfyCfg.serverUrl, ntfyCfg.topic, "12h").getOrNull()
                if (!polled.isNullOrEmpty()) {
                    SentryNtfyWorker.ingestSilentCarMessages(ctx, polled)
                } else {
                    SentryNtfyWorker.PassiveIngestResult()
                }
            }

            bridgeStore.lastTelemetryRefreshTapMs = System.currentTimeMillis()
            nowMs = System.currentTimeMillis()
            refreshing = false

            val latestCloud = deps?.vehicleState?.state?.value
            val cloudDrivingNow = latestCloud?.basicVehicleStatus?.let { b ->
                com.openzeekr.app.overheat.CabinOverheatWorker.isVehicleActive(
                    speed = b.speed,
                    engineStatus = b.engineStatus,
                    usageMode = b.usageMode,
                )
            } == true
            val latestCar = bridgeStore.currentLiveStatus()
            val carClock = latestCar?.let {
                SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(CarBridgeStore.effectiveTimestampMs(it)))
            }
            val msg = when {
                cloudOk && cloudDrivingNow ->
                    ctx.getString(R.string.telemetry_refresh_cloud_driving_car_offline)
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

    fun syncAndRefresh() {
        if (!ntfyCfg.isConfigured || refreshing || bridge.syncingNow) return
        bridgeStore.markDirty(requestSync = true)
        CarBridgeSyncWorker.syncNow(ctx, force = true)
        snackbar(ctx.getString(R.string.car_bridge_sync_triggered))
        // Also refresh Zeekr Cloud in parallel so Telemetry stays fresh even if the car is asleep/offline
        scope.launch {
            withContext(Dispatchers.IO) {
                val vs = deps?.vehicleState ?: return@withContext
                coroutineScope {
                    val sJob = async { runCatching { vs.refresh() } }
                    val cJob = async { runCatching { vs.refreshControlState() } }
                    sJob.await()
                    cJob.await()
                }
            }
            nowMs = System.currentTimeMillis()
        }
    }

    if (showQuickActions) {
        CarQuickActionsSheet(
            onDismiss = { showQuickActions = false },
            onResult = snackbar,
        )
    }

    val body: @Composable () -> Unit = {
        TelemetryHeaderCard(
            ntfyConfigured = ntfyCfg.isConfigured,
            bridge = bridge,
            merged = merged,
            nowMs = nowMs,
            refreshing = refreshing,
            compact = !showPageHeader,
            onRefresh = ::refreshTelemetry,
            onSyncAndRefresh = ::syncAndRefresh,
            onOpenQuickActions = { showQuickActions = true },
        )
        if (merged.hasAnyData) {
            val cards = buildList<@Composable () -> Unit> {
                if (merged.hasSecurityCard) {
                    add { TelemetrySecurityCard(merged, nowMs) }
                }
                if (merged.hasDoorsCard) {
                    add { TelemetryDoorsCard(merged, nowMs) }
                }
                if (merged.hasWindowsCard) {
                    add { TelemetryWindowsShadeCard(merged, nowMs) }
                }
                if (merged.hasClimateCard) {
                    add { TelemetryClimateCard(merged, nowMs, appCfg.tempUnit) }
                }
                if (merged.hasPowertrainCard) {
                    add { TelemetryPowertrainCard(merged, nowMs, appCfg.distanceUnit) }
                }
                if (merged.hasTiresHealthCard) {
                    add {
                        TelemetryTiresHealthCard(
                            m = merged,
                            nowMs = nowMs,
                            pressureUnit = appCfg.pressureUnit,
                            distanceUnit = appCfg.distanceUnit,
                            tempUnit = appCfg.tempUnit,
                        )
                    }
                }
                if (merged.hasCabinLightsCard) {
                    add { TelemetryCabinLightsCard(merged, nowMs) }
                }
                if (merged.hasHeadUnitCard) {
                    add { TelemetryHeadUnitCard(merged, nowMs) }
                }
            }
            com.openzeekr.app.foldable.AdaptiveTwoColumnGrid(
                items = cards,
                spacing = if (Brand.isStudio) 12.dp else 14.dp,
            )
            TelemetryCloudDiagCard()
        }
    }

    if (Brand.isStudio) {
        StudioPage(modifier) {
            if (showPageHeader) {
                StudioPageHeader(
                    stringResource(R.string.nav_tab_telemetry),
                    stringResource(R.string.telemetry_subtitle),
                )
            }
            body()
        }
    } else {
        Column(
            modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            body()
            Spacer(Modifier.size(8.dp))
        }
    }
}

@Composable
private fun TelemetryCardShell(
    title: String,
    subtitle: String? = null,
    badge: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    if (Brand.isStudio) {
        StudioCard {
            StudioCardTitle(title, subtitle) { badge?.invoke() }
            content()
        }
    } else {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionHeader(title)
                badge?.invoke()
            }
            CockpitCard {
                content()
            }
        }
    }
}

@Composable
private fun TelemetryHeaderCard(
    ntfyConfigured: Boolean,
    bridge: CarBridgeConfig,
    merged: MergedTelemetry,
    nowMs: Long,
    refreshing: Boolean,
    compact: Boolean,
    onRefresh: () -> Unit,
    onSyncAndRefresh: () -> Unit,
    onOpenQuickActions: () -> Unit,
) {
    val needsConfigSync = ntfyConfigured && (bridge.isOutdated || bridge.hasSyncWarning)
    val busy = refreshing || bridge.syncingNow
    val showSyncStrip = ntfyConfigured && (needsConfigSync || bridge.syncingNow)
    val (syncPillText, syncPillColor) = com.openzeekr.app.ui.syncPillInfo(bridge)
    val syncDetail = if (showSyncStrip) com.openzeekr.app.ui.syncDetailLine(bridge) else ""
    val syncDetailColor = when {
        bridge.syncingNow -> Brand.accent
        bridge.isOutdated -> Brand.crit
        bridge.hasSyncWarning -> Brand.energy
        else -> Brand.muted
    }
    val primaryAction = if (needsConfigSync) onSyncAndRefresh else onRefresh

    val carFresh = merged.carIsLive
    val cloudFresh = merged.cloudAvailable && (nowMs - merged.cloudTimestampMs) in 0L..15 * 60_000L

    val badgeText = when {
        bridge.syncingNow -> stringResource(R.string.car_bridge_sync_pill_syncing)
        refreshing -> stringResource(R.string.live_dash_pill_pinging)
        carFresh && merged.carTransport == "bt" -> stringResource(R.string.telemetry_pill_live_bt)
        carFresh -> stringResource(R.string.telemetry_pill_live)
        merged.cloudDrivingCarAppOffline -> stringResource(R.string.telemetry_pill_cloud_driving_car_offline)
        merged.cloudAvailable && merged.carStatus != null -> stringResource(R.string.telemetry_card_pill_mixed)
        merged.cloudAvailable -> stringResource(R.string.telemetry_pill_cloud_live)
        merged.carIsParkSnap -> stringResource(R.string.telemetry_pill_park_snap)
        merged.carStatus != null -> stringResource(R.string.telemetry_pill_cached)
        else -> stringResource(R.string.telemetry_pill_idle)
    }
    val badgeColor = when {
        busy -> Brand.accent
        carFresh -> Brand.good
        merged.cloudDrivingCarAppOffline -> Brand.energy
        merged.cloudAvailable -> Brand.accent
        merged.carStatus != null -> Brand.energy
        else -> Brand.faint
    }

    val carClock = if (merged.carTimestampMs > 0L) formatClockHm(merged.carTimestampMs) else ""
    val carAgeLong = if (merged.carTimestampMs > 0L) formatAgeLong(merged.carTimestampMs, nowMs) else ""
    val carLineText = when {
        merged.cloudDrivingCarAppOffline -> stringResource(R.string.telemetry_src_car_app_offline_driving)
        merged.carStatus == null -> stringResource(R.string.telemetry_src_unavailable)
        merged.carIsLive -> {
            val via = if (merged.carTransport == "bt") "BT" else "ntfy"
            stringResource(R.string.telemetry_src_car_live_fmt, via, carClock)
        }
        merged.carIsParkSnap -> stringResource(R.string.telemetry_src_park_snap_fmt, carClock, carAgeLong)
        else -> stringResource(R.string.telemetry_src_car_cached_fmt, carClock, carAgeLong)
    }
    val carLineColor = when {
        merged.cloudDrivingCarAppOffline -> Brand.energy
        merged.carIsLive -> Brand.good
        merged.carIsParkSnap -> Brand.energy
        merged.carStatus != null -> Brand.muted
        else -> Brand.faint
    }

    val cloudClock = if (merged.cloudTimestampMs > 0L) formatClockHm(merged.cloudTimestampMs) else ""
    val cloudAgeLong = if (merged.cloudTimestampMs > 0L) formatAgeLong(merged.cloudTimestampMs, nowMs) else ""
    val cloudLineText = if (merged.cloudAvailable) {
        stringResource(R.string.telemetry_src_cloud_fmt, cloudClock, cloudAgeLong)
    } else {
        stringResource(R.string.telemetry_src_unavailable)
    }
    val cloudLineColor = when {
        cloudFresh -> Brand.accent
        merged.cloudAvailable -> Brand.muted
        else -> Brand.faint
    }

    // Sleek compact status bar inside the Dual-Pane right companion pane (~120 dp saved!)
    if (compact) {
        val actionPill: @Composable () -> Unit = {
            val btnShape = RoundedCornerShape(14.dp)
            val isPrimary = needsConfigSync
            val bg = if (isPrimary) Brand.accent else Brand.surface2
            val border = if (isPrimary) Brand.accent else Brand.cardBorder
            val fg = if (isPrimary) Color.White else Brand.text
            Row(
                modifier = Modifier
                    .clip(btnShape)
                    .background(bg)
                    .border(1.dp, border, btnShape)
                    .clickable(enabled = !busy, role = Role.Button, onClick = primaryAction)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = if (isPrimary) Color.White else Brand.accent,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(15.dp),
                    )
                }
                Text(
                    text = stringResource(
                        if (isPrimary) R.string.car_bridge_sync_now_btn else R.string.foldable_refresh_short,
                    ),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = fg,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        val compactBody: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (Brand.isStudio) {
                            StudioPill(badgeText, badgeColor)
                            if (showSyncStrip && !bridge.syncingNow) {
                                StudioPill(syncPillText, syncPillColor)
                            }
                        } else {
                            Text(badgeText, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = badgeColor)
                            if (showSyncStrip && !bridge.syncingNow) {
                                Text("· $syncPillText", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = syncPillColor)
                            }
                        }
                    }
                    actionPill()
                }
                DualSourceLegendRows(
                    carText = carLineText,
                    carColor = carLineColor,
                    cloudText = cloudLineText,
                    cloudColor = cloudLineColor,
                    compact = true,
                )
                if (showSyncStrip && syncDetail.isNotBlank()) {
                    Text(
                        text = syncDetail,
                        fontSize = 11.5.sp,
                        lineHeight = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = syncDetailColor,
                    )
                }
            }
        }
        if (Brand.isStudio) {
            StudioCard(padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp), radius = 18.dp) {
                compactBody()
            }
        } else {
            CockpitCard {
                compactBody()
            }
        }
        return
    }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val showDualBadges = showSyncStrip && !bridge.syncingNow
        val stackBadgesBelow = maxWidth < 460.dp || (showDualBadges && maxWidth < 520.dp)
        val badgeContent: @Composable () -> Unit = {
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (showDualBadges) {
                    if (Brand.isStudio) StudioPill(syncPillText, syncPillColor)
                    else Text(syncPillText, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = syncPillColor)
                }
                if (Brand.isStudio) StudioPill(badgeText, badgeColor)
                else Text(badgeText, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = badgeColor)
            }
        }
        TelemetryCardShell(
            title = stringResource(R.string.telemetry_source_title),
            subtitle = stringResource(R.string.telemetry_source_sub),
            badge = if (stackBadgesBelow) null else badgeContent,
        ) {
            val btnLabel = stringResource(
                if (needsConfigSync) R.string.car_bridge_sync_now_btn else R.string.telemetry_refresh_btn,
            )
            val classicBusyLabel = stringResource(
                if (bridge.syncingNow) R.string.car_bridge_sync_pill_syncing else R.string.live_dash_pill_pinging,
            )
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (stackBadgesBelow) {
                    badgeContent()
                }
                if (!ntfyConfigured) {
                    if (Brand.isStudio) {
                        StudioNote(stringResource(R.string.car_bridge_sync_not_configured), icon = Icons.Outlined.Info)
                    } else {
                        Text(stringResource(R.string.car_bridge_sync_not_configured), fontSize = 12.sp, color = Brand.muted)
                    }
                }
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                val inlineWide = maxWidth.value.toInt() >= com.openzeekr.app.foldable.FoldableMetrics.TWO_COLUMN_PANE_DP
                if (inlineWide) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            DualSourceLegendRows(
                                carText = carLineText,
                                carColor = carLineColor,
                                cloudText = cloudLineText,
                                cloudColor = cloudLineColor,
                                compact = false,
                            )
                            if (showSyncStrip && syncDetail.isNotBlank()) {
                                Text(
                                    syncDetail,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = syncDetailColor,
                                )
                            }
                        }
                        if (Brand.isStudio) {
                            if (ntfyConfigured) {
                                StudioButton(
                                    text = stringResource(R.string.car_quick_actions_pill),
                                    style = StudioButtonStyle.Tonal,
                                    onClick = onOpenQuickActions,
                                )
                            }
                            StudioButton(
                                text = btnLabel,
                                style = if (needsConfigSync) StudioButtonStyle.Primary else StudioButtonStyle.Tonal,
                                busy = busy,
                                onClick = primaryAction,
                            )
                        } else {
                            if (ntfyConfigured) {
                                GhostButton(
                                    text = stringResource(R.string.car_quick_actions_pill),
                                    tint = Brand.good,
                                    onClick = onOpenQuickActions,
                                )
                            }
                            GhostButton(
                                text = if (busy) classicBusyLabel else btnLabel,
                                enabled = !busy,
                                onClick = primaryAction,
                            )
                        }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        DualSourceLegendRows(
                            carText = carLineText,
                            carColor = carLineColor,
                            cloudText = cloudLineText,
                            cloudColor = cloudLineColor,
                            compact = false,
                        )
                        if (!merged.hasAnyData && ntfyConfigured) {
                            Text(
                                stringResource(R.string.telemetry_empty_hint),
                                fontSize = 12.sp,
                                color = Brand.muted,
                            )
                        }
                        if (showSyncStrip && syncDetail.isNotBlank()) {
                            Text(
                                syncDetail,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = syncDetailColor,
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (Brand.isStudio) {
                                StudioButton(
                                    text = btnLabel,
                                    modifier = Modifier.weight(1f),
                                    style = if (needsConfigSync) StudioButtonStyle.Primary else StudioButtonStyle.Tonal,
                                    busy = busy,
                                    onClick = primaryAction,
                                )
                                if (ntfyConfigured) {
                                    StudioButton(
                                        text = stringResource(R.string.car_quick_actions_pill),
                                        style = StudioButtonStyle.Tonal,
                                        onClick = onOpenQuickActions,
                                    )
                                }
                            } else {
                                GhostButton(
                                    text = if (busy) classicBusyLabel else btnLabel,
                                    modifier = Modifier.weight(1f),
                                    enabled = !busy,
                                    onClick = primaryAction,
                                )
                                if (ntfyConfigured) {
                                    GhostButton(
                                        text = stringResource(R.string.car_quick_actions_pill),
                                        tint = Brand.good,
                                        onClick = onOpenQuickActions,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    }
}

@Composable
private fun DualSourceLegendRows(
    carText: String,
    carColor: Color,
    cloudText: String,
    cloudColor: Color,
    compact: Boolean,
) {
    val labelSize = if (compact) 11.sp else 12.sp
    val valueSize = if (compact) 11.sp else 12.sp
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                Modifier
                    .size(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(carColor),
            )
            Text(
                text = "${stringResource(R.string.telemetry_src_car_lbl)}:",
                fontSize = labelSize,
                fontWeight = FontWeight.Medium,
                color = Brand.muted,
                maxLines = 1,
            )
            Text(
                text = carText,
                fontSize = valueSize,
                lineHeight = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = carColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                Modifier
                    .size(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(cloudColor),
            )
            Text(
                text = "${stringResource(R.string.telemetry_src_cloud_lbl)}:",
                fontSize = labelSize,
                fontWeight = FontWeight.Medium,
                color = Brand.muted,
                maxLines = 1,
            )
            Text(
                text = cloudText,
                fontSize = valueSize,
                lineHeight = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = cloudColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun CardSourceBadge(
    sources: List<FieldSource>,
    merged: MergedTelemetry,
    nowMs: Long,
) {
    val state = TelemetryMerger.summarizeCardSources(sources)
    if (state == CardSourceState.EMPTY) return
    val (text, color) = when (state) {
        CardSourceState.CAR_LIVE ->
            stringResource(R.string.telemetry_card_pill_car_live) to Brand.good
        CardSourceState.CLOUD_LIVE ->
            stringResource(R.string.telemetry_card_pill_cloud, formatAgeShort(merged.cloudTimestampMs, nowMs)) to Brand.accent
        CardSourceState.CAR_CACHED -> {
            val age = formatAgeShort(merged.carTimestampMs, nowMs)
            val label = if (merged.carIsParkSnap) {
                stringResource(R.string.telemetry_card_pill_park_snap, age)
            } else {
                stringResource(R.string.telemetry_card_pill_car_cached, age)
            }
            label to Brand.energy
        }
        CardSourceState.MIXED ->
            stringResource(R.string.telemetry_card_pill_mixed) to Brand.accent
        CardSourceState.EMPTY -> return
    }
    if (Brand.isStudio) {
        StudioPill(text, color)
    } else {
        Text(
            text = text,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = color,
            maxLines = 1,
        )
    }
}

@Composable
private fun microTagFor(
    sv: SourcedValue<*>?,
    cardState: CardSourceState,
    carIsParkSnap: Boolean,
    nowMs: Long,
): Pair<String, Color>? {
    if (sv == null) return null
    val showMicro = cardState == CardSourceState.MIXED || sv.source == FieldSource.CAR_CACHED
    if (!showMicro) return null
    return when (sv.source) {
        FieldSource.CLOUD_LIVE -> stringResource(R.string.telemetry_tag_cloud) to Brand.accent
        FieldSource.CAR_LIVE -> stringResource(R.string.telemetry_tag_live) to Brand.good
        FieldSource.CAR_CACHED -> {
            val text = if (carIsParkSnap && sv.timestampMs > 0L) {
                stringResource(R.string.telemetry_tag_park_fmt, formatClockHm(sv.timestampMs))
            } else {
                stringResource(R.string.telemetry_tag_car_age_fmt, formatAgeShort(sv.timestampMs, nowMs))
            }
            text to Brand.energy
        }
    }
}

@Composable
private fun TelemetrySecurityCard(m: MergedTelemetry, nowMs: Long) {
    val dash = "—"
    val sources = listOfNotNull(
        m.locked?.source,
        m.sentry?.source,
        m.valetActive?.source,
        m.ign?.source,
        m.parkBrakeEngaged?.source,
        m.usageMode?.source,
        m.parkedSinceMs?.source,
        if (m.alarmTriggered?.value == true) m.alarmTriggered.source else null,
    )
    val cardState = TelemetryMerger.summarizeCardSources(sources)

    val lockLabel = when (m.locked?.value) {
        true -> stringResource(R.string.telemetry_locked)
        false -> stringResource(R.string.telemetry_unlocked)
        null -> dash
    }
    val lockColor = when (m.locked?.value) {
        true -> Brand.good
        false -> Brand.energy
        null -> Brand.muted
    }
    val (sentryLabel, sentryColor) = when (m.sentry?.value) {
        4 -> stringResource(R.string.live_dash_sentry_alarm) to Brand.crit
        3 -> stringResource(R.string.live_dash_sentry_alert) to Brand.energy
        2 -> stringResource(R.string.live_dash_sentry_armed) to Brand.good
        1 -> stringResource(R.string.telemetry_sentry_standby) to Brand.accent
        0 -> stringResource(R.string.telemetry_off) to Brand.muted
        else -> dash to Brand.muted
    }
    val valetLabel = when (m.valetActive?.value) {
        true -> stringResource(R.string.live_dash_valet_active)
        false -> stringResource(R.string.telemetry_off)
        null -> dash
    }
    val valetColor = if (m.valetActive?.value == true) Brand.energy else Brand.muted
    val (ignLabel, ignColor) = when (m.ign?.value?.uppercase(Locale.ROOT)) {
        "DRIVING" -> stringResource(R.string.telemetry_ign_driving) to Brand.good
        "ON" -> stringResource(R.string.telemetry_ign_on) to Brand.accent
        "ACC" -> stringResource(R.string.telemetry_ign_acc) to Brand.energy
        "OFF" -> stringResource(R.string.telemetry_ign_off) to Brand.muted
        null -> dash to Brand.muted
        else -> m.ign.value to Brand.muted
    }

    val cells = buildList {
        if (m.alarmTriggered?.value == true) {
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_alarm),
                    stringResource(R.string.telemetry_alarm_triggered),
                    Brand.crit,
                    m.alarmTriggered,
                    cardState,
                ),
            )
        }
        if (m.locked != null || m.carStatus != null) {
            add(MetricCell(stringResource(R.string.telemetry_lbl_lock), lockLabel, lockColor, m.locked, cardState))
        }
        if (m.sentry != null || m.carStatus != null) {
            add(MetricCell(stringResource(R.string.telemetry_lbl_sentry), sentryLabel, sentryColor, m.sentry, cardState))
        }
        if (m.valetActive != null || m.carStatus != null) {
            add(MetricCell(stringResource(R.string.telemetry_lbl_valet), valetLabel, valetColor, m.valetActive, cardState))
        }
        if (m.ign != null || m.carStatus != null) {
            add(MetricCell(stringResource(R.string.telemetry_lbl_ignition), ignLabel, ignColor, m.ign, cardState))
        }
        m.parkBrakeEngaged?.let { sv ->
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_park_brake),
                    stringResource(if (sv.value) R.string.telemetry_epb_engaged else R.string.telemetry_epb_released),
                    if (sv.value) Brand.good else Brand.energy,
                    sv,
                    cardState,
                ),
            )
        }
        m.usageMode?.let { sv ->
            val (modeLabel, modeColor) = when (sv.value.uppercase(Locale.ROOT)) {
                "DEEP_SLEEP" -> stringResource(R.string.telemetry_mode_deep_sleep) to Brand.muted
                "PARKED" -> stringResource(R.string.telemetry_mode_parked) to Brand.muted
                "CONVENIENCE" -> stringResource(R.string.telemetry_mode_convenience) to Brand.accent
                "ACTIVE" -> stringResource(R.string.telemetry_mode_active) to Brand.accent
                "READY" -> stringResource(R.string.telemetry_mode_ready) to Brand.good
                "DRIVING" -> stringResource(R.string.telemetry_ign_driving) to Brand.good
                else -> sv.value to Brand.muted
            }
            add(MetricCell(stringResource(R.string.telemetry_lbl_usage_mode), modeLabel, modeColor, sv, cardState))
        }
        m.parkedSinceMs?.let { sv ->
            val durText = formatParkedDuration(sv.value, nowMs)
            add(MetricCell(stringResource(R.string.telemetry_lbl_parked_for), durText, Brand.muted, sv, cardState))
        }
    }

    TelemetryCardShell(
        title = stringResource(R.string.telemetry_card_security),
        badge = { CardSourceBadge(sources, m, nowMs) },
    ) {
        MetricChipGrid(cells, m.carIsParkSnap, nowMs)
    }
}

@Composable
private fun TelemetryDoorsCard(m: MergedTelemetry, nowMs: Long) {
    val dash = "—"
    val closed = stringResource(R.string.telemetry_closed)
    val open = stringResource(R.string.telemetry_open)
    val locked = stringResource(R.string.telemetry_locked)
    val closedUnlocked = stringResource(R.string.telemetry_closed_unlocked)
    val sources = listOfNotNull(
        (m.doorDriverState ?: m.doorDriverOpen)?.source,
        (m.doorPassengerState ?: m.doorPassengerOpen)?.source,
        (m.doorRearLeftState ?: m.doorRearLeftOpen)?.source,
        (m.doorRearRightState ?: m.doorRearRightOpen)?.source,
        m.frunkOpen?.source,
        (m.trunkState ?: m.trunkOpen)?.source,
        (m.chargePortState ?: m.chargePortOpen)?.source,
        m.mirrorsFolded?.source,
    )
    val cardState = TelemetryMerger.summarizeCardSources(sources)

    fun latchCell(name: String, stateSv: SourcedValue<DoorLatchState>?, fallbackOpen: SourcedValue<Boolean>?): MetricCell? {
        if (stateSv != null) {
            val (text, color) = when (stateSv.value) {
                DoorLatchState.OPEN -> open to Brand.energy
                DoorLatchState.CLOSED_UNLOCKED -> closedUnlocked to Brand.energy
                DoorLatchState.CLOSED_LOCKED -> locked to Brand.good
                DoorLatchState.CLOSED -> closed to Brand.good
            }
            return MetricCell(name, text, color, stateSv, cardState)
        }
        if (fallbackOpen == null && m.carStatus == null) return null
        val isOpen = fallbackOpen?.value == true
        return MetricCell(
            label = name,
            value = if (fallbackOpen == null) dash else if (isOpen) open else closed,
            color = if (fallbackOpen == null) Brand.muted else if (isOpen) Brand.energy else Brand.good,
            sourced = fallbackOpen,
            cardState = cardState,
        )
    }

    fun hoodCell(name: String, sv: SourcedValue<Boolean>?): MetricCell? {
        if (sv == null && m.carStatus == null) return null
        val isOpen = sv?.value == true
        return MetricCell(
            label = name,
            value = if (sv == null) dash else if (isOpen) open else closed,
            color = if (sv == null) Brand.muted else if (isOpen) Brand.energy else Brand.good,
            sourced = sv,
            cardState = cardState,
        )
    }

    val (portLabel, portColor, portSource) = when {
        m.chargePortState != null -> when (m.chargePortState.value) {
            ChargePortState.CHARGING -> Triple(stringResource(R.string.telemetry_chg_charging), Brand.good, m.chargePortState)
            ChargePortState.PLUGGED_IN -> Triple(stringResource(R.string.telemetry_chg_plugged), Brand.accent, m.chargePortState)
            ChargePortState.OPEN -> Triple(open, Brand.energy, m.chargePortState)
            ChargePortState.CLOSED -> Triple(closed, Brand.good, m.chargePortState)
        }
        m.chargePortOpen != null -> when (m.chargePortOpen.value) {
            true -> Triple(open, Brand.energy, m.chargePortOpen)
            false -> Triple(closed, Brand.good, m.chargePortOpen)
        }
        else -> Triple(dash, Brand.muted, null)
    }
    val (mirrorLabel, mirrorColor) = when (m.mirrorsFolded?.value) {
        true -> stringResource(R.string.telemetry_mirrors_folded) to Brand.good
        false -> stringResource(R.string.telemetry_mirrors_open) to Brand.accent
        null -> dash to Brand.muted
    }

    val cells = buildList {
        latchCell(stringResource(R.string.live_dash_part_driver), m.doorDriverState, m.doorDriverOpen)?.let(::add)
        latchCell(stringResource(R.string.live_dash_part_passenger), m.doorPassengerState, m.doorPassengerOpen)?.let(::add)
        latchCell(stringResource(R.string.live_dash_part_rl), m.doorRearLeftState, m.doorRearLeftOpen)?.let(::add)
        latchCell(stringResource(R.string.live_dash_part_rr), m.doorRearRightState, m.doorRearRightOpen)?.let(::add)
        hoodCell(stringResource(R.string.live_dash_part_frunk), m.frunkOpen)?.let(::add)
        latchCell(stringResource(R.string.live_dash_part_trunk), m.trunkState, m.trunkOpen)?.let(::add)
        if (portSource != null || m.carStatus != null) {
            add(MetricCell(stringResource(R.string.telemetry_lbl_charge_port), portLabel, portColor, portSource, cardState))
        }
        if (m.mirrorsFolded != null || m.carStatus != null) {
            add(MetricCell(stringResource(R.string.telemetry_lbl_mirrors), mirrorLabel, mirrorColor, m.mirrorsFolded, cardState))
        }
    }

    TelemetryCardShell(
        title = stringResource(R.string.telemetry_card_exterior_doors),
        badge = { CardSourceBadge(sources, m, nowMs) },
    ) {
        MetricChipGrid(cells, m.carIsParkSnap, nowMs)
    }
}

@Composable
private fun TelemetryWindowsShadeCard(m: MergedTelemetry, nowMs: Long) {
    val sources = listOfNotNull(
        m.shadePct?.source,
        m.winFL?.source,
        m.winFR?.source,
        m.winRL?.source,
        m.winRR?.source,
    )
    if (sources.isEmpty()) return
    val cardState = TelemetryMerger.summarizeCardSources(sources)

    TelemetryCardShell(
        title = stringResource(R.string.telemetry_card_windows),
        badge = { CardSourceBadge(sources, m, nowMs) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            m.shadePct?.let { sv ->
                val pct = sv.value
                val stateLabel = when {
                    pct <= 2 -> stringResource(R.string.telemetry_closed)
                    pct >= 98 -> stringResource(R.string.telemetry_open)
                    else -> "$pct%"
                }
                PctBarRow(
                    label = stringResource(R.string.telemetry_lbl_sunshade),
                    valueText = stateLabel,
                    pct = pct,
                    color = Brand.accent,
                    microTag = microTagFor(sv, cardState, m.carIsParkSnap, nowMs),
                    cached = sv.source == FieldSource.CAR_CACHED,
                )
            }
            m.winFL?.let { sv ->
                PctBarRow(
                    label = stringResource(R.string.telemetry_win_fl),
                    valueText = winLabel(sv.value),
                    pct = sv.value,
                    color = if (sv.value > 0) Brand.energy else Brand.good,
                    microTag = microTagFor(sv, cardState, m.carIsParkSnap, nowMs),
                    cached = sv.source == FieldSource.CAR_CACHED,
                )
            }
            m.winFR?.let { sv ->
                PctBarRow(
                    label = stringResource(R.string.telemetry_win_fr),
                    valueText = winLabel(sv.value),
                    pct = sv.value,
                    color = if (sv.value > 0) Brand.energy else Brand.good,
                    microTag = microTagFor(sv, cardState, m.carIsParkSnap, nowMs),
                    cached = sv.source == FieldSource.CAR_CACHED,
                )
            }
            m.winRL?.let { sv ->
                PctBarRow(
                    label = stringResource(R.string.telemetry_win_rl),
                    valueText = winLabel(sv.value),
                    pct = sv.value,
                    color = if (sv.value > 0) Brand.energy else Brand.good,
                    microTag = microTagFor(sv, cardState, m.carIsParkSnap, nowMs),
                    cached = sv.source == FieldSource.CAR_CACHED,
                )
            }
            m.winRR?.let { sv ->
                PctBarRow(
                    label = stringResource(R.string.telemetry_win_rr),
                    valueText = winLabel(sv.value),
                    pct = sv.value,
                    color = if (sv.value > 0) Brand.energy else Brand.good,
                    microTag = microTagFor(sv, cardState, m.carIsParkSnap, nowMs),
                    cached = sv.source == FieldSource.CAR_CACHED,
                )
            }
        }
    }
}

@Composable
private fun winLabel(pct: Int): String = when {
    pct <= 0 -> stringResource(R.string.telemetry_closed)
    pct >= 100 -> stringResource(R.string.telemetry_open)
    else -> stringResource(R.string.telemetry_win_vent_fmt, pct)
}

@Composable
private fun TelemetryClimateCard(m: MergedTelemetry, nowMs: Long, tempUnit: String) {
    val seatPairs = listOf(
        stringResource(R.string.telemetry_seat_comfort_drv) to m.seatDriverComfort,
        stringResource(R.string.telemetry_seat_comfort_pas) to m.seatPassengerComfort,
        stringResource(R.string.telemetry_seat_comfort_rl) to m.seatRearLeftComfort,
        stringResource(R.string.telemetry_seat_comfort_rr) to m.seatRearRightComfort,
    )
    val anySeatReported = seatPairs.mapNotNull { it.second }.firstOrNull()
    val activeSeats = seatPairs.filter { it.second?.value?.isActive == true }

    val sources = listOfNotNull(
        m.cabinC?.source,
        m.outC?.source,
        m.battC?.source,
        m.hvacOn?.source,
        m.hvacDrvC?.source,
        m.hvacPasC?.source,
        m.circ?.source,
        m.defrostOn?.source,
        m.steerHeatOn?.source,
        anySeatReported?.source,
        m.pm25?.source,
        m.humidityPct?.source,
        m.overheatProtActive?.source,
        m.airBlowerActive?.source,
    )
    if (sources.isEmpty()) return
    val cardState = TelemetryMerger.summarizeCardSources(sources)

    val cells = buildList {
        m.cabinC?.let { add(MetricCell(stringResource(R.string.telemetry_lbl_cabin), fmtTemp(it.value, tempUnit), Brand.accent, it, cardState)) }
        m.outC?.let { add(MetricCell(stringResource(R.string.telemetry_lbl_outside), fmtTemp(it.value, tempUnit), Brand.muted, it, cardState)) }
        m.battC?.let { add(MetricCell(stringResource(R.string.telemetry_lbl_batt_temp), fmtTemp(it.value, tempUnit), Brand.energy, it, cardState)) }
        m.hvacOn?.let {
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_hvac),
                    stringResource(if (it.value) R.string.telemetry_on else R.string.telemetry_off),
                    if (it.value) Brand.accent else Brand.muted,
                    it,
                    cardState,
                ),
            )
        }
        m.hvacDrvC?.let { add(MetricCell(stringResource(R.string.telemetry_lbl_set_drv), fmtTemp(it.value, tempUnit), Brand.accent, it, cardState)) }
        m.hvacPasC?.let { add(MetricCell(stringResource(R.string.telemetry_lbl_set_pas), fmtTemp(it.value, tempUnit), Brand.accent, it, cardState)) }
        m.circ?.let { sv ->
            val (label, tint) = when (sv.value) {
                1 -> stringResource(R.string.telemetry_recirc_inner) to Brand.good
                2 -> stringResource(R.string.telemetry_recirc_outer) to Brand.energy
                3 -> stringResource(R.string.telemetry_recirc_auto) to Brand.accent
                else -> "#${sv.value}" to Brand.muted
            }
            add(MetricCell(stringResource(R.string.telemetry_lbl_recirc), label, tint, sv, cardState))
        }
        m.defrostOn?.let { sv ->
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_defrost),
                    stringResource(if (sv.value) R.string.telemetry_on else R.string.telemetry_off),
                    if (sv.value) Brand.accent else Brand.muted,
                    sv,
                    cardState,
                ),
            )
        }
        m.steerHeatOn?.let { sv ->
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_steer_heat),
                    stringResource(if (sv.value) R.string.telemetry_on else R.string.telemetry_off),
                    if (sv.value) Brand.energy else Brand.muted,
                    sv,
                    cardState,
                ),
            )
        }
        if (activeSeats.isNotEmpty()) {
            activeSeats.forEach { (label, sv) ->
                val sc = sv!!.value
                val parts = buildList {
                    if (sc.heatLevel > 0) add(stringResource(R.string.telemetry_seat_heat_lvl_fmt, sc.heatLevel))
                    if (sc.ventLevel > 0) add(stringResource(R.string.telemetry_seat_vent_lvl_fmt, sc.ventLevel))
                }
                val tint = if (sc.heatLevel > 0) Brand.energy else Brand.accent
                add(MetricCell(label, parts.joinToString(" · "), tint, sv, cardState))
            }
        } else if (anySeatReported != null) {
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_seat_comfort),
                    stringResource(R.string.telemetry_off),
                    Brand.muted,
                    anySeatReported,
                    cardState,
                ),
            )
        }
        m.pm25?.let { sv ->
            val lvl = m.pm25Level?.value
            val (ratingText, ratingColor) = when (lvl) {
                1 -> stringResource(R.string.telemetry_pm25_good) to Brand.good
                2 -> stringResource(R.string.telemetry_pm25_fair) to Brand.good
                3 -> stringResource(R.string.telemetry_pm25_moderate) to Brand.energy
                4 -> stringResource(R.string.telemetry_pm25_poor) to Brand.crit
                5 -> stringResource(R.string.telemetry_pm25_severe) to Brand.crit
                else -> {
                    val col = when {
                        sv.value <= 35 -> Brand.good
                        sv.value <= 75 -> Brand.energy
                        else -> Brand.crit
                    }
                    null to col
                }
            }
            val valStr = if (ratingText != null) "${sv.value} µg/m³ · $ratingText" else "${sv.value} µg/m³"
            add(MetricCell(stringResource(R.string.telemetry_lbl_pm25), valStr, ratingColor, sv, cardState))
        }
        m.humidityPct?.let { sv ->
            add(MetricCell(stringResource(R.string.telemetry_lbl_humidity), "${sv.value}%", Brand.muted, sv, cardState))
        }
        m.overheatProtActive?.let { sv ->
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_overheat_prot),
                    stringResource(if (sv.value) R.string.telemetry_active else R.string.telemetry_off),
                    if (sv.value) Brand.accent else Brand.muted,
                    sv,
                    cardState,
                ),
            )
        }
        m.airBlowerActive?.let { sv ->
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_air_blower),
                    stringResource(if (sv.value) R.string.telemetry_on else R.string.telemetry_off),
                    if (sv.value) Brand.accent else Brand.muted,
                    sv,
                    cardState,
                ),
            )
        }
    }
    TelemetryCardShell(
        title = stringResource(R.string.telemetry_card_climate),
        badge = { CardSourceBadge(sources, m, nowMs) },
    ) {
        MetricChipGrid(cells, m.carIsParkSnap, nowMs)
    }
}

@Composable
private fun TelemetryPowertrainCard(m: MergedTelemetry, nowMs: Long, distanceUnit: String) {
    val showChargeSession = m.chargingState?.value in setOf(
        ChargingStatusKind.CHARGING,
        ChargingStatusKind.PLUGGED_IN,
        ChargingStatusKind.SCHEDULED,
    ) || m.chargePowerKw != null || m.timeToFullLabel != null

    val sources = listOfNotNull(
        m.soc?.source,
        m.rangeKm?.source,
        m.range100SocKm?.source,
        m.odoKm?.source,
        m.gear?.source,
        m.speedKmh?.source,
        m.tripMeter1Km?.source,
        m.tripMeter2Km?.source,
        m.avgSpeedKmh?.source,
        m.driveMode?.source,
        m.pwrFlow?.source,
        m.avgConsumption?.source,
        m.chargingState?.source,
        m.hvBattPreheat?.source,
        if (showChargeSession) m.chargePowerKw?.source else null,
        if (showChargeSession) m.chargeVolts?.source else null,
        if (showChargeSession) m.chargeAmps?.source else null,
        if (showChargeSession) m.acCurrentLimitA?.source else null,
        if (showChargeSession) m.timeToFullLabel?.source else null,
    )
    if (sources.isEmpty()) return
    val cardState = TelemetryMerger.summarizeCardSources(sources)

    val cells = buildList {
        m.soc?.let {
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_soc),
                    "${it.value}%",
                    if (it.value <= 20) Brand.crit else Brand.good,
                    it,
                    cardState,
                ),
            )
        }
        m.rangeKm?.let {
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_range),
                    Units.distance(it.value.toDouble(), distanceUnit),
                    Brand.accent,
                    it,
                    cardState,
                ),
            )
        }
        m.chargingState?.let { sv ->
            val (label, tint) = when (sv.value) {
                ChargingStatusKind.CHARGING -> stringResource(R.string.telemetry_chg_charging) to Brand.good
                ChargingStatusKind.SCHEDULED -> stringResource(R.string.telemetry_chg_scheduled) to Brand.accent
                ChargingStatusKind.COMPLETE -> stringResource(R.string.telemetry_chg_complete) to Brand.good
                ChargingStatusKind.PLUGGED_IN -> stringResource(R.string.telemetry_chg_plugged) to Brand.accent
                ChargingStatusKind.UNPLUGGED -> stringResource(R.string.telemetry_chg_unplugged) to Brand.muted
            }
            add(MetricCell(stringResource(R.string.telemetry_lbl_charging), label, tint, sv, cardState))
        }
        if (showChargeSession) {
            m.chargePowerKw?.let { sv ->
                val suffix = when {
                    m.chargeIsDc -> " · DC"
                    m.chargePhases == 3 -> " · 3Φ"
                    m.chargePhases == 1 -> " · 1Φ"
                    else -> ""
                }
                add(
                    MetricCell(
                        stringResource(R.string.telemetry_lbl_chg_power),
                        String.format(Locale.US, "%.1f kW%s", sv.value, suffix),
                        Brand.good,
                        sv,
                        cardState,
                    ),
                )
            }
            m.timeToFullLabel?.let { sv ->
                add(MetricCell(stringResource(R.string.telemetry_lbl_time_to_full), sv.value, Brand.accent, sv, cardState))
            }
            m.chargeVolts?.let { sv ->
                add(MetricCell(stringResource(R.string.telemetry_lbl_chg_volts), "${sv.value} V", Brand.muted, sv, cardState))
            }
            m.chargeAmps?.let { sv ->
                add(
                    MetricCell(
                        stringResource(R.string.telemetry_lbl_chg_amps),
                        String.format(Locale.US, "%.1f A", sv.value),
                        Brand.muted,
                        sv,
                        cardState,
                    ),
                )
            }
            m.acCurrentLimitA?.let { sv ->
                add(MetricCell(stringResource(R.string.telemetry_lbl_ac_limit), "${sv.value} A", Brand.muted, sv, cardState))
            }
        }
        m.hvBattPreheat?.let { sv ->
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_batt_preheat),
                    stringResource(if (sv.value) R.string.telemetry_active else R.string.telemetry_off),
                    if (sv.value) Brand.energy else Brand.muted,
                    sv,
                    cardState,
                ),
            )
        }
        m.range100SocKm?.let { sv ->
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_range_100),
                    Units.distance(sv.value.toDouble(), distanceUnit),
                    Brand.muted,
                    sv,
                    cardState,
                ),
            )
        }
        m.avgConsumption?.let { sv ->
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_avg_cons),
                    String.format(Locale.US, "%.1f kWh/100km", sv.value),
                    Brand.muted,
                    sv,
                    cardState,
                ),
            )
        }
        m.odoKm?.let {
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_odo),
                    Units.distance(it.value.toDouble(), distanceUnit),
                    Brand.muted,
                    it,
                    cardState,
                ),
            )
        }
        m.tripMeter1Km?.let { sv ->
            val v = Units.distanceValue(sv.value, distanceUnit)
            val suffix = Units.distanceSuffix(distanceUnit)
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_trip_a),
                    String.format(Locale.US, "%.1f %s", v, suffix),
                    Brand.muted,
                    sv,
                    cardState,
                ),
            )
        }
        m.tripMeter2Km?.let { sv ->
            val v = Units.distanceValue(sv.value, distanceUnit)
            val suffix = Units.distanceSuffix(distanceUnit)
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_trip_b),
                    String.format(Locale.US, "%.1f %s", v, suffix),
                    Brand.muted,
                    sv,
                    cardState,
                ),
            )
        }
        m.gear?.let { add(MetricCell(stringResource(R.string.telemetry_lbl_gear), it.value, Brand.text, it, cardState)) }
        m.speedKmh?.let {
            val spd = Units.speedValue(it.value, distanceUnit)
            val spdUnit = Units.speedUnitLabel(distanceUnit)
            add(MetricCell(stringResource(R.string.telemetry_lbl_speed), "$spd $spdUnit", Brand.text, it, cardState))
        }
        m.avgSpeedKmh?.let { sv ->
            val spd = Units.speedValue(sv.value, distanceUnit)
            val spdUnit = Units.speedUnitLabel(distanceUnit)
            add(MetricCell(stringResource(R.string.telemetry_lbl_avg_speed), "$spd $spdUnit", Brand.muted, sv, cardState))
        }
        m.driveMode?.let { sv ->
            val name = when (sv.value) {
                0x22010101 -> stringResource(R.string.telemetry_mode_comfort)
                0x22010102 -> stringResource(R.string.telemetry_mode_standard)
                0x22010103 -> stringResource(R.string.telemetry_mode_sport)
                else -> "#${sv.value}"
            }
            add(MetricCell(stringResource(R.string.telemetry_lbl_drive_mode), name, Brand.accent, sv, cardState))
        }
        m.pwrFlow?.let { sv ->
            val (label, tint) = when (sv.value) {
                0x24010113 -> stringResource(R.string.telemetry_pwr_drive) to Brand.accent
                0x24010114 -> stringResource(R.string.telemetry_pwr_idle) to Brand.muted
                0x24010115 -> stringResource(R.string.telemetry_pwr_regen) to Brand.good
                0 -> stringResource(R.string.telemetry_pwr_not_ready) to Brand.muted
                else -> "#${sv.value}" to Brand.muted
            }
            add(MetricCell(stringResource(R.string.telemetry_lbl_pwr_flow), label, tint, sv, cardState))
        }
    }
    TelemetryCardShell(
        title = stringResource(R.string.telemetry_card_powertrain),
        badge = { CardSourceBadge(sources, m, nowMs) },
    ) {
        MetricChipGrid(cells, m.carIsParkSnap, nowMs)
    }
}

@Composable
private fun TelemetryTiresHealthCard(
    m: MergedTelemetry,
    nowMs: Long,
    pressureUnit: String,
    distanceUnit: String,
    tempUnit: String,
) {
    val sources = listOfNotNull(
        m.tireFL?.source,
        m.tireFR?.source,
        m.tireRL?.source,
        m.tireRR?.source,
        m.aux12vVolts?.source,
        m.serviceKm?.source,
        m.serviceDays?.source,
        m.brakeFluidOk?.source,
        m.washerFluidOk?.source,
    )
    if (sources.isEmpty()) return
    val cardState = TelemetryMerger.summarizeCardSources(sources)

    fun tireCell(label: String, sv: SourcedValue<TireReading>?): MetricCell? {
        if (sv == null) return null
        val t = sv.value
        val parts = buildList {
            t.pressureKpa?.let { add(Units.pressure(it, pressureUnit)) }
            t.tempC?.let { add(Units.temp(it, tempUnit)) }
        }
        if (parts.isEmpty()) return null
        val color = when {
            t.hasWarning -> Brand.crit
            t.pressureKpa != null && t.pressureKpa < 210.0 -> Brand.energy
            else -> Brand.good
        }
        return MetricCell(label, parts.joinToString(" · "), color, sv, cardState)
    }

    val cells = buildList {
        tireCell(stringResource(R.string.telemetry_tire_fl), m.tireFL)?.let(::add)
        tireCell(stringResource(R.string.telemetry_tire_fr), m.tireFR)?.let(::add)
        tireCell(stringResource(R.string.telemetry_tire_rl), m.tireRL)?.let(::add)
        tireCell(stringResource(R.string.telemetry_tire_rr), m.tireRR)?.let(::add)

        m.aux12vVolts?.let { sv ->
            val voltsStr = String.format(Locale.US, "%.2f V", sv.value)
            val pct = m.aux12vPct?.value
            val fullStr = if (pct != null) "$voltsStr · $pct%" else voltsStr
            val tint = when {
                sv.value < 11.6 -> Brand.crit
                sv.value < 11.9 -> Brand.energy
                else -> Brand.good
            }
            add(MetricCell(stringResource(R.string.telemetry_lbl_12v_batt), fullStr, tint, sv, cardState))
        }

        if (m.serviceKm != null || m.serviceDays != null) {
            val svRef = m.serviceKm ?: m.serviceDays!!
            val parts = buildList {
                m.serviceKm?.value?.let { km ->
                    add(Units.distance(km.toDouble(), distanceUnit))
                }
                m.serviceDays?.value?.let { days ->
                    add(
                        if (days >= 60) {
                            stringResource(R.string.telemetry_service_months_fmt, (days + 15) / 30)
                        } else {
                            stringResource(R.string.telemetry_service_days_fmt, days)
                        },
                    )
                }
            }
            val dueSoon = (m.serviceKm?.value?.let { it < 1500 } == true) ||
                (m.serviceDays?.value?.let { it < 30 } == true)
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_next_service),
                    parts.joinToString(" · "),
                    if (dueSoon) Brand.energy else Brand.muted,
                    svRef,
                    cardState,
                ),
            )
        }

        m.brakeFluidOk?.let { sv ->
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_brake_fluid),
                    stringResource(if (sv.value) R.string.telemetry_status_ok else R.string.telemetry_status_low),
                    if (sv.value) Brand.good else Brand.crit,
                    sv,
                    cardState,
                ),
            )
        }
        m.washerFluidOk?.let { sv ->
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_washer_fluid),
                    stringResource(if (sv.value) R.string.telemetry_status_ok else R.string.telemetry_status_low),
                    if (sv.value) Brand.good else Brand.energy,
                    sv,
                    cardState,
                ),
            )
        }
    }

    TelemetryCardShell(
        title = stringResource(R.string.telemetry_card_tires_health),
        badge = { CardSourceBadge(sources, m, nowMs) },
    ) {
        MetricChipGrid(cells, m.carIsParkSnap, nowMs)
    }
}

@Composable
private fun TelemetryCabinLightsCard(m: MergedTelemetry, nowMs: Long) {
    val sources = listOfNotNull(
        m.seatsMask?.source,
        m.drvBelt?.source,
        m.pasBelt?.source,
        m.rlBelt?.source,
        m.rcBelt?.source,
        m.rrBelt?.source,
        m.lightsMask?.source,
    )
    if (sources.isEmpty()) return
    val cardState = TelemetryMerger.summarizeCardSources(sources)
    val occ = stringResource(R.string.telemetry_occupied)
    val empty = stringResource(R.string.telemetry_empty)
    val fastened = stringResource(R.string.telemetry_fastened)
    val unfastened = stringResource(R.string.telemetry_unfastened)
    val onStr = stringResource(R.string.telemetry_on)
    val offStr = stringResource(R.string.telemetry_off)

    fun beltCell(label: String, sv: SourcedValue<Boolean>?): MetricCell? = sv?.let {
        MetricCell(
            label = label,
            value = if (it.value) fastened else unfastened,
            color = if (it.value) Brand.good else Brand.muted,
            sourced = it,
            cardState = cardState,
        )
    }

    val cells = buildList {
        m.seatsMask?.let { sv ->
            val mask = sv.value
            val drv = (mask and 1) != 0
            val pas = (mask and 2) != 0
            val rl = (mask and 4) != 0
            val rc = (mask and 8) != 0
            val rr = (mask and 16) != 0
            add(MetricCell(stringResource(R.string.telemetry_seat_drv), if (drv) occ else empty, if (drv) Brand.accent else Brand.muted, sv, cardState))
            add(MetricCell(stringResource(R.string.telemetry_seat_pas), if (pas) occ else empty, if (pas) Brand.accent else Brand.muted, sv, cardState))
            add(MetricCell(stringResource(R.string.telemetry_seat_rl), if (rl) occ else empty, if (rl) Brand.accent else Brand.muted, sv, cardState))
            add(MetricCell(stringResource(R.string.telemetry_seat_rc), if (rc) occ else empty, if (rc) Brand.accent else Brand.muted, sv, cardState))
            add(MetricCell(stringResource(R.string.telemetry_seat_rr), if (rr) occ else empty, if (rr) Brand.accent else Brand.muted, sv, cardState))
        }
        beltCell(stringResource(R.string.telemetry_lbl_drv_belt), m.drvBelt)?.let(::add)
        beltCell(stringResource(R.string.telemetry_lbl_pas_belt), m.pasBelt)?.let(::add)
        beltCell(stringResource(R.string.telemetry_lbl_rl_belt), m.rlBelt)?.let(::add)
        beltCell(stringResource(R.string.telemetry_lbl_rc_belt), m.rcBelt)?.let(::add)
        beltCell(stringResource(R.string.telemetry_lbl_rr_belt), m.rrBelt)?.let(::add)
        m.lightsMask?.let { sv ->
            val mask = sv.value
            val low = (mask and 1) != 0
            val high = (mask and 2) != 0
            val drl = (mask and 4) != 0
            val fog = (mask and 8) != 0
            add(MetricCell(stringResource(R.string.telemetry_light_low), if (low) onStr else offStr, if (low) Brand.accent else Brand.muted, sv, cardState))
            add(MetricCell(stringResource(R.string.telemetry_light_high), if (high) onStr else offStr, if (high) Brand.accent else Brand.muted, sv, cardState))
            add(MetricCell(stringResource(R.string.telemetry_light_drl), if (drl) onStr else offStr, if (drl) Brand.accent else Brand.muted, sv, cardState))
            add(MetricCell(stringResource(R.string.telemetry_light_fog), if (fog) onStr else offStr, if (fog) Brand.energy else Brand.muted, sv, cardState))
        }
    }
    TelemetryCardShell(
        title = stringResource(R.string.telemetry_card_cabin_lights),
        badge = { CardSourceBadge(sources, m, nowMs) },
    ) {
        MetricChipGrid(cells, m.carIsParkSnap, nowMs)
    }
}

@Composable
private fun TelemetryHeadUnitCard(m: MergedTelemetry, nowMs: Long) {
    val hasUsb = m.usbFreeGb != null && m.usbTotalGb != null
    val sources = listOfNotNull(
        m.screenOn?.source,
        m.recording?.source,
        m.btBridge?.source,
        if (hasUsb) m.usbFreeGb?.source else null,
        m.gps?.source,
        m.cfgVersion?.source,
        m.appVer?.source,
    )
    if (sources.isEmpty()) return
    val cardState = TelemetryMerger.summarizeCardSources(sources)

    val cells = buildList {
        m.screenOn?.let { sv ->
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_screen),
                    stringResource(if (sv.value) R.string.telemetry_awake else R.string.telemetry_dark),
                    if (sv.value) Brand.good else Brand.muted,
                    sv,
                    cardState,
                ),
            )
        }
        m.recording?.let { sv ->
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_recording),
                    stringResource(if (sv.value) R.string.telemetry_recording else R.string.telemetry_idle),
                    if (sv.value) Brand.good else Brand.muted,
                    sv,
                    cardState,
                ),
            )
        }
        m.btBridge?.let { sv ->
            val raw = sv.value
            val (label, tint) = when {
                raw == "listening" -> stringResource(R.string.telemetry_bt_listening) to Brand.good
                raw == "bt_off" -> stringResource(R.string.telemetry_bt_car_off) to Brand.muted
                raw == "no_permission" -> stringResource(R.string.telemetry_bt_no_perm) to Brand.energy
                raw.startsWith("unsupported") -> stringResource(R.string.telemetry_bt_unsupported) to Brand.energy
                raw == "stopped" -> stringResource(R.string.telemetry_bt_stopped) to Brand.muted
                else -> raw to Brand.muted
            }
            add(MetricCell(stringResource(R.string.telemetry_lbl_bt_bridge), label, tint, sv, cardState))
        }
        if (hasUsb) {
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_usb),
                    String.format(Locale.US, "%.1f / %.1f GB", m.usbFreeGb!!.value, m.usbTotalGb!!.value),
                    Brand.accent,
                    m.usbFreeGb,
                    cardState,
                ),
            )
        }
        m.gps?.let { sv ->
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_gps),
                    String.format(Locale.US, "%.4f, %.4f", sv.value.first, sv.value.second),
                    Brand.muted,
                    sv,
                    cardState,
                ),
            )
        }
        m.cfgVersion?.let { sv ->
            add(MetricCell(stringResource(R.string.telemetry_lbl_cfg_ver), "v${sv.value}", Brand.muted, sv, cardState))
        }
        m.appVer?.let { sv ->
            add(MetricCell(stringResource(R.string.telemetry_lbl_app_ver), sv.value, Brand.muted, sv, cardState))
        }
    }
    TelemetryCardShell(
        title = stringResource(R.string.telemetry_card_headunit),
        badge = { CardSourceBadge(sources, m, nowMs) },
    ) {
        MetricChipGrid(cells, m.carIsParkSnap, nowMs)
    }
}

private data class MetricCell(
    val label: String,
    val value: String,
    val color: Color,
    val sourced: SourcedValue<*>? = null,
    val cardState: CardSourceState = CardSourceState.EMPTY,
)

/** Uniform equal-width 2-column metric grid so every telemetry chip aligns cleanly to the edge. */
@Composable
private fun MetricChipGrid(
    cells: List<MetricCell>,
    carIsParkSnap: Boolean,
    nowMs: Long,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        cells.chunked(2).forEach { pair ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MetricChip(
                    cell = pair[0],
                    carIsParkSnap = carIsParkSnap,
                    nowMs = nowMs,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                if (pair.size == 2) {
                    MetricChip(
                        cell = pair[1],
                        carIsParkSnap = carIsParkSnap,
                        nowMs = nowMs,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun MetricChip(
    cell: MetricCell,
    carIsParkSnap: Boolean,
    nowMs: Long,
    modifier: Modifier = Modifier,
) {
    val isCached = cell.sourced?.source == FieldSource.CAR_CACHED
    val microTag = microTagFor(cell.sourced, cell.cardState, carIsParkSnap, nowMs)
    val bgAlpha = if (isCached) 0.06f else 0.11f
    val borderAlpha = if (isCached) 0.14f else 0.22f
    val valColor = if (isCached) cell.color.copy(alpha = 0.80f) else cell.color
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(cell.color.copy(alpha = bgAlpha))
            .border(0.5.dp, cell.color.copy(alpha = borderAlpha), shape)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = cell.label,
                fontSize = 10.5.sp,
                lineHeight = 13.sp,
                color = Brand.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = cell.value,
                fontSize = 13.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = valColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (microTag != null) {
            Text(
                text = microTag.first,
                fontSize = 9.sp,
                lineHeight = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = microTag.second.copy(alpha = if (isCached) 0.85f else 0.95f),
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
    }
}

@Composable
private fun PctBarRow(
    label: String,
    valueText: String,
    pct: Int,
    color: Color,
    microTag: Pair<String, Color>? = null,
    cached: Boolean = false,
) {
    val barColor = if (cached) color.copy(alpha = 0.70f) else color
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f, fill = false),
            ) {
                Text(
                    text = label,
                    fontSize = 12.5.sp,
                    color = if (cached) Brand.text.copy(alpha = 0.82f) else Brand.text,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (microTag != null) {
                    Text(
                        text = microTag.first,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = microTag.second.copy(alpha = 0.9f),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            Text(valueText, fontSize = 12.5.sp, color = barColor, fontWeight = FontWeight.SemiBold)
        }
        LinearProgressIndicator(
            progress = { (pct / 100f).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
            color = barColor,
        )
    }
}

private fun formatClockHm(epochMs: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMs))

@Composable
private fun formatAgeLong(epochMs: Long, nowMs: Long): String {
    val ageMin = ((nowMs - epochMs) / 60_000L).coerceAtLeast(0L)
    return when {
        ageMin == 0L -> stringResource(R.string.live_dash_age_just_now)
        ageMin < 60L -> stringResource(R.string.telemetry_age_min, ageMin.toInt())
        else -> stringResource(R.string.telemetry_age_hr, (ageMin / 60L).toInt())
    }
}

@Composable
private fun formatAgeShort(epochMs: Long, nowMs: Long): String {
    if (epochMs <= 0L) return "—"
    val ageMin = ((nowMs - epochMs) / 60_000L).coerceAtLeast(0L)
    return when {
        ageMin == 0L -> stringResource(R.string.telemetry_age_short_now)
        ageMin < 60L -> stringResource(R.string.telemetry_age_short_min, ageMin.toInt())
        ageMin < 24L * 60L -> stringResource(R.string.telemetry_age_short_hr, (ageMin / 60L).toInt())
        else -> stringResource(R.string.telemetry_age_short_day, (ageMin / (24L * 60L)).toInt())
    }
}

@Composable
private fun formatParkedDuration(parkedSinceMs: Long, nowMs: Long): String {
    val totalMin = ((nowMs - parkedSinceMs) / 60_000L).coerceAtLeast(0L)
    val days = (totalMin / (24L * 60L)).toInt()
    val hours = ((totalMin % (24L * 60L)) / 60L).toInt()
    val mins = (totalMin % 60L).toInt()
    return when {
        totalMin < 1L -> stringResource(R.string.telemetry_age_short_now)
        days > 0 -> stringResource(R.string.telemetry_dur_d_h_fmt, days, hours)
        hours > 0 -> stringResource(R.string.telemetry_dur_h_m_fmt, hours, mins)
        else -> stringResource(R.string.telemetry_age_short_min, mins)
    }
}

private fun fmtTemp(celsius: Double, unit: String): String =
    if (unit.equals("f", ignoreCase = true)) {
        String.format(Locale.US, "%.1f°F", celsius * 9.0 / 5.0 + 32.0)
    } else {
        String.format(Locale.US, "%.1f°C", celsius)
    }

@Composable
private fun TelemetryCloudDiagCard() {
    val rawDiag by com.openzeekr.app.net.model.VehicleStatus.latestRawFieldDiag.collectAsState()
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    com.openzeekr.app.ui.PersistentCollapsibleDrawer(
        storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_TELEMETRY_CLOUD_DIAG,
        title = stringResource(R.string.telemetry_cloud_diag_title),
        summary = stringResource(R.string.telemetry_cloud_diag_summary),
        defaultExpanded = false,
    ) {
        if (rawDiag.isBlank()) {
            Text(
                text = stringResource(R.string.telemetry_cloud_diag_empty),
                fontSize = 11.5.sp,
                color = Brand.muted,
            )
        } else {
            val copyShape = RoundedCornerShape(10.dp)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .clip(copyShape)
                        .background(Brand.accent.copy(alpha = 0.16f))
                        .border(0.8.dp, Brand.accent, copyShape)
                        .clickable {
                            clipboard.setText(androidx.compose.ui.text.AnnotatedString(rawDiag))
                            copied = true
                        }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                ) {
                    Text(
                        text = stringResource(R.string.telemetry_cloud_diag_copy),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Brand.accent,
                    )
                }
                if (copied) {
                    Text(
                        text = stringResource(R.string.telemetry_cloud_diag_copied),
                        fontSize = 11.sp,
                        color = Brand.good,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Brand.surface2)
                    .border(0.6.dp, Brand.cardBorder, RoundedCornerShape(10.dp))
                    .padding(10.dp),
            ) {
                Text(
                    text = rawDiag,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                    color = Brand.muted,
                )
            }
        }
    }
}

private val TELEMETRY_RHD_COUNTRIES = setOf(
    "AU", "GB", "UK", "IE", "NZ", "JP", "SG", "HK", "TH", "MY", "ZA", "IN", "ID", "CY", "MT",
)
