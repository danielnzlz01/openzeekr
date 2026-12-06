package com.openzeekr.app.carbridge

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import com.openzeekr.app.R
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Dedicated **Telemetry** tab displaying rich, on-demand ECARX car data fetched directly from
 * `zeekr-shortcut-car` via Classic BT RFCOMM (local-first) or `ntfy` (`cmd: "status"`).
 *
 * Never polls automatically on tab switch; shows the last persisted snapshot with its exact
 * timestamp and enforces a 5-second refresh cooldown to protect `ntfy` rate limits.
 */
@Composable
fun TelemetryScreen(
    snackbar: (String) -> Unit,
    modifier: Modifier = Modifier,
    showPageHeader: Boolean = true,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val bridgeStore = remember(ctx) { CarBridgeStore.get(ctx) }
    val bridge by bridgeStore.state.collectAsState()
    val live by bridgeStore.liveStatus.collectAsState()
    val ntfyCfg by remember(ctx) { SentryNtfyStore.get(ctx).state }.collectAsState()

    LaunchedEffect(Unit) {
        bridgeStore.recomputeDirtyState(ctx)
    }

    var refreshing by remember { mutableStateOf(false) }
    var showQuickActions by remember { mutableStateOf(false) }

    fun refreshTelemetry() {
        if (!ntfyCfg.isConfigured || refreshing || bridge.syncingNow) return
        val now = System.currentTimeMillis()
        if (now - bridgeStore.lastTelemetryRefreshTapMs < 5_000L) {
            snackbar(ctx.getString(R.string.telemetry_cooldown_toast))
            return
        }
        bridgeStore.lastTelemetryRefreshTapMs = now
        refreshing = true
        scope.launch {
            val reply = withContext(Dispatchers.IO) {
                val btReply = CarBtBridgeClient.requestLiveStatusWithRaw(
                    context = ctx,
                    topic = ntfyCfg.topic,
                )
                if (btReply != null) {
                    btReply.copy(status = btReply.status.copy(transport = "bt"))
                } else {
                    SentryNtfyClient.requestLiveStatusWithRaw(
                        serverUrl = ntfyCfg.serverUrl,
                        topic = ntfyCfg.topic,
                    )?.also { CarBtBridgeClient.noteTransport("ntfy") }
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

    fun syncAndRefresh() {
        if (!ntfyCfg.isConfigured || refreshing || bridge.syncingNow) return
        bridgeStore.markDirty(requestSync = true)
        CarBridgeSyncWorker.syncNow(ctx, force = true)
        snackbar(ctx.getString(R.string.car_bridge_sync_triggered))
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
            live = live,
            refreshing = refreshing,
            compact = !showPageHeader,
            onRefresh = ::refreshTelemetry,
            onSyncAndRefresh = ::syncAndRefresh,
            onOpenQuickActions = { showQuickActions = true },
        )
        val snap = live
        if (ntfyCfg.isConfigured && snap != null) {
            val cards = buildList<@Composable () -> Unit> {
                add { TelemetrySecurityCard(snap) }
                add { TelemetryDoorsCard(snap) }
                if (snap.winFL != null || snap.winFR != null || snap.winRL != null || snap.winRR != null || snap.shadePct != null) {
                    add { TelemetryWindowsShadeCard(snap) }
                }
                if (snap.cabinC != null || snap.outC != null || snap.battC != null || snap.hvacOn != null || snap.hvacDrvC != null || snap.hvacPasC != null || snap.circ != null) {
                    add { TelemetryClimateCard(snap) }
                }
                if (snap.soc != null || snap.rangeKm != null || snap.odoKm != null || snap.gear != null || snap.speedKmh != null || snap.driveMode != null) {
                    add { TelemetryPowertrainCard(snap) }
                }
                if (snap.seatsMask != null || snap.drvBelt != null || snap.lightsMask != null) {
                    add { TelemetryCabinLightsCard(snap) }
                }
                val hasUsb = snap.usbFreeGb != null && snap.usbTotalGb != null
                val hasGps = snap.lat != null && snap.lon != null
                if (snap.screenOn != null || snap.recording != null || hasUsb || hasGps || snap.cfgVersion > 0L || snap.appVer != null || snap.btBridge != null) {
                    add { TelemetryHeadUnitCard(snap) }
                }
            }
            com.openzeekr.app.foldable.AdaptiveTwoColumnGrid(
                items = cards,
                spacing = if (Brand.isStudio) 12.dp else 14.dp,
            )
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
    live: CarLiveStatus?,
    refreshing: Boolean,
    compact: Boolean,
    onRefresh: () -> Unit,
    onSyncAndRefresh: () -> Unit,
    onOpenQuickActions: () -> Unit,
) {
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(live?.receivedAtMs) {
        nowMs = System.currentTimeMillis()
        if (live != null) {
            while (true) {
                delay(15_000L)
                nowMs = System.currentTimeMillis()
            }
        }
    }
    val needsConfigSync = bridge.isOutdated || bridge.hasSyncWarning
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

    val fresh = live != null && live.isFresh(nowMs)
    val badgeText = when {
        bridge.syncingNow -> stringResource(R.string.car_bridge_sync_pill_syncing)
        refreshing -> stringResource(R.string.live_dash_pill_pinging)
        fresh && live?.transport == "bt" -> stringResource(R.string.telemetry_pill_live_bt)
        fresh -> stringResource(R.string.telemetry_pill_live)
        live != null -> stringResource(R.string.telemetry_pill_cached)
        else -> stringResource(R.string.telemetry_pill_idle)
    }
    val badgeColor = when {
        busy -> Brand.accent
        fresh -> Brand.good
        live != null -> Brand.muted
        else -> Brand.faint
    }

    val ageStr = if (live != null) {
        val ageMin = ((nowMs - live.receivedAtMs) / 60_000L).coerceAtLeast(0L)
        when {
            ageMin == 0L -> stringResource(R.string.live_dash_age_just_now)
            ageMin < 60L -> stringResource(R.string.telemetry_age_min, ageMin.toInt())
            else -> stringResource(R.string.telemetry_age_hr, (ageMin / 60L).toInt())
        }
    } else {
        ""
    }
    val clock = if (live != null) SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(live.receivedAtMs)) else ""
    val clockFull = if (live != null) SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(live.receivedAtMs)) else ""

    // Sleek compact status bar inside the Dual-Pane right companion pane (~120 dp saved!)
    // Automatically expands a crisp 1-line diff footer only when car settings are Outdated/Pending.
    if (compact && ntfyConfigured) {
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
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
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
                        Text(
                            text = if (live != null) "$clock · $ageStr" else stringResource(R.string.telemetry_pill_idle),
                            fontSize = 11.5.sp,
                            color = if (fresh) Brand.good else Brand.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = stringResource(R.string.car_quick_actions_pill),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Brand.good,
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(Brand.good.copy(alpha = 0.13f))
                            .border(1.dp, Brand.good.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                            .clickable(role = Role.Button, onClick = onOpenQuickActions)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                    actionPill()
                }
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

    TelemetryCardShell(
        title = stringResource(R.string.telemetry_source_title),
        subtitle = stringResource(R.string.telemetry_source_sub),
        badge = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (showSyncStrip && !bridge.syncingNow) {
                    if (Brand.isStudio) StudioPill(syncPillText, syncPillColor)
                    else Text(syncPillText, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = syncPillColor)
                }
                if (Brand.isStudio) StudioPill(badgeText, badgeColor)
                else Text(badgeText, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = badgeColor)
            }
        },
    ) {
        if (!ntfyConfigured) {
            if (Brand.isStudio) {
                StudioNote(stringResource(R.string.car_bridge_sync_not_configured), icon = Icons.Outlined.Info)
            } else {
                Text(stringResource(R.string.car_bridge_sync_not_configured), fontSize = 12.sp, color = Brand.muted)
            }
        } else {
            val tsLine = if (live != null) {
                stringResource(R.string.telemetry_last_updated_fmt, clockFull, ageStr)
            } else {
                stringResource(R.string.telemetry_empty_hint)
            }
            val btnLabel = stringResource(
                if (needsConfigSync) R.string.car_bridge_sync_now_btn else R.string.telemetry_refresh_btn,
            )
            val classicBusyLabel = stringResource(
                if (bridge.syncingNow) R.string.car_bridge_sync_pill_syncing else R.string.live_dash_pill_pinging,
            )
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val inlineWide = maxWidth.value.toInt() >= com.openzeekr.app.foldable.FoldableMetrics.TWO_COLUMN_PANE_DP
                if (inlineWide) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                tsLine,
                                fontSize = 12.5.sp,
                                color = if (fresh) Brand.good else Brand.muted,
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
                            StudioButton(
                                text = stringResource(R.string.car_quick_actions_pill),
                                style = StudioButtonStyle.Tonal,
                                onClick = onOpenQuickActions,
                            )
                            StudioButton(
                                text = btnLabel,
                                style = if (needsConfigSync) StudioButtonStyle.Primary else StudioButtonStyle.Tonal,
                                busy = busy,
                                onClick = primaryAction,
                            )
                        } else {
                            GhostButton(
                                text = stringResource(R.string.car_quick_actions_pill),
                                tint = Brand.good,
                                onClick = onOpenQuickActions,
                            )
                            GhostButton(
                                text = if (busy) classicBusyLabel else btnLabel,
                                enabled = !busy,
                                onClick = primaryAction,
                            )
                        }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(tsLine, fontSize = 12.5.sp, color = if (fresh) Brand.good else Brand.muted)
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
                                StudioButton(
                                    text = stringResource(R.string.car_quick_actions_pill),
                                    style = StudioButtonStyle.Tonal,
                                    onClick = onOpenQuickActions,
                                )
                            } else {
                                GhostButton(
                                    text = if (busy) classicBusyLabel else btnLabel,
                                    modifier = Modifier.weight(1f),
                                    enabled = !busy,
                                    onClick = primaryAction,
                                )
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

@Composable
private fun TelemetrySecurityCard(s: CarLiveStatus) {
    val dash = "—"
    val lockLabel = when (s.locked) {
        true -> stringResource(R.string.telemetry_locked)
        false -> stringResource(R.string.telemetry_unlocked)
        null -> dash
    }
    val lockColor = when (s.locked) {
        true -> Brand.good
        false -> Brand.energy
        null -> Brand.muted
    }
    val (sentryLabel, sentryColor) = when (s.sentry) {
        4 -> stringResource(R.string.live_dash_sentry_alarm) to Brand.crit
        3 -> stringResource(R.string.live_dash_sentry_alert) to Brand.energy
        2 -> stringResource(R.string.live_dash_sentry_armed) to Brand.good
        1 -> stringResource(R.string.telemetry_sentry_standby) to Brand.accent
        0 -> stringResource(R.string.telemetry_off) to Brand.muted
        else -> dash to Brand.muted
    }
    val valetLabel = if (s.valetActive) stringResource(R.string.live_dash_valet_active) else stringResource(R.string.telemetry_off)
    val valetColor = if (s.valetActive) Brand.energy else Brand.muted
    val (ignLabel, ignColor) = when (s.ign?.uppercase(Locale.ROOT)) {
        "DRIVING" -> stringResource(R.string.telemetry_ign_driving) to Brand.good
        "ON" -> stringResource(R.string.telemetry_ign_on) to Brand.accent
        "ACC" -> stringResource(R.string.telemetry_ign_acc) to Brand.energy
        "OFF" -> stringResource(R.string.telemetry_ign_off) to Brand.muted
        null -> dash to Brand.muted
        else -> s.ign to Brand.muted
    }

    val cells = listOf(
        MetricCell(stringResource(R.string.telemetry_lbl_lock), lockLabel, lockColor),
        MetricCell(stringResource(R.string.telemetry_lbl_sentry), sentryLabel, sentryColor),
        MetricCell(stringResource(R.string.telemetry_lbl_valet), valetLabel, valetColor),
        MetricCell(stringResource(R.string.telemetry_lbl_ignition), ignLabel, ignColor),
    )

    TelemetryCardShell(title = stringResource(R.string.telemetry_card_security)) {
        MetricChipGrid(cells)
    }
}

@Composable
private fun TelemetryDoorsCard(s: CarLiveStatus) {
    val dash = "—"
    val closed = stringResource(R.string.telemetry_closed)
    val open = stringResource(R.string.telemetry_open)
    fun doorCell(name: String, isOpen: Boolean) = MetricCell(
        label = name,
        value = if (isOpen) open else closed,
        color = if (isOpen) Brand.energy else Brand.good,
    )
    val portLabel = when (s.chargePortOpen) {
        true -> open
        false -> closed
        null -> dash
    }
    val portColor = when (s.chargePortOpen) {
        true -> Brand.energy
        false -> Brand.good
        null -> Brand.muted
    }
    val (mirrorLabel, mirrorColor) = when (s.mirrorsFolded) {
        true -> stringResource(R.string.telemetry_mirrors_folded) to Brand.good
        false -> stringResource(R.string.telemetry_mirrors_open) to Brand.accent
        null -> dash to Brand.muted
    }
    TelemetryCardShell(title = stringResource(R.string.telemetry_card_exterior_doors)) {
        MetricChipGrid(
            listOf(
                doorCell(stringResource(R.string.live_dash_part_driver), s.doorDriverOpen),
                doorCell(stringResource(R.string.live_dash_part_passenger), s.doorPassengerOpen),
                doorCell(stringResource(R.string.live_dash_part_rl), s.doorRearLeftOpen),
                doorCell(stringResource(R.string.live_dash_part_rr), s.doorRearRightOpen),
                doorCell(stringResource(R.string.live_dash_part_frunk), s.frunkOpen),
                doorCell(stringResource(R.string.live_dash_part_trunk), s.trunkOpen),
                MetricCell(stringResource(R.string.telemetry_lbl_charge_port), portLabel, portColor),
                MetricCell(stringResource(R.string.telemetry_lbl_mirrors), mirrorLabel, mirrorColor),
            ),
        )
    }
}

@Composable
private fun TelemetryWindowsShadeCard(s: CarLiveStatus) {
    val hasWindows = s.winFL != null || s.winFR != null || s.winRL != null || s.winRR != null
    val hasShade = s.shadePct != null
    if (!hasWindows && !hasShade) return

    TelemetryCardShell(title = stringResource(R.string.telemetry_card_windows)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            s.shadePct?.let { pct ->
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
                )
            }
            if (hasWindows) {
                s.winFL?.let { PctBarRow(stringResource(R.string.telemetry_win_fl), winLabel(it), it, if (it > 0) Brand.energy else Brand.good) }
                s.winFR?.let { PctBarRow(stringResource(R.string.telemetry_win_fr), winLabel(it), it, if (it > 0) Brand.energy else Brand.good) }
                s.winRL?.let { PctBarRow(stringResource(R.string.telemetry_win_rl), winLabel(it), it, if (it > 0) Brand.energy else Brand.good) }
                s.winRR?.let { PctBarRow(stringResource(R.string.telemetry_win_rr), winLabel(it), it, if (it > 0) Brand.energy else Brand.good) }
            }
        }
    }
}

@Composable
private fun winLabel(pct: Int): String = when {
    pct <= 0 -> stringResource(R.string.telemetry_closed)
    pct >= 100 -> stringResource(R.string.telemetry_open)
    else -> "$pct%"
}

@Composable
private fun TelemetryClimateCard(s: CarLiveStatus) {
    if (s.cabinC == null && s.outC == null && s.battC == null && s.hvacOn == null && s.hvacDrvC == null && s.hvacPasC == null && s.circ == null) return
    val cells = buildList {
        s.cabinC?.let { add(MetricCell(stringResource(R.string.telemetry_lbl_cabin), fmtDeg(it), Brand.accent)) }
        s.outC?.let { add(MetricCell(stringResource(R.string.telemetry_lbl_outside), fmtDeg(it), Brand.muted)) }
        s.battC?.let { add(MetricCell(stringResource(R.string.telemetry_lbl_batt_temp), fmtDeg(it), Brand.energy)) }
        s.hvacOn?.let {
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_hvac),
                    stringResource(if (it) R.string.telemetry_on else R.string.telemetry_off),
                    if (it) Brand.accent else Brand.muted,
                ),
            )
        }
        s.hvacDrvC?.let { add(MetricCell(stringResource(R.string.telemetry_lbl_set_drv), fmtDeg(it), Brand.accent)) }
        s.hvacPasC?.let { add(MetricCell(stringResource(R.string.telemetry_lbl_set_pas), fmtDeg(it), Brand.accent)) }
        s.circ?.let { mode ->
            val (label, tint) = when (mode) {
                1 -> stringResource(R.string.telemetry_recirc_inner) to Brand.good
                2 -> stringResource(R.string.telemetry_recirc_outer) to Brand.energy
                3 -> stringResource(R.string.telemetry_recirc_auto) to Brand.accent
                else -> "#$mode" to Brand.muted
            }
            add(MetricCell(stringResource(R.string.telemetry_lbl_recirc), label, tint))
        }
    }
    TelemetryCardShell(title = stringResource(R.string.telemetry_card_climate)) {
        MetricChipGrid(cells)
    }
}

@Composable
private fun TelemetryPowertrainCard(s: CarLiveStatus) {
    if (s.soc == null && s.rangeKm == null && s.odoKm == null && s.gear == null && s.speedKmh == null && s.driveMode == null) return
    val cells = buildList {
        s.soc?.let { add(MetricCell(stringResource(R.string.telemetry_lbl_soc), "$it%", if (it <= 20) Brand.crit else Brand.good)) }
        s.rangeKm?.let { add(MetricCell(stringResource(R.string.telemetry_lbl_range), "$it km", Brand.accent)) }
        s.odoKm?.let { add(MetricCell(stringResource(R.string.telemetry_lbl_odo), "$it km", Brand.muted)) }
        s.gear?.let { add(MetricCell(stringResource(R.string.telemetry_lbl_gear), it, Brand.text)) }
        s.speedKmh?.let { add(MetricCell(stringResource(R.string.telemetry_lbl_speed), "$it km/h", Brand.text)) }
        s.driveMode?.let { dm ->
            val name = when (dm) {
                0x22010101 -> stringResource(R.string.telemetry_mode_comfort)
                0x22010102 -> stringResource(R.string.telemetry_mode_standard)
                0x22010103 -> stringResource(R.string.telemetry_mode_sport)
                else -> "#$dm"
            }
            add(MetricCell(stringResource(R.string.telemetry_lbl_drive_mode), name, Brand.accent))
        }
    }
    TelemetryCardShell(title = stringResource(R.string.telemetry_card_powertrain)) {
        MetricChipGrid(cells)
    }
}

@Composable
private fun TelemetryCabinLightsCard(s: CarLiveStatus) {
    if (s.seatsMask == null && s.drvBelt == null && s.lightsMask == null) return
    val occ = stringResource(R.string.telemetry_occupied)
    val empty = stringResource(R.string.telemetry_empty)
    val onStr = stringResource(R.string.telemetry_on)
    val offStr = stringResource(R.string.telemetry_off)
    val cells = buildList {
        if (s.seatsMask != null) {
            add(MetricCell(stringResource(R.string.telemetry_seat_drv), if (s.seatDriverOccupied) occ else empty, if (s.seatDriverOccupied) Brand.accent else Brand.muted))
            add(MetricCell(stringResource(R.string.telemetry_seat_pas), if (s.seatPassengerOccupied) occ else empty, if (s.seatPassengerOccupied) Brand.accent else Brand.muted))
            add(MetricCell(stringResource(R.string.telemetry_seat_rl), if (s.seatRearLeftOccupied) occ else empty, if (s.seatRearLeftOccupied) Brand.accent else Brand.muted))
            add(MetricCell(stringResource(R.string.telemetry_seat_rc), if (s.seatRearCenterOccupied) occ else empty, if (s.seatRearCenterOccupied) Brand.accent else Brand.muted))
            add(MetricCell(stringResource(R.string.telemetry_seat_rr), if (s.seatRearRightOccupied) occ else empty, if (s.seatRearRightOccupied) Brand.accent else Brand.muted))
        }
        s.drvBelt?.let {
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_drv_belt),
                    stringResource(if (it) R.string.telemetry_fastened else R.string.telemetry_unfastened),
                    if (it) Brand.good else Brand.muted,
                ),
            )
        }
        if (s.lightsMask != null) {
            add(MetricCell(stringResource(R.string.telemetry_light_low), if (s.lowBeamOn) onStr else offStr, if (s.lowBeamOn) Brand.accent else Brand.muted))
            add(MetricCell(stringResource(R.string.telemetry_light_high), if (s.highBeamOn) onStr else offStr, if (s.highBeamOn) Brand.accent else Brand.muted))
            add(MetricCell(stringResource(R.string.telemetry_light_drl), if (s.drlOn) onStr else offStr, if (s.drlOn) Brand.accent else Brand.muted))
            add(MetricCell(stringResource(R.string.telemetry_light_fog), if (s.rearFogOn) onStr else offStr, if (s.rearFogOn) Brand.energy else Brand.muted))
        }
    }
    TelemetryCardShell(title = stringResource(R.string.telemetry_card_cabin_lights)) {
        MetricChipGrid(cells)
    }
}

@Composable
private fun TelemetryHeadUnitCard(s: CarLiveStatus) {
    val hasUsb = s.usbFreeGb != null && s.usbTotalGb != null
    val hasGps = s.lat != null && s.lon != null
    if (s.screenOn == null && s.recording == null && !hasUsb && !hasGps && s.cfgVersion <= 0L && s.appVer == null && s.btBridge == null) return
    val cells = buildList {
        s.screenOn?.let {
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_screen),
                    stringResource(if (it) R.string.telemetry_awake else R.string.telemetry_dark),
                    if (it) Brand.good else Brand.muted,
                ),
            )
        }
        s.recording?.let {
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_recording),
                    stringResource(if (it) R.string.telemetry_recording else R.string.telemetry_idle),
                    if (it) Brand.good else Brand.muted,
                ),
            )
        }
        s.btBridge?.let { raw ->
            val (label, tint) = when {
                raw == "listening" -> stringResource(R.string.telemetry_bt_listening) to Brand.good
                raw == "bt_off" -> stringResource(R.string.telemetry_bt_car_off) to Brand.muted
                raw == "no_permission" -> stringResource(R.string.telemetry_bt_no_perm) to Brand.energy
                raw.startsWith("unsupported") -> stringResource(R.string.telemetry_bt_unsupported) to Brand.energy
                raw == "stopped" -> stringResource(R.string.telemetry_bt_stopped) to Brand.muted
                else -> raw to Brand.muted
            }
            add(MetricCell(stringResource(R.string.telemetry_lbl_bt_bridge), label, tint))
        }
        if (hasUsb) {
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_usb),
                    String.format(Locale.US, "%.1f / %.1f GB", s.usbFreeGb, s.usbTotalGb),
                    Brand.accent,
                ),
            )
        }
        if (hasGps) {
            add(
                MetricCell(
                    stringResource(R.string.telemetry_lbl_gps),
                    String.format(Locale.US, "%.4f, %.4f", s.lat, s.lon),
                    Brand.muted,
                ),
            )
        }
        if (s.cfgVersion > 0L) {
            add(MetricCell(stringResource(R.string.telemetry_lbl_cfg_ver), "v${s.cfgVersion}", Brand.muted))
        }
        s.appVer?.let {
            add(MetricCell(stringResource(R.string.telemetry_lbl_app_ver), it, Brand.muted))
        }
    }
    TelemetryCardShell(title = stringResource(R.string.telemetry_card_headunit)) {
        MetricChipGrid(cells)
    }
}

private data class MetricCell(
    val label: String,
    val value: String,
    val color: Color,
)

/** Uniform equal-width 2-column metric grid so every telemetry chip aligns cleanly to the edge. */
@Composable
private fun MetricChipGrid(cells: List<MetricCell>) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        cells.chunked(2).forEach { pair ->
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MetricChip(
                    label = pair[0].label,
                    value = pair[0].value,
                    color = pair[0].color,
                    modifier = Modifier.weight(1f),
                )
                if (pair.size == 2) {
                    MetricChip(
                        label = pair[1].label,
                        value = pair[1].value,
                        color = pair[1].color,
                        modifier = Modifier.weight(1f),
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
    label: String,
    value: String,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(color.copy(alpha = 0.11f))
            .border(0.5.dp, color.copy(alpha = 0.22f), shape)
            .padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        Text(
            text = label,
            fontSize = 10.5.sp,
            color = Brand.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PctBarRow(label: String, valueText: String, pct: Int, color: Color) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, fontSize = 12.5.sp, color = Brand.text, fontWeight = FontWeight.Medium)
            Text(valueText, fontSize = 12.5.sp, color = color, fontWeight = FontWeight.SemiBold)
        }
        LinearProgressIndicator(
            progress = { (pct / 100f).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
            color = color,
        )
    }
}

private fun fmtDeg(v: Double): String = String.format(Locale.US, "%.1f°C", v)
