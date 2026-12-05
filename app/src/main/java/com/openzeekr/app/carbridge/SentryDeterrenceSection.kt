package com.openzeekr.app.carbridge

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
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
import com.openzeekr.app.ui.StudioDivider
import com.openzeekr.app.ui.StudioPill
import com.openzeekr.app.ui.StudioSwitchRow
import com.openzeekr.app.ui.brandSwitchColors
import com.openzeekr.app.ui.syncPillInfo
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Security-tab card for **Exterior Speaker & Sentry Auto-Deterrence** (synced to `zeekr-shortcut-car`)
 * plus the reusable [RemoteWarnDialog] (used here and inside Snapshot detail modals).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SentryDeterrenceSection(
    snackbar: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val bridgeStore = remember(ctx) { CarBridgeStore.get(ctx) }
    val bridge by bridgeStore.state.collectAsState()
    val ntfyCfg by remember(ctx) { SentryNtfyStore.get(ctx).state }.collectAsState()
    if (!ntfyCfg.isConfigured) return

    var showWarnDialog by remember { mutableStateOf(false) }

    fun updateAndSync(transform: (CarBridgeConfig) -> CarBridgeConfig) {
        bridgeStore.updateCarSetting(transform = transform)
        bridgeStore.recomputeDirtyState(ctx)
    }

    val (pillText, pillColor) = syncPillInfo(bridge)

    if (Brand.isStudio) {
        StudioCard(modifier) {
            StudioCardTitle(
                stringResource(R.string.deter_card_title),
                stringResource(R.string.deter_card_sub),
            ) {
                StudioPill(pillText, pillColor)
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.deter_lang_label), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Brand.text)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = bridge.voiceLang == "es",
                        onClick = { updateAndSync { it.copy(voiceLang = "es") } },
                        label = { Text(stringResource(R.string.deter_lang_es), fontSize = 12.sp) },
                    )
                    FilterChip(
                        selected = bridge.voiceLang == "en",
                        onClick = { updateAndSync { it.copy(voiceLang = "en") } },
                        label = { Text(stringResource(R.string.deter_lang_en), fontSize = 12.sp) },
                    )
                }
            }

            StudioDivider()
            StudioSwitchRow(
                title = stringResource(R.string.deter_on_alarm_title),
                checked = bridge.autoDeterOnAlarm,
                subtitle = stringResource(R.string.deter_on_alarm_sub),
                onCheckedChange = { on -> updateAndSync { it.copy(autoDeterOnAlarm = on) } },
            )
            StudioDivider()
            StudioSwitchRow(
                title = stringResource(R.string.deter_on_alert_title),
                checked = bridge.autoDeterOnAlert,
                subtitle = stringResource(R.string.deter_on_alert_sub),
                onCheckedChange = { on -> updateAndSync { it.copy(autoDeterOnAlert = on) } },
            )
            StudioDivider()
            StudioSwitchRow(
                title = stringResource(R.string.deter_chime_title),
                checked = bridge.deterChimeEnabled,
                onCheckedChange = { on -> updateAndSync { it.copy(deterChimeEnabled = on) } },
            )
            StudioSwitchRow(
                title = stringResource(R.string.deter_voice_title),
                checked = bridge.deterVoiceEnabled,
                onCheckedChange = { on -> updateAndSync { it.copy(deterVoiceEnabled = on) } },
            )
            StudioSwitchRow(
                title = stringResource(R.string.deter_lights_title),
                checked = bridge.deterLightsEnabled,
                onCheckedChange = { on -> updateAndSync { it.copy(deterLightsEnabled = on) } },
            )
            StudioButton(
                text = stringResource(R.string.deter_open_warn_btn),
                modifier = Modifier.fillMaxWidth(),
                style = StudioButtonStyle.Tonal,
                onClick = { showWarnDialog = true },
            )
        }
    } else {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeader(stringResource(R.string.deter_card_title))
            CockpitCard {
                Text(stringResource(R.string.deter_card_sub), fontSize = 12.sp, color = Brand.muted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = bridge.voiceLang == "es",
                        onClick = { updateAndSync { it.copy(voiceLang = "es") } },
                        label = { Text(stringResource(R.string.deter_lang_es), fontSize = 12.sp) },
                    )
                    FilterChip(
                        selected = bridge.voiceLang == "en",
                        onClick = { updateAndSync { it.copy(voiceLang = "en") } },
                        label = { Text(stringResource(R.string.deter_lang_en), fontSize = 12.sp) },
                    )
                }
                ClassicSwitchRow(
                    title = stringResource(R.string.deter_on_alarm_title),
                    subtitle = stringResource(R.string.deter_on_alarm_sub),
                    checked = bridge.autoDeterOnAlarm,
                    onCheckedChange = { on -> updateAndSync { it.copy(autoDeterOnAlarm = on) } },
                )
                ClassicSwitchRow(
                    title = stringResource(R.string.deter_on_alert_title),
                    subtitle = stringResource(R.string.deter_on_alert_sub),
                    checked = bridge.autoDeterOnAlert,
                    onCheckedChange = { on -> updateAndSync { it.copy(autoDeterOnAlert = on) } },
                )
                ClassicSwitchRow(
                    title = stringResource(R.string.deter_chime_title),
                    checked = bridge.deterChimeEnabled,
                    onCheckedChange = { on -> updateAndSync { it.copy(deterChimeEnabled = on) } },
                )
                ClassicSwitchRow(
                    title = stringResource(R.string.deter_voice_title),
                    checked = bridge.deterVoiceEnabled,
                    onCheckedChange = { on -> updateAndSync { it.copy(deterVoiceEnabled = on) } },
                )
                ClassicSwitchRow(
                    title = stringResource(R.string.deter_lights_title),
                    checked = bridge.deterLightsEnabled,
                    onCheckedChange = { on -> updateAndSync { it.copy(deterLightsEnabled = on) } },
                )
                GhostButton(
                    text = stringResource(R.string.deter_open_warn_btn),
                    modifier = Modifier.fillMaxWidth(),
                    tint = Brand.energy,
                    onClick = { showWarnDialog = true },
                )
            }
        }
    }

    if (showWarnDialog) {
        RemoteWarnDialog(
            onDismiss = { showWarnDialog = false },
            snackbar = snackbar,
        )
    }
}

@Composable
private fun ClassicSwitchRow(
    title: String,
    checked: Boolean,
    subtitle: String? = null,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
            if (subtitle != null) Text(subtitle, fontSize = 11.sp, color = Brand.muted)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, colors = brandSwitchColors(Brand.good))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RemoteWarnDialog(
    onDismiss: () -> Unit,
    snackbar: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val bridge by remember(ctx) { CarBridgeStore.get(ctx).state }.collectAsState()
    val ntfyCfg by remember(ctx) { SentryNtfyStore.get(ctx).state }.collectAsState()

    var customText by remember { mutableStateOf("") }
    var includeChime by remember { mutableStateOf(true) }
    var includeLights by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }

    fun sendPreset(preset: String) {
        if (busy || !ntfyCfg.isConfigured) return
        busy = true
        snackbar(ctx.getString(R.string.deter_warn_sending))
        scope.launch {
            val reqId = SentryNtfyClient.newRequestId()
            val chimeFlag = includeChime && preset != "chime"
            val btReply = CarBtBridgeClient.sendWarnPreset(
                context = ctx,
                topic = ntfyCfg.topic,
                preset = preset,
                lang = bridge.voiceLang,
                chime = chimeFlag,
                lights = includeLights,
                reqId = reqId,
            )
            if (btReply != null) {
                busy = false
                if (btReply.ok) {
                    snackbar(ctx.getString(R.string.deter_warn_confirmed))
                    onDismiss()
                } else {
                    snackbar(ctx.getString(R.string.deter_warn_failed, btReply.message))
                }
                return@launch
            }
            val pub = withContext(Dispatchers.IO) {
                SentryNtfyClient.publishWarnPreset(
                    serverUrl = ntfyCfg.serverUrl,
                    topic = ntfyCfg.topic,
                    preset = preset,
                    lang = bridge.voiceLang,
                    chime = chimeFlag,
                    lights = includeLights,
                    reqId = reqId,
                )
            }
            if (pub.isFailure) {
                busy = false
                snackbar(ctx.getString(R.string.deter_warn_failed, pub.exceptionOrNull()?.message ?: "network"))
                return@launch
            }
            val ack = withContext(Dispatchers.IO) {
                SentryNtfyClient.awaitWarnAck(ntfyCfg.serverUrl, ntfyCfg.topic, reqId, maxWaitMs = 9_000L)
            }
            busy = false
            when {
                ack == null -> snackbar(ctx.getString(R.string.deter_warn_queued))
                ack.ok -> {
                    snackbar(ctx.getString(R.string.deter_warn_confirmed))
                    onDismiss()
                }
                else -> snackbar(ctx.getString(R.string.deter_warn_failed, ack.message))
            }
        }
    }

    fun sendCustom() {
        val msg = customText.trim()
        if (busy || msg.isEmpty() || !ntfyCfg.isConfigured) return
        busy = true
        snackbar(ctx.getString(R.string.deter_warn_synthesizing))
        scope.launch {
            val wavRes = PhoneTtsWavSynthesizer.synthesizeToCompactWav(ctx, msg, bridge.voiceLang)
            if (wavRes.isFailure) {
                busy = false
                snackbar(ctx.getString(R.string.deter_warn_failed, wavRes.exceptionOrNull()?.message ?: "TTS"))
                return@launch
            }
            val wavBytes = wavRes.getOrThrow()
            snackbar(ctx.getString(R.string.deter_warn_sending))
            val reqId = SentryNtfyClient.newRequestId()
            val btReply = CarBtBridgeClient.sendWarnCustomAudio(
                context = ctx,
                topic = ntfyCfg.topic,
                wavBytes = wavBytes,
                chime = includeChime,
                lights = includeLights,
                reqId = reqId,
            )
            if (btReply != null) {
                busy = false
                if (btReply.ok) {
                    snackbar(ctx.getString(R.string.deter_warn_confirmed))
                    onDismiss()
                } else {
                    snackbar(ctx.getString(R.string.deter_warn_failed, btReply.message))
                }
                return@launch
            }
            val pub = withContext(Dispatchers.IO) {
                SentryNtfyClient.publishWarnCustomAudio(
                    serverUrl = ntfyCfg.serverUrl,
                    topic = ntfyCfg.topic,
                    wavBytes = wavBytes,
                    chime = includeChime,
                    lights = includeLights,
                    reqId = reqId,
                )
            }
            if (pub.isFailure) {
                busy = false
                snackbar(ctx.getString(R.string.deter_warn_failed, pub.exceptionOrNull()?.message ?: "upload"))
                return@launch
            }
            val ack = withContext(Dispatchers.IO) {
                SentryNtfyClient.awaitWarnAck(ntfyCfg.serverUrl, ntfyCfg.topic, reqId, maxWaitMs = 10_000L)
            }
            busy = false
            when {
                ack == null -> snackbar(ctx.getString(R.string.deter_warn_queued))
                ack.ok -> {
                    snackbar(ctx.getString(R.string.deter_warn_confirmed))
                    onDismiss()
                }
                else -> snackbar(ctx.getString(R.string.deter_warn_failed, ack.message))
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.deter_warn_dialog_title), fontWeight = FontWeight.SemiBold) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.deter_warn_presets_label), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        "sentry" to R.string.deter_preset_sentry,
                        "step_back" to R.string.deter_preset_step_back,
                        "owner_watching" to R.string.deter_preset_owner_watching,
                        "chime" to R.string.deter_preset_chime,
                    ).forEach { (preset, labelRes) ->
                        FilterChip(
                            selected = false,
                            enabled = !busy,
                            onClick = { sendPreset(preset) },
                            label = { Text(stringResource(labelRes), fontSize = 12.sp) },
                        )
                    }
                }

                Text(stringResource(R.string.deter_warn_custom_label), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = customText,
                    onValueChange = { customText = it.take(PhoneTtsWavSynthesizer.MAX_TEXT_CHARS) },
                    placeholder = { Text(stringResource(R.string.deter_warn_custom_hint), fontSize = 12.sp) },
                    enabled = !busy,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = includeChime, onCheckedChange = { includeChime = it }, enabled = !busy)
                    Text(stringResource(R.string.deter_warn_opt_chime), fontSize = 12.5.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = includeLights, onCheckedChange = { includeLights = it }, enabled = !busy)
                    Text(stringResource(R.string.deter_warn_opt_lights), fontSize = 12.5.sp)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && customText.trim().isNotEmpty(),
                onClick = ::sendCustom,
            ) {
                Text(stringResource(R.string.deter_warn_speak_btn), fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) {
                Text(stringResource(R.string.sched_cancel))
            }
        },
    )
}
