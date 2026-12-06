package com.openzeekr.app.carbridge

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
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
import androidx.compose.ui.text.font.FontWeight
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
 * `zeekr-shortcut-car` over `ntfy` (`cmd: "status"` — 2 total HTTP calls: 1 POST + 1 streaming GET).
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
    val live by bridgeStore.liveStatus.collectAsState()
    val ntfyCfg by remember(ctx) { SentryNtfyStore.get(ctx).state }.collectAsState()

    var refreshing by remember { mutableStateOf(false) }

    fun refreshTelemetry() {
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

    val body: @Composable () -> Unit = {
        TelemetryHeaderCard(
            ntfyConfigured = ntfyCfg.isConfigured,
            live = live,
            refreshing = refreshing,
            onRefresh = ::refreshTelemetry,
        )
        val snap = live
        if (ntfyCfg.isConfigured && snap != null) {
            val cards = buildList<@Composable () -> Unit> {
                add { TelemetrySecurityCard(snap) }
                add { TelemetryDoorsCard(snap) }
                if (snap.winFL != null || snap.winFR != null || snap.winRL != null || snap.winRR != null || snap.shadePct != null) {
                    add { TelemetryWindowsShadeCard(snap) }
                }
                if (snap.cabinC != null || snap.outC != null || snap.battC != null || snap.hvacOn != null || snap.hvacDrvC != null || snap.hvacPasC != null) {
                    add { TelemetryClimateCard(snap) }
                }
                if (snap.soc != null || snap.rangeKm != null || snap.odoKm != null || snap.gear != null || snap.speedKmh != null || snap.driveMode != null || snap.ign != null) {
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
    live: CarLiveStatus?,
    refreshing: Boolean,
    onRefresh: () -> Unit,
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
    val fresh = live != null && live.isFresh(nowMs)
    val badgeText = when {
        refreshing -> stringResource(R.string.live_dash_pill_pinging)
        fresh && live?.transport == "bt" -> stringResource(R.string.telemetry_pill_live_bt)
        fresh -> stringResource(R.string.telemetry_pill_live)
        live != null -> stringResource(R.string.telemetry_pill_cached)
        else -> stringResource(R.string.telemetry_pill_idle)
    }
    val badgeColor = when {
        refreshing -> Brand.accent
        fresh -> Brand.good
        live != null -> Brand.muted
        else -> Brand.faint
    }

    TelemetryCardShell(
        title = stringResource(R.string.telemetry_source_title),
        subtitle = stringResource(R.string.telemetry_source_sub),
        badge = {
            if (Brand.isStudio) StudioPill(badgeText, badgeColor)
            else Text(badgeText, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = badgeColor)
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
                val clock = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(live.receivedAtMs))
                val ageMin = ((nowMs - live.receivedAtMs) / 60_000L).coerceAtLeast(0L)
                val ageStr = when {
                    ageMin == 0L -> stringResource(R.string.live_dash_age_just_now)
                    ageMin < 60L -> stringResource(R.string.telemetry_age_min, ageMin.toInt())
                    else -> stringResource(R.string.telemetry_age_hr, (ageMin / 60L).toInt())
                }
                stringResource(R.string.telemetry_last_updated_fmt, clock, ageStr)
            } else {
                stringResource(R.string.telemetry_empty_hint)
            }
            Text(tsLine, fontSize = 12.5.sp, color = if (fresh) Brand.good else Brand.muted)

            if (Brand.isStudio) {
                StudioButton(
                    text = stringResource(R.string.telemetry_refresh_btn),
                    modifier = Modifier.fillMaxWidth(),
                    style = StudioButtonStyle.Tonal,
                    busy = refreshing,
                    onClick = onRefresh,
                )
            } else {
                GhostButton(
                    text = if (refreshing) stringResource(R.string.live_dash_pill_pinging)
                    else stringResource(R.string.telemetry_refresh_btn),
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !refreshing,
                    onClick = onRefresh,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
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
    val portLabel = when (s.chargePortOpen) {
        true -> stringResource(R.string.telemetry_open)
        false -> stringResource(R.string.telemetry_closed)
        null -> dash
    }
    val portColor = if (s.chargePortOpen == true) Brand.energy else Brand.good

    TelemetryCardShell(title = stringResource(R.string.telemetry_card_security)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MetricChip(stringResource(R.string.telemetry_lbl_lock), lockLabel, lockColor)
            MetricChip(stringResource(R.string.telemetry_lbl_sentry), sentryLabel, sentryColor)
            MetricChip(stringResource(R.string.telemetry_lbl_valet), valetLabel, valetColor)
            MetricChip(stringResource(R.string.telemetry_lbl_charge_port), portLabel, if (s.chargePortOpen == null) Brand.muted else portColor)
            s.mirrorsFolded?.let { folded ->
                MetricChip(
                    label = stringResource(R.string.telemetry_lbl_mirrors),
                    value = stringResource(if (folded) R.string.telemetry_mirrors_folded else R.string.telemetry_mirrors_open),
                    color = if (folded) Brand.good else Brand.accent,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TelemetryDoorsCard(s: CarLiveStatus) {
    val closed = stringResource(R.string.telemetry_closed)
    val open = stringResource(R.string.telemetry_open)
    TelemetryCardShell(title = stringResource(R.string.telemetry_card_doors)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DoorChip(stringResource(R.string.live_dash_part_driver), s.doorDriverOpen, open, closed)
            DoorChip(stringResource(R.string.live_dash_part_passenger), s.doorPassengerOpen, open, closed)
            DoorChip(stringResource(R.string.live_dash_part_rl), s.doorRearLeftOpen, open, closed)
            DoorChip(stringResource(R.string.live_dash_part_rr), s.doorRearRightOpen, open, closed)
            DoorChip(stringResource(R.string.live_dash_part_frunk), s.frunkOpen, open, closed)
            DoorChip(stringResource(R.string.live_dash_part_trunk), s.trunkOpen, open, closed)
        }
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TelemetryClimateCard(s: CarLiveStatus) {
    if (s.cabinC == null && s.outC == null && s.battC == null && s.hvacOn == null && s.hvacDrvC == null && s.hvacPasC == null) return
    TelemetryCardShell(title = stringResource(R.string.telemetry_card_climate)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            s.cabinC?.let { MetricChip(stringResource(R.string.telemetry_lbl_cabin), fmtDeg(it), Brand.accent) }
            s.outC?.let { MetricChip(stringResource(R.string.telemetry_lbl_outside), fmtDeg(it), Brand.muted) }
            s.battC?.let { MetricChip(stringResource(R.string.telemetry_lbl_batt_temp), fmtDeg(it), Brand.energy) }
            s.hvacOn?.let {
                MetricChip(
                    stringResource(R.string.telemetry_lbl_hvac),
                    stringResource(if (it) R.string.telemetry_on else R.string.telemetry_off),
                    if (it) Brand.accent else Brand.muted,
                )
            }
            s.hvacDrvC?.let { MetricChip(stringResource(R.string.telemetry_lbl_set_drv), fmtDeg(it), Brand.accent) }
            s.hvacPasC?.let { MetricChip(stringResource(R.string.telemetry_lbl_set_pas), fmtDeg(it), Brand.accent) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TelemetryPowertrainCard(s: CarLiveStatus) {
    if (s.soc == null && s.rangeKm == null && s.odoKm == null && s.gear == null && s.speedKmh == null && s.driveMode == null && s.ign == null) return
    TelemetryCardShell(title = stringResource(R.string.telemetry_card_powertrain)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            s.soc?.let { MetricChip(stringResource(R.string.telemetry_lbl_soc), "$it%", if (it <= 20) Brand.crit else Brand.good) }
            s.rangeKm?.let { MetricChip(stringResource(R.string.telemetry_lbl_range), "$it km", Brand.accent) }
            s.odoKm?.let { MetricChip(stringResource(R.string.telemetry_lbl_odo), "$it km", Brand.muted) }
            s.gear?.let { MetricChip(stringResource(R.string.telemetry_lbl_gear), it, Brand.text) }
            s.speedKmh?.let { MetricChip(stringResource(R.string.telemetry_lbl_speed), "$it km/h", Brand.text) }
            s.driveMode?.let { dm ->
                val name = when (dm) {
                    0x22010101 -> stringResource(R.string.telemetry_mode_comfort)
                    0x22010102 -> stringResource(R.string.telemetry_mode_standard)
                    0x22010103 -> stringResource(R.string.telemetry_mode_sport)
                    else -> "#$dm"
                }
                MetricChip(stringResource(R.string.telemetry_lbl_drive_mode), name, Brand.accent)
            }
            s.ign?.let { MetricChip(stringResource(R.string.telemetry_lbl_ignition), it, Brand.muted) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TelemetryCabinLightsCard(s: CarLiveStatus) {
    if (s.seatsMask == null && s.drvBelt == null && s.lightsMask == null) return
    val occ = stringResource(R.string.telemetry_occupied)
    val empty = stringResource(R.string.telemetry_empty)
    val onStr = stringResource(R.string.telemetry_on)
    val offStr = stringResource(R.string.telemetry_off)
    TelemetryCardShell(title = stringResource(R.string.telemetry_card_cabin_lights)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (s.seatsMask != null) {
                MetricChip(stringResource(R.string.telemetry_seat_drv), if (s.seatDriverOccupied) occ else empty, if (s.seatDriverOccupied) Brand.accent else Brand.muted)
                MetricChip(stringResource(R.string.telemetry_seat_pas), if (s.seatPassengerOccupied) occ else empty, if (s.seatPassengerOccupied) Brand.accent else Brand.muted)
                MetricChip(stringResource(R.string.telemetry_seat_rl), if (s.seatRearLeftOccupied) occ else empty, if (s.seatRearLeftOccupied) Brand.accent else Brand.muted)
                MetricChip(stringResource(R.string.telemetry_seat_rc), if (s.seatRearCenterOccupied) occ else empty, if (s.seatRearCenterOccupied) Brand.accent else Brand.muted)
                MetricChip(stringResource(R.string.telemetry_seat_rr), if (s.seatRearRightOccupied) occ else empty, if (s.seatRearRightOccupied) Brand.accent else Brand.muted)
            }
            s.drvBelt?.let {
                MetricChip(
                    stringResource(R.string.telemetry_lbl_drv_belt),
                    stringResource(if (it) R.string.telemetry_fastened else R.string.telemetry_unfastened),
                    if (it) Brand.good else Brand.muted,
                )
            }
            if (s.lightsMask != null) {
                MetricChip(stringResource(R.string.telemetry_light_low), if (s.lowBeamOn) onStr else offStr, if (s.lowBeamOn) Brand.accent else Brand.muted)
                MetricChip(stringResource(R.string.telemetry_light_high), if (s.highBeamOn) onStr else offStr, if (s.highBeamOn) Brand.accent else Brand.muted)
                MetricChip(stringResource(R.string.telemetry_light_drl), if (s.drlOn) onStr else offStr, if (s.drlOn) Brand.accent else Brand.muted)
                MetricChip(stringResource(R.string.telemetry_light_fog), if (s.rearFogOn) onStr else offStr, if (s.rearFogOn) Brand.energy else Brand.muted)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TelemetryHeadUnitCard(s: CarLiveStatus) {
    val hasUsb = s.usbFreeGb != null && s.usbTotalGb != null
    val hasGps = s.lat != null && s.lon != null
    if (s.screenOn == null && s.recording == null && !hasUsb && !hasGps && s.cfgVersion <= 0L && s.appVer == null && s.btBridge == null) return
    TelemetryCardShell(title = stringResource(R.string.telemetry_card_headunit)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            s.screenOn?.let {
                MetricChip(
                    stringResource(R.string.telemetry_lbl_screen),
                    stringResource(if (it) R.string.telemetry_awake else R.string.telemetry_dark),
                    if (it) Brand.good else Brand.muted,
                )
            }
            s.recording?.let {
                MetricChip(
                    stringResource(R.string.telemetry_lbl_recording),
                    stringResource(if (it) R.string.telemetry_recording else R.string.telemetry_idle),
                    if (it) Brand.good else Brand.muted,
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
                MetricChip(stringResource(R.string.telemetry_lbl_bt_bridge), label, tint)
            }
            if (hasUsb) {
                MetricChip(
                    stringResource(R.string.telemetry_lbl_usb),
                    String.format(Locale.US, "%.1f / %.1f GB", s.usbFreeGb, s.usbTotalGb),
                    Brand.accent,
                )
            }
            if (hasGps) {
                MetricChip(
                    stringResource(R.string.telemetry_lbl_gps),
                    String.format(Locale.US, "%.4f, %.4f", s.lat, s.lon),
                    Brand.muted,
                )
            }
            if (s.cfgVersion > 0L) {
                MetricChip(stringResource(R.string.telemetry_lbl_cfg_ver), "v${s.cfgVersion}", Brand.muted)
            }
            s.appVer?.let {
                MetricChip(stringResource(R.string.telemetry_lbl_app_ver), it, Brand.muted)
            }
        }
    }
}

@Composable
private fun DoorChip(name: String, isOpen: Boolean, openText: String, closedText: String) {
    MetricChip(
        label = name,
        value = if (isOpen) openText else closedText,
        color = if (isOpen) Brand.energy else Brand.good,
    )
}

@Composable
private fun MetricChip(label: String, value: String, color: Color) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(color.copy(alpha = 0.11f))
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(label, fontSize = 10.5.sp, color = Brand.muted)
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = color)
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
