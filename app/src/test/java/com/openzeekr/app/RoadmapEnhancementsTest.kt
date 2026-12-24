package com.openzeekr.app

import com.openzeekr.app.backup.BackupSerializer
import com.openzeekr.app.carlogs.CarLogsState
import com.openzeekr.app.carlogs.ChargeLogEntry
import com.openzeekr.app.carlogs.TariffConfig
import com.openzeekr.app.carlogs.TripLogEntry
import com.openzeekr.app.carlogs.YearMonthKey
import com.openzeekr.app.hud.WindshieldHudConfig
import com.openzeekr.app.sentryntfy.SentryGalleryExporter
import com.openzeekr.app.sentryntfy.SentryNtfyEvent
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.sentryntfy.stripLeadingEventTimestamp
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class RoadmapEnhancementsTest {

    // -------- Phase A: R8-safe Sentry event DOM JSON, card timestamp stripping & 30d prune --------

    @Test
    fun sentryEventsDomJsonRoundTripPreservesAllFields() {
        val events = listOf(
            SentryNtfyEvent(
                id = "ev_1",
                timeSec = 1_765_000_000L,
                title = "Live snapshot · ALL",
                message = "2026-12-08 14:20:00 · 142 KB [standard]",
                attachmentUrl = "https://ntfy.sh/file/abc.jpg",
                attachmentBytes = 145_408L,
                localFileName = "ev_1.jpg",
                isAlarm = false,
                isManualSnapshot = true,
                viewWire = "all",
                qualityWire = "standard",
            ),
            SentryNtfyEvent(
                id = "ev_2",
                timeSec = 1_765_000_120L,
                title = "Sentry Alarm",
                message = "Motion detected",
                isAlarm = true,
            ),
        )
        val encoded = SentryNtfyStore.encodeEventsDom(events)
        val decoded = SentryNtfyStore.decodeEventsDom(encoded)
        assertEquals(events, decoded)
        assertEquals(emptyList<SentryNtfyEvent>(), SentryNtfyStore.decodeEventsDom("not json"))
    }

    @Test
    fun stripLeadingEventTimestampCleansDuplicatePrefix() {
        assertEquals("142 KB [standard]", stripLeadingEventTimestamp("2026-12-08 14:20:00 · 142 KB [standard]"))
        assertEquals("Motion detected", stripLeadingEventTimestamp("Motion detected"))
        assertEquals("", stripLeadingEventTimestamp("2026-12-08 14:20:00"))
    }

    @Test
    fun galleryPruneCutoffComputesExact30DayWindow() {
        val nowMs = 1_765_000_000_000L
        val cutoff = SentryGalleryExporter.computePruneCutoffMs(nowMs, 30)
        assertEquals(30L * 24L * 3600L * 1000L, nowMs - cutoff)
    }

    // -------- Phase B: Month Switcher, Cost per km / 100 km, Home vs Public breakdown --------

    @Test
    fun monthlySummaryComputesHomePublicSplitAndCostPerKm() {
        val decStart = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 5, 10, 0, 0)
        }.timeInMillis / 1000L
        val novStart = Calendar.getInstance().apply {
            set(2026, Calendar.NOVEMBER, 20, 10, 0, 0)
        }.timeInMillis / 1000L

        val state = CarLogsState(
            tariffs = TariffConfig(
                currency = "MXN",
                batteryCapacityKwh = 100.0,
                homeRatePerKwh = 3.50,
                publicRatePerKwh = 8.50,
                homeZoneName = "Casa",
            ),
            charges = listOf(
                ChargeLogEntry(1, decStart, decStart + 3600, 40, 80, 200, 400, zoneName = "Casa"), // 40 kWh * 3.50 = 140
                ChargeLogEntry(2, decStart + 7200, decStart + 9000, 20, 40, 100, 200, zoneName = "Mall"), // 20 kWh * 8.50 = 170
                ChargeLogEntry(3, novStart, novStart + 3600, 30, 60, 150, 300, zoneName = "Casa"),
            ),
            trips = listOf(
                TripLogEntry(10, decStart, decStart + 1800, 100.0, 80, 60, 400, 300, 50.0, 90, 25),
                TripLogEntry(11, novStart, novStart + 1800, 50.0, 60, 50, 300, 250, 40.0, 80, 20),
            ),
        )

        val months = state.availableMonths(decStart * 1000L)
        assertEquals(2, months.size)
        assertEquals(YearMonthKey(2026, Calendar.DECEMBER), months[0])
        assertEquals(YearMonthKey(2026, Calendar.NOVEMBER), months[1])

        val dec = state.monthlySummary(YearMonthKey(2026, Calendar.DECEMBER))
        assertEquals(1, dec.homeSessions)
        assertEquals(1, dec.publicSessions)
        assertEquals(40.0, dec.homeKwh, 0.01)
        assertEquals(140.0, dec.homeCost, 0.01)
        assertEquals(20.0, dec.publicKwh, 0.01)
        assertEquals(170.0, dec.publicCost, 0.01)
        assertEquals(310.0, dec.totalChargeCost, 0.01)
        assertEquals(3.10, dec.costPerKm!!, 0.01)
        assertEquals(310.0, dec.costPer100Km!!, 0.01)
    }

    // -------- Phase C: Google Drive SAF Backup Serializer (allowlist & ntfy included) --------

    @Test
    fun backupSerializerRoundTripsTypedPrefsAndEnforcesAllowlist() {
        val raw = BackupSerializer.encodePayload(
            prefMaps = mapOf(
                "oz_car_logs" to mapOf(
                    "tariff_currency" to "MXN",
                    "last_trip_id" to 42L,
                    "tariff_home_rate" to 3.5f,
                    "enabled_flag" to true,
                    "count" to 7,
                    "tags" to setOf("a", "b"),
                ),
                // Must NEVER be exported or imported (secrets/unknown prefs rejected)
                "zeekr_secrets_enc" to mapOf("password" to "supersecret"),
            ),
            ntfySection = buildJsonObject {
                put("enabled", true)
                put("serverUrl", "https://ntfy.sh")
                put("topic", "my_safe_topic_123")
            },
            exportedAtMs = 1_765_000_000_000L,
        )
        assertFalse(raw.contains("zeekr_secrets_enc"))
        assertFalse(raw.contains("supersecret"))

        val decoded = BackupSerializer.decodePayload(raw)
        assertNotNull(decoded)
        assertEquals(1, decoded!!.formatVersion)
        assertEquals("MXN", decoded.prefs["oz_car_logs"]?.get("tariff_currency"))
        assertEquals(42L, decoded.prefs["oz_car_logs"]?.get("last_trip_id"))
        assertEquals(true, decoded.prefs["oz_car_logs"]?.get("enabled_flag"))
        assertEquals(7, decoded.prefs["oz_car_logs"]?.get("count"))
        assertEquals(setOf("a", "b"), decoded.prefs["oz_car_logs"]?.get("tags"))
        assertNotNull(decoded.sentryNtfy)
    }

    @Test
    fun cloudSentryOffClearsStaleDarkDashcamRecording() {
        val stuckDark = com.openzeekr.app.carbridge.CarLiveStatus(
            carTsSec = 1_765_000_000L,
            receivedAtMs = 1_765_000_000_000L,
            speedKmh = 0,
            sentry = 0,
            screenOn = false,
            recording = true,
        )
        val healed = com.openzeekr.app.carbridge.CarBridgeStore.applyCloudSentryToLiveStatus(stuckDark, armed = false)
        assertNotNull(healed)
        assertEquals(0, healed!!.sentry)
        assertEquals(false, healed.recording)

        // While driving with screen ON, Sentry OFF must NOT clear dashcam recording!
        val driving = stuckDark.copy(screenOn = true, speedKmh = 45, sentry = 0, recording = true)
        assertNull(com.openzeekr.app.carbridge.CarBridgeStore.applyCloudSentryToLiveStatus(driving, armed = false))
    }

    @Test
    fun offlineAutoSentryHintsAndManualOffOverrideWorkCorrectly() {
        val nowMs = 1_765_000_000_000L
        val recentSec = (nowMs - 30_000L) / 1000L
        val staleSec = (nowMs - 20L * 60_000L) / 1000L

        // 1. JSON parser reads autoSentryManualOff flag cleanly (defaults to false when absent)
        val parsedManualOff = com.openzeekr.app.carbridge.CarBridgeStore.parseLiveStatusJson(
            """{"ts":$recentSec,"gear":"P","sentry":0,"autoSentryManualOff":true}""",
            receivedAtMs = nowMs - 30_000L,
        )
        assertNotNull(parsedManualOff)
        assertTrue(parsedManualOff!!.autoSentryManualOff)
        assertEquals(0, parsedManualOff.sentry)

        val parsedStandby = com.openzeekr.app.carbridge.CarBridgeStore.parseLiveStatusJson(
            """{"ts":$recentSec,"gear":"P","sentry":1}""",
            receivedAtMs = nowMs - 30_000L,
        )
        assertNotNull(parsedStandby)
        assertFalse(parsedStandby!!.autoSentryManualOff)
        assertEquals(1, parsedStandby.sentry)

        // 2. Fresh HUD standby hint marks Sentry pre-armed offline even without liveStatus
        assertTrue(
            com.openzeekr.app.carbridge.CarBridgeStore.isOfflineSentryPreArmed(
                hint = com.openzeekr.app.carbridge.CarBridgeStore.HINT_SENTRY_STANDBY,
                hintAtMs = nowMs - 60_000L,
                liveStatus = null,
                nowMs = nowMs,
            ),
        )

        // 3. Fresh BT/live snapshot with sentry >= 1 also counts as pre-armed offline
        assertTrue(
            com.openzeekr.app.carbridge.CarBridgeStore.isOfflineSentryPreArmed(
                hint = null,
                hintAtMs = 0L,
                liveStatus = parsedStandby,
                nowMs = nowMs,
            ),
        )

        // 4. Trusted-zone skip hint suppresses pre-armed claim even if an older snapshot had sentry=1
        assertFalse(
            com.openzeekr.app.carbridge.CarBridgeStore.isOfflineSentryPreArmed(
                hint = com.openzeekr.app.carbridge.CarBridgeStore.HINT_SENTRY_TRUSTED_SKIP,
                hintAtMs = nowMs - 15_000L,
                liveStatus = parsedStandby,
                nowMs = nowMs,
            ),
        )

        // 5. Explicit manual OFF (via HUD hint or BT status flag) blocks both offline pre-arm and Cloud re-arm
        assertTrue(
            com.openzeekr.app.carbridge.CarBridgeStore.isManualSentryOffRecent(
                hint = com.openzeekr.app.carbridge.CarBridgeStore.HINT_SENTRY_MANUAL_OFF,
                hintAtMs = nowMs - 20_000L,
                liveStatus = parsedStandby,
                nowMs = nowMs,
            ),
        )
        assertFalse(
            com.openzeekr.app.carbridge.CarBridgeStore.isOfflineSentryPreArmed(
                hint = com.openzeekr.app.carbridge.CarBridgeStore.HINT_SENTRY_MANUAL_OFF,
                hintAtMs = nowMs - 20_000L,
                liveStatus = parsedStandby,
                nowMs = nowMs,
            ),
        )
        assertTrue(
            com.openzeekr.app.carbridge.CarBridgeStore.isManualSentryOffRecent(
                hint = com.openzeekr.app.carbridge.CarBridgeStore.HINT_SENTRY_STANDBY,
                hintAtMs = nowMs - 40_000L,
                liveStatus = parsedManualOff,
                nowMs = nowMs,
            ),
        )
        assertFalse(
            com.openzeekr.app.carbridge.CarBridgeStore.isOfflineSentryPreArmed(
                hint = com.openzeekr.app.carbridge.CarBridgeStore.HINT_SENTRY_STANDBY,
                hintAtMs = nowMs - 40_000L,
                liveStatus = parsedManualOff,
                nowMs = nowMs,
            ),
        )

        // 6. Stale hints/snapshots (> 15 min) expire cleanly so they never leak into later parks
        val staleSnap = parsedManualOff.copy(carTsSec = staleSec, receivedAtMs = staleSec * 1000L)
        assertFalse(
            com.openzeekr.app.carbridge.CarBridgeStore.isManualSentryOffRecent(
                hint = com.openzeekr.app.carbridge.CarBridgeStore.HINT_SENTRY_MANUAL_OFF,
                hintAtMs = nowMs - 20L * 60_000L,
                liveStatus = staleSnap,
                nowMs = nowMs,
            ),
        )
    }

    @Test
    fun hudConfigPreservesCarMirrorCanvasUnlessExplicitlyReset() {
        val baseHud = WindshieldHudConfig.buildConfigJson(
            profile = WindshieldHudConfig.PROFILE_MIRROR_HUD,
            values = WindshieldHudConfig.ProfileValues(
                posXPct = 50,
                posYPct = -20,
                widthPct = 100,
                heightPct = 80,
                mapZoomPct = 100,
                cropFocusYPct = 72,
                opacityPct = 85,
                nightBrightnessPct = 60,
                blackCrush = 55,
                brightnessBoostDayPct = 140,
                brightnessBoostNightPct = 110,
                edgeFadePct = 8,
            ),
        )
        // Regular slider sync must omit mirrorCanvas* so car's dragged box is untouched
        val regularCmd = com.openzeekr.app.carbridge.CarBtBridgeClient.buildHudConfigJson(
            hudConfigJson = baseHud,
            reqId = "hc_101",
            nowSec = 1_765_000_000L,
        )
        assertFalse(regularCmd.contains("mirrorCanvasWidthPct"))
        assertFalse(regularCmd.contains("mirrorCanvasHeightPct"))

        // Explicit full-screen reset injects 50/50/100/100 while preserving all visual sliders
        val resetHud = com.openzeekr.app.carbridge.CarBtBridgeClient.withFullScreenMirrorCanvas(baseHud)
        val resetCmd = com.openzeekr.app.carbridge.CarBtBridgeClient.buildHudConfigJson(
            hudConfigJson = resetHud,
            reqId = "hc_102",
            nowSec = 1_765_000_000L,
        )
        assertTrue(resetCmd.contains("\"cmd\":\"hud_cfg\""))
        assertTrue(resetCmd.contains("\"mirrorCanvasXPct\":50"))
        assertTrue(resetCmd.contains("\"mirrorCanvasYPct\":50"))
        assertTrue(resetCmd.contains("\"mirrorCanvasWidthPct\":100"))
        assertTrue(resetCmd.contains("\"mirrorCanvasHeightPct\":100"))
        assertTrue(resetCmd.contains("\"brightnessBoostDayPct\":140"))
        assertTrue(resetCmd.contains("\"brightnessBoostNightPct\":110"))

        // Explicit saved-crop restore injects useSavedMirrorCanvas=true without overwriting mirrorCanvas*
        val savedHud = com.openzeekr.app.carbridge.CarBtBridgeClient.withSavedMirrorCanvas(baseHud)
        val savedCmd = com.openzeekr.app.carbridge.CarBtBridgeClient.buildHudConfigJson(
            hudConfigJson = savedHud,
            reqId = "hc_103",
            nowSec = 1_765_000_000L,
        )
        assertTrue(savedCmd.contains("\"cmd\":\"hud_cfg\""))
        assertTrue(savedCmd.contains("\"useSavedMirrorCanvas\":true"))
        assertFalse(savedCmd.contains("mirrorCanvasWidthPct"))
        assertTrue(savedCmd.contains("\"brightnessBoostDayPct\":140"))
        assertTrue(savedCmd.contains("\"brightnessBoostNightPct\":110"))
    }

    @Test
    fun rapidClimateHandoffWireContractWorks() {
        val rapidCmd = com.openzeekr.app.carbridge.CarBtBridgeClient.buildClimateHandoffJson(
            tempC = 20.0,
            mode = "cool",
            validUntilSec = 1_765_003_600L,
            reqId = "ch_9",
            nowSec = 1_765_000_000L,
            rapid = true,
        )
        assertTrue(rapidCmd.contains("\"cmd\":\"climate_handoff\""))
        assertTrue(rapidCmd.contains("\"rapid\":true"))
    }
}




