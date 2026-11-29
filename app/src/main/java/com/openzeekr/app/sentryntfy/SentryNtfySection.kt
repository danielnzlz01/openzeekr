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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoCamera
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
import com.openzeekr.app.ui.StudioTextField
import com.openzeekr.app.ui.brandSwitchColors
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Self-contained Security-tab card for the `zeekr-shortcut-car` -> `ntfy` Sentry Photo Bridge.
 * Supports both Studio and Classic looks with a 1-line hook in `SecurityScreen.kt`.
 */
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

    var topicDraft by remember(cfg.topic) { mutableStateOf(cfg.topic) }
    var serverDraft by remember(cfg.serverUrl) { mutableStateOf(cfg.serverUrl) }
    var expandedPhotoEvent by remember { mutableStateOf<SentryNtfyEvent?>(null) }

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
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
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
                StudioDivider()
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

                StudioDivider()
                Text(
                    stringResource(R.string.sentry_ntfy_mode_label),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.muted,
                )
                ModeChipsRow(
                    selected = cfg.photoMode,
                    onSelect = { m -> store.update { it.copy(photoMode = m) } },
                )

                if (cfg.photoMode != PhotoDownloadMode.ON_DEMAND_ONLY) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                stringResource(R.string.sentry_ntfy_burst_label, cfg.burstCooldownMin),
                                fontSize = 12.5.sp,
                                color = Brand.muted,
                            )
                            Text(
                                stringResource(R.string.sentry_ntfy_burst_budget_tag),
                                fontSize = 11.5.sp,
                                color = Brand.accent,
                            )
                        }
                        StudioSlider(
                            value = cfg.burstCooldownMin.toFloat(),
                            onValueChange = { v -> store.update { it.copy(burstCooldownMin = v.roundToInt()) } },
                            valueRange = SentryNtfyStore.MIN_BURST_COOLDOWN_MIN.toFloat()..SentryNtfyStore.MAX_BURST_COOLDOWN_MIN.toFloat(),
                            steps = 28,
                        )
                    }
                } else {
                    StudioNote(stringResource(R.string.sentry_ntfy_ondemand_note), icon = Icons.Outlined.PhotoCamera)
                }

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
                    if (cfg.events.isNotEmpty()) {
                        StudioButton(
                            text = stringResource(R.string.sentry_ntfy_clear),
                            modifier = Modifier.weight(1f),
                            style = StudioButtonStyle.Tonal,
                            onClick = { store.clearEvents() },
                        )
                    }
                }

                if (cfg.events.isNotEmpty()) {
                    StudioDivider()
                    Text(
                        stringResource(R.string.sentry_ntfy_recent_header, cfg.events.size),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Brand.text,
                    )
                    cfg.events.take(5).forEach { ev ->
                        SentryEventTile(
                            store = store,
                            event = ev,
                            onLoadPhoto = {
                                SentryNtfyWorker.enqueueDownloadOne(ctx, ev.id)
                                snackbar(ctx.getString(R.string.sentry_ntfy_loading_photo_toast))
                            },
                            onExpandPhoto = { expandedPhotoEvent = ev },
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
                    ModeChipsRow(
                        selected = cfg.photoMode,
                        onSelect = { m -> store.update { it.copy(photoMode = m) } },
                    )
                    if (cfg.photoMode != PhotoDownloadMode.ON_DEMAND_ONLY) {
                        Text(
                            stringResource(R.string.sentry_ntfy_burst_label, cfg.burstCooldownMin),
                            fontSize = 12.sp,
                            color = Brand.muted,
                        )
                        Slider(
                            value = cfg.burstCooldownMin.toFloat(),
                            onValueChange = { v -> store.update { it.copy(burstCooldownMin = v.roundToInt()) } },
                            valueRange = SentryNtfyStore.MIN_BURST_COOLDOWN_MIN.toFloat()..SentryNtfyStore.MAX_BURST_COOLDOWN_MIN.toFloat(),
                            steps = 28,
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GhostButton(stringResource(R.string.sentry_ntfy_check_now), Modifier.weight(1f)) {
                            if (cfg.isConfigured) {
                                SentryNtfyWorker.enqueueManualPoll(ctx)
                                snackbar(ctx.getString(R.string.sentry_ntfy_checking_toast))
                            }
                        }
                        if (cfg.events.isNotEmpty()) {
                            GhostButton(stringResource(R.string.sentry_ntfy_clear), Modifier.weight(1f)) {
                                store.clearEvents()
                            }
                        }
                    }
                    cfg.events.take(5).forEach { ev ->
                        SentryEventTile(
                            store = store,
                            event = ev,
                            onLoadPhoto = {
                                SentryNtfyWorker.enqueueDownloadOne(ctx, ev.id)
                                snackbar(ctx.getString(R.string.sentry_ntfy_loading_photo_toast))
                            },
                            onExpandPhoto = { expandedPhotoEvent = ev },
                        )
                    }
                }
            }
        }
    }

    expandedPhotoEvent?.let { ev ->
        val bmp = remember(ev.localFileName) {
            ev.localFileName
                ?.let { store.photoFile(it) }
                ?.takeIf { it.exists() }
                ?.let { f -> runCatching { BitmapFactory.decodeFile(f.absolutePath)?.asImageBitmap() }.getOrNull() }
        }
        AlertDialog(
            onDismissRequest = { expandedPhotoEvent = null },
            title = { Text(ev.title, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = ev.title,
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)),
                            contentScale = ContentScale.FillWidth,
                        )
                    }
                    if (ev.message.isNotBlank()) Text(ev.message, fontSize = 12.5.sp, color = Brand.muted)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    expandedPhotoEvent = null
                    scope.launch {
                        when (val r = deps.control.send(Command.FLASH_HORN)) {
                            is CallResult.Ok -> snackbar(ctx.getString(R.string.sentry_ntfy_flash_sent_toast))
                            is CallResult.Err -> snackbar(r.message)
                        }
                    }
                }) {
                    Text(stringResource(R.string.sentry_ntfy_action_flash_horn), color = Brand.energy)
                }
            },
            dismissButton = {
                TextButton(onClick = { expandedPhotoEvent = null }) {
                    Text(stringResource(R.string.sched_cancel))
                }
            },
        )
    }
}

@Composable
private fun ModeChipsRow(
    selected: PhotoDownloadMode,
    onSelect: (PhotoDownloadMode) -> Unit,
) {
    val options = listOf(
        PhotoDownloadMode.FIRST_IN_BURST to stringResource(R.string.sentry_ntfy_mode_burst),
        PhotoDownloadMode.ON_DEMAND_ONLY to stringResource(R.string.sentry_ntfy_mode_ondemand),
        PhotoDownloadMode.WIFI_ONLY to stringResource(R.string.sentry_ntfy_mode_wifi),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { (mode, label) ->
            val active = mode == selected
            val shape = RoundedCornerShape(12.dp)
            Box(
                Modifier
                    .weight(1f)
                    .clip(shape)
                    .background(if (active) Brand.tint(Brand.accent) else Brand.surface2)
                    .border(1.dp, if (active) Brand.accent else Color.Transparent, shape)
                    .clickable { onSelect(mode) }
                    .padding(horizontal = 6.dp, vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (active) Brand.accent else Brand.muted,
                    maxLines = 1,
                )
            }
        }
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
    val bmp = remember(event.localFileName) {
        event.localFileName
            ?.let { store.photoFile(it) }
            ?.takeIf { it.exists() }
            ?.let { f -> runCatching { BitmapFactory.decodeFile(f.absolutePath)?.asImageBitmap() }.getOrNull() }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Brand.surface2)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(event.title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Brand.text, modifier = Modifier.weight(1f))
            Text(timeStr, fontSize = 11.sp, color = Brand.muted)
        }
        if (event.message.isNotBlank()) {
            Text(event.message, fontSize = 12.sp, color = Brand.muted)
        }
        when {
            bmp != null -> {
                Image(
                    bitmap = bmp,
                    contentDescription = event.title,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(160.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onExpandPhoto),
                    contentScale = ContentScale.Crop,
                )
            }
            event.hasRemotePhoto -> {
                val kb = ((event.attachmentBytes ?: 95_000L) + 1023L) / 1024L
                GhostButton(
                    text = stringResource(R.string.sentry_ntfy_action_load_photo, kb),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onLoadPhoto,
                )
            }
        }
    }
}
