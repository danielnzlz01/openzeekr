package com.openzeekr.app.parkeddrain

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.outlined.BatteryAlert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.openzeekr.app.Deps
import com.openzeekr.app.R
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.config.Units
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Self-contained Schedule-tab card for the **Parked Drain Tracker** (vampire drain monitor).
 * Renders both Studio (`Brand.isStudio`) and Classic looks so `ScheduleScreen.kt` needs only a
 * single-line hook.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ParkedDrainSection(
    deps: Deps,
    snackbar: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(ctx) { ParkedDrainStore.get(ctx) }
    val cfg by store.state.collectAsState()
    val appCfg by deps.config.config.collectAsState()
    var checking by remember { mutableStateOf(false) }
    var showAllHistory by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }

    val stats = remember(cfg.history, cfg.batteryCapacityKwh) {
        ParkedDrainStore.computeStats(cfg.history, cfg.batteryCapacityKwh)
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        store.update { it.copy(enabled = true) }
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
            store.update { it.copy(enabled = true) }
        } else {
            store.update { it.copy(enabled = false, activeSession = null) }
            ParkedDrainWorker.cancelPendingWork(ctx)
            com.openzeekr.app.resilience.AutomationStatusNotifier.dismiss(ctx, ParkedDrainWorker.NOTIF_ID_DRAIN_ALERT)
        }
    }

    fun runRefresh() {
        if (checking) return
        checking = true
        scope.launch {
            try {
                val msg = ParkedDrainWorker.refreshNow(ctx, deps)
                if (msg.isNotBlank()) snackbar(msg)
            } finally {
                checking = false
            }
        }
    }

    fun exportCsv() {
        if (cfg.history.isEmpty()) return
        scope.launch {
            val shared = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(ctx.cacheDir, "exports").apply { mkdirs() }
                    val stamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmm", Locale.US)
                        .format(Instant.now().atZone(ZoneId.systemDefault()))
                    val file = File(dir, "openzeekr_parked_drain_$stamp.csv")
                    file.writeText(
                        ParkedDrainStore.buildCsv(cfg.history, cfg.batteryCapacityKwh),
                        Charsets.UTF_8,
                    )
                    FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
                }.getOrNull()
            }
            if (shared != null) {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/csv"
                    putExtra(Intent.EXTRA_STREAM, shared)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                ctx.startActivity(Intent.createChooser(send, ctx.getString(R.string.drain_export_csv)))
            } else {
                snackbar(ctx.getString(R.string.drain_export_failed))
            }
        }
    }

    val active = cfg.activeSession
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    androidx.compose.runtime.LaunchedEffect(active?.startTimeMs) {
        nowMs = System.currentTimeMillis()
        while (active != null) {
            kotlinx.coroutines.delay(60_000L)
            nowMs = System.currentTimeMillis()
        }
    }
    val pillText = when {
        !cfg.enabled -> stringResource(R.string.sec_off)
        active != null -> stringResource(R.string.drain_pill_parked, ParkedDrainStore.formatDuration(active.elapsedMs(nowMs)))
        else -> stringResource(R.string.drain_pill_tracking)
    }
    val pillColor = when {
        !cfg.enabled -> Brand.muted
        active != null -> Brand.accent
        else -> Brand.good
    }

    if (Brand.isStudio) {
        val overviewBody: @Composable () -> Unit = {
            StudioCardTitle(
                stringResource(R.string.drain_title),
                stringResource(R.string.drain_sub),
            ) {
                StudioPill(pillText, pillColor)
            }

            StudioSwitchRow(
                title = stringResource(R.string.drain_toggle),
                checked = cfg.enabled,
                subtitle = cfg.lastSummary.ifBlank { null },
                onCheckedChange = ::setEnabled,
            )

            if (cfg.enabled) {
                val refreshText = if (checking) {
                    stringResource(R.string.drain_checking)
                } else if (active != null) {
                    stringResource(R.string.drain_refresh_now)
                } else {
                    stringResource(R.string.drain_start_or_check_now)
                }
                if (active != null) {
                    ActiveParkBox(active = active, nowMs = nowMs)
                }
                StudioButton(
                    text = refreshText,
                    modifier = Modifier.fillMaxWidth(),
                    style = StudioButtonStyle.Tonal,
                    busy = checking,
                    enabled = !checking,
                    onClick = ::runRefresh,
                )

                StudioDivider()
                SentryComparisonBlock(stats = stats)
            }
        }

        val drainCfgSummary = if (cfg.highDrainAlertEnabled) {
            stringResource(
                R.string.drain_cfg_drawer_summary_on_fmt,
                String.format(Locale.US, "%.1f", cfg.highDrainPctPerHour),
                cfg.batteryCapacityKwh,
            )
        } else {
            stringResource(R.string.drain_cfg_drawer_summary_off_fmt, cfg.batteryCapacityKwh)
        }

        val settingsBody: @Composable () -> Unit = {
            com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_TRACK_DRAIN_CFG,
                title = stringResource(R.string.drain_cfg_drawer_title),
                summary = drainCfgSummary,
                defaultExpanded = false,
            ) {
                StudioSwitchRow(
                    title = stringResource(R.string.drain_alert_toggle),
                    checked = cfg.highDrainAlertEnabled,
                    subtitle = stringResource(R.string.drain_alert_sub),
                    onCheckedChange = { on -> store.update { it.copy(highDrainAlertEnabled = on) } },
                )
                if (cfg.highDrainAlertEnabled) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(stringResource(R.string.drain_alert_thresh_label), fontSize = 12.5.sp, color = Brand.muted)
                            Text(
                                String.format(Locale.US, "%.1f%%/h", cfg.highDrainPctPerHour),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Brand.text,
                            )
                        }
                        StudioSlider(
                            value = cfg.highDrainPctPerHour.toFloat(),
                            onValueChange = { v ->
                                val snapped = ((v * 2f).roundToInt() / 2.0)
                                store.update { it.copy(highDrainPctPerHour = snapped) }
                            },
                            valueRange = ParkedDrainStore.MIN_ALERT_PCT_PER_HR.toFloat()..ParkedDrainStore.MAX_ALERT_PCT_PER_HR.toFloat(),
                            steps = 8,
                        )
                    }
                }

                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(stringResource(R.string.drain_battery_size_label), fontSize = 12.5.sp, color = Brand.muted)
                        Text("${cfg.batteryCapacityKwh} kWh", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Brand.text)
                    }
                    StudioSlider(
                        value = cfg.batteryCapacityKwh.toFloat(),
                        onValueChange = { v ->
                            val snapped = (v / 5f).roundToInt() * 5
                            store.update { it.copy(batteryCapacityKwh = snapped) }
                        },
                        valueRange = ParkedDrainStore.MIN_BATTERY_KWH.toFloat()..ParkedDrainStore.MAX_BATTERY_KWH.toFloat(),
                        steps = 12,
                    )
                }
            }
        }

        val historyBody: @Composable (Int) -> Unit = { defaultCount ->
            if (cfg.history.isEmpty()) {
                StudioNote(stringResource(R.string.drain_empty_note), icon = Icons.Outlined.BatteryAlert)
            } else {
                val visible = if (showAllHistory) cfg.history else cfg.history.take(defaultCount)
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    visible.forEach { session ->
                        DrainSessionRow(
                            session = session,
                            batteryCapacityKwh = cfg.batteryCapacityKwh,
                            distanceUnit = appCfg.distanceUnit,
                            context = ctx,
                            onRemove = { store.removeSession(session.id) },
                        )
                    }
                }
                if (cfg.history.size > defaultCount) {
                    TextButton(onClick = { showAllHistory = !showAllHistory }) {
                        Text(
                            text = if (showAllHistory) {
                                stringResource(R.string.drain_show_less)
                            } else {
                                stringResource(R.string.drain_show_all, cfg.history.size)
                            },
                            fontSize = 12.sp,
                            color = Brand.accent,
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StudioButton(
                        text = stringResource(R.string.drain_export_csv),
                        modifier = Modifier.weight(1f),
                        style = StudioButtonStyle.Tonal,
                        icon = Icons.Filled.IosShare,
                        onClick = ::exportCsv,
                    )
                    StudioButton(
                        text = stringResource(R.string.drain_clear),
                        modifier = Modifier.weight(0.6f),
                        style = StudioButtonStyle.Outline,
                        onClick = { showClearConfirm = true },
                    )
                }
            }
        }

        val drainHistorySummary = remember(cfg.history) {
            val latest = cfg.history.firstOrNull()
            if (latest == null) {
                ""
            } else {
                val dur = ParkedDrainStore.formatDuration(latest.durationMs)
                val drop = (latest.startSocPct - latest.endSocPct).coerceAtLeast(0.0).roundToInt()
                "-${drop}% ($dur)"
            }
        }
        val historyDrawerSummary = if (cfg.history.isEmpty()) {
            stringResource(R.string.drain_history_drawer_empty)
        } else {
            stringResource(R.string.drain_history_drawer_summary_fmt, cfg.history.size, drainHistorySummary)
        }

        val foldableCfg by remember(ctx) { com.openzeekr.app.foldable.FoldableUiStore.get(ctx).state }.collectAsState()
        androidx.compose.foundation.layout.BoxWithConstraints(modifier.fillMaxWidth()) {
            val splitWide = cfg.enabled &&
                com.openzeekr.app.foldable.FoldableMetrics.shouldUseTwoColumns(maxWidth.value.toInt(), foldableCfg.enabled)
            if (splitWide) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    StudioCard(Modifier.weight(0.48f)) {
                        overviewBody()
                        StudioDivider()
                        settingsBody()
                    }
                    StudioCard(Modifier.weight(0.52f)) {
                        com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                            storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_TRACK_DRAIN_HISTORY,
                            title = stringResource(R.string.drain_recent_title),
                            summary = historyDrawerSummary,
                            defaultExpanded = false,
                            summaryColor = Brand.muted,
                        ) {
                            historyBody(8)
                        }
                    }
                }
            } else {
                StudioCard {
                    overviewBody()
                    if (cfg.enabled) {
                        StudioDivider()
                        com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                            storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_TRACK_DRAIN_HISTORY,
                            title = stringResource(R.string.drain_recent_title),
                            summary = historyDrawerSummary,
                            defaultExpanded = false,
                            summaryColor = Brand.muted,
                        ) {
                            historyBody(5)
                        }
                        StudioDivider()
                        settingsBody()
                    }
                }
            }
        }
    } else {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeader(stringResource(R.string.drain_title))
            CockpitCard {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.drain_toggle), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            cfg.lastSummary.ifBlank { stringResource(R.string.drain_sub) },
                            color = Brand.muted,
                            fontSize = 11.5.sp,
                        )
                    }
                    Switch(checked = cfg.enabled, onCheckedChange = ::setEnabled, colors = brandSwitchColors(Brand.good))
                }
                if (cfg.enabled) {
                    if (active != null) {
                        ActiveParkBox(active = active, nowMs = nowMs)
                    }
                    GhostButton(
                        text = if (checking) {
                            stringResource(R.string.drain_checking)
                        } else if (active != null) {
                            stringResource(R.string.drain_refresh_now)
                        } else {
                            stringResource(R.string.drain_start_or_check_now)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !checking,
                    ) {
                        runRefresh()
                    }
                    SentryComparisonBlock(stats = stats)
                    val classicLatest = cfg.history.firstOrNull()?.let {
                        val drop = (it.startSocPct - it.endSocPct).coerceAtLeast(0.0).roundToInt()
                        "-${drop}% (${ParkedDrainStore.formatDuration(it.durationMs)})"
                    }
                    val classicHistorySummary = if (classicLatest == null) {
                        stringResource(R.string.drain_history_drawer_empty)
                    } else {
                        stringResource(R.string.drain_history_drawer_summary_fmt, cfg.history.size, classicLatest)
                    }
                    com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                        storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_TRACK_DRAIN_HISTORY,
                        title = stringResource(R.string.drain_recent_title),
                        summary = classicHistorySummary,
                        defaultExpanded = false,
                        summaryColor = Brand.muted,
                    ) {
                        if (cfg.history.isEmpty()) {
                            Text(stringResource(R.string.drain_empty_note), fontSize = 11.5.sp, color = Brand.muted)
                        } else {
                            val visible = if (showAllHistory) cfg.history else cfg.history.take(6)
                            com.openzeekr.app.foldable.AdaptiveTwoColumnGrid(
                                items = visible.map { session ->
                                    {
                                        DrainSessionRow(
                                            session = session,
                                            batteryCapacityKwh = cfg.batteryCapacityKwh,
                                            distanceUnit = appCfg.distanceUnit,
                                            context = ctx,
                                            onRemove = { store.removeSession(session.id) },
                                        )
                                    }
                                },
                                spacing = 8.dp,
                            )
                            if (cfg.history.size > 6) {
                                TextButton(onClick = { showAllHistory = !showAllHistory }) {
                                    Text(
                                        if (showAllHistory) {
                                            stringResource(R.string.drain_show_less)
                                        } else {
                                            stringResource(R.string.drain_show_all, cfg.history.size)
                                        },
                                        fontSize = 12.sp,
                                        color = Brand.accent,
                                    )
                                }
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                GhostButton(stringResource(R.string.drain_export_csv), Modifier.weight(1f)) { exportCsv() }
                                GhostButton(stringResource(R.string.drain_clear), Modifier.weight(0.6f)) { showClearConfirm = true }
                            }
                        }
                    }
                    val drainCfgSummaryClassic = if (cfg.highDrainAlertEnabled) {
                        stringResource(
                            R.string.drain_cfg_drawer_summary_on_fmt,
                            String.format(Locale.US, "%.1f", cfg.highDrainPctPerHour),
                            cfg.batteryCapacityKwh,
                        )
                    } else {
                        stringResource(R.string.drain_cfg_drawer_summary_off_fmt, cfg.batteryCapacityKwh)
                    }
                    com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                        storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_TRACK_DRAIN_CFG,
                        title = stringResource(R.string.drain_cfg_drawer_title),
                        summary = drainCfgSummaryClassic,
                        defaultExpanded = false,
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.drain_alert_toggle), fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                                Text(stringResource(R.string.drain_alert_sub), color = Brand.muted, fontSize = 11.sp)
                            }
                            Switch(
                                checked = cfg.highDrainAlertEnabled,
                                onCheckedChange = { on -> store.update { it.copy(highDrainAlertEnabled = on) } },
                                colors = brandSwitchColors(),
                            )
                        }
                        if (cfg.highDrainAlertEnabled) {
                            Text(
                                "${stringResource(R.string.drain_alert_thresh_label)}: ${String.format(Locale.US, "%.1f%%/h", cfg.highDrainPctPerHour)}",
                                fontSize = 12.sp,
                                color = Brand.muted,
                            )
                            Slider(
                                value = cfg.highDrainPctPerHour.toFloat(),
                                onValueChange = { v ->
                                    val snapped = ((v * 2f).roundToInt() / 2.0)
                                    store.update { it.copy(highDrainPctPerHour = snapped) }
                                },
                                valueRange = ParkedDrainStore.MIN_ALERT_PCT_PER_HR.toFloat()..ParkedDrainStore.MAX_ALERT_PCT_PER_HR.toFloat(),
                                steps = 8,
                            )
                        }
                        Text(
                            "${stringResource(R.string.drain_battery_size_label)}: ${cfg.batteryCapacityKwh} kWh",
                            fontSize = 12.sp,
                            color = Brand.muted,
                        )
                        Slider(
                            value = cfg.batteryCapacityKwh.toFloat(),
                            onValueChange = { v -> store.update { it.copy(batteryCapacityKwh = (v / 5f).roundToInt() * 5) } },
                            valueRange = ParkedDrainStore.MIN_BATTERY_KWH.toFloat()..ParkedDrainStore.MAX_BATTERY_KWH.toFloat(),
                            steps = 12,
                        )
                    }
                }
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(stringResource(R.string.drain_clear_title)) },
            text = { Text(stringResource(R.string.drain_clear_body, cfg.history.size)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        store.clearHistory()
                        showClearConfirm = false
                    },
                ) {
                    Text(stringResource(R.string.drain_clear_confirm), color = Brand.crit)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text(stringResource(R.string.drain_cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActiveParkBox(
    active: ActiveParkSession,
    nowMs: Long,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Brand.surface2)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                stringResource(R.string.drain_active_header, ParkedDrainStore.formatDuration(active.elapsedMs(nowMs))),
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = Brand.accent,
                maxLines = 1,
                softWrap = false,
            )
            if (active.startSocPct != null && active.lastSocPct != null) {
                val drop = active.currentDrainSocPct()?.roundToInt() ?: 0
                Text(
                    stringResource(
                        R.string.drain_active_soc,
                        active.startSocPct.roundToInt(),
                        active.lastSocPct.roundToInt(),
                        drop,
                    ),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = Brand.text,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        if (active.wasCharged) {
            Text(stringResource(R.string.drain_active_charged), fontSize = 11.5.sp, color = Brand.good)
        } else if (active.startSocPct == null) {
            Text(stringResource(R.string.drain_active_waiting), fontSize = 11.5.sp, color = Brand.muted)
        } else {
            active.currentRatePctPerHour(nowMs)?.let { rate ->
                Text(
                    stringResource(R.string.drain_active_rate, rate, rate * 24.0),
                    fontSize = 11.5.sp,
                    color = Brand.muted,
                )
            }
        }
        val sentryArmedMs = active.totalSentryArmedMs(nowMs)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            MiniTag(
                text = stringResource(if (active.sentryCurrentlyArmed) R.string.drain_tag_sentry_on else R.string.drain_tag_sentry_off),
                color = if (active.sentryCurrentlyArmed) Brand.accent else Brand.muted,
            )
            if (!active.sentryCurrentlyArmed && sentryArmedMs >= 60_000L) {
                MiniTag(
                    text = stringResource(R.string.drain_tag_sentry_partial, ParkedDrainStore.formatDuration(sentryArmedMs)),
                    color = Brand.energy,
                )
            }
            MiniTag(
                text = active.zoneLabel.ifBlank { stringResource(R.string.drain_tag_public) },
                color = Brand.muted,
            )
            if (active.overheatTriggered) {
                MiniTag(text = stringResource(R.string.drain_tag_overheat), color = Brand.energy)
            }
        }
    }
}

@Composable
private fun SentryComparisonBlock(stats: DrainComparisonStats) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.drain_compare_title),
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = Brand.text,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CompareTile(
                title = stringResource(R.string.drain_compare_sentry_on),
                ratePctPerHr = stats.sentryOnAvgPctPerHour,
                ratePctPerDay = stats.sentryOnAvgPctPerDay,
                count = stats.sentryOnCount,
                accent = Brand.accent,
                modifier = Modifier.weight(1f),
            )
            CompareTile(
                title = stringResource(R.string.drain_compare_sentry_off),
                ratePctPerHr = stats.sentryOffAvgPctPerHour,
                ratePctPerDay = stats.sentryOffAvgPctPerDay,
                count = stats.sentryOffCount,
                accent = Brand.good,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun CompareTile(
    title: String,
    ratePctPerHr: Double?,
    ratePctPerDay: Double?,
    count: Int,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Brand.surface2)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(title, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = accent)
        if (ratePctPerHr != null && ratePctPerDay != null) {
            Text(
                stringResource(R.string.drain_compare_rate, ratePctPerHr),
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = Brand.text,
            )
            Text(
                stringResource(R.string.drain_compare_sub, ratePctPerDay, count),
                fontSize = 11.sp,
                color = Brand.muted,
            )
        } else {
            Text("—", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Brand.muted)
            Text(stringResource(R.string.drain_compare_none), fontSize = 10.5.sp, color = Brand.muted)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DrainSessionRow(
    session: ParkedDrainSession,
    batteryCapacityKwh: Int,
    distanceUnit: String,
    context: Context,
    onRemove: () -> Unit,
) {
    val startStr = remember(session.startTimeMs) {
        DateTimeFormatter.ofPattern("MMM d · HH:mm", Locale.getDefault())
            .format(Instant.ofEpochMilli(session.startTimeMs).atZone(ZoneId.systemDefault()))
    }
    val kwh = session.estimatedKwh(batteryCapacityKwh)
    val rangeLossText = session.drainRangeKm?.takeIf { it >= 0.5 }?.let { km ->
        val converted = Units.distanceValue(km, distanceUnit).roundToInt()
        val unitLabel = Units.distanceSuffix(distanceUnit)
        "−$converted $unitLabel"
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Brand.surface2)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                "$startStr (${ParkedDrainStore.formatDuration(session.durationMs)})",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = Brand.text,
                maxLines = 1,
                softWrap = false,
            )
            Text(
                "${session.startSocPct.roundToInt()}% → ${session.endSocPct.roundToInt()}% (−${session.drainSocPct.roundToInt()}%)",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = if (session.drainPctPerHour >= 1.5) Brand.energy else Brand.text,
                maxLines = 1,
                softWrap = false,
            )
        }
        val details = buildList {
            add(String.format(Locale.US, "%.2f%%/h", session.drainPctPerHour))
            add(String.format(Locale.US, "~%.1f kWh", kwh))
            if (rangeLossText != null) add(rangeLossText)
            session.avgExteriorTempC?.let { add("${it.roundToInt()} °C") }
        }.joinToString(" · ")
        Text(details, fontSize = 11.sp, color = Brand.muted)
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            FlowRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val (sentryText, sentryColor) = when {
                    session.isPureSentryOn -> context.getString(R.string.drain_tag_sentry_on) to Brand.accent
                    session.isMixedSentry -> {
                        val txt = if (session.sentryArmedDurationMs >= 60_000L) {
                            context.getString(R.string.drain_tag_sentry_mixed_dur, ParkedDrainStore.formatDuration(session.sentryArmedDurationMs))
                        } else {
                            context.getString(R.string.drain_tag_sentry_mixed)
                        }
                        txt to Brand.energy
                    }
                    else -> context.getString(R.string.drain_tag_sentry_off) to Brand.muted
                }
                MiniTag(text = sentryText, color = sentryColor)
                MiniTag(
                    text = session.zoneLabel.ifBlank { context.getString(R.string.drain_tag_public) },
                    color = Brand.muted,
                )
                if (session.overheatTriggered) {
                    MiniTag(text = context.getString(R.string.drain_tag_overheat), color = Brand.energy)
                }
            }
            androidx.compose.material3.Icon(
                imageVector = androidx.compose.material.icons.Icons.Filled.Close,
                contentDescription = stringResource(R.string.drain_remove_session_cd),
                tint = Brand.muted,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onRemove)
                    .padding(4.dp)
                    .size(14.dp),
            )
        }
    }
}

@Composable
private fun MiniTag(text: String, color: Color) {
    Text(
        text = text,
        fontSize = 10.5.sp,
        fontWeight = FontWeight.Medium,
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(color.copy(alpha = 0.14f))
            .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}
