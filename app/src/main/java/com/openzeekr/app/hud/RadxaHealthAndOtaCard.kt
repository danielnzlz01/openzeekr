package com.openzeekr.app.hud

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.R
import com.openzeekr.app.ui.CockpitCard
import com.openzeekr.app.ui.SectionHeader
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.StudioCardTitle
import com.openzeekr.app.ui.StudioDivider
import com.openzeekr.app.ui.StudioPill
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Live Radxa Zero 3W Wi-Fi bridge health & offline-friendly 2-button OTA card on the AR-HUD tab:
 *  - Button 1: Download latest `radxa-bt-hud-arm64` to phone (while online on 5G/home Wi-Fi).
 *  - Button 2: Verify & transfer saved update to `http://10.0.0.1:8765/ota` in the car and auto-delete.
 */
@Composable
internal fun RadxaHealthAndOtaCard(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var status by remember { mutableStateOf<RadxaBridgeClient.RadxaStatus?>(null) }
    var savedUpdate by remember { mutableStateOf(RadxaOtaManager.getSavedUpdate(ctx)) }
    var savedLogs by remember { mutableStateOf(RadxaBridgeClient.loadSavedLogsSnapshot(ctx)) }
    var busyAction by remember { mutableStateOf<String?>(null) }
    var outputMessage by remember { mutableStateOf("") }

    fun refreshStatus(showFailure: Boolean = false) {
        scope.launch {
            savedUpdate = RadxaOtaManager.getSavedUpdate(ctx)
            savedLogs = RadxaBridgeClient.loadSavedLogsSnapshot(ctx)
            val res = RadxaBridgeClient.fetchStatus(ctx)
            status = res.getOrNull()
            if (showFailure) {
                res.onSuccess { st ->
                    outputMessage = "Connected to Radxa v${st.version} (${st.gitSha}) at 10.0.0.1:8765."
                }.onFailure { err ->
                    outputMessage = "Radxa check failed: ${err.message ?: err.javaClass.simpleName}"
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshStatus(showFailure = false)
    }

    val online = status != null
    val pillLabel = if (online) {
        stringResource(R.string.whud_radxa_online)
    } else {
        stringResource(R.string.whud_radxa_offline)
    }
    val pillColor = if (online) Brand.accent else Brand.muted

    val content: @Composable () -> Unit = {
        val st = status
        val errorColor = androidx.compose.material3.MaterialTheme.colorScheme.error
        if (st != null) {
            val tempText = st.cpuTempC?.let { String.format(Locale.US, "%.1f°C", it) } ?: "—"
            val tempColor = when {
                (st.cpuTempC ?: 0.0) >= 80.0 -> errorColor
                (st.cpuTempC ?: 0.0) >= 70.0 -> Brand.energy
                else -> Brand.text
            }
            val uptimeText = formatUptime(st.uptimeSec)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Brand.surface2)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "v${st.version} (${st.gitSha}) · sha ${st.shortBinarySha}",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Brand.text,
                    )
                    Text(
                        text = "CPU $tempText",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = tempColor,
                    )
                }
                Text(
                    text = String.format(
                        Locale.US,
                        "BT: %s · %s @ %dk · %.1f fps · %d kbps · drops %d · up %s",
                        if (st.btConnected) "linked" else "idle",
                        st.mode.uppercase(Locale.US),
                        st.bitrateKbps,
                        st.fps,
                        st.kbps,
                        st.drops,
                        uptimeText,
                    ),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = Brand.muted,
                )
                if (st.lastOtaStatus.isNotBlank()) {
                    Text(
                        text = "Last OTA: ${st.lastOtaStatus}",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        color = if (st.lastOtaStatus.startsWith("rolled_back")) errorColor else Brand.muted,
                    )
                }
            }
        } else {
            Text(
                text = stringResource(R.string.whud_radxa_offline_hint),
                fontSize = 11.5.sp,
                color = Brand.muted,
            )
        }

        val saved = savedUpdate
        Text(
            text = if (saved != null) {
                stringResource(R.string.whud_radxa_saved_fmt, saved.releaseTag, saved.shortSha, saved.sizeMbText)
            } else {
                stringResource(R.string.whud_radxa_saved_none)
            },
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = if (saved != null) Brand.accent else Brand.muted,
        )

        val logsSnap = savedLogs
        if (logsSnap != null) {
            Text(
                text = stringResource(R.string.whud_radxa_logs_saved_fmt, logsSnap.lineCount),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                color = Brand.good,
            )
        }

        if (Brand.isStudio) StudioDivider()

        // Button 1: Download latest Radxa update to phone (for offline garage transfer later)
        OutlinedButton(
            onClick = {
                if (busyAction != null) return@OutlinedButton
                busyAction = "download"
                outputMessage = "Checking GitHub for latest Radxa build…"
                scope.launch {
                    val res = RadxaOtaManager.downloadLatestToPhone(ctx) { step ->
                        outputMessage = step
                    }
                    busyAction = null
                    savedUpdate = RadxaOtaManager.getSavedUpdate(ctx)
                    res.onSuccess { dl ->
                        outputMessage = if (dl.alreadyLatest) {
                            "Phone already has latest Radxa build (${dl.saved.shortSha} · ${dl.saved.sizeMbText})."
                        } else {
                            "Downloaded ${dl.saved.releaseName} (${dl.saved.shortSha} · ${dl.saved.sizeMbText}) to phone."
                        }
                    }.onFailure { err ->
                        outputMessage = "Download failed: ${err.message}"
                    }
                }
            },
            enabled = busyAction == null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                if (busyAction == "download") stringResource(R.string.whud_radxa_btn_downloading)
                else stringResource(R.string.whud_radxa_btn_download),
            )
        }

        // Button 2: Transfer saved update to Radxa over 5 GHz Wi-Fi (100% offline-safe) & auto-delete
        OutlinedButton(
            onClick = {
                if (busyAction != null) return@OutlinedButton
                busyAction = "transfer"
                outputMessage = "Preparing offline transfer to Radxa…"
                scope.launch {
                    val res = RadxaOtaManager.transferSavedToRadxa(ctx) { step ->
                        outputMessage = step
                    }
                    busyAction = null
                    savedUpdate = RadxaOtaManager.getSavedUpdate(ctx)
                    status = RadxaBridgeClient.fetchStatus(ctx).getOrNull()
                    res.onSuccess { tr ->
                        outputMessage = tr.message
                    }.onFailure { err ->
                        outputMessage = "Transfer failed: ${err.message}"
                    }
                }
            },
            enabled = busyAction == null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                if (busyAction == "transfer") stringResource(R.string.whud_radxa_btn_transferring)
                else stringResource(R.string.whud_radxa_btn_transfer),
            )
        }

        // Button 3: Pull Radxa logs & status to phone (auto-attached to next Debug Bundle upload)
        OutlinedButton(
            onClick = {
                if (busyAction != null) return@OutlinedButton
                busyAction = "pull_logs"
                outputMessage = "Pulling status & logs from Radxa (10.0.0.1:8765)…"
                scope.launch {
                    val res = RadxaBridgeClient.pullAndSaveLogsToPhone(ctx)
                    busyAction = null
                    savedLogs = RadxaBridgeClient.loadSavedLogsSnapshot(ctx)
                    res.onSuccess { snap ->
                        status = snap.status
                        outputMessage = "Saved Radxa logs (${snap.lineCount} lines, v${snap.status.version}) to phone — will attach automatically on next Upload Debug Bundle."
                    }.onFailure { err ->
                        outputMessage = "Pull logs failed: ${err.message}"
                    }
                }
            },
            enabled = busyAction == null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                if (busyAction == "pull_logs") stringResource(R.string.whud_radxa_btn_pulling_logs)
                else stringResource(R.string.whud_radxa_btn_pull_logs),
            )
        }

        // Quick manual refresh button for live temp/stats
        OutlinedButton(
            onClick = {
                if (busyAction != null) return@OutlinedButton
                refreshStatus(showFailure = true)
            },
            enabled = busyAction == null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.whud_radxa_refresh))
        }

        if (outputMessage.isNotBlank()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Brand.surface2)
                    .padding(10.dp),
            ) {
                Text(
                    text = outputMessage,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = Brand.muted,
                )
            }
        }
    }

    if (Brand.isStudio) {
        StudioCard(modifier = modifier) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                StudioCardTitle(stringResource(R.string.whud_radxa_device_title))
                StudioPill(text = pillLabel, color = pillColor)
            }
            content()
        }
    } else {
        CockpitCard(modifier = modifier) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                SectionHeader(stringResource(R.string.whud_radxa_device_title))
                StudioPill(text = pillLabel, color = pillColor)
            }
            content()
        }
    }
}

private fun formatUptime(sec: Long): String {
    if (sec < 60L) return "${sec}s"
    val mins = sec / 60L
    if (mins < 60L) return "${mins}m"
    val hrs = mins / 60L
    val remMins = mins % 60L
    return "${hrs}h${remMins}m"
}
