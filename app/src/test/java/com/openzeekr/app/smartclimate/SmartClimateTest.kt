package com.openzeekr.app.smartclimate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartClimateTest {

    @Test
    fun `cool mode blasts 16C when cabin is warmer than 20C target or unknown`() {
        assertEquals(
            16.0,
            SmartClimateStore.computeTargetSetpoint(SmartClimateStore.Mode.COOL, null, 20.0),
            0.001,
        )
        assertEquals(
            16.0,
            SmartClimateStore.computeTargetSetpoint(SmartClimateStore.Mode.COOL, 28.0, 20.0),
            0.001,
        )
        assertEquals(
            16.0,
            SmartClimateStore.computeTargetSetpoint(SmartClimateStore.Mode.COOL, 20.5, 20.0),
            0.001,
        )
    }

    @Test
    fun `cool mode holds 20C once cabin reaches 20C or cooler`() {
        assertEquals(
            20.0,
            SmartClimateStore.computeTargetSetpoint(SmartClimateStore.Mode.COOL, 20.0, 20.0),
            0.001,
        )
        assertEquals(
            20.0,
            SmartClimateStore.computeTargetSetpoint(SmartClimateStore.Mode.COOL, 19.0, 20.0),
            0.001,
        )
    }

    @Test
    fun `heat mode blasts 28C when colder than target and holds target once reached`() {
        assertEquals(
            28.0,
            SmartClimateStore.computeTargetSetpoint(SmartClimateStore.Mode.HEAT, 12.0, 20.0),
            0.001,
        )
        assertEquals(
            20.0,
            SmartClimateStore.computeTargetSetpoint(SmartClimateStore.Mode.HEAT, 20.0, 20.0),
            0.001,
        )
        assertEquals(
            20.0,
            SmartClimateStore.computeTargetSetpoint(SmartClimateStore.Mode.HEAT, 21.5, 20.0),
            0.001,
        )
    }

    @Test
    fun `evaluateCycle enables driver seat vent only during rapid cool phase`() {
        val cfg = SmartClimateStore.Config(
            targetTempC = 20.0,
            maxHoldMinutes = 45,
            driverSeatVentOnCool = true,
            activeMode = SmartClimateStore.Mode.COOL,
            startedAtMs = 1_000L,
        )

        val rapid = SmartClimateStore.evaluateCycle(
            cfg = cfg,
            nowMs = 2_000L,
            isInitialStart = true,
            interiorTempC = 29.0,
            socPct = 75,
            speedKmh = 0,
            engineOn = false,
            seatCoolSupported = true,
        )
        assertTrue(rapid is SmartClimateStore.CycleDecision.SendSetpoint)
        rapid as SmartClimateStore.CycleDecision.SendSetpoint
        assertEquals(16.0, rapid.setpointC, 0.001)
        assertTrue(rapid.isRapidPhase)
        assertTrue(rapid.enableDriverSeatVent)

        val holding = SmartClimateStore.evaluateCycle(
            cfg = cfg,
            nowMs = 601_000L,
            isInitialStart = false,
            interiorTempC = 20.0,
            socPct = 74,
            speedKmh = 0,
            engineOn = false,
            seatCoolSupported = true,
        )
        assertTrue(holding is SmartClimateStore.CycleDecision.SendSetpoint)
        holding as SmartClimateStore.CycleDecision.SendSetpoint
        assertEquals(20.0, holding.setpointC, 0.001)
        assertFalse(holding.isRapidPhase)
        assertFalse(holding.enableDriverSeatVent)
    }

    @Test
    fun `evaluateCycle stops at safety max hold duration low soc or vehicle active`() {
        val cfg = SmartClimateStore.Config(
            targetTempC = 20.0,
            maxHoldMinutes = 45,
            minSocPct = 15,
            activeMode = SmartClimateStore.Mode.COOL,
            startedAtMs = 10_000L,
        )

        val maxReached = SmartClimateStore.evaluateCycle(
            cfg = cfg,
            nowMs = 10_000L + 45 * 60_000L,
            isInitialStart = false,
            interiorTempC = 20.0,
            socPct = 60,
            speedKmh = 0,
            engineOn = false,
            seatCoolSupported = true,
        )
        assertEquals(SmartClimateStore.CycleDecision.StopMaxHold(45), maxReached)

        val lowSoc = SmartClimateStore.evaluateCycle(
            cfg = cfg,
            nowMs = 20_000L,
            isInitialStart = false,
            interiorTempC = 24.0,
            socPct = 14,
            speedKmh = 0,
            engineOn = false,
            seatCoolSupported = true,
        )
        assertEquals(SmartClimateStore.CycleDecision.StopLowSoc(14, 15), lowSoc)

        val driving = SmartClimateStore.evaluateCycle(
            cfg = cfg,
            nowMs = 20_000L,
            isInitialStart = false,
            interiorTempC = 20.0,
            socPct = 60,
            speedKmh = 12,
            engineOn = true,
            seatCoolSupported = true,
        )
        assertEquals(SmartClimateStore.CycleDecision.StopVehicleActive, driving)
    }

    @Test
    fun `formatCompactTemp trims whole degrees and keeps half degrees`() {
        assertEquals("20", SmartClimateStore.formatCompactTemp(20.0))
        assertEquals("20.5", SmartClimateStore.formatCompactTemp(20.5))
    }
}
