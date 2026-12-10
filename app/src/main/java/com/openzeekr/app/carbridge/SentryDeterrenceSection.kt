package com.openzeekr.app.carbridge

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Security-tab card for **Exterior Speaker & Per-Tier Sentry Auto-Deterrence**
 * (synced to `zeekr-shortcut-car`), plus the custom preloaded sound uploader dialog
 * and the reusable [RemoteWarnDialog] (used here and inside Snapshot detail modals).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SentryDeterrenceSection(
    snackbar: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val bridgeStore = remember(ctx) { CarBridgeStore.get(ctx) }
    val bridge by bridgeStore.state.collectAsState()
    val ntfyCfg by remember(ctx) { SentryNtfyStore.get(ctx).state }.collectAsState()
    if (!ntfyCfg.isConfigured) return

    var showWarnDialog by remember { mutableStateOf(false) }
    var customAudioDialogSlot by remember { mutableStateOf<String?>(null) }
    var testingTier by remember { mutableStateOf<String?>(null) }
    var tierTestResults by remember { mutableStateOf<Map<String, Pair<Boolean, String>>>(emptyMap()) }

    fun updateAndSync(transform: (CarBridgeConfig) -> CarBridgeConfig) {
        bridgeStore.updateCarSetting(transform = transform)
        bridgeStore.recomputeDirtyState(ctx)
    }

    fun testTierOnCar(tier: String, profile: DeterTierProfile) {
        if (testingTier != null || !ntfyCfg.isConfigured) return
        if (!profile.hasAudio && !profile.hasCloudLights) return
        testingTier = tier
        snackbar(ctx.getString(R.string.deter_test_sending))
        scope.launch {
            val parts = mutableListOf<String>()
            var allOk = true

            val audioDeferred = if (profile.hasAudio) {
                async {
                    val audioOnly = profile.copy(
                        hazard = false,
                        rearFog = false,
                        highBeam = false,
                        positionLights = false,
                    )
                    val reqId = SentryNtfyClient.newRequestId()
                    val btReply = CarBtBridgeClient.sendTestDeter(
                        context = ctx,
                        topic = ntfyCfg.topic,
                        tier = tier,
                        profile = audioOnly,
                        lang = bridge.voiceLang,
                        reqId = reqId,
                    )
                    if (btReply != null) {
                        val clean = btReply.message.trim().ifBlank { ctx.getString(R.string.deter_test_speaker_ok) }
                        return@async btReply.ok to clean
                    }
                    val pub = withContext(Dispatchers.IO) {
                        SentryNtfyClient.publishTestDeter(
                            serverUrl = ntfyCfg.serverUrl,
                            topic = ntfyCfg.topic,
                            tier = tier,
                            profile = audioOnly,
                            lang = bridge.voiceLang,
                            reqId = reqId,
                        )
                    }
                    if (pub.isFailure) {
                        val err = pub.exceptionOrNull()?.message ?: "network"
                        return@async false to ctx.getString(R.string.deter_test_speaker_err, err)
                    }
                    val ack = withContext(Dispatchers.IO) {
                        SentryNtfyClient.awaitWarnAck(ntfyCfg.serverUrl, ntfyCfg.topic, reqId, maxWaitMs = 18_000L)
                    }
                    when {
                        ack == null -> false to ctx.getString(R.string.deter_warn_queued)
                        ack.ok -> true to (ack.message.trim().ifBlank { ctx.getString(R.string.deter_test_speaker_ok) })
                        else -> false to (ack.message.trim().ifBlank { ctx.getString(R.string.deter_test_speaker_err, "error") })
                    }
                }
            } else {
                null
            }

            val cloudCmd = when (profile.cloudLights) {
                "flash" -> com.openzeekr.app.remote.Command.FLASH
                "flash_horn" -> com.openzeekr.app.remote.Command.FLASH_HORN
                else -> null
            }
            val lightDeferred = if (cloudCmd != null) {
                async {
                    val deps = (ctx.applicationContext as? com.openzeekr.app.DepsHolder)?.deps
                    if (deps == null || !deps.config.current().cloudReady) {
                        return@async false to ctx.getString(R.string.deter_test_cloud_unavailable)
                    }
                    val res = com.openzeekr.app.resilience.CloudCommandChain.sendCommand(deps.control, cloudCmd)
                    when (res) {
                        is com.openzeekr.app.remote.CallResult.Ok -> {
                            val label = if (cloudCmd == com.openzeekr.app.remote.Command.FLASH_HORN) {
                                ctx.getString(R.string.deter_test_lights_horn_ok)
                            } else {
                                ctx.getString(R.string.deter_test_lights_ok)
                            }
                            true to label
                        }
                        is com.openzeekr.app.remote.CallResult.Err -> {
                            false to ctx.getString(R.string.deter_test_lights_err, res.message)
                        }
                    }
                }
            } else {
                null
            }

            audioDeferred?.await()?.let { (ok, msg) ->
                if (!ok) allOk = false
                parts += msg
            }
            lightDeferred?.await()?.let { (ok, msg) ->
                if (!ok) allOk = false
                parts += msg
            }

            testingTier = null
            val display = parts.joinToString(" · ").ifBlank { ctx.getString(R.string.deter_test_ok) }
            tierTestResults = tierTestResults + (tier to (allOk to display))
            snackbar(if (allOk) display else ctx.getString(R.string.deter_warn_failed, display))
        }
    }

    val (pillText, pillColor) = syncPillInfo(bridge)
    val deterSummary = stringResource(
        R.string.deter_drawer_summary_fmt,
        bridge.voiceLang.uppercase(),
        stringResource(if (bridge.tier4Deter.enabled) R.string.telemetry_on else R.string.telemetry_off),
        stringResource(if (bridge.tier3Deter.enabled) R.string.telemetry_on else R.string.telemetry_off),
    )

    if (Brand.isStudio) {
        StudioCard(modifier) {
            StudioCardTitle(
                stringResource(R.string.deter_card_title),
                stringResource(R.string.deter_card_sub),
            ) {
                StudioPill(pillText, pillColor)
            }

            StudioButton(
                text = stringResource(R.string.deter_open_warn_btn),
                modifier = Modifier.fillMaxWidth(),
                style = StudioButtonStyle.Tonal,
                onClick = { showWarnDialog = true },
            )

            com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_SEC_DETER_CFG,
                title = stringResource(R.string.deter_drawer_title),
                summary = deterSummary,
                defaultExpanded = false,
            ) {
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
                com.openzeekr.app.foldable.AdaptiveSideBySidePair(
                    divider = { StudioDivider() },
                    first = {
                        DeterTierConfigBlock(
                            isStudio = true,
                            title = stringResource(R.string.deter_on_alarm_title),
                            subtitle = stringResource(R.string.deter_on_alarm_sub),
                            profile = bridge.tier4Deter,
                            customLabel = bridge.tier4CustomAudioLabel,
                            testing = testingTier == "tier4",
                            anyTesting = testingTier != null,
                            testResult = tierTestResults["tier4"],
                            onProfileChange = { updated -> updateAndSync { it.copy(tier4Deter = updated) } },
                            onManageCustomAudio = { customAudioDialogSlot = "tier4" },
                            onTestTier = { testTierOnCar("tier4", bridge.tier4Deter) },
                        )
                    },
                    second = {
                        DeterTierConfigBlock(
                            isStudio = true,
                            title = stringResource(R.string.deter_on_alert_title),
                            subtitle = stringResource(R.string.deter_on_alert_sub),
                            profile = bridge.tier3Deter,
                            customLabel = bridge.tier3CustomAudioLabel,
                            testing = testingTier == "tier3",
                            anyTesting = testingTier != null,
                            testResult = tierTestResults["tier3"],
                            onProfileChange = { updated -> updateAndSync { it.copy(tier3Deter = updated) } },
                            onManageCustomAudio = { customAudioDialogSlot = "tier3" },
                            onTestTier = { testTierOnCar("tier3", bridge.tier3Deter) },
                        )
                    },
                )
            }
        }
    } else {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeader(stringResource(R.string.deter_card_title))
            CockpitCard {
                Text(stringResource(R.string.deter_card_sub), fontSize = 12.sp, color = Brand.muted)
                GhostButton(
                    text = stringResource(R.string.deter_open_warn_btn),
                    modifier = Modifier.fillMaxWidth(),
                    tint = Brand.energy,
                    onClick = { showWarnDialog = true },
                )

                com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                    storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_SEC_DETER_CFG,
                    title = stringResource(R.string.deter_drawer_title),
                    summary = deterSummary,
                    defaultExpanded = false,
                ) {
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

                    HorizontalDivider(color = Brand.line)
                    com.openzeekr.app.foldable.AdaptiveSideBySidePair(
                        divider = { HorizontalDivider(color = Brand.line) },
                        first = {
                            DeterTierConfigBlock(
                                isStudio = false,
                                title = stringResource(R.string.deter_on_alarm_title),
                                subtitle = stringResource(R.string.deter_on_alarm_sub),
                                profile = bridge.tier4Deter,
                                customLabel = bridge.tier4CustomAudioLabel,
                                testing = testingTier == "tier4",
                                anyTesting = testingTier != null,
                                testResult = tierTestResults["tier4"],
                                onProfileChange = { updated -> updateAndSync { it.copy(tier4Deter = updated) } },
                                onManageCustomAudio = { customAudioDialogSlot = "tier4" },
                                onTestTier = { testTierOnCar("tier4", bridge.tier4Deter) },
                            )
                        },
                        second = {
                            DeterTierConfigBlock(
                                isStudio = false,
                                title = stringResource(R.string.deter_on_alert_title),
                                subtitle = stringResource(R.string.deter_on_alert_sub),
                                profile = bridge.tier3Deter,
                                customLabel = bridge.tier3CustomAudioLabel,
                                testing = testingTier == "tier3",
                                anyTesting = testingTier != null,
                                testResult = tierTestResults["tier3"],
                                onProfileChange = { updated -> updateAndSync { it.copy(tier3Deter = updated) } },
                                onManageCustomAudio = { customAudioDialogSlot = "tier3" },
                                onTestTier = { testTierOnCar("tier3", bridge.tier3Deter) },
                            )
                        },
                    )
                }
            }
        }
    }

    if (showWarnDialog) {
        RemoteWarnDialog(
            onDismiss = { showWarnDialog = false },
            snackbar = snackbar,
        )
    }

    val activeSlot = customAudioDialogSlot
    if (activeSlot != null) {
        val isTier3 = activeSlot == "tier3"
        val tierLabel = if (isTier3) "Tier 3" else "Tier 4"
        val currentLabel = if (isTier3) bridge.tier3CustomAudioLabel else bridge.tier4CustomAudioLabel
        CustomDeterAudioDialog(
            slot = activeSlot,
            tierLabel = tierLabel,
            currentLabel = currentLabel,
            voiceLang = bridge.voiceLang,
            bridgeStore = bridgeStore,
            ntfyServerUrl = ntfyCfg.serverUrl,
            ntfyTopic = ntfyCfg.topic,
            onDismiss = { customAudioDialogSlot = null },
            snackbar = snackbar,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeterTierConfigBlock(
    isStudio: Boolean,
    title: String,
    subtitle: String,
    profile: DeterTierProfile,
    customLabel: String,
    testing: Boolean,
    anyTesting: Boolean,
    testResult: Pair<Boolean, String>?,
    onProfileChange: (DeterTierProfile) -> Unit,
    onManageCustomAudio: () -> Unit,
    onTestTier: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (isStudio) {
            StudioSwitchRow(
                title = title,
                subtitle = subtitle,
                checked = profile.enabled,
                onCheckedChange = { on -> onProfileChange(profile.copy(enabled = on)) },
            )
        } else {
            ClassicSwitchRow(
                title = title,
                subtitle = subtitle,
                checked = profile.enabled,
                onCheckedChange = { on -> onProfileChange(profile.copy(enabled = on)) },
            )
        }

        if (profile.enabled) {
            // Sound effect chips
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(R.string.deter_sound_label),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.muted,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    listOf(
                        "none" to R.string.deter_sound_none,
                        "chime" to R.string.deter_sound_chime,
                        "chirp" to R.string.deter_sound_chirp,
                        "siren" to R.string.deter_sound_siren,
                        "custom" to R.string.deter_sound_custom,
                    ).forEach { (wire, labelRes) ->
                        FilterChip(
                            selected = profile.sound == wire,
                            onClick = { onProfileChange(profile.copy(sound = wire)) },
                            label = { Text(stringResource(labelRes), fontSize = 11.5.sp) },
                        )
                    }
                }
            }

            // Custom sound slot status + upload dialog button
            if (profile.sound == "custom") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (customLabel.isNotBlank()) {
                        Text(
                            stringResource(R.string.deter_custom_slot_loaded, customLabel),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = Brand.good,
                        )
                    } else {
                        Text(
                            stringResource(R.string.deter_custom_slot_empty),
                            fontSize = 11.5.sp,
                            color = Brand.muted,
                        )
                    }
                    if (isStudio) {
                        StudioButton(
                            text = stringResource(R.string.deter_custom_manage_btn),
                            modifier = Modifier.fillMaxWidth(),
                            style = StudioButtonStyle.Outline,
                            onClick = onManageCustomAudio,
                        )
                    } else {
                        OutlinedButton(
                            onClick = onManageCustomAudio,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.deter_custom_manage_btn), fontSize = 12.sp)
                        }
                    }
                }
            }

            // Spoken voice clip chips
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(R.string.deter_voice_label),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.muted,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    listOf(
                        "none" to R.string.deter_voice_none,
                        "sentry" to R.string.deter_preset_sentry,
                        "step_back" to R.string.deter_preset_step_back,
                        "owner_watching" to R.string.deter_preset_owner_watching,
                    ).forEach { (wire, labelRes) ->
                        FilterChip(
                            selected = profile.voice == wire,
                            onClick = { onProfileChange(profile.copy(voice = wire)) },
                            label = { Text(stringResource(labelRes), fontSize = 11.5.sp) },
                        )
                    }
                }
            }

            // Exterior lights & horn (Zeekr Cloud signaling — works while locked in Sentry mode)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(R.string.deter_lights_label),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.muted,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    listOf(
                        "none" to R.string.deter_cloud_light_off,
                        "flash" to R.string.deter_cloud_light_flash,
                        "flash_horn" to R.string.deter_cloud_light_flash_horn,
                    ).forEach { (wire, labelRes) ->
                        FilterChip(
                            selected = profile.cloudLights == wire,
                            onClick = {
                                onProfileChange(
                                    profile.copy(
                                        cloudLights = wire,
                                        hazard = false,
                                        rearFog = false,
                                        highBeam = false,
                                        positionLights = false,
                                    ),
                                )
                            },
                            label = { Text(stringResource(labelRes), fontSize = 11.5.sp) },
                        )
                    }
                }
                Text(
                    stringResource(R.string.deter_cloud_light_hint),
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    color = Brand.muted,
                )
            }

            // Per-tier live test button
            val canTest = !anyTesting && (profile.hasAudio || profile.hasCloudLights)
            if (isStudio) {
                StudioButton(
                    text = stringResource(R.string.deter_test_tier_btn),
                    modifier = Modifier.fillMaxWidth(),
                    style = StudioButtonStyle.Outline,
                    enabled = canTest,
                    busy = testing,
                    onClick = onTestTier,
                )
            } else {
                OutlinedButton(
                    onClick = onTestTier,
                    enabled = canTest,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.deter_test_tier_btn), fontSize = 12.sp)
                }
            }
            if (testResult != null) {
                Text(
                    text = testResult.second,
                    fontSize = 11.5.sp,
                    lineHeight = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (testResult.first) Brand.good else Brand.energy,
                )
            }
        }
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

/**
 * Dialog for preloading a per-tier custom sound onto `zeekr-shortcut-car` via either:
 *  1) Picking an audio file from the phone (`.mp3`/`.wav`/`.m4a`/`.ogg`/`.aac`), OR
 *  2) Synthesizing a custom spoken phrase with Android TTS,
 * with local phone preview and BT-first -> ntfy fallback upload/clear.
 */
@Composable
private fun CustomDeterAudioDialog(
    slot: String,
    tierLabel: String,
    currentLabel: String,
    voiceLang: String,
    bridgeStore: CarBridgeStore,
    ntfyServerUrl: String,
    ntfyTopic: String,
    onDismiss: () -> Unit,
    snackbar: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var ttsText by remember { mutableStateOf("") }
    var preparedWav by remember { mutableStateOf<ByteArray?>(null) }
    var preparedLabel by remember { mutableStateOf("") }
    var preparedDurationSec by remember { mutableStateOf(0f) }
    var busy by remember { mutableStateOf(false) }
    var previewing by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        onDispose { CustomDeterAudioHelper.stopPreview() }
    }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        errorText = null
        CustomDeterAudioHelper.stopPreview()
        scope.launch {
            val res = CustomDeterAudioHelper.decodeUriToCompactWav(ctx, uri)
            busy = false
            res.onSuccess { decoded ->
                preparedWav = decoded.wavBytes
                preparedLabel = decoded.displayName
                preparedDurationSec = decoded.durationSec
            }.onFailure { err ->
                errorText = ctx.getString(R.string.deter_custom_decode_err, err.message ?: "decode")
            }
        }
    }

    fun synthesizeTts() {
        val phrase = ttsText.trim()
        if (busy || phrase.isEmpty()) return
        busy = true
        errorText = null
        CustomDeterAudioHelper.stopPreview()
        scope.launch {
            val res = PhoneTtsWavSynthesizer.synthesizeToCompactWav(ctx, phrase, voiceLang)
            busy = false
            res.onSuccess { wav ->
                val trimmed = CustomDeterAudioHelper.trim16kMonoWav(wav)
                val dur = ((trimmed.size - 44).coerceAtLeast(0) / 2f) / CustomDeterAudioHelper.TARGET_SAMPLE_RATE.toFloat()
                preparedWav = trimmed
                preparedLabel = phrase.take(36)
                preparedDurationSec = dur
            }.onFailure { err ->
                errorText = ctx.getString(R.string.deter_custom_decode_err, err.message ?: "TTS")
            }
        }
    }

    fun uploadToCar() {
        val wav = preparedWav ?: return
        if (busy) return
        busy = true
        errorText = null
        CustomDeterAudioHelper.stopPreview()
        snackbar(ctx.getString(R.string.deter_custom_uploading))
        scope.launch {
            val reqId = SentryNtfyClient.newRequestId()
            val cleanLabel = preparedLabel.ifBlank { "custom_$slot" }
            val btReply = CarBtBridgeClient.sendSaveDeterAudio(
                context = ctx,
                topic = ntfyTopic,
                slot = slot,
                label = cleanLabel,
                wavBytes = wav,
                clear = false,
                reqId = reqId,
            )
            if (btReply != null) {
                busy = false
                if (btReply.ok) {
                    bridgeStore.recordCustomAudioSaved(slot, cleanLabel)
                    snackbar(ctx.getString(R.string.deter_custom_saved_toast))
                    onDismiss()
                } else {
                    errorText = ctx.getString(R.string.deter_warn_failed, btReply.message)
                }
                return@launch
            }
            val pub = withContext(Dispatchers.IO) {
                SentryNtfyClient.publishSaveDeterAudio(
                    serverUrl = ntfyServerUrl,
                    topic = ntfyTopic,
                    slot = slot,
                    label = cleanLabel,
                    wavBytes = wav,
                    clear = false,
                    reqId = reqId,
                )
            }
            if (pub.isFailure) {
                busy = false
                errorText = ctx.getString(R.string.deter_warn_failed, pub.exceptionOrNull()?.message ?: "upload")
                return@launch
            }
            val ack = withContext(Dispatchers.IO) {
                SentryNtfyClient.awaitWarnAck(ntfyServerUrl, ntfyTopic, reqId, maxWaitMs = 12_000L)
            }
            busy = false
            when {
                ack == null -> {
                    bridgeStore.recordCustomAudioSaved(slot, cleanLabel)
                    snackbar(ctx.getString(R.string.deter_warn_queued))
                    onDismiss()
                }
                ack.ok -> {
                    bridgeStore.recordCustomAudioSaved(slot, cleanLabel)
                    snackbar(ctx.getString(R.string.deter_custom_saved_toast))
                    onDismiss()
                }
                else -> errorText = ctx.getString(R.string.deter_warn_failed, ack.message)
            }
        }
    }

    fun clearSlot() {
        if (busy) return
        busy = true
        errorText = null
        CustomDeterAudioHelper.stopPreview()
        scope.launch {
            val reqId = SentryNtfyClient.newRequestId()
            val btReply = CarBtBridgeClient.sendSaveDeterAudio(
                context = ctx,
                topic = ntfyTopic,
                slot = slot,
                label = "",
                wavBytes = null,
                clear = true,
                reqId = reqId,
            )
            if (btReply != null) {
                busy = false
                if (btReply.ok) {
                    bridgeStore.recordCustomAudioSaved(slot, "")
                    snackbar(ctx.getString(R.string.deter_custom_cleared_toast))
                    onDismiss()
                } else {
                    errorText = ctx.getString(R.string.deter_warn_failed, btReply.message)
                }
                return@launch
            }
            val pub = withContext(Dispatchers.IO) {
                SentryNtfyClient.publishSaveDeterAudio(
                    serverUrl = ntfyServerUrl,
                    topic = ntfyTopic,
                    slot = slot,
                    label = "",
                    wavBytes = null,
                    clear = true,
                    reqId = reqId,
                )
            }
            if (pub.isFailure) {
                busy = false
                errorText = ctx.getString(R.string.deter_warn_failed, pub.exceptionOrNull()?.message ?: "network")
                return@launch
            }
            val ack = withContext(Dispatchers.IO) {
                SentryNtfyClient.awaitWarnAck(ntfyServerUrl, ntfyTopic, reqId, maxWaitMs = 10_000L)
            }
            busy = false
            when {
                ack == null || ack.ok -> {
                    bridgeStore.recordCustomAudioSaved(slot, "")
                    snackbar(ctx.getString(R.string.deter_custom_cleared_toast))
                    onDismiss()
                }
                else -> errorText = ctx.getString(R.string.deter_warn_failed, ack.message)
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Text(
                stringResource(R.string.deter_custom_dialog_title, tierLabel),
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.deter_custom_dialog_sub), fontSize = 12.sp, color = Brand.muted)

                if (currentLabel.isNotBlank()) {
                    Text(
                        stringResource(R.string.deter_custom_slot_loaded, currentLabel),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = Brand.good,
                    )
                }

                OutlinedButton(
                    onClick = { filePicker.launch(arrayOf("audio/*")) },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.deter_custom_pick_file_btn), fontSize = 12.5.sp)
                }

                Text(
                    stringResource(R.string.deter_custom_tts_label),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                OutlinedTextField(
                    value = ttsText,
                    onValueChange = { ttsText = it.take(PhoneTtsWavSynthesizer.MAX_TEXT_CHARS) },
                    placeholder = { Text(stringResource(R.string.deter_custom_tts_hint), fontSize = 12.sp) },
                    enabled = !busy,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(
                    onClick = ::synthesizeTts,
                    enabled = !busy && ttsText.trim().isNotEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.deter_custom_synth_btn), fontSize = 12.5.sp)
                }

                val wav = preparedWav
                if (wav != null) {
                    Text(
                        stringResource(
                            R.string.deter_custom_ready_fmt,
                            preparedLabel,
                            preparedDurationSec,
                            (wav.size / 1024).coerceAtLeast(1),
                        ),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = Brand.good,
                    )
                    OutlinedButton(
                        onClick = {
                            previewing = true
                            CustomDeterAudioHelper.previewWavOnPhone(ctx, wav) { previewing = false }
                        },
                        enabled = !busy && !previewing,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.deter_custom_preview_btn), fontSize = 12.5.sp)
                    }
                }

                if (errorText != null) {
                    Text(errorText!!, fontSize = 12.sp, color = Brand.crit)
                }

                if (currentLabel.isNotBlank()) {
                    TextButton(
                        onClick = ::clearSlot,
                        enabled = !busy,
                    ) {
                        Text(stringResource(R.string.deter_custom_clear_btn), color = Brand.crit)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && preparedWav != null,
                onClick = ::uploadToCar,
            ) {
                Text(stringResource(R.string.deter_custom_upload_btn), fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) {
                Text(stringResource(R.string.sched_cancel))
            }
        },
    )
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
            val chimeFlag = includeChime && preset != "chime" && preset != "chirp" && preset != "siren"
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
                        "chirp" to R.string.deter_preset_chirp,
                        "siren" to R.string.deter_preset_siren,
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
