package com.openzeekr.app.sentryntfy

import android.Manifest
import android.graphics.BitmapFactory
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.Deps
import com.openzeekr.app.R
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.resilience.AutomationStatusNotifier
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
import com.openzeekr.app.ui.StudioSwitchRow
import com.openzeekr.app.ui.StudioTextField
import com.openzeekr.app.ui.brandSwitchColors
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Security-tab card for the `zeekr-shortcut-car` -> `ntfy` Sentry Alerts & On-Demand Snapshots Bridge
 * (Plan v3 Parts B & C). Supports both Studio and Classic looks.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SentryNtfySection(
    deps: Deps,
    snackbar: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(ctx) { SentryNtfyStore.get(ctx) }
    val cfg by store.state.collectAsState()
    val manualStatus by store.manualStatus.collectAsState()

    var topicDraft by remember(cfg.topic) { mutableStateOf(cfg.topic) }
    var serverDraft by remember(cfg.serverUrl) { mutableStateOf(cfg.serverUrl) }
    var expandedPhotoEventId by remember { mutableStateOf<String?>(null) }
    var showUsbBrowser by remember { mutableStateOf(false) }
    val pendingDeepLink by SentryDeepLink.pending.collectAsState()

    LaunchedEffect(pendingDeepLink, cfg.events) {
        val req = pendingDeepLink ?: return@LaunchedEffect
        val targetId = req.eventId ?: return@LaunchedEffect
        val matched = cfg.events.firstOrNull { it.id == targetId }
            ?: cfg.events.firstOrNull()
        if (matched != null) {
            expandedPhotoEventId = matched.id
            if (matched.localFileName == null) {
                SentryNtfyWorker.enqueueDownloadOne(ctx, matched.id)
            }
            SentryDeepLink.consumeEvent(req.token)
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        store.update { it.copy(enabled = true) }
    }

    fun applyEndpoint(rawServer: String, rawTopicOrLink: String, announceMatch: Boolean = false) {
        val (parsedServer, parsedTopic) = SentryNtfyStore.parseTopicOrLink(rawServer, rawTopicOrLink)
        serverDraft = parsedServer
        topicDraft = parsedTopic
        store.update { it.copy(serverUrl = parsedServer, topic = parsedTopic) }
        if (announceMatch && SentryNtfyStore.isValidTopic(parsedTopic)) {
            snackbar(ctx.getString(R.string.sentry_ntfy_qr_paired_toast, parsedTopic.takeLast(4)))
        }
    }

    fun scanCarQr() {
        SentryNtfyQrScanner.scanQrCode(
            context = ctx,
            onScanned = { raw -> applyEndpoint(serverDraft, raw, announceMatch = true) },
            onError = { err -> snackbar(err) },
        )
    }

    fun pasteFromClipboard() {
        val clip = SentryNtfyQrScanner.readClipboardText(ctx)
        if (clip == null) {
            snackbar(ctx.getString(R.string.sentry_ntfy_clipboard_empty_toast))
        } else {
            applyEndpoint(serverDraft, clip, announceMatch = true)
        }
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
                    !AutomationStatusNotifier.canPost(ctx)
                ) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            if (missing.isNotEmpty()) {
                permLauncher.launch(missing.toTypedArray())
                return
            }
        }
        store.update { it.copy(enabled = on) }
        if (!on) SentryNtfyWorker.stopParkedWatch(ctx)
    }

    fun fireManualSnap(
        cmd: String,
        armFirst: Boolean = false,
        qualityOverride: SnapshotQuality? = null,
    ) {
        SentryNtfyWorker.enqueueManualCommand(
            context = ctx,
            cmd = cmd,
            view = cfg.selectedView,
            quality = qualityOverride ?: cfg.selectedQuality,
            armSentryFirst = armFirst,
        )
    }

    val nowSec = System.currentTimeMillis() / 1000L
    val canEnhance = cfg.canEnhanceNow(nowSec)
    val latestCapture = cfg.events.firstOrNull { it.localFileName != null || it.isManualSnapshot }
    val alreadyHighForSelectedView = canEnhance &&
        latestCapture != null &&
        (nowSec - latestCapture.timeSec) in 0..SentryNtfyStore.ENHANCE_WINDOW_SEC &&
        SnapshotQuality.fromWire(latestCapture.qualityWire) == SnapshotQuality.HIGH &&
        SnapshotView.fromWire(latestCapture.viewWire) == cfg.selectedView
    val isMuted = cfg.isMutedAt(nowSec)
    val todayBytes = cfg.effectiveTodayBytes()
    val usageStr = remember(todayBytes, cfg.dailyCapMb) {
        val used = SentryNtfyStore.formatUsageMb(todayBytes)
        if (cfg.dailyCapMb <= 0) "$used / ∞" else "$used / ${cfg.dailyCapMb} MB"
    }

    val serverHost = remember(cfg.serverUrl) {
        cfg.serverUrl.removePrefix("https://").removePrefix("http://").substringBefore("/").ifBlank { "ntfy.sh" }
    }
    val connDrawerSummary = if (cfg.isConfigured) {
        stringResource(R.string.sentry_ntfy_conn_summary_paired_fmt, cfg.topic.takeLast(4), serverHost)
    } else {
        stringResource(R.string.sentry_ntfy_conn_summary_unpaired)
    }
    val storageDrawerSummary = if (!cfg.saveToGallery) {
        stringResource(R.string.sentry_ntfy_storage_summary_no_gal_fmt, usageStr)
    } else if (cfg.autoPruneGalleryDays <= 0) {
        stringResource(R.string.sentry_ntfy_storage_summary_keep_fmt, usageStr)
    } else {
        stringResource(R.string.sentry_ntfy_storage_summary_prune_fmt, usageStr, cfg.autoPruneGalleryDays)
    }

    if (Brand.isStudio) {
        StudioCard(modifier) {
            StudioCardTitle(
                stringResource(R.string.sentry_ntfy_title),
                stringResource(R.string.sentry_ntfy_sub),
            ) {
                StudioPill(
                    stringResource(if (cfg.enabled && cfg.isConfigured) R.string.vehicle_state_on else R.string.sec_off),
                    if (cfg.enabled && cfg.isConfigured) Brand.good else Brand.muted,
                )
            }

            StudioSwitchRow(
                title = stringResource(R.string.sentry_ntfy_toggle),
                checked = cfg.enabled,
                subtitle = if (cfg.lastSyncSummary.isNotBlank()) cfg.lastSyncSummary else null,
                onCheckedChange = ::setEnabled,
            )

            if (cfg.enabled) {
                if (isMuted) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Brand.tint(Brand.energy))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.sentry_ntfy_muted_banner),
                            fontSize = 12.sp,
                            color = Brand.energy,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            stringResource(R.string.sentry_ntfy_unmute_btn),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = Brand.accent,
                            modifier = Modifier.clickable {
                                store.update { it.copy(mutedUntilSec = 0L, mutedUntilBack = false) }
                            },
                        )
                    }
                }

                // ---- Daily controls first: On-Demand Snapshot, Sync/USB, Recent Gallery ----
                if (cfg.isConfigured) {
                    StudioDivider()
                    OnDemandSnapshotBlock(
                        selectedView = cfg.selectedView,
                        selectedQuality = cfg.selectedQuality,
                        canEnhance = canEnhance,
                        alreadyHighForSelectedView = alreadyHighForSelectedView,
                        manualStatus = manualStatus,
                        isStudio = true,
                        onSelectView = { v -> store.update { it.copy(selectedView = v) } },
                        onSelectQuality = { q -> store.update { it.copy(selectedQuality = q) } },
                        onSnapNow = { fireManualSnap(SentryNtfyWorker.CMD_SNAP) },
                        onEnhance = {
                            fireManualSnap(
                                cmd = SentryNtfyWorker.CMD_ENHANCE,
                                qualityOverride = SnapshotQuality.HIGH,
                            )
                        },
                        onArmAndRetry = { fireManualSnap(SentryNtfyWorker.CMD_SNAP, armFirst = true) },
                    )

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StudioButton(
                            text = stringResource(R.string.sentry_ntfy_check_now),
                            modifier = Modifier.weight(1f),
                            style = StudioButtonStyle.Tonal,
                            enabled = cfg.isConfigured,
                            onClick = {
                                SentryNtfyWorker.enqueueManualPoll(ctx)
                                snackbar(ctx.getString(R.string.sentry_ntfy_checking_toast))
                            },
                        )
                        StudioButton(
                            text = stringResource(R.string.usb_browser_btn),
                            modifier = Modifier.weight(1f),
                            style = StudioButtonStyle.Tonal,
                            enabled = cfg.isConfigured,
                            onClick = { showUsbBrowser = true },
                        )
                    }
                }

                if (cfg.events.isNotEmpty()) {
                    StudioDivider()
                    val latestTimeStr = remember(cfg.events.firstOrNull()?.timeSec) {
                        val ts = cfg.events.firstOrNull()?.timeSec ?: 0L
                        if (ts > 0L) {
                            java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.getDefault())
                                .format(java.util.Date(ts * 1000L))
                        } else {
                            "—"
                        }
                    }
                    com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                        storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_SEC_NTFY_GALLERY,
                        title = stringResource(R.string.sentry_ntfy_recent_header, cfg.events.size),
                        summary = stringResource(R.string.sentry_ntfy_gallery_summary_fmt, cfg.events.size, latestTimeStr),
                        defaultExpanded = false,
                        summaryColor = Brand.muted,
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(R.string.sentry_ntfy_clear),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Brand.muted,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        store.clearEvents()
                                        snackbar(ctx.getString(R.string.sentry_ntfy_cleared_toast))
                                    }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                        com.openzeekr.app.foldable.AdaptiveTwoColumnGrid(
                            items = cfg.events.take(8).map { ev ->
                                {
                                    SentryEventTile(
                                        store = store,
                                        event = ev,
                                        onLoadPhoto = {
                                            SentryNtfyWorker.enqueueDownloadOne(ctx, ev.id)
                                            snackbar(ctx.getString(R.string.sentry_ntfy_loading_photo_toast))
                                        },
                                        onExpandPhoto = { expandedPhotoEventId = ev.id },
                                    )
                                }
                            },
                            spacing = 10.dp,
                        )
                    }
                }

                // ---- Set-and-forget drawers: ntfy connection & storage/retention ----
                StudioDivider()
                com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                    storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_SEC_NTFY_CONN,
                    title = stringResource(R.string.sentry_ntfy_conn_drawer_title),
                    summary = connDrawerSummary,
                    defaultExpanded = !cfg.isConfigured,
                    summaryColor = if (cfg.isConfigured) Brand.good else Brand.energy,
                ) {
                    StudioTextField(
                        value = topicDraft,
                        onValueChange = { v -> applyEndpoint(serverDraft, v) },
                        label = stringResource(R.string.sentry_ntfy_topic_label),
                        supportingText = stringResource(R.string.sentry_ntfy_topic_hint),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StudioButton(
                            text = stringResource(R.string.sentry_ntfy_scan_qr_btn),
                            modifier = Modifier.weight(1f),
                            style = StudioButtonStyle.Tonal,
                            onClick = ::scanCarQr,
                        )
                        StudioButton(
                            text = stringResource(R.string.sentry_ntfy_paste_btn),
                            modifier = Modifier.weight(1f),
                            style = StudioButtonStyle.Tonal,
                            onClick = ::pasteFromClipboard,
                        )
                    }
                    StudioTextField(
                        value = serverDraft,
                        onValueChange = { v ->
                            serverDraft = v
                            val norm = SentryNtfyStore.normalizeServer(v)
                            if (norm.isNotEmpty()) store.update { it.copy(serverUrl = norm) }
                        },
                        label = stringResource(R.string.sentry_ntfy_server_label),
                    )
                    StudioNote(stringResource(R.string.sentry_ntfy_car_prereq_note), icon = Icons.Outlined.PhotoCamera)
                }

                com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                    storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_SEC_NTFY_STORAGE,
                    title = stringResource(R.string.sentry_ntfy_storage_drawer_title),
                    summary = storageDrawerSummary,
                    defaultExpanded = false,
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.sentry_ntfy_daily_cap_label),
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Brand.muted,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            stringResource(R.string.sentry_ntfy_daily_usage_fmt, usageStr),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Brand.accent,
                            maxLines = 1,
                        )
                    }
                    DailyCapChipsRow(
                        selectedCapMb = cfg.dailyCapMb,
                        onSelect = { cap -> store.update { it.copy(dailyCapMb = cap) } },
                    )
                    StudioDivider()
                    StudioSwitchRow(
                        title = stringResource(R.string.sentry_ntfy_save_gallery_title),
                        checked = cfg.saveToGallery,
                        subtitle = stringResource(R.string.sentry_ntfy_save_gallery_sub),
                        onCheckedChange = { on -> store.update { it.copy(saveToGallery = on) } },
                    )
                    if (cfg.saveToGallery) {
                        AutoPruneDaysChipsRow(
                            selectedDays = cfg.autoPruneGalleryDays,
                            onSelect = { days -> store.update { it.copy(autoPruneGalleryDays = days) } },
                        )
                    }
                }
            }
        }
    } else {
        Column(modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeader(stringResource(R.string.sentry_ntfy_title))
            CockpitCard {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.sentry_ntfy_toggle), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            cfg.lastSyncSummary.ifBlank { stringResource(R.string.sentry_ntfy_sub) },
                            color = Brand.muted,
                            fontSize = 11.5.sp,
                        )
                    }
                    Switch(checked = cfg.enabled, onCheckedChange = ::setEnabled, colors = brandSwitchColors(Brand.good))
                }
                if (cfg.enabled) {
                    if (isMuted) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Brand.tint(Brand.energy))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.sentry_ntfy_muted_banner),
                                fontSize = 11.5.sp,
                                color = Brand.energy,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = stringResource(R.string.sentry_ntfy_unmute_btn),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = Brand.accent,
                                modifier = Modifier.clickable {
                                    store.clearMuteOnBtReconnect()
                                },
                            )
                        }
                    }
                    if (cfg.isConfigured) {
                        OnDemandSnapshotBlock(
                            selectedView = cfg.selectedView,
                            selectedQuality = cfg.selectedQuality,
                            canEnhance = canEnhance,
                            alreadyHighForSelectedView = alreadyHighForSelectedView,
                            manualStatus = manualStatus,
                            isStudio = false,
                            onSelectView = { v -> store.update { it.copy(selectedView = v) } },
                            onSelectQuality = { q -> store.update { it.copy(selectedQuality = q) } },
                            onSnapNow = { fireManualSnap(SentryNtfyWorker.CMD_SNAP) },
                            onEnhance = {
                                fireManualSnap(
                                    cmd = SentryNtfyWorker.CMD_ENHANCE,
                                    qualityOverride = SnapshotQuality.HIGH,
                                )
                            },
                            onArmAndRetry = { fireManualSnap(SentryNtfyWorker.CMD_SNAP, armFirst = true) },
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GhostButton(stringResource(R.string.sentry_ntfy_check_now), Modifier.weight(1f)) {
                                SentryNtfyWorker.enqueueManualPoll(ctx)
                                snackbar(ctx.getString(R.string.sentry_ntfy_checking_toast))
                            }
                            GhostButton(stringResource(R.string.usb_browser_btn), Modifier.weight(1f), tint = Brand.accent) {
                                showUsbBrowser = true
                            }
                        }
                    }
                    if (cfg.events.isNotEmpty()) {
                        val classicLatestStr = remember(cfg.events.firstOrNull()?.timeSec) {
                            val ts = cfg.events.firstOrNull()?.timeSec ?: 0L
                            if (ts > 0L) {
                                java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.getDefault())
                                    .format(java.util.Date(ts * 1000L))
                            } else {
                                "—"
                            }
                        }
                        com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                            storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_SEC_NTFY_GALLERY,
                            title = stringResource(R.string.sentry_ntfy_recent_header, cfg.events.size),
                            summary = stringResource(R.string.sentry_ntfy_gallery_summary_fmt, cfg.events.size, classicLatestStr),
                            defaultExpanded = false,
                            summaryColor = Brand.muted,
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    stringResource(R.string.sentry_ntfy_clear),
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Brand.muted,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            store.clearEvents()
                                            snackbar(ctx.getString(R.string.sentry_ntfy_cleared_toast))
                                        }
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                            com.openzeekr.app.foldable.AdaptiveTwoColumnGrid(
                                items = cfg.events.take(8).map { ev ->
                                    {
                                        SentryEventTile(
                                            store = store,
                                            event = ev,
                                            onLoadPhoto = {
                                                SentryNtfyWorker.enqueueDownloadOne(ctx, ev.id)
                                                snackbar(ctx.getString(R.string.sentry_ntfy_loading_photo_toast))
                                            },
                                            onExpandPhoto = { expandedPhotoEventId = ev.id },
                                        )
                                    }
                                },
                                spacing = 10.dp,
                            )
                        }
                    }
                    com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                        storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_SEC_NTFY_CONN,
                        title = stringResource(R.string.sentry_ntfy_conn_drawer_title),
                        summary = connDrawerSummary,
                        defaultExpanded = !cfg.isConfigured,
                        summaryColor = if (cfg.isConfigured) Brand.good else Brand.energy,
                    ) {
                        StudioTextField(
                            value = serverDraft,
                            onValueChange = { v ->
                                serverDraft = v
                                if (SentryNtfyStore.normalizeServer(v).isNotEmpty()) {
                                    applyEndpoint(v, topicDraft)
                                }
                            },
                            label = stringResource(R.string.sentry_ntfy_server_label),
                        )
                        StudioTextField(
                            value = topicDraft,
                            onValueChange = { v -> applyEndpoint(serverDraft, v) },
                            label = stringResource(R.string.sentry_ntfy_topic_label),
                            supportingText = stringResource(R.string.sentry_ntfy_topic_hint),
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GhostButton(stringResource(R.string.sentry_ntfy_scan_qr_btn), Modifier.weight(1f), tint = Brand.accent) {
                                scanCarQr()
                            }
                            GhostButton(stringResource(R.string.sentry_ntfy_paste_btn), Modifier.weight(1f)) {
                                pasteFromClipboard()
                            }
                        }
                        Text(
                            stringResource(R.string.sentry_ntfy_car_prereq_note),
                            fontSize = 11.sp,
                            color = Brand.faint,
                        )
                    }
                    com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                        storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_SEC_NTFY_STORAGE,
                        title = stringResource(R.string.sentry_ntfy_storage_drawer_title),
                        summary = storageDrawerSummary,
                        defaultExpanded = false,
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(R.string.sentry_ntfy_daily_cap_label),
                                fontSize = 12.sp,
                                color = Brand.muted,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                stringResource(R.string.sentry_ntfy_daily_usage_fmt, usageStr),
                                fontSize = 11.5.sp,
                                color = Brand.accent,
                                maxLines = 1,
                            )
                        }
                        DailyCapChipsRow(
                            selectedCapMb = cfg.dailyCapMb,
                            onSelect = { cap -> store.update { it.copy(dailyCapMb = cap) } },
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    stringResource(R.string.sentry_ntfy_save_gallery_title),
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    stringResource(R.string.sentry_ntfy_save_gallery_sub),
                                    fontSize = 11.sp,
                                    color = Brand.muted,
                                )
                            }
                            Switch(
                                checked = cfg.saveToGallery,
                                onCheckedChange = { on -> store.update { it.copy(saveToGallery = on) } },
                                colors = brandSwitchColors(),
                            )
                        }
                        if (cfg.saveToGallery) {
                            AutoPruneDaysChipsRow(
                                selectedDays = cfg.autoPruneGalleryDays,
                                onSelect = { days -> store.update { it.copy(autoPruneGalleryDays = days) } },
                            )
                        }
                    }
                }
            }
        }
    }

    var initialVideoMatch by remember { mutableStateOf<com.openzeekr.app.carbridge.CarBtBridgeClient.UsbEventVideoMatch?>(null) }
    var findingEventVideo by remember { mutableStateOf(false) }
    var eventVideoNotice by remember(expandedPhotoEventId) { mutableStateOf<String?>(null) }

    if (showUsbBrowser && cfg.isConfigured) {
        UsbPhotoBrowserSheet(
            serverUrl = cfg.serverUrl,
            topic = cfg.topic,
            initialVideoMatch = initialVideoMatch,
            onDismiss = {
                showUsbBrowser = false
                initialVideoMatch = null
            },
            snackbar = snackbar,
        )
    }

    var showWarnFromModal by remember { mutableStateOf(false) }

    val expandedEvent = expandedPhotoEventId?.let { id -> cfg.events.firstOrNull { it.id == id } }
    expandedEvent?.let { ev ->
        val eventEnhanceable = (nowSec - ev.timeSec) in 0..SentryNtfyStore.ENHANCE_WINDOW_SEC
        SentryPhotoViewerDialog(
            store = store,
            event = ev,
            canEnhance = eventEnhanceable,
            ntfyConfigured = cfg.isConfigured,
            onDismiss = {
                expandedPhotoEventId = null
                findingEventVideo = false
                eventVideoNotice = null
            },
            onLoadPhoto = {
                SentryNtfyWorker.enqueueDownloadOne(ctx, ev.id)
                snackbar(ctx.getString(R.string.sentry_ntfy_loading_photo_toast))
            },
            onEnhance = {
                expandedPhotoEventId = null
                SentryNtfyWorker.enqueueManualCommand(
                    context = ctx,
                    cmd = SentryNtfyWorker.CMD_ENHANCE,
                    view = SnapshotView.fromWire(ev.viewWire),
                    quality = SnapshotQuality.HIGH,
                )
            },
            onOpenWarn = {
                expandedPhotoEventId = null
                showWarnFromModal = true
            },
            onFlashHorn = {
                expandedPhotoEventId = null
                scope.launch {
                    when (val r = deps.control.send(Command.FLASH_HORN)) {
                        is CallResult.Ok -> snackbar(ctx.getString(R.string.sentry_ntfy_flash_sent_toast))
                        is CallResult.Err -> snackbar(r.message)
                    }
                }
            },
            findingEventVideo = findingEventVideo,
            eventVideoNotice = eventVideoNotice,
            onOpenEventVideo = {
                if (!com.openzeekr.app.carbridge.CarBtBridgeClient.isCarBtLinkActive(ctx)) {
                    eventVideoNotice = ctx.getString(R.string.sentry_event_video_bt_required)
                } else {
                    findingEventVideo = true
                    eventVideoNotice = null
                    scope.launch {
                        val match = withContext(Dispatchers.IO) {
                            com.openzeekr.app.carbridge.CarBtBridgeClient.resetFailureCooldown()
                            com.openzeekr.app.carbridge.CarBtBridgeClient.findUsbEventVideo(
                                context = ctx,
                                topic = cfg.topic,
                                eventTsSec = ev.timeSec,
                                windowSec = 180,
                            )
                        }
                        findingEventVideo = false
                        when {
                            match == null -> {
                                eventVideoNotice = ctx.getString(R.string.sentry_event_video_bt_failed)
                            }
                            !match.usbMounted -> {
                                eventVideoNotice = ctx.getString(R.string.usb_browser_no_usb)
                            }
                            match.found -> {
                                expandedPhotoEventId = null
                                initialVideoMatch = match
                                showUsbBrowser = true
                            }
                            else -> {
                                expandedPhotoEventId = null
                                initialVideoMatch = match
                                showUsbBrowser = true
                                snackbar(ctx.getString(R.string.sentry_event_video_not_found_toast))
                            }
                        }
                    }
                }
            },
        )
    }

    if (showWarnFromModal) {
        com.openzeekr.app.carbridge.RemoteWarnDialog(
            onDismiss = { showWarnFromModal = false },
            snackbar = snackbar,
        )
    }
}

@Composable
private fun OnDemandSnapshotBlock(
    selectedView: SnapshotView,
    selectedQuality: SnapshotQuality,
    canEnhance: Boolean,
    alreadyHighForSelectedView: Boolean,
    manualStatus: ManualSnapshotStatus,
    isStudio: Boolean,
    onSelectView: (SnapshotView) -> Unit,
    onSelectQuality: (SnapshotQuality) -> Unit,
    onSnapNow: () -> Unit,
    onEnhance: () -> Unit,
    onArmAndRetry: () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.sentry_ntfy_snap_header),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = Brand.text,
        )

        val views = listOf(
            SnapshotView.ALL to stringResource(R.string.sentry_ntfy_view_all),
            SnapshotView.FRONT to stringResource(R.string.sentry_ntfy_view_front),
            SnapshotView.REAR to stringResource(R.string.sentry_ntfy_view_rear),
            SnapshotView.LEFT to stringResource(R.string.sentry_ntfy_view_left),
            SnapshotView.RIGHT to stringResource(R.string.sentry_ntfy_view_right),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            views.forEach { (v, label) ->
                SelectableChip(
                    label = label,
                    active = v == selectedView,
                    modifier = Modifier.weight(1f),
                    onClick = { onSelectView(v) },
                )
            }
        }

        val qualities = listOf(
            SnapshotQuality.QUICK to stringResource(R.string.sentry_ntfy_q_quick),
            SnapshotQuality.STANDARD to stringResource(R.string.sentry_ntfy_q_standard),
            SnapshotQuality.HIGH to stringResource(R.string.sentry_ntfy_q_high),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            qualities.forEach { (q, label) ->
                SelectableChip(
                    label = label,
                    active = q == selectedQuality,
                    modifier = Modifier.weight(1f),
                    onClick = { onSelectQuality(q) },
                )
            }
        }

        val isWaiting = manualStatus is ManualSnapshotStatus.Waiting
        val enhanceEnabled = !isWaiting && !alreadyHighForSelectedView
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (isStudio) {
                StudioButton(
                    text = stringResource(
                        if (isWaiting) R.string.sentry_ntfy_snap_waiting_btn else R.string.sentry_ntfy_snap_btn,
                    ),
                    modifier = Modifier.weight(1f),
                    busy = isWaiting,
                    enabled = !isWaiting,
                    onClick = onSnapNow,
                )
                if (canEnhance) {
                    StudioButton(
                        text = stringResource(R.string.sentry_ntfy_enhance_btn),
                        modifier = Modifier.weight(1f),
                        style = StudioButtonStyle.Tonal,
                        enabled = enhanceEnabled,
                        onClick = onEnhance,
                    )
                }
            } else {
                GhostButton(
                    text = stringResource(
                        if (isWaiting) R.string.sentry_ntfy_snap_waiting_btn else R.string.sentry_ntfy_snap_btn,
                    ),
                    modifier = Modifier.weight(1f),
                    tint = Brand.accent,
                ) {
                    if (!isWaiting) onSnapNow()
                }
                if (canEnhance) {
                    GhostButton(
                        text = stringResource(R.string.sentry_ntfy_enhance_btn),
                        modifier = Modifier.weight(1f),
                        tint = if (enhanceEnabled) Brand.good else Brand.muted,
                    ) {
                        if (enhanceEnabled) onEnhance()
                    }
                }
            }
        }

        if (alreadyHighForSelectedView && !isWaiting) {
            Text(
                stringResource(R.string.sentry_ntfy_enhance_already_high_hint),
                fontSize = 11.5.sp,
                color = Brand.muted,
            )
        }

        when (manualStatus) {
            is ManualSnapshotStatus.Waiting -> {
                Text(
                    stringResource(R.string.sentry_ntfy_snap_waiting_sub),
                    fontSize = 11.5.sp,
                    color = Brand.accent,
                )
            }
            is ManualSnapshotStatus.Ready -> {
                Text(
                    stringResource(R.string.sentry_ntfy_snap_ready_sub),
                    fontSize = 11.5.sp,
                    color = Brand.good,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            is ManualSnapshotStatus.TimeoutHeadUnitAsleep -> {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Brand.surface2)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        stringResource(R.string.sentry_ntfy_snap_timeout_body),
                        fontSize = 11.5.sp,
                        color = Brand.energy,
                    )
                    if (isStudio) {
                        StudioButton(
                            text = stringResource(R.string.sentry_ntfy_action_arm_retry),
                            modifier = Modifier.fillMaxWidth(),
                            style = StudioButtonStyle.Tonal,
                            onClick = onArmAndRetry,
                        )
                    } else {
                        GhostButton(
                            text = stringResource(R.string.sentry_ntfy_action_arm_retry),
                            modifier = Modifier.fillMaxWidth(),
                            tint = Brand.energy,
                            onClick = onArmAndRetry,
                        )
                    }
                }
            }
            is ManualSnapshotStatus.Error -> {
                Text(manualStatus.message, fontSize = 11.5.sp, color = Brand.crit)
            }
            ManualSnapshotStatus.Idle -> {}
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DailyCapChipsRow(
    selectedCapMb: Int,
    onSelect: (Int) -> Unit,
) {
    val unlimitedLabel = stringResource(R.string.sentry_ntfy_cap_unlimited)
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SentryNtfyStore.DAILY_CAP_OPTIONS_MB.forEach { mb ->
            val label = if (mb == 0) unlimitedLabel else "$mb MB"
            SelectableChip(
                label = label,
                active = mb == selectedCapMb,
                modifier = Modifier.padding(vertical = 1.dp),
                onClick = { onSelect(mb) },
            )
        }
    }
}

@Composable
private fun SelectableChip(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier
            .clip(shape)
            .background(if (active) Brand.tint(Brand.accent) else Brand.surface2)
            .border(1.dp, if (active) Brand.accent else Color.Transparent, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (active) Brand.accent else Brand.muted,
            maxLines = 1,
        )
    }
}

@Composable
private fun SentryEventTile(
    store: SentryNtfyStore,
    event: SentryNtfyEvent,
    onLoadPhoto: () -> Unit,
    onExpandPhoto: () -> Unit,
) {
    val timeStr = remember(event.timeSec) {
        SimpleDateFormat("MMM d, HH:mm:ss", Locale.getDefault()).format(Date(event.timeSec * 1000L))
    }
    val downloadingIds by store.downloadingEventIds.collectAsState()
    val downloadStatuses by store.eventDownloadStatus.collectAsState()
    val downloadErrors by store.eventDownloadErrors.collectAsState()
    val isDownloading = event.id in downloadingIds
    val statusText = downloadStatuses[event.id]
    val errorText = downloadErrors[event.id]

    var bmp by remember(event.id, event.localFileName) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(event.id, event.localFileName, event.attachmentBytes) {
        bmp = withContext(Dispatchers.IO) {
            event.localFileName
                ?.let { store.photoFile(it) }
                ?.takeIf { it.exists() && it.length() > 0L }
                ?.let { f -> decodeSampledBitmap(f.absolutePath, maxDimPx = 960) }
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (event.isAlarm) Brand.tint(Brand.crit) else Brand.surface2)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val prefix = when {
                event.isAlarm -> "🚨 "
                event.isManualSnapshot -> "📸 "
                else -> ""
            }
            Text(
                prefix + event.title,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (event.isAlarm) Brand.crit else Brand.text,
                modifier = Modifier.weight(1f),
            )
            Text(timeStr, fontSize = 11.sp, color = Brand.muted)
        }
        val displayMessage = remember(event.message) { stripLeadingEventTimestamp(event.message) }
        if (displayMessage.isNotBlank()) {
            Text(displayMessage, fontSize = 12.sp, color = Brand.muted)
        }
        when {
            bmp != null -> {
                Image(
                    bitmap = bmp!!,
                    contentDescription = event.title,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(160.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onExpandPhoto),
                    contentScale = ContentScale.Crop,
                )
            }
            event.isNoPhoto && !event.hasRemotePhoto -> {
                Text(
                    text = stringResource(R.string.sentry_ntfy_text_only_badge),
                    fontSize = 11.sp,
                    color = Brand.muted,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Brand.surface)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
            event.hasRemotePhoto -> {
                val ageHours = ((System.currentTimeMillis() / 1000L) - event.timeSec) / 3600L
                val label = when {
                    isDownloading -> statusText ?: stringResource(R.string.sentry_ntfy_dl_downloading)
                    ageHours >= 3L -> stringResource(R.string.sentry_ntfy_action_load_usb)
                    else -> {
                        val kb = ((event.attachmentBytes ?: 95_000L) + 1023L) / 1024L
                        stringResource(R.string.sentry_ntfy_action_load_photo, kb)
                    }
                }
                if (!errorText.isNullOrBlank() && !isDownloading) {
                    Text(
                        text = errorText,
                        fontSize = 11.sp,
                        color = Brand.energy,
                    )
                }
                GhostButton(
                    text = label,
                    modifier = Modifier.fillMaxWidth(),
                    tint = if (isDownloading) Brand.muted else Brand.accent,
                    onClick = {
                        if (!isDownloading) {
                            onLoadPhoto()
                        }
                    },
                )
            }
        }
    }
}

private val LEADING_TS_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2}\\s*(?:[·\\-|,]\\s*)?")

/** Strips a redundant leading `YYYY-MM-DD HH:MM:SS · ` timestamp already shown in the card header. */
internal fun stripLeadingEventTimestamp(raw: String): String {
    val cleaned = LEADING_TS_REGEX.replaceFirst(raw.trim(), "").trim()
    return cleaned
}

@Composable
private fun AutoPruneDaysChipsRow(
    selectedDays: Int,
    onSelect: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(R.string.sentry_ntfy_auto_prune_title),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = Brand.muted,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SentryNtfyStore.AUTO_PRUNE_OPTIONS_DAYS.forEach { days ->
                val active = selectedDays == days
                val shape = RoundedCornerShape(10.dp)
                val label = if (days <= 0) {
                    stringResource(R.string.sentry_ntfy_auto_prune_off)
                } else {
                    stringResource(R.string.sentry_ntfy_auto_prune_days_fmt, days)
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(shape)
                        .background(if (active) Brand.tint(Brand.accent) else Brand.surface2)
                        .border(
                            width = if (active) 1.2.dp else 0.7.dp,
                            color = if (active) Brand.accent else Brand.cardBorder,
                            shape = shape,
                        )
                        .clickable { onSelect(days) }
                        .padding(vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        fontSize = 11.5.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        color = if (active) Brand.accent else Brand.text,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private fun decodeSampledBitmap(path: String, maxDimPx: Int): ImageBitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    var sample = 1
    val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
    while (maxSide > 0 && (maxSide / sample) > maxDimPx) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
}.getOrNull()

