package com.openzeekr.app.backup

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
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
import com.openzeekr.app.R
import com.openzeekr.app.ui.CockpitCard
import com.openzeekr.app.ui.SectionHeader
import com.openzeekr.app.ui.StudioButton
import com.openzeekr.app.ui.StudioButtonStyle
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.StudioCardTitle
import com.openzeekr.app.ui.StudioPill
import com.openzeekr.app.ui.StudioSwitchRow
import com.openzeekr.app.ui.brandSwitchColors
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Automatic Daily Google Drive Backup & Restore card (Studio & Classic) using Android SAF
 * (`ACTION_CREATE_DOCUMENT` + `ACTION_OPEN_DOCUMENT`) so sideloaded APKs sync directly into
 * Google Drive with zero Google Cloud OAuth friction.
 */
@Composable
fun DriveBackupSection(
    onFeedback: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(ctx) { BackupStore.get(ctx) }
    val state by store.state.collectAsState()
    var busy by remember { mutableStateOf(false) }

    val createLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            ctx.contentResolver.takePersistableUriPermission(uri, flags)
        }
        val name = BackupWorker.resolveDisplayName(ctx, uri)
        store.update { it.copy(uriString = uri.toString(), displayName = name) }
        BackupWorker.syncSchedule(ctx)
        busy = true
        scope.launch {
            val res = BackupWorker.runBackupNow(ctx)
            busy = false
            if (res.ok) {
                val kb = ((res.bytes + 1023) / 1024).coerceAtLeast(1)
                onFeedback(ctx.getString(R.string.backup_saved_ok_fmt, name, kb))
            } else {
                onFeedback(ctx.getString(R.string.backup_failed_fmt, res.error))
            }
        }
    }

    val restoreLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val res = BackupWorker.restoreFromUri(ctx, uri)
            busy = false
            if (res.ok) {
                onFeedback(ctx.getString(R.string.backup_restore_ok_fmt, res.restoredSections))
            } else {
                onFeedback(ctx.getString(R.string.backup_restore_failed_fmt, res.error))
            }
        }
    }

    fun triggerBackupNow() {
        if (busy || !state.hasTarget) return
        busy = true
        scope.launch {
            val res = BackupWorker.runBackupNow(ctx)
            busy = false
            if (res.ok) {
                val kb = ((res.bytes + 1023) / 1024).coerceAtLeast(1)
                onFeedback(ctx.getString(R.string.backup_saved_ok_fmt, state.displayName.ifBlank { BackupSerializer.DEFAULT_FILE_NAME }, kb))
            } else {
                onFeedback(ctx.getString(R.string.backup_failed_fmt, res.error))
            }
        }
    }

    val statusBadge = when {
        busy -> stringResource(R.string.backup_pill_working)
        state.lastBackupAtMs > 0L && state.lastBackupOk -> {
            val ts = SimpleDateFormat("MMM d · HH:mm", Locale.getDefault()).format(Date(state.lastBackupAtMs))
            stringResource(R.string.backup_pill_ok_fmt, ts)
        }
        state.lastBackupAtMs > 0L && !state.lastBackupOk -> stringResource(R.string.backup_pill_error)
        state.hasTarget -> stringResource(R.string.backup_pill_ready)
        else -> stringResource(R.string.backup_pill_not_set)
    }
    val badgeColor = when {
        busy -> Brand.accent
        state.lastBackupAtMs > 0L && state.lastBackupOk -> Brand.good
        state.lastBackupAtMs > 0L && !state.lastBackupOk -> Brand.crit
        else -> Brand.muted
    }

    val fileName = state.displayName.ifBlank { BackupSerializer.DEFAULT_FILE_NAME }
    val backupDrawerSummary = if (state.hasTarget) {
        stringResource(
            R.string.backup_drawer_summary_set_fmt,
            fileName,
            stringResource(if (state.autoDailyEnabled) R.string.telemetry_on else R.string.telemetry_off),
        )
    } else {
        stringResource(R.string.backup_drawer_summary_unset)
    }

    val body: @Composable () -> Unit = {
        if (state.hasTarget) {
            if (state.lastBackupAtMs > 0L && !state.lastBackupOk && state.lastStatusText.isNotBlank()) {
                Text(
                    text = state.lastStatusText,
                    fontSize = 11.5.sp,
                    color = Brand.crit,
                )
            }
            if (Brand.isStudio) {
                StudioButton(
                    text = stringResource(R.string.backup_now_btn),
                    modifier = Modifier.fillMaxWidth(),
                    busy = busy,
                    onClick = ::triggerBackupNow,
                )
            } else {
                OutlinedButton(
                    onClick = ::triggerBackupNow,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.backup_now_btn))
                }
            }
        }

        com.openzeekr.app.ui.PersistentCollapsibleDrawer(
            storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_SETTINGS_DRIVE_BACKUP,
            title = stringResource(R.string.backup_drawer_title),
            summary = backupDrawerSummary,
            defaultExpanded = !state.hasTarget,
            summaryColor = if (state.hasTarget) Brand.good else Brand.energy,
        ) {
            Text(
                text = stringResource(R.string.backup_desc),
                fontSize = 12.sp,
                color = Brand.muted,
            )
            if (state.hasTarget) {
                val sizeNote = if (state.lastBackupBytes > 0) " (${((state.lastBackupBytes + 1023) / 1024).coerceAtLeast(1)} KB)" else ""
                Text(
                    text = stringResource(R.string.backup_file_fmt, fileName + sizeNote),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = Brand.text,
                )
                if (Brand.isStudio) {
                    StudioSwitchRow(
                        title = stringResource(R.string.backup_auto_daily_title),
                        checked = state.autoDailyEnabled,
                        subtitle = stringResource(R.string.backup_auto_daily_sub),
                        onCheckedChange = { on ->
                            store.update { it.copy(autoDailyEnabled = on) }
                            BackupWorker.syncSchedule(ctx)
                        },
                    )
                } else {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.backup_auto_daily_title), fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text(stringResource(R.string.backup_auto_daily_sub), fontSize = 11.sp, color = Brand.muted)
                        }
                        Switch(
                            checked = state.autoDailyEnabled,
                            onCheckedChange = { on ->
                                store.update { it.copy(autoDailyEnabled = on) }
                                BackupWorker.syncSchedule(ctx)
                            },
                            colors = brandSwitchColors(),
                        )
                    }
                }
            }

            if (Brand.isStudio) {
                StudioButton(
                    text = stringResource(if (state.hasTarget) R.string.backup_change_file_btn else R.string.backup_choose_file_btn),
                    modifier = Modifier.fillMaxWidth(),
                    style = if (state.hasTarget) StudioButtonStyle.Tonal else StudioButtonStyle.Primary,
                    busy = busy && !state.hasTarget,
                    enabled = !busy,
                    onClick = { createLauncher.launch(BackupSerializer.DEFAULT_FILE_NAME) },
                )
                StudioButton(
                    text = stringResource(R.string.backup_restore_btn),
                    modifier = Modifier.fillMaxWidth(),
                    style = StudioButtonStyle.Outline,
                    enabled = !busy,
                    onClick = { restoreLauncher.launch(arrayOf("application/json", "*/*")) },
                )
            } else {
                OutlinedButton(
                    onClick = { createLauncher.launch(BackupSerializer.DEFAULT_FILE_NAME) },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(if (state.hasTarget) R.string.backup_change_file_btn else R.string.backup_choose_file_btn))
                }
                OutlinedButton(
                    onClick = { restoreLauncher.launch(arrayOf("application/json", "*/*")) },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.backup_restore_btn))
                }
            }
        }
    }

    if (Brand.isStudio) {
        StudioCard(modifier) {
            StudioCardTitle(stringResource(R.string.backup_title)) {
                StudioPill(statusBadge, badgeColor)
            }
            body()
        }
    } else {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionHeader(stringResource(R.string.backup_title))
                Text(statusBadge, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = badgeColor)
            }
            CockpitCard {
                body()
            }
        }
    }
}
