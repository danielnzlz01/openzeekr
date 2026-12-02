package com.openzeekr.app.updater

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.openzeekr.app.R
import com.openzeekr.app.ui.theme.Brand
import java.util.Locale

/**
 * Drop-in Compose overlay that hosts the in-app APK download/install dialog.
 * Mounted with a single call in `AppRoot.kt` so upstream merges stay conflict-free.
 */
@Composable
fun InAppUpdateHost() {
    val state by InAppUpdater.state.collectAsState()
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // Auto-resume installation as soon as the user returns from "Allow from this source".
    DisposableEffect(lifecycleOwner, ctx) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                InAppUpdater.onHostResumed(ctx)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    when (val s = state) {
        is InAppUpdater.State.Idle -> Unit

        is InAppUpdater.State.Resolving -> {
            AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(R.string.updater_title, s.rel.version)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.updater_resolving), color = Brand.muted, fontSize = 13.sp)
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = { InAppUpdater.cancel() }) {
                        Text(stringResource(R.string.updater_cancel))
                    }
                },
            )
        }

        is InAppUpdater.State.Downloading -> {
            val fraction = if (s.totalBytes > 0L) {
                (s.downloadedBytes.toFloat() / s.totalBytes.toFloat()).coerceIn(0f, 1f)
            } else null
            val progressText = if (s.totalBytes > 0L) {
                val doneMb = s.downloadedBytes / (1024f * 1024f)
                val totalMb = s.totalBytes / (1024f * 1024f)
                val pct = ((s.downloadedBytes * 100L) / s.totalBytes).coerceIn(0L, 100L).toInt()
                stringResource(
                    R.string.updater_downloading_progress,
                    String.format(Locale.US, "%.1f", doneMb),
                    String.format(Locale.US, "%.1f", totalMb),
                    pct,
                )
            } else {
                val doneMb = s.downloadedBytes / (1024f * 1024f)
                stringResource(
                    R.string.updater_downloading_unknown,
                    String.format(Locale.US, "%.1f", doneMb),
                )
            }
            AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(R.string.updater_title, s.rel.version)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(progressText, color = Brand.muted, fontSize = 13.sp)
                        if (fraction != null) {
                            LinearProgressIndicator(
                                progress = { fraction },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = { InAppUpdater.cancel() }) {
                        Text(stringResource(R.string.updater_cancel))
                    }
                },
            )
        }

        is InAppUpdater.State.Verifying -> {
            AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(R.string.updater_title, s.rel.version)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.updater_verifying), color = Brand.muted, fontSize = 13.sp)
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                },
                confirmButton = {},
            )
        }

        is InAppUpdater.State.PermissionRequired -> {
            AlertDialog(
                onDismissRequest = { InAppUpdater.dismiss() },
                title = { Text(stringResource(R.string.updater_permission_title)) },
                text = {
                    Text(
                        stringResource(R.string.updater_permission_body),
                        color = Brand.muted,
                        fontSize = 13.sp,
                    )
                },
                confirmButton = {
                    TextButton(onClick = { InAppUpdater.openInstallPermissionSettings(ctx) }) {
                        Text(stringResource(R.string.updater_open_settings))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { InAppUpdater.dismiss() }) {
                        Text(stringResource(R.string.updater_cancel))
                    }
                },
            )
        }

        is InAppUpdater.State.ReadyToInstall -> {
            AlertDialog(
                onDismissRequest = { InAppUpdater.dismiss() },
                title = { Text(stringResource(R.string.updater_ready_title, s.rel.version)) },
                text = {
                    Text(
                        stringResource(R.string.updater_ready_body),
                        color = Brand.muted,
                        fontSize = 13.sp,
                    )
                },
                confirmButton = {
                    TextButton(onClick = { InAppUpdater.installDownloaded(ctx) }) {
                        Text(stringResource(R.string.updater_install_now))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { InAppUpdater.dismiss() }) {
                        Text(stringResource(R.string.updater_close))
                    }
                },
            )
        }

        is InAppUpdater.State.Error -> {
            AlertDialog(
                onDismissRequest = { InAppUpdater.dismiss() },
                title = { Text(stringResource(R.string.updater_error_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(s.message, color = Brand.muted, fontSize = 13.sp)
                        Text(
                            stringResource(R.string.updater_error_hint),
                            color = Brand.faint,
                            fontSize = 12.sp,
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { InAppUpdater.startDownload(ctx, s.rel) }) {
                        Text(stringResource(R.string.updater_retry))
                    }
                },
                dismissButton = {
                    TextButton(onClick = {
                        InAppUpdater.openInBrowser(ctx, s.rel.url)
                        InAppUpdater.dismiss()
                    }) {
                        Text(stringResource(R.string.updater_open_github))
                    }
                },
            )
        }
    }
}
