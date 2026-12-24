package com.openzeekr.app.voice

import android.app.Activity
import android.content.Intent
import android.os.Build
import com.openzeekr.app.util.Logx
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.ArrayDeque

/**
 * Lightweight in-memory ring buffer of recent Jarvis voice turns and activity launch intents,
 * exported inside Dev Bridge debug bundles (with zero secrets/audio bytes) so voice issues
 * can be diagnosed cleanly from home or the car.
 */
object JarvisDebugTrace {

    private const val MAX_INTENTS = 12
    private const val MAX_TURNS = 10

    data class IntentRecord(
        val tsMs: Long,
        val activity: String,
        val lifecycle: String,
        val action: String,
        val component: String,
        val categories: List<String>,
        val referrer: String,
        val extraKeys: List<String>,
    )

    data class TurnRecord(
        val tsMs: Long,
        val model: String,
        val inputType: String,
        val audioMs: Long,
        val audioBytes: Int,
        val speechDetected: Boolean,
        val noiseFloorRms: Int,
        val peakRms: Int,
        val savedPlacesCount: Int,
        val monthChargeKwh: String,
        val monthChargeCost: String,
        val turn1Text: String,
        val toolCalls: List<String>,
        val toolOutcomes: List<String>,
        val finalReply: String,
        val spokenSpanish: Boolean,
        val error: String,
    )

    private val lock = Any()
    private val intents = ArrayDeque<IntentRecord>(MAX_INTENTS + 1)
    private val turns = ArrayDeque<TurnRecord>(MAX_TURNS + 1)

    fun recordActivityIntent(activity: Activity, lifecycle: String, intent: Intent?) {
        val actName = activity.javaClass.simpleName
        val ref = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            runCatching { activity.referrer?.toString() }.getOrNull().orEmpty()
        } else ""
        val rec = IntentRecord(
            tsMs = System.currentTimeMillis(),
            activity = actName,
            lifecycle = lifecycle,
            action = intent?.action.orEmpty(),
            component = intent?.component?.flattenToShortString().orEmpty(),
            categories = intent?.categories?.sorted().orEmpty(),
            referrer = ref,
            extraKeys = intent?.extras?.keySet()?.sorted().orEmpty(),
        )
        synchronized(lock) {
            intents.addLast(rec)
            while (intents.size > MAX_INTENTS) intents.removeFirst()
        }
        Logx.d(
            "jarvis",
            "Intent $actName.$lifecycle action=${rec.action} comp=${rec.component} ref=${rec.referrer} extras=${rec.extraKeys}",
        )
    }

    fun recordTurn(turn: TurnRecord) {
        synchronized(lock) {
            turns.addLast(turn)
            while (turns.size > MAX_TURNS) turns.removeFirst()
        }
        Logx.d(
            "jarvis",
            "Turn model=${turn.model} in=${turn.inputType} dur=${turn.audioMs}ms peak=${turn.peakRms} floor=${turn.noiseFloorRms} " +
                "tools=${turn.toolCalls} es=${turn.spokenSpanish} err=${turn.error.ifBlank { "none" }} reply=${turn.finalReply.take(120)}",
        )
    }

    fun toBundleJson(cfg: VoiceAssistantConfig, micPermissionGranted: Boolean): JsonObject {
        val intentSnap: List<IntentRecord>
        val turnSnap: List<TurnRecord>
        synchronized(lock) {
            intentSnap = intents.toList()
            turnSnap = turns.toList()
        }
        return buildJsonObject {
            put("model", cfg.modelName)
            put("has_api_key", cfg.hasApiKey)
            put("confirm_trunk_when_parked", cfg.confirmTrunkWhenParked)
            put("speak_replies", cfg.speakReplies)
            put("launcher_alias_enabled", cfg.jarvisLauncherEnabled)
            put("mic_permission_granted", micPermissionGranted)
            put("recent_intents", buildJsonArray {
                for (r in intentSnap) {
                    add(buildJsonObject {
                        put("ts_ms", r.tsMs)
                        put("activity", r.activity)
                        put("lifecycle", r.lifecycle)
                        put("action", r.action)
                        put("component", r.component)
                        put("categories", JsonArray(r.categories.map { JsonPrimitive(it) }))
                        put("referrer", r.referrer)
                        put("extra_keys", JsonArray(r.extraKeys.map { JsonPrimitive(it) }))
                    })
                }
            })
            put("recent_turns", buildJsonArray {
                for (t in turnSnap) {
                    add(buildJsonObject {
                        put("ts_ms", t.tsMs)
                        put("model", t.model)
                        put("input_type", t.inputType)
                        put("audio_ms", t.audioMs)
                        put("audio_bytes", t.audioBytes)
                        put("speech_detected", t.speechDetected)
                        put("noise_floor_rms", t.noiseFloorRms)
                        put("peak_rms", t.peakRms)
                        put("saved_places_count", t.savedPlacesCount)
                        put("month_charge_kwh", t.monthChargeKwh)
                        put("month_charge_cost", t.monthChargeCost)
                        put("turn1_text", t.turn1Text)
                        put("tool_calls", JsonArray(t.toolCalls.map { JsonPrimitive(it) }))
                        put("tool_outcomes", JsonArray(t.toolOutcomes.map { JsonPrimitive(it) }))
                        put("final_reply", t.finalReply)
                        put("spoken_spanish", t.spokenSpanish)
                        if (t.error.isNotBlank()) put("error", t.error)
                    })
                }
            })
        }
    }
}
