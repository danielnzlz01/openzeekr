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

    @Test fun usesAutoSunshadeSolarSunriseSunsetForDaylightWindow() {
        val zone = java.time.ZoneId.of("America/Mexico_City")
        // Mexico City coordinates in June: sunrise ~06:00, sunset ~19:15.
        val lat = 19.4326
        val lon = -99.1332
        val beforeSunrise = java.time.ZonedDateTime.of(2026, 6, 21, 5, 30, 0, 0, zone)
        val midday = java.time.ZonedDateTime.of(2026, 6, 21, 13, 0, 0, 0, zone)
        val afterSunset = java.time.ZonedDateTime.of(2026, 6, 21, 20, 0, 0, 0, zone)

        assertFalse(CabinOverheatWorker.isDaylight(beforeSunrise, lat, lon))
        assertTrue(CabinOverheatWorker.isDaylight(midday, lat, lon))
        assertFalse(CabinOverheatWorker.isDaylight(afterSunset, lat, lon))

        // Respects Auto Sunshade sunset offset (+60 min extends daylight past 19:30).
        val nearSunset = java.time.ZonedDateTime.of(2026, 6, 21, 19, 30, 0, 0, zone)
        assertFalse(CabinOverheatWorker.isDaylight(nearSunset, lat, lon, sunsetOffsetMin = 0))
        assertTrue(CabinOverheatWorker.isDaylight(nearSunset, lat, lon, sunsetOffsetMin = 60))

        // Graceful fallback when GPS is unknown (07:00..19:00 local).
        assertFalse(CabinOverheatWorker.isDaylight(beforeSunrise, Double.NaN, Double.NaN))
        assertTrue(CabinOverheatWorker.isDaylight(midday, Double.NaN, Double.NaN))
    }

    @Test fun rainRescueSealsVentedWindowsDuringCooldownCoolCabinOrLowBatteryWithoutFalseBlipAlarms() {
        // 1. Rain starts AFTER cabin already cooled to 30 C while windows are vented -> seals immediately!
        assertEquals(
            OverheatDecision.CloseWindowsRainRescue,
            CabinOverheatStore.decideAction(
                interiorTempC = 30.0,
                isInsideSafeZone = true,
                safeZoneVentEnabled = true,
                isDryWeather = false,
                ventThresholdC = 34,
                acThresholdC = 38,
                socPct = 65,
                minSocPct = 20,
                cyclesThisPark = 1,
                maxCyclesPerPark = 3,
                nowMs = 300_000L,
                manualGraceUntilMs = 0L,
                lastStageActivated = 1,
                lastActionAtMs = 100_000L,
                windowsCurrentlyVented = true,
                isRainConfirmed = true,
            ),
        )

        // 2. Rain starts at low SoC (16% < 20%) while windows are vented -> still seals windows!
        assertEquals(
            OverheatDecision.CloseWindowsRainRescue,
            CabinOverheatStore.decideAction(
                interiorTempC = 36.0,
                isInsideSafeZone = true,
                safeZoneVentEnabled = true,
                isDryWeather = false,
                ventThresholdC = 34,
                acThresholdC = 38,
                socPct = 16,
                minSocPct = 20,
                cyclesThisPark = 1,
                maxCyclesPerPark = 3,
                nowMs = 300_000L,
                manualGraceUntilMs = 0L,
                lastStageActivated = 1,
                lastActionAtMs = 100_000L,
                windowsCurrentlyVented = true,
                isRainConfirmed = true,
            ),
        )

        // 3. Open-Meteo network timeout (WeatherVerdict.UNKNOWN -> isDryWeather=false, isRainConfirmed=false)
        // does NOT raise a false Rain Rescue alarm during cooldown!
        assertEquals(
            OverheatDecision.Skip("cooldown"),
            CabinOverheatStore.decideAction(
                interiorTempC = 35.0,
                isInsideSafeZone = true,
                safeZoneVentEnabled = true,
                isDryWeather = false,
                ventThresholdC = 34,
                acThresholdC = 38,
                socPct = 65,
                minSocPct = 20,
                cyclesThisPark = 1,
                maxCyclesPerPark = 3,
                nowMs = 300_000L,
                manualGraceUntilMs = 0L,
                lastStageActivated = 1,
                lastActionAtMs = 100_000L,
                windowsCurrentlyVented = true,
                isRainConfirmed = false,
            ),
        )

        assertEquals(RainCheckClient.WeatherVerdict.UNKNOWN, RainCheckClient.parseWeatherVerdict(""))
        assertEquals(
            RainCheckClient.WeatherVerdict.WET,
            RainCheckClient.parseWeatherVerdict(
                """{"current":{"precipitation":0.8,"rain":0.8,"showers":0.0,"weather_code":61}}""",
            ),
        )
    }

    @Test fun parkedStandbyUsageMode1IsNotTreatedAsDriving() {
        // Zeekr SEA parked standby reports usageMode="1", engineStatus="engine-off", speed=0:
        // must be treated as PARKED so manual and periodic cabin checks run normally!
        assertFalse(CabinOverheatWorker.isVehicleActive(speed = 0, engineStatus = "engine-off", usageMode = "1"))
        assertFalse(CabinOverheatWorker.isVehicleActive(speed = 0, engineStatus = null, usageMode = "0"))
        assertFalse(CabinOverheatWorker.isVehicleActive(speed = null, engineStatus = "engine-off", usageMode = "2"))

        // Actively driving / engine on MUST still be detected as active.
        assertTrue(CabinOverheatWorker.isVehicleActive(speed = 12, engineStatus = "engine-off", usageMode = "1"))
        assertTrue(CabinOverheatWorker.isVehicleActive(speed = 0, engineStatus = "engine-on", usageMode = "1"))
        assertTrue(CabinOverheatWorker.isVehicleActive(speed = 0, engineStatus = "engine-off", usageMode = "DRIVING"))
    }

    @Test fun metNorwayFallbackParserClassifiesDryWetAndUnknownCleanly() {
        val dryJson = """
            {"properties":{"timeseries":[{"data":{"next_1_hours":{
                "summary":{"symbol_code":"partlycloudy_day"},
                "details":{"precipitation_amount":0.0}
            }}}]}}
        """.trimIndent()
        val rainJson = """
            {"properties":{"timeseries":[{"data":{"next_1_hours":{
                "summary":{"symbol_code":"lightrainshowers_day"},
                "details":{"precipitation_amount":0.6}
            }}}]}}
        """.trimIndent()
        val zeroPrecipRainSymbol = """
            {"properties":{"timeseries":[{"data":{"next_1_hours":{
                "summary":{"symbol_code":"rain"},
                "details":{"precipitation_amount":0.0}
            }}}]}}
        """.trimIndent()
        assertEquals(RainCheckClient.WeatherVerdict.DRY, RainCheckClient.parseMetNorwayVerdict(dryJson))
        assertEquals(RainCheckClient.WeatherVerdict.WET, RainCheckClient.parseMetNorwayVerdict(rainJson))
        assertEquals(RainCheckClient.WeatherVerdict.WET, RainCheckClient.parseMetNorwayVerdict(zeroPrecipRainSymbol))
        assertEquals(RainCheckClient.WeatherVerdict.UNKNOWN, RainCheckClient.parseMetNorwayVerdict(""))
    }
}
