package com.openzeekr.app.devbridge

import com.openzeekr.app.carbridge.CarBridgeConfig
import com.openzeekr.app.carbridge.CarBridgeStore
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.carlogs.CarLogsStore
import com.openzeekr.app.parkgate.CloudRemoteParkObserver
import com.openzeekr.app.hud.WindshieldHudConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Event Video matching parser, Default Drive Mode selector sync,
 * Guest Drive 50 m GPS guard + late-BT auto-revert, and Radxa HUD diagnostics.
 */
class NewFeaturesBatchTest {

    @Test
    fun parseUsbEventVideoJsonDecodesFactorySentryAndSiblings() {
        val raw = """
            {
              "usbMounted": true,
              "found": true,
              "source": "factory_sentry",
              "name": "usb:Sentry/20261221/20261221_143005_front.mp4",
              "displayName": "20261221_143005_front.mp4",
              "tsSec": 1766327405,
              "bytes": 12582912,
              "durationSec": 60,
              "locked": true,
              "suggestedPosMs": 15000,
              "siblings": [
                {"name": "usb:Sentry/20261221/20261221_143005_rear.mp4", "displayName": "20261221_143005_rear.mp4", "bytes": 11500000}
              ],
              "scan": {"usbMounted": true, "folders": [{"path": "Sentry", "videoCount": 2}]}
            }
        """.trimIndent()
        val parsed = CarBtBridgeClient.parseUsbEventVideoJson(raw)
        assertNotNull(parsed)
        assertTrue(parsed!!.found)
        assertEquals("factory_sentry", parsed.source)
        assertEquals("usb:Sentry/20261221/20261221_143005_front.mp4", parsed.name)
        assertEquals(15_000L, parsed.suggestedPosMs)
        assertEquals(1, parsed.siblings.size)
        assertTrue(parsed.scanSummaryJson.contains("Sentry"))
    }

    @Test
    fun guestDriveGpsGuardSuppressesWithin50mAndConfirmsBeyond50m() {
        // ~17 m separation -> owner driving with BT off
        assertEquals(
            CloudRemoteParkObserver.GuestGpsVerdict.OWNER_NEARBY,
            CloudRemoteParkObserver.evaluateGuestDriveGpsGuard(19.43260, -99.13320, 19.43275, -99.13320),
        )
        // ~111 m separation -> confirmed guest drive
        assertEquals(
            CloudRemoteParkObserver.GuestGpsVerdict.GUEST_CONFIRMED,
            CloudRemoteParkObserver.evaluateGuestDriveGpsGuard(19.43260, -99.13320, 19.43360, -99.13320),
        )
        // Missing coordinates -> UNKNOWN_GPS
        assertEquals(
            CloudRemoteParkObserver.GuestGpsVerdict.UNKNOWN_GPS,
            CloudRemoteParkObserver.evaluateGuestDriveGpsGuard(null, null, 19.43360, -99.13320),
        )
        // Late owner BT/GPS inside trip window -> revert match
        assertTrue(
            CloudRemoteParkObserver.matchesOwnerNearbyWindow(
                ownerNearbyStampsMs = listOf(1_760_000_250_000L),
                lastLocalBtMs = 0L,
                tripStartSec = 1_760_000_000L,
                tripEndSec = 1_760_000_500L,
            ),
        )
        assertFalse(
            CloudRemoteParkObserver.matchesOwnerNearbyWindow(
                ownerNearbyStampsMs = listOf(1_760_009_000_000L),
                lastLocalBtMs = 0L,
                tripStartSec = 1_760_000_000L,
                tripEndSec = 1_760_000_500L,
            ),
        )
    }

    @Test
    fun defaultDriveModeSyncsIntoCarCfgAndChangesFingerprint() {
        val comfortCfg = CarBridgeConfig(defaultDriveMode = "comfort", defaultComfortOnConnect = true)
        val sportCfg = CarBridgeConfig(defaultDriveMode = "sport", defaultComfortOnConnect = false)

        val fpComfort = CarBridgeStore.computeConfigFingerprint(sunshadeEnabled = false, bridge = comfortCfg)
        val fpSport = CarBridgeStore.computeConfigFingerprint(sunshadeEnabled = false, bridge = sportCfg)
        assertNotEquals(fpComfort.readyToDrive, fpSport.readyToDrive)

        val payload = CarBridgeStore.buildCarConfigPayloadJson(
            reqId = "r1",
            cfgVersion = 1L,
            nowSec = 1_760_000_000L,
            bridge = sportCfg,
            valetActive = false,
            valetExpiresAtSec = 0L,
            sunshadeEnabled = false,
        )
        assertTrue(payload.contains("\"defaultDriveMode\":\"sport\""))
        assertTrue(payload.contains("\"defaultComfortOnConnect\":false"))
    }

    @Test
    fun carLogsStoreParsesGuestFlagFromSyncPayload() {
        val raw = """
            {
              "latestTripId": 42,
              "latestChargeId": 0,
              "trips": [
                {"id": 42, "startSec": 1000, "endSec": 1600, "distKm": 5.2, "startSoc": 80, "endSoc": 78, "guest": true}
              ],
              "charges": []
            }
        """.trimIndent()
        val delta = CarLogsStore.parseSyncPayloadJson(raw)
        assertNotNull(delta)
        assertEquals(1, delta!!.trips.size)
        assertTrue(delta.trips.first().isGuestDrive)
    }

    @Test
    fun radxaHudConfigSerializesCodecBitrateAndIndependentProfiles() {
        assertEquals("jpeg", WindshieldHudConfig.sanitizeRadxaCodec("JPEG"))
        assertEquals("h264", WindshieldHudConfig.sanitizeRadxaCodec("unknown"))
        assertEquals(150, WindshieldHudConfig.snapRadxaBitrateKbps(80))
        assertEquals(350, WindshieldHudConfig.snapRadxaBitrateKbps(360))
        assertEquals(750, WindshieldHudConfig.snapRadxaBitrateKbps(999))

        val btJson = WindshieldHudConfig.buildConfigJson(
            profile = WindshieldHudConfig.PROFILE_BT_HUD,
            values = WindshieldHudConfig.defaultsForProfile(WindshieldHudConfig.PROFILE_BT_HUD),
            radxaCodec = WindshieldHudConfig.RADXA_CODEC_H264,
            radxaBitrateKbps = 450,
        )
        assertTrue(btJson.contains("\"profile\":\"bt_hud\""))
        assertTrue(btJson.contains("\"radxaCodec\":\"h264\""))
        assertTrue(btJson.contains("\"radxaBitrateKbps\":450"))

        val mirrorJson = WindshieldHudConfig.buildConfigJson(
            profile = WindshieldHudConfig.PROFILE_MIRROR_HUD,
            values = WindshieldHudConfig.defaultsForProfile(WindshieldHudConfig.PROFILE_MIRROR_HUD),
        )
        assertTrue(mirrorJson.contains("\"profile\":\"mirror_hud\""))
        assertFalse(mirrorJson.contains("radxaCodec"))
        assertFalse(mirrorJson.contains("radxaBitrateKbps"))
    }
}
