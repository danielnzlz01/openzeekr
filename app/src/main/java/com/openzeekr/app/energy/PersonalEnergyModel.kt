package com.openzeekr.app.energy

import com.openzeekr.app.carlogs.CarLogsState
import com.openzeekr.app.carlogs.TripLogEntry
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class TrafficRegime {
    HEAVY_TRAFFIC,
    CITY,
    ARTERIAL,
    HIGHWAY,
}

enum class ModelConfidence {
    PRIOR,
    CALIBRATING,
    PERSONALIZED,
}

data class UsualSettingsProfile(
    val driveMode: String = "comfort",
    val hvacOn: Boolean = true,
    val hvacSetTempC: Double = 21.5,
    val avgCitySpeedKmh: Double = 28.0,
    val avgMixedSpeedKmh: Double = 46.0,
    val avgHighwaySpeedKmh: Double = 105.0,
)

data class TripQuery(
    val distKm: Double,
    /** Expected duration in seconds (e.g. from Waze TTA or OSRM). When > 0 enables traffic detection! */
    val durationSec: Long = 0L,
    /** Explicit average speed fallback when [durationSec] is unknown. */
    val avgSpeedKmh: Double? = null,
    val elevGainM: Double = 0.0,
    val elevLossM: Double = 0.0,
    val ambientTempC: Double = 21.0,
    val hvacOn: Boolean = true,
    val hvacSetTempC: Double = 21.5,
    /** "comfort", "standard", "sport", or "snow". */
    val driveMode: String = "comfort",
    val batteryCapacityKwh: Double = 100.0,
    val currentSocPct: Int? = null,
    /** Optional historical A->B directional baseline to blend with live conditions. */
    val historicalRouteKwh: Double? = null,
    val historicalRouteSamples: Int = 0,
    /** Optional explicit traffic multiplier override (1.0 = auto from speed/ETA, >1.0 = heavier traffic). */
    val trafficOverrideHeavy: Boolean = false,
)

data class TripEnergyPrediction(
    val kwhUsed: Double,
    val socUsedPct: Double,
    val arrivalSocPct: Int?,
    val roundTripArrivalSocPct: Int?,
    val effectiveWhPerKm: Int,
    val impliedSpeedKmh: Double,
    val trafficRegime: TrafficRegime,
    val baseAndAeroKwh: Double,
    val elevationNetKwh: Double,
    val hvacAndTrafficKwh: Double,
    val driveModeDeltaKwh: Double,
    val usedRouteMemory: Boolean,
    val confidence: ModelConfidence,
)

data class RealisticRangeEstimate(
    val mixedKm: Int,
    val cityKm: Int,
    val highwayKm: Int,
    val mixedWhPerKm: Int,
    val cityWhPerKm: Int,
    val highwayWhPerKm: Int,
    val confidence: ModelConfidence,
)

/**
 * On-device Physics-Informed Personalized EV Energy Model (Zeekr 7X priors + Bayesian MAP Ridge
 * Regression).
 *
 * Why MAP Ridge over black-box deep learning:
 *  - Works accurately on Day 1 using Zeekr 7X physical priors (~2,450 kg SUV, CdA ~0.68 m^2,
 *    60% regen descent recovery, ~1.5 kW HVAC load, ~+14% Sport mode overhead).
 *  - Stitches short trips between charges into multi-trip energy windows so 1% SoC quantization
 *    noise disappears.
 *  - Retrains in < 1 ms on-device in pure Kotlin (8x8 linear system) with zero native ML bloat,
 *    smoothly converging onto your personal driving style, climate habits, and routes.
 */
data class PersonalEnergyModel(
    val weights: DoubleArray,
    val trainedObservations: Int,
    val trainedKm: Double,
    val meanAbsErrorKwh: Double?,
    val confidence: ModelConfidence,
    val usualSettings: UsualSettingsProfile,
    val batteryCapacityKwh: Double,
) {
    /**
     * Predicts energy consumption, SoC drop, and arrival SoC for any trip (live Waze navigation,
     * frequent A->B route, or custom OSRM/Open-Meteo route).
     */
    fun predictTrip(q: TripQuery): TripEnergyPrediction {
        val dist = q.distKm.coerceAtLeast(0.1)
        val battKwh = q.batteryCapacityKwh.coerceIn(40.0, 150.0)

        val rawImpliedSpeed = when {
            q.durationSec >= 30L -> (dist / (q.durationSec / 3600.0)).coerceIn(4.0, 180.0)
            q.avgSpeedKmh != null && q.avgSpeedKmh > 2.0 -> q.avgSpeedKmh.coerceIn(4.0, 180.0)
            else -> usualSettings.avgMixedSpeedKmh
        }
        val effectiveSpeed = if (q.trafficOverrideHeavy) min(rawImpliedSpeed, 16.0) else rawImpliedSpeed
        val effectiveDurHours = when {
            q.trafficOverrideHeavy && q.durationSec > 0L -> max(q.durationSec / 3600.0, dist / 16.0)
            q.trafficOverrideHeavy -> dist / 16.0
            q.durationSec >= 30L -> q.durationSec / 3600.0
            else -> dist / effectiveSpeed
        }

        val regime = classifyTraffic(effectiveSpeed)
        val x = buildQueryFeatures(
            distKm = dist,
            durHours = effectiveDurHours,
            speedKmh = effectiveSpeed,
            elevGainM = q.elevGainM.coerceAtLeast(0.0),
            elevLossM = q.elevLossM.coerceAtLeast(0.0),
            ambientTempC = q.ambientTempC,
            hvacOn = q.hvacOn,
            hvacSetTempC = q.hvacSetTempC,
            driveMode = q.driveMode,
            regime = regime,
        )

        val baseKwh = weights[IDX_BASE] * x[IDX_BASE]
        val aeroKwh = weights[IDX_AERO] * x[IDX_AERO]
        val climbKwh = weights[IDX_CLIMB] * x[IDX_CLIMB]
        val descentKwh = weights[IDX_DESCENT] * x[IDX_DESCENT] // negative feature -> energy recovered
        val hvacKwh = weights[IDX_HVAC] * x[IDX_HVAC]
        val trafficKwh = weights[IDX_TRAFFIC] * x[IDX_TRAFFIC]
        val modeKwh = weights[IDX_SPORT] * x[IDX_SPORT]
        val coldKwh = weights[IDX_COLD] * x[IDX_COLD]

        val physicsKwh = (baseKwh + aeroKwh + climbKwh + descentKwh + hvacKwh + trafficKwh + modeKwh + coldKwh)
            .coerceIn(dist * 0.06, dist * 0.55)

        // Blend with historical A->B directional memory when available, preserving live adjustments
        // (e.g., if user switches to Sport or hits heavy Waze traffic on a familiar commute).
        var usedMemory = false
        val finalKwh = if (q.historicalRouteKwh != null && q.historicalRouteKwh > 0.1 && q.historicalRouteSamples >= 2) {
            usedMemory = true
            // Compute what the physics model would have predicted under *usual* settings for this route
            val usualSpeed = usualSettings.avgMixedSpeedKmh
            val usualRegime = classifyTraffic(usualSpeed)
            val xUsual = buildQueryFeatures(
                distKm = dist,
                durHours = dist / usualSpeed,
                speedKmh = usualSpeed,
                elevGainM = q.elevGainM.coerceAtLeast(0.0),
                elevLossM = q.elevLossM.coerceAtLeast(0.0),
                ambientTempC = q.ambientTempC,
                hvacOn = usualSettings.hvacOn,
                hvacSetTempC = usualSettings.hvacSetTempC,
                driveMode = usualSettings.driveMode,
                regime = usualRegime,
            )
            val usualPhysicsKwh = dot(weights, xUsual).coerceAtLeast(dist * 0.06)
            val liveDeltaKwh = physicsKwh - usualPhysicsKwh
            val alpha = (q.historicalRouteSamples / (q.historicalRouteSamples + 3.0)).coerceIn(0.35, 0.80)
            val blended = alpha * (q.historicalRouteKwh + liveDeltaKwh) + (1.0 - alpha) * physicsKwh
            blended.coerceIn(dist * 0.06, dist * 0.55)
        } else {
            physicsKwh
        }

        val socUsed = (finalKwh / battKwh) * 100.0
        val arrivalSoc = q.currentSocPct?.let { soc ->
            (soc - socUsed).roundToInt().coerceIn(-99, 100)
        }

        // Round-trip reverses climb <-> descent so hilly round-trips are accurately modeled!
        val returnKwh = if (q.currentSocPct != null) {
            val xReturn = buildQueryFeatures(
                distKm = dist,
                durHours = effectiveDurHours,
                speedKmh = effectiveSpeed,
                elevGainM = q.elevLossM.coerceAtLeast(0.0),
                elevLossM = q.elevGainM.coerceAtLeast(0.0),
                ambientTempC = q.ambientTempC,
                hvacOn = q.hvacOn,
                hvacSetTempC = q.hvacSetTempC,
                driveMode = q.driveMode,
                regime = regime,
            )
            dot(weights, xReturn).coerceIn(dist * 0.06, dist * 0.55)
        } else {
            finalKwh
        }
        val roundTripArrival = q.currentSocPct?.let { soc ->
            val totalSoc = ((finalKwh + returnKwh) / battKwh) * 100.0
            (soc - totalSoc).roundToInt().coerceIn(-99, 100)
        }

        val effWh = ((finalKwh * 1000.0) / dist).roundToInt().coerceIn(70, 550)

        return TripEnergyPrediction(
            kwhUsed = finalKwh,
            socUsedPct = socUsed,
            arrivalSocPct = arrivalSoc,
            roundTripArrivalSocPct = roundTripArrival,
            effectiveWhPerKm = effWh,
            impliedSpeedKmh = effectiveSpeed,
            trafficRegime = regime,
            baseAndAeroKwh = baseKwh + aeroKwh + coldKwh,
            elevationNetKwh = climbKwh + descentKwh,
            hvacAndTrafficKwh = hvacKwh + trafficKwh,
            driveModeDeltaKwh = modeKwh,
            usedRouteMemory = usedMemory,
            confidence = confidence,
        )
    }

    /**
     * Estimates realistic remaining driving distance at [currentSocPct] for City, Mixed (your usual),
     * and Highway (110 km/h) conditions using current ambient temperature and your usual car settings.
     */
    fun predictRealisticRange(
        currentSocPct: Int,
        ambientTempC: Double = 21.0,
        driveMode: String = usualSettings.driveMode,
        hvacOn: Boolean = usualSettings.hvacOn,
        hvacSetTempC: Double = usualSettings.hvacSetTempC,
        batteryCapacityKwh: Double = this.batteryCapacityKwh,
    ): RealisticRangeEstimate {
        val soc = currentSocPct.coerceIn(0, 100)
        val usableKwh = (soc / 100.0) * batteryCapacityKwh.coerceIn(40.0, 150.0)
        val probeKm = 50.0

        val cityPred = predictTrip(
            TripQuery(
                distKm = probeKm,
                avgSpeedKmh = usualSettings.avgCitySpeedKmh.coerceIn(18.0, 38.0),
                ambientTempC = ambientTempC,
                hvacOn = hvacOn,
                hvacSetTempC = hvacSetTempC,
                driveMode = driveMode,
                batteryCapacityKwh = batteryCapacityKwh,
            ),
        )
        val mixedPred = predictTrip(
            TripQuery(
                distKm = probeKm,
                avgSpeedKmh = usualSettings.avgMixedSpeedKmh.coerceIn(35.0, 75.0),
                ambientTempC = ambientTempC,
                hvacOn = hvacOn,
                hvacSetTempC = hvacSetTempC,
                driveMode = driveMode,
                batteryCapacityKwh = batteryCapacityKwh,
            ),
        )
        val hwyPred = predictTrip(
            TripQuery(
                distKm = probeKm,
                avgSpeedKmh = 110.0,
                ambientTempC = ambientTempC,
                hvacOn = hvacOn,
                hvacSetTempC = hvacSetTempC,
                driveMode = driveMode,
                batteryCapacityKwh = batteryCapacityKwh,
            ),
        )

        val cityKm = if (cityPred.effectiveWhPerKm > 0) ((usableKwh * 1000.0) / cityPred.effectiveWhPerKm).roundToInt() else 0
        val mixedKm = if (mixedPred.effectiveWhPerKm > 0) ((usableKwh * 1000.0) / mixedPred.effectiveWhPerKm).roundToInt() else 0
        val hwyKm = if (hwyPred.effectiveWhPerKm > 0) ((usableKwh * 1000.0) / hwyPred.effectiveWhPerKm).roundToInt() else 0

        return RealisticRangeEstimate(
            mixedKm = mixedKm.coerceAtLeast(0),
            cityKm = cityKm.coerceAtLeast(0),
            highwayKm = hwyKm.coerceAtLeast(0),
            mixedWhPerKm = mixedPred.effectiveWhPerKm,
            cityWhPerKm = cityPred.effectiveWhPerKm,
            highwayWhPerKm = hwyPred.effectiveWhPerKm,
            confidence = confidence,
        )
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PersonalEnergyModel) return false
        return weights.contentEquals(other.weights) &&
            trainedObservations == other.trainedObservations &&
            trainedKm == other.trainedKm &&
            confidence == other.confidence &&
            usualSettings == other.usualSettings
    }

    override fun hashCode(): Int {
        var r = weights.contentHashCode()
        r = 31 * r + trainedObservations
        r = 31 * r + confidence.hashCode()
        return r
    }

    companion object {
        const val FEATURE_COUNT = 8
        const val IDX_BASE = 0      // kWh/km rolling + base drivetrain (prior 0.145)
        const val IDX_AERO = 1      // kWh per [km * (v/100)^2] aero drag (prior 0.068)
        const val IDX_CLIMB = 2     // kWh per 1000m ascent (prior 7.6 for ~2,450 kg 7X)
        const val IDX_DESCENT = 3   // kWh per 1000m descent (applied to -descent_km; prior 4.5 = ~60% regen)
        const val IDX_HVAC = 4      // kWh per active thermal-hour (prior 1.65)
        const val IDX_TRAFFIC = 5   // kWh per idle/stop-go hour (prior 1.10)
        const val IDX_SPORT = 6     // extra kWh/km in Sport / high-throttle (prior 0.030)
        const val IDX_COLD = 7      // extra kWh/km cold-weather penalty at 0C (prior 0.035)

        // Zeekr 7X AWD / Long-Range SUV physical priors
        val PRIOR_WEIGHTS = doubleArrayOf(
            0.145, // base rolling
            0.068, // aero drag at 100 km/h^2
            7.60,  // climb kWh / 1000m
            4.50,  // regen recovery kWh / 1000m descent
            1.65,  // HVAC active kWh/h
            1.10,  // traffic stop-go / idle kWh/h
            0.030, // Sport mode & spirited throttle extra kWh/km
            0.035, // Cold ambient penalty kWh/km at 0C
        )

        // Regularization strength (higher = stays closer to physics prior until enough data arrives)
        private val PRIOR_LAMBDA = doubleArrayOf(
            35.0,  // base adapts quickly
            40.0,  // aero adapts with highway drives
            20.0,  // climb adapts with hilly drives
            25.0,  // descent regen
            18.0,  // HVAC load
            20.0,  // traffic/idle load
            25.0,  // Sport mode delta
            30.0,  // cold weather
        )

        private val MIN_BOUNDS = doubleArrayOf(0.090, 0.025, 4.5, 1.5, 0.4, 0.2, 0.005, 0.005)
        private val MAX_BOUNDS = doubleArrayOf(0.260, 0.140, 12.0, 6.8, 4.0, 3.0, 0.090, 0.090)

        fun defaultModel(batteryCapacityKwh: Double = 100.0): PersonalEnergyModel =
            PersonalEnergyModel(
                weights = PRIOR_WEIGHTS.copyOf(),
                trainedObservations = 0,
                trainedKm = 0.0,
                meanAbsErrorKwh = null,
                confidence = ModelConfidence.PRIOR,
                usualSettings = UsualSettingsProfile(),
                batteryCapacityKwh = batteryCapacityKwh.coerceIn(40.0, 150.0),
            )

        fun classifyTraffic(speedKmh: Double): TrafficRegime = when {
            speedKmh < 22.0 -> TrafficRegime.HEAVY_TRAFFIC
            speedKmh < 45.0 -> TrafficRegime.CITY
            speedKmh < 78.0 -> TrafficRegime.ARTERIAL
            else -> TrafficRegime.HIGHWAY
        }

        /**
         * Fits the personalized MAP Ridge regression model directly from [CarLogsState] on-device.
         * Fast (< 1 ms for 1,000 trips) and safe at any trip count (0..1000+).
         */
        fun fit(state: CarLogsState): PersonalEnergyModel =
            fit(state.trips, state.tariffs.batteryCapacityKwh)

        fun fit(trips: List<TripLogEntry>, batteryCapacityKwh: Double): PersonalEnergyModel {
            val battKwh = batteryCapacityKwh.coerceIn(40.0, 150.0)
            val usual = learnUsualSettings(trips)
            if (trips.isEmpty()) {
                return defaultModel(battKwh).copy(usualSettings = usual)
            }

            val samples = buildTrainingWindows(trips, battKwh)
            if (samples.isEmpty()) {
                return defaultModel(battKwh).copy(usualSettings = usual)
            }

            // Build normal equations: (X^T W X + Lambda) w = X^T W y + Lambda * w_prior
            val a = Array(FEATURE_COUNT) { DoubleArray(FEATURE_COUNT) }
            val b = DoubleArray(FEATURE_COUNT)

            for (i in 0 until FEATURE_COUNT) {
                a[i][i] = PRIOR_LAMBDA[i]
                b[i] = PRIOR_LAMBDA[i] * PRIOR_WEIGHTS[i]
            }

            val newestSec = samples.maxOf { it.endSec }
            var totalKm = 0.0
            for (obs in samples) {
                totalKm += obs.distKm
                // Weight by distance (reduces 1% SoC quantization error) and gentle recency decay (180d half-life)
                val ageDays = ((newestSec - obs.endSec).coerceAtLeast(0L)) / 86400.0
                val recency = exp(-ageDays / 180.0).coerceIn(0.35, 1.0)
                val weight = (obs.distKm / 10.0).coerceIn(0.4, 5.0) * recency * obs.qualityWeight
                for (i in 0 until FEATURE_COUNT) {
                    val xi = obs.x[i]
                    if (xi == 0.0) continue
                    b[i] += weight * xi * obs.yKwh
                    for (j in i until FEATURE_COUNT) {
                        a[i][j] += weight * xi * obs.x[j]
                    }
                }
            }
            // Symmetrize
            for (i in 0 until FEATURE_COUNT) {
                for (j in 0 until i) {
                    a[i][j] = a[j][i]
                }
            }

            val solved = solveLinearSystem(a, b) ?: PRIOR_WEIGHTS.copyOf()
            val clamped = DoubleArray(FEATURE_COUNT) { i ->
                solved[i].coerceIn(MIN_BOUNDS[i], MAX_BOUNDS[i])
            }
            // Enforce physical sanity: descent recovery never exceeds 82% of climb cost
            if (clamped[IDX_DESCENT] > clamped[IDX_CLIMB] * 0.82) {
                clamped[IDX_DESCENT] = clamped[IDX_CLIMB] * 0.82
            }

            // Compute in-sample MAE for diagnostics
            val mae = samples.map { obs -> abs(dot(clamped, obs.x) - obs.yKwh) }.average()

            val confidence = when {
                samples.size >= 15 && totalKm >= 180.0 -> ModelConfidence.PERSONALIZED
                samples.size >= 3 && totalKm >= 25.0 -> ModelConfidence.CALIBRATING
                else -> ModelConfidence.PRIOR
            }

            return PersonalEnergyModel(
                weights = clamped,
                trainedObservations = samples.size,
                trainedKm = totalKm,
                meanAbsErrorKwh = mae,
                confidence = confidence,
                usualSettings = usual,
                batteryCapacityKwh = battKwh,
            )
        }

        private data class TrainingObs(
            val x: DoubleArray,
            val yKwh: Double,
            val distKm: Double,
            val endSec: Long,
            val qualityWeight: Double,
        )

        /**
         * Produces clean, low-noise training observations by:
         *  1. Using standalone trips with >= 4 km and reliable SoC drop;
         *  2. Stitching consecutive shorter trips (without a recharge in between) into >= 8 km
         *     windows so integer 1% SoC steps average out!
         */
        private fun buildTrainingWindows(
            trips: List<TripLogEntry>,
            battKwh: Double,
        ): List<TrainingObs> {
            val chrono = trips.filter { it.distKm >= 0.4 && it.startSoc in 1..100 && it.endSoc in 0..100 }
                .sortedBy { it.startSec }
            val out = ArrayList<TrainingObs>()

            val acc = ArrayList<TripLogEntry>()
            fun flushWindow() {
                if (acc.isEmpty()) return
                val totalDist = acc.sumOf { it.distKm }
                val first = acc.first()
                val last = acc.last()
                val socDrop = effectiveSocDrop(first, last)
                if (totalDist >= 4.0 && socDrop >= 0.8) {
                    val yKwh = (socDrop / 100.0) * battKwh
                    val whPerKm = (yKwh * 1000.0) / totalDist
                    // Filter physically impossible outliers (e.g. missed charge or sensor glitch)
                    if (whPerKm in 80.0..480.0) {
                        val x = DoubleArray(FEATURE_COUNT)
                        var richScore = 0
                        for (t in acc) {
                            val tx = buildTripFeatures(t)
                            for (i in 0 until FEATURE_COUNT) x[i] += tx[i]
                            if (t.elevGainM != null || t.sumDistV2 != null || t.hvacOnPct != null) richScore++
                        }
                        val hasFractional = first.startSocF != null && last.endSocF != null
                        val quality = (if (richScore > 0) 1.3 else 0.85) * (if (hasFractional) 1.2 else 1.0)
                        out.add(
                            TrainingObs(
                                x = x,
                                yKwh = yKwh,
                                distKm = totalDist,
                                endSec = last.endSec,
                                qualityWeight = quality,
                            ),
                        )
                    }
                }
                acc.clear()
            }

            for (t in chrono) {
                val prev = acc.lastOrNull()
                if (prev != null) {
                    val gapSec = t.startSec - prev.endSec
                    val prevEndSoc = prev.endSocF?.toDouble() ?: prev.endSoc.toDouble()
                    val curStartSoc = t.startSocF?.toDouble() ?: t.startSoc.toDouble()
                    // Break chain if car charged (+2% SoC), lost >3% parked drain, or >18h gap
                    if (curStartSoc > prevEndSoc + 1.5 || prevEndSoc - curStartSoc > 3.0 || gapSec > 18 * 3600L || gapSec < 0L) {
                        flushWindow()
                    }
                }
                acc.add(t)
                val accDist = acc.sumOf { it.distKm }
                val accDrop = effectiveSocDrop(acc.first(), acc.last())
                if ((acc.size == 1 && accDist >= 5.0 && accDrop >= 1.5) || (accDist >= 8.0 && accDrop >= 2.0)) {
                    flushWindow()
                }
            }
            flushWindow()
            return out
        }

        private fun effectiveSocDrop(first: TripLogEntry, last: TripLogEntry): Double {
            val s = first.startSocF?.toDouble() ?: first.startSoc.toDouble()
            val e = last.endSocF?.toDouble() ?: last.endSoc.toDouble()
            return (s - e).coerceAtLeast(0.0)
        }

        private fun buildTripFeatures(t: TripLogEntry): DoubleArray {
            val dist = t.distKm.coerceAtLeast(0.1)
            val durHours = ((t.endSec - t.startSec).coerceAtLeast(30L)) / 3600.0
            val avgSpd = if (t.avgSpeedKmh > 1.0) t.avgSpeedKmh else (dist / durHours).coerceIn(5.0, 160.0)
            val aeroTerm = if (t.sumDistV2 != null && t.sumDistV2 > 0.0) {
                t.sumDistV2 / 10_000.0
            } else {
                // Approximate integral v^2 ds with speed-variance factor (~1.18x average speed squared)
                dist * ((avgSpd / 100.0) * (avgSpd / 100.0)) * 1.18
            }
            // Prefer phone barometer (~0.2 m precision) over GPS altitude (±20 m jitter) when available!
            val climbKm = (t.phoneBaroGainM ?: t.elevGainM ?: 0) / 1000.0
            val descentKm = (t.phoneBaroLossM ?: t.elevLossM ?: 0) / 1000.0

            val outC = t.avgOutC ?: 21.0
            val setC = t.avgHvacSetC ?: 21.5
            val hvacRatio = t.hvacOnPct?.let { (it / 100.0).coerceIn(0.0, 1.0) }
                ?: if (abs(outC - 21.0) > 3.0) 0.85 else 0.50
            val thermalFactor = hvacRatio * (0.45 + (abs(outC - setC) / 15.0).coerceAtMost(1.2))
            val hvacTerm = durHours * thermalFactor

            val idleHours = t.idleSec?.let { it / 3600.0 }
                ?: if (avgSpd < 25.0) durHours * ((25.0 - avgSpd) / 30.0) else 0.0
            val cityStopFactor = if (avgSpd < 30.0) (30.0 - avgSpd) / 30.0 else 0.0
            val trafficTerm = idleHours + durHours * cityStopFactor * 0.45

            val sportRatio = when {
                t.standardPct != null ->
                    ((t.sportPct ?: 0) / 100.0).coerceIn(0.0, 1.0) +
                        (t.standardPct / 100.0).coerceIn(0.0, 1.0) * 0.25
                t.sportPct != null ->
                    (t.sportPct / 100.0).coerceIn(0.0, 1.0) +
                        if (t.driveMode.equals("standard", ignoreCase = true)) {
                            ((100 - t.sportPct).coerceAtLeast(0) / 100.0) * 0.25
                        } else {
                            0.0
                        }
                else -> when (t.driveMode.lowercase()) {
                    "sport" -> 1.0
                    "standard" -> 0.25
                    else -> 0.0
                }
            }
            val throttleBonus = t.avgThrottlePct?.let { ((it - 18.0) / 35.0).coerceIn(0.0, 0.6) } ?: 0.0
            val accelJerkBonus = t.phoneAccelRms?.let { ((it - 0.85) / 1.4).coerceIn(0.0, 0.7) } ?: 0.0
            val sportTerm = dist * (sportRatio + throttleBonus * 0.45 + accelJerkBonus * 0.45)

            val coldTerm = dist * ((15.0 - outC).coerceAtLeast(0.0) / 15.0)

            return doubleArrayOf(
                dist,
                aeroTerm,
                climbKm,
                -descentKm,
                hvacTerm,
                trafficTerm,
                sportTerm,
                coldTerm,
            )
        }

        private fun buildQueryFeatures(
            distKm: Double,
            durHours: Double,
            speedKmh: Double,
            elevGainM: Double,
            elevLossM: Double,
            ambientTempC: Double,
            hvacOn: Boolean,
            hvacSetTempC: Double,
            driveMode: String,
            regime: TrafficRegime,
        ): DoubleArray {
            val speedVarianceFactor = when (regime) {
                TrafficRegime.HEAVY_TRAFFIC -> 1.35
                TrafficRegime.CITY -> 1.25
                TrafficRegime.ARTERIAL -> 1.15
                TrafficRegime.HIGHWAY -> 1.05
            }
            val aeroTerm = distKm * ((speedKmh / 100.0) * (speedKmh / 100.0)) * speedVarianceFactor
            val climbKm = elevGainM / 1000.0
            val descentKm = elevLossM / 1000.0

            val hvacRatio = if (hvacOn) 1.0 else 0.0
            val thermalFactor = hvacRatio * (0.45 + (abs(ambientTempC - hvacSetTempC) / 15.0).coerceAtMost(1.2))
            val hvacTerm = durHours * thermalFactor

            // Heavy traffic (low km, high ETA) adds substantial stop-and-go + idle auxiliary load!
            val trafficTerm = when (regime) {
                TrafficRegime.HEAVY_TRAFFIC -> durHours * (0.65 + ((22.0 - speedKmh).coerceAtLeast(0.0) / 22.0) * 0.45)
                TrafficRegime.CITY -> durHours * 0.28
                TrafficRegime.ARTERIAL -> durHours * 0.08
                TrafficRegime.HIGHWAY -> 0.0
            }

            val modeFactor = when (driveMode.lowercase()) {
                "sport" -> 1.0
                "standard" -> 0.28
                "snow" -> 0.20
                else -> 0.0 // comfort
            }
            val sportTerm = distKm * modeFactor
            val coldTerm = distKm * ((15.0 - ambientTempC).coerceAtLeast(0.0) / 15.0)

            return doubleArrayOf(
                distKm,
                aeroTerm,
                climbKm,
                -descentKm,
                hvacTerm,
                trafficTerm,
                sportTerm,
                coldTerm,
            )
        }

        private fun learnUsualSettings(trips: List<TripLogEntry>): UsualSettingsProfile {
            if (trips.isEmpty()) return UsualSettingsProfile()
            val recent = trips.take(40)
            val modeCounts = recent.mapNotNull { it.driveMode.takeIf(String::isNotBlank) }
                .groupingBy { it.lowercase() }
                .eachCount()
            val usualMode = modeCounts.maxByOrNull { it.value }?.key ?: "comfort"

            val hvacSamples = recent.mapNotNull { it.hvacOnPct }
            val usualHvacOn = if (hvacSamples.isNotEmpty()) hvacSamples.average() >= 40.0 else true
            val setTemps = recent.mapNotNull { it.avgHvacSetC }
            val usualSetTemp = if (setTemps.isNotEmpty()) (setTemps.average() * 2.0).roundToInt() / 2.0 else 21.5

            val citySpds = recent.filter { it.distKm >= 1.5 && it.avgSpeedKmh in 10.0..40.0 }.map { it.avgSpeedKmh }
            val mixedSpds = recent.filter { it.distKm >= 2.0 && it.avgSpeedKmh in 15.0..120.0 }.map { it.avgSpeedKmh }
            val hwySpds = recent.filter { it.distKm >= 5.0 && it.avgSpeedKmh >= 75.0 }.map { it.avgSpeedKmh }

            return UsualSettingsProfile(
                driveMode = usualMode,
                hvacOn = usualHvacOn,
                hvacSetTempC = usualSetTemp,
                avgCitySpeedKmh = if (citySpds.isNotEmpty()) citySpds.average() else 28.0,
                avgMixedSpeedKmh = if (mixedSpds.isNotEmpty()) mixedSpds.average() else 46.0,
                avgHighwaySpeedKmh = if (hwySpds.isNotEmpty()) hwySpds.average() else 105.0,
            )
        }

        private fun dot(w: DoubleArray, x: DoubleArray): Double {
            var s = 0.0
            for (i in w.indices) s += w[i] * x[i]
            return s
        }

        /** Solves A * x = b via Gaussian elimination with partial pivoting (for small 8x8 matrix). */
        private fun solveLinearSystem(aIn: Array<DoubleArray>, bIn: DoubleArray): DoubleArray? {
            val n = bIn.size
            val a = Array(n) { r -> aIn[r].copyOf() }
            val b = bIn.copyOf()
            for (col in 0 until n) {
                var pivotRow = col
                var maxVal = abs(a[col][col])
                for (r in col + 1 until n) {
                    val v = abs(a[r][col])
                    if (v > maxVal) {
                        maxVal = v
                        pivotRow = r
                    }
                }
                if (maxVal < 1e-12) return null
                if (pivotRow != col) {
                    val tmpRow = a[col]; a[col] = a[pivotRow]; a[pivotRow] = tmpRow
                    val tmpB = b[col]; b[col] = b[pivotRow]; b[pivotRow] = tmpB
                }
                val pivot = a[col][col]
                for (r in col + 1 until n) {
                    val factor = a[r][col] / pivot
                    if (factor == 0.0) continue
                    for (c in col until n) {
                        a[r][c] -= factor * a[col][c]
                    }
                    b[r] -= factor * b[col]
                }
            }
            val x = DoubleArray(n)
            for (r in n - 1 downTo 0) {
                var sum = b[r]
                for (c in r + 1 until n) {
                    sum -= a[r][c] * x[c]
                }
                val diag = a[r][r]
                if (abs(diag) < 1e-12) return null
                x[r] = sum / diag
            }
            return x
        }
    }
}
