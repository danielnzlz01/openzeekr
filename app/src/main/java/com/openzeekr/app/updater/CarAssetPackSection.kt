package com.openzeekr.app.updater

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.R
import com.openzeekr.app.ui.theme.Brand
import java.util.Locale

/**
 * Modular Settings -> Appearance block for downloading or importing OpenZeekr's animated 3D hero
 * car pack once onto the device (`filesDir/cars/`). Mounted with a 1-line call in `SettingsScreen.kt`.
 */
@Composable
fun CarAssetPackSection(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val state by CarAssetPack.state.collectAsState()
    val rev by CarAssetPack.revision.collectAsState()
    val info = remember(rev) { CarAssetPack.installedInfo(ctx) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            CarAssetPack.importFromUri(ctx, uri)
        }
    }

    val isBusyOrError = state !is CarAssetPack.State.Idle
    val mbStr = String.format(Locale.US, "%.1f", info.totalBytes / (1024f * 1024f))
    val summaryText = if (info.isInstalled) {
        val models = if (info.models.isNotEmpty()) info.models.joinToString(", ") else "—"
        stringResource(R.string.car_assets_drawer_summary_installed_fmt, models, mbStr)
    } else {
        stringResource(R.string.car_assets_not_installed)
    }

    com.openzeekr.app.ui.PersistentCollapsibleDrawer(
        storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_SETTINGS_CAR_ASSETS,
        title = stringResource(R.string.car_assets_title),
        summary = summaryText,
        defaultExpanded = !info.isInstalled || isBusyOrError,
        modifier = modifier.padding(top = 10.dp),
        summaryColor = if (info.isInstalled) Brand.good else Brand.energy,
    ) {
        val statusText = if (info.isInstalled) {
            val models = if (info.models.isNotEmpty()) info.models.joinToString(", ") else "—"
            val tag = info.tag.ifBlank { "local" }
            stringResource(R.string.car_assets_installed_fmt, models, mbStr, tag)
        } else {
            stringResource(R.string.car_assets_not_installed)
        }
        Text(text = statusText, color = Brand.muted, fontSize = 12.sp)

        when (val s = state) {
            is CarAssetPack.State.Idle -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { CarAssetPack.downloadFromUpstream(ctx) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            stringResource(
                                if (info.isInstalled) R.string.car_assets_redownload_btn
                                else R.string.car_assets_download_btn,
                            ),
                            fontSize = 12.5.sp,
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            picker.launch(
                                arrayOf(
                                    "application/vnd.android.package-archive",
                                    "application/zip",
                                    "application/octet-stream",
                                    "*/*",
                                ),
                            )
                        },
                    ) {
                        Text(stringResource(R.string.car_assets_import_btn), fontSize = 12.5.sp)
                    }
                }
                if (info.isInstalled) {
                    TextButton(onClick = { CarAssetPack.clearPack(ctx) }) {
                        Text(stringResource(R.string.car_assets_clear_btn), color = Brand.muted, fontSize = 12.sp)
                    }
                }
            }

            is CarAssetPack.State.Resolving -> {
                Text(stringResource(R.string.car_assets_resolving), color = Brand.accent, fontSize = 12.sp)
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                TextButton(onClick = { CarAssetPack.cancel() }) {
                    Text(stringResource(R.string.updater_cancel), fontSize = 12.sp)
                }
            }

            is CarAssetPack.State.Downloading -> {
                val fraction = if (s.totalBytes > 0L) {
                    (s.downloadedBytes.toFloat() / s.totalBytes.toFloat()).coerceIn(0f, 1f)
                } else null
                val msg = if (s.totalBytes > 0L) {
                    val done = String.format(Locale.US, "%.1f", s.downloadedBytes / (1024f * 1024f))
                    val total = String.format(Locale.US, "%.1f", s.totalBytes / (1024f * 1024f))
                    val pct = ((s.downloadedBytes * 100L) / s.totalBytes).coerceIn(0L, 100L).toInt()
                    stringResource(R.string.car_assets_downloading_fmt, s.tag, done, total, pct)
                } else {
                    val done = String.format(Locale.US, "%.1f", s.downloadedBytes / (1024f * 1024f))
                    stringResource(R.string.car_assets_downloading_unknown, s.tag, done)
                }
                Text(msg, color = Brand.accent, fontSize = 12.sp)
                if (fraction != null) {
                    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                TextButton(onClick = { CarAssetPack.cancel() }) {
                    Text(stringResource(R.string.updater_cancel), fontSize = 12.sp)
                }
            }

            is CarAssetPack.State.Extracting -> {
                Text(
                    stringResource(R.string.car_assets_extracting_fmt, s.extractedFiles),
                    color = Brand.accent,
                    fontSize = 12.sp,
                )
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            is CarAssetPack.State.Error -> {
                Text(s.message, color = Brand.crit, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { CarAssetPack.downloadFromUpstream(ctx) }) {
                        Text(stringResource(R.string.updater_retry), fontSize = 12.5.sp)
                    }
                    TextButton(onClick = { CarAssetPack.dismissError() }) {
                        Text(stringResource(R.string.updater_close), fontSize = 12.sp)
                    }
                }
            }
        }
    }
}
