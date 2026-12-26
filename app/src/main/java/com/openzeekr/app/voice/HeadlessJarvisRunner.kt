package com.openzeekr.app.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.openzeekr.app.App
import com.openzeekr.app.Deps
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.carlogs.CarLogsStore
import com.openzeekr.app.energy.FrequentPlacesEngine
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume

/**
 * 100% headless background Jarvis pipeline driven by the Zeekr 7X's ceiling microphone.
 *
 * Bypasses Android 14–17 Background Activity Launch (BAL) restrictions completely:
 *  1. Car pill captures a 16 kHz mono WAV clip and notifies [com.openzeekr.app.carbridge.CarBtEventService]
 *     via `voice_audio_ready(clipId)`.
 *  2. [handleCarVoiceClip] fetches the WAV bytes over Classic BT RFCOMM (`voice_audio_fetch`),
 *     runs Gemini 3.5 Flash-Lite + [VoiceToolExecutor] + [VoiceSafetyPolicy] + [TextToSpeech]
 *     completely in the background (works whether the phone is locked, unlocked, or in a pocket).
 *  3. Pushes `voice_state` (`thinking` / `speaking` / `confirming` / `idle`) + short captions back
 *     to the car pill, including automatic amber confirmation listening for trunk/safety prompts.
 */
object HeadlessJarvisRunner {

    private const val TAG = "jarvis"
    private const val CONFIRM_TTL_MS = 35_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val turnMutex = Mutex()
    private val recentTurns = mutableListOf<Pair<String, String>>()

    @Volatile private var pendingConfirmCalls: List<GeminiVoiceClient.ToolCall> = emptyList()
    @Volatile private var pendingConfirmAudio: ByteArray? = null
    @Volatile private var pendingConfirmSpanish: Boolean = true
    @Volatile private var pendingConfirmAtMs: Long = 0L

    private val ttsLock = Any()
    @Volatile private var ttsEngine: TextToSpeech? = null
    @Volatile private var ttsReadyDeferred: CompletableDeferred<Boolean>? = null

    fun handleCarVoiceClip(context: Context, clipId: Long) {
        val appCtx = context.applicationContext
        scope.launch {
            turnMutex.withLock {
                val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                val wl = runCatching {
                    pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "openzeekr:jarvis_car_turn")?.apply {
                        setReferenceCounted(false)
                        acquire(35_000L)
                    }
                }.getOrNull()
                try {
                    runCatching {
                        processCarVoiceClip(appCtx, clipId)
                    }.onFailure { err ->
                        Logx.w(TAG, "HeadlessJarvisRunner error (clip #$clipId): ${err.message}")
                        val topic = SentryNtfyStore.get(appCtx).current().topic
                        if (topic.isNotBlank()) {
                            CarBtBridgeClient.sendVoiceState(appCtx, topic, "idle")
                        }
                    }
                } finally {
                    runCatching { if (wl?.isHeld == true) wl.release() }
                }
            }
        }
    }

    private suspend fun processCarVoiceClip(appCtx: Context, clipId: Long) {
        val ntfy = SentryNtfyStore.get(appCtx).current()
        if (!ntfy.isConfigured) {
            Logx.w(TAG, "HeadlessJarvisRunner: bridge topic not configured")
            return
        }
        val topic = ntfy.topic
        val cfg = VoiceAssistantStore.get(appCtx).current()
        if (cfg.geminiApiKey.isBlank()) {
            CarBtBridgeClient.sendVoiceState(appCtx, topic, "error", "Set Gemini API key in OpenZeekr")
            return
        }
        val deps = (appCtx as? App)?.deps ?: return

        val fetched = CarBtBridgeClient.fetchVoiceAudioClip(appCtx, topic, clipId)
        if (fetched == null || fetched.wavBytes.size < 45) {
            Logx.w(TAG, "HeadlessJarvisRunner: failed fetching clip #$clipId over BT")
            CarBtBridgeClient.sendVoiceState(appCtx, topic, "idle")
            return
        }
        val audioMs = ((fetched.wavBytes.size - 44).coerceAtLeast(0) * 1000L) / (16_000L * 2L)
        Logx.d(TAG, "HeadlessJarvisRunner: fetched clip #$clipId (${fetched.wavBytes.size / 1024} KB, ${audioMs}ms, confirm=${fetched.isConfirm})")

        val nowMs = System.currentTimeMillis()
        if (fetched.isConfirm && pendingConfirmCalls.isNotEmpty() && (nowMs - pendingConfirmAtMs) <= CONFIRM_TTL_MS) {
            handleConfirmationClip(appCtx, deps, topic, cfg, fetched.wavBytes, audioMs)
            return
        }

        // Fresh user command: clear any previous pending confirmation.
        clearPendingConfirm()

        val vehicleCtxJson = VoiceToolExecutor.buildVehicleContextJson(appCtx, deps)
        val turnRes = GeminiVoiceClient.sendUserTurn(
            apiKey = cfg.geminiApiKey,
            modelName = cfg.modelName,
            vehicleContextJson = vehicleCtxJson,
            audioWavBytes = fetched.wavBytes,
            recentTurns = recentTurns.toList(),
            context = appCtx,
        )
        val turn = turnRes.getOrElse { err ->
            val errMsg = err.message ?: "Gemini Turn 1 failed"
            Logx.w(TAG, "HeadlessJarvisRunner Gemini Turn 1 failed: $errMsg")
            val isNet = errMsg.contains("timeout", ignoreCase = true) ||
                errMsg.contains("Unable to resolve host", ignoreCase = true) ||
                errMsg.contains("Failed to connect", ignoreCase = true) ||
                errMsg.contains("Socket", ignoreCase = true)
            val es = defaultPreferSpanish()
            val spokenErr = if (isNet) {
                if (es) "Sin señal para conectar con Jarvis." else "No internet signal to reach Jarvis."
            } else {
                if (es) "No pude procesar eso ahora." else "Couldn't reach Jarvis right now."
            }
            recordTrace(
                appCtx = appCtx,
                deps = deps,
                cfg = cfg,
                inputType = "car_mic",
                audioMs = audioMs,
                audioBytes = fetched.wavBytes.size,
                turn1Text = "",
                toolCalls = emptyList(),
                outcomes = emptyList(),
                finalReply = spokenErr,
                spokenSpanish = es,
                error = errMsg,
            )
            deliverReply(appCtx, topic, spokenErr, es, cfg.speakReplies)
            return
        }

        var preferSpanish = if (turn.text.isNotBlank()) looksSpanish(turn.text) else defaultPreferSpanish()

        if (turn.toolCalls.isEmpty()) {
            val reply = turn.text.ifBlank { if (preferSpanish) "Listo." else "Done." }
            preferSpanish = looksSpanish(reply)
            recordHistory("(car voice)", reply)
            recordTrace(
                appCtx = appCtx,
                deps = deps,
                cfg = cfg,
                inputType = "car_mic",
                audioMs = audioMs,
                audioBytes = fetched.wavBytes.size,
                turn1Text = turn.text,
                toolCalls = emptyList(),
                outcomes = emptyList(),
                finalReply = reply,
                spokenSpanish = preferSpanish,
                error = "",
            )
            deliverReply(appCtx, topic, reply, preferSpanish, cfg.speakReplies)
            return
        }

        executeAndDeliver(
            appCtx = appCtx,
            deps = deps,
            topic = topic,
            cfg = cfg,
            calls = turn.toolCalls,
            confirmed = false,
            audioWavBytes = fetched.wavBytes,
            audioMs = audioMs,
            turn1Text = turn.text,
            preferSpanishHint = preferSpanish,
            inputType = "car_mic",
        )
    }

    private suspend fun handleConfirmationClip(
        appCtx: Context,
        deps: Deps,
        topic: String,
        cfg: VoiceAssistantConfig,
        confirmWav: ByteArray,
        audioMs: Long,
    ) {
        val calls = pendingConfirmCalls
        val origAudio = pendingConfirmAudio
        val preferSpanish = pendingConfirmSpanish
        clearPendingConfirm()

        val word = GeminiVoiceClient.transcribeConfirmationAudio(
            apiKey = cfg.geminiApiKey,
            modelName = cfg.modelName,
            audioWavBytes = confirmWav,
            context = appCtx,
        ).getOrNull()
        Logx.d(TAG, "HeadlessJarvisRunner confirm reply='$word'")

        when (VoiceSafetyPolicy.parseConfirmationReply(word)) {
            true -> {
                executeAndDeliver(
                    appCtx = appCtx,
                    deps = deps,
                    topic = topic,
                    cfg = cfg,
                    calls = calls,
                    confirmed = true,
                    audioWavBytes = origAudio,
                    audioMs = audioMs,
                    turn1Text = "confirmed:$word",
                    preferSpanishHint = preferSpanish,
                    inputType = "car_mic_confirm",
                )
            }
            false -> {
                val msg = if (preferSpanish) "Cancelado." else "Cancelled."
                recordTrace(appCtx, deps, cfg, "car_mic_confirm", audioMs, confirmWav.size, "denied:$word", calls, emptyList(), msg, preferSpanish, "")
                deliverReply(appCtx, topic, msg, preferSpanish, cfg.speakReplies)
            }
            null -> {
                val msg = if (preferSpanish) "No entendí confirmación, cancelado." else "Didn't catch yes or no, cancelled."
                recordTrace(appCtx, deps, cfg, "car_mic_confirm", audioMs, confirmWav.size, "unclear:$word", calls, emptyList(), msg, preferSpanish, "confirm_unclear")
                deliverReply(appCtx, topic, msg, preferSpanish, cfg.speakReplies)
            }
        }
    }

    private suspend fun executeAndDeliver(
        appCtx: Context,
        deps: Deps,
        topic: String,
        cfg: VoiceAssistantConfig,
        calls: List<GeminiVoiceClient.ToolCall>,
        confirmed: Boolean,
        audioWavBytes: ByteArray?,
        audioMs: Long,
        turn1Text: String,
        preferSpanishHint: Boolean,
        inputType: String,
    ) {
        when (val plan = VoiceToolExecutor.evaluateAndExecute(appCtx, deps, calls, confirmed = confirmed)) {
            is VoiceToolExecutor.ExecutionPlan.Blocked -> {
                val msg = if (preferSpanishHint) plan.reasonEs else plan.reasonEn
                recordTrace(appCtx, deps, cfg, inputType, audioMs, audioWavBytes?.size ?: 0, turn1Text, calls, emptyList(), msg, preferSpanishHint, "blocked_by_safety_policy")
                deliverReply(appCtx, topic, msg, preferSpanishHint, cfg.speakReplies)
            }
            is VoiceToolExecutor.ExecutionPlan.NeedsConfirmation -> {
                val prompt = if (preferSpanishHint) plan.promptEs else plan.promptEn
                pendingConfirmCalls = plan.pendingCalls
                pendingConfirmAudio = audioWavBytes
                pendingConfirmSpanish = preferSpanishHint
                pendingConfirmAtMs = System.currentTimeMillis()
                recordTrace(appCtx, deps, cfg, inputType, audioMs, audioWavBytes?.size ?: 0, turn1Text, calls, emptyList(), prompt, preferSpanishHint, "awaiting_confirm")

                // Speak confirmation prompt FIRST so the car mic doesn't capture Jarvis's own voice.
                CarBtBridgeClient.sendVoiceState(appCtx, topic, "speaking", prompt.take(120))
                if (cfg.speakReplies) {
                    speakHeadless(appCtx, prompt, preferSpanishHint)
                    delay(180L)
                }
                // Now turn car pill AMBER and start automatic confirmation listen for "Sí" / "No".
                CarBtBridgeClient.sendVoiceState(appCtx, topic, "confirming", expectConfirm = true)
            }
            is VoiceToolExecutor.ExecutionPlan.Completed -> {
                var turn2Err = ""
                val sumRes = GeminiVoiceClient.summarizeToolOutcomes(
                    apiKey = cfg.geminiApiKey,
                    modelName = cfg.modelName,
                    outcomes = plan.outcomes,
                    audioWavBytes = audioWavBytes,
                    textPrompt = null,
                    context = appCtx,
                )
                val spoken = sumRes.getOrElse { err ->
                    turn2Err = "turn2: ${err.message ?: "failed"}"
                    Logx.w(TAG, "HeadlessJarvisRunner Turn 2 failed: ${err.message}")
                    ""
                }.ifBlank {
                    if (turn2Err.isBlank()) turn2Err = "turn2: empty"
                    plan.outcomes.joinToString(". ") { it.detail }
                }
                val preferSpanish = looksSpanish(spoken)
                recordHistory("(car voice)", spoken)
                recordTrace(appCtx, deps, cfg, inputType, audioMs, audioWavBytes?.size ?: 0, turn1Text, calls, plan.outcomes, spoken, preferSpanish, turn2Err)
                deliverReply(appCtx, topic, spoken, preferSpanish, cfg.speakReplies)
            }
        }
    }

    private suspend fun deliverReply(
        appCtx: Context,
        topic: String,
        reply: String,
        preferSpanish: Boolean,
        speak: Boolean,
    ) {
        CarBtBridgeClient.sendVoiceState(appCtx, topic, "speaking", reply.take(130))
        if (speak && reply.isNotBlank()) {
            speakHeadless(appCtx, reply, preferSpanish)
        }
        CarBtBridgeClient.sendVoiceState(appCtx, topic, "idle")
    }

    private suspend fun speakHeadless(appCtx: Context, text: String, preferSpanish: Boolean) {
        val engine = ensureTts(appCtx) ?: return
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val focusReq = requestDuckFocus(am)
        try {
            val locale = if (preferSpanish) Locale("es", "MX") else Locale.US
            runCatching { engine.language = locale }
            withTimeoutOrNull(22_000L) {
                suspendCancellableCoroutine<Unit> { cont ->
                    val uttId = "jarvis_car_${System.currentTimeMillis()}"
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
                    val params = Bundle().apply {
                        putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
                    }
                    val rc = engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, uttId)
                    if (rc != TextToSpeech.SUCCESS && cont.isActive) {
                        cont.resume(Unit)
                    }
                }
            }
        } finally {
            releaseDuckFocus(am, focusReq)
        }
    }

    private suspend fun ensureTts(appCtx: Context): TextToSpeech? {
        val existing: TextToSpeech?
        val readyDef: CompletableDeferred<Boolean>
        synchronized(ttsLock) {
            existing = ttsEngine
            val def = ttsReadyDeferred
            if (existing != null && def != null) {
                readyDef = def
            } else {
                val createdDef = CompletableDeferred<Boolean>()
                ttsReadyDeferred = createdDef
                val created = TextToSpeech(appCtx) { status ->
                    createdDef.complete(status == TextToSpeech.SUCCESS)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    runCatching {
                        created.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build(),
                        )
                    }
                }
                ttsEngine = created
                readyDef = createdDef
            }
        }
        val ok = withTimeoutOrNull(3_000L) { readyDef.await() } == true
        return if (ok) ttsEngine else null
    }

    private fun requestDuckFocus(am: AudioManager?): AudioFocusRequest? {
        if (am == null) return null
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setOnAudioFocusChangeListener { }
                    .build()
                am.requestAudioFocus(req)
                req
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                null
            }
        }.getOrNull()
    }

    private fun releaseDuckFocus(am: AudioManager?, req: AudioFocusRequest?) {
        if (am == null) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && req != null) {
                am.abandonAudioFocusRequest(req)
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        }
    }

    private fun clearPendingConfirm() {
        pendingConfirmCalls = emptyList()
        pendingConfirmAudio = null
        pendingConfirmAtMs = 0L
    }

    private fun recordHistory(user: String, assistant: String) {
        recentTurns += user to assistant.take(400)
        while (recentTurns.size > 3) recentTurns.removeAt(0)
    }

    private fun defaultPreferSpanish(): Boolean =
        Locale.getDefault().language.startsWith("es") || true // Default to ES-MX for Daniel's 7X when ambiguous

    private fun looksSpanish(text: String): Boolean {
        val l = text.lowercase(Locale.ROOT)
        return l.contains('á') || l.contains('é') || l.contains('í') || l.contains('ó') ||
            l.contains('ú') || l.contains('ñ') || l.contains('¿') || l.contains('¡') ||
            listOf(
                "cajuela", "cortinilla", "coche", "listo", "cerrad", "abiert", "grados",
                "batería", "bateria", "carga", "gastado", "este mes", "pesos", "alcanz",
                "llegar", "tienes", "kilómetros", "kilometros", "centinela", "estacion",
                "llantas", "asiento", "espejos", "clima", "suspensión", "suspension",
                "luces", "pantalla", "perfil", "deportivo", "confort", "sí",
            ).any { l.contains(it) }
    }

    private fun recordTrace(
        appCtx: Context,
        deps: Deps,
        cfg: VoiceAssistantConfig,
        inputType: String,
        audioMs: Long,
        audioBytes: Int,
        turn1Text: String,
        toolCalls: List<GeminiVoiceClient.ToolCall>,
        outcomes: List<GeminiVoiceClient.ToolOutcome>,
        finalReply: String,
        spokenSpanish: Boolean,
        error: String,
    ) {
        runCatching {
            val logsState = CarLogsStore.get(appCtx).current()
            val monthly = logsState.monthlySummary()
            val placesCount = FrequentPlacesEngine.analyze(
                trips = logsState.trips,
                trustedZones = deps.config.current().sentryExclusionZones,
                batteryCapacityKwh = logsState.tariffs.batteryCapacityKwh,
                customLabels = FrequentPlacesEngine.loadCustomLabels(appCtx),
                spotOverrides = FrequentPlacesEngine.loadSpotOverrides(appCtx),
                hiddenSpots = FrequentPlacesEngine.loadHiddenSpots(appCtx),
            ).first.count { it.label.isNotBlank() }

            JarvisDebugTrace.recordTurn(
                JarvisDebugTrace.TurnRecord(
                    tsMs = System.currentTimeMillis(),
                    model = cfg.modelName,
                    inputType = inputType,
                    audioMs = audioMs,
                    audioBytes = audioBytes,
                    speechDetected = audioBytes > 44,
                    noiseFloorRms = 0,
                    peakRms = 0,
                    savedPlacesCount = placesCount,
                    monthChargeKwh = String.format(Locale.US, "%.1f", monthly.totalChargedKwh),
                    monthChargeCost = logsState.tariffs.formatMoney(monthly.totalChargeCost),
                    turn1Text = turn1Text.take(240),
                    toolCalls = toolCalls.map { "${it.name}(${it.args})" },
                    toolOutcomes = outcomes.map { "${it.name}:${if (it.ok) "ok" else "err"}:${it.detail.take(140)}" },
                    finalReply = finalReply.take(300),
                    spokenSpanish = spokenSpanish,
                    error = error.take(240),
                ),
            )
        }
    }
}
