package com.openzeekr.app.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.openzeekr.app.App
import com.openzeekr.app.Deps
import com.openzeekr.app.ui.theme.Brand
import com.openzeekr.app.ui.theme.OpenZeekrTheme
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Translucent instant-listen overlay for **Jarvis** (Gemini 3.5 Flash-Lite voice assistant).
 *
 * Launched via:
 *  - `"Hey Google, open Jarvis"` / App Shortcut (`Ask Jarvis`)
 *  - Quick Settings Tile (`VoiceQuickTileService`)
 *  - Home / Lock-Screen Widget (`JarvisVoiceWidgetReceiver`)
 *  - Car touchscreen floating mic pill (`CarBtEventService` `voice_trigger` event)
 *  - OpenZeekr Settings -> *Test Jarvis Now*
 */
class VoiceTriggerActivity : ComponentActivity() {

    private enum class Phase {
        LISTENING,
        THINKING,
        CONFIRMING,
        SPEAKING,
        ERROR,
        DONE,
    }

    private lateinit var deps: Deps
    private val recorder = VoiceAudioRecorder()
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var activeJob: Job? = null
    private var audioManager: AudioManager? = null
    private var audioFocusReq: AudioFocusRequest? = null

    private var phase by mutableStateOf(Phase.LISTENING)
    private var statusTitle by mutableStateOf("Jarvis is listening…")
    private var detailText by mutableStateOf("")
    private var amplitude by mutableFloatStateOf(0f)
    private var pendingConfirmCalls by mutableStateOf<List<GeminiVoiceClient.ToolCall>>(emptyList())
    private var preferSpanish by mutableStateOf(Locale.getDefault().language.startsWith("es"))
    private var activeAudioWavBytes: ByteArray? = null
    private var activeTextPrompt: String? = null
    private var activeRec: VoiceAudioRecorder.RecordingResult? = null
    private var activeTurn1Text: String = ""
    private val conversationHistory = mutableListOf<Pair<String, String>>()

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startListeningTurn()
        } else {
            phase = Phase.ERROR
            statusTitle = "Microphone permission needed"
            detailText = "Grant microphone access or type a command below."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.openzeekr.app.carbridge.CarBtEventService.clearVoiceTriggerNotification(this)
        JarvisDebugTrace.recordActivityIntent(this, "onCreate", intent)
        enableLockScreenWake()
        deps = (application as App).deps
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager

        tts = TextToSpeech(applicationContext) { st ->
            ttsReady = (st == TextToSpeech.SUCCESS)
        }

        setContent {
            OpenZeekrTheme {
                JarvisOverlaySheet()
            }
        }

        beginVoiceSession()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        com.openzeekr.app.carbridge.CarBtEventService.clearVoiceTriggerNotification(this)
        JarvisDebugTrace.recordActivityIntent(this, "onNewIntent", intent)
        beginVoiceSession()
    }

    private fun enableLockScreenWake() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
    }

    private fun beginVoiceSession() {
        val cfg = VoiceAssistantStore.get(this).current()
        if (!cfg.hasApiKey) {
            phase = Phase.ERROR
            statusTitle = "Gemini API key not set"
            detailText = "Open OpenZeekr → Settings → Jarvis Voice Assistant and paste your free Google AI Studio API key."
            return
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startListeningTurn()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onDestroy() {
        activeJob?.cancel()
        recorder.stopNow()
        releaseAudioFocus()
        runCatching { tts?.stop(); tts?.shutdown() }
        super.onDestroy()
    }

    /** Pauses/ducks active music (Spotify, YouTube Music, etc.) while Jarvis listens and replies. */
    private fun acquireAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (audioFocusReq == null) {
                    val attrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                    audioFocusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                        .setAudioAttributes(attrs)
                        .setWillPauseWhenDucked(true)
                        .setAcceptsDelayedFocusGain(false)
                        .build()
                }
                audioFocusReq?.let { am.requestAudioFocus(it) }
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    null,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE,
                )
            }
        }
    }

    private fun releaseAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusReq?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        }
    }

    private fun playReadyChime() {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 65)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 110)
            lifecycleScope.launch {
                delay(220L)
                runCatching { tg.release() }
            }
        }
    }

    private fun startListeningTurn() {
        activeJob?.cancel()
        activeJob = lifecycleScope.launch {
            phase = Phase.LISTENING
            statusTitle = if (preferSpanish) "Jarvis escuchando…" else "Jarvis is listening…"
            detailText = ""
            pendingConfirmCalls = emptyList()
            acquireAudioFocus()
            playReadyChime()
            delay(180L) // Let music pause & ready chime decay before sampling cabin noise floor.

            val recRes = recorder.recordUntilSilence(
                maxDurationMs = 12_000L,
                noSpeechTimeoutMs = 5_000L,
                silenceStopMs = 1_150L,
            ) { amp ->
                amplitude = amp
            }
            amplitude = 0f

            val rec = recRes.getOrElse { err ->
                releaseAudioFocus()
                recordTrace(
                    cfg = VoiceAssistantStore.get(this@VoiceTriggerActivity).current(),
                    rec = null,
                    textPrompt = null,
                    turn1Text = "",
                    toolCalls = emptyList(),
                    outcomes = emptyList(),
                    finalReply = "",
                    error = "mic: ${err.message ?: "failed"}",
                )
                phase = Phase.ERROR
                statusTitle = "Microphone error"
                detailText = err.message ?: "Failed to record audio"
                return@launch
            }
            if (!rec.speechDetected) {
                releaseAudioFocus()
                recordTrace(
                    cfg = VoiceAssistantStore.get(this@VoiceTriggerActivity).current(),
                    rec = rec,
                    textPrompt = null,
                    turn1Text = "",
                    toolCalls = emptyList(),
                    outcomes = emptyList(),
                    finalReply = "",
                    error = "no_speech_detected",
                )
                phase = Phase.ERROR
                statusTitle = if (preferSpanish) "No escuché nada" else "Didn't catch anything"
                detailText = if (preferSpanish) "Toca Reintentar o escribe abajo." else "Tap Retry or type a command below."
                return@launch
            }

            activeRec = rec
            activeAudioWavBytes = rec.wavBytes
            activeTextPrompt = null
            runGeminiTurn(audioWavBytes = rec.wavBytes, textPrompt = null)
        }
    }

    private fun submitTypedCommand(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        recorder.stopNow()
        activeJob?.cancel()
        activeJob = lifecycleScope.launch {
            preferSpanish = looksSpanish(clean)
            activeRec = null
            activeAudioWavBytes = null
            activeTextPrompt = clean
            runGeminiTurn(audioWavBytes = null, textPrompt = clean)
        }
    }

    private suspend fun runGeminiTurn(audioWavBytes: ByteArray?, textPrompt: String?) {
        val cfg = VoiceAssistantStore.get(this).current()
        phase = Phase.THINKING
        statusTitle = if (preferSpanish) "Procesando…" else "Thinking…"
        detailText = textPrompt.orEmpty()
        activeTurn1Text = ""

        val vehicleCtxJson = VoiceToolExecutor.buildVehicleContextJson(this, deps)
        val turn = GeminiVoiceClient.sendUserTurn(
            apiKey = cfg.geminiApiKey,
            modelName = cfg.modelName,
            vehicleContextJson = vehicleCtxJson,
            audioWavBytes = audioWavBytes,
            textPrompt = textPrompt,
            recentTurns = conversationHistory.toList(),
            context = applicationContext,
        ).getOrElse { err ->
            Logx.w("jarvis", "Gemini request failed: ${err.message}")
            releaseAudioFocus()
            recordTrace(
                cfg = cfg,
                rec = activeRec,
                textPrompt = textPrompt,
                turn1Text = "",
                toolCalls = emptyList(),
                outcomes = emptyList(),
                finalReply = "",
                error = err.message ?: "Gemini request failed",
            )
            phase = Phase.ERROR
            statusTitle = "Jarvis error"
            detailText = err.message ?: "Gemini request failed"
            return
        }

        activeTurn1Text = turn.text
        if (turn.text.isNotBlank()) {
            preferSpanish = looksSpanish(turn.text)
        }

        if (turn.toolCalls.isEmpty()) {
            val reply = turn.text.ifBlank {
                if (preferSpanish) "Listo." else "Done."
            }
            preferSpanish = looksSpanish(reply)
            recordTrace(
                cfg = cfg,
                rec = activeRec,
                textPrompt = textPrompt,
                turn1Text = turn.text,
                toolCalls = emptyList(),
                outcomes = emptyList(),
                finalReply = reply,
                error = "",
            )
            finishWithReply(reply, cfg.speakReplies)
            return
        }

        executeCallsWithGuardrails(turn.toolCalls, confirmed = false)
    }

    private suspend fun executeCallsWithGuardrails(
        calls: List<GeminiVoiceClient.ToolCall>,
        confirmed: Boolean,
    ) {
        val cfg = VoiceAssistantStore.get(this).current()
        phase = Phase.THINKING
        statusTitle = if (preferSpanish) "Ejecutando en el 7X…" else "Running on your 7X…"

        when (val plan = VoiceToolExecutor.evaluateAndExecute(this, deps, calls, confirmed = confirmed)) {
            is VoiceToolExecutor.ExecutionPlan.Blocked -> {
                val msg = if (preferSpanish) plan.reasonEs else plan.reasonEn
                recordTrace(
                    cfg = cfg,
                    rec = activeRec,
                    textPrompt = activeTextPrompt,
                    turn1Text = activeTurn1Text,
                    toolCalls = calls,
                    outcomes = emptyList(),
                    finalReply = msg,
                    error = "blocked_by_safety_policy",
                )
                finishWithReply(msg, cfg.speakReplies)
            }
            is VoiceToolExecutor.ExecutionPlan.NeedsConfirmation -> {
                val prompt = if (preferSpanish) plan.promptEs else plan.promptEn
                pendingConfirmCalls = plan.pendingCalls
                phase = Phase.CONFIRMING
                statusTitle = if (preferSpanish) "Confirmación requerida" else "Confirmation needed"
                detailText = prompt

                if (cfg.speakReplies) {
                    speakAndAwait(prompt)
                }
                // Frictionless 5-second auto-relisten for "yes" / "sí" / "no"
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED && phase == Phase.CONFIRMING
                ) {
                    playReadyChime()
                    delay(150L)
                    val confirmRec = recorder.recordUntilSilence(
                        maxDurationMs = 5_000L,
                        noSpeechTimeoutMs = 4_500L,
                        silenceStopMs = 900L,
                    ) { amp -> amplitude = amp }.getOrNull()
                    amplitude = 0f

                    if (phase == Phase.CONFIRMING && confirmRec != null && confirmRec.speechDetected) {
                        val word = GeminiVoiceClient.transcribeConfirmationAudio(
                            cfg.geminiApiKey,
                            cfg.modelName,
                            confirmRec.wavBytes,
                            context = applicationContext,
                        ).getOrNull()
                        when (VoiceSafetyPolicy.parseConfirmationReply(word)) {
                            true -> {
                                val toRun = pendingConfirmCalls
                                pendingConfirmCalls = emptyList()
                                executeCallsWithGuardrails(toRun, confirmed = true)
                            }
                            false -> {
                                pendingConfirmCalls = emptyList()
                                finishWithReply(
                                    if (preferSpanish) "Cancelado." else "Cancelled.",
                                    cfg.speakReplies,
                                )
                            }
                            null -> releaseAudioFocus() // Leave Confirm / Cancel buttons visible
                        }
                    } else if (phase == Phase.CONFIRMING) {
                        releaseAudioFocus()
                    }
                }
            }
            is VoiceToolExecutor.ExecutionPlan.Completed -> {
                var turn2Err = ""
                val sumRes = GeminiVoiceClient.summarizeToolOutcomes(
                    apiKey = cfg.geminiApiKey,
                    modelName = cfg.modelName,
                    outcomes = plan.outcomes,
                    audioWavBytes = activeAudioWavBytes,
                    textPrompt = activeTextPrompt,
                    context = applicationContext,
                )
                val spoken = sumRes.getOrElse { err ->
                    turn2Err = "turn2: ${err.message ?: "failed"}"
                    Logx.w("jarvis", "Turn 2 summary failed: ${err.message}")
                    ""
                }.ifBlank {
                    if (turn2Err.isBlank()) turn2Err = "turn2: empty"
                    GeminiVoiceClient.fallbackOutcomeReply(plan.outcomes, preferSpanish)
                }
                preferSpanish = looksSpanish(spoken)
                recordTrace(
                    cfg = cfg,
                    rec = activeRec,
                    textPrompt = activeTextPrompt,
                    turn1Text = activeTurn1Text,
                    toolCalls = calls,
                    outcomes = plan.outcomes,
                    finalReply = spoken,
                    error = turn2Err,
                )
                finishWithReply(spoken, cfg.speakReplies)
            }
        }
    }

    private fun recordTrace(
        cfg: VoiceAssistantConfig,
        rec: VoiceAudioRecorder.RecordingResult?,
        textPrompt: String?,
        turn1Text: String,
        toolCalls: List<GeminiVoiceClient.ToolCall>,
        outcomes: List<GeminiVoiceClient.ToolOutcome>,
        finalReply: String,
        error: String,
    ) {
        runCatching {
            val logsState = com.openzeekr.app.carlogs.CarLogsStore.get(applicationContext).current()
            val monthly = logsState.monthlySummary()
            val placesCount = com.openzeekr.app.energy.FrequentPlacesEngine.analyze(
                trips = logsState.trips,
                trustedZones = deps.config.current().sentryExclusionZones,
                batteryCapacityKwh = logsState.tariffs.batteryCapacityKwh,
                customLabels = com.openzeekr.app.energy.FrequentPlacesEngine.loadCustomLabels(applicationContext),
                spotOverrides = com.openzeekr.app.energy.FrequentPlacesEngine.loadSpotOverrides(applicationContext),
                hiddenSpots = com.openzeekr.app.energy.FrequentPlacesEngine.loadHiddenSpots(applicationContext),
            ).first.count { it.label.isNotBlank() }

            JarvisDebugTrace.recordTurn(
                JarvisDebugTrace.TurnRecord(
                    tsMs = System.currentTimeMillis(),
                    model = cfg.modelName,
                    inputType = if (rec != null) "audio" else "text",
                    audioMs = rec?.durationMs ?: 0L,
                    audioBytes = rec?.wavBytes?.size ?: 0,
                    speechDetected = rec?.speechDetected ?: !textPrompt.isNullOrBlank(),
                    noiseFloorRms = rec?.noiseFloorRms ?: 0,
                    peakRms = rec?.peakRms ?: 0,
                    savedPlacesCount = placesCount,
                    monthChargeKwh = String.format(Locale.US, "%.1f", monthly.totalChargedKwh),
                    monthChargeCost = logsState.tariffs.formatMoney(monthly.totalChargeCost),
                    turn1Text = turn1Text.take(240),
                    toolCalls = toolCalls.map { "${it.name}(${it.args})" },
                    toolOutcomes = outcomes.map { "${it.name}:${if (it.ok) "ok" else "err"}:${it.detail.take(140)}" },
                    finalReply = finalReply.take(300),
                    spokenSpanish = preferSpanish,
                    error = error.take(240),
                ),
            )
        }
    }

    private suspend fun finishWithReply(reply: String, speak: Boolean) {
        preferSpanish = looksSpanish(reply)
        val userLabel = activeTextPrompt?.takeIf { it.isNotBlank() } ?: "(voice request)"
        conversationHistory += userLabel to reply.take(400)
        while (conversationHistory.size > 3) conversationHistory.removeAt(0)

        phase = Phase.SPEAKING
        statusTitle = "Jarvis"
        detailText = reply
        if (speak) {
            acquireAudioFocus()
            speakAndAwait(reply)
        }
        releaseAudioFocus()
        phase = Phase.DONE
        delay(4_500L)
        if (!isFinishing && phase == Phase.DONE) {
            finish()
        }
    }

    private fun startFollowUp() {
        runCatching { tts?.stop() }
        startListeningTurn()
    }

    private suspend fun speakAndAwait(text: String) {
        val engine = tts ?: return
        if (!ttsReady) {
            delay(350L)
            if (!ttsReady) return
        }
        val locale = if (preferSpanish) Locale("es", "MX") else Locale.US
        runCatching { engine.language = locale }
        suspendCancellableCoroutine { cont ->
            val id = "jarvis_${System.currentTimeMillis()}"
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (cont.isActive) cont.resume(Unit)
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (cont.isActive) cont.resume(Unit)
                }
            })
            val rc = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
            if (rc != TextToSpeech.SUCCESS && cont.isActive) {
                cont.resume(Unit)
            }
        }
    }

    private fun looksSpanish(text: String): Boolean {
        val l = text.lowercase(Locale.ROOT)
        return l.contains('á') || l.contains('é') || l.contains('í') || l.contains('ó') ||
            l.contains('ú') || l.contains('ñ') || l.contains('¿') || l.contains('¡') ||
            listOf(
                "cajuela", "cortinilla", "coche", "listo", "cerrad", "abiert", "grados",
                "batería", "bateria", "carga", "gastado", "este mes", "pesos", "alcanz",
                "llegar", "tienes", "kilómetros", "kilometros", "centinela", "estacion",
                "llantas", "asiento", "espejos", "clima", "sí",
            ).any { l.contains(it) }
    }

    @Composable
    private fun JarvisOverlaySheet() {
        var typedDraft by remember { mutableStateOf("") }
        val smoothAmp by animateFloatAsState(targetValue = amplitude, label = "jarvis_amp")

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.52f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { finish() },
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(Brand.surface)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { /* consume sheet tap */ }
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Live status orb
                val orbColor = when (phase) {
                    Phase.LISTENING -> Brand.accent
                    Phase.CONFIRMING -> Brand.energy
                    Phase.ERROR -> androidx.compose.material3.MaterialTheme.colorScheme.error
                    else -> Brand.good
                }
                val orbSize = (54 + (smoothAmp * 18f)).dp
                Box(
                    modifier = Modifier
                        .size(orbSize)
                        .clip(CircleShape)
                        .background(orbColor.copy(alpha = 0.22f))
                        .clickable {
                            when (phase) {
                                Phase.LISTENING -> recorder.stopNow()
                                Phase.ERROR -> startListeningTurn()
                                Phase.SPEAKING, Phase.DONE -> startFollowUp()
                                else -> Unit
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(orbColor),
                    )
                }

                Text(
                    text = statusTitle,
                    color = Brand.text,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )

                if (detailText.isNotBlank()) {
                    Text(
                        text = detailText,
                        color = Brand.muted,
                        fontSize = 13.5.sp,
                    )
                }

                if (phase == Phase.LISTENING) {
                    OutlinedButton(
                        onClick = { recorder.stopNow() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (preferSpanish) "Enviar ahora" else "Send Now")
                    }
                }

                if (phase == Phase.SPEAKING || phase == Phase.DONE) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = { finish() },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (preferSpanish) "Cerrar" else "Close")
                        }
                        Button(
                            onClick = { startFollowUp() },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (preferSpanish) "Preguntar más" else "Follow-up")
                        }
                    }
                }

                if (phase == Phase.CONFIRMING && pendingConfirmCalls.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                recorder.stopNow()
                                activeJob?.cancel()
                                pendingConfirmCalls = emptyList()
                                finish()
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (preferSpanish) "Cancelar" else "Cancel")
                        }
                        Button(
                            onClick = {
                                recorder.stopNow()
                                val toRun = pendingConfirmCalls
                                pendingConfirmCalls = emptyList()
                                activeJob?.cancel()
                                activeJob = lifecycleScope.launch {
                                    executeCallsWithGuardrails(toRun, confirmed = true)
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (preferSpanish) "Confirmar" else "Confirm")
                        }
                    }
                }

                if (phase == Phase.ERROR) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = typedDraft,
                            onValueChange = { typedDraft = it },
                            placeholder = { Text(if (preferSpanish) "Escribe un comando…" else "Type a command…") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            onClick = { submitTypedCommand(typedDraft) },
                            enabled = typedDraft.isNotBlank(),
                        ) {
                            Text("Go")
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = { finish() },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (preferSpanish) "Cerrar" else "Close")
                        }
                        Button(
                            onClick = { startListeningTurn() },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (preferSpanish) "Reintentar" else "Retry")
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))
            }
        }
    }

    companion object {
        fun launch(context: Context) {
            val intent = Intent(context.applicationContext, VoiceTriggerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            runCatching { context.applicationContext.startActivity(intent) }
        }
    }
}
