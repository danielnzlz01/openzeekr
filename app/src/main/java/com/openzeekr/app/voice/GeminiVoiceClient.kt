package com.openzeekr.app.voice

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Direct REST client for Gemini 3.5 Flash-Lite (`generateContent`) with native inline `audio/wav`
 * input + typed Zeekr 7X function calling.
 */
object GeminiVoiceClient {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val mediaJson = "application/json; charset=utf-8".toMediaType()
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    data class ToolCall(
        val name: String,
        val args: Map<String, String>,
    )

    data class GeminiTurnResponse(
        val text: String,
        val toolCalls: List<ToolCall>,
        val modelContent: JsonObject?,
    )

    data class ToolOutcome(
        val name: String,
        val ok: Boolean,
        val detail: String,
    )

    private val SYSTEM_PROMPT = """
        You are Jarvis, Daniel's concise, natural bilingual (Mexican Spanish & English) in-car voice assistant for his Zeekr 7X EV.
        - Always reply in the SAME language the user spoke (Spanish if they spoke Spanish or Spanglish, English if English).
        - Keep spoken replies ultra-brief (1-2 short natural sentences, no markdown bullets, no asterisks, no emojis).
        - When the user asks to control the car (climate, seats, sunshade, windows, locks, trunk, frunk, charge lid, sentry, valet, lights, AR-HUD), call ALL matching tools immediately in a single turn.
        - When the user asks a question about battery, range/trips, monthly charging costs, Sentry events, parked location, or car status, answer directly using the provided live_vehicle_context JSON (or call get_vehicle_summary if you need formatted totals).
        - Never invent sensor readings or claim an action succeeded before a tool returns ok=true.
        - Temperature is in Celsius (°C, valid 16..28). AR-HUD bitrate is 150..750 kbps in 50 kbps steps.
    """.trimIndent()

    internal fun buildToolDeclarations(): JsonArray = buildJsonArray {
        add(buildJsonObject {
            put("functionDeclarations", buildJsonArray {
                add(fnDecl(
                    name = "set_climate",
                    desc = "Control car A/C, cabin temperature (16-28 C), windshield defrost, or cabin ventilation.",
                    props = mapOf(
                        "ac_on" to ("BOOLEAN" to "Turn A/C on (true) or off (false)."),
                        "temp_c" to ("NUMBER" to "Target temperature in Celsius (16 to 28)."),
                        "defrost_on" to ("BOOLEAN" to "Turn windshield defrost on or off."),
                        "cabin_vent_on" to ("BOOLEAN" to "Turn cabin ventilation fan on or off."),
                    ),
                ))
                add(fnDecl(
                    name = "set_seat_comfort",
                    desc = "Control driver or passenger seat heating/ventilation (levels 0-3) or steering wheel heat.",
                    props = mapOf(
                        "seat" to ("STRING" to "driver or passenger (default driver)."),
                        "heat_level" to ("INTEGER" to "Seat heat level 0 (off) to 3 (max)."),
                        "vent_level" to ("INTEGER" to "Seat cooling/ventilation level 0 (off) to 3 (max)."),
                        "steering_heat_on" to ("BOOLEAN" to "Turn steering wheel heating on or off."),
                    ),
                ))
                add(fnDecl(
                    name = "control_sunshade",
                    desc = "Open or close the panoramic roof sunshade (cortinilla).",
                    props = mapOf("action" to ("STRING" to "open or close")),
                    required = listOf("action"),
                ))
                add(fnDecl(
                    name = "control_windows",
                    desc = "Open, close, or vent all car windows.",
                    props = mapOf("action" to ("STRING" to "open, close, or vent")),
                    required = listOf("action"),
                ))
                add(fnDecl(
                    name = "control_locks",
                    desc = "Lock doors, unlock doors, or close & secure everything (windows, doors, trunk, lock, auto-sentry).",
                    props = mapOf("action" to ("STRING" to "lock, unlock, or secure_all")),
                    required = listOf("action"),
                ))
                add(fnDecl(
                    name = "control_trunk",
                    desc = "Open or close the rear power tailgate / trunk (cajuela).",
                    props = mapOf("action" to ("STRING" to "open or close")),
                    required = listOf("action"),
                ))
                add(fnDecl(
                    name = "control_frunk",
                    desc = "Open the front trunk / hood (cofre).",
                    props = mapOf("action" to ("STRING" to "open")),
                ))
                add(fnDecl(
                    name = "control_charge_lid",
                    desc = "Open or close the charging port lid.",
                    props = mapOf("action" to ("STRING" to "open or close")),
                    required = listOf("action"),
                ))
                add(fnDecl(
                    name = "control_security",
                    desc = "Toggle Sentry Mode (modo centinela) or Valet Mode.",
                    props = mapOf(
                        "sentry_on" to ("BOOLEAN" to "Turn Sentry Mode on or off."),
                        "valet_on" to ("BOOLEAN" to "Turn Valet Mode on or off."),
                    ),
                ))
                add(fnDecl(
                    name = "flash_lights",
                    desc = "Flash the car's exterior lights to locate it (without honking).",
                    props = emptyMap(),
                ))
                add(fnDecl(
                    name = "set_ar_hud",
                    desc = "Switch Radxa AR-HUD stream codec (jpeg crisp vs h264 smooth) or set BT bitrate cap (150-750 kbps).",
                    props = mapOf(
                        "codec" to ("STRING" to "jpeg or h264"),
                        "bitrate_kbps" to ("INTEGER" to "Bitrate cap 150 to 750 in 50 kbps steps"),
                    ),
                ))
                add(fnDecl(
                    name = "get_vehicle_summary",
                    desc = "Read live summary for battery/range, monthly charging costs, Sentry events, parked location, or full status.",
                    props = mapOf("topic" to ("STRING" to "range, costs, sentry, parking, or status")),
                    required = listOf("topic"),
                ))
            })
        })
    }

    private fun fnDecl(
        name: String,
        desc: String,
        props: Map<String, Pair<String, String>>,
        required: List<String> = emptyList(),
    ): JsonObject = buildJsonObject {
        put("name", name)
        put("description", desc)
        if (props.isNotEmpty()) {
            put("parameters", buildJsonObject {
                put("type", "OBJECT")
                put("properties", buildJsonObject {
                    for ((k, td) in props) {
                        put(k, buildJsonObject {
                            put("type", td.first)
                            put("description", td.second)
                        })
                    }
                })
                if (required.isNotEmpty()) {
                    put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
                }
            })
        }
    }

    /** Sends an audio WAV clip (or text fallback) + live car context to Gemini Flash. */
    suspend fun sendUserTurn(
        apiKey: String,
        modelName: String,
        vehicleContextJson: String,
        audioWavBytes: ByteArray? = null,
        textPrompt: String? = null,
    ): Result<GeminiTurnResponse> = withContext(Dispatchers.IO) {
        runCatching {
            require(apiKey.isNotBlank()) { "Set your Gemini API key in Settings -> Jarvis first." }
            val userParts = buildJsonArray {
                add(buildJsonObject {
                    put("text", "live_vehicle_context:\n$vehicleContextJson")
                })
                if (audioWavBytes != null && audioWavBytes.isNotEmpty()) {
                    add(buildJsonObject {
                        put("inlineData", buildJsonObject {
                            put("mimeType", "audio/wav")
                            put("data", Base64.encodeToString(audioWavBytes, Base64.NO_WRAP))
                        })
                    })
                }
                if (!textPrompt.isNullOrBlank()) {
                    add(buildJsonObject { put("text", textPrompt) })
                }
            }
            val bodyObj = buildJsonObject {
                put("systemInstruction", buildJsonObject {
                    put("parts", buildJsonArray { add(buildJsonObject { put("text", SYSTEM_PROMPT) }) })
                })
                put("contents", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("parts", userParts)
                    })
                })
                put("tools", buildToolDeclarations())
                put("generationConfig", buildJsonObject {
                    put("maxOutputTokens", 512)
                })
            }
            executeGenerateContent(apiKey, modelName, bodyObj)
        }
    }

    /**
     * Transcribes a short yes/no audio confirmation clip using Gemini Flash (native audio,
     * handles bilingual ES/EN & cabin noise cleanly).
     */
    suspend fun transcribeConfirmationAudio(
        apiKey: String,
        modelName: String,
        audioWavBytes: ByteArray,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val bodyObj = buildJsonObject {
                put("contents", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("parts", buildJsonArray {
                            add(buildJsonObject {
                                put(
                                    "text",
                                    "Listen to this short voice reply to a confirmation prompt. " +
                                        "Reply with ONLY one word: YES, NO, or UNCLEAR.",
                                )
                            })
                            add(buildJsonObject {
                                put("inlineData", buildJsonObject {
                                    put("mimeType", "audio/wav")
                                    put("data", Base64.encodeToString(audioWavBytes, Base64.NO_WRAP))
                                })
                            })
                        })
                    })
                })
                put("generationConfig", buildJsonObject {
                    put("maxOutputTokens", 256)
                })
            }
            executeGenerateContent(apiKey, modelName, bodyObj).text.trim()
        }
    }

    /** Sends executed tool outcomes back to Gemini for a concise, natural spoken confirmation. */
    suspend fun summarizeToolOutcomes(
        apiKey: String,
        modelName: String,
        vehicleContextJson: String,
        originalModelContent: JsonObject?,
        outcomes: List<ToolOutcome>,
        preferSpanish: Boolean,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val outcomeSummary = outcomes.joinToString("; ") {
                "${it.name}: ${if (it.ok) "OK" else "FAILED"} (${it.detail})"
            }
            val contents = buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", buildJsonArray {
                        add(buildJsonObject {
                            put(
                                "text",
                                "live_vehicle_context:\n$vehicleContextJson\n" +
                                    "Tool execution results: $outcomeSummary\n" +
                                    "Give a 1-sentence natural spoken confirmation in ${if (preferSpanish) "Spanish" else "English"} (no markdown).",
                            )
                        })
                    })
                })
                if (originalModelContent != null) {
                    // Included only if needed; single-turn summary above is faster & avoids thought-signature edge cases.
                }
            }
            val bodyObj = buildJsonObject {
                put("systemInstruction", buildJsonObject {
                    put("parts", buildJsonArray { add(buildJsonObject { put("text", SYSTEM_PROMPT) }) })
                })
                put("contents", contents)
                put("generationConfig", buildJsonObject {
                    put("maxOutputTokens", 300)
                })
            }
            executeGenerateContent(apiKey, modelName, bodyObj).text
        }
    }

    private fun executeGenerateContent(
        apiKey: String,
        modelName: String,
        bodyObj: JsonObject,
    ): GeminiTurnResponse {
        val cleanModel = VoiceAssistantConfig.normalizeModelName(modelName)
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent"
        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .post(bodyObj.toString().toRequestBody(mediaJson))
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val msg = runCatching {
                    json.parseToJsonElement(raw).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                error("Gemini HTTP ${resp.code}${if (!msg.isNullOrBlank()) ": $msg" else ""}")
            }
            return parseGenerateContentResponse(raw)
        }
    }

    internal fun parseGenerateContentResponse(raw: String): GeminiTurnResponse {
        val root = json.parseToJsonElement(raw).jsonObject
        val candidates = root["candidates"]?.jsonArray ?: return GeminiTurnResponse("", emptyList(), null)
        val first = candidates.firstOrNull()?.jsonObject ?: return GeminiTurnResponse("", emptyList(), null)
        val content = first["content"]?.jsonObject ?: return GeminiTurnResponse("", emptyList(), null)
        val parts = content["parts"]?.jsonArray ?: return GeminiTurnResponse("", emptyList(), content)

        val textParts = mutableListOf<String>()
        val calls = mutableListOf<ToolCall>()
        for (el in parts) {
            val part = el.jsonObject
            val isThought = part["thought"]?.jsonPrimitive?.booleanOrNull == true
            if (!isThought) {
                part["text"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    textParts += it
                }
            }
            val fc = part["functionCall"]?.jsonObject
            if (fc != null) {
                val name = fc["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (name.isNotEmpty()) {
                    val argsMap = mutableMapOf<String, String>()
                    fc["args"]?.jsonObject?.forEach { (k, v) ->
                        argsMap[k] = extractPrimitiveString(v)
                    }
                    calls += ToolCall(name = name, args = argsMap)
                }
            }
        }
        return GeminiTurnResponse(
            text = textParts.joinToString(" ").trim(),
            toolCalls = calls,
            modelContent = content,
        )
    }

    private fun extractPrimitiveString(el: JsonElement): String =
        (el as? JsonPrimitive)?.contentOrNull ?: el.toString()
}
