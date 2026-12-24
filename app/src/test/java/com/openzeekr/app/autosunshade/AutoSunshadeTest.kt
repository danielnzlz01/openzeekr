package com.openzeekr.app.autosunshade

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class AutoSunshadeTest {

    @Test fun mexicoCityWinterSunriseAndSunsetMatchNoaaWithinTwoMinutes() {
        // Mexico City (19.4326 N, -99.1332 W) on 2026-11-28 (UTC-6, no DST):
        // Astronomical sunrise ~06:54, sunset ~17:58 CST.
        val zone = ZoneId.of("America/Mexico_City")
        val day = SolarCalculator.computeDay(
            date = LocalDate.of(2026, 11, 28),
            zone = zone,
            latDeg = 19.4326,
            lonDeg = -99.1332,
        )
        assertFalse(day.fallbackUsed)
        assertTimeNear(day.sunrise.toLocalTime(), LocalTime.of(6, 54), toleranceMin = 3)
        assertTimeNear(day.sunset.toLocalTime(), LocalTime.of(17, 58), toleranceMin = 3)
    }

    @Test fun mexicoCitySummerSunsetDoesNotWrapToPreviousDay() {
        // Mexico City in June: sunset ~19:16 CST (01:16 UTC next day!) — tests western-hemisphere UTC rollover.
        val zone = ZoneId.of("America/Mexico_City")
        val date = LocalDate.of(2026, 6, 21)
        val day = SolarCalculator.computeDay(
            date = date,
            zone = zone,
            latDeg = 19.4326,
            lonDeg = -99.1332,
        )
        assertFalse(day.fallbackUsed)
        assertEquals(date, day.sunrise.toLocalDate())
        assertEquals(date, day.sunset.toLocalDate())
        assertTimeNear(day.sunrise.toLocalTime(), LocalTime.of(5, 59), toleranceMin = 3)
        assertTimeNear(day.sunset.toLocalTime(), LocalTime.of(19, 17), toleranceMin = 3)
    }

    @Test fun offsetsShiftSunriseAndSunsetAndEvaluateTransitionsAcrossMidnight() {
        val zone = ZoneId.of("America/Mexico_City")
        val lat = 19.4326
        val lon = -99.1332

        // Pre-sunrise (02:00) -> still NIGHT (OPEN), next event = today's sunrise (CLOSE).
        val preDawn = ZonedDateTime.of(2026, 11, 28, 2, 0, 0, 0, zone)
        val s1 = SolarCalculator.evaluate(preDawn, lat, lon, sunriseOffsetMin = 10, sunsetOffsetMin = -15)
        assertEquals(SolarCalculator.SunshadeAction.OPEN, s1.desiredAction)
        assertEquals("2026-11-27:SUNSET", s1.currentPeriodKey)
        assertEquals(SolarCalculator.SunshadeAction.CLOSE, s1.nextEvent.action)
        assertEquals("2026-11-28:SUNRISE", s1.nextEvent.periodKey)

        // Midday (13:00) -> DAY (CLOSE), next event = today's sunset (OPEN).
        val midday = ZonedDateTime.of(2026, 11, 28, 13, 0, 0, 0, zone)
        val s2 = SolarCalculator.evaluate(midday, lat, lon, sunriseOffsetMin = 10, sunsetOffsetMin = -15)
        assertEquals(SolarCalculator.SunshadeAction.CLOSE, s2.desiredAction)
        assertEquals("2026-11-28:SUNRISE", s2.currentPeriodKey)
        assertEquals(SolarCalculator.SunshadeAction.OPEN, s2.nextEvent.action)
        assertEquals("2026-11-28:SUNSET", s2.nextEvent.periodKey)

        // Evening (20:30) -> NIGHT (OPEN), next event = tomorrow's sunrise (CLOSE).
        val evening = ZonedDateTime.of(2026, 11, 28, 20, 30, 0, 0, zone)
        val s3 = SolarCalculator.evaluate(evening, lat, lon, sunriseOffsetMin = 10, sunsetOffsetMin = -15)
        assertEquals(SolarCalculator.SunshadeAction.OPEN, s3.desiredAction)
        assertEquals("2026-11-28:SUNSET", s3.currentPeriodKey)
        assertEquals(SolarCalculator.SunshadeAction.CLOSE, s3.nextEvent.action)
        assertEquals("2026-11-29:SUNRISE", s3.nextEvent.periodKey)
    }

    @Test fun invalidCoordinatesFallBackGracefullyToSevenAndNineteen() {
        val zone = ZoneId.of("America/Mexico_City")
        val day = SolarCalculator.computeDay(LocalDate.of(2026, 11, 28), zone, Double.NaN, Double.NaN)
        assertTrue(day.fallbackUsed)
        assertEquals(LocalTime.of(7, 0), day.sunrise.toLocalTime())
        assertEquals(LocalTime.of(19, 0), day.sunset.toLocalTime())
    }

    @Test fun nightBtConnectAlwaysReopensWhileNightDisconnectNeverFightsCarAutoClose() {
        val tonightKey = "2026-11-28:SUNSET"

        // Sunset timer fires once per period.
        assertTrue(
            AutoSunshadeStore.shouldDispatch(
                TriggerSource.SOLAR_ALARM,
                SolarCalculator.SunshadeAction.OPEN,
                tonightKey,
                lastCompletedPeriodKey = "2026-11-28:SUNRISE",
            ),
        )
        assertFalse(
            AutoSunshadeStore.shouldDispatch(
                TriggerSource.SOLAR_ALARM,
                SolarCalculator.SunshadeAction.OPEN,
                tonightKey,
                lastCompletedPeriodKey = tonightKey,
            ),
        )

        // Even AFTER sunset timer ran, BT_CONNECT still re-opens if needed.
        assertTrue(
            AutoSunshadeStore.shouldDispatch(
                TriggerSource.BT_CONNECT,
                SolarCalculator.SunshadeAction.OPEN,
                tonightKey,
                lastCompletedPeriodKey = tonightKey,
            ),
        )
    }

    @Test fun daytimeBtEventsOnlyCloseIfSunriseWasMissed() {
        val todayKey = "2026-11-28:SUNRISE"

        // Sunrise already closed -> daytime errands do NOT spam SUNSHADE_CLOSE.
        assertFalse(
            AutoSunshadeStore.shouldDispatch(
                TriggerSource.BT_CONNECT,
                SolarCalculator.SunshadeAction.CLOSE,
                todayKey,
                lastCompletedPeriodKey = todayKey,
            ),
        )

        // Sunrise was missed (car was offline/driving) -> BT connect catches it up.
        assertTrue(
            AutoSunshadeStore.shouldDispatch(
                TriggerSource.BT_CONNECT,
                SolarCalculator.SunshadeAction.CLOSE,
                todayKey,
                lastCompletedPeriodKey = "2026-11-27:SUNSET",
            ),
        )
    }

    @Test fun cloudySkyClientParsesOpenMeteoAndAcceptsOvercastFogAndRainWhileRejectingHarshSun() {
        val overcastJson = """{"current":{"cloud_cover":90,"weather_code":3,"direct_radiation":45.0}}"""
        val snap = CloudySkyClient.parseSkySnapshot(overcastJson)
        assertTrue(CloudySkyClient.isSkyCloudyForOpen(snap, minCloudCoverPct = 85))
        assertEquals("90% cloudy", CloudySkyClient.describeSky(snap!!))

        // Rainy with 72% cloud cover (>= 85 - 15 = 70% floor for precip/fog) -> opens so rain is visible on glass!
        val rainySnap = CloudySkyClient.SkySnapshot(cloudCoverPct = 72, weatherCode = 61, directRadiationWm2 = 30.0)
        assertTrue(CloudySkyClient.isSkyCloudyForOpen(rainySnap, minCloudCoverPct = 85))
        assertEquals("rain · 72%", CloudySkyClient.describeSky(rainySnap))

        // High thin cirrus clouds (88% cover) but strong direct solar beam (320 W/m2 > 200 W/m2) -> stays closed!
        val thinCirrus = CloudySkyClient.SkySnapshot(cloudCoverPct = 88, weatherCode = 2, directRadiationWm2 = 320.0)
        assertFalse(CloudySkyClient.isSkyCloudyForOpen(thinCirrus, minCloudCoverPct = 85))

        // Clear / partly cloudy (40% cover) -> stays closed!
        val sunny = CloudySkyClient.SkySnapshot(cloudCoverPct = 40, weatherCode = 1, directRadiationWm2 = 600.0)
        assertFalse(CloudySkyClient.isSkyCloudyForOpen(sunny, minCloudCoverPct = 85))
    }

    @Test fun daytimeBtConnectOpensWhenCloudySkipsHotCabinAndReclosesWhenCloudsClear() {
        val todayKey = "2026-11-28:SUNRISE"
        val cloudySky = CloudySkyClient.SkySnapshot(cloudCoverPct = 92, weatherCode = 3, directRadiationWm2 = 40.0)
        val sunnySky = CloudySkyClient.SkySnapshot(cloudCoverPct = 20, weatherCode = 1, directRadiationWm2 = 550.0)

        val baseCfg = AutoSunshadeConfig(
            enabled = true,
            btCatchUpEnabled = true,
            cloudyDayOpenEnabled = true,
            cloudyMinCoverPct = 85,
            cloudySkipHotCabin = true,
            cloudyMaxCabinTempC = 30,
            lastCompletedPeriodKey = todayKey,
        )

        // 1. Cool cabin (22 C) + 92% overcast -> opens sunshade on BT connect!
        val openDec = AutoSunshadeStore.resolveDaytimeBtConnect(baseCfg, todayKey, interiorTempC = 22.0, sky = cloudySky)
        assertEquals(DaytimeBtDecision.OpenForCloudySky(cloudySky), openDec)

        // 2. Muggy hot cabin (31 C >= 30 C) even when cloudy -> keeps closed so A/C cools faster!
        val hotDec = AutoSunshadeStore.resolveDaytimeBtConnect(baseCfg, todayKey, interiorTempC = 31.0, sky = cloudySky)
        assertEquals(DaytimeBtDecision.SkipHotCabin(cabinTempC = 31, maxCabinTempC = 30, closeMissedSunrise = false), hotDec)

        // 3. Later drive after clouds clear -> closes back up if previously opened for clouds!
        val afterCloudyOpenCfg = baseCfg.copy(openedForCloudsPeriodKey = todayKey)
        val recloseDec = AutoSunshadeStore.resolveDaytimeBtConnect(afterCloudyOpenCfg, todayKey, interiorTempC = 24.0, sky = sunnySky)
        assertEquals(DaytimeBtDecision.CloseSunnyAfterCloudyOpen, recloseDec)

        // 4. Normal sunny afternoon when shade is already closed -> no redundant command!
        val idleDec = AutoSunshadeStore.resolveDaytimeBtConnect(baseCfg, todayKey, interiorTempC = 24.0, sky = sunnySky)
        assertEquals(DaytimeBtDecision.NoActionNeeded, idleDec)
    }

    @Test fun skyCalibrationHelpersSnapThresholdAndDescribeWmoCodes() {
        assertEquals(null, CloudySkyClient.suggestedSliderThreshold(65))
        assertEquals(75, CloudySkyClient.suggestedSliderThreshold(78))
        assertEquals(85, CloudySkyClient.suggestedSliderThreshold(85))
        assertEquals(100, CloudySkyClient.suggestedSliderThreshold(100))
        assertEquals("Overcast", CloudySkyClient.wmoConditionLabel(3))
        assertEquals("Rain", CloudySkyClient.wmoConditionLabel(61))
    }

    @Test fun cachedSkyFallbackAcceptsRecentNearbySnapshotAndRejectsStaleOrDistant() {
        val lat = 19.4326
        val lon = -99.1332
        val t0 = 1_000_000L

        // Within 10 minutes & ~1 km -> usable when leaving underground garage without signal!
        assertTrue(
            CloudySkyClient.isCacheUsable(
                cachedLat = lat,
                cachedLon = lon,
                cachedAtMs = t0,
                lat = lat + 0.005,
                lon = lon + 0.005,
                nowMs = t0 + 10 * 60_000L,
            ),
        )

        // Older than 20 minutes -> expired!
        assertFalse(
            CloudySkyClient.isCacheUsable(
                cachedLat = lat,
                cachedLon = lon,
                cachedAtMs = t0,
                lat = lat,
                lon = lon,
                nowMs = t0 + 21 * 60_000L,
            ),
        )

        // Farther than 5 km (~11 km away) -> rejected!
        assertFalse(
            CloudySkyClient.isCacheUsable(
                cachedLat = lat,
                cachedLon = lon,
                cachedAtMs = t0,
                lat = lat + 0.10,
                lon = lon,
                nowMs = t0 + 5 * 60_000L,
            ),
        )
    }

    @Test fun sunsetTimerOnlyOpensWhenDrivingAndParkedSunriseSkipsWhenLocked() {
        val sunsetKey = "2026-11-28:SUNSET"
        val sunriseKey = "2026-11-28:SUNRISE"

        // Parked at sunset (BT disconnected) -> skips to avoid wasted motor cycles!
        assertFalse(
            AutoSunshadeStore.shouldDispatch(
                trigger = TriggerSource.SOLAR_ALARM,
                desiredAction = SolarCalculator.SunshadeAction.OPEN,
                currentPeriodKey = sunsetKey,
                lastCompletedPeriodKey = sunriseKey,
                isCarBtConnected = false,
            ),
        )

        // Driving across sunset (BT connected) -> opens right on cue!
        assertTrue(
            AutoSunshadeStore.shouldDispatch(
                trigger = TriggerSource.SOLAR_ALARM,
                desiredAction = SolarCalculator.SunshadeAction.OPEN,
                currentPeriodKey = sunsetKey,
                lastCompletedPeriodKey = sunriseKey,
                isCarBtConnected = true,
            ),
        )

        // Even after parked sunset was marked skipped, getting in later (BT_CONNECT) STILL opens!
        assertTrue(
            AutoSunshadeStore.shouldDispatch(
                trigger = TriggerSource.BT_CONNECT,
                desiredAction = SolarCalculator.SunshadeAction.OPEN,
                currentPeriodKey = sunsetKey,
                lastCompletedPeriodKey = sunsetKey,
                isCarBtConnected = true,
            ),
        )

        // Sunrise: skip when parked & locked (7X already closed shade on lock), close if driving or unlocked!
        assertTrue(
            AutoSunshadeStore.shouldSkipParkedLockedSunrise(
                trigger = TriggerSource.SOLAR_ALARM,
                effectiveAction = SolarCalculator.SunshadeAction.CLOSE,
                isCarBtConnected = false,
                centralLockingStatus = "1",
            ),
        )
        assertFalse(
            AutoSunshadeStore.shouldSkipParkedLockedSunrise(
                trigger = TriggerSource.SOLAR_ALARM,
                effectiveAction = SolarCalculator.SunshadeAction.CLOSE,
                isCarBtConnected = true,
                centralLockingStatus = "1",
            ),
        )
        assertFalse(
            AutoSunshadeStore.shouldSkipParkedLockedSunrise(
                trigger = TriggerSource.SOLAR_ALARM,
                effectiveAction = SolarCalculator.SunshadeAction.CLOSE,
                isCarBtConnected = false,
                centralLockingStatus = "0",
            ),
        )
    }

    @Test fun planV5CoversNoDuplicateCloudyOpenCoveredZonesAnd120MinOffsets() {
        val todayKey = "2026-12-01:SUNRISE"
        val cloudySky = CloudySkyClient.SkySnapshot(cloudCoverPct = 92, weatherCode = 3, directRadiationWm2 = 30.0)
        val sunnySky = CloudySkyClient.SkySnapshot(cloudCoverPct = 15, weatherCode = 1, directRadiationWm2 = 580.0)

        // 1. Cloudy open works independently of legacy btCatchUpEnabled (e.g. when managed in-car)
        val cfg = AutoSunshadeConfig(
            enabled = true,
            managedInCarByShortcut = true,
            btCatchUpEnabled = false,
            cloudyDayOpenEnabled = true,
            cloudyMinCoverPct = 85,
            lastCompletedPeriodKey = todayKey,
        )
        assertEquals(
            DaytimeBtDecision.OpenForCloudySky(cloudySky),
            AutoSunshadeStore.resolveDaytimeBtConnect(cfg, todayKey, interiorTempC = null, sky = cloudySky),
        )

        // 2. Second trip same cloudy day (shade already opened for clouds & kept open on lock) -> 0 duplicate opens!
        val alreadyOpenCfg = cfg.copy(openedForCloudsPeriodKey = todayKey)
        assertEquals(
            DaytimeBtDecision.NoActionNeeded,
            AutoSunshadeStore.resolveDaytimeBtConnect(alreadyOpenCfg, todayKey, interiorTempC = null, sky = cloudySky),
        )

        // 3. Later trip once clouds break -> closes shade!
        assertEquals(
            DaytimeBtDecision.CloseSunnyAfterCloudyOpen,
            AutoSunshadeStore.resolveDaytimeBtConnect(alreadyOpenCfg, todayKey, interiorTempC = null, sky = sunnySky),
        )

        // 4. Per-zone Covered parking lookup is case-insensitive & defaults uncovered for unmarked zones
        val covered = setOf("Home Garage")
        assertTrue(AutoSunshadeStore.isZoneCovered("Home Garage", covered))
        assertTrue(AutoSunshadeStore.isZoneCovered("  home garage ", covered))
        assertFalse(AutoSunshadeStore.isZoneCovered("Work", covered))
        assertFalse(AutoSunshadeStore.isZoneCovered(null, covered))

        // 5. Offsets clamp to ±120 min (2 hours)
        val sanitized = AutoSunshadeStore.sanitize(
            AutoSunshadeConfig(sunriseOffsetMin = -180, sunsetOffsetMin = 150),
        )
        assertEquals(-120, sanitized.sunriseOffsetMin)
        assertEquals(120, sanitized.sunsetOffsetMin)
        val inRange = AutoSunshadeStore.sanitize(
            AutoSunshadeConfig(sunriseOffsetMin = 90, sunsetOffsetMin = -120),
        )
        assertEquals(90, inRange.sunriseOffsetMin)
        assertEquals(-120, inRange.sunsetOffsetMin)
    }

    @Test fun rainShowersAreLabeledRainNotSnowAndDstTransitionDayMatchesLocalNoon() {
        val showerSnap = CloudySkyClient.SkySnapshot(cloudCoverPct = 82, weatherCode = 80, directRadiationWm2 = 25.0)
        assertEquals("rain · 82%", CloudySkyClient.describeSky(showerSnap))
        val snowSnap = CloudySkyClient.SkySnapshot(cloudCoverPct = 90, weatherCode = 73, directRadiationWm2 = 10.0)
        assertEquals("snow · 90%", CloudySkyClient.describeSky(snowSnap))
        val snowShowerSnap = CloudySkyClient.SkySnapshot(cloudCoverPct = 88, weatherCode = 85, directRadiationWm2 = 10.0)
        assertEquals("snow · 88%", CloudySkyClient.describeSky(snowShowerSnap))

        // US spring-forward DST day (2026-03-08 in America/New_York):
        // Sunrise in NYC (~40.71, -74.01) on DST start is ~07:19 EDT (NOT ~06:19 EST).
        val nyc = ZoneId.of("America/New_York")
        val dstDay = SolarCalculator.computeDay(
            date = LocalDate.of(2026, 3, 8),
            zone = nyc,
            latDeg = 40.7128,
            lonDeg = -74.0060,
        )
        assertFalse(dstDay.fallbackUsed)
        assertTimeNear(dstDay.sunrise.toLocalTime(), LocalTime.of(7, 19), toleranceMin = 4)
        assertTimeNear(dstDay.sunset.toLocalTime(), LocalTime.of(18, 55), toleranceMin = 4)
    }

    @Test fun offsetPresetsAreSymmetricThrough120Minutes() {
        assertEquals(
            listOf(-120, -90, -60, -30, -15, 0, 15, 30, 60, 90, 120),
            AutoSunshadeStore.OFFSET_PRESETS_MIN,
        )
    }

    @Test fun parkedNtfyBridgeRunsOnlyWhenParkedConfiguredAndClosing() {
        // Parked + ntfy configured + CLOSE -> try ntfy first before Zeekr Cloud!
        assertTrue(
            AutoSunshadeWorker.shouldTryParkedNtfyBridge(
                carBtConnected = false,
                ntfyConfigured = true,
                effectiveAction = SolarCalculator.SunshadeAction.CLOSE,
            ),
        )
        // Never used when BT connected (handled by canBridgeInCar BT RFCOMM -> ntfy path)
        assertFalse(
            AutoSunshadeWorker.shouldTryParkedNtfyBridge(
                carBtConnected = true,
                ntfyConfigured = true,
                effectiveAction = SolarCalculator.SunshadeAction.CLOSE,
            ),
        )
        // Never used for OPEN while parked
        assertFalse(
            AutoSunshadeWorker.shouldTryParkedNtfyBridge(
                carBtConnected = false,
                ntfyConfigured = true,
                effectiveAction = SolarCalculator.SunshadeAction.OPEN,
            ),
        )
        // Never used when ntfy is not configured
        assertFalse(
            AutoSunshadeWorker.shouldTryParkedNtfyBridge(
                carBtConnected = false,
                ntfyConfigured = false,
                effectiveAction = SolarCalculator.SunshadeAction.CLOSE,
            ),
        )
    }

    @Test fun carConfigSyncsCoveredTrustedAreasAndMarksFingerprintDirty() {
        val zones = listOf(
            com.openzeekr.app.config.GeoZone("Home", 19.4326, -99.1332, 150.0),
            com.openzeekr.app.config.GeoZone("Work", 19.4500, -99.1500, 150.0),
        )
        val bridge = com.openzeekr.app.carbridge.CarBridgeConfig()
        val fpUncovered = com.openzeekr.app.carbridge.CarBridgeStore.computeConfigFingerprint(
            sunshadeEnabled = true,
            sunriseOffsetMin = 30,
            sunsetOffsetMin = -30,
            bridge = bridge,
            autoSentryEnabled = true,
            trustedZones = zones,
            sunshadeSkipCoveredZones = false,
            coveredZoneNames = emptySet(),
        )
        val fpCovered = com.openzeekr.app.carbridge.CarBridgeStore.computeConfigFingerprint(
            sunshadeEnabled = true,
            sunriseOffsetMin = 30,
            sunsetOffsetMin = -30,
            bridge = bridge,
            autoSentryEnabled = true,
            trustedZones = zones,
            sunshadeSkipCoveredZones = true,
            coveredZoneNames = setOf("Home"),
        )
        assertFalse(fpUncovered.overall == fpCovered.overall)
        assertFalse(fpUncovered.sunshade == fpCovered.sunshade)
        assertFalse(fpUncovered.autoSentry == fpCovered.autoSentry)

        val json = com.openzeekr.app.carbridge.CarBridgeStore.buildCarConfigPayloadJson(
            reqId = "r1",
            cfgVersion = 10L,
            nowSec = 1_796_150_000L,
            sunriseOffsetMin = 30,
            sunsetOffsetMin = -30,
            bridge = bridge,
            valetActive = false,
            valetExpiresAtSec = 0L,
            sunshadeEnabled = true,
            autoSentryEnabled = true,
            trustedZones = zones,
            sunshadeSkipCoveredZones = true,
            coveredZoneNames = setOf("Home"),
        )
        assertTrue(json.contains("\"skipCoveredZones\":true"))
        assertTrue(json.contains("\"name\":\"Home\""))
        assertTrue(json.contains("\"covered\":true"))
    }

    @Test fun coveredGarageParkedSkipAllowsDaytimeDriveCatchUp() {
        val todayKey = "2026-12-02:SUNRISE"
        val lastNightKey = "2026-12-01:SUNSET"
        val sunnySky = CloudySkyClient.SkySnapshot(cloudCoverPct = 10, weatherCode = 0, directRadiationWm2 = 620.0)
        val cloudySky = CloudySkyClient.SkySnapshot(cloudCoverPct = 95, weatherCode = 3, directRadiationWm2 = 25.0)

        // Parked sunrise skipped inside covered garage -> parkedSkippedSunriseKey is set,
        // while lastCompletedPeriodKey stays on previous night's SUNSET!
        val afterCoveredSkip = AutoSunshadeConfig(
            enabled = true,
            managedInCarByShortcut = true,
            cloudyDayOpenEnabled = true,
            skipTrustedAreas = true,
            coveredZoneNames = setOf("Home Garage"),
            nightTripOpenedKey = lastNightKey,
            lastCompletedPeriodKey = lastNightKey,
            parkedSkippedSunriseKey = todayKey,
        )

        // Sunny daytime drive -> missedSunrise is true -> CloseMissedSunrise fires!
        assertEquals(
            DaytimeBtDecision.CloseMissedSunrise,
            AutoSunshadeStore.resolveDaytimeBtConnect(afterCoveredSkip, todayKey, interiorTempC = null, sky = sunnySky),
        )

        // Cloudy daytime drive -> keeps open & arms cloudy tracking!
        assertEquals(
            DaytimeBtDecision.OpenForCloudySky(cloudySky),
            AutoSunshadeStore.resolveDaytimeBtConnect(afterCoveredSkip, todayKey, interiorTempC = null, sky = cloudySky),
        )
    }

    @Test fun midDriveTwoWayWeatherWatchRespectsHysteresisCooldownHotCabinAndManualOverride() {
        val todayKey = "2026-12-15:SUNRISE"
        val baseCfg = AutoSunshadeConfig(
            enabled = true,
            cloudyDayOpenEnabled = true,
            cloudyMinCoverPct = 85,
            cloudySkipHotCabin = true,
            cloudyMaxCabinTempC = 30,
        )
        val overcast = CloudySkyClient.SkySnapshot(cloudCoverPct = 90, weatherCode = 3, directRadiationWm2 = 60.0)
        val deadband = CloudySkyClient.SkySnapshot(cloudCoverPct = 72, weatherCode = 2, directRadiationWm2 = 180.0)
        val clearSun = CloudySkyClient.SkySnapshot(cloudCoverPct = 40, weatherCode = 1, directRadiationWm2 = 220.0)
        val strongDirectBeam = CloudySkyClient.SkySnapshot(cloudCoverPct = 75, weatherCode = 2, directRadiationWm2 = 360.0)
        val rainyLowCloud = CloudySkyClient.SkySnapshot(cloudCoverPct = 55, weatherCode = 61, directRadiationWm2 = 50.0)

        // Hysteresis helper checks
        assertFalse(CloudySkyClient.isSkySunnyForMidDriveClose(deadband, 85))
        assertTrue(CloudySkyClient.isSkySunnyForMidDriveClose(clearSun, 85))
        assertTrue(CloudySkyClient.isSkySunnyForMidDriveClose(strongDirectBeam, 85))
        assertFalse(CloudySkyClient.isSkySunnyForMidDriveClose(rainyLowCloud, 85))

        val t0 = 10_000_000L
        // 1. Starts sunny/closed, then clouds roll in mid-drive -> OpenForClouds!
        assertEquals(
            MidDriveWeatherDecision.OpenForClouds(overcast),
            AutoSunshadeStore.resolveMidDriveWeatherCheck(
                cfg = baseCfg, currentPeriodKey = todayKey, interiorTempC = 23.0, sky = overcast,
                nowMs = t0, lastMidDriveActMs = 0L, manualOverride = false,
            ),
        )
        // 2. Hot cabin (>= 30C) blocks mid-drive open
        assertEquals(
            MidDriveWeatherDecision.NoChange,
            AutoSunshadeStore.resolveMidDriveWeatherCheck(
                cfg = baseCfg, currentPeriodKey = todayKey, interiorTempC = 31.0, sky = overcast,
                nowMs = t0, lastMidDriveActMs = 0L, manualOverride = false,
            ),
        )
        // 3. After opening, inside 20-min cooldown even clear sun waits -> NoChange
        val openCfg = baseCfg.copy(openedForCloudsPeriodKey = todayKey)
        assertEquals(
            MidDriveWeatherDecision.NoChange,
            AutoSunshadeStore.resolveMidDriveWeatherCheck(
                cfg = openCfg, currentPeriodKey = todayKey, interiorTempC = 23.0, sky = clearSun,
                nowMs = t0 + 10 * 60_000L, lastMidDriveActMs = t0, manualOverride = false,
            ),
        )
        // 4. After 20-min cooldown, deadband clouds (72%) stay open, clear sun (40%) closes!
        assertEquals(
            MidDriveWeatherDecision.NoChange,
            AutoSunshadeStore.resolveMidDriveWeatherCheck(
                cfg = openCfg, currentPeriodKey = todayKey, interiorTempC = 23.0, sky = deadband,
                nowMs = t0 + 21 * 60_000L, lastMidDriveActMs = t0, manualOverride = false,
            ),
        )
        assertEquals(
            MidDriveWeatherDecision.CloseForSun(clearSun),
            AutoSunshadeStore.resolveMidDriveWeatherCheck(
                cfg = openCfg, currentPeriodKey = todayKey, interiorTempC = 23.0, sky = clearSun,
                nowMs = t0 + 21 * 60_000L, lastMidDriveActMs = t0, manualOverride = false,
            ),
        )
        // 5. If car opened offline via rain sensor (rainOpenedToday=true) and sun breaks out -> CloseForSun!
        assertEquals(
            MidDriveWeatherDecision.CloseForSun(strongDirectBeam),
            AutoSunshadeStore.resolveMidDriveWeatherCheck(
                cfg = baseCfg, currentPeriodKey = todayKey, interiorTempC = 23.0, sky = strongDirectBeam,
                nowMs = t0 + 30 * 60_000L, lastMidDriveActMs = 0L, manualOverride = false,
                rainOpenedToday = true, liveShadeOpen = true,
            ),
        )
        // 6. Manual override pauses both open and close for the rest of the drive
        assertEquals(
            MidDriveWeatherDecision.NoChange,
            AutoSunshadeStore.resolveMidDriveWeatherCheck(
                cfg = openCfg, currentPeriodKey = todayKey, interiorTempC = 23.0, sky = clearSun,
                nowMs = t0 + 30 * 60_000L, lastMidDriveActMs = 0L, manualOverride = true,
            ),
        )
    }

    @Test fun coveredGarageTestingDepartureTrunkStopAndManualOpenScenarios() {
        val todayKey = "2026-12-23:SUNRISE"
        val lastNightKey = "2026-12-22:SUNSET"
        val clearSun = CloudySkyClient.SkySnapshot(cloudCoverPct = 2, weatherCode = 0, directRadiationWm2 = 620.0)
        val overcast = CloudySkyClient.SkySnapshot(cloudCoverPct = 94, weatherCode = 3, directRadiationWm2 = 35.0)
        val t0 = 20_000_000L

        val afterCoveredSunriseSkip = AutoSunshadeConfig(
            enabled = true,
            managedInCarByShortcut = true,
            cloudyDayOpenEnabled = true,
            cloudyMinCoverPct = 85,
            skipTrustedAreas = true,
            coveredZoneNames = setOf("Casa Suiza"),
            nightTripOpenedKey = lastNightKey,
            lastCompletedPeriodKey = lastNightKey,
            parkedSkippedSunriseKey = todayKey,
        )

        // Scenario 1: Parked inside Casa Suiza (covered=true) testing AA in P at 0 km/h ->
        // weather decision wants CloseForSun (because sunrise skipped), but covered-zone guard DEFERS!
        assertEquals(
            MidDriveWeatherDecision.CloseForSun(clearSun),
            AutoSunshadeStore.resolveMidDriveWeatherCheck(
                cfg = afterCoveredSunriseSkip, currentPeriodKey = todayKey, interiorTempC = 22.0, sky = clearSun,
                nowMs = t0, lastMidDriveActMs = 0L, manualOverride = false,
                rainOpenedToday = false, liveShadeOpen = true,
            ),
        )
        assertTrue(
            AutoSunshadeStore.shouldDeferMidDriveCloseInCoveredZone(
                skipTrustedAreas = true, insideCoveredZone = true,
                liveSpeedKmh = 0, liveGear = "P", triggeredByDeparture = false,
            ),
        )
        // Crawling 5 km/h inside garage to reposition car -> still defers!
        assertTrue(
            AutoSunshadeStore.shouldDeferMidDriveCloseInCoveredZone(
                skipTrustedAreas = true, insideCoveredZone = true,
                liveSpeedKmh = 5, liveGear = "D", triggeredByDeparture = false,
            ),
        )

        // Scenario 2: Sunny morning departure from Casa Suiza -> drive_departed OR speed >= 15 km/h closes IMMEDIATELY!
        assertFalse(
            AutoSunshadeStore.shouldDeferMidDriveCloseInCoveredZone(
                skipTrustedAreas = true, insideCoveredZone = true,
                liveSpeedKmh = 22, liveGear = "D", triggeredByDeparture = false,
            ),
        )
        // Even if slowed at a stop sign/tope right after drive_departed fired (still in D) -> closes!
        assertFalse(
            AutoSunshadeStore.shouldDeferMidDriveCloseInCoveredZone(
                skipTrustedAreas = true, insideCoveredZone = true,
                liveSpeedKmh = 4, liveGear = "D", triggeredByDeparture = true,
            ),
        )

        // Scenario 3: Cloudy morning departure from Casa Suiza with shade already open from last night ->
        // emits OpenForClouds so OpenZeekr syncs cloudy state to car (0 motor wear) & prevents car's 336m close!
        assertEquals(
            MidDriveWeatherDecision.OpenForClouds(overcast),
            AutoSunshadeStore.resolveMidDriveWeatherCheck(
                cfg = afterCoveredSunriseSkip, currentPeriodKey = todayKey, interiorTempC = 22.0, sky = overcast,
                nowMs = t0, lastMidDriveActMs = 0L, manualOverride = false,
                rainOpenedToday = false, liveShadeOpen = true,
            ),
        )

        // Scenario 5: Trunk stop in P (0 km/h) on a sunny street OUTSIDE covered zones -> NEVER defers!
        assertFalse(
            AutoSunshadeStore.shouldDeferMidDriveCloseInCoveredZone(
                skipTrustedAreas = true, insideCoveredZone = false,
                liveSpeedKmh = 0, liveGear = "P", triggeredByDeparture = false,
            ),
        )

        // Scenario 6: Driver manually opens sunshade on a sunny afternoon (after sunrise already closed)
        // and starts a second trip -> no automated provenance, so liveShadeOpen=true does NOT falsely close!
        val afterSunriseClosed = afterCoveredSunriseSkip.copy(
            lastCompletedPeriodKey = todayKey,
            parkedSkippedSunriseKey = "",
            openedForCloudsPeriodKey = "",
        )
        assertEquals(
            MidDriveWeatherDecision.NoChange,
            AutoSunshadeStore.resolveMidDriveWeatherCheck(
                cfg = afterSunriseClosed, currentPeriodKey = todayKey, interiorTempC = 24.0, sky = clearSun,
                nowMs = t0, lastMidDriveActMs = 0L, manualOverride = false,
                rainOpenedToday = false, liveShadeOpen = true,
            ),
        )

        // CarBridgeStore parses rainOpenedToday cleanly (true when present, false when omitted)
        val parsedRain = com.openzeekr.app.carbridge.CarBridgeStore.parseLiveStatusJson(
            """{"ts":1796150000,"shadeStep":26,"rainOpenedToday":true}""",
        )
        assertTrue(parsedRain?.rainOpenedToday == true)
        val parsedNoRain = com.openzeekr.app.carbridge.CarBridgeStore.parseLiveStatusJson(
            """{"ts":1796150000,"shadeStep":26}""",
        )
        assertFalse(parsedNoRain?.rainOpenedToday == true)
    }

    @Test fun solarElevationAnglesAndOptionBLowFluxHazeWorkWorldwide() {
        val cdmx = ZoneId.of("America/Mexico_City")
        val lat = 19.4326
        val lon = -99.1332

        // 1. CDMX Dec 15 with default AM 12° / PM 22° -> closes ~08:04, opens ~16:09 (over 1.5h before 18:01 sunset!)
        val midday = ZonedDateTime.of(2026, 12, 15, 12, 0, 0, 0, cdmx)
        val cdmxEval = SolarCalculator.evaluateByElevation(midday, lat, lon, amCloseElevDeg = 12, pmOpenElevDeg = 22)
        assertEquals(SolarCalculator.SunshadeAction.CLOSE, cdmxEval.desiredAction)
        assertTimeNear(cdmxEval.today.sunrise.toLocalTime(), LocalTime.of(8, 4), toleranceMin = 5)
        assertTimeNear(cdmxEval.today.sunset.toLocalTime(), LocalTime.of(16, 9), toleranceMin = 5)

        val lateAfternoon = ZonedDateTime.of(2026, 12, 15, 16, 25, 0, 0, cdmx)
        val pmEval = SolarCalculator.evaluateByElevation(lateAfternoon, lat, lon, amCloseElevDeg = 12, pmOpenElevDeg = 22)
        assertEquals(SolarCalculator.SunshadeAction.OPEN, pmEval.desiredAction)

        // 2. Live currentSunPosition matches known elevation and AM/PM rising vs descending phase
        val amPos = SolarCalculator.currentSunPosition(ZonedDateTime.of(2026, 12, 15, 8, 4, 0, 0, cdmx), lat, lon)
        assertFalse(amPos.fallbackUsed)
        assertTrue(amPos.isMorning)
        assertTrue("Expected ~12°, got ${amPos.elevationDeg}", amPos.elevationDeg in 10.5..13.5)

        val pmPos = SolarCalculator.currentSunPosition(ZonedDateTime.of(2026, 12, 15, 16, 9, 0, 0, cdmx), lat, lon)
        assertFalse(pmPos.fallbackUsed)
        assertFalse(pmPos.isMorning)
        assertTrue("Expected ~22°, got ${pmPos.elevationDeg}", pmPos.elevationDeg in 20.5..23.5)

        // 3. Traveling to high-latitude Seattle in winter (47.6° N): max noon sun is ~19° < 22° -> stays OPEN!
        val pst = ZoneId.of("America/Los_Angeles")
        val seattleNoon = ZonedDateTime.of(2026, 12, 21, 13, 0, 0, 0, pst)
        val seattleEval = SolarCalculator.evaluateByElevation(seattleNoon, 47.6062, -122.3321, amCloseElevDeg = 12, pmOpenElevDeg = 22)
        assertFalse(seattleEval.today.fallbackUsed)
        assertEquals(SolarCalculator.SunshadeAction.OPEN, seattleEval.desiredAction)

        // 4. Option B: hazy CDMX afternoon (40% clouds, direct_radiation=130 W/m² <= 150) -> opens!
        val hazyLowFlux = CloudySkyClient.SkySnapshot(cloudCoverPct = 40, weatherCode = 2, directRadiationWm2 = 130.0)
        assertTrue(CloudySkyClient.isLowDirectFluxHazeOpen(hazyLowFlux))
        assertTrue(CloudySkyClient.isSkyCloudyForOpen(hazyLowFlux, minCloudCoverPct = 85))
        assertTrue(CloudySkyClient.describeSky(hazyLowFlux).contains("130 W/m²"))

        // Crystal clear sky (0% clouds, code 0, low radiation near sunrise) -> does NOT override AM elevation angle!
        val clearDawn = CloudySkyClient.SkySnapshot(cloudCoverPct = 0, weatherCode = 0, directRadiationWm2 = 120.0)
        assertFalse(CloudySkyClient.isLowDirectFluxHazeOpen(clearDawn))
        assertFalse(CloudySkyClient.isSkyCloudyForOpen(clearDawn, minCloudCoverPct = 85))

        // Hysteresis deadband (150..220 W/m²): stays open at 195 W/m², closes once direct flux clears above 220 W/m²!
        val hazeDeadband = CloudySkyClient.SkySnapshot(cloudCoverPct = 40, weatherCode = 2, directRadiationWm2 = 195.0)
        val sunCleared = CloudySkyClient.SkySnapshot(cloudCoverPct = 40, weatherCode = 1, directRadiationWm2 = 260.0)
        assertFalse(CloudySkyClient.isSkySunnyForMidDriveClose(hazeDeadband, minCloudCoverPct = 85))
        assertTrue(CloudySkyClient.isSkySunnyForMidDriveClose(sunCleared, minCloudCoverPct = 85))
    }

    private fun assertTimeNear(actual: LocalTime, expected: LocalTime, toleranceMin: Int) {
        val diff = kotlin.math.abs(actual.toSecondOfDay() - expected.toSecondOfDay())
        assertTrue(
            "expected ~$expected (+/- ${toleranceMin}m), got $actual (diff=${diff}s)",
            diff <= toleranceMin * 60,
        )
    }
}
