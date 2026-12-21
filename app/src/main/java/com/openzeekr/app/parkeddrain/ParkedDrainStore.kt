package com.openzeekr.app.parkeddrain

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class ActiveParkSession(
    val startTimeMs: Long,
    val startSocPct: Double? = null,
    val startRangeKm: Double? = null,
    val startExteriorTempC: Double? = null,
    val startInteriorTempC: Double? = null,
    val startOdometerKm: Int? = null,
    val lastUpdateTimeMs: Long = startTimeMs,
    val lastSocPct: Double? = startSocPct,
    val lastRangeKm: Double? = startRangeKm,
    val lastExteriorTempC: Double? = startExteriorTempC,
    val lastOdometerKm: Int? = startOdometerKm,
    val zoneLabel: String = "",
    val sentryArmed: Boolean = false,
    val sentryCurrentlyArmed: Boolean = sentryArmed,
    val sentryStateSinceMs: Long = startTimeMs,
    val sentryArmedDurationMs: Long = 0L,
    val overheatTriggered: Boolean = false,
    val wasCharged: Boolean = false,
    val highDrainAlerted: Boolean = false,
    val pendingEndAtMs: Long = 0L,
) {
    fun elapsedMs(nowMs: Long): Long = (nowMs - startTimeMs).coerceAtLeast(0L)

    fun totalSentryArmedMs(nowMs: Long): Long {
        val tail = if (sentryCurrentlyArmed) (nowMs - sentryStateSinceMs).coerceAtLeast(0L) else 0L
        return (sentryArmedDurationMs + tail).coerceAtMost(elapsedMs(nowMs))
    }

    /** Records an exact ON/OFF transition, accruing elapsed Sentry ON milliseconds cleanly. */
    fun withSentryState(armed: Boolean, nowMs: Long): ActiveParkSession {
        val clampedNow = nowMs.coerceAtLeast(sentryStateSinceMs)
        val accrued = if (sentryCurrentlyArmed) {
            sentryArmedDurationMs + (clampedNow - sentryStateSinceMs).coerceAtLeast(0L)
        } else {
            sentryArmedDurationMs
        }
        return copy(
            sentryArmed = armed,
            sentryCurrentlyArmed = armed,
            sentryStateSinceMs = clampedNow,
            sentryArmedDurationMs = accrued,
        )
    }

    fun currentDrainSocPct(): Double? {
        val s = startSocPct ?: return null
        val e = lastSocPct ?: return null
        return (s - e).coerceAtLeast(0.0)
    }

    fun currentRatePctPerHour(nowMs: Long): Double? {
        val drain = currentDrainSocPct() ?: return null
        val hours = elapsedMs(nowMs) / 3_600_000.0
        if (hours < 0.25) return null
        return drain / hours
    }
}

data class ParkedDrainSession(
    val id: Long,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val startSocPct: Double,
    val endSocPct: Double,
    val startRangeKm: Double? = null,
    val endRangeKm: Double? = null,
    val avgExteriorTempC: Double? = null,
    val zoneLabel: String = "",
    val sentryArmed: Boolean = false,
    /** `"on"` (>= 80% Sentry ON), `"off"` (<= 10% or < 5 min), or `"mixed"` (excluded from pure averages). */
    val sentryMode: String = if (sentryArmed) SENTRY_MODE_ON else SENTRY_MODE_OFF,
    val sentryArmedDurationMs: Long = if (sentryArmed) (endTimeMs - startTimeMs).coerceAtLeast(0L) else 0L,
    val overheatTriggered: Boolean = false,
) {
    val isPureSentryOn: Boolean get() = sentryMode == SENTRY_MODE_ON
    val isPureSentryOff: Boolean get() = sentryMode == SENTRY_MODE_OFF
    val isMixedSentry: Boolean get() = sentryMode == SENTRY_MODE_MIXED
    val durationMs: Long get() = (endTimeMs - startTimeMs).coerceAtLeast(0L)
    val durationHours: Double get() = durationMs / 3_600_000.0
    val drainSocPct: Double get() = (startSocPct - endSocPct).coerceAtLeast(0.0)
    val drainPctPerHour: Double get() = if (durationHours > 0.0) drainSocPct / durationHours else 0.0
    val drainPctPerDay: Double get() = drainPctPerHour * 24.0
    val drainRangeKm: Double?
        get() {
            val s = startRangeKm ?: return null
            val e = endRangeKm ?: return null
            return (s - e).coerceAtLeast(0.0)
        }

    fun estimatedKwh(batteryCapacityKwh: Int): Double = (drainSocPct / 100.0) * batteryCapacityKwh

    companion object {
        const val SENTRY_MODE_ON = "on"
        const val SENTRY_MODE_OFF = "off"
        const val SENTRY_MODE_MIXED = "mixed"
    }
}

data class DrainComparisonStats(
    val totalSessions: Int,
    val sentryOnCount: Int,
    val sentryOnAvgPctPerHour: Double?,
    val sentryOnAvgPctPerDay: Double?,
    val sentryOffCount: Int,
    val sentryOffAvgPctPerHour: Double?,
    val sentryOffAvgPctPerDay: Double?,
    val totalDrainKwh: Double,
)

data class HighDrainAlert(
    val drainSocPct: Double,
    val durationMs: Long,
    val ratePctPerHour: Double,
    val sentryArmed: Boolean,
)

sealed interface FinalizeParkOutcome {
    data object DiscardNoStartSoc : FinalizeParkOutcome
    data object DiscardTooShort : FinalizeParkOutcome
    data object DiscardCharged : FinalizeParkOutcome
    data object DiscardDroveAway : FinalizeParkOutcome
    data class Recorded(val session: ParkedDrainSession) : FinalizeParkOutcome
}

data class ParkedDrainConfig(
    val enabled: Boolean = true,
    val batteryCapacityKwh: Int = ParkedDrainStore.DEFAULT_BATTERY_KWH,
    val highDrainAlertEnabled: Boolean = true,
    val highDrainPctPerHour: Double = ParkedDrainStore.DEFAULT_HIGH_DRAIN_PCT_PER_HR,
    val activeSession: ActiveParkSession? = null,
    val history: List<ParkedDrainSession> = emptyList(),
    val lastSummary: String = "",
)

/**
 * Isolated persistence & pure analytics engine for the Parked Drain Tracker.
 *
 * Stored in its own SharedPreferences file (`openzeekr_parked_drain.prefs`) using manual DOM JSON
 * serialization (zero reflection / R8-safe) so upstream rebases against `borconi/openzeekr` never
 * conflict on `SecretsConfig`.
 */
class ParkedDrainStore private constructor(private val prefs: SharedPreferences) {

    private val _state = MutableStateFlow(read())
    val state: StateFlow<ParkedDrainConfig> = _state.asStateFlow()

    fun current(): ParkedDrainConfig = _state.value

    @Synchronized
    fun update(transform: (ParkedDrainConfig) -> ParkedDrainConfig): ParkedDrainConfig {
        val next = sanitize(transform(_state.value))
        write(next)
        _state.value = next
        return next
    }

    @Synchronized
    fun reload() {
        _state.value = read()
    }

    /** Records an exact Sentry ON or OFF transition on the currently active parked session. */
    fun recordSentryState(armed: Boolean, nowMs: Long = System.currentTimeMillis()) {
        update { cfg ->
            val active = cfg.activeSession ?: return@update cfg
            if (active.sentryCurrentlyArmed == armed) return@update cfg
            cfg.copy(activeSession = active.withSentryState(armed, nowMs))
        }
    }

    fun removeSession(sessionId: Long) {
        update { cfg -> cfg.copy(history = cfg.history.filterNot { it.id == sessionId }) }
    }

    fun markOverheatTriggered() {
        update { cfg ->
            val active = cfg.activeSession ?: return@update cfg
            if (active.overheatTriggered) cfg else cfg.copy(activeSession = active.copy(overheatTriggered = true))
        }
    }

    fun clearHistory() {
        update { it.copy(history = emptyList()) }
    }

    private fun read(): ParkedDrainConfig {
        val activeRaw = prefs.getString(K_ACTIVE_JSON, "").orEmpty()
        val historyRaw = prefs.getString(K_HISTORY_JSON, "").orEmpty()
        var history = decodeHistory(historyRaw)
        if (!prefs.getBoolean(K_MIGRATED_SENTRY_ZERO_V1, false)) {
            val cleaned = migrateLegacyZeroDrainSentryOn(history)
            prefs.edit()
                .putString(K_HISTORY_JSON, encodeHistory(cleaned))
                .putBoolean(K_MIGRATED_SENTRY_ZERO_V1, true)
                .apply()
            history = cleaned
        }
        return sanitize(
            ParkedDrainConfig(
                enabled = prefs.getBoolean(K_ENABLED, true),
                batteryCapacityKwh = prefs.getInt(K_BATTERY_KWH, DEFAULT_BATTERY_KWH),
                highDrainAlertEnabled = prefs.getBoolean(K_ALERT_ENABLED, true),
                highDrainPctPerHour = prefs.getFloat(K_ALERT_THRESHOLD, DEFAULT_HIGH_DRAIN_PCT_PER_HR.toFloat()).toDouble(),
                activeSession = decodeActive(activeRaw),
                history = history,
                lastSummary = prefs.getString(K_SUMMARY, "").orEmpty(),
            ),
        )
    }

    private fun write(c: ParkedDrainConfig) {
        prefs.edit()
            .putBoolean(K_ENABLED, c.enabled)
            .putInt(K_BATTERY_KWH, c.batteryCapacityKwh)
            .putBoolean(K_ALERT_ENABLED, c.highDrainAlertEnabled)
            .putFloat(K_ALERT_THRESHOLD, c.highDrainPctPerHour.toFloat())
            .putString(K_ACTIVE_JSON, c.activeSession?.let(::encodeActive).orEmpty())
            .putString(K_HISTORY_JSON, encodeHistory(c.history))
            .putString(K_SUMMARY, c.lastSummary)
            .apply()
    }

    companion object {
        const val MIN_BATTERY_KWH = 50
        const val MAX_BATTERY_KWH = 115
        const val DEFAULT_BATTERY_KWH = 75

        const val MIN_ALERT_PCT_PER_HR = 0.5
        const val MAX_ALERT_PCT_PER_HR = 5.0
        const val DEFAULT_HIGH_DRAIN_PCT_PER_HR = 2.0

        /** Parks shorter than 15 minutes are ignored so quick stops don't clutter drain stats. */
        const val MIN_PARK_DURATION_MS = 15 * 60_000L
        /** High-drain alerts require >= 1 h AND >= 2% real drop so 1% integer BMS rounding never false-fires. */
        const val MIN_ALERT_DURATION_MS = 60 * 60_000L
        const val MIN_ALERT_DROP_PCT = 2.0
        /** Minimum park duration included in Sentry ON vs OFF hourly rate averages. */
        const val MIN_STATS_DURATION_MS = 30 * 60_000L
        /** Brief Sentry toggles (< 5 min or <= 10% of park) still count as Sentry OFF; >= 80% counts as Sentry ON. */
        const val BRIEF_SENTRY_TOGGLE_MS = 5 * 60_000L
        const val PURE_SENTRY_ON_RATIO = 0.80
        const val PURE_SENTRY_OFF_RATIO = 0.10
        /** If odometer jumped > 2 km between start & end, a drive happened in between -> discard. */
        const val MAX_PARKED_ODOMETER_DRIFT_KM = 2
        const val MAX_HISTORY = 40

        private const val PREFS_NAME = "openzeekr_parked_drain.prefs"
        private const val K_ENABLED = "enabled"
        private const val K_BATTERY_KWH = "battery_kwh"
        private const val K_ALERT_ENABLED = "alert_enabled"
        private const val K_ALERT_THRESHOLD = "alert_threshold"
        private const val K_ACTIVE_JSON = "active_json"
        private const val K_HISTORY_JSON = "history_json"
        private const val K_SUMMARY = "last_summary"
        private const val K_MIGRATED_SENTRY_ZERO_V1 = "migrated_sentry_zero_v1"

        private val CSV_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)

        @Volatile private var INSTANCE: ParkedDrainStore? = null

        fun get(context: Context): ParkedDrainStore =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: ParkedDrainStore(
                    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                ).also { INSTANCE = it }
            }

        internal fun sanitize(c: ParkedDrainConfig): ParkedDrainConfig = c.copy(
            batteryCapacityKwh = c.batteryCapacityKwh.coerceIn(MIN_BATTERY_KWH, MAX_BATTERY_KWH),
            highDrainPctPerHour = c.highDrainPctPerHour.coerceIn(MIN_ALERT_PCT_PER_HR, MAX_ALERT_PCT_PER_HR),
            history = c.history.take(MAX_HISTORY),
        )

        /**
         * Classifies a completed parked session based on actual Sentry ON duration:
         *  - `>= 80%` Sentry ON -> `"on"` (pure Sentry ON)
         *  - `<= 10%` or `< 5 min` brief toggle -> `"off"` (pure Sentry OFF)
         *  - otherwise -> `"mixed"` (excluded from pure ON/OFF averages so neither stat skews)
         */
        fun classifySentryMode(sentryArmedDurationMs: Long, totalDurationMs: Long): String {
            val dur = totalDurationMs.coerceAtLeast(1L)
            val armed = sentryArmedDurationMs.coerceIn(0L, dur)
            val ratio = armed.toDouble() / dur.toDouble()
            return when {
                ratio >= PURE_SENTRY_ON_RATIO -> ParkedDrainSession.SENTRY_MODE_ON
                ratio <= PURE_SENTRY_OFF_RATIO || armed < BRIEF_SENTRY_TOGGLE_MS -> ParkedDrainSession.SENTRY_MODE_OFF
                else -> ParkedDrainSession.SENTRY_MODE_MIXED
            }
        }

        /**
         * One-time automatic cleanup for legacy sessions polluted by the old sticky Sentry ratchet:
         * any historical `sentryArmed == true` session with `0%` drain is reclassified as `"mixed"`
         * (removed from pure Sentry ON / OFF averages) while keeping the row visible in history.
         */
        fun migrateLegacyZeroDrainSentryOn(history: List<ParkedDrainSession>): List<ParkedDrainSession> =
            history.map { s ->
                if (s.isPureSentryOn && s.drainSocPct <= 0.0) {
                    s.copy(
                        sentryArmed = false,
                        sentryMode = ParkedDrainSession.SENTRY_MODE_MIXED,
                        sentryArmedDurationMs = 0L,
                    )
                } else {
                    s
                }
            }

        /**
         * Pure park finalization policy. Excludes brief stops (< 15 min), charging sessions
         * (plugged/charged or SOC increased > 0.5%), and stale sessions where the car actually
         * drove away (odometer jumped > 2 km).
         */
        fun finalizeSession(
            active: ActiveParkSession,
            endTimeMs: Long,
            endSocPct: Double,
            endRangeKm: Double?,
            endExteriorTempC: Double?,
            endOdometerKm: Int?,
            wasChargedNow: Boolean = false,
        ): FinalizeParkOutcome {
            val startSoc = active.startSocPct ?: return FinalizeParkOutcome.DiscardNoStartSoc
            val durationMs = (endTimeMs - active.startTimeMs).coerceAtLeast(0L)
            if (durationMs < MIN_PARK_DURATION_MS) {
                return FinalizeParkOutcome.DiscardTooShort
            }
            if (active.wasCharged || wasChargedNow || endSocPct > startSoc + 0.5) {
                return FinalizeParkOutcome.DiscardCharged
            }
            if (active.startOdometerKm != null && endOdometerKm != null &&
                (endOdometerKm - active.startOdometerKm) > MAX_PARKED_ODOMETER_DRIFT_KM
            ) {
                return FinalizeParkOutcome.DiscardDroveAway
            }

            val midExt = active.lastExteriorTempC.takeIf { active.lastUpdateTimeMs > active.startTimeMs }
            val temps = listOfNotNull(active.startExteriorTempC, midExt, endExteriorTempC)
            val avgExt = if (temps.isNotEmpty()) temps.average() else null
            val armedMs = active.totalSentryArmedMs(endTimeMs)
            val sentryMode = classifySentryMode(armedMs, durationMs)

            return FinalizeParkOutcome.Recorded(
                ParkedDrainSession(
                    id = active.startTimeMs,
                    startTimeMs = active.startTimeMs,
                    endTimeMs = endTimeMs,
                    startSocPct = startSoc,
                    endSocPct = endSocPct,
                    startRangeKm = active.startRangeKm,
                    endRangeKm = endRangeKm,
                    avgExteriorTempC = avgExt,
                    zoneLabel = active.zoneLabel,
                    sentryArmed = sentryMode == ParkedDrainSession.SENTRY_MODE_ON,
                    sentryMode = sentryMode,
                    sentryArmedDurationMs = armedMs,
                    overheatTriggered = active.overheatTriggered,
                ),
            )
        }

        /**
         * Aggregates completed parked sessions (`>= 30 min`) into a duration-weighted comparison
         * between pure **Sentry ON** and pure **Sentry OFF** parks (excluding mixed sessions).
         */
        fun computeStats(
            history: List<ParkedDrainSession>,
            batteryCapacityKwh: Int,
        ): DrainComparisonStats {
            val eligible = history.filter { it.durationMs >= MIN_STATS_DURATION_MS }
            val sentryOn = eligible.filter { it.isPureSentryOn }
            val sentryOff = eligible.filter { it.isPureSentryOff }

            fun weightedRate(list: List<ParkedDrainSession>): Double? {
                val totalHours = list.sumOf { it.durationHours }
                if (list.isEmpty() || totalHours <= 0.0) return null
                return list.sumOf { it.drainSocPct } / totalHours
            }

            val onRate = weightedRate(sentryOn)
            val offRate = weightedRate(sentryOff)
            return DrainComparisonStats(
                totalSessions = history.size,
                sentryOnCount = sentryOn.size,
                sentryOnAvgPctPerHour = onRate,
                sentryOnAvgPctPerDay = onRate?.times(24.0),
                sentryOffCount = sentryOff.size,
                sentryOffAvgPctPerHour = offRate,
                sentryOffAvgPctPerDay = offRate?.times(24.0),
                totalDrainKwh = history.sumOf { it.estimatedKwh(batteryCapacityKwh) },
            )
        }

        /**
         * Evaluates whether an active or just-finished parked session warrants an abnormal drain
         * notification. Guards against 1% integer BMS rounding jitter by requiring BOTH `>= 1 h`
         * parked AND `>= 2%` total SOC drop.
         */
        fun evaluateHighDrainAlert(
            startSocPct: Double?,
            currentSocPct: Double?,
            durationMs: Long,
            wasCharged: Boolean,
            alreadyAlerted: Boolean,
            sentryArmed: Boolean,
            thresholdPctPerHour: Double,
        ): HighDrainAlert? {
            if (wasCharged || alreadyAlerted) return null
            if (durationMs < MIN_ALERT_DURATION_MS) return null
            val start = startSocPct ?: return null
            val current = currentSocPct ?: return null
            val drop = start - current
            if (drop < MIN_ALERT_DROP_PCT) return null
            val rate = drop / (durationMs / 3_600_000.0)
            if (rate < thresholdPctPerHour) return null
            return HighDrainAlert(
                drainSocPct = drop,
                durationMs = durationMs,
                ratePctPerHour = rate,
                sentryArmed = sentryArmed,
            )
        }

        fun formatDuration(durationMs: Long): String {
            val totalMin = (durationMs / 60_000L).coerceAtLeast(0L)
            val days = totalMin / (24 * 60)
            val hours = (totalMin % (24 * 60)) / 60
            val mins = totalMin % 60
            return when {
                days > 0 -> "${days}d ${hours}h"
                hours > 0 -> "${hours}h ${mins}m"
                else -> "${mins}m"
            }
        }

        fun buildCsv(
            history: List<ParkedDrainSession>,
            batteryCapacityKwh: Int,
            zone: ZoneId = ZoneId.systemDefault(),
        ): String = buildString {
            appendLine("start_time,end_time,duration_min,start_soc_pct,end_soc_pct,drain_pct,rate_pct_per_hr,rate_pct_per_day,est_kwh,drain_range_km,sentry_armed,overheat_active,zone,avg_ext_temp_c")
            for (s in history) {
                val startStr = Instant.ofEpochMilli(s.startTimeMs).atZone(zone).format(CSV_FMT)
                val endStr = Instant.ofEpochMilli(s.endTimeMs).atZone(zone).format(CSV_FMT)
                val durMin = s.durationMs / 60_000L
                val kwh = String.format(Locale.US, "%.2f", s.estimatedKwh(batteryCapacityKwh))
                val rangeLoss = s.drainRangeKm?.let { String.format(Locale.US, "%.1f", it) }.orEmpty()
                val extTemp = s.avgExteriorTempC?.let { String.format(Locale.US, "%.1f", it) }.orEmpty()
                val safeZone = s.zoneLabel.replace("\"", "\"\"")
                appendLine(
                    listOf(
                        startStr,
                        endStr,
                        durMin.toString(),
                        String.format(Locale.US, "%.1f", s.startSocPct),
                        String.format(Locale.US, "%.1f", s.endSocPct),
                        String.format(Locale.US, "%.1f", s.drainSocPct),
                        String.format(Locale.US, "%.2f", s.drainPctPerHour),
                        String.format(Locale.US, "%.1f", s.drainPctPerDay),
                        kwh,
                        rangeLoss,
                        s.sentryMode,
                        s.overheatTriggered.toString(),
                        "\"$safeZone\"",
                        extTemp,
                    ).joinToString(","),
                )
            }
        }

        // ---- Manual DOM JSON codec (zero reflection, 100% R8 & JVM-test safe) ----

        internal fun encodeActive(a: ActiveParkSession): String = buildJsonObject {
            put("startTimeMs", JsonPrimitive(a.startTimeMs))
            put("startSocPct", a.startSocPct?.let(::JsonPrimitive) ?: JsonNull)
            put("startRangeKm", a.startRangeKm?.let(::JsonPrimitive) ?: JsonNull)
            put("startExteriorTempC", a.startExteriorTempC?.let(::JsonPrimitive) ?: JsonNull)
            put("startInteriorTempC", a.startInteriorTempC?.let(::JsonPrimitive) ?: JsonNull)
            put("startOdometerKm", a.startOdometerKm?.let(::JsonPrimitive) ?: JsonNull)
            put("lastUpdateTimeMs", JsonPrimitive(a.lastUpdateTimeMs))
            put("lastSocPct", a.lastSocPct?.let(::JsonPrimitive) ?: JsonNull)
            put("lastRangeKm", a.lastRangeKm?.let(::JsonPrimitive) ?: JsonNull)
            put("lastExteriorTempC", a.lastExteriorTempC?.let(::JsonPrimitive) ?: JsonNull)
            put("lastOdometerKm", a.lastOdometerKm?.let(::JsonPrimitive) ?: JsonNull)
            put("zoneLabel", JsonPrimitive(a.zoneLabel))
            put("sentryArmed", JsonPrimitive(a.sentryArmed))
            put("sentryCurrentlyArmed", JsonPrimitive(a.sentryCurrentlyArmed))
            put("sentryStateSinceMs", JsonPrimitive(a.sentryStateSinceMs))
            put("sentryArmedDurationMs", JsonPrimitive(a.sentryArmedDurationMs))
            put("overheatTriggered", JsonPrimitive(a.overheatTriggered))
            put("wasCharged", JsonPrimitive(a.wasCharged))
            put("highDrainAlerted", JsonPrimitive(a.highDrainAlerted))
            put("pendingEndAtMs", JsonPrimitive(a.pendingEndAtMs))
        }.toString()

        internal fun decodeActive(raw: String): ActiveParkSession? {
            if (raw.isBlank()) return null
            return runCatching {
                val o = Json.parseToJsonElement(raw).jsonObject
                val startMs = o.long("startTimeMs") ?: return null
                val legacyArmed = o.bool("sentryArmed") ?: false
                ActiveParkSession(
                    startTimeMs = startMs,
                    startSocPct = o.dbl("startSocPct"),
                    startRangeKm = o.dbl("startRangeKm"),
                    startExteriorTempC = o.dbl("startExteriorTempC"),
                    startInteriorTempC = o.dbl("startInteriorTempC"),
                    startOdometerKm = o.int("startOdometerKm"),
                    lastUpdateTimeMs = o.long("lastUpdateTimeMs") ?: startMs,
                    lastSocPct = o.dbl("lastSocPct"),
                    lastRangeKm = o.dbl("lastRangeKm"),
                    lastExteriorTempC = o.dbl("lastExteriorTempC"),
                    lastOdometerKm = o.int("lastOdometerKm"),
                    zoneLabel = o.str("zoneLabel").orEmpty(),
                    sentryArmed = legacyArmed,
                    sentryCurrentlyArmed = o.bool("sentryCurrentlyArmed") ?: legacyArmed,
                    sentryStateSinceMs = o.long("sentryStateSinceMs") ?: startMs,
                    sentryArmedDurationMs = o.long("sentryArmedDurationMs") ?: 0L,
                    overheatTriggered = o.bool("overheatTriggered") ?: false,
                    wasCharged = o.bool("wasCharged") ?: false,
                    highDrainAlerted = o.bool("highDrainAlerted") ?: false,
                    pendingEndAtMs = o.long("pendingEndAtMs") ?: 0L,
                )
            }.getOrNull()
        }

        internal fun encodeHistory(list: List<ParkedDrainSession>): String = buildJsonArray {
            for (s in list.take(MAX_HISTORY)) {
                add(
                    buildJsonObject {
                        put("id", JsonPrimitive(s.id))
                        put("startTimeMs", JsonPrimitive(s.startTimeMs))
                        put("endTimeMs", JsonPrimitive(s.endTimeMs))
                        put("startSocPct", JsonPrimitive(s.startSocPct))
                        put("endSocPct", JsonPrimitive(s.endSocPct))
                        put("startRangeKm", s.startRangeKm?.let(::JsonPrimitive) ?: JsonNull)
                        put("endRangeKm", s.endRangeKm?.let(::JsonPrimitive) ?: JsonNull)
                        put("avgExteriorTempC", s.avgExteriorTempC?.let(::JsonPrimitive) ?: JsonNull)
                        put("zoneLabel", JsonPrimitive(s.zoneLabel))
                        put("sentryArmed", JsonPrimitive(s.sentryArmed))
                        put("sentryMode", JsonPrimitive(s.sentryMode))
                        put("sentryArmedDurationMs", JsonPrimitive(s.sentryArmedDurationMs))
                        put("overheatTriggered", JsonPrimitive(s.overheatTriggered))
                    },
                )
            }
        }.toString()

        internal fun decodeHistory(raw: String): List<ParkedDrainSession> {
            if (raw.isBlank()) return emptyList()
            return runCatching {
                val arr: JsonArray = Json.parseToJsonElement(raw).jsonArray
                arr.mapNotNull { el ->
                    val o = el.jsonObject
                    val startMs = o.long("startTimeMs") ?: return@mapNotNull null
                    val endMs = o.long("endTimeMs") ?: return@mapNotNull null
                    val startSoc = o.dbl("startSocPct") ?: return@mapNotNull null
                    val endSoc = o.dbl("endSocPct") ?: return@mapNotNull null
                    val legacyArmed = o.bool("sentryArmed") ?: false
                    val mode = o.str("sentryMode")?.takeIf {
                        it == ParkedDrainSession.SENTRY_MODE_ON ||
                            it == ParkedDrainSession.SENTRY_MODE_OFF ||
                            it == ParkedDrainSession.SENTRY_MODE_MIXED
                    } ?: if (legacyArmed) ParkedDrainSession.SENTRY_MODE_ON else ParkedDrainSession.SENTRY_MODE_OFF
                    ParkedDrainSession(
                        id = o.long("id") ?: startMs,
                        startTimeMs = startMs,
                        endTimeMs = endMs,
                        startSocPct = startSoc,
                        endSocPct = endSoc,
                        startRangeKm = o.dbl("startRangeKm"),
                        endRangeKm = o.dbl("endRangeKm"),
                        avgExteriorTempC = o.dbl("avgExteriorTempC"),
                        zoneLabel = o.str("zoneLabel").orEmpty(),
                        sentryArmed = mode == ParkedDrainSession.SENTRY_MODE_ON,
                        sentryMode = mode,
                        sentryArmedDurationMs = o.long("sentryArmedDurationMs")
                            ?: if (mode == ParkedDrainSession.SENTRY_MODE_ON) (endMs - startMs).coerceAtLeast(0L) else 0L,
                        overheatTriggered = o.bool("overheatTriggered") ?: false,
                    )
                }.take(MAX_HISTORY)
            }.getOrDefault(emptyList())
        }

        private fun JsonObject.str(key: String): String? =
            this[key]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content

        private fun JsonObject.long(key: String): Long? =
            this[key]?.takeUnless { it is JsonNull }?.jsonPrimitive?.longOrNull

        private fun JsonObject.int(key: String): Int? =
            this[key]?.takeUnless { it is JsonNull }?.jsonPrimitive?.intOrNull

        private fun JsonObject.dbl(key: String): Double? =
            this[key]?.takeUnless { it is JsonNull }?.jsonPrimitive?.doubleOrNull

        private fun JsonObject.bool(key: String): Boolean? =
            this[key]?.takeUnless { it is JsonNull }?.jsonPrimitive?.booleanOrNull
    }
}
