package com.openzeekr.app.energy

import com.openzeekr.app.carlogs.TripLogEntry
import com.openzeekr.app.config.GeoZone
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrequentPlacesAndRouteClientTest {

    private fun trip(
        id: Long,
        startSec: Long,
        distKm: Double,
        startLat: Double,
        startLon: Double,
        endLat: Double,
        endLon: Double,
        startSoc: Int = 80,
        endSoc: Int = 72,
        cloudWhPerKm: Int? = null,
    ) = TripLogEntry(
        id = id,
        startSec = startSec,
        endSec = startSec + 900L,
        distKm = distKm,
        startSoc = startSoc,
        endSoc = endSoc,
        startRangeKm = 400,
        endRangeKm = 360,
        avgSpeedKmh = 45.0,
        maxSpeedKmh = 90,
        regenPct = 20,
        startLat = startLat,
        startLon = startLon,
        endLat = endLat,
        endLon = endLon,
        cloudWhPerKm = cloudWhPerKm,
    )

    @Test
    fun customSpotRadiusMergesSpreadOutParkingAndPreservesWholeDrive() {
        val home = GeoZone(name = "Home", lat = 19.3600, lng = -99.1800, radiusMeters = 200.0)
        // Two visits to a big plaza ~450 m apart from each other
        val plazaCenterLat = 19.4300
        val plazaCenterLon = -99.2000
        val spot2MidwayLat = 19.3950
        val spot2MidwayLon = -99.1900

        val overrides = listOf(
            FrequentSpotOverride(
                id = "gps:19.430,-99.200",
                label = "Antara Mall",
                lat = plazaCenterLat,
                lon = plazaCenterLon,
                radiusMeters = 650.0,
            ),
            FrequentSpotOverride(
                id = "gps:19.395,-99.190",
                label = "Spot #2 Midway",
                lat = spot2MidwayLat,
                lon = spot2MidwayLon,
                radiusMeters = 500.0,
            ),
        )

        // Two drives from Home -> opposite ends of Antara Mall (~450 m from center), passing by Spot #2 midway
        val trips = listOf(
            trip(1L, 1_700_000_000L, 12.0, 19.3601, -99.1801, 19.4340, -99.2000),
            trip(2L, 1_700_010_000L, 12.5, 19.3599, -99.1799, 19.4260, -99.2000),
        )

        val (places, routes) = FrequentPlacesEngine.analyze(
            trips = trips,
            trustedZones = listOf(home),
            batteryCapacityKwh = 100.0,
            spotOverrides = overrides,
        )

        val mall = places.firstOrNull { it.label == "Antara Mall" }
        assertNotNull(mall)
        assertEquals(2, mall!!.visitCount)
        assertEquals(650.0, mall.radiusMeters, 0.1)
        assertTrue(mall.isCustomized)

        // Spot #2 was driven past (not parked at), so 0 visits and never splits Home -> Antara Mall
        val midway = places.firstOrNull { it.label == "Spot #2 Midway" }
        assertNotNull(midway)
        assertEquals(0, midway!!.visitCount)

        assertEquals(1, routes.size)
        assertEquals("Home", routes[0].originLabel)
        assertEquals("Antara Mall", routes[0].destLabel)
        assertEquals(2, routes[0].tripCount)

        // Serialization round-trip
        val json = FrequentPlacesEngine.serializeOverridesJson(overrides)
        val parsed = FrequentPlacesEngine.parseOverridesJson(json)
        assertEquals(2, parsed.size)
        assertEquals(650.0, parsed[0].radiusMeters, 0.1)
    }

    @Test
    fun overlappingRadiusesPickNearestSpotAndCloudTripsEstimateKwh() {
        val spotA = FrequentSpotOverride("spot_a", "Office", 19.4000, -99.1500, 1000.0)
        val spotB = FrequentSpotOverride("spot_b", "Gym", 19.4050, -99.1500, 1000.0)
        val home = GeoZone("Home", 19.3500, -99.1500, 250.0)

        // Cloud-backfilled trip (no SoC, has cloudWhPerKm = 180) ending closer to Gym (19.4045) than Office (19.4000)
        val t = trip(
            id = -99L,
            startSec = 1_700_020_000L,
            distKm = 10.0,
            startLat = 19.3501,
            startLon = -99.1500,
            endLat = 19.4045,
            endLon = -99.1500,
            startSoc = -1,
            endSoc = -1,
            cloudWhPerKm = 180,
        )

        val (_, routes) = FrequentPlacesEngine.analyze(
            trips = listOf(t),
            trustedZones = listOf(home),
            batteryCapacityKwh = 100.0,
            spotOverrides = listOf(spotA, spotB),
        )

        assertEquals(1, routes.size)
        assertEquals("Gym", routes[0].destLabel)
        assertNotNull(routes[0].avgKwh)
        assertEquals(1.8, routes[0].avgKwh!!, 0.05)
    }

    @Test
    fun routeEnergyClientParsesGoogleMapsLinksAndBlocksSsrfHosts() {
        val mapsPinUrl = "Plaza Carso\nhttps://www.google.com/maps/place/Plaza+Carso/@19.4408,-99.2044,17z/data=!3m1!4b1!4m6!3m5!1s0x0:0x0!8m2!3d19.441234!4d-99.204567"
        val coords = RouteEnergyClient.extractCoordinatesFromText(mapsPinUrl)
        assertNotNull(coords)
        assertEquals(19.441234, coords!!.first, 0.0001)
        assertEquals(-99.204567, coords.second, 0.0001)

        assertEquals("Plaza Carso", RouteEnergyClient.extractPlaceNameFromMapsUrl(mapsPinUrl))
        assertEquals(
            "https://maps.app.goo.gl/AbCdEf12345",
            RouteEnergyClient.extractGoogleMapsUrl("Circuito Dalias 5\nhttps://maps.app.goo.gl/AbCdEf12345"),
        )
        assertEquals(
            "Circuito Dalias 5",
            RouteEnergyClient.extractSearchQuery("Circuito Dalias 5\nhttps://maps.app.goo.gl/AbCdEf12345"),
        )

        assertFalse(RouteEnergyClient.isSafePublicHttpUrl("http://localhost:8080/maps"))
        assertFalse(RouteEnergyClient.isSafePublicHttpUrl("http://127.0.0.1/maps"))
        assertFalse(RouteEnergyClient.isSafePublicHttpUrl("http://169.254.169.254/latest/meta-data"))
        assertFalse(RouteEnergyClient.isSafePublicHttpUrl("http://192.168.1.1/"))
        assertFalse(RouteEnergyClient.isSafePublicHttpUrl("file:///etc/passwd"))
    }

    @Test
    fun usbMediaParsersHandleMountedFlagVideoMetadataAndChunkJson() {
        val photoRes = SentryNtfyClient.parseUsbPhotoListDetailed(
            """{"usbMounted":false,"files":[]}""",
        )
        assertFalse(photoRes.usbMounted)
        assertTrue(photoRes.files.isEmpty())

        val vidRes = SentryNtfyClient.parseUsbVideoListJson(
            """{"usbMounted":true,"files":[
                {"name":"20261216_100000_surround.mp4","tsSec":1797449600,"bytes":314572800,"durationSec":300,"locked":true},
                {"name":"../evil.mp4","tsSec":1,"bytes":10,"durationSec":1,"locked":false},
                {"name":"readme.txt","tsSec":1,"bytes":10,"durationSec":1,"locked":false}
            ]}""",
        )
        assertTrue(vidRes.usbMounted)
        assertEquals(1, vidRes.files.size)
        assertEquals("20261216_100000_surround.mp4", vidRes.files[0].name)
        assertEquals(300, vidRes.files[0].durationSec)
        assertTrue(vidRes.files[0].locked)

        val clipMeta = SentryNtfyClient.parseUsbVideoClipJson(
            """{"clipId":"clip_1234abcd","totalBytes":18500000,"chunkBytes":524288,"durationSec":30}""",
        )
        assertNotNull(clipMeta)
        assertEquals("clip_1234abcd", clipMeta!!.clipId)
        assertEquals(18500000L, clipMeta.totalBytes)

        val chunkMeta = SentryNtfyClient.parseUsbVideoChunkJson(
            """{"offset":524288,"totalBytes":1048576,"eof":false}""",
        )
        assertNotNull(chunkMeta)
        assertEquals(524288L, chunkMeta!!.offset)
        assertFalse(chunkMeta.eof)
        assertNull(SentryNtfyClient.parseUsbVideoChunkJson("not json"))
    }

    @Test
    fun hidingFrequentSpotSuppressesSpotAndRoutesWithoutTouchingTripData() {
        val home = GeoZone(name = "Home", lat = 19.3600, lng = -99.1800, radiusMeters = 200.0)
        val junkLat = 19.4500
        val junkLon = -99.1200
        val officeLat = 19.4100
        val officeLon = -99.1600

        val trips = listOf(
            trip(1L, 1_700_000_000L, 14.0, 19.3601, -99.1801, junkLat, junkLon, startSoc = 80, endSoc = 77),
            trip(2L, 1_700_010_000L, 14.2, 19.3600, -99.1800, junkLat + 0.0002, junkLon, startSoc = 80, endSoc = 77),
            trip(3L, 1_700_020_000L, 8.5, 19.3600, -99.1800, officeLat, officeLon, startSoc = 80, endSoc = 78),
            trip(4L, 1_700_030_000L, 8.7, 19.3601, -99.1799, officeLat + 0.0001, officeLon, startSoc = 80, endSoc = 78),
        )

        val (beforePlaces, beforeRoutes) = FrequentPlacesEngine.analyze(
            trips = trips,
            trustedZones = listOf(home),
            batteryCapacityKwh = 100.0,
        )
        val junkSpot = beforePlaces.firstOrNull { !it.isTrustedArea && kotlin.math.abs(it.lat - junkLat) < 0.005 }
        assertNotNull(junkSpot)
        assertEquals(2, beforeRoutes.size)

        val hidden = listOf(
            HiddenFrequentSpot(
                id = junkSpot!!.id,
                label = junkSpot.label,
                lat = junkSpot.lat,
                lon = junkSpot.lon,
                radiusMeters = junkSpot.radiusMeters,
            ),
        )
        val hiddenJson = FrequentPlacesEngine.serializeHiddenSpotsJson(hidden)
        val parsedHidden = FrequentPlacesEngine.parseHiddenSpotsJson(hiddenJson)
        assertEquals(1, parsedHidden.size)
        assertEquals(junkSpot.id, parsedHidden[0].id)

        // Add another future trip to the hidden junk spot; it must remain suppressed while trips stay intact
        val moreTrips = trips + trip(5L, 1_700_040_000L, 14.1, 19.3600, -99.1800, junkLat + 0.0003, junkLon, startSoc = 80, endSoc = 77)
        val (afterPlaces, afterRoutes) = FrequentPlacesEngine.analyze(
            trips = moreTrips,
            trustedZones = listOf(home),
            batteryCapacityKwh = 100.0,
            hiddenSpots = parsedHidden,
        )
        assertFalse(afterPlaces.any { kotlin.math.abs(it.lat - junkLat) < 0.005 })
        assertEquals(1, afterRoutes.size)
        assertEquals(5, moreTrips.size)

        // PersonalEnergyModel still trains on all 5 trips (no trip data deleted)
        val model = PersonalEnergyModel.fit(moreTrips, 100.0)
        assertEquals(5, model.trainedObservations)
    }

    @Test
    fun findPlaceContainingPicksNearestSpotAndRouteToCoordsValidatesInputs() {
        val places = listOf(
            DiscoveredPlace("p1", "Home", 19.3600, -99.1800, 10, true, radiusMeters = 300.0),
            DiscoveredPlace("p2", "Gym", 19.3615, -99.1800, 4, false, radiusMeters = 300.0),
        )
        // Closer to Gym than Home (both within 300m)
        val hit = FrequentPlacesEngine.findPlaceContaining(places, 19.3614, -99.1800)
        assertNotNull(hit)
        assertEquals("p2", hit!!.id)

        // Far away -> null
        assertNull(FrequentPlacesEngine.findPlaceContaining(places, 19.5000, -99.1800))

        // Invalid coords fail fast without network
        val badOrigin = RouteEnergyClient.fetchRouteToCoordinates(0.0, 0.0, 19.43, -99.20, "Mall")
        assertTrue(badOrigin is RouteLookupResult.Err)
        val badDest = RouteEnergyClient.fetchRouteToCoordinates(19.36, -99.18, 0.0, 0.0, "Nowhere")
        assertTrue(badDest is RouteLookupResult.Err)
    }

    @Test
    fun carMapStyleCyclesAndParkedDurationFormatsCleanly() {
        assertEquals(com.openzeekr.app.ui.CarMapStyle.BRIGHT, com.openzeekr.app.ui.CarMapStyle.LIBERTY.next())
        assertEquals(com.openzeekr.app.ui.CarMapStyle.POSITRON, com.openzeekr.app.ui.CarMapStyle.BRIGHT.next())
        assertEquals(com.openzeekr.app.ui.CarMapStyle.LIBERTY, com.openzeekr.app.ui.CarMapStyle.POSITRON.next())
        assertEquals(com.openzeekr.app.ui.CarMapStyle.LIBERTY, com.openzeekr.app.ui.CarMapStyle.fromKey("unknown"))

        assertNull(com.openzeekr.app.ui.formatCompactParkedDuration(25_000L))
        assertEquals("45m", com.openzeekr.app.ui.formatCompactParkedDuration(45L * 60_000L))
        assertEquals("2h 15m", com.openzeekr.app.ui.formatCompactParkedDuration((2L * 60 + 15L) * 60_000L))
        assertEquals("1d 4h", com.openzeekr.app.ui.formatCompactParkedDuration((28L * 60) * 60_000L))
    }

    @Test
    fun remoteParkSunshadeCatchupDispatchesDaytimeCloseEvenWhenPeriodHandled() {
        assertTrue(
            com.openzeekr.app.autosunshade.AutoSunshadeStore.shouldDispatch(
                trigger = com.openzeekr.app.autosunshade.TriggerSource.REMOTE_PARK_CATCHUP,
                desiredAction = com.openzeekr.app.autosunshade.SolarCalculator.SunshadeAction.CLOSE,
                currentPeriodKey = "2026-12-17:SUNRISE",
                lastCompletedPeriodKey = "2026-12-17:SUNRISE",
                isCarBtConnected = false,
            ),
        )
        assertFalse(
            com.openzeekr.app.autosunshade.AutoSunshadeStore.shouldDispatch(
                trigger = com.openzeekr.app.autosunshade.TriggerSource.REMOTE_PARK_CATCHUP,
                desiredAction = com.openzeekr.app.autosunshade.SolarCalculator.SunshadeAction.OPEN,
                currentPeriodKey = "2026-12-17:SUNSET",
                lastCompletedPeriodKey = "",
                isCarBtConnected = false,
            ),
        )
    }

    @Test
    fun parkingSpotMemoAutoClearWeatherBearingHeadingAndBtParkPhotoWork() {
        val t0 = 1_733_000_000_000L
        val memo = com.openzeekr.app.ui.ParkingSpotMemo(
            note = "B2 · Pillar C14",
            savedAtMs = t0,
            lat = 19.4326,
            lng = -99.1332,
        )
        // Zero-I/O hasPhoto + JPEG/PNG magic-byte validation
        assertFalse(memo.hasPhoto)
        assertTrue(memo.copy(photoPath = "/tmp/spot.jpg").hasPhoto)
        assertTrue(com.openzeekr.app.ui.ParkingSpotMemoStore.isValidImageMagic(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertTrue(com.openzeekr.app.ui.ParkingSpotMemoStore.isValidImageMagic(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D)))
        assertFalse(com.openzeekr.app.ui.ParkingSpotMemoStore.isValidImageMagic("<html>not an image</html>".toByteArray()))
        assertFalse(com.openzeekr.app.ui.ParkingSpotMemoStore.isValidImageMagic(byteArrayOf()))

        // Open-Meteo weather parsing
        val w = com.openzeekr.app.ui.CarWeatherClient.parseOpenMeteoCurrent(
            """{"current":{"temperature_2m":19.4,"weather_code":63,"precipitation":1.2}}""",
        )
        assertNotNull(w)
        assertEquals(19.4, w!!.tempC, 0.01)
        assertTrue(w.isRainy)

        // Bearing & compass octant (due East -> 90°, due North -> 0°)
        val eastBearing = com.openzeekr.app.ui.initialBearingDeg(19.43, -99.14, 19.43, -99.13)
        assertEquals("→ E", com.openzeekr.app.ui.formatCompassBearing(eastBearing))
        val northBearing = com.openzeekr.app.ui.initialBearingDeg(19.43, -99.13, 19.44, -99.13)
        assertEquals("↑ N", com.openzeekr.app.ui.formatCompassBearing(northBearing))

        // Hero3d heading mapper (CCW turntable: 90° East -> 0, 0° North -> 9, 270° West -> 18, 180° South -> 27)
        assertEquals(0, com.openzeekr.app.ui.headingToHero3dSpinIndex(90, 36))
        assertEquals(9, com.openzeekr.app.ui.headingToHero3dSpinIndex(0, 36))
        assertEquals(18, com.openzeekr.app.ui.headingToHero3dSpinIndex(270, 36))
        assertEquals(27, com.openzeekr.app.ui.headingToHero3dSpinIndex(180, 36))
        assertFalse(com.openzeekr.app.ui.shouldMirrorSideSpriteWest(90))
        assertTrue(com.openzeekr.app.ui.shouldMirrorSideSpriteWest(270))
        assertTrue(com.openzeekr.app.ui.shouldMirrorSideSpriteWest(315))

        // BT park_photo command & reply parser
        val cmd = com.openzeekr.app.carbridge.CarBtBridgeClient.buildParkPhotoCommand("pp_1", force = true, nowSec = 1733000100L)
        assertTrue(cmd.contains("\"cmd\":\"park_photo\""))
        assertTrue(cmd.contains("\"force\":true"))
        val parsed = com.openzeekr.app.carbridge.CarBtBridgeClient.parseParkPhotoReply(
            com.openzeekr.app.carbridge.CarBtBridgeClient.BtReply(
                ok = true,
                reqId = "pp_1",
                tags = "car,park_photo,ok,req_pp_1",
                title = "Park spot photo",
                message = """{"tsSec":1733000100,"lat":19.4326,"lon":-99.1332,"bytes":4,"cached":true}""",
                cfgVersion = 0L,
                binary = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()),
            ),
        )
        assertNotNull(parsed)
        assertEquals(1733000100L, parsed!!.capturedAtSec)
        assertEquals(19.4326, parsed.lat!!, 0.0001)
        assertTrue(parsed.cached)
    }

    @Test
    fun liveDriveTrailReducerPreservesBreadcrumbsOriginAndBearing() {
        val t0 = 1_733_100_000_000L
        // 1) Parked at Home -> stores lastParked anchor
        val parked = com.openzeekr.app.ui.LiveDriveTrailStore.reduceSnapshot(
            prev = com.openzeekr.app.ui.LiveDriveTrailState(),
            lat = 19.3853,
            lng = -99.1750,
            isDriving = false,
            locked = true,
            parkedSinceMs = t0 - 3_600_000L,
            nowMs = t0,
        )
        assertFalse(parked.active)
        assertEquals(19.3853, parked.lastParkedLat!!, 0.0001)
        assertEquals(-99.1750, parked.lastParkedLng!!, 0.0001)

        // 2) Starts driving West (~750 m west of Home) -> seeds origin = Home, trail has 2 points, bearing ~270°
        val driving1 = com.openzeekr.app.ui.LiveDriveTrailStore.reduceSnapshot(
            prev = parked,
            lat = 19.3853,
            lng = -99.1822,
            isDriving = true,
            locked = false,
            parkedSinceMs = null,
            nowMs = t0 + 60_000L,
        )
        assertTrue(driving1.active)
        assertEquals(t0 + 60_000L, driving1.driveStartedAtMs)
        assertEquals(19.3853, driving1.originPos!!.first, 0.0001)
        assertEquals(-99.1750, driving1.originPos!!.second, 0.0001)
        assertEquals(2, driving1.points.size)
        assertTrue(driving1.lastBearingDeg in 265..275)

        // 3) Brief red light stop (unlocked, 30s) -> keeps trail & origin intact!
        val redLight = com.openzeekr.app.ui.LiveDriveTrailStore.reduceSnapshot(
            prev = driving1,
            lat = 19.3853,
            lng = -99.1822,
            isDriving = false,
            locked = false,
            parkedSinceMs = null,
            nowMs = t0 + 90_000L,
        )
        assertTrue(redLight.active)
        assertEquals(2, redLight.points.size)

        // 4) Genuine locked park -> clears active trail, saves new parked spot, keeps last bearing
        val parkedNew = com.openzeekr.app.ui.LiveDriveTrailStore.reduceSnapshot(
            prev = redLight,
            lat = 19.3853,
            lng = -99.1850,
            isDriving = false,
            locked = true,
            parkedSinceMs = t0 + 300_000L,
            nowMs = t0 + 305_000L,
        )
        assertFalse(parkedNew.active)
        assertTrue(parkedNew.points.isEmpty())
        assertEquals(-99.1850, parkedNew.lastParkedLng!!, 0.0001)
        assertTrue(parkedNew.lastBearingDeg in 265..275)
    }
}

