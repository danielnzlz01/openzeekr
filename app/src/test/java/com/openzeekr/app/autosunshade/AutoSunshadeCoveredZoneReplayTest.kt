package com.openzeekr.app.autosunshade

import com.openzeekr.app.btautosentry.BtAutoSentryLocation
import com.openzeekr.app.config.GeoZone
import com.openzeekr.app.net.model.PositionVo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real-world replay tests for covered Trusted Area sunshade guards (e.g., parked overnight inside
 * a covered home garage where indoor GPS sets `posCanBeTrusted = false`).
 */
class AutoSunshadeCoveredZoneReplayTest {

    private val casaSuiza = GeoZone(
        name = "Casa Suiza",
        lat = 20.6736,
        lng = -103.3440,
        radiusMeters = 120.0,
    )

    @Test
    fun sunriseInsideCoveredHomeGarageWithUntrustedCloudGpsSkipsClose() {
        val indoorPos = PositionVo(
            latitude = 20.67362,
            longitude = -103.34401,
            posCanBeTrusted = false,
        )
        val verdict = BtAutoSentryLocation.evaluateCoveredCloseZonePure(
            position = indoorPos,
            zones = listOf(casaSuiza),
            phoneCoords = null,
            allowUntrustedParkedCarCoords = true,
        )
        assertTrue("expected InsideZone, got $verdict", verdict is BtAutoSentryLocation.ZoneVerdict.InsideZone)
        val inside = verdict as BtAutoSentryLocation.ZoneVerdict.InsideZone
        assertEquals("Casa Suiza", inside.zoneName)
        assertEquals("vehicle-cloud-last-known", inside.source)
    }

    @Test
    fun sunriseInsideCoveredHomeGarageWithMissingCloudGpsFallsBackToPhoneWhenOwnerParked() {
        val verdict = BtAutoSentryLocation.evaluateCoveredCloseZonePure(
            position = null,
            zones = listOf(casaSuiza),
            phoneCoords = 20.67361 to -103.34402,
            allowUntrustedParkedCarCoords = true,
        )
        assertTrue(verdict is BtAutoSentryLocation.ZoneVerdict.InsideZone)
        val inside = verdict as BtAutoSentryLocation.ZoneVerdict.InsideZone
        assertEquals("Casa Suiza", inside.zoneName)
        assertEquals("phone-location-manager", inside.source)
    }

    @Test
    fun sunriseInsideCoveredHomeGarageFallsBackToOvernightBridgeGps() {
        val verdict = BtAutoSentryLocation.evaluateCoveredCloseZonePure(
            position = null,
            zones = listOf(casaSuiza),
            phoneCoords = null,
            overnightBridgeCoords = 20.6736 to -103.3440,
            allowUntrustedParkedCarCoords = true,
        )
        assertTrue(verdict is BtAutoSentryLocation.ZoneVerdict.InsideZone)
        val inside = verdict as BtAutoSentryLocation.ZoneVerdict.InsideZone
        assertEquals("Casa Suiza", inside.zoneName)
        assertEquals("vehicle-local-overnight", inside.source)
    }

    @Test
    fun remoteDriverParkedOutsideHomeDoesNotUsePhoneFallbackAndProceedsToClose() {
        // Car is parked 3 km away from Home; phoneCoords is NOT passed (allowPhoneFallback=false).
        val remotePos = PositionVo(
            latitude = 20.7000,
            longitude = -103.3700,
            posCanBeTrusted = true,
        )
        val verdict = BtAutoSentryLocation.evaluateCoveredCloseZonePure(
            position = remotePos,
            zones = listOf(casaSuiza),
            phoneCoords = null,
            allowUntrustedParkedCarCoords = true,
        )
        assertTrue(verdict is BtAutoSentryLocation.ZoneVerdict.OutsideZones)
        assertEquals("vehicle-cloud-gps", (verdict as BtAutoSentryLocation.ZoneVerdict.OutsideZones).source)
    }

    @Test
    fun trustedCarGpsAlwaysTakesPriorityOverPhoneLocation() {
        // Car is outside Home while owner's phone is inside Home.
        val awayCarPos = PositionVo(
            latitude = 20.7100,
            longitude = -103.3800,
            posCanBeTrusted = true,
        )
        val verdict = BtAutoSentryLocation.evaluateCoveredCloseZonePure(
            position = awayCarPos,
            zones = listOf(casaSuiza),
            phoneCoords = 20.6736 to -103.3440,
            allowUntrustedParkedCarCoords = true,
        )
        assertTrue(verdict is BtAutoSentryLocation.ZoneVerdict.OutsideZones)
    }
}
