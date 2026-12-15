package com.openzeekr.app.energy

import com.openzeekr.app.carlogs.CarLogsStore
import com.openzeekr.app.carlogs.TripLogEntry
import com.openzeekr.app.config.GeoZone
import io.aawireless.wirelessaamanipulator.hud.AaNavHudStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalEnergyModelTest {

    @Test
    fun sportModeAndHeavyWazeTrafficIncreasePredictedConsumption() {
        val model = PersonalEnergyModel.defaultModel(100.0)

        // Same 15 km trip: normal arterial (20 min = 45 km/h) vs heavy Waze traffic (60 min = 15 km/h)
        val normal = model.predictTrip(
            TripQuery(
                distKm = 15.0,
                durationSec = 20 * 60L,
                ambientTempC = 28.0,
                hvacOn = true,
                hvacSetTempC = 21.0,
                driveMode = "comfort",
                currentSocPct = 70,
            ),
        )
        val heavyTraffic = model.predictTrip(
            TripQuery(
                distKm = 15.0,
                durationSec = 60 * 60L, // low km, high ETA -> Waze heavy traffic!
                ambientTempC = 28.0,
                hvacOn = true,
                hvacSetTempC = 21.0,
                driveMode = "comfort",
                currentSocPct = 70,
            ),
        )
        val sportMode = model.predictTrip(
            TripQuery(
                distKm = 15.0,
                durationSec = 20 * 60L,
                ambientTempC = 28.0,
                hvacOn = true,
                hvacSetTempC = 21.0,
                driveMode = "sport",
                currentSocPct = 70,
            ),
        )

        assertEquals(TrafficRegime.ARTERIAL, normal.trafficRegime)
        assertEquals(TrafficRegime.HEAVY_TRAFFIC, heavyTraffic.trafficRegime)
        assertTrue("Heavy traffic (low km, high ETA) should consume more energy than normal flow", heavyTraffic.kwhUsed > normal.kwhUsed)
        assertTrue("Sport mode should consume more energy than Comfort", sportMode.kwhUsed > normal.kwhUsed)
        assertTrue("Arrival SoC should be lower in heavy traffic", (heavyTraffic.arrivalSocPct ?: 100) < (normal.arrivalSocPct ?: 0))
    }

    @Test
    fun uphillConsumesMoreThanDownhillAndRoundTripAccountsForReturnDescent() {
        val model = PersonalEnergyModel.defaultModel(100.0)
        val uphill = model.predictTrip(
            TripQuery(distKm = 20.0, durationSec = 25 * 60L, elevGainM = 400.0, elevLossM = 0.0, currentSocPct = 80),
        )
        val downhill = model.predictTrip(
            TripQuery(distKm = 20.0, durationSec = 25 * 60L, elevGainM = 0.0, elevLossM = 400.0, currentSocPct = 80),
        )
        assertTrue("400m climb should use significantly more energy than 400m descent", uphill.kwhUsed > downhill.kwhUsed + 3.0)
        assertTrue("Round trip arrival SoC should be less than one-way arrival SoC", (uphill.roundTripArrivalSocPct ?: 100) < (uphill.arrivalSocPct ?: 0))
    }

    @Test
    fun modelAdaptsToPersonalHighConsumptionTripsAndStitchesShortWindows() {
        // Generate 16 synthetic trips where this driver uses ~270 Wh/km (higher than prior ~180 Wh/km)
        val trips = (1..16).map { i ->
            TripLogEntry(
                id = i.toLong(),
                startSec = 1_700_000_000L + i * 7200L,
                endSec = 1_700_000_000L + i * 7200L + 1200L,
                distKm = 15.0,
                startSoc = 80,
                endSoc = 76,
                startSocF = 80.0f,
                endSocF = 75.95f, // 4.05 kWh over 15 km = 270 Wh/km
                startRangeKm = 400,
                endRangeKm = 380,
                avgSpeedKmh = 45.0,
                maxSpeedKmh = 85,
                regenPct = 35,
                avgOutC = 22.0,
                driveMode = "comfort",
                hvacOnPct = 80,
                avgHvacSetC = 21.0,
            )
        }
        val prior = PersonalEnergyModel.defaultModel(100.0)
        val trained = PersonalEnergyModel.fit(trips, 100.0)

        assertEquals(ModelConfidence.PERSONALIZED, trained.confidence)
        assertEquals(16, trained.trainedObservations)
        val priorEst = prior.predictRealisticRange(currentSocPct = 50)
        val trainedEst = trained.predictRealisticRange(currentSocPct = 50)
        assertTrue(
            "Personalized model should predict higher Wh/km (${trainedEst.mixedWhPerKm}) than prior (${priorEst.mixedWhPerKm})",
            trainedEst.mixedWhPerKm > priorEst.mixedWhPerKm + 15,
        )
        assertTrue(
            "Highway 110 km/h range should be shorter than city range",
            trainedEst.highwayKm < trainedEst.cityKm,
        )
    }

    @Test
    fun frequentPlacesClustersDirectionalRoutesAndMatchesWazeDestination() {
        val zones = listOf(GeoZone(name = "Casa Suiza", lat = 19.4326, lng = -99.1332, radiusMeters = 200.0))
        val trips = listOf(
            // 2 outbound trips Casa Suiza -> Santa Fe (uphill)
            TripLogEntry(
                id = 1, startSec = 1000, endSec = 2800, distKm = 18.0, startSoc = 80, endSoc = 74,
                startRangeKm = 400, endRangeKm = 370, avgSpeedKmh = 36.0, maxSpeedKmh = 80, regenPct = 30,
                startZone = "Casa Suiza", startLat = 19.4326, startLon = -99.1332,
                endLat = 19.3600, endLon = -99.2600, elevGainM = 320, elevLossM = 20, driveMode = "comfort",
            ),
            TripLogEntry(
                id = 2, startSec = 10000, endSec = 11800, distKm = 18.2, startSoc = 70, endSoc = 64,
                startRangeKm = 350, endRangeKm = 320, avgSpeedKmh = 36.0, maxSpeedKmh = 82, regenPct = 32,
                startZone = "Casa Suiza", startLat = 19.4327, startLon = -99.1331,
                endLat = 19.3602, endLon = -99.2601, elevGainM = 310, elevLossM = 25, driveMode = "comfort",
            ),
            // 1 return trip Santa Fe -> Casa Suiza (downhill, uses much less SoC)
            TripLogEntry(
                id = 3, startSec = 20000, endSec = 21500, distKm = 18.0, startSoc = 64, endSoc = 62,
                startRangeKm = 320, endRangeKm = 310, avgSpeedKmh = 43.0, maxSpeedKmh = 85, regenPct = 55,
                endZone = "Casa Suiza", startLat = 19.3601, startLon = -99.2600,
                endLat = 19.4326, endLon = -99.1332, elevGainM = 20, elevLossM = 320, driveMode = "comfort",
            ),
        )

        val (places, routes) = FrequentPlacesEngine.analyze(trips, zones, 100.0)
        assertEquals(2, places.size)
        assertEquals(2, routes.size)
        val outbound = routes.first { it.originLabel == "Casa Suiza" }
        val inbound = routes.first { it.destLabel == "Casa Suiza" }
        assertEquals(2, outbound.tripCount)
        assertEquals(1, inbound.tripCount)
        assertTrue("Uphill outbound kWh should exceed downhill inbound kWh", (outbound.avgKwh ?: 0.0) > (inbound.avgKwh ?: 99.0))

        // Waze destination name match
        val matched = FrequentPlacesEngine.matchActiveNavRoute(routes, places, 19.3601, -99.2600, "Casa Suiza, CDMX")
        assertNotNull(matched)
        assertEquals("Casa Suiza", matched?.destLabel)
    }

    @Test
    fun routeEnergyClientParsesGoogleMapsAndWazeSharesAndComputesElevation() {
        val gmaps = RouteEnergyClient.extractCoordinatesFromText("https://www.google.com/maps/place/Test/@19.4326,-99.1332,15z")
        assertNotNull(gmaps)
        assertEquals(19.4326, gmaps!!.first, 0.0001)
        assertEquals(-99.1332, gmaps.second, 0.0001)

        val geo = RouteEnergyClient.extractCoordinatesFromText("geo:19.3600,-99.2600?q=Santa+Fe")
        assertNotNull(geo)
        assertEquals(19.3600, geo!!.first, 0.0001)

        val (gain, loss) = RouteEnergyClient.computeElevationClimbAndDescent(listOf(2240.0, 2241.5, 2280.0, 2260.0, 2310.0), deadbandM = 4.0)
        assertEquals(90.0, gain, 0.1) // +40 + +50
        assertEquals(20.0, loss, 0.1)
    }

    @Test
    fun aaNavHudStoreContextFallbackAdjustsForHeavyTrafficAndSportMode() {
        val normal = AaNavHudStore.estimateArrivalSocPctContext(70, 20_000, 1800L, "comfort", 100.0, 200, 350)
        val traffic = AaNavHudStore.estimateArrivalSocPctContext(70, 20_000, 5400L, "comfort", 100.0, 200, 350) // 13.3 km/h heavy traffic
        val sport = AaNavHudStore.estimateArrivalSocPctContext(70, 20_000, 1800L, "sport", 100.0, 200, 350)
        assertNotNull(normal)
        assertNotNull(traffic)
        assertNotNull(sport)
        assertTrue("Heavy traffic arrival SoC ($traffic) should be lower than normal ($normal)", traffic!! < normal!!)
        assertTrue("Sport mode arrival SoC ($sport) should be lower than comfort ($normal)", sport!! < normal)
    }

    @Test
    fun carLogsStoreParsesRichTripSyncPayload() {
        val payload = """
            {
              "latestTripId": 42,
              "latestChargeId": 5,
              "trips": [
                {
                  "id": 42, "startSec": 1000, "endSec": 2200, "distKm": 14.5,
                  "startSoc": 75, "endSoc": 71, "startSocF": 75.2, "endSocF": 71.1,
                  "startRangeKm": 370, "endRangeKm": 350, "avgSpeedKmh": 43.5, "maxSpeedKmh": 92,
                  "regenPct": 38, "avgOutC": 21.5, "startZone": "Casa Suiza",
                  "startLat": 19.4326, "startLon": -99.1332, "endLat": 19.3600, "endLon": -99.2600,
                  "elevGainM": 280, "elevLossM": 40, "sumDistV2": 42000, "idleSec": 110,
                  "driveMode": "sport", "sportPct": 75, "standardPct": 15, "hvacOnPct": 90, "avgHvacSetC": 21.0
                }
              ],
              "charges": []
            }
        """.trimIndent()
        val parsed = CarLogsStore.parseSyncPayloadJson(payload)
        assertNotNull(parsed)
        assertEquals(1, parsed!!.trips.size)
        val t = parsed.trips.first()
        assertEquals(75.2f, t.startSocF)
        assertEquals(280, t.elevGainM)
        assertEquals("sport", t.driveMode)
        assertEquals(75, t.sportPct)
        assertEquals(15, t.standardPct)
        assertEquals(90, t.hvacOnPct)
        assertEquals(4.1, t.socUsedPrecisePct, 0.05)
    }

    @Test
    fun phoneDriveSensorTrackerComputesBaroClimbAccelRmsAndFusesIntoTrip() {
        val acc = PhoneDriveSensorTracker.Accumulator()
        // Simulate climbing ~100 m (pressure drops from ~780 hPa to ~770.8 hPa at Mexico City alt)
        // plus tiny 0.05 hPa (~0.5 m) jitter ignored by 2 m deadband
        acc.onPressureHpa(780.0f)
        acc.onPressureHpa(779.95f)
        acc.onPressureHpa(777.0f)
        acc.onPressureHpa(774.0f)
        acc.onPressureHpa(770.8f)
        // Then descend ~40 m (pressure rises back toward 774.5 hPa)
        acc.onPressureHpa(774.5f)

        // Simulate 12 linear-accel samples including 2 hard-accel launches spaced 5s apart
        for (i in 0 until 10) {
            acc.onLinearAccel(0.6f, 0.2f, 0.1f, 1000L + i * 500L)
        }
        acc.onLinearAccel(3.0f, 0.2f, 0.1f, 10_000L)
        acc.onLinearAccel(2.8f, 0.3f, 0.1f, 15_000L)

        val win = acc.buildWindow(startSec = 1000L, endSec = 2200L)
        assertNotNull(win)
        assertTrue("Baro gain (${win!!.baroGainM}m) should be ~90..115m", (win.baroGainM ?: 0) in 80..120)
        assertTrue("Baro loss (${win.baroLossM}m) should be ~30..50m", (win.baroLossM ?: 0) in 25..55)
        assertTrue("Accel RMS (${win.accelRmsMs2}) should be > 0.8", (win.accelRmsMs2 ?: 0.0) > 0.8)
        assertEquals(2, win.hardAccelCount)

        val rawTrip = TripLogEntry(
            id = 99, startSec = 1010L, endSec = 2190L, distKm = 12.0,
            startSoc = 70, endSoc = 67, startRangeKm = 350, endRangeKm = 335,
            avgSpeedKmh = 36.0, maxSpeedKmh = 80, regenPct = 35,
        )
        val fused = PhoneDriveSensorTracker.fuseIntoTrips(listOf(rawTrip), listOf(win)).first()
        assertNotNull(fused.phoneBaroGainM)
        assertNotNull(fused.phoneBaroLossM)
        assertNotNull(fused.phoneAccelRms)
        assertEquals(win.accelRmsMs2, fused.phoneAccelRms)
    }
}
