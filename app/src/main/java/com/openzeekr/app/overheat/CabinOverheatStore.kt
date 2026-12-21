package com.openzeekr.app.overheat

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface OverheatDecision {
    data object BelowThreshold : OverheatDecision
    data class Skip(val reason: String) : OverheatDecision
    /** Urgent rain rescue: seal currently-vented windows immediately when rain starts. */
    data object CloseWindowsRainRescue : OverheatDecision
    /** Inside a verified Trusted Area ONLY: crack windows if [crackWindows] (dry), plus cabin fan. */
    data class VentSafeZone(val crackWindows: Boolean) : OverheatDecision
    /** Anywhere (safe zone or public lot): seal windows if [closeWindowsFirst], then run full A/C. */
    data class RunFullAc(val closeWindowsFirst: Boolean) : OverheatDecision
}

data class CabinOverheatConfig(
    val enabled: Boolean = false,
    /** Allow Stage 1 window cracking ONLY inside verified Trusted Areas (Home / Work) when dry. */
    val safeZoneVentEnabled: Boolean = true,
    /** Stage 1 threshold (°C) for safe-zone venting (30..40, default 34). */
    val ventThresholdC: Int = CabinOverheatStore.DEFAULT_VENT_C,
    /** Stage 2 threshold (°C) for sealed full A/C everywhere (35..45, default 38). */
    val acThresholdC: Int = CabinOverheatStore.DEFAULT_AC_C,
    /** Target A/C setpoint (°C) when Stage 2 runs (18..24, default 20). */
    val targetCoolC: Int = CabinOverheatStore.DEFAULT_TARGET_COOL_C,
    /** Minimum HV battery % required to run Cabin Overheat Protection (15..40, default 20). */
    val minSocPct: Int = CabinOverheatStore.DEFAULT_MIN_SOC,
    /** Max cooling cycles per parked session so multi-day parking never drains the battery (1..6). */
    val maxCyclesPerPark: Int = CabinOverheatStore.DEFAULT_MAX_CYCLES,
    val cyclesThisPark: Int = 0,
    /** 0 = none, 1 = safe-zone vent, 2 = full A/C. */
    val lastStageActivated: Int = 0,
    val lastActionAtMs: Long = 0L,
    val manualGraceUntilMs: Long = 0L,
    val lastSummary: String = "",
)

/**
 * Isolated preferences store + pure decision policy for Two-Stage Cabin Overheat Protection.
 */
class CabinOverheatStore private constructor(private val prefs: SharedPreferences) {

    private val _state = MutableStateFlow(read())
    val state: StateFlow<CabinOverheatConfig> = _state.asStateFlow()

    fun current(): CabinOverheatConfig = _state.value

    @Synchronized
    fun update(transform: (CabinOverheatConfig) -> CabinOverheatConfig): CabinOverheatConfig {
        val next = sanitize(transform(_state.value))
        write(next)
        _state.value = next
        return next
    }

    fun resetParkedSession() {
        update { it.copy(cyclesThisPark = 0, lastStageActivated = 0, manualGraceUntilMs = 0L) }
    }

    @Synchronized
    fun reload() {
        _state.value = read()
    }

    private fun read(): CabinOverheatConfig = sanitize(
        CabinOverheatConfig(
            enabled = prefs.getBoolean(K_ENABLED, false),
            safeZoneVentEnabled = prefs.getBoolean(K_SAFE_VENT, true),
            ventThresholdC = prefs.getInt(K_VENT_C, DEFAULT_VENT_C),
            acThresholdC = prefs.getInt(K_AC_C, DEFAULT_AC_C),
            targetCoolC = prefs.getInt(K_TARGET_COOL_C, DEFAULT_TARGET_COOL_C),
            minSocPct = prefs.getInt(K_MIN_SOC, DEFAULT_MIN_SOC),
            maxCyclesPerPark = prefs.getInt(K_MAX_CYCLES, DEFAULT_MAX_CYCLES),
            cyclesThisPark = prefs.getInt(K_CYCLES_PARK, 0),
            lastStageActivated = prefs.getInt(K_LAST_STAGE, 0),
            lastActionAtMs = prefs.getLong(K_LAST_AT_MS, 0L),
            manualGraceUntilMs = prefs.getLong(K_GRACE_UNTIL_MS, 0L),
            lastSummary = prefs.getString(K_SUMMARY, "").orEmpty(),
        ),
    )

    private fun write(c: CabinOverheatConfig) {
        prefs.edit()
            .putBoolean(K_ENABLED, c.enabled)
            .putBoolean(K_SAFE_VENT, c.safeZoneVentEnabled)
            .putInt(K_VENT_C, c.ventThresholdC)
            .putInt(K_AC_C, c.acThresholdC)
            .putInt(K_TARGET_COOL_C, c.targetCoolC)
            .putInt(K_MIN_SOC, c.minSocPct)
            .putInt(K_MAX_CYCLES, c.maxCyclesPerPark)
            .putInt(K_CYCLES_PARK, c.cyclesThisPark)
            .putInt(K_LAST_STAGE, c.lastStageActivated)
            .putLong(K_LAST_AT_MS, c.lastActionAtMs)
            .putLong(K_GRACE_UNTIL_MS, c.manualGraceUntilMs)
            .putString(K_SUMMARY, c.lastSummary)
            .apply()
    }

    companion object {
        const val MIN_VENT_C = 30
        const val MAX_VENT_C = 40
        const val DEFAULT_VENT_C = 34

        const val MIN_AC_C = 35
        const val MAX_AC_C = 45
        const val DEFAULT_AC_C = 38

        const val DEFAULT_TARGET_COOL_C = 20
        const val MIN_SOC_FLOOR = 15
        const val MAX_SOC_FLOOR = 40
        const val DEFAULT_MIN_SOC = 20
        const val DEFAULT_MAX_CYCLES = 3

        const val ACTION_COOLDOWN_MS = 20 * 60_000L // 20 min between cycles
        const val MANUAL_GRACE_MS = 60 * 60_000L // 1 hour manual override grace

        private const val PREFS_NAME = "openzeekr_cabin_overheat.prefs"
        private const val K_ENABLED = "enabled"
        private const val K_SAFE_VENT = "safe_zone_vent"
        private const val K_VENT_C = "vent_threshold_c"
        private const val K_AC_C = "ac_threshold_c"
        private const val K_TARGET_COOL_C = "target_cool_c"
        private const val K_MIN_SOC = "min_soc_pct"
        private const val K_MAX_CYCLES = "max_cycles_park"
        private const val K_CYCLES_PARK = "cycles_this_park"
        private const val K_LAST_STAGE = "last_stage"
        private const val K_LAST_AT_MS = "last_action_at_ms"
        private const val K_GRACE_UNTIL_MS = "manual_grace_until_ms"
        private const val K_SUMMARY = "last_summary"

        @Volatile private var INSTANCE: CabinOverheatStore? = null

        fun get(context: Context): CabinOverheatStore =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: CabinOverheatStore(
                    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                ).also { INSTANCE = it }
            }

        internal fun sanitize(c: CabinOverheatConfig): CabinOverheatConfig {
            val vent = c.ventThresholdC.coerceIn(MIN_VENT_C, MAX_VENT_C)
            val ac = c.acThresholdC.coerceIn(maxOf(MIN_AC_C, vent + 2), MAX_AC_C)
            return c.copy(
                ventThresholdC = vent,
                acThresholdC = ac,
                targetCoolC = c.targetCoolC.coerceIn(18, 24),
                minSocPct = c.minSocPct.coerceIn(MIN_SOC_FLOOR, MAX_SOC_FLOOR),
                maxCyclesPerPark = c.maxCyclesPerPark.coerceIn(1, 6),
                cyclesThisPark = c.cyclesThisPark.coerceAtLeast(0),
            )
        }

        /**
         * Pure two-stage decision engine:
         *  - **NEVER** vents windows when [isInsideSafeZone] is false (public lot or unknown GPS).
         *  - Inside a verified Trusted Area, Stage 1 vents windows ONLY when [isDryWeather] is true;
         *    otherwise runs the cabin fan with windows closed.
         *  - Stage 2 runs full A/C everywhere (closing vented windows first so cold air stays in).
         *  - If [windowsCurrentlyVented] and [isRainConfirmed], immediately returns
         *    [OverheatDecision.CloseWindowsRainRescue] (unless Stage 2 A/C is already sealing them)
         *    even during cooldown, below-threshold cooling, manual grace, or low-battery skips.
         */
        fun decideAction(
            interiorTempC: Double,
            isInsideSafeZone: Boolean,
            safeZoneVentEnabled: Boolean,
            isDryWeather: Boolean,
            ventThresholdC: Int,
            acThresholdC: Int,
            socPct: Int?,
            minSocPct: Int,
            cyclesThisPark: Int,
            maxCyclesPerPark: Int,
            nowMs: Long,
            manualGraceUntilMs: Long,
            lastStageActivated: Int,
            lastActionAtMs: Long,
            windowsCurrentlyVented: Boolean,
            isRainConfirmed: Boolean = !isDryWeather,
        ): OverheatDecision {
            val base = decideThermalAction(
                interiorTempC = interiorTempC,
                isInsideSafeZone = isInsideSafeZone,
                safeZoneVentEnabled = safeZoneVentEnabled,
                isDryWeather = isDryWeather,
                ventThresholdC = ventThresholdC,
                acThresholdC = acThresholdC,
                socPct = socPct,
                minSocPct = minSocPct,
                cyclesThisPark = cyclesThisPark,
                maxCyclesPerPark = maxCyclesPerPark,
                nowMs = nowMs,
                manualGraceUntilMs = manualGraceUntilMs,
                lastStageActivated = lastStageActivated,
                lastActionAtMs = lastActionAtMs,
                windowsCurrentlyVented = windowsCurrentlyVented,
            )
            if (windowsCurrentlyVented && isRainConfirmed && base !is OverheatDecision.RunFullAc) {
                return OverheatDecision.CloseWindowsRainRescue
            }
            return base
        }

        private fun decideThermalAction(
            interiorTempC: Double,
            isInsideSafeZone: Boolean,
            safeZoneVentEnabled: Boolean,
            isDryWeather: Boolean,
            ventThresholdC: Int,
            acThresholdC: Int,
            socPct: Int?,
            minSocPct: Int,
            cyclesThisPark: Int,
            maxCyclesPerPark: Int,
            nowMs: Long,
            manualGraceUntilMs: Long,
            lastStageActivated: Int,
            lastActionAtMs: Long,
            windowsCurrentlyVented: Boolean,
        ): OverheatDecision {
            if (interiorTempC.isNaN()) return OverheatDecision.Skip("no_cabin_temp")
            if (manualGraceUntilMs > 0L && nowMs < manualGraceUntilMs) {
                return OverheatDecision.Skip("manual_grace")
            }
            if (socPct != null && socPct < minSocPct) {
                return OverheatDecision.Skip("low_soc")
            }
            if (cyclesThisPark >= maxCyclesPerPark) {
                return OverheatDecision.Skip("max_cycles")
            }

            val wantsStage = when {
                interiorTempC >= acThresholdC -> 2
                interiorTempC >= ventThresholdC -> 1
                else -> 0
            }
            if (wantsStage == 0) return OverheatDecision.BelowThreshold

            // Respect 20m cooldown unless escalating from Stage 1 (vent) to Stage 2 (full A/C).
            val inCooldown = lastActionAtMs > 0L && (nowMs - lastActionAtMs) in 0 until ACTION_COOLDOWN_MS
            if (inCooldown && wantsStage <= lastStageActivated) {
                return OverheatDecision.Skip("cooldown")
            }

            return if (wantsStage == 2) {
                OverheatDecision.RunFullAc(closeWindowsFirst = windowsCurrentlyVented)
            } else {
                // Stage 1: STRICTLY restricted to verified Trusted Areas (Home / Work).
                if (!isInsideSafeZone || !safeZoneVentEnabled) {
                    OverheatDecision.Skip("outside_safe_zone_awaiting_ac")
                } else {
                    OverheatDecision.VentSafeZone(crackWindows = isDryWeather)
                }
            }
        }
    }
}
