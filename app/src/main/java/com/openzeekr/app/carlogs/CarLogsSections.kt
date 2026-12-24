package com.openzeekr.app.carlogs

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.R
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.ui.CockpitCard
import com.openzeekr.app.ui.GhostButton
import com.openzeekr.app.ui.SectionHeader
import com.openzeekr.app.ui.StudioButton
import com.openzeekr.app.ui.StudioButtonStyle
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.StudioCardTitle
import com.openzeekr.app.ui.StudioDivider
import com.openzeekr.app.ui.StudioPill
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Charging & Cost Tracker section (Studio & Classic):
 *  - Syncs offline sessions from `zeekr-shortcut-car` via BT RFCOMM first, `ntfy` fallback when away.
 *  - Auto-calculates costs using Home vs Public tariffs (ready for home charger installation) and
 *    supports tap-to-edit per-session public charger receipts + CSV export.
 */
@Composable
fun ChargingTrackerSection(
    snackbar: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(ctx) { CarLogsStore.get(ctx) }
    val state by store.state.collectAsState()
    val ntfyCfg by remember(ctx) { SentryNtfyStore.get(ctx).state }.collectAsState()

    var syncing by remember { mutableStateOf(false) }
    var showTariffDialog by remember { mutableStateOf(false) }
    var editingCharge by remember { mutableStateOf<ChargeLogEntry?>(null) }
    var showAllCharges by remember { mutableStateOf(false) }

    val availableMonths = remember(state) { state.availableMonths() }
    var selectedMonth by remember { mutableStateOf(YearMonthKey.fromEpochMillis(System.currentTimeMillis())) }
    val activeMonth = if (selectedMonth in availableMonths) selectedMonth else availableMonths.first()
    val monthIdx = availableMonths.indexOf(activeMonth)
    val summary = remember(state, activeMonth) { state.monthlySummary(activeMonth) }
    val monthCharges = remember(state, activeMonth) { state.chargesForMonth(activeMonth) }
    val fmtDate = remember { SimpleDateFormat("MMM d · HH:mm", Locale.getDefault()) }

    fun triggerSync() {
        if (!ntfyCfg.isConfigured || syncing) return
        syncing = true
        scope.launch {
            val out = CarLogsSyncWorker.syncNow(ctx, allowNtfyFallback = true)
            syncing = false
            if (out.ok) {
                snackbar(
                    ctx.getString(
                        R.string.car_logs_sync_ok_fmt,
                        out.addedTrips,
                        out.addedCharges,
                        out.transport,
                    ),
                )
            } else {
                snackbar(ctx.getString(R.string.car_logs_sync_offline))
            }
        }
    }

    fun shareCsv() {
        val csv = store.exportCsv()
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_SUBJECT, "OpenZeekr Trips & Charging Logs")
            putExtra(Intent.EXTRA_TEXT, csv)
        }
        runCatching {
            ctx.startActivity(Intent.createChooser(intent, ctx.getString(R.string.car_logs_export_csv)))
        }
    }

    val badgeText = when {
        syncing -> stringResource(R.string.car_bridge_sync_pill_syncing)
        state.lastSyncedAtMs > 0L -> {
            val clock = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(state.lastSyncedAtMs))
            val via = com.openzeekr.app.ui.UiTokenFormat.formatCarLogsTransport(ctx, state.lastTransport)
            "$via · $clock"
        }
        else -> stringResource(R.string.car_logs_pill_offline_ready)
    }
    val badgeColor = when {
        syncing -> Brand.accent
        state.lastSyncedAtMs > 0L -> Brand.good
        else -> Brand.muted
    }

    val content: @Composable () -> Unit = {
        // Month switcher (< Dec 2026 >)
        if (availableMonths.size > 1) {
            MonthSwitcherBar(
                label = activeMonth.formatLabel(),
                canGoOlder = monthIdx < availableMonths.lastIndex,
                canGoNewer = monthIdx > 0,
                onOlder = { selectedMonth = availableMonths[(monthIdx + 1).coerceAtMost(availableMonths.lastIndex)] },
                onNewer = { selectedMonth = availableMonths[(monthIdx - 1).coerceAtLeast(0)] },
            )
        }

        // Monthly KPI strip
        Row(
            Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LogKpiBox(
                label = stringResource(R.string.car_logs_month_kwh),
                value = String.format(Locale.US, "%.1f kWh", summary.totalChargedKwh),
                tint = Brand.accent,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            LogKpiBox(
                label = stringResource(R.string.car_logs_month_cost),
                value = state.tariffs.formatMoney(summary.totalChargeCost),
                tint = Brand.good,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            LogKpiBox(
                label = stringResource(R.string.car_logs_cost_per_100km),
                value = summary.costPer100Km?.let { state.tariffs.formatMoney(it) } ?: "—",
                tint = Brand.energy,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }

        // Cost per km + Home vs Public breakdown pill row
        val splitShape = RoundedCornerShape(10.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(splitShape)
                .background(Brand.surface2)
                .border(0.6.dp, Brand.cardBorder, splitShape)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(
                        R.string.car_logs_home_breakdown_fmt,
                        summary.homeSessions,
                        String.format(Locale.US, "%.1f", summary.homeKwh),
                        state.tariffs.formatMoney(summary.homeCost),
                    ),
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    color = Brand.good,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                summary.costPerKm?.let { cpk ->
                    Text(
                        text = stringResource(R.string.car_logs_cost_per_km_fmt, state.tariffs.formatMoney(cpk)),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Brand.accent,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            Text(
                text = stringResource(
                    R.string.car_logs_public_breakdown_fmt,
                    summary.publicSessions,
                    String.format(Locale.US, "%.1f", summary.publicKwh),
                    state.tariffs.formatMoney(summary.publicCost),
                ),
                fontSize = 11.sp,
                lineHeight = 14.sp,
                color = Brand.energy,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // Action row: Sync Logs (BT -> ntfy), Tariffs, Export CSV
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (Brand.isStudio) {
                StudioButton(
                    text = stringResource(R.string.car_logs_sync_btn),
                    modifier = Modifier.weight(1f),
                    style = StudioButtonStyle.Primary,
                    enabled = ntfyCfg.isConfigured,
                    busy = syncing,
                    onClick = ::triggerSync,
                )
                StudioButton(
                    text = stringResource(R.string.car_logs_tariffs_btn),
                    style = StudioButtonStyle.Tonal,
                    onClick = { showTariffDialog = true },
                )
                if (state.charges.isNotEmpty() || state.trips.isNotEmpty()) {
                    StudioButton(
                        text = stringResource(R.string.car_logs_csv_short),
                        style = StudioButtonStyle.Tonal,
                        onClick = ::shareCsv,
                    )
                }
            } else {
                GhostButton(
                    text = if (syncing) stringResource(R.string.car_bridge_sync_pill_syncing) else stringResource(R.string.car_logs_sync_btn),
                    modifier = Modifier.weight(1f),
                    tint = Brand.accent,
                    enabled = ntfyCfg.isConfigured && !syncing,
                    onClick = ::triggerSync,
                )
                GhostButton(
                    text = stringResource(R.string.car_logs_tariffs_btn),
                    onClick = { showTariffDialog = true },
                )
                if (state.charges.isNotEmpty() || state.trips.isNotEmpty()) {
                    GhostButton(
                        text = stringResource(R.string.car_logs_csv_short),
                        onClick = ::shareCsv,
                    )
                }
            }
        }

        // Tariff summary hint
        Text(
            text = stringResource(
                R.string.car_logs_tariff_summary_fmt,
                state.tariffs.formatMoney(state.tariffs.homeRatePerKwh),
                state.tariffs.formatMoney(state.tariffs.publicRatePerKwh),
                state.tariffs.batteryCapacityKwh.toInt(),
            ),
            fontSize = 11.sp,
            color = Brand.muted,
        )

        if (monthCharges.isEmpty()) {
            Text(
                text = stringResource(R.string.car_logs_charges_empty),
                fontSize = 12.sp,
                color = Brand.muted,
            )
        } else {
            if (Brand.isStudio) StudioDivider()
            com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_TRACK_CHARGES_LOG,
                title = stringResource(R.string.car_logs_charges_drawer_title),
                summary = stringResource(R.string.car_logs_charges_drawer_summary_fmt, monthCharges.size),
                defaultExpanded = false,
                summaryColor = Brand.muted,
            ) {
                Text(
                    text = stringResource(R.string.car_logs_tap_receipt_hint),
                    fontSize = 11.sp,
                    color = Brand.faint,
                )
                val visibleCharges = if (showAllCharges) monthCharges else monthCharges.take(10)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    visibleCharges.forEach { c ->
                        val isHome = c.isHomeCharge(state.tariffs.homeZoneName)
                        val kwh = c.effectiveKwh(state.tariffs.batteryCapacityKwh)
                        val cost = c.effectiveCost(state.tariffs)
                        val kw = c.avgPowerKw(state.tariffs.batteryCapacityKwh)
                        val shape = RoundedCornerShape(12.dp)
                        val badgeClr = if (isHome) Brand.good else Brand.energy
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(Brand.surface2)
                                .border(0.7.dp, Brand.cardBorder, shape)
                                .clickable { editingCharge = c }
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = fmtDate.format(Date(c.startSec * 1000L)),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Brand.text,
                                    modifier = Modifier.weight(1f),
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = state.tariffs.formatMoney(cost) + if (c.isReceiptEdited) " ✓" else "",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Brand.good,
                                    )
                                    Text(
                                        text = "×",
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Brand.muted,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .clickable {
                                                store.deleteCharge(c.id)
                                                snackbar(ctx.getString(R.string.car_logs_entry_deleted))
                                            }
                                            .padding(horizontal = 5.dp, vertical = 1.dp),
                                    )
                                }
                            }
                            @OptIn(ExperimentalLayoutApi::class)
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = "${c.startSoc}% → ${c.endSoc}% (+${c.socGainPct}%) · ${String.format(Locale.US, "%.1f kWh", kwh)}",
                                    fontSize = 11.5.sp,
                                    color = Brand.accent,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                                Text(
                                    text = c.chargerName.ifBlank {
                                        if (isHome) stringResource(R.string.car_logs_zone_home)
                                        else c.zoneName.ifBlank { stringResource(R.string.car_logs_zone_public) }
                                    },
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = badgeClr,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            val meta = buildList {
                                if (c.durationMin > 0) add("${c.durationMin} min")
                                kw?.let { add(String.format(Locale.US, "~%.1f kW", it)) }
                                c.peakBattC?.let { add(String.format(Locale.US, "Batt %.0f°C", it)) }
                                if (c.note.isNotBlank()) add(c.note)
                            }.joinToString(" · ")
                            if (meta.isNotBlank()) {
                                Text(meta, fontSize = 11.sp, lineHeight = 14.sp, color = Brand.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    if (monthCharges.size > 10) {
                        Text(
                            text = if (showAllCharges) {
                                stringResource(R.string.car_logs_show_fewer)
                            } else {
                                stringResource(R.string.car_logs_show_all_fmt, monthCharges.size)
                            },
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Brand.accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { showAllCharges = !showAllCharges }
                                .padding(vertical = 4.dp, horizontal = 2.dp),
                        )
                    }
                }
            }
        }
    }

    if (Brand.isStudio) {
        StudioCard(modifier) {
            StudioCardTitle(
                stringResource(R.string.trackers_charging_title),
                stringResource(R.string.car_logs_charging_sub),
            ) {
                StudioPill(badgeText, badgeColor)
            }
            content()
        }
    } else {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionHeader(stringResource(R.string.trackers_charging_title))
                Text(badgeText, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = badgeColor)
            }
            CockpitCard {
                content()
            }
        }
    }

    if (showTariffDialog) {
        TariffSettingsDialog(
            initial = state.tariffs,
            onDismiss = { showTariffDialog = false },
            onSave = { updated ->
                store.updateTariffs { updated }
                showTariffDialog = false
                snackbar(ctx.getString(R.string.car_logs_tariffs_saved))
            },
        )
    }

    editingCharge?.let { target ->
        EditChargeReceiptDialog(
            entry = target,
            tariffs = state.tariffs,
            onDismiss = { editingCharge = null },
            onSave = { paid, exactKwh, charger, note ->
                store.updateChargeReceipt(target.id, paid, exactKwh, charger, note)
                editingCharge = null
                snackbar(ctx.getString(R.string.car_logs_receipt_saved))
            },
        )
    }
}

/**
 * Trip & Efficiency Log section (Studio & Classic):
 * Displays monthly distance, average Wh/km efficiency, regen ratio, cost insights,
 * month switcher, persistent collapsible trip list, and 1-tap delete.
 */
@Composable
fun TripLogSection(
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val store = remember(ctx) { CarLogsStore.get(ctx) }
    val state by store.state.collectAsState()
    var showAllTrips by remember { mutableStateOf(false) }

    val availableMonths = remember(state) { state.availableMonths() }
    var selectedMonth by remember { mutableStateOf(YearMonthKey.fromEpochMillis(System.currentTimeMillis())) }
    val activeMonth = if (selectedMonth in availableMonths) selectedMonth else availableMonths.first()
    val monthIdx = availableMonths.indexOf(activeMonth)
    val summary = remember(state, activeMonth) { state.monthlySummary(activeMonth) }
    val monthTrips = remember(state, activeMonth) { state.tripsForMonth(activeMonth) }
    val fmtDate = remember { SimpleDateFormat("MMM d · HH:mm", Locale.getDefault()) }

    val content: @Composable () -> Unit = {
        if (availableMonths.size > 1) {
            MonthSwitcherBar(
                label = activeMonth.formatLabel(),
                canGoOlder = monthIdx < availableMonths.lastIndex,
                canGoNewer = monthIdx > 0,
                onOlder = { selectedMonth = availableMonths[(monthIdx + 1).coerceAtMost(availableMonths.lastIndex)] },
                onNewer = { selectedMonth = availableMonths[(monthIdx - 1).coerceAtLeast(0)] },
            )
        }

        Row(
            Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LogKpiBox(
                label = stringResource(R.string.car_logs_month_dist),
                value = String.format(Locale.US, "%.1f km", summary.totalTripKm),
                tint = Brand.accent,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            LogKpiBox(
                label = stringResource(R.string.car_logs_month_eff_short),
                value = summary.avgWhPerKm?.let { "$it Wh/km" } ?: "—",
                tint = Brand.good,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            LogKpiBox(
                label = stringResource(R.string.car_logs_month_regen),
                value = summary.avgRegenPct?.let { "$it%" } ?: "—",
                tint = Brand.energy,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }

        if (monthTrips.isEmpty()) {
            Text(
                text = stringResource(R.string.car_logs_trips_empty),
                fontSize = 12.sp,
                color = Brand.muted,
            )
        } else {
            if (Brand.isStudio) StudioDivider()
            val latestTrip = monthTrips.first()
            val latestTripLabel = when {
                latestTrip.startZone.isNotBlank() && latestTrip.endZone.isNotBlank() ->
                    "${latestTrip.startZone} → ${latestTrip.endZone}"
                latestTrip.startZone.isNotBlank() -> stringResource(R.string.car_logs_trip_from_fmt, latestTrip.startZone)
                latestTrip.endZone.isNotBlank() -> stringResource(R.string.car_logs_trip_to_fmt, latestTrip.endZone)
                else -> String.format(Locale.US, "%.1f km", latestTrip.distKm)
            }
            com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_TRACK_TRIPS_LOG,
                title = stringResource(R.string.car_logs_trips_drawer_title),
                summary = stringResource(R.string.car_logs_trips_drawer_summary_fmt, monthTrips.size, latestTripLabel),
                defaultExpanded = false,
                summaryColor = Brand.muted,
            ) {
                val visibleTrips = if (showAllTrips) monthTrips else monthTrips.take(12)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    visibleTrips.forEach { t ->
                        val wh = t.whPerKm(state.tariffs.batteryCapacityKwh)
                        val estTripCost = t.estimatedKwh(state.tariffs.batteryCapacityKwh)
                            .takeIf { it > 0.05 && summary.blendedRatePerKwh > 0.0 }
                            ?.let { it * summary.blendedRatePerKwh }
                        val route = when {
                            t.startZone.isNotBlank() && t.endZone.isNotBlank() -> "${t.startZone} → ${t.endZone}"
                            t.startZone.isNotBlank() -> stringResource(R.string.car_logs_trip_from_fmt, t.startZone)
                            t.endZone.isNotBlank() -> stringResource(R.string.car_logs_trip_to_fmt, t.endZone)
                            else -> fmtDate.format(Date(t.startSec * 1000L))
                        }
                        val shape = RoundedCornerShape(12.dp)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(Brand.surface2)
                                .border(0.7.dp, Brand.cardBorder, shape)
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = route,
                                    fontSize = 12.5.sp,
                                    lineHeight = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Brand.text,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = String.format(Locale.US, "%.1f km", t.distKm),
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Brand.accent,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                    Text(
                                        text = "×",
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Brand.muted,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .clickable { store.deleteTrip(t.id) }
                                            .padding(horizontal = 5.dp, vertical = 1.dp),
                                    )
                                }
                            }
                            val guestTag = if (t.isGuestDrive) stringResource(R.string.car_logs_guest_pill) else null
                            val line1 = buildList {
                                guestTag?.let { add(it) }
                                add(fmtDate.format(Date(t.startSec * 1000L)))
                                if (t.durationMin > 0) add("${t.durationMin} min")
                                if (t.startSoc in 0..100 && t.endSoc in 0..100) add("${t.startSoc}% → ${t.endSoc}%")
                                formatTripDriveModeBadge(t.driveMode, t.sportPct, t.standardPct)?.let { add(it) }
                            }.joinToString(" · ")
                            Text(line1, fontSize = 11.5.sp, lineHeight = 15.sp, color = Brand.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)

                            val line2 = buildList {
                                wh?.let { add("$it Wh/km") }
                                estTripCost?.let { add("~" + state.tariffs.formatMoney(it)) }
                                if (t.regenPct > 0) add("Regen ${t.regenPct}%")
                                if (t.elevGainM != null && (t.elevGainM > 10 || (t.elevLossM ?: 0) > 10)) {
                                    add("↑${t.elevGainM}m ↓${t.elevLossM ?: 0}m")
                                }
                                if (t.maxSpeedKmh > 0) add("Max ${t.maxSpeedKmh} km/h")
                                formatTripHvacBadge(t.hvacOnPct)?.let { add(it) }
                                t.avgOutC?.let { add(String.format(Locale.US, "%.0f°C", it)) }
                            }.joinToString(" · ")
                            if (line2.isNotBlank()) {
                                Text(line2, fontSize = 11.sp, lineHeight = 14.5.sp, color = Brand.good, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    if (monthTrips.size > 12) {
                        Text(
                            text = if (showAllTrips) {
                                stringResource(R.string.car_logs_show_fewer)
                            } else {
                                stringResource(R.string.car_logs_show_all_fmt, monthTrips.size)
                            },
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Brand.accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { showAllTrips = !showAllTrips }
                                .padding(vertical = 4.dp, horizontal = 2.dp),
                        )
                    }
                }
            }
        }
    }

    if (Brand.isStudio) {
        StudioCard(modifier) {
            StudioCardTitle(
                stringResource(R.string.car_logs_trips_title),
                stringResource(R.string.car_logs_trips_sub),
            ) {
                StudioPill("${summary.tripCount}", Brand.accent)
            }
            content()
        }
    } else {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionHeader(stringResource(R.string.car_logs_trips_title))
                Text("${summary.tripCount}", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = Brand.accent)
            }
            CockpitCard {
                content()
            }
        }
    }
}

@Composable
private fun MonthSwitcherBar(
    label: String,
    canGoOlder: Boolean,
    canGoNewer: Boolean,
    onOlder: () -> Unit,
    onNewer: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Brand.surface2)
            .border(0.6.dp, Brand.cardBorder, shape)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "‹",
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            color = if (canGoOlder) Brand.accent else Brand.faint,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(enabled = canGoOlder, onClick = onOlder)
                .padding(horizontal = 10.dp, vertical = 2.dp),
        )
        Text(
            text = label,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = Brand.text,
        )
        Text(
            text = "›",
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            color = if (canGoNewer) Brand.accent else Brand.faint,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(enabled = canGoNewer, onClick = onNewer)
                .padding(horizontal = 10.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun LogKpiBox(
    label: String,
    value: String,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(tint.copy(alpha = 0.11f))
            .border(0.6.dp, tint.copy(alpha = 0.25f), shape)
            .padding(horizontal = 7.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, fontSize = 10.sp, lineHeight = 12.sp, color = Brand.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(
            value,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 3.dp),
        )
    }
}

@Composable
private fun TariffSettingsDialog(
    initial: TariffConfig,
    onDismiss: () -> Unit,
    onSave: (TariffConfig) -> Unit,
) {
    var currency by remember { mutableStateOf(initial.currency) }
    var battText by remember { mutableStateOf(String.format(Locale.US, "%.0f", initial.batteryCapacityKwh)) }
    var homeRateText by remember { mutableStateOf(String.format(Locale.US, "%.2f", initial.homeRatePerKwh)) }
    var pubRateText by remember { mutableStateOf(String.format(Locale.US, "%.2f", initial.publicRatePerKwh)) }
    var homeZoneText by remember { mutableStateOf(initial.homeZoneName) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.car_logs_tariffs_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CarLogsStore.CURRENCIES.forEach { cur ->
                        val sel = cur == currency
                        val shape = RoundedCornerShape(10.dp)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(shape)
                                .background(if (sel) Brand.accent.copy(alpha = 0.2f) else Brand.surface2)
                                .border(1.dp, if (sel) Brand.accent else Brand.cardBorder, shape)
                                .clickable { currency = cur }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(cur, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = if (sel) Brand.accent else Brand.muted)
                        }
                    }
                }
                OutlinedTextField(
                    value = homeRateText,
                    onValueChange = { homeRateText = it },
                    label = { Text(stringResource(R.string.car_logs_home_rate_lbl, currency)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = pubRateText,
                    onValueChange = { pubRateText = it },
                    label = { Text(stringResource(R.string.car_logs_public_rate_lbl, currency)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = battText,
                    onValueChange = { battText = it },
                    label = { Text(stringResource(R.string.car_logs_batt_kwh_lbl)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = homeZoneText,
                    onValueChange = { homeZoneText = it },
                    label = { Text(stringResource(R.string.car_logs_home_zone_lbl)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        CarLogsStore.sanitizeTariffs(
                            TariffConfig(
                                currency = currency,
                                batteryCapacityKwh = battText.toDoubleOrNull() ?: initial.batteryCapacityKwh,
                                homeRatePerKwh = homeRateText.toDoubleOrNull() ?: initial.homeRatePerKwh,
                                publicRatePerKwh = pubRateText.toDoubleOrNull() ?: initial.publicRatePerKwh,
                                homeZoneName = homeZoneText,
                            ),
                        ),
                    )
                },
            ) {
                Text(stringResource(R.string.car_logs_save_btn))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.usb_browser_close)) }
        },
    )
}

@Composable
private fun EditChargeReceiptDialog(
    entry: ChargeLogEntry,
    tariffs: TariffConfig,
    onDismiss: () -> Unit,
    onSave: (paidCost: Double?, exactKwh: Double?, chargerName: String, note: String) -> Unit,
) {
    var costText by remember { mutableStateOf(entry.paidCost?.let { String.format(Locale.US, "%.2f", it) } ?: "") }
    var kwhText by remember { mutableStateOf(entry.exactKwh?.let { String.format(Locale.US, "%.2f", it) } ?: "") }
    var chargerText by remember { mutableStateOf(entry.chargerName) }
    var noteText by remember { mutableStateOf(entry.note) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.car_logs_receipt_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "${entry.startSoc}% → ${entry.endSoc}% (+${entry.socGainPct}%) · ${entry.durationMin} min",
                    fontSize = 12.sp,
                    color = Brand.muted,
                )
                OutlinedTextField(
                    value = costText,
                    onValueChange = { costText = it },
                    label = { Text(stringResource(R.string.car_logs_receipt_cost_lbl, tariffs.currency)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = kwhText,
                    onValueChange = { kwhText = it },
                    label = { Text(stringResource(R.string.car_logs_receipt_kwh_lbl)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = chargerText,
                    onValueChange = { chargerText = it },
                    label = { Text(stringResource(R.string.car_logs_receipt_charger_lbl)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = noteText,
                    onValueChange = { noteText = it },
                    label = { Text(stringResource(R.string.car_logs_receipt_note_lbl)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        costText.trim().toDoubleOrNull(),
                        kwhText.trim().toDoubleOrNull(),
                        chargerText,
                        noteText,
                    )
                },
            ) {
                Text(stringResource(R.string.car_logs_save_btn))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.usb_browser_close)) }
        },
    )
}

internal fun formatTripDriveModeBadge(driveMode: String, sportPct: Int?, standardPct: Int?): String? {
    val clean = driveMode.trim()
    if (clean.isEmpty()) return null
    val primary = clean.replaceFirstChar { it.uppercase() }
    val sp = sportPct?.coerceIn(0, 100)
    val st = standardPct?.coerceIn(0, 100)
    return when (clean.lowercase(Locale.US)) {
        "sport" -> if (sp != null && sp in 1..94) "Sport ($sp%)" else "Sport"
        "standard" -> when {
            sp != null && sp >= 5 -> "Standard ($sp% Sport)"
            st != null && st in 1..94 -> "Standard ($st%)"
            else -> "Standard"
        }
        else -> when {
            sp != null && sp >= 5 && st != null && st >= 5 -> "$primary ($sp% Sport · $st% Std)"
            sp != null && sp >= 5 -> "$primary ($sp% Sport)"
            st != null && st >= 5 -> "$primary ($st% Standard)"
            else -> primary
        }
    }
}

internal fun formatTripHvacBadge(hvacOnPct: Int?): String? = when {
    hvacOnPct == null -> null
    hvacOnPct <= 5 -> "AC Off"
    hvacOnPct >= 95 -> "AC"
    else -> "AC ${hvacOnPct}%"
}

