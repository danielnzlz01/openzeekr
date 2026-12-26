package com.openzeekr.app.voice

import android.content.Context
import com.openzeekr.app.Deps
import com.openzeekr.app.autosunshade.AutoSunshadeStore
import com.openzeekr.app.ble.DkBleManager
import com.openzeekr.app.carbridge.CarBridgeStore
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.carbridge.CarRemoteActions
import com.openzeekr.app.carlogs.CarLogsStore
import com.openzeekr.app.config.Units
import com.openzeekr.app.energy.DiscoveredPlace
import com.openzeekr.app.energy.FrequentPlacesEngine
import com.openzeekr.app.energy.FrequentRouteSummary
import com.openzeekr.app.energy.PersonalEnergyModel
import com.openzeekr.app.energy.TripQuery
import com.openzeekr.app.hud.RadxaBridgeClient
import com.openzeekr.app.hud.WindshieldHudConfig
import com.openzeekr.app.net.model.ServiceParameter
import com.openzeekr.app.parkeddrain.ParkedDrainStore
import com.openzeekr.app.parkgate.ParkGateWorker
import com.openzeekr.app.parkgate.ValetModeStore
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.sentryntfy.SentryNtfyWorker
import com.openzeekr.app.sentryntfy.SnapshotQuality
import com.openzeekr.app.sentryntfy.SnapshotView
import com.openzeekr.app.smartclimate.SmartClimateStore
import com.openzeekr.app.smartclimate.SmartClimateWorker
import com.openzeekr.app.ui.ParkingSpotMemoStore
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.text.Normalizer
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Builds the live Zeekr 7X context snapshot (including Frequent Places, Trusted Areas,
 * Personalized Realistic Range, TPMS/12V/odometer, Smart Climate, and charging telemetry)
 * for Gemini Flash and executes all Jarvis tool calls while enforcing [VoiceSafetyPolicy].
 */
object VoiceToolExecutor {

    private const val TAG = "jarvis"
    private const val ROAD_FACTOR = 1.28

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

    private fun resolveCarGps(context: Context, deps: Deps): Pair<Double, Double>? {
        val liveBt = CarBridgeStore.get(context.applicationContext).currentLiveStatus()
        if (liveBt != null && liveBt.isFresh() && liveBt.lat != null && liveBt.lon != null &&
            FrequentPlacesEngine.isValidCoord(liveBt.lat, liveBt.lon)
        ) {
            return liveBt.lat to liveBt.lon
        }
        val pos = deps.vehicleState.state.value?.basicVehicleStatus?.position
        val posLat = pos?.latitude
        val posLon = pos?.longitude
        if (posLat != null && posLon != null &&
            FrequentPlacesEngine.isValidCoord(posLat, posLon)
        ) {
            return posLat to posLon
        }
        val memo = ParkingSpotMemoStore.get(context.applicationContext).current()
        if (memo.lat != null && memo.lng != null && FrequentPlacesEngine.isValidCoord(memo.lat, memo.lng)) {
            return memo.lat to memo.lng
        }
        return null
    }

    private fun loadPlacesAndRoutes(
        context: Context,
        deps: Deps,
    ): Pair<List<DiscoveredPlace>, List<FrequentRouteSummary>> {
        val appCtx = context.applicationContext
        val logsState = CarLogsStore.get(appCtx).current()
        val appCfg = deps.config.current()
        return FrequentPlacesEngine.analyze(
            trips = logsState.trips,
            trustedZones = appCfg.sentryExclusionZones,
            batteryCapacityKwh = logsState.tariffs.batteryCapacityKwh,
            customLabels = FrequentPlacesEngine.loadCustomLabels(appCtx),
            spotOverrides = FrequentPlacesEngine.loadSpotOverrides(appCtx),
            hiddenSpots = FrequentPlacesEngine.loadHiddenSpots(appCtx),
        )
    }

    /** Accent- and case-insensitive normalization for fuzzy place matching ("casa yeimi" == "Casa Yeimí"). */
    internal fun normalizePlaceQuery(raw: String): String {
        val decomposed = Normalizer.normalize(raw.trim().lowercase(Locale.ROOT), Normalizer.Form.NFD)
        return decomposed.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace(Regex("[^a-z0-9 ]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /** Matches a spoken destination name against saved Frequent Places & Trusted Areas. */
    internal fun matchSavedPlace(query: String, places: List<DiscoveredPlace>): DiscoveredPlace? {
        val q = normalizePlaceQuery(query)
        if (q.isBlank()) return null
        val named = places.filter { it.label.isNotBlank() }
        if (named.isEmpty()) return null

        // 1) Exact normalized match
        named.firstOrNull { normalizePlaceQuery(it.label) == q }?.let { return it }
        // 2) Substring containment either direction (prefer longest label overlap)
        val containsMatches = named.filter {
            val l = normalizePlaceQuery(it.label)
            l.contains(q) || q.contains(l)
        }
        if (containsMatches.isNotEmpty()) {
            return containsMatches.maxByOrNull { normalizePlaceQuery(it.label).length }
        }
        // 3) Token overlap (handles "la casa de yeimi" -> "Casa Yeimi")
        val qTokens = q.split(' ').filter { it.length >= 2 && it !in setOf("de", "la", "el", "en", "al", "los", "las", "to", "the") }.toSet()
        if (qTokens.isEmpty()) return null
        return named
            .map { p ->
                val pTokens = normalizePlaceQuery(p.label).split(' ').filter { it.length >= 2 }.toSet()
                val overlap = qTokens.intersect(pTokens).size
                p to overlap
            }
            .filter { it.second > 0 }
            .maxByOrNull { it.second }
            ?.first
    }

    /** Compact, token-scrubbed JSON snapshot of current Zeekr 7X state, Frequent Places, and OpenZeekr stores. */
    fun buildVehicleContextJson(context: Context, deps: Deps): String {
        val appCtx = context.applicationContext
        val safety = buildSafetyContext(appCtx, deps)
        val status = deps.vehicleState.state.value
        val ev = status?.additionalVehicleStatus?.electricVehicleStatus
        val climate = status?.additionalVehicleStatus?.climateStatus
        val ds = status?.additionalVehicleStatus?.drivingSafetyStatus
        val maint = status?.additionalVehicleStatus?.maintenanceStatus
        val liveBt = CarBridgeStore.get(appCtx).currentLiveStatus()
        val logsState = CarLogsStore.get(appCtx).current()
        val monthly = logsState.monthlySummary()
        val tariffs = logsState.tariffs
        val parkMemo = ParkingSpotMemoStore.get(appCtx).current()
        val sentryStore = SentryNtfyStore.get(appCtx).current()
        val valetActive = ValetModeStore.get(appCtx).current().isValetActive
        val smartClimate = SmartClimateStore.get(appCtx).current()
        val parkedDrainCfg = ParkedDrainStore.get(appCtx).current()
        val sunshadeCfg = AutoSunshadeStore.get(appCtx).current()
        val cachedRadxa = RadxaBridgeClient.loadSavedLogsSnapshot(appCtx)
        val appCfg = deps.config.current()
        val hudCodec = WindshieldHudConfig.getRadxaCodec(appCtx)
        val hudBitrate = WindshieldHudConfig.getRadxaBitrateKbps(appCtx)
        val nowMs = System.currentTimeMillis()

        val socInt = liveBt?.takeIf { it.isFresh() }?.soc
            ?: ev?.chargeLevel?.toDoubleOrNull()?.roundToInt()
            ?: ev?.stateOfCharge?.toDoubleOrNull()?.roundToInt()
        val ambientC = liveBt?.takeIf { it.isFresh() }?.outC
            ?: climate?.exteriorTemp?.toDoubleOrNull()
            ?: 21.0
        val carGps = resolveCarGps(appCtx, deps)
        val energyModel = PersonalEnergyModel.fit(logsState)
        val realistic = socInt?.let { energyModel.predictRealisticRange(currentSocPct = it, ambientTempC = ambientC) }
        val (places, routes) = loadPlacesAndRoutes(appCtx, deps)
        val currentPlace = carGps?.let { FrequentPlacesEngine.findPlaceContaining(places, it.first, it.second) }

        val recentSentry24h = run {
            val cutoffSec = (nowMs / 1000L) - 24L * 3600L
            sentryStore.events.count { it.timeSec >= cutoffSec }
        }

        val tireWarnings = buildList {
            if (maint?.tyrePreWarningDriver == true) add("FL pressure")
            if (maint?.tyrePreWarningPassenger == true) add("FR pressure")
            if (maint?.tyrePreWarningDriverRear == true) add("RL pressure")
            if (maint?.tyrePreWarningPassengerRear == true) add("RR pressure")
            if (maint?.tyreTempWarningDriver == true) add("FL temp")
            if (maint?.tyreTempWarningPassenger == true) add("FR temp")
            if (maint?.tyreTempWarningDriverRear == true) add("RL temp")
            if (maint?.tyreTempWarningPassengerRear == true) add("RR temp")
        }

        fun fmtTire(kpaRaw: String?, tempC: Double?): String? {
            val kpa = kpaRaw?.toDoubleOrNull()?.takeIf { it > 0.0 } ?: return null
            val pStr = Units.pressure(kpa, appCfg.pressureUnit)
            return if (tempC != null && tempC in -40.0..120.0) {
                "$pStr (${String.format(Locale.US, "%.0f", tempC)}C)"
            } else pStr
        }

        val openDoorsList = buildList {
            liveBt?.takeIf { it.isFresh() }?.let { bt ->
                if (bt.doorDriverOpen) add("driver")
                if (bt.doorPassengerOpen) add("passenger")
                if (bt.doorRearLeftOpen) add("rear-left")
                if (bt.doorRearRightOpen) add("rear-right")
                if (bt.frunkOpen) add("frunk")
                if (bt.trunkOpen) add("trunk")
            }
            if (isEmpty() && ds?.trunkOpenStatus?.let { it.isNotBlank() && it != "0" } == true) {
                add("trunk")
            }
        }

        val openWindowsList = buildList {
            fun checkWin(label: String, posRaw: String?, btPos: Int?) {
                val pct = btPos?.takeIf { it in 0..100 } ?: posRaw?.toIntOrNull()?.takeIf { it in 0..100 }
                if (pct != null && pct > 0) add("$label $pct%")
            }
            checkWin("FL", climate?.winPosDriver, liveBt?.takeIf { it.isFresh() }?.winFL)
            checkWin("FR", climate?.winPosPassenger, liveBt?.takeIf { it.isFresh() }?.winFR)
            checkWin("RL", climate?.winPosDriverRear, liveBt?.takeIf { it.isFresh() }?.winRL)
            checkWin("RR", climate?.winPosPassengerRear, liveBt?.takeIf { it.isFresh() }?.winRR)
        }

        val obj = buildJsonObject {
            put("at_car", safety.atCar)
            put("gear", safety.normalizedGear.ifBlank { "unknown" })
            put("speed_kmh", safety.speedKmh?.toInt() ?: 0)
            put("battery_soc_pct", socInt?.toString() ?: "unknown")
            put("car_est_range_km", liveBt?.takeIf { it.isFresh() }?.rangeKm?.toString()
                ?: ev?.distanceToEmptyOnBatteryOnly ?: ev?.distanceToEmptyOnBattery100Soc ?: "unknown")
            if (realistic != null) {
                put("realistic_range_city_km", realistic.cityKm)
                put("realistic_range_mixed_km", realistic.mixedKm)
                put("realistic_range_highway_km", realistic.highwayKm)
                put("personal_wh_per_km", realistic.mixedWhPerKm)
            }
            liveBt?.takeIf { it.isFresh() }?.battC?.let {
                put("hv_battery_temp_c", String.format(Locale.US, "%.1f", it))
            }
            put("plugged_in", ev?.pluggedIn == true)
            put("charging_active", ev?.chargingActive == true)
            ev?.chargePowerW?.let { put("charging_power_kw", String.format(Locale.US, "%.1f", it / 1000.0)) }
            ev?.timeToFullLabel?.let { put("charging_time_to_full", it) }
            put("charge_limit_pct", appCfg.chargeLimitPct)
            put("cabin_temp_c", liveBt?.takeIf { it.isFresh() }?.cabinC?.let { String.format(Locale.US, "%.1f", it) }
                ?: climate?.interiorTemp ?: "unknown")
            put("outside_temp_c", String.format(Locale.US, "%.1f", ambientC))
            put("ac_on", climate?.acOn == true)
            put("smart_climate_mode", smartClimate.activeMode.name)
            put("smart_climate_target_c", smartClimate.targetTempC)
            put("locked", liveBt?.takeIf { it.isFresh() }?.locked ?: (ds?.centralLockingStatus == "1"))
            put("windows_open", climate?.windowsOpen == true || openWindowsList.isNotEmpty())
            if (openWindowsList.isNotEmpty()) put("open_windows_detail", openWindowsList.joinToString(", "))
            put("trunk_open", ds?.trunkOpenStatus?.let { it.isNotBlank() && it != "0" } == true)
            put("any_door_open", openDoorsList.isNotEmpty())
            if (openDoorsList.isNotEmpty()) put("open_doors_detail", openDoorsList.joinToString(", "))
            put("sentry_active", (liveBt?.sentry ?: 0) > 0)
            put("valet_active", valetActive)
            val shadePct = liveBt?.shadePct ?: climate?.curtainPos?.toIntOrNull()?.takeIf { it in 0..100 }
            if (shadePct != null) put("sunshade_open_pct", shadePct)
            if (sunshadeCfg.lastActionSummary.isNotBlank()) {
                put("auto_sunshade_last", sunshadeCfg.lastActionSummary)
            }
            put("ar_hud_codec", hudCodec)
            put("ar_hud_bitrate_kbps", hudBitrate)
            val dp = CarBridgeStore.get(appCtx).current().driveProfiles
            put("drive_profiles", "default=${dp.defaultProfile.canonical()}, sport=${dp.sportProfile.canonical()}, comfort=${dp.comfortProfile.canonical()}")
            (liveBt?.takeIf { it.isFresh() }?.odoKm ?: maint?.odometer)?.let { put("odometer_km", it) }
            maint?.distanceToService?.let { put("next_service_km", it) }
            maint?.daysToService?.let { put("next_service_days", it) }
            maint?.lowVoltageBattery?.let { put("battery_12v_v", String.format(Locale.US, "%.2f", it)) }
            maint?.lowVoltageBatteryPct?.let { put("battery_12v_pct", it.roundToInt()) }
            liveBt?.usbFreeGb?.let { free ->
                val tot = liveBt.usbTotalGb
                put("usb_dashcam_storage", if (tot != null) String.format(Locale.US, "%.1f/%.0f GB free", free, tot) else String.format(Locale.US, "%.1f GB free", free))
            }
            cachedRadxa?.status?.let { rs ->
                put("radxa_last_status", "v${rs.version}, ${rs.mode} ${rs.bitrateKbps}kbps (${String.format(Locale.US, "%.1f", rs.fps)} fps), CPU ${String.format(Locale.US, "%.1f", rs.cpuTempC)}C")
            }

            // Per-wheel tire pressures & temps
            put("tires_ok", tireWarnings.isEmpty())
            if (tireWarnings.isNotEmpty()) {
                put("tire_warnings", tireWarnings.joinToString(", "))
            }
            val fl = fmtTire(maint?.tyreStatusDriver, maint?.tyreTempDriver)
            val fr = fmtTire(maint?.tyreStatusPassenger, maint?.tyreTempPassenger)
            val rl = fmtTire(maint?.tyreStatusDriverRear, maint?.tyreTempDriverRear)
            val rr = fmtTire(maint?.tyreStatusPassengerRear, maint?.tyreTempPassengerRear)
            if (fl != null || fr != null || rl != null || rr != null) {
                put("tires_detail", buildJsonObject {
                    fl?.let { put("front_left", it) }
                    fr?.let { put("front_right", it) }
                    rl?.let { put("rear_left", it) }
                    rr?.let { put("rear_right", it) }
                })
            }

            // Active parked session & phantom drain averages
            parkedDrainCfg.activeSession?.let { active ->
                put("parked_session", buildJsonObject {
                    put("duration", ParkedDrainStore.formatDuration(active.elapsedMs(nowMs)))
                    active.currentDrainSocPct()?.let { put("drain_soc_pct", String.format(Locale.US, "%.1f", it)) }
                    if (active.zoneLabel.isNotBlank()) put("zone", active.zoneLabel)
                    put("sentry_armed", active.sentryCurrentlyArmed)
                })
            }
            val drainStats = ParkedDrainStore.computeStats(parkedDrainCfg.history, parkedDrainCfg.batteryCapacityKwh)
            if (drainStats.totalSessions > 0) {
                put("parked_drain_averages", buildJsonObject {
                    drainStats.sentryOnAvgPctPerDay?.let { put("sentry_on_pct_per_day", String.format(Locale.US, "%.1f", it)) }
                    drainStats.sentryOffAvgPctPerDay?.let { put("sentry_off_pct_per_day", String.format(Locale.US, "%.1f", it)) }
                    put("sessions_tracked", drainStats.totalSessions)
                })
            }

            // Monthly charging & trip analytics (Home vs Public split + efficiency)
            put("monthly_summary", buildJsonObject {
                put("currency", tariffs.currency)
                put("total_charge_kwh", String.format(Locale.US, "%.1f", monthly.totalChargedKwh))
                put("total_charge_cost", tariffs.formatMoney(monthly.totalChargeCost))
                put("home_sessions", monthly.homeSessions)
                put("home_kwh", String.format(Locale.US, "%.1f", monthly.homeKwh))
                put("home_cost", tariffs.formatMoney(monthly.homeCost))
                put("public_sessions", monthly.publicSessions)
                put("public_kwh", String.format(Locale.US, "%.1f", monthly.publicKwh))
                put("public_cost", tariffs.formatMoney(monthly.publicCost))
                put("blended_rate_per_kwh", tariffs.formatMoney(monthly.blendedRatePerKwh))
                monthly.costPerKm?.let { put("cost_per_km", tariffs.formatMoney(it)) }
                monthly.costPer100Km?.let { put("cost_per_100km", tariffs.formatMoney(it)) }
                put("trips_count", monthly.tripCount)
                put("total_distance_km", String.format(Locale.US, "%.1f", monthly.totalTripKm))
                monthly.avgWhPerKm?.let { put("avg_wh_per_km", it) }
                monthly.avgRegenPct?.let { put("avg_regen_pct", it) }
            })

            // Most recent completed trip & most recent charge session
            logsState.trips.maxByOrNull { it.endSec }?.let { t ->
                val tKwh = t.estimatedKwh(tariffs.batteryCapacityKwh)
                val tCost = tKwh * monthly.blendedRatePerKwh
                put("last_trip", buildJsonObject {
                    if (t.startZone.isNotBlank()) put("from", t.startZone)
                    if (t.endZone.isNotBlank()) put("to", t.endZone)
                    put("dist_km", String.format(Locale.US, "%.1f", t.distKm))
                    put("duration_min", t.durationMin)
                    put("soc_used_pct", String.format(Locale.US, "%.1f", t.socUsedPrecisePct))
                    put("est_kwh", String.format(Locale.US, "%.1f", tKwh))
                    put("est_cost", tariffs.formatMoney(tCost))
                    t.whPerKm(tariffs.batteryCapacityKwh)?.let { put("wh_per_km", it) }
                    put("regen_pct", t.regenPct)
                    put("avg_speed_kmh", String.format(Locale.US, "%.0f", t.avgSpeedKmh))
                })
            }
            logsState.charges.maxByOrNull { it.endSec }?.let { c ->
                val cKwh = c.effectiveKwh(tariffs.batteryCapacityKwh)
                put("last_charge", buildJsonObject {
                    val where = c.chargerName.ifBlank { c.zoneName }.ifBlank { "unknown" }
                    put("location", where)
                    put("is_home", c.isHomeCharge(tariffs.homeZoneName))
                    put("soc_range", "${c.startSoc}%->${c.endSoc}%")
                    put("kwh", String.format(Locale.US, "%.1f", cKwh))
                    put("cost", tariffs.formatMoney(c.effectiveCost(tariffs)))
                    put("duration_min", c.durationMin)
                    c.avgPowerKw(tariffs.batteryCapacityKwh)?.let { put("avg_kw", String.format(Locale.US, "%.1f", it)) }
                })
            }

            put("sentry_events_last_24h", recentSentry24h)
            if (parkMemo.note.isNotBlank()) {
                put("park_memo", parkMemo.note)
            }
            if (currentPlace != null && currentPlace.label.isNotBlank()) {
                put("current_saved_place", currentPlace.label)
            }
            if (carGps != null) {
                put("car_gps", String.format(Locale.US, "%.5f,%.5f", carGps.first, carGps.second))
            }

            // Named Frequent Places & Trusted Areas with estimated distance & SoC from current car GPS
            val namedPlaces = places.filter { it.label.isNotBlank() && FrequentPlacesEngine.isValidCoord(it.lat, it.lon) }.take(20)
            if (namedPlaces.isNotEmpty()) {
                put("saved_places", buildJsonArray {
                    for (p in namedPlaces) {
                        add(buildJsonObject {
                            put("name", p.label)
                            put("trusted", p.isTrustedArea)
                            if (carGps != null) {
                                val straightKm = FrequentPlacesEngine.distanceMeters(carGps.first, carGps.second, p.lat, p.lon) / 1000.0
                                val estDriveKm = if (straightKm < 0.35) 0.0 else straightKm * ROAD_FACTOR
                                put("est_drive_km", String.format(Locale.US, "%.1f", estDriveKm))
                                if (socInt != null && estDriveKm > 0.2) {
                                    val pred = energyModel.predictTrip(
                                        TripQuery(
                                            distKm = estDriveKm,
                                            ambientTempC = ambientC,
                                            batteryCapacityKwh = tariffs.batteryCapacityKwh,
                                            currentSocPct = socInt,
                                        ),
                                    )
                                    put("est_one_way_soc_pct", pred.socUsedPct.roundToInt())
                                    pred.arrivalSocPct?.let { put("est_arrival_soc_pct", it) }
                                    pred.roundTripArrivalSocPct?.let { put("est_round_trip_arrival_soc_pct", it) }
                                }
                            }
                        })
                    }
                })
            }

            // Top recorded A -> B Frequent Routes with real historical km & % SoC
            val namedRoutes = routes.filter { it.originLabel.isNotBlank() && it.destLabel.isNotBlank() }.take(12)
            if (namedRoutes.isNotEmpty()) {
                put("frequent_routes", buildJsonArray {
                    for (r in namedRoutes) {
                        add(buildJsonObject {
                            put("from", r.originLabel)
                            put("to", r.destLabel)
                            put("avg_km", String.format(Locale.US, "%.1f", r.avgDistKm))
                            put("avg_min", r.avgDurationMin)
                            r.avgSocPct?.let { put("avg_soc_pct", String.format(Locale.US, "%.1f", it)) }
                            put("trips", r.tripCount)
                        })
                    }
                })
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

        val outcomes = calls.mapIndexed { index, call ->
            if (index > 0) {
                kotlinx.coroutines.delay(250L)
            }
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

            "control_smart_climate" -> {
                val mode = args["mode"]?.lowercase(Locale.US)?.trim().orEmpty()
                val tempC = args["temp_c"]?.toDoubleOrNull()?.coerceIn(16.0, 28.0)
                if (tempC != null) {
                    SmartClimateStore.get(appCtx).update { it.copy(targetTempC = tempC) }
                }
                when (mode) {
                    "cool" -> {
                        SmartClimateWorker.startMode(appCtx, SmartClimateStore.Mode.COOL)
                        val t = SmartClimateStore.get(appCtx).current().targetTempC
                        GeminiVoiceClient.ToolOutcome(call.name, true, "Smart Climate Cool Hold started (target ${t}C)")
                    }
                    "heat" -> {
                        SmartClimateWorker.startMode(appCtx, SmartClimateStore.Mode.HEAT)
                        val t = SmartClimateStore.get(appCtx).current().targetTempC
                        GeminiVoiceClient.ToolOutcome(call.name, true, "Smart Climate Heat Hold started (target ${t}C)")
                    }
                    "stop", "off" -> {
                        SmartClimateWorker.stopHold(appCtx, sendAcOff = true, reasonSummary = "Stopped by Jarvis")
                        GeminiVoiceClient.ToolOutcome(call.name, true, "Smart Climate Hold stopped")
                    }
                    else -> GeminiVoiceClient.ToolOutcome(call.name, false, "unknown smart climate mode: $mode")
                }
            }

            "set_seat_comfort" -> {
                val seat = args["seat"]?.lowercase(Locale.US).orEmpty()
                val isBoth = seat.contains("both") || seat.contains("ambos") || seat.contains("all") || seat.contains("dos")
                val isPassenger = !isBoth && (seat.contains("pass") || seat.contains("copil") || seat.contains("right"))
                val results = mutableListOf<String>()
                var allOk = true
                args["heat_level"]?.toIntOrNull()?.coerceIn(0, 3)?.let { lvl ->
                    val codes = if (isBoth) listOf("11", "19") else listOf(if (isPassenger) "19" else "11")
                    for (code in codes) {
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
                }
                args["vent_level"]?.toIntOrNull()?.coerceIn(0, 3)?.let { lvl ->
                    val keys = if (isBoth) {
                        listOf("rce.ventilation.front-left", "rce.ventilation.front-right")
                    } else {
                        listOf(if (isPassenger) "rce.ventilation.front-right" else "rce.ventilation.front-left")
                    }
                    for (key in keys) {
                        val res = deps.vehicleControl.send(Command.SEAT_COOL_RCE2, listOf(ServiceParameter(key, lvl.toString())))
                        if (res is CallResult.Ok) results += "seat vent=$lvl" else allOk = false
                    }
                }
                val reqMassageLevel = args["massage_level"]?.toIntOrNull()?.coerceIn(0, 3)
                val reqMassageOn = args["massage_on"]?.toBooleanStrictOrNull()
                val targetMassageLevel: Int? = when {
                    reqMassageLevel != null -> reqMassageLevel
                    reqMassageOn == false -> 0
                    reqMassageOn == true -> 3 // Default to level 3 unless explicit intensity requested
                    else -> null
                }
                if (targetMassageLevel != null) {
                    val targets = when {
                        isBoth -> listOf("driver", "passenger")
                        isPassenger -> listOf("passenger")
                        else -> listOf("driver")
                    }
                    val suffix = if (targetMassageLevel == 0) "off" else targetMassageLevel.toString()
                    for (who in targets) {
                        val actionKey = "massage_${who}_$suffix"
                        val label = if (targetMassageLevel == 0) "$who massage off" else "$who massage level $targetMassageLevel"
                        val out = CarRemoteActions.sendCarAction(appCtx, actionKey, label)
                        if (out.ok) results += label else {
                            allOk = false
                            results += "$label failed: ${out.summary}"
                        }
                    }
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
                val act = args["action"]?.lowercase(Locale.US)?.trim().orEmpty()
                val (btAction, cmd, label) = when (act) {
                    "open" -> Triple("window_open", Command.WINDOW_OPEN, "open windows")
                    "vent" -> Triple("window_vent", Command.WINDOW_VENT, "vent windows")
                    else -> Triple("window_close", Command.WINDOW_CLOSE, "close windows")
                }
                if (CarBtBridgeClient.isCarBtLinkActive(appCtx)) {
                    val btOut = CarRemoteActions.sendCarAction(appCtx, btAction, label)
                    if (btOut.ok) {
                        return GeminiVoiceClient.ToolOutcome(call.name, true, btOut.summary)
                    }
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

            "control_doors" -> {
                val open = args["action"]?.lowercase(Locale.US)?.trim() == "open"
                val door = args["door"]?.lowercase(Locale.US)?.trim().orEmpty()
                    .ifBlank { if (open) "driver" else "all" }
                val carAction = when (door) {
                    "driver", "front_left" -> if (open) "open_driver_door" else "close_driver_door"
                    "passenger", "front_right" -> if (open) "open_passenger_door" else "close_passenger_door"
                    "rear_left", "back_left" -> if (open) "open_rear_left_door" else "close_rear_left_door"
                    "rear_right", "back_right" -> if (open) "open_rear_right_door" else "close_rear_right_door"
                    "all" -> if (open) "open_doors" else "close_doors"
                    else -> if (open) "open_driver_door" else "close_doors"
                }
                val label = (if (open) "open " else "close ") + door.replace('_', ' ') + " door"
                val out = CarRemoteActions.sendCarAction(appCtx, carAction, label)
                GeminiVoiceClient.ToolOutcome(call.name, out.ok, out.summary)
            }

            "control_trunk" -> {
                val open = args["action"]?.lowercase(Locale.US) == "open"
                val cmd = if (open) Command.TRUNK_OPEN else Command.TRUNK_LOCK
                toOutcome(call.name, deps.vehicleControl.send(cmd), if (open) "trunk opened" else "trunk closed")
            }

            "control_frunk" -> {
                if (CarBtBridgeClient.isCarBtLinkActive(appCtx)) {
                    val btOut = CarRemoteActions.sendCarAction(appCtx, "open_frunk", "open frunk")
                    if (btOut.ok) {
                        return GeminiVoiceClient.ToolOutcome(call.name, true, btOut.summary)
                    }
                }
                toOutcome(call.name, deps.vehicleControl.send(Command.FRONT_TRUNK), "frunk opened")
            }

            "control_charge_lid" -> {
                val open = args["action"]?.lowercase(Locale.US) == "open"
                if (CarBtBridgeClient.isCarBtLinkActive(appCtx)) {
                    val btAction = if (open) "charge_port_open" else "charge_port_close"
                    val btOut = CarRemoteActions.sendCarAction(appCtx, btAction, if (open) "open charge lid" else "close charge lid")
                    if (btOut.ok) {
                        return GeminiVoiceClient.ToolOutcome(call.name, true, btOut.summary)
                    }
                }
                val cmd = if (open) Command.CHARGE_LID_OPEN else Command.CHARGE_LID_CLOSE
                toOutcome(call.name, deps.vehicleControl.send(cmd), cmd.title)
            }

            "set_drive_profile" -> {
                val prof = when (args["profile"]?.lowercase(Locale.US)?.trim()) {
                    "sport", "deportivo", "dynamic" -> "sport"
                    "comfort", "confort", "eco" -> "comfort"
                    else -> "default"
                }
                val cfgSpec = CarBridgeStore.get(appCtx).current().driveProfiles.forKey(prof)
                val out = CarRemoteActions.sendCarAction(appCtx, "drive_profile_$prof", "drive profile $prof")
                val brakeDeferred = out.summary.contains("brake=deferred", ignoreCase = true)
                val detail = if (out.ok) {
                    if (brakeDeferred) {
                        "Applied $prof profile (accel=${cfgSpec.accel}, steering=${cfgSpec.steer}, damping=${cfgSpec.damp}). " +
                            "Brake assistance (${cfgSpec.brake}) is queued and will apply automatically at 0 km/h in Drive."
                    } else {
                        "Applied $prof profile (accel=${cfgSpec.accel}, steering=${cfgSpec.steer}, damping=${cfgSpec.damp}, brake=${cfgSpec.brake})"
                    }
                } else {
                    out.summary
                }
                GeminiVoiceClient.ToolOutcome(call.name, out.ok, detail)
            }

            "set_drive_mode" -> {
                val mode = when (args["mode"]?.lowercase(Locale.US)?.trim()) {
                    "comfort", "confort", "eco" -> "comfort"
                    "sport", "deportivo", "dynamic" -> "sport"
                    "snow", "nieve" -> "snow"
                    else -> "standard"
                }
                val out = CarRemoteActions.sendCarAction(appCtx, "drive_mode_$mode", "drive mode $mode")
                GeminiVoiceClient.ToolOutcome(call.name, out.ok, out.summary)
            }

            "control_suspension" -> {
                val h = when (args["height"]?.lowercase(Locale.US)?.trim()) {
                    "very_high", "muy_alta", "max", "highest" -> "very_high"
                    "high", "alta", "up", "subir" -> "high"
                    "low", "baja", "down", "bajar" -> "low"
                    "very_low", "muy_baja", "min", "lowest" -> "very_low"
                    else -> "standard"
                }
                val out = CarRemoteActions.sendCarAction(appCtx, "suspension_$h", "suspension $h")
                GeminiVoiceClient.ToolOutcome(call.name, out.ok, out.summary)
            }

            "control_one_pedal" -> {
                val on = args["enabled"]?.toBooleanStrictOrNull() ?: true
                val out = CarRemoteActions.sendCarAction(
                    appCtx,
                    if (on) "one_pedal_on" else "one_pedal_off",
                    if (on) "one-pedal on" else "one-pedal off",
                )
                GeminiVoiceClient.ToolOutcome(call.name, out.ok, out.summary)
            }

            "control_ambient_light" -> {
                val on = args["enabled"]?.toBooleanStrictOrNull() ?: true
                val out = CarRemoteActions.sendCarAction(
                    appCtx,
                    if (on) "ambient_light_on" else "ambient_light_off",
                    if (on) "ambient lighting on" else "ambient lighting off",
                )
                GeminiVoiceClient.ToolOutcome(call.name, out.ok, out.summary)
            }

            "control_headlights" -> {
                val mode = when (args["mode"]?.lowercase(Locale.US)?.trim()) {
                    "off", "apagadas" -> "off"
                    "position", "cuartos", "parking" -> "position"
                    "low", "low_beam", "bajas", "on" -> "low"
                    else -> "auto"
                }
                val out = CarRemoteActions.sendCarAction(appCtx, "headlights_$mode", "headlights $mode")
                GeminiVoiceClient.ToolOutcome(call.name, out.ok, out.summary)
            }

            "control_display" -> {
                val off = args["action"]?.lowercase(Locale.US)?.trim() == "off"
                val out = CarRemoteActions.sendCarAction(
                    appCtx,
                    if (off) "display_off" else "display_on",
                    if (off) "center display blackout on" else "center display awake",
                )
                GeminiVoiceClient.ToolOutcome(call.name, out.ok, out.summary)
            }

            "control_media" -> {
                val act = args["action"]?.lowercase(Locale.US)?.trim().orEmpty()
                when (act) {
                    "volume_up", "volume_down" -> {
                        val out = CarRemoteActions.sendCarAction(appCtx, act, act.replace('_', ' '))
                        GeminiVoiceClient.ToolOutcome(call.name, out.ok, out.summary)
                    }
                    "play_pause", "next", "previous" -> {
                        val keyCode = when (act) {
                            "next" -> android.view.KeyEvent.KEYCODE_MEDIA_NEXT
                            "previous" -> android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
                            else -> android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                        }
                        // Dispatch on phone AudioManager (controls Spotify/YouTube Music over AA/BT) + best-effort car media key
                        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                        val now = android.os.SystemClock.uptimeMillis()
                        val phoneDispatched = if (am != null) {
                            runCatching {
                                am.dispatchMediaKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, keyCode, 0))
                                am.dispatchMediaKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, keyCode, 0))
                                true
                            }.getOrDefault(false)
                        } else false
                        if (!phoneDispatched && CarBtBridgeClient.isCarBtLinkActive(appCtx)) {
                            val out = CarRemoteActions.sendCarAction(appCtx, "media_$act", "media $act")
                            GeminiVoiceClient.ToolOutcome(call.name, out.ok, out.summary)
                        } else {
                            GeminiVoiceClient.ToolOutcome(call.name, phoneDispatched, "media $act")
                        }
                    }
                    else -> GeminiVoiceClient.ToolOutcome(call.name, false, "unknown media action: $act")
                }
            }

            "control_charging" -> {
                when (args["action"]?.lowercase(Locale.US)?.trim()) {
                    "start" -> toOutcome(call.name, deps.vehicleControl.send(Command.CHARGING_ON), "charging started")
                    "stop" -> toOutcome(call.name, deps.vehicleControl.send(Command.CHARGING_OFF), "charging stopped")
                    "set_limit" -> {
                        val pct = (args["limit_pct"]?.toIntOrNull() ?: 80).coerceIn(50, 100)
                        val res = deps.vehicleControl.send(
                            Command.SET_CHARGE_SOC,
                            listOf(ServiceParameter("soc", (pct * 10).toString())),
                        )
                        if (res is CallResult.Ok) {
                            deps.config.update { it.copy(chargeLimitPct = pct) }
                        }
                        toOutcome(call.name, res, "charge limit set to $pct%")
                    }
                    "preheat_on" -> toOutcome(call.name, deps.vehicleControl.send(Command.BATTERY_PREHEAT_ON), "battery preheat on")
                    "preheat_off" -> toOutcome(call.name, deps.vehicleControl.send(Command.BATTERY_PREHEAT_OFF), "battery preheat off")
                    else -> GeminiVoiceClient.ToolOutcome(call.name, false, "unknown charging action")
                }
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

            "take_camera_snapshot" -> {
                val ntfy = SentryNtfyStore.get(appCtx).current()
                if (!ntfy.isConfigured) {
                    GeminiVoiceClient.ToolOutcome(call.name, false, "Sentry bridge not configured")
                } else {
                    val view = SnapshotView.fromWire(args["view"])
                    val quality = SnapshotQuality.fromWire(args["quality"])
                    SentryNtfyWorker.enqueueManualCommand(appCtx, "snap", view, quality, armSentryFirst = false)
                    GeminiVoiceClient.ToolOutcome(call.name, true, "Requested ${view.wire} camera snapshot (${quality.wire}); notification will arrive shortly")
                }
            }

            "trigger_car_action" -> {
                val action = args["action"]?.lowercase(Locale.US)?.trim().orEmpty()
                if (action == "sentry_warn") {
                    SentryNtfyWorker.enqueueWarnPreset(appCtx)
                    GeminiVoiceClient.ToolOutcome(call.name, true, "Sentry voice warning triggered")
                } else {
                    val out = CarRemoteActions.sendCarAction(appCtx, action, action.replace('_', ' '))
                    GeminiVoiceClient.ToolOutcome(call.name, out.ok, out.summary)
                }
            }

            "control_cabin_extras" -> {
                val parts = mutableListOf<String>()
                var allOk = true
                args["fragrance_on"]?.toBooleanStrictOrNull()?.let { on ->
                    val res = deps.vehicleControl.send(if (on) Command.FRAGRANCE_ON else Command.FRAGRANCE_OFF)
                    if (res is CallResult.Ok) parts += if (on) "fragrance on" else "fragrance off" else allOk = false
                }
                args["fridge_on"]?.toBooleanStrictOrNull()?.let { on ->
                    val res = if (on) {
                        val temp = args["fridge_temp_c"]?.toDoubleOrNull()?.coerceIn(-6.0, 50.0) ?: 5.0
                        deps.vehicleControl.send(
                            Command.FRIDGE_ON,
                            listOf(ServiceParameter("zae.temp", String.format(Locale.US, "%.1f", temp))),
                        )
                    } else {
                        deps.vehicleControl.send(Command.FRIDGE_OFF)
                    }
                    if (res is CallResult.Ok) parts += if (on) "fridge on" else "fridge off" else allOk = false
                }
                GeminiVoiceClient.ToolOutcome(call.name, allOk, parts.joinToString(", ").ifBlank { "no change" })
            }

            "signal_car", "flash_lights" -> {
                val mode = args["mode"]?.lowercase(Locale.US)?.trim() ?: "flash"
                val cmd = when (mode) {
                    "honk", "horn" -> Command.HONK
                    "flash_horn", "both" -> Command.FLASH_HORN
                    else -> Command.FLASH
                }
                toOutcome(call.name, deps.vehicleControl.send(cmd), cmd.title)
            }

            "save_parking_memo" -> {
                val note = args["note"]?.trim().orEmpty()
                if (note.isBlank()) {
                    GeminiVoiceClient.ToolOutcome(call.name, false, "empty parking memo")
                } else {
                    val gps = resolveCarGps(appCtx, deps)
                    ParkingSpotMemoStore.get(appCtx).saveNote(note, gps?.first, gps?.second)
                    GeminiVoiceClient.ToolOutcome(call.name, true, "Saved parking memo: $note")
                }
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

            "check_trip_range" -> {
                val destQuery = args["destination"]?.trim().orEmpty()
                val (places, routes) = loadPlacesAndRoutes(appCtx, deps)
                val matched = matchSavedPlace(destQuery, places)
                if (matched == null) {
                    val available = places.mapNotNull { it.label.takeIf(String::isNotBlank) }.take(8).joinToString(", ")
                    GeminiVoiceClient.ToolOutcome(
                        call.name,
                        false,
                        "Place '$destQuery' not found in saved Frequent Places or Trusted Areas. Known places: ${available.ifBlank { "none" }}",
                    )
                } else {
                    val carGps = resolveCarGps(appCtx, deps)
                    val liveBt = CarBridgeStore.get(appCtx).currentLiveStatus()
                    val ev = deps.vehicleState.state.value?.additionalVehicleStatus?.electricVehicleStatus
                    val climate = deps.vehicleState.state.value?.additionalVehicleStatus?.climateStatus
                    val socInt = liveBt?.takeIf { it.isFresh() }?.soc
                        ?: ev?.chargeLevel?.toDoubleOrNull()?.roundToInt()
                        ?: ev?.stateOfCharge?.toDoubleOrNull()?.roundToInt()
                    val ambientC = liveBt?.takeIf { it.isFresh() }?.outC
                        ?: climate?.exteriorTemp?.toDoubleOrNull()
                        ?: 21.0
                    val logsState = CarLogsStore.get(appCtx).current()
                    val energyModel = PersonalEnergyModel.fit(logsState)

                    val originPlace = carGps?.let { FrequentPlacesEngine.findPlaceContaining(places, it.first, it.second) }
                    val histRoute = if (originPlace != null) {
                        routes.firstOrNull { it.originId == originPlace.id && it.destId == matched.id }
                            ?: routes.firstOrNull { it.originId == matched.id && it.destId == originPlace.id }
                    } else null

                    val straightKm = carGps?.let {
                        FrequentPlacesEngine.distanceMeters(it.first, it.second, matched.lat, matched.lon) / 1000.0
                    }
                    val distKm = histRoute?.avgDistKm ?: straightKm?.let { if (it < 0.35) 0.0 else it * ROAD_FACTOR }

                    if (distKm == null) {
                        GeminiVoiceClient.ToolOutcome(call.name, false, "Current car GPS unavailable to calculate distance to ${matched.label}")
                    } else if (distKm < 0.35) {
                        GeminiVoiceClient.ToolOutcome(call.name, true, "Car is already at ${matched.label} (SoC ${socInt ?: "?"}%)")
                    } else {
                        val pred = energyModel.predictTrip(
                            TripQuery(
                                distKm = distKm,
                                durationSec = (histRoute?.avgDurationMin ?: 0) * 60L,
                                elevGainM = histRoute?.avgElevGainM ?: 0.0,
                                elevLossM = histRoute?.avgElevLossM ?: 0.0,
                                ambientTempC = ambientC,
                                batteryCapacityKwh = logsState.tariffs.batteryCapacityKwh,
                                currentSocPct = socInt,
                                historicalRouteKwh = histRoute?.avgKwh,
                                historicalRouteSamples = histRoute?.tripCount ?: 0,
                            ),
                        )
                        val monthly = logsState.monthlySummary()
                        val tariffs = logsState.tariffs
                        val oneWayCost = pred.kwhUsed * monthly.blendedRatePerKwh
                        val roundTripCost = oneWayCost * 2.0
                        val estMin = histRoute?.avgDurationMin?.takeIf { it > 0 }
                            ?: ((distKm / pred.impliedSpeedKmh.coerceIn(25.0, 100.0)) * 60.0).roundToInt().coerceAtLeast(1)
                        val detail = buildString {
                            append("Destination=${matched.label}, ")
                            originPlace?.label?.takeIf(String::isNotBlank)?.let { append("origin=$it, ") }
                            append("distance=${String.format(Locale.US, "%.1f", distKm)} km ")
                            append(if (histRoute != null) "(from ${histRoute.tripCount} recorded trips), " else "(estimated road distance), ")
                            append("estDurationMin=$estMin min, ")
                            append("currentSoC=${socInt ?: "?"}%, ")
                            append("oneWayUsed=${String.format(Locale.US, "%.1f", pred.socUsedPct)}% (${String.format(Locale.US, "%.1f", pred.kwhUsed)} kWh, ${tariffs.formatMoney(oneWayCost)} ${tariffs.currency}), ")
                            append("efficiency=${pred.effectiveWhPerKm} Wh/km, ")
                            if (histRoute != null && (histRoute.avgElevGainM >= 20.0 || histRoute.avgElevLossM >= 20.0)) {
                                append("elevation=+${histRoute.avgElevGainM.roundToInt()}m/-${histRoute.avgElevLossM.roundToInt()}m, ")
                            }
                            pred.arrivalSocPct?.let {
                                append("arrivalSoC=$it%, canReachOneWay=${it >= 5}, ")
                            }
                            pred.roundTripArrivalSocPct?.let {
                                append("roundTripCost=${tariffs.formatMoney(roundTripCost)} ${tariffs.currency}, roundTripArrivalSoC=$it%, canReachRoundTrip=${it >= 5}")
                            }
                        }
                        GeminiVoiceClient.ToolOutcome(call.name, true, detail)
                    }
                }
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
