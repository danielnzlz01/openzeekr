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
}
