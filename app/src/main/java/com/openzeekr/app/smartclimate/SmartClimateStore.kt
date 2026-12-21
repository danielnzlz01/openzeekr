package com.openzeekr.app.smartclimate

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Persistent preferences and active session state for Adaptive "Hold Until In Car" Smart Climate.
 *
 * Behavior:
 *  - In [Mode.COOL], if cabin temperature is unknown or strictly above [Config.targetTempC]
 *    (default `20.0 °C`), blasts Rapid Cool (`16.0 °C`). Once cabin reaches `<= targetTempC`,
 *    smoothly shifts to holding `targetTempC` every 10 minutes until car Bluetooth connects
 *    (`ACTION_ACL_CONNECTED`) or [Config.maxHoldMinutes] elapses.
 *  - In [Mode.HEAT], blasts Rapid Heat (`28.0 °C`) while below [Config.targetTempC], then holds
 *    [Config.targetTempC].
 */
class SmartClimateStore private constructor(appContext: Context) {

    enum class Mode {
        OFF,
        COOL,
        HEAT,
    }

    data class Config(
        val targetTempC: Double = DEFAULT_TARGET_TEMP_C,
        val maxHoldMinutes: Int = DEFAULT_MAX_HOLD_MINUTES,
        val driverSeatVentOnCool: Boolean = true,
        val minSocPct: Int = DEFAULT_MIN_SOC_PCT,
        val activeMode: Mode = Mode.OFF,
        val startedAtMs: Long = 0L,
        val currentSetpointSentC: Double = 0.0,
        val lastCabinTempC: Double? = null,
        val seatVentSentInSession: Boolean = false,
        val retryAttempt: Int = 0,
        val lastSummary: String = "",
    )

    sealed interface CycleDecision {
        data class StopMaxHold(val maxMinutes: Int) : CycleDecision
        data object StopVehicleActive : CycleDecision
        data class StopLowSoc(val socPct: Int, val minSocPct: Int) : CycleDecision
        data class SendSetpoint(
            val setpointC: Double,
            val isRapidPhase: Boolean,
            val enableDriverSeatVent: Boolean,
        ) : CycleDecision
    }

    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(load())
    val state: StateFlow<Config> = _state.asStateFlow()

    fun current(): Config = _state.value

    @Synchronized
    fun reload() {
        _state.value = load()
    }

    @Synchronized
    fun update(transform: (Config) -> Config): Config {
        val raw = transform(_state.value)
        val next = raw.copy(
            targetTempC = snapHalfDegree(raw.targetTempC.coerceIn(MIN_TARGET_TEMP_C, MAX_TARGET_TEMP_C)),
            maxHoldMinutes = raw.maxHoldMinutes.coerceIn(MIN_HOLD_MINUTES, MAX_HOLD_MINUTES),
            minSocPct = raw.minSocPct.coerceIn(10, 50),
            retryAttempt = raw.retryAttempt.coerceAtLeast(0),
        )
        val lastCabinBits = next.lastCabinTempC?.toRawBits() ?: Long.MIN_VALUE
        prefs.edit()
            .putFloat(KEY_TARGET_TEMP_C, next.targetTempC.toFloat())
            .putInt(KEY_MAX_HOLD_MINUTES, next.maxHoldMinutes)
            .putBoolean(KEY_DRIVER_SEAT_VENT, next.driverSeatVentOnCool)
            .putInt(KEY_MIN_SOC_PCT, next.minSocPct)
            .putString(KEY_ACTIVE_MODE, next.activeMode.name)
            .putLong(KEY_STARTED_AT_MS, next.startedAtMs)
            .putFloat(KEY_CURRENT_SETPOINT_C, next.currentSetpointSentC.toFloat())
            .putLong(KEY_LAST_CABIN_BITS, lastCabinBits)
            .putBoolean(KEY_SEAT_VENT_SENT, next.seatVentSentInSession)
            .putInt(KEY_RETRY_ATTEMPT, next.retryAttempt)
            .putString(KEY_LAST_SUMMARY, next.lastSummary)
            .apply()
        _state.value = next
        return next
    }

    private fun load(): Config {
        val target = snapHalfDegree(
            prefs.getFloat(KEY_TARGET_TEMP_C, DEFAULT_TARGET_TEMP_C.toFloat())
                .toDouble()
                .coerceIn(MIN_TARGET_TEMP_C, MAX_TARGET_TEMP_C),
        )
        val modeName = prefs.getString(KEY_ACTIVE_MODE, Mode.OFF.name).orEmpty()
        val mode = runCatching { Mode.valueOf(modeName) }.getOrDefault(Mode.OFF)
        val cabinBits = prefs.getLong(KEY_LAST_CABIN_BITS, Long.MIN_VALUE)
        val cabinTemp = if (cabinBits == Long.MIN_VALUE) null else Double.fromBits(cabinBits)
        return Config(
            targetTempC = target,
            maxHoldMinutes = prefs.getInt(KEY_MAX_HOLD_MINUTES, DEFAULT_MAX_HOLD_MINUTES)
                .coerceIn(MIN_HOLD_MINUTES, MAX_HOLD_MINUTES),
            driverSeatVentOnCool = prefs.getBoolean(KEY_DRIVER_SEAT_VENT, true),
            minSocPct = prefs.getInt(KEY_MIN_SOC_PCT, DEFAULT_MIN_SOC_PCT).coerceIn(10, 50),
            activeMode = mode,
            startedAtMs = prefs.getLong(KEY_STARTED_AT_MS, 0L),
            currentSetpointSentC = prefs.getFloat(KEY_CURRENT_SETPOINT_C, 0f).toDouble(),
            lastCabinTempC = cabinTemp,
            seatVentSentInSession = prefs.getBoolean(KEY_SEAT_VENT_SENT, false),
            retryAttempt = prefs.getInt(KEY_RETRY_ATTEMPT, 0).coerceAtLeast(0),
            lastSummary = prefs.getString(KEY_LAST_SUMMARY, "").orEmpty(),
        )
    }

    companion object {
        private const val PREFS_NAME = "smart_climate_prefs"
        private const val KEY_TARGET_TEMP_C = "target_temp_c"
        private const val KEY_MAX_HOLD_MINUTES = "max_hold_minutes"
        private const val KEY_DRIVER_SEAT_VENT = "driver_seat_vent"
        private const val KEY_MIN_SOC_PCT = "min_soc_pct"
        private const val KEY_ACTIVE_MODE = "active_mode"
        private const val KEY_STARTED_AT_MS = "started_at_ms"
        private const val KEY_CURRENT_SETPOINT_C = "current_setpoint_c"
        private const val KEY_LAST_CABIN_BITS = "last_cabin_bits"
        private const val KEY_SEAT_VENT_SENT = "seat_vent_sent"
        private const val KEY_RETRY_ATTEMPT = "retry_attempt"
        private const val KEY_LAST_SUMMARY = "last_summary"

        const val DEFAULT_TARGET_TEMP_C = 20.0
        const val MIN_TARGET_TEMP_C = 18.0
        const val MAX_TARGET_TEMP_C = 26.0
        const val RAPID_COOL_TEMP_C = 16.0
        const val RAPID_HEAT_TEMP_C = 28.0
        const val DEFAULT_MAX_HOLD_MINUTES = 45
        const val MIN_HOLD_MINUTES = 15
        const val MAX_HOLD_MINUTES = 90
        const val DEFAULT_MIN_SOC_PCT = 15

        @Volatile
        private var instance: SmartClimateStore? = null

        fun get(context: Context): SmartClimateStore =
            instance ?: synchronized(this) {
                instance ?: SmartClimateStore(context.applicationContext).also { instance = it }
            }

        internal fun snapHalfDegree(value: Double): Double =
            (value * 2.0).roundToInt() / 2.0

        /** Compact temperature label (`"20"` for `20.0`, `"20.5"` for `20.5`). */
        internal fun formatCompactTemp(tempC: Double): String {
            val snapped = snapHalfDegree(tempC)
            val whole = snapped.roundToInt()
            return if (abs(snapped - whole.toDouble()) < 0.05) {
                whole.toString()
            } else {
                String.format(Locale.US, "%.1f", snapped)
            }
        }

        /**
         * Adaptive setpoint computation:
         * - [Mode.COOL]: if [interiorTempC] is unknown or `> comfortTargetC`, blast `16.0 °C`;
         *   once `<= comfortTargetC` (e.g. `20.0 °C`), hold `comfortTargetC`.
         * - [Mode.HEAT]: if [interiorTempC] is unknown or `< comfortTargetC`, blast `28.0 °C`;
         *   once `>= comfortTargetC`, hold `comfortTargetC`.
         */
        internal fun computeTargetSetpoint(
            mode: Mode,
            interiorTempC: Double?,
            comfortTargetC: Double,
        ): Double {
            val target = snapHalfDegree(comfortTargetC.coerceIn(MIN_TARGET_TEMP_C, MAX_TARGET_TEMP_C))
            return when (mode) {
                Mode.COOL -> {
                    if (interiorTempC == null || interiorTempC > target + 0.01) RAPID_COOL_TEMP_C else target
                }
                Mode.HEAT -> {
                    if (interiorTempC == null || interiorTempC < target - 0.01) RAPID_HEAT_TEMP_C else target
                }
                Mode.OFF -> target
            }
        }

        /**
         * Pure evaluation for one Smart Climate cycle (initial start or 10-minute renewal).
         */
        internal fun evaluateCycle(
            cfg: Config,
            nowMs: Long,
            isInitialStart: Boolean,
            interiorTempC: Double?,
            socPct: Int?,
            speedKmh: Int,
            engineOn: Boolean,
            seatCoolSupported: Boolean,
        ): CycleDecision {
            if (!isInitialStart && cfg.startedAtMs > 0L) {
                val elapsedMs = (nowMs - cfg.startedAtMs).coerceAtLeast(0L)
                if (elapsedMs >= cfg.maxHoldMinutes * 60_000L) {
                    return CycleDecision.StopMaxHold(cfg.maxHoldMinutes)
                }
            }
            if (speedKmh > 0 || (!isInitialStart && engineOn)) {
                return CycleDecision.StopVehicleActive
            }
            if (socPct != null && socPct < cfg.minSocPct) {
                return CycleDecision.StopLowSoc(socPct, cfg.minSocPct)
            }
            val setpoint = computeTargetSetpoint(cfg.activeMode, interiorTempC, cfg.targetTempC)
            val isRapid = when (cfg.activeMode) {
                Mode.COOL -> setpoint <= RAPID_COOL_TEMP_C + 0.05
                Mode.HEAT -> setpoint >= RAPID_HEAT_TEMP_C - 0.05
                Mode.OFF -> false
            }
            val seatVent = cfg.activeMode == Mode.COOL &&
                isRapid &&
                cfg.driverSeatVentOnCool &&
                seatCoolSupported
            return CycleDecision.SendSetpoint(
                setpointC = setpoint,
                isRapidPhase = isRapid,
                enableDriverSeatVent = seatVent,
            )
        }
    }
}
