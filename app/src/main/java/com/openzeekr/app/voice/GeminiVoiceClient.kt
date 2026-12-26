package com.openzeekr.app.voice

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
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
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * Direct REST client for Gemini 3.5 Flash-Lite (`generateContent`) with native inline `audio/wav`
 * input + typed Zeekr 7X function calling.
 */
object GeminiVoiceClient {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val mediaJson = "application/json; charset=utf-8".toMediaType()
    private val baseClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Binds Gemini HTTPS requests to a validated internet network (preferring cellular 4G/5G if
     * Wi-Fi lacks internet — e.g. when connected to Radxa's wireless Android Auto AP).
     */
    private fun resolveClient(context: Context?): OkHttpClient {
        val cm = context?.applicationContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return baseClient
        val bestNet = pickValidatedInternetNetwork(cm) ?: return baseClient
        return baseClient.newBuilder()
            .socketFactory(bestNet.socketFactory)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    runCatching { bestNet.getAllByName(hostname).toList() }
                        .getOrElse { Dns.SYSTEM.lookup(hostname) }
            })
            .build()
    }

    private fun pickValidatedInternetNetwork(cm: ConnectivityManager): Network? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        val active = cm.activeNetwork
        val activeCaps = active?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
        if (active != null && activeCaps != null &&
            activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        ) {
            return active
        }
        var validatedCellular: Network? = null
        var anyValidated: Network? = null
        var anyCellularInternet: Network? = null
        for (net in runCatching { cm.allNetworks }.getOrDefault(emptyArray())) {
            val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            if (validated && cellular) validatedCellular = net
            if (validated && anyValidated == null) anyValidated = net
            if (cellular && anyCellularInternet == null) anyCellularInternet = net
        }
        return validatedCellular ?: anyValidated ?: anyCellularInternet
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
        You are Jarvis, Daniel's sharp, data-savvy bilingual (Mexican Spanish & English) in-car voice assistant for his Zeekr 7X EV.
        - Always reply in the SAME language the user spoke (Mexican Spanish if they spoke Spanish or Spanglish, English if English).
        - Plain natural spoken text only: NO markdown, NO bullets, NO asterisks, NO emojis.
        - Style by intent:
          * For ACTION commands (climate, locks, sunshade, seats, etc.): keep confirmation crisp (1 natural sentence with the exact value set, e.g. "Listo, puse el clima a 21 grados y cerré la cortinilla").
          * For QUESTIONS, TRIP RANGE, COSTS, TIRES, ENERGY, or STATUS: be concrete and data-forward (2-3 natural spoken sentences) and ALWAYS include the specific numbers from the tool/context!
            - Trip range: include distance (km), est. duration (min), battery used (% and kWh), estimated cost in MXN, arrival SoC%, and round-trip arrival SoC%.
            - Charging / costs: include total kWh, total MXN, Home vs Public split, cost per km, and avg efficiency (Wh/km) / regen %.
            - Tires: include exact pressures per wheel (front/rear) in the reported unit plus temperatures if available, and flag any warnings.
            - Battery / range: include current SoC%, car estimate vs realistic city/mixed/highway range, and charging power/ETA if charging.
            - Parking / drain / status: include saved place name, parked duration, phantom drain %, cabin & outside temps, and exact open door/window if any.
        - CRITICAL — MULTI-COMMAND CHAINING: If the user asks for 2 or more actions in one sentence (e.g., "cierra la tapa de carga y cierra todas las ventanas", "pon modo deportivo y sube la suspensión", "close the charge lid and roll up all windows"), you MUST emit ALL matching functionCall objects together in this SAME single turn! There is NO second tool-calling round — never emit only the first command.
        - When the user asks to control the car (climate, Smart Climate Hold, seats, massage on/off/intensity, mirrors, camp/theater mode, sunshade, windows, locks, motorized doors, trunk, frunk, charge lid, drive profiles/modes, air suspension height, one-pedal driving, ambient lighting, exterior headlights, center display blackout, volume/media playback, charging/limit/preheat, sentry, valet, fragrance, fridge, lights/horn, camera snapshot, parking memo, AR-HUD), call ALL matching tools immediately in a single turn.
        - Drive profiles: when the user asks for "modo deportivo / perfil sport", "modo normal / perfil default", or "modo confort / perfil comfort", prefer set_drive_profile(profile="sport"|"default"|"comfort") so Acceleration, Steering, Damping, and Brake Assistance all switch together cleanly! Use set_drive_mode only for "snow" or explicit single-mode requests.
        - Air suspension: use control_suspension with height="very_high"|"high"|"standard"|"low"|"very_low" (e.g. "sube la suspensión", "pon la suspensión muy alta", "baja la suspensión").
        - Main display blackout: when the user asks to turn off/darken the main center screen ("apaga la pantalla", "oscurece la pantalla"), call control_display(action="off") — it blacks out the OLED screen while keeping music, Camp Mode, and Jarvis active (tap to wake or say "prende la pantalla").
        - Windows (Mexican Spanish & English):
          * "sube las ventanas", "sube los vidrios", "cierra las ventanas", "roll up the windows" ALWAYS means control_windows(action="close") — NEVER action="open"!
          * "baja las ventanas", "baja los vidrios", "abre las ventanas", "roll down the windows" ALWAYS means control_windows(action="open").
          * "abre/baja las ventanas solo para ventilar", "ventila las ventanas", "deja una rendija", "crack the windows" ALWAYS means control_windows(action="vent") — NEVER action="open".
        - Seat massage: use set_seat_comfort with massage_on=true/false and optional massage_level (1-3, defaults to 3 if user doesn't specify intensity) and seat="driver", "passenger", or "both".
        - When the user asks to physically OPEN or CLOSE a motorized side door (e.g. "abre la puerta del conductor", "cierra la puerta del pasajero"), ALWAYS call control_doors (NEVER use control_locks unlock as a substitute for opening a door — unlock only unlocks latches!).
        - When the user asks if they can reach a saved/frequent place (e.g., "alcanzo a llegar a Casa Yeimi", "cuánto gasto a Casa Suiza"), ALWAYS call check_trip_range with the place name.
        - STRICT HONESTY: Never invent sensor readings and NEVER claim a physical action succeeded unless the exact matching tool returned ok=true. If a tool fails or doesn't exist (for example, the rear-door window roller sunshades are manual-switch-only and not exposed on the car bus — only the panoramic roof sunshade is software-controlled via control_sunshade), say honestly what actually happened or what isn't supported.
        - Temperature is in Celsius (°C, valid 16..28). Charge limit is 50..100%. AR-HUD bitrate is 150..750 kbps in 50 kbps steps.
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
                    name = "control_smart_climate",
                    desc = "Start or stop OpenZeekr Adaptive Smart Climate Hold (rapid cool/heat and hold until driver enters the car).",
                    props = mapOf(
                        "mode" to ("STRING" to "cool, heat, or stop"),
                        "temp_c" to ("NUMBER" to "Optional target hold temperature in Celsius (16 to 28)."),
                    ),
                    required = listOf("mode"),
                ))
                add(fnDecl(
                    name = "set_seat_comfort",
                    desc = "Control driver/passenger seat heating (0-3), ventilation (0-3), seat massage on/off & intensity (0=off, 1-3, defaults to 3 when turning on), or steering wheel heat.",
                    props = mapOf(
                        "seat" to ("STRING" to "driver, passenger, or both (default driver)."),
                        "heat_level" to ("INTEGER" to "Seat heat level 0 (off) to 3 (max)."),
                        "vent_level" to ("INTEGER" to "Seat cooling/ventilation level 0 (off) to 3 (max)."),
                        "massage_on" to ("BOOLEAN" to "Turn seat massage on (true, defaults to level 3 unless massage_level is set) or off (false)."),
                        "massage_level" to ("INTEGER" to "Seat massage intensity 0 (off), 1 (low), 2 (medium), or 3 (high/default)."),
                        "steering_heat_on" to ("BOOLEAN" to "Turn steering wheel heating on or off."),
                    ),
                ))
                add(fnDecl(
                    name = "control_sunshade",
                    desc = "Open or close the panoramic roof sunshade (cortinilla del techo).",
                    props = mapOf("action" to ("STRING" to "open or close")),
                    required = listOf("action"),
                ))
                add(fnDecl(
                    name = "control_windows",
                    desc = "Control all 4 car windows: action='close' for 'sube/cierra las ventanas / roll up', action='open' for 'baja/abre las ventanas / roll down', or action='vent' for 'ventilar / abrir un poco / dejar rendija / crack'.",
                    props = mapOf("action" to ("STRING" to "open, close, or vent")),
                    required = listOf("action"),
                ))
                add(fnDecl(
                    name = "control_locks",
                    desc = "Lock or unlock door latches ONLY (does NOT physically swing doors open), or close & secure everything (windows, doors, trunk, lock, auto-sentry).",
                    props = mapOf("action" to ("STRING" to "lock, unlock, or secure_all")),
                    required = listOf("action"),
                ))
                add(fnDecl(
                    name = "control_doors",
                    desc = "Physically open or close Zeekr 7X motorized automatic side doors (driver, passenger, rear_left, rear_right, or all) with factory obstacle detection active.",
                    props = mapOf(
                        "action" to ("STRING" to "open or close"),
                        "door" to ("STRING" to "driver, passenger, rear_left, rear_right, or all (default driver for open, all for close)."),
                    ),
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
                    desc = "Open or close the charging port lid (tapa de carga).",
                    props = mapOf("action" to ("STRING" to "open or close")),
                    required = listOf("action"),
                ))
                add(fnDecl(
                    name = "set_drive_profile",
                    desc = "Apply one of Daniel's custom synced Zeekr 7X Drive Profiles (sets Acceleration + Steering + Damping + Brake Assistance together): default, sport, or comfort.",
                    props = mapOf("profile" to ("STRING" to "default, sport, or comfort")),
                    required = listOf("profile"),
                ))
                add(fnDecl(
                    name = "set_drive_mode",
                    desc = "Switch the Zeekr 7X master drive mode (modo de manejo): comfort, standard, sport, or snow.",
                    props = mapOf("mode" to ("STRING" to "comfort, standard, sport, or snow")),
                    required = listOf("mode"),
                ))
                add(fnDecl(
                    name = "control_suspension",
                    desc = "Adjust Zeekr 7X air suspension height: very_high, high, standard, low, or very_low (note: very_low is speed-gated when parked).",
                    props = mapOf("height" to ("STRING" to "very_high, high, standard, low, or very_low")),
                    required = listOf("height"),
                ))
                add(fnDecl(
                    name = "control_one_pedal",
                    desc = "Turn One-Pedal Driving (manejo con un pedal / e-Pedal) on or off.",
                    props = mapOf("enabled" to ("BOOLEAN" to "true to enable one-pedal driving, false to disable.")),
                    required = listOf("enabled"),
                ))
                add(fnDecl(
                    name = "control_ambient_light",
                    desc = "Turn interior cabin ambient lighting (iluminación ambiental) on or off.",
                    props = mapOf("enabled" to ("BOOLEAN" to "true to turn ambient lighting on, false to turn off.")),
                    required = listOf("enabled"),
                ))
                add(fnDecl(
                    name = "control_headlights",
                    desc = "Set exterior headlights switch: auto (automáticas), low_beam (luces bajas), position (cuartos/posición), or off (apagadas — parked only).",
                    props = mapOf("mode" to ("STRING" to "auto, low_beam, position, or off")),
                    required = listOf("mode"),
                ))
                add(fnDecl(
                    name = "control_display",
                    desc = "Black out the main center OLED display (off — keeps music, Camp Mode, and Jarvis active; tap screen to wake) or wake it back up (on).",
                    props = mapOf("action" to ("STRING" to "off or on")),
                    required = listOf("action"),
                ))
                add(fnDecl(
                    name = "control_media",
                    desc = "Control music volume (volume_up, volume_down) or playback (play_pause, next, previous).",
                    props = mapOf("action" to ("STRING" to "volume_up, volume_down, play_pause, next, or previous")),
                    required = listOf("action"),
                ))
                add(fnDecl(
                    name = "control_charging",
                    desc = "Start/stop EV charging, change the target charge limit (50-100%), or toggle HV battery preheating.",
                    props = mapOf(
                        "action" to ("STRING" to "start, stop, set_limit, preheat_on, or preheat_off"),
                        "limit_pct" to ("INTEGER" to "Target charge limit percentage (50 to 100) when action=set_limit."),
                    ),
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
                    name = "take_camera_snapshot",
                    desc = "Request a live Sentry 360 camera snapshot from the car (all 4 views or a specific camera).",
                    props = mapOf(
                        "view" to ("STRING" to "all, front, rear, left, or right (default all)."),
                        "quality" to ("STRING" to "quick, standard, or high (default standard)."),
                    ),
                ))
                add(fnDecl(
                    name = "trigger_car_action",
                    desc = "Trigger car-native ECARX quick actions: camp_on, camp_off, camp_toggle, theater_toggle, mirror_fold, smart_comfort, defrost_rear, recirc_toggle, close_doors, or sentry_warn.",
                    props = mapOf(
                        "action" to ("STRING" to "camp_on, camp_off, camp_toggle, theater_toggle, mirror_fold, smart_comfort, defrost_rear, recirc_toggle, close_doors, or sentry_warn"),
                    ),
                    required = listOf("action"),
                ))
                add(fnDecl(
                    name = "control_cabin_extras",
                    desc = "Toggle cabin fragrance diffuser or console refrigerator (cool/heat box).",
                    props = mapOf(
                        "fragrance_on" to ("BOOLEAN" to "Turn cabin fragrance diffuser on or off."),
                        "fridge_on" to ("BOOLEAN" to "Turn console fridge on or off."),
                        "fridge_temp_c" to ("NUMBER" to "Optional fridge target temperature in Celsius (-6 to 50, default 5)."),
                    ),
                ))
                add(fnDecl(
                    name = "signal_car",
                    desc = "Locate or warn around the car using exterior lights and/or horn.",
                    props = mapOf(
                        "mode" to ("STRING" to "flash, honk, or flash_horn (default flash)."),
                    ),
                    required = listOf("mode"),
                ))
                add(fnDecl(
                    name = "save_parking_memo",
                    desc = "Save a parking spot note (e.g. floor, section, spot number) in OpenZeekr Parking Memo.",
                    props = mapOf(
                        "note" to ("STRING" to "Short human-readable parking spot note."),
                    ),
                    required = listOf("note"),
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
                    name = "check_trip_range",
                    desc = "Check if the Zeekr 7X has enough battery to reach a saved Frequent Place or Trusted Area (one-way and round-trip) using historical routes and the personal energy model.",
                    props = mapOf(
                        "destination" to ("STRING" to "Name of the saved/frequent place or trusted area (e.g. Casa Yeimi, Casa Suiza)."),
                        "round_trip" to ("BOOLEAN" to "Whether the user specifically asked about a round trip (ida y vuelta)."),
                    ),
                    required = listOf("destination"),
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
        recentTurns: List<Pair<String, String>> = emptyList(),
        context: Context? = null,
    ): Result<GeminiTurnResponse> = withContext(Dispatchers.IO) {
        runCatching {
            require(apiKey.isNotBlank()) { "Set your Gemini API key in Settings -> Jarvis first." }
            val userParts = buildJsonArray {
                add(buildJsonObject {
                    put("text", "live_vehicle_context:\n$vehicleContextJson")
                })
                if (recentTurns.isNotEmpty()) {
                    val hist = recentTurns.takeLast(3).joinToString("\n") { (u, a) ->
                        "User: $u\nJarvis: $a"
                    }
                    add(buildJsonObject {
                        put("text", "Recent conversation context (for follow-up questions):\n$hist")
                    })
                }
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
                    put("maxOutputTokens", 1024)
                })
            }
            executeGenerateContent(apiKey, modelName, bodyObj, context)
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
        context: Context? = null,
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
                    put("maxOutputTokens", 512)
                })
            }
            executeGenerateContent(apiKey, modelName, bodyObj, context).text.trim()
        }
    }

    /** Sends executed tool outcomes + original user audio/text back to Gemini for a data-rich reply in the user's spoken language. */
    suspend fun summarizeToolOutcomes(
        apiKey: String,
        modelName: String,
        outcomes: List<ToolOutcome>,
        audioWavBytes: ByteArray? = null,
        textPrompt: String? = null,
        context: Context? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val outcomeSummary = outcomes.joinToString("; ") {
                "${it.name}: ${if (it.ok) "OK" else "FAILED"} (${it.detail})"
            }
            val userParts = buildJsonArray {
                if (audioWavBytes != null && audioWavBytes.isNotEmpty()) {
                    add(buildJsonObject {
                        put("inlineData", buildJsonObject {
                            put("mimeType", "audio/wav")
                            put("data", Base64.encodeToString(audioWavBytes, Base64.NO_WRAP))
                        })
                    })
                } else if (!textPrompt.isNullOrBlank()) {
                    add(buildJsonObject {
                        put("text", "User request: $textPrompt")
                    })
                }
                add(buildJsonObject {
                    put(
                        "text",
                        "Car tool results: $outcomeSummary\n" +
                            "Respond naturally in the EXACT SAME language the user spoke (Mexican Spanish if Spanish, English if English). " +
                            "For action confirmations, give 1 crisp sentence with what was set. " +
                            "For trip range or data results, give 2-3 informative spoken sentences that include ALL key numbers (distance km, est. minutes, battery % and kWh used, estimated cost, arrival SoC%, and round-trip arrival SoC%). No markdown or bullet points.",
                    )
                })
            }
            val contents = buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", userParts)
                })
            }
            val bodyObj = buildJsonObject {
                put("systemInstruction", buildJsonObject {
                    put("parts", buildJsonArray { add(buildJsonObject { put("text", SYSTEM_PROMPT) }) })
                })
                put("contents", contents)
                put("generationConfig", buildJsonObject {
                    put("maxOutputTokens", 1024)
                })
            }
            val resp = executeGenerateContent(apiKey, modelName, bodyObj, context, callTimeoutSec = 10L)
            resp.text.ifBlank { error("Empty Turn 2 reply from Gemini") }
        }
    }

    /**
     * Natural spoken fallback used when Turn 2 summary times out or returns empty, avoiding
     * reading raw technical English tool summaries (like `"close driver door · Done (BT)"`) aloud.
     */
    internal fun fallbackOutcomeReply(outcomes: List<ToolOutcome>, preferSpanish: Boolean): String {
        if (outcomes.isEmpty()) {
            return if (preferSpanish) "Listo." else "Done."
        }
        val isDataQuery = outcomes.any { it.name == "check_trip_range" || it.name == "get_vehicle_summary" }
        if (isDataQuery) {
            return outcomes.joinToString(". ") { it.detail }
        }
        return if (outcomes.all { it.ok }) {
            if (preferSpanish) "Listo." else "Done."
        } else {
            if (preferSpanish) "No se pudo completar una de las acciones." else "Couldn't complete one of the actions."
        }
    }

    private fun executeGenerateContent(
        apiKey: String,
        modelName: String,
        bodyObj: JsonObject,
        context: Context? = null,
        callTimeoutSec: Long = 25L,
    ): GeminiTurnResponse {
        val cleanModel = VoiceAssistantConfig.normalizeModelName(modelName)
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent"
        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .post(bodyObj.toString().toRequestBody(mediaJson))
            .build()
        val client = resolveClient(context).let { base ->
            if (callTimeoutSec == 25L) base else base.newBuilder()
                .callTimeout(callTimeoutSec, TimeUnit.SECONDS)
                .readTimeout(callTimeoutSec, TimeUnit.SECONDS)
                .build()
        }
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
