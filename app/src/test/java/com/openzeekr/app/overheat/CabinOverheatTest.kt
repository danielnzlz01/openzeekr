package com.openzeekr.app.overheat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CabinOverheatTest {

    @Test fun neverCracksWindowsOutsideTrustedSafeZones() {
        // 36 C in a public parking lot (above 34 C vent threshold, below 38 C A/C threshold):
        // MUST skip window cracking so thieves cannot reach in!
        val publicLotStage1 = CabinOverheatStore.decideAction(
            interiorTempC = 36.0,
            isInsideSafeZone = false,
            safeZoneVentEnabled = true,
            isDryWeather = true,
            ventThresholdC = 34,
            acThresholdC = 38,
            socPct = 75,
            minSocPct = 20,
            cyclesThisPark = 0,
            maxCyclesPerPark = 3,
            nowMs = 100_000L,
            manualGraceUntilMs = 0L,
            lastStageActivated = 0,
            lastActionAtMs = 0L,
            windowsCurrentlyVented = false,
        )
        assertEquals(OverheatDecision.Skip("outside_safe_zone_awaiting_ac"), publicLotStage1)

        // Once public-lot cabin hits 39 C (>= 38 C Stage 2), runs sealed Full A/C!
        val publicLotStage2 = CabinOverheatStore.decideAction(
            interiorTempC = 39.0,
            isInsideSafeZone = false,
            safeZoneVentEnabled = true,
            isDryWeather = true,
            ventThresholdC = 34,
            acThresholdC = 38,
            socPct = 75,
            minSocPct = 20,
            cyclesThisPark = 0,
            maxCyclesPerPark = 3,
            nowMs = 100_000L,
            manualGraceUntilMs = 0L,
            lastStageActivated = 0,
            lastActionAtMs = 0L,
            windowsCurrentlyVented = false,
        )
        assertEquals(OverheatDecision.RunFullAc(closeWindowsFirst = false), publicLotStage2)
    }

    @Test fun safeZoneStage1VentsOnlyWhenDryAndEscalatesToSealedAcAtStage2() {
        // Dry Home garage/driveway at 35 C -> vents windows + fan
        val dryHome = CabinOverheatStore.decideAction(
            interiorTempC = 35.0,
            isInsideSafeZone = true,
            safeZoneVentEnabled = true,
            isDryWeather = true,
            ventThresholdC = 34,
            acThresholdC = 38,
            socPct = 60,
            minSocPct = 20,
            cyclesThisPark = 0,
            maxCyclesPerPark = 3,
            nowMs = 100_000L,
            manualGraceUntilMs = 0L,
            lastStageActivated = 0,
            lastActionAtMs = 0L,
            windowsCurrentlyVented = false,
        )
        assertEquals(OverheatDecision.VentSafeZone(crackWindows = true), dryHome)

        // Raining at Home at 35 C -> runs fan ONLY, keeps windows closed!
        val rainyHome = CabinOverheatStore.decideAction(
            interiorTempC = 35.0,
            isInsideSafeZone = true,
            safeZoneVentEnabled = true,
            isDryWeather = false,
            ventThresholdC = 34,
            acThresholdC = 38,
            socPct = 60,
            minSocPct = 20,
            cyclesThisPark = 0,
            maxCyclesPerPark = 3,
            nowMs = 100_000L,
            manualGraceUntilMs = 0L,
            lastStageActivated = 0,
            lastActionAtMs = 0L,
            windowsCurrentlyVented = false,
        )
        assertEquals(OverheatDecision.VentSafeZone(crackWindows = false), rainyHome)

        // Escalates to Stage 2 (40 C) 5 minutes after venting -> bypasses Stage 1 cooldown and closes windows first!
        val escalateToAc = CabinOverheatStore.decideAction(
            interiorTempC = 40.0,
            isInsideSafeZone = true,
            safeZoneVentEnabled = true,
            isDryWeather = true,
            ventThresholdC = 34,
            acThresholdC = 38,
            socPct = 60,
            minSocPct = 20,
            cyclesThisPark = 1,
            maxCyclesPerPark = 3,
            nowMs = 400_000L,
            manualGraceUntilMs = 0L,
            lastStageActivated = 1,
            lastActionAtMs = 100_000L,
            windowsCurrentlyVented = true,
        )
        assertEquals(OverheatDecision.RunFullAc(closeWindowsFirst = true), escalateToAc)
    }

    @Test fun enforcesLowBatteryFloorMaxCyclesAndManualGrace() {
        assertEquals(
            OverheatDecision.Skip("low_soc"),
            CabinOverheatStore.decideAction(
                interiorTempC = 42.0,
                isInsideSafeZone = false,
                safeZoneVentEnabled = true,
                isDryWeather = true,
                ventThresholdC = 34,
                acThresholdC = 38,
                socPct = 18,
                minSocPct = 20,
                cyclesThisPark = 0,
                maxCyclesPerPark = 3,
                nowMs = 100_000L,
                manualGraceUntilMs = 0L,
                lastStageActivated = 0,
                lastActionAtMs = 0L,
                windowsCurrentlyVented = false,
            ),
        )
        assertEquals(
            OverheatDecision.Skip("manual_grace"),
            CabinOverheatStore.decideAction(
                interiorTempC = 42.0,
                isInsideSafeZone = false,
                safeZoneVentEnabled = true,
                isDryWeather = true,
                ventThresholdC = 34,
                acThresholdC = 38,
                socPct = 80,
                minSocPct = 20,
                cyclesThisPark = 0,
                maxCyclesPerPark = 3,
                nowMs = 100_000L,
                manualGraceUntilMs = 500_000L,
                lastStageActivated = 0,
                lastActionAtMs = 0L,
                windowsCurrentlyVented = false,
            ),
        )
    }

    @Test fun openMeteoRainParserFailsSafeOnPrecipitationOrStormCode() {
        assertTrue(
            RainCheckClient.parseIsDry(
                """{"current":{"precipitation":0.0,"rain":0.0,"showers":0.0,"weather_code":2}}""",
            ),
        )
        assertFalse(
            RainCheckClient.parseIsDry(
                """{"current":{"precipitation":0.4,"rain":0.4,"showers":0.0,"weather_code":61}}""",
            ),
        )
        assertFalse(
            RainCheckClient.parseIsDry(
                """{"current":{"precipitation":0.0,"rain":0.0,"showers":0.0,"weather_code":95}}""",
            ),
        )
        assertFalse(RainCheckClient.parseIsDry(""))
    }
}
