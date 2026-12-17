package com.openzeekr.app.aahacks

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.ui.CockpitCard
import com.openzeekr.app.ui.GhostButton
import com.openzeekr.app.ui.SectionHeader
import com.openzeekr.app.ui.StudioButton
import com.openzeekr.app.ui.StudioButtonStyle
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.StudioCardTitle
import com.openzeekr.app.ui.StudioPill
import com.openzeekr.app.ui.theme.Brand
import io.aawireless.wirelessaamanipulator.helpers.GearheadSettings
import io.aawireless.wirelessaamanipulator.status.AaDiagLog
import io.aawireless.wirelessaamanipulator.status.AppStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Dual-theme (Studio & Classic) live Android Auto & Car Diagnostic Log card.
 * Displays timestamped BT ACL/RFCOMM, car Wi-Fi, TCP projection, Gearhead DHU 5277 / 6288,
 * Car TLS, SDR, Windshield AR-HUD, and 1-tap Car HVAC (`IHvac SEAT/VENT`) probe logs with
 * Copy, Share, and Clear actions.
 */
@Composable
fun AaDiagLogSection(
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var lines by remember { mutableStateOf(AaDiagLog.snapshot()) }
    var expanded by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var probingHvac by remember { mutableStateOf(false) }
    var fetchingCarDiag by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        val listener = AaDiagLog.Listener {
            lines = AaDiagLog.snapshot()
        }
        AaDiagLog.addListener(listener)
        lines = AaDiagLog.snapshot()
        onDispose { AaDiagLog.removeListener(listener) }
    }

    fun buildExportText(): String {
        val ghVer = GearheadSettings.getVersionName(ctx) ?: "not-installed"
        val mode = if (GearheadSettings.needsHeadUnitServer(ctx)) "DHU-5277" else "Legacy-6288"
        val cert = AppStatus.getCertSource().name + " (" + AppStatus.getCertDetail().orEmpty().replace('\n', ' ') + ")"
        val stage = AppStatus.getConnectionStage().orEmpty()
        val body = AaDiagLog.dumpText().ifEmpty { "(no events yet)" }
        return buildString {
            appendLine("=== OpenZeekr AA Diagnostic Log ===")
            appendLine("Gearhead: $ghVer ($mode)")
            appendLine("Cert: $cert")
            appendLine("Stage: $stage")
            appendLine("---")
            append(body)
        }
    }

    fun copyLog() {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("OpenZeekr AA Log", buildExportText()))
        feedback = ctx.getString(R.string.aa_diag_copied)
    }

    fun shareLog() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "OpenZeekr AA Diagnostic Log")
            putExtra(Intent.EXTRA_TEXT, buildExportText())
        }
        runCatching {
            ctx.startActivity(Intent.createChooser(intent, ctx.getString(R.string.aa_diag_share_btn)))
        }
    }

    fun fetchCarHvacProbe() {
        if (probingHvac) return
        val ntfyCfg = SentryNtfyStore.get(ctx).current()
        if (!SentryNtfyStore.isValidTopic(ntfyCfg.topic)) {
            feedback = ctx.getString(R.string.aa_diag_car_hvac_no_topic)
            return
        }
        probingHvac = true
        feedback = ctx.getString(R.string.aa_diag_car_hvac_loading)
        scope.launch(Dispatchers.IO) {
            CarBtBridgeClient.resetFailureCooldown()
            var transport = "BT"
            var result = CarBtBridgeClient.requestHvacProbe(ctx, ntfyCfg.topic)
            if (result.isNullOrBlank()) {
                transport = "ntfy"
                result = SentryNtfyClient.requestHvacProbe(
                    serverUrl = ntfyCfg.serverUrl,
                    topic = ntfyCfg.topic,
                )
            }
            if (!result.isNullOrBlank()) {
                AaDiagLog.log("CarHVAC", "=== Car HVAC Probe ($transport) ===")
                result.lineSequence().forEach { line ->
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        AaDiagLog.log("CarHVAC", trimmed)
                    }
                }
                expanded = true
                feedback = ctx.getString(R.string.aa_diag_car_hvac_ok_fmt, transport)
            } else {
                feedback = ctx.getString(R.string.aa_diag_car_hvac_fail)
            }
            probingHvac = false
        }
    }

    fun fetchCarDiagnosticsJsonBt() {
        if (fetchingCarDiag) return
        val ntfyCfg = SentryNtfyStore.get(ctx).current()
        if (!SentryNtfyStore.isValidTopic(ntfyCfg.topic)) {
            feedback = ctx.getString(R.string.aa_diag_car_hvac_no_topic)
            return
        }
        if (!CarBtBridgeClient.isCarBtLinkActive(ctx)) {
            feedback = ctx.getString(R.string.aa_diag_car_diag_bt_disconnected)
            return
        }
        fetchingCarDiag = true
        feedback = ctx.getString(R.string.aa_diag_car_diag_bt_loading)
        scope.launch(Dispatchers.IO) {
            CarBtBridgeClient.resetFailureCooldown()
            val result = CarBtBridgeClient.requestDiagnosticsJson(ctx, ntfyCfg.topic)
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                if (result != null) {
                    val kb = (result.jsonBytes.size / 1024).coerceAtLeast(1)
                    AaDiagLog.log("CarDiag", "Fetched ${result.fileName} ($kb KB) over BT RFCOMM")
                    feedback = com.openzeekr.app.ui.saveAndShareCarDiagnosticsJson(
                        ctx,
                        result.fileName,
                        result.jsonBytes,
                    )
                } else {
                    val detail = CarBtBridgeClient.lastErrorDetail().takeIf { it.isNotBlank() }
                    AaDiagLog.log("CarDiag", "BT diagnostics fetch failed: ${detail ?: "unknown"}")
                    feedback = if (detail != null) {
                        "${ctx.getString(R.string.aa_diag_car_diag_bt_fail)} ($detail)"
                    } else {
                        ctx.getString(R.string.aa_diag_car_diag_bt_fail)
                    }
                }
                fetchingCarDiag = false
            }
        }
    }

    val visibleLines = if (expanded) lines else lines.takeLast(10)
    val content: @Composable () -> Unit = {
        val ghVer = remember(ctx) { GearheadSettings.getVersionName(ctx) ?: "—" }
        val mode = remember(ctx) { if (GearheadSettings.needsHeadUnitServer(ctx)) "DHU 5277" else "Legacy 6288" }
        Text(
            text = stringResource(R.string.aa_diag_env_fmt, ghVer, mode, AppStatus.getCertSource().name),
            fontSize = 11.5.sp,
            color = Brand.muted,
        )

        val diagDrawerSummary = if (lines.isEmpty()) {
            stringResource(R.string.aa_diag_drawer_summary_empty)
        } else {
            stringResource(R.string.aa_diag_drawer_summary_fmt, lines.size)
        }
        com.openzeekr.app.ui.PersistentCollapsibleDrawer(
            storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_AA_DIAG_LOG,
            title = stringResource(R.string.aa_diag_drawer_title),
            summary = diagDrawerSummary,
            defaultExpanded = false,
            summaryColor = if (lines.isEmpty()) Brand.muted else Brand.accent,
        ) {
            val logShape = RoundedCornerShape(10.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 84.dp, max = if (expanded) 340.dp else 160.dp)
                    .clip(logShape)
                    .background(Brand.surface2)
                    .border(0.7.dp, Brand.cardBorder, logShape)
                    .padding(10.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = if (visibleLines.isEmpty()) {
                        stringResource(R.string.aa_diag_empty)
                    } else {
                        visibleLines.joinToString("\n")
                    },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    lineHeight = 14.sp,
                    color = Brand.text,
                )
            }

            if (Brand.isStudio) {
                StudioButton(
                    text = stringResource(
                        if (probingHvac) R.string.aa_diag_car_hvac_loading else R.string.aa_diag_car_hvac_btn,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                    style = StudioButtonStyle.Tonal,
                    enabled = !probingHvac,
                    onClick = ::fetchCarHvacProbe,
                )
                StudioButton(
                    text = stringResource(
                        if (fetchingCarDiag) R.string.aa_diag_car_diag_bt_loading else R.string.aa_diag_car_diag_bt_btn,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                    style = StudioButtonStyle.Tonal,
                    enabled = !fetchingCarDiag,
                    onClick = ::fetchCarDiagnosticsJsonBt,
                )
            } else {
                GhostButton(
                    text = stringResource(
                        if (probingHvac) R.string.aa_diag_car_hvac_loading else R.string.aa_diag_car_hvac_btn,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                    tint = Brand.accent,
                    enabled = !probingHvac,
                    onClick = ::fetchCarHvacProbe,
                )
                GhostButton(
                    text = stringResource(
                        if (fetchingCarDiag) R.string.aa_diag_car_diag_bt_loading else R.string.aa_diag_car_diag_bt_btn,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                    tint = Brand.accent,
                    enabled = !fetchingCarDiag,
                    onClick = ::fetchCarDiagnosticsJsonBt,
                )
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (Brand.isStudio) {
                    StudioButton(
                        text = stringResource(R.string.aa_diag_copy_btn),
                        modifier = Modifier.weight(1f),
                        style = StudioButtonStyle.Tonal,
                        onClick = ::copyLog,
                    )
                    StudioButton(
                        text = stringResource(R.string.aa_diag_share_btn),
                        modifier = Modifier.weight(1f),
                        style = StudioButtonStyle.Outline,
                        onClick = ::shareLog,
                    )
                    StudioButton(
                        text = stringResource(if (expanded) R.string.aa_diag_less_btn else R.string.aa_diag_more_btn),
                        style = StudioButtonStyle.Outline,
                        onClick = { expanded = !expanded },
                    )
                    StudioButton(
                        text = stringResource(R.string.aa_diag_clear_btn),
                        style = StudioButtonStyle.Outline,
                        onClick = {
                            AaDiagLog.clear()
                            feedback = null
                        },
                    )
                } else {
                    GhostButton(
                        text = stringResource(R.string.aa_diag_copy_btn),
                        modifier = Modifier.weight(1f),
                        tint = Brand.accent,
                        onClick = ::copyLog,
                    )
                    GhostButton(
                        text = stringResource(R.string.aa_diag_share_btn),
                        modifier = Modifier.weight(1f),
                        onClick = ::shareLog,
                    )
                    GhostButton(
                        text = stringResource(if (expanded) R.string.aa_diag_less_btn else R.string.aa_diag_more_btn),
                        onClick = { expanded = !expanded },
                    )
                    GhostButton(
                        text = stringResource(R.string.aa_diag_clear_btn),
                        onClick = {
                            AaDiagLog.clear()
                            feedback = null
                        },
                    )
                }
            }

            feedback?.let { msg ->
                Text(text = msg, fontSize = 11.5.sp, color = Brand.good, fontWeight = FontWeight.Medium)
            }
        }
    }

    if (Brand.isStudio) {
        StudioCard(modifier) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    StudioCardTitle(
                        stringResource(R.string.aa_diag_header),
                        stringResource(R.string.aa_diag_header_sub),
                    )
                }
                StudioPill(text = "${lines.size}", color = if (lines.isEmpty()) Brand.muted else Brand.accent)
            }
            content()
        }
    } else {
        CockpitCard(modifier) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionHeader(stringResource(R.string.aa_diag_header))
                Text("${lines.size}", fontSize = 11.sp, color = Brand.accent, fontWeight = FontWeight.SemiBold)
            }
            Text(stringResource(R.string.aa_diag_header_sub), fontSize = 11.5.sp, color = Brand.muted)
            content()
        }
    }
}
