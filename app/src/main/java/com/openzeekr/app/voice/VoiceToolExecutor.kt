package com.openzeekr.app.voice

import android.content.Context
import com.openzeekr.app.Deps
import com.openzeekr.app.ble.DkBleManager
import com.openzeekr.app.carbridge.CarBridgeStore
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.carbridge.CarRemoteActions
import com.openzeekr.app.carlogs.CarLogsStore
import com.openzeekr.app.hud.WindshieldHudConfig
import com.openzeekr.app.net.model.ServiceParameter
import com.openzeekr.app.parkgate.ParkGateWorker
import com.openzeekr.app.parkgate.ValetModeStore
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.ui.ParkingSpotMemoStore
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * Builds the live Zeekr 7X context snapshot for Gemini 2.5 Flash and executes all Jarvis tool
 * calls against OpenZeekr's real BLE/Cloud/BT engines while enforcing [VoiceSafetyPolicy].
 */
object VoiceToolExecutor {

    private const val TAG = "jarvis"

    sealed interface ExecutionPlan {
        data class Completed(val outcomes: List<GeminiVoiceClient.ToolOutcome>) : ExecutionPlan
        data class Blocked(val reasonEn: String, val reasonEs: String) : ExecutionPlan
        data class NeedsConfirmation(
            val promptEn: String,
            val promptEs: String,
            val pendingCalls: List<GeminiVoiceClient.ToolCall>,
        ) : ExecutionPlan
    }

    fun buildSafetyContext(context: Context, deps: Deps): VoiceSafetyPolicy.VehicleSafetyContext {
        val appCtx = context.applicationContext
        val cfg = VoiceAssistantStore.get(appCtx).current()
        val liveBt = CarBridgeStore.get(appCtx).currentLiveStatus()
        val btConnected = CarBtBridgeClient.isCarBtLinkActive(appCtx)
        val bleReady = deps.ble.state.value == DkBleManager.State.SESSION_READY
        val freshLocalTelemetry = liveBt != null && liveBt.isFresh()
        val atCar = btConnected || bleReady || freshLocalTelemetry

        val cloudSpeed = deps.vehicleState.state.value?.basicVehicleStatus?.speed?.toFloat()
        val speedKmh = liveBt?.speedKmh?.toFloat() ?: cloudSpeed
        val gear = liveBt?.gear

        return VoiceSafetyPolicy.VehicleSafetyContext(
            atCar = atCar,
            gear = gear,
            speedKmh = speedKmh,
            confirmTrunkWhenParked = cfg.confirmTrunkWhenParked,
        )
    }

    /** Compact, token-scrubbed JSON snapshot of current Zeekr 7X state & OpenZeekr stores. */
    fun buildVehicleContextJson(context: Context, deps: Deps): String {
        val appCtx = context.applicationContext
        val safety = buildSafetyContext(appCtx, deps)
        val status = deps.vehicleState.state.value
        val ev = status?.additionalVehicleStatus?.electricVehicleStatus
        val climate = status?.additionalVehicleStatus?.climateStatus
        val ds = status?.additionalVehicleStatus?.drivingSafetyStatus
        val pos = status?.basicVehicleStatus?.position
        val liveBt = CarBridgeStore.get(appCtx).currentLiveStatus()
        val logsState = CarLogsStore.get(appCtx).current()
        val monthly = logsState.monthlySummary()
        val tariffs = logsState.tariffs
        val parkMemo = ParkingSpotMemoStore.get(appCtx).current()
        val sentryStore = SentryNtfyStore.get(appCtx).current()
        val valetActive = ValetModeStore.get(appCtx).current().isValetActive
        val hudCodec = WindshieldHudConfig.getRadxaCodec(appCtx)
        val hudBitrate = WindshieldHudConfig.getRadxaBitrateKbps(appCtx)

        val recentSentry24h = run {
            val cutoffSec = (System.currentTimeMillis() / 1000L) - 24L * 3600L
            sentryStore.events.count { it.timeSec >= cutoffSec }
        }

        val obj = buildJsonObject {
            put("at_car", safety.atCar)
            put("gear", safety.normalizedGear.ifBlank { "unknown" })
            put("speed_kmh", safety.speedKmh?.toInt() ?: 0)
            put("battery_soc_pct", ev?.chargeLevel ?: "unknown")
            put("est_range_km", ev?.distanceToEmptyOnBatteryOnly ?: ev?.distanceToEmptyOnBattery100Soc ?: "unknown")
            put("charging_state", ev?.chargerState ?: "unknown")
            put("cabin_temp_c", climate?.interiorTemp ?: "unknown")
            put("outside_temp_c", climate?.exteriorTemp ?: "unknown")
            put("locked", ds?.centralLockingStatus == "1")
            put("trunk_open", ds?.trunkOpenStatus?.let { it.isNotBlank() && it != "0" } == true)
            put("sentry_active", (liveBt?.sentry ?: 0) > 0)
            put("valet_active", valetActive)
            put("sunshade_step_1_to_26", liveBt?.shadeStep ?: -1)
            put("ar_hud_codec", hudCodec)
            put("ar_hud_bitrate_kbps", hudBitrate)
            put("month_charge_kwh", String.format(Locale.US, "%.1f", monthly.totalChargedKwh))
            put("month_charge_cost", tariffs.formatMoney(monthly.totalChargeCost))
            put("month_trips_count", monthly.tripCount)
            put("month_distance_km", String.format(Locale.US, "%.0f", monthly.totalTripKm))
            put("sentry_events_last_24h", recentSentry24h)
            if (parkMemo.note.isNotBlank()) {
                put("park_memo", parkMemo.note)
            }
            if (pos != null && pos.latitude != null && pos.longitude != null) {
                put("car_gps", String.format(Locale.US, "%.5f,%.5f", pos.latitude, pos.longitude))
            }
        }
        return obj.toString()
    }

    /** Evaluates [VoiceSafetyPolicy] across all calls, then executes if all are allowed (or [confirmed] is true). */
    suspend fun evaluateAndExecute(
        context: Context,
        deps: Deps,
        calls: List<GeminiVoiceClient.ToolCall>,
        confirmed: Boolean = false,
    ): ExecutionPlan = withContext(Dispatchers.IO) {
        if (calls.isEmpty()) {
            return@withContext ExecutionPlan.Completed(emptyList())
        }
        val safetyCtx = buildSafetyContext(context, deps)
        if (!confirmed) {
            for (call in calls) {
                val actionKey = VoiceSafetyPolicy.classifyToolCall(call.name, call.args)
                val decision = VoiceSafetyPolicy.evaluate(actionKey, safetyCtx)
                when (decision.kind) {
                    VoiceSafetyPolicy.DecisionKind.BLOCK -> {
                        Logx.w(TAG, "Blocked ${call.name} (${call.args}): ${decision.reasonEn}")
                        return@withContext ExecutionPlan.Blocked(decision.reasonEn, decision.reasonEs)
                    }
                    VoiceSafetyPolicy.DecisionKind.CONFIRM -> {
                        Logx.d(TAG, "Confirmation required for ${call.name}: ${decision.reasonEn}")
                        return@withContext ExecutionPlan.NeedsConfirmation(
                            promptEn = decision.reasonEn,
                            promptEs = decision.reasonEs,
                            pendingCalls = calls,
                        )
                    }
                    VoiceSafetyPolicy.DecisionKind.ALLOW -> Unit
                }
            }
        }

        val outcomes = calls.map { call ->
            runCatching { executeSingle(context, deps, call) }.getOrElse { err ->
                Logx.w(TAG, "Tool ${call.name} failed: ${err.message}")
                GeminiVoiceClient.ToolOutcome(call.name, false, err.message ?: "error")
            }
        }
        ExecutionPlan.Completed(outcomes)
    }

    private suspend fun executeSingle(
        context: Context,
        deps: Deps,
        call: GeminiVoiceClient.ToolCall,
    ): GeminiVoiceClient.ToolOutcome {
        val appCtx = context.applicationContext
        val args = call.args
        Logx.d(TAG, "Executing tool ${call.name} args=$args")

        return when (call.name) {
            "set_climate" -> {
                val results = mutableListOf<String>()
                var allOk = true
                val acOn = args["ac_on"]?.toBooleanStrictOrNull()
                val tempC = args["temp_c"]?.toDoubleOrNull()?.coerceIn(16.0, 28.0)
                if (acOn == true || tempC != null) {
                    val tempStr = String.format(Locale.US, "%.1f", tempC ?: 22.0)
                    val res = deps.vehicleControl.send(
                        Command.AC_ON,
                        listOf(ServiceParameter("AC.temp", tempStr)),
                    )
                    if (res is CallResult.Ok) results += "AC on at ${tempStr}C" else {
                        allOk = false; results += "AC failed: ${(res as CallResult.Err).message}"
                    }
                } else if (acOn == false) {
                    val res = deps.vehicleControl.send(Command.AC_OFF)
                    if (res is CallResult.Ok) results += "AC off" else {
                        allOk = false; results += "AC off failed"
                    }
                }
                args["defrost_on"]?.toBooleanStrictOrNull()?.let { on ->
                    val res = deps.vehicleControl.send(if (on) Command.DEFROST_ON else Command.DEFROST_OFF)
                    if (res is CallResult.Ok) results += if (on) "defrost on" else "defrost off" else allOk = false
                }
                args["cabin_vent_on"]?.toBooleanStrictOrNull()?.let { on ->
                    val res = deps.vehicleControl.send(if (on) Command.CABIN_ON else Command.CABIN_OFF)
                    if (res is CallResult.Ok) results += if (on) "cabin vent on" else "cabin vent off" else allOk = false
                }
                GeminiVoiceClient.ToolOutcome(call.name, allOk, results.joinToString(", ").ifBlank { "no climate change" })
            }

            "set_seat_comfort" -> {
                val seat = args["seat"]?.lowercase(Locale.US).orEmpty()
                val isPassenger = seat.contains("pass") || seat.contains("copil") || seat.contains("right")
                val results = mutableListOf<String>()
                var allOk = true
                args["heat_level"]?.toIntOrNull()?.coerceIn(0, 3)?.let { lvl ->
                    val code = if (isPassenger) "19" else "11"
                    val params = if (lvl > 0) {
                        listOf(
                            ServiceParameter("SH.$code", "true"),
                            ServiceParameter("SH.$code.level", lvl.toString()),
                            ServiceParameter("SH.$code.duration", "15"),
                        )
                    } else {
                        listOf(ServiceParameter("SH.$code", "false"))
                    }
                    val res = deps.vehicleControl.send(Command.CLIMATE_ZAF, params)
                    if (res is CallResult.Ok) results += "seat heat=$lvl" else allOk = false
                }
                args["vent_level"]?.toIntOrNull()?.coerceIn(0, 3)?.let { lvl ->
                    val key = if (isPassenger) "rce.ventilation.front-right" else "rce.ventilation.front-left"
                    val res = deps.vehicleControl.send(Command.SEAT_COOL_RCE2, listOf(ServiceParameter(key, lvl.toString())))
                    if (res is CallResult.Ok) results += "seat vent=$lvl" else allOk = false
                }
                args["steering_heat_on"]?.toBooleanStrictOrNull()?.let { on ->
                    val res = deps.vehicleControl.send(if (on) Command.STEER_WHEEL_ON else Command.STEER_WHEEL_OFF)
                    if (res is CallResult.Ok) results += if (on) "steering heat on" else "steering heat off" else allOk = false
                }
                GeminiVoiceClient.ToolOutcome(call.name, allOk, results.joinToString(", ").ifBlank { "no seat change" })
            }

            "control_sunshade" -> {
                val action = args["action"]?.lowercase(Locale.US) ?: "close"
                val open = action == "open"
                val ntfy = SentryNtfyStore.get(appCtx).current()
                val btReply = if (ntfy.isConfigured && CarBtBridgeClient.isCarBtLinkActive(appCtx)) {
                    CarBtBridgeClient.sendSunshade(appCtx, ntfy.topic, if (open) "open" else "close", SentryNtfyClient.newRequestId())
                } else null
                if (btReply != null && btReply.ok) {
                    GeminiVoiceClient.ToolOutcome(call.name, true, if (open) "sunshade opened via BT" else "sunshade closed via BT")
                } else {
                    val res = deps.vehicleControl.send(if (open) Command.SUNSHADE_OPEN else Command.SUNSHADE_CLOSE)
                    toOutcome(call.name, res, if (open) "sunshade opened" else "sunshade closed")
                }
            }

            "control_windows" -> {
                val cmd = when (args["action"]?.lowercase(Locale.US)) {
                    "open" -> Command.WINDOW_OPEN
                    "vent" -> Command.WINDOW_VENT
                    else -> Command.WINDOW_CLOSE
                }
                toOutcome(call.name, deps.vehicleControl.send(cmd), cmd.title)
            }

            "control_locks" -> {
                when (args["action"]?.lowercase(Locale.US)) {
                    "unlock" -> toOutcome(call.name, deps.vehicleControl.send(Command.UNLOCK), "unlocked")
                    "secure_all" -> {
                        val out = CarRemoteActions.closeAndSecureAll(appCtx, deps)
                        GeminiVoiceClient.ToolOutcome(call.name, out.ok, out.summary)
                    }
                    else -> toOutcome(call.name, deps.vehicleControl.send(Command.LOCK), "locked")
                }
            }

            "control_trunk" -> {
                val open = args["action"]?.lowercase(Locale.US) == "open"
                val cmd = if (open) Command.TRUNK_OPEN else Command.TRUNK_LOCK
                toOutcome(call.name, deps.vehicleControl.send(cmd), if (open) "trunk opened" else "trunk closed")
            }

            "control_frunk" -> {
                toOutcome(call.name, deps.vehicleControl.send(Command.FRONT_TRUNK), "frunk opened")
            }

            "control_charge_lid" -> {
                val open = args["action"]?.lowercase(Locale.US) == "open"
                val cmd = if (open) Command.CHARGE_LID_OPEN else Command.CHARGE_LID_CLOSE
                toOutcome(call.name, deps.vehicleControl.send(cmd), cmd.title)
            }

            "control_security" -> {
                val parts = mutableListOf<String>()
                var allOk = true
                args["sentry_on"]?.toBooleanStrictOrNull()?.let { on ->
                    val res = deps.vehicleControl.send(if (on) Command.SENTINEL_ON else Command.SENTINEL_OFF)
                    if (res is CallResult.Ok) parts += if (on) "Sentry on" else "Sentry off" else {
                        allOk = false; parts += "Sentry failed: ${(res as CallResult.Err).message}"
                    }
                }
                args["valet_on"]?.toBooleanStrictOrNull()?.let { on ->
                    if (on) {
                        ParkGateWorker.startValetFromUser(appCtx, deviceName = "Jarvis", delaySec = 5)
                        parts += "Valet mode armed"
                    } else {
                        val summary = ParkGateWorker.stopValetFromUser(appCtx)
                        parts += summary?.let { "Valet ended: $it" } ?: "Valet mode off"
                    }
                }
                GeminiVoiceClient.ToolOutcome(call.name, allOk, parts.joinToString(", ").ifBlank { "no change" })
            }

            "flash_lights" -> {
                toOutcome(call.name, deps.vehicleControl.send(Command.FLASH), "lights flashed")
            }

            "set_ar_hud" -> {
                val parts = mutableListOf<String>()
                args["codec"]?.lowercase(Locale.US)?.let { c ->
                    val norm = if (c.contains("264") || c.contains("smooth")) {
                        WindshieldHudConfig.RADXA_CODEC_H264
                    } else {
                        WindshieldHudConfig.RADXA_CODEC_JPEG
                    }
                    WindshieldHudConfig.setRadxaCodec(appCtx, norm)
                    parts += "codec=$norm"
                }
                args["bitrate_kbps"]?.toIntOrNull()?.let { kbps ->
                    val snapped = WindshieldHudConfig.snapRadxaBitrateKbps(kbps)
                    WindshieldHudConfig.setRadxaBitrateKbps(appCtx, snapped)
                    parts += "bitrate=${snapped}kbps"
                }
                val ntfy = SentryNtfyStore.get(appCtx).current()
                val cfgJson = WindshieldHudConfig.toConfigJsonForProfile(appCtx, WindshieldHudConfig.PROFILE_BT_HUD)
                val sent = if (ntfy.isConfigured) {
                    CarBtBridgeClient.sendHudConfig(appCtx, ntfy.topic, cfgJson) ||
                        SentryNtfyClient.publishHudConfig(ntfy.serverUrl, ntfy.topic, cfgJson).isSuccess
                } else false
                GeminiVoiceClient.ToolOutcome(
                    call.name,
                    sent,
                    if (sent) "AR-HUD updated (${parts.joinToString(", ")})" else "saved locally, car unreachable",
                )
            }

            "get_vehicle_summary" -> {
                GeminiVoiceClient.ToolOutcome(call.name, true, buildVehicleContextJson(appCtx, deps))
            }

            else -> GeminiVoiceClient.ToolOutcome(call.name, false, "unknown tool ${call.name}")
        }
    }

    private fun toOutcome(name: String, res: CallResult<*>, okMsg: String): GeminiVoiceClient.ToolOutcome =
        when (res) {
            is CallResult.Ok -> GeminiVoiceClient.ToolOutcome(name, true, okMsg)
            is CallResult.Err -> GeminiVoiceClient.ToolOutcome(name, false, res.message)
        }
}
