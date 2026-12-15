package com.openzeekr.app

import com.openzeekr.app.aahacks.MarkedCameraEntry
import com.openzeekr.app.backup.BackupSerializer
import com.openzeekr.app.carlogs.CarLogsState
import com.openzeekr.app.carlogs.ChargeLogEntry
import com.openzeekr.app.carlogs.TariffConfig
import com.openzeekr.app.carlogs.TripLogEntry
import com.openzeekr.app.carlogs.YearMonthKey
import com.openzeekr.app.sentryntfy.SentryGalleryExporter
import com.openzeekr.app.sentryntfy.SentryNtfyEvent
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.sentryntfy.stripLeadingEventTimestamp
import io.aawireless.wirelessaamanipulator.hud.AaNavHudStore
import io.aawireless.wirelessaamanipulator.hud.CameraStore
import io.aawireless.wirelessaamanipulator.hud.GatsoUpdater
import io.aawireless.wirelessaamanipulator.hud.HudMarker
import io.aawireless.wirelessaamanipulator.hud.HudState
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

    // -------- Phase D: Waze Arrival SoC, Mexico Cameras, Smart Corridor & Overspeed Chime --------

    @Test
    fun wazeArrivalSocEstimatorCalculatesRemainingBatteryAccurately() {
        // 80% SoC, 100 km remaining, 100 kWh pack, 200 Wh/km => 20 kWh => 20% used => 60% arrival!
        assertEquals(60, AaNavHudStore.estimateArrivalSocPct(80, 100_000, 100.0, 200, 400))
        // Long trip exceeding range => negative projected arrival (charge needed!)
        assertEquals(-10, AaNavHudStore.estimateArrivalSocPct(10, 100_000, 100.0, 200, 50))
        // Missing SoC or 0 meters => null
        assertNull(AaNavHudStore.estimateArrivalSocPct(-1, 10_000, 100.0, 200, 400))
        assertNull(AaNavHudStore.estimateArrivalSocPct(80, 0, 100.0, 200, 400))
    }

    @Test
    fun mexicoCameraRepoInDefaultsAndCameraSubtypesClassified() {
        assertTrue(GatsoUpdater.DEFAULT_SOURCES.contains("danielnzlz01/mexico-open-streetcameras"))
        assertEquals(
            HudMarker.Kind.CAMERA_REDLIGHT,
            CameraStore.classifyCameraRow("\"stop @50\",\"MX Radar redlight\""),
        )
        assertEquals(
            HudMarker.Kind.CAMERA,
            CameraStore.classifyCameraRow("\"max @80\",\"MX Radar fixed_speed\""),
        )
        assertEquals(
            HudMarker.Kind.CAMERA_AVERAGE,
            CameraStore.classifyCameraRow("\"average @110\",\"UK Section\""),
        )
    }

    @Test
    fun smartCorridorAndOverspeedOnlyChimeEliminateCdmxSpam() {
        val speedCam80 = HudMarker("c1", HudMarker.Kind.CAMERA, 19.4, -99.1, -1, 0, 80)
        val redLight50 = HudMarker("c2", HudMarker.Kind.CAMERA_REDLIGHT, 19.4, -99.1, -1, 0, 50)
        val police = HudMarker("p1", HudMarker.Kind.POLICE, 19.4, -99.1, 3, 0, 0)

        // Far parallel street (1200 m or 60 deg off-axis) -> silent under smart corridor (500m / ±30°)
        assertFalse(HudState.shouldChimeForMarker(speedCam80, 1200.0, 5.0, 95.0, true, 500, true))
        assertFalse(HudState.shouldChimeForMarker(speedCam80, 300.0, 55.0, 95.0, true, 500, true))

        // Inside 500m / ±30°, cruising safely at 65 km/h in 80 zone -> silent!
        assertFalse(HudState.shouldChimeForMarker(speedCam80, 300.0, 10.0, 65.0, true, 500, true))

        // Inside 500m / ±30°, going 82 km/h in 80 zone -> CHIME!
        assertTrue(HudState.shouldChimeForMarker(speedCam80, 300.0, 10.0, 82.0, true, 500, true))

        // Red-light camera & Police -> ALWAYS chime inside corridor even at low speed!
        assertTrue(HudState.shouldChimeForMarker(redLight50, 250.0, 5.0, 30.0, true, 500, true))
        assertTrue(HudState.shouldChimeForMarker(police, 400.0, 15.0, 40.0, true, 500, true))
    }

    @Test
    fun markedCameraEntryFormatsValidManualMxCsvRow() {
        val row = MarkedCameraEntry(
            lat = 19.432608,
            lon = -99.133209,
            type = "redlight",
            maxspeed = 50,
            timestampSec = 1_765_000_000L,
            notes = "Reforma, test",
        ).toManualMxCsvRow()
        assertTrue(row.startsWith("19.432608,-99.133209,redlight,50,,1,openzeekr,Reforma  test"))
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
    fun aaVideoReassemblerReconstructsFragmentedAndSingleFrames() {
        val r = io.aawireless.wirelessaamanipulator.hud.AaVideoReassembler()
        val single = r.feed(
            io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_ALL,
            1,
            byteArrayOf(0, 0, 0, 1, 0x67),
        )
        assertNotNull(single)
        assertEquals(1, single!!.messageId)
        assertEquals(5, single.payload.size)

        // Multi-fragment FIRST -> MIDDLE -> LAST
        assertNull(
            r.feed(
                io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_FIRST,
                0,
                byteArrayOf(1, 2, 3),
            ),
        )
        assertNull(
            r.feed(
                io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_MIDDLE,
                0,
                byteArrayOf(4, 5),
            ),
        )
        val joined = r.feed(
            io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_LAST,
            0,
            byteArrayOf(6, 7, 8),
        )
        assertNotNull(joined)
        assertEquals(0, joined!!.messageId)
        assertEquals(listOf<Byte>(1, 2, 3, 4, 5, 6, 7, 8), joined.payload.toList())
    }

    @Test
    fun windshieldHudConfigAndForwardAlertTelemetryFormatCorrectly() {
        val cfgJson = io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.buildConfigJson(
            true,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.CROP_SPLIT_LEFT_RAIL,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.POS_CENTER,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.SIZE_MEDIUM,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.VERT_MIDDLE,
            85,
            60,
            55,
            14,
            false,
            false,
            true,
            true,
        )
        assertTrue(cfgJson.contains("\"cropPreset\":\"split_left_rail\""))
        assertTrue(cfgJson.contains("\"autoFadeOnBlindSpot\":false"))
        assertTrue(cfgJson.contains("\"blackCrush\":55"))

        // Car heading North (0 deg) at (19.4000, -99.1000)
        // Marker 1: 300 m due North (19.4027, -99.1000) speed cam 80
        // Marker 2: 200 m due East (behind/side 90 deg -> ignored)
        val markers = listOf(
            HudMarker("camN", HudMarker.Kind.CAMERA, 19.4027, -99.1000, -1, 0, 80),
            HudMarker("camE", HudMarker.Kind.CAMERA, 19.4000, -99.0980, -1, 0, 60),
        )
        val alert = io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer.findClosestForwardAlert(
            markers,
            19.4000,
            -99.1000,
            0.0,
            85.0,
            600,
        )
        assertNotNull(alert)
        assertEquals("CAMERA", alert!!.kind)
        assertEquals(80, alert.speed)
        assertTrue(alert.overspeed)

        val telJson = io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer.buildTelemetryJson(
            true, 44, false, "18:42", 12400, "Av. Reforma", 350, 85, alert, "main",
        )
        assertTrue(telJson.contains("\"arrSoc\":44"))
        assertTrue(telJson.contains("\"alertKind\":\"CAMERA\""))
        assertTrue(telJson.contains("\"overspeed\":true"))
        assertTrue(telJson.contains("\"src\":\"main\""))
    }

    @Test
    fun aaDiagLogRingBufferCapsLinesAndFormatsErrors() {
        io.aawireless.wirelessaamanipulator.status.AaDiagLog.clear()
        for (i in 1..260) {
            io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("BT", "event $i")
        }
        val snap = io.aawireless.wirelessaamanipulator.status.AaDiagLog.snapshot()
        assertEquals(io.aawireless.wirelessaamanipulator.status.AaDiagLog.MAX_LINES, snap.size)
        assertTrue(snap.first().contains("event 11"))
        assertTrue(snap.last().contains("event 260"))

        val errSummary = io.aawireless.wirelessaamanipulator.status.AaDiagLog.summarizeThrowable(
            java.io.IOException("handshake failed", java.net.SocketTimeoutException("read timed out")),
        )
        assertTrue(errSummary.contains("IOException: handshake failed"))
        assertTrue(errSummary.contains("SocketTimeoutException: read timed out"))
        io.aawireless.wirelessaamanipulator.status.AaDiagLog.clear()
    }

    @Test
    fun windshieldHudReadStatusPacketDecodesUtf8AndIgnoresUnknownTypes() {
        val baos = java.io.ByteArrayOutputStream()
        val dos = java.io.DataOutputStream(baos)
        val statusMsg = "first video frame decoded -> Display 3".toByteArray(Charsets.UTF_8)
        dos.writeByte(io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer.TYPE_STATUS.toInt())
        dos.writeInt(statusMsg.size)
        dos.write(statusMsg)
        // Unknown packet type (99) should be skipped cleanly (returns null)
        dos.writeByte(99)
        dos.writeInt(2)
        dos.write(byteArrayOf(1, 2))
        dos.flush()

        val dis = java.io.DataInputStream(java.io.ByteArrayInputStream(baos.toByteArray()))
        assertEquals(
            "first video frame decoded -> Display 3",
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer.readStatusPacket(dis),
        )
        assertEquals(
            null,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer.readStatusPacket(dis),
        )
    }

    @Test
    fun wazeDistanceFallbackParserAndGranularHudConfigJsonWork() {
        // Direct raw meters wins when > 0
        assertEquals(6500, io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.parseDistanceMeters(6500, "1.2", 2))
        // Display value fallback for Waze KILOMETERS_P1 (3) with decimal dot or comma
        assertEquals(6500, io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.parseDistanceMeters(0, "6.5", 3))
        assertEquals(6500, io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.parseDistanceMeters(-1, "6,5 km", 2))
        // Meters & Miles
        assertEquals(350, io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.parseDistanceMeters(0, "350", 1))
        assertEquals(1609, io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.parseDistanceMeters(0, "1.0", 4))
        // TTA to HH:mm ETA formatting
        val eta = io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.formatEtaFromTtaSeconds(1560L, 1_700_000_000_000L)
        assertTrue("Expected HH:mm format, got $eta", eta.matches(Regex("\\d{2}:\\d{2}")))
        assertEquals("", io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.formatEtaFromTtaSeconds(0L, 1_700_000_000_000L))

        // Granular slider JSON fields serialized cleanly (including uniform 1:1 mapZoomPct)
        val json = io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.buildConfigJson(
            true,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.CROP_SPLIT_LEFT_RAIL,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.POS_CENTER,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.SIZE_MEDIUM,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.VERT_MIDDLE,
            42, 35, 76, 88, 130, 72, 90, 55, 65, 18, true, false, false, false, false,
        )
        assertTrue(json.contains("\"posXPct\":42"))
        assertTrue(json.contains("\"posYPct\":35"))
        assertTrue(json.contains("\"widthPct\":76"))
        assertTrue(json.contains("\"heightPct\":88"))
        assertTrue(json.contains("\"mapZoomPct\":130"))
        assertTrue(json.contains("\"cropFocusYPct\":72"))
        assertFalse(io.aawireless.wirelessaamanipulator.hud.HudConfig.ownCluster)
    }

    @Test
    fun windshieldHudConfigClampsSignedYWidthHeightAndWidescreenDefaults() {
        assertEquals(50, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.DEFAULT_POS_X_PCT)
        assertEquals(-23, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.DEFAULT_POS_Y_PCT)
        assertEquals(100, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.DEFAULT_WIDTH_PCT)
        assertEquals(70, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.DEFAULT_HEIGHT_PCT)
        assertEquals(72, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.DEFAULT_CROP_FOCUS_Y_PCT)
        assertEquals(50, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.DEFAULT_MAIN_PAN_X_PCT)
        assertEquals(100, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.DEFAULT_OPACITY_PCT)
        assertEquals(100, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.DEFAULT_NIGHT_PCT)
        assertEquals(100, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.DEFAULT_BRIGHTNESS_BOOST_DAY_PCT)
        assertEquals(158, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.DEFAULT_BRIGHTNESS_BOOST_NIGHT_PCT)
        assertEquals(100, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.DEFAULT_BRIGHTNESS_BOOST_PCT)
        assertEquals(0, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.DEFAULT_EDGE_FADE_PCT)
        assertEquals(0, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.DEFAULT_CLUSTER_DPI)
        assertEquals(296, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.WIDESCREEN_HEIGHT_MARGIN)

        assertEquals(-100, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.clampPosYPct(-180))
        assertEquals(100, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.clampPosYPct(180))
        assertEquals(-35, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.clampPosYPct(-35))

        assertEquals(20, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.clampWidthPct(10))
        assertEquals(100, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.clampWidthPct(140))
        assertEquals(25, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.clampWidthPct(25))

        assertEquals(30, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.clampHeightPct(12))
        assertEquals(100, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.clampHeightPct(140))
        assertEquals(38, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.clampHeightPct(38))

        assertEquals(0, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.clampMainPanXPct(-10))
        assertEquals(100, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.clampMainPanXPct(150))
        assertEquals(75, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.clampMainPanXPct(75))

        assertEquals(100, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.clampBrightnessBoostPct(80))
        assertEquals(180, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.clampBrightnessBoostPct(220))
        assertEquals(145, io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.clampBrightnessBoostPct(145))

        val json = io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.buildConfigJson(
            true,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.CROP_SPLIT_LEFT_RAIL,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.POS_CENTER,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.SIZE_MEDIUM,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.VERT_MIDDLE,
            50, -20, 100, 80, 100, 72, 75, 85, 60, 55, 145, 8, false, false, false, false, false,
        )
        assertTrue(json.contains("\"posYPct\":-20"))
        assertTrue(json.contains("\"widthPct\":100"))
        assertTrue(json.contains("\"heightPct\":80"))
        assertTrue(json.contains("\"cropFocusYPct\":72"))
        assertTrue(json.contains("\"mainPanXPct\":75"))
        assertTrue(json.contains("\"brightnessBoostPct\":145"))
        assertTrue(json.contains("\"widescreenMarginH\":296"))
        assertTrue(json.contains("\"autoFadeOnBlindSpot\":false"))
    }

    @Test
    fun windshieldHudStreamerCoalescesConfigEmitsStopAndGatesTelemetry() {
        val streamer = io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer(null, null, null, null)
        for (i in 1..5) {
            assertTrue(streamer.enqueueVideoFrameForTest(byteArrayOf(i.toByte()), i == 1))
        }
        assertEquals(5, streamer.videoQueueSizeForTest())

        // 100 rapid slider TYPE_CONFIG updates coalesce to latest without dropping any video frames!
        for (i in 1..100) {
            streamer.enqueueConfigPayload("{\"posYPct\":$i}".toByteArray(Charsets.UTF_8))
        }
        assertEquals(5, streamer.videoQueueSizeForTest())
        val drained = streamer.drainPendingConfigPayload()
        assertNotNull(drained)
        assertEquals("{\"posYPct\":100}", String(drained!!, Charsets.UTF_8))
        assertNull(streamer.drainPendingConfigPayload())

        // Telemetry heartbeat: live session stays alive across VFR stillness; offline/stale check still bounded at 3s
        val now = 1_765_000_000_000L
        assertTrue(io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer.shouldSendTelemetryHeartbeat(true, 0L, now))
        assertTrue(io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer.shouldSendTelemetryHeartbeat(true, now - 30_000L, now))
        assertTrue(io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer.shouldSendTelemetryHeartbeat(now - 1_000L, now))
        assertTrue(io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer.shouldSendTelemetryHeartbeat(now - 3_000L, now))
        assertFalse(io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer.shouldSendTelemetryHeartbeat(now - 3_500L, now))
        assertFalse(io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer.shouldSendTelemetryHeartbeat(0L, now))

        // stop() writes TYPE_STOP = 7 with 0-byte payload
        val baos = java.io.ByteArrayOutputStream()
        streamer.attachOutputForTest(java.io.DataOutputStream(baos))
        streamer.stop()
        val raw = baos.toByteArray()
        assertEquals(5, raw.size)
        assertEquals(io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer.TYPE_STOP, raw[0])
        assertEquals(0, raw[1].toInt())
        assertEquals(0, raw[2].toInt())
        assertEquals(0, raw[3].toInt())
        assertEquals(0, raw[4].toInt())
    }

    @Test
    fun windshieldHudStreamerIgnoresClusterControlFramesAndCachesKeyframe() {
        io.aawireless.wirelessaamanipulator.hud.ClusterInfo.reset()
        io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.resetSession()
        io.aawireless.wirelessaamanipulator.hud.HudConfig.ownCluster = false
        io.aawireless.wirelessaamanipulator.hud.ClusterInfo.setVideoMain(1, 1920, 1080, arrayOf(intArrayOf(1920, 1080)))
        io.aawireless.wirelessaamanipulator.hud.ClusterInfo.setVideoCluster(21, 1280, 720)

        val streamer = io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer(null, null, null, null)
        // Control msg (CHANNEL_OPEN_REQUEST id=7) on cluster ch=21 must NOT mark clusterVideoActive
        val openMsg = io.aawireless.wirelessaamanipulator.helpers.AAMessage(
            21.toByte(),
            io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_ALL,
            7,
            byteArrayOf(0, 1, 2, 3),
        )
        streamer.feedFrameForTest(openMsg, true)
        assertFalse(streamer.isClusterVideoActiveForTest())

        // Main CODEC_CONFIG + IDR keyframe are cached while cluster is inactive
        val mainCfg = io.aawireless.wirelessaamanipulator.helpers.AAMessage(
            1.toByte(),
            io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_ALL,
            1, // MEDIA_MESSAGE_CODEC_CONFIG
            byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00),
        )
        streamer.feedFrameForTest(mainCfg, true)
        val idrPayload = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 1, 0x65, 0x11, 0x22)
        val mainKeyMsg = io.aawireless.wirelessaamanipulator.helpers.AAMessage(
            1.toByte(),
            io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_ALL,
            0, // MEDIA_MESSAGE_DATA
            idrPayload,
        )
        streamer.feedFrameForTest(mainKeyMsg, true)
        assertFalse(streamer.isClusterVideoActiveForTest())
        assertNotNull(streamer.cachedKeyframeForTest())

        // With NO active route, Waze's blank cluster CODEC_CONFIG + small 4171B black IDR must
        // keep HUD on live main display instead of switching to a transparent black frame!
        val clusterCfg = io.aawireless.wirelessaamanipulator.helpers.AAMessage(
            21.toByte(),
            io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_ALL,
            1, // MEDIA_MESSAGE_CODEC_CONFIG
            byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00),
        )
        streamer.feedFrameForTest(clusterCfg, true)
        assertFalse(streamer.isClusterVideoActiveForTest())
        val blankClusterIdr = ByteArray(8 + 4171).apply {
            this[8] = 0; this[9] = 0; this[10] = 0; this[11] = 1; this[12] = 0x65
        }
        streamer.feedFrameForTest(
            io.aawireless.wirelessaamanipulator.helpers.AAMessage(
                21.toByte(),
                io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_ALL,
                0,
                blankClusterIdr,
            ),
            true,
        )
        assertFalse(streamer.isClusterVideoActiveForTest())

        // Starting a route immediately promotes HUD to cluster (using cached cluster CSD + IDR)
        io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.setNavActive(true)
        streamer.onNavActiveChangedForTest(true, true)
        assertTrue(streamer.isClusterVideoActiveForTest())
        assertNotNull(streamer.cachedKeyframeForTest())

        // Cluster IDR keyframe updates while navigating
        val clusterKeyMsg = io.aawireless.wirelessaamanipulator.helpers.AAMessage(
            21.toByte(),
            io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_ALL,
            0, // MEDIA_MESSAGE_DATA
            idrPayload,
        )
        streamer.feedFrameForTest(clusterKeyMsg, true)
        assertEquals(idrPayload.size, streamer.cachedKeyframeForTest()!!.size)

        // Ending the route immediately reverts HUD back to live main-screen Waze
        io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.setNavActive(false)
        streamer.onNavActiveChangedForTest(false, true)
        assertFalse(streamer.isClusterVideoActiveForTest())
        assertNotNull(streamer.cachedKeyframeForTest())

        // A large (>=12 KB) free-drive cluster IDR (e.g. Google Maps with no route) promotes automatically
        val liveFreeDriveClusterIdr = ByteArray(8 + 16_000).apply {
            this[8] = 0; this[9] = 0; this[10] = 0; this[11] = 1; this[12] = 0x65
        }
        streamer.feedFrameForTest(
            io.aawireless.wirelessaamanipulator.helpers.AAMessage(
                21.toByte(),
                io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_ALL,
                0,
                liveFreeDriveClusterIdr,
            ),
            true,
        )
        assertTrue(streamer.isClusterVideoActiveForTest())

        // Cluster MEDIA_MESSAGE_STOP (32770) seamlessly falls back to main Waze map with cached keyframe!
        val clusterStop = io.aawireless.wirelessaamanipulator.helpers.AAMessage(
            21.toByte(),
            io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_ALL,
            32770, // MEDIA_MESSAGE_STOP
            byteArrayOf(),
        )
        streamer.feedFrameForTest(clusterStop, true)
        assertFalse(streamer.isClusterVideoActiveForTest())
        assertNotNull(streamer.cachedKeyframeForTest())
        io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.resetSession()
    }

    @Test
    fun energyModelTranslatorRewritesInactiveNavStatusForAlwaysClusterMap() {
        // Proto3/proto2 NavigationStatus { status = 2 (INACTIVE) } is bytes [0x08, 0x02]
        val inactiveBytes = byteArrayOf(0x08, 0x02)
        val activeBytes = byteArrayOf(0x08, 0x01)

        // Disabled -> no rewrite
        assertNull(
            io.aawireless.wirelessaamanipulator.helpers.messageprocessors.EnergyModelTranslator
                .rewriteInactiveNavStatusToActive(inactiveBytes, false),
        )
        // Enabled + INACTIVE -> rewritten to ACTIVE ([0x08, 0x01])
        val rewritten = io.aawireless.wirelessaamanipulator.helpers.messageprocessors.EnergyModelTranslator
            .rewriteInactiveNavStatusToActive(inactiveBytes, true)
        assertNotNull(rewritten)
        assertEquals(0x01, rewritten!![1].toInt())

        // Enabled + already ACTIVE -> untouched (returns null)
        assertNull(
            io.aawireless.wirelessaamanipulator.helpers.messageprocessors.EnergyModelTranslator
                .rewriteInactiveNavStatusToActive(activeBytes, true),
        )
    }

    @Test
    fun energyModelTranslatorPatchesCluster3x1PanoramicAndPreservesNativeDpi() {
        // Widescreen ON -> 1280x720 + height_margin=296 (1280x424 = 3.02:1), native DPI 154/193 untouched!
        val patchedVc = io.aawireless.wirelessaamanipulator.helpers.messageprocessors.EnergyModelTranslator
            .runClusterHudPatchForTest(154, 193, true, true)
        assertEquals("VIDEO_1280x720", patchedVc.codecResolution)
        assertEquals(0, patchedVc.widthMargin)
        assertEquals(296, patchedVc.heightMargin)
        assertEquals(154, patchedVc.density)
        assertEquals(193, patchedVc.realDensity)

        // Widescreen OFF -> preserves original 800x480 and 0x0 margin
        val unchangedVc = io.aawireless.wirelessaamanipulator.helpers.messageprocessors.EnergyModelTranslator
            .runClusterHudPatchForTest(154, 193, true, false)
        assertEquals("VIDEO_800x480", unchangedVc.codecResolution)
        assertEquals(0, unchangedVc.heightMargin)
        assertEquals(154, unchangedVc.density)
        assertEquals(193, unchangedVc.realDensity)
    }

    @Test
    fun gearheadVersionDecisionUsesLegacy6288For173And5277For183() {
        assertEquals(17003, io.aawireless.wirelessaamanipulator.helpers.GearheadSettings.parseMajorMinor("17.3.662874-release"))
        assertEquals(18003, io.aawireless.wirelessaamanipulator.helpers.GearheadSettings.parseMajorMinor("18.3.165004-release.daily"))
        assertFalse(io.aawireless.wirelessaamanipulator.helpers.GearheadSettings.needsHeadUnitServerForVersion("17.3.662874-release"))
        assertFalse(io.aawireless.wirelessaamanipulator.helpers.GearheadSettings.needsHeadUnitServerForVersion("17.2.138344.release"))
        assertTrue(io.aawireless.wirelessaamanipulator.helpers.GearheadSettings.needsHeadUnitServerForVersion("17.4.000001-release"))
        assertTrue(io.aawireless.wirelessaamanipulator.helpers.GearheadSettings.needsHeadUnitServerForVersion("18.3.165004-release.daily"))
        assertFalse(io.aawireless.wirelessaamanipulator.helpers.GearheadSettings.needsHeadUnitServerForVersion(null))
    }

    @Test
    fun aaStarterLegacyConstantsAndDualHudBoostWithBtHudCfgAreValid() {
        assertEquals(
            "com.google.android.projection.gearhead",
            io.aawireless.wirelessaamanipulator.helpers.AAStarter.GEARHEAD_PKG,
        )
        assertEquals(
            "com.google.android.apps.auto.wireless.setup.receiver.wirelessstartup.START",
            io.aawireless.wirelessaamanipulator.helpers.AAStarter.ACTION_LEGACY_START,
        )
        assertEquals(
            "com.google.android.apps.auto.wireless.setup.receiver.WirelessStartupReceiver",
            io.aawireless.wirelessaamanipulator.helpers.AAStarter.CLS_LEGACY_RECEIVER,
        )

        val hudJson = io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.buildConfigJson(
            true,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.CROP_SPLIT_LEFT_RAIL,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.POS_CENTER,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.SIZE_MEDIUM,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.VERT_MIDDLE,
            50, -20, 100, 80, 100, 72, 50,
            85, 60, 55, 160, 112, 8,
            false, false, false, false, false,
        )
        assertTrue(hudJson.contains("\"brightnessBoostPct\":160"))
        assertTrue(hudJson.contains("\"brightnessBoostDayPct\":160"))
        assertTrue(hudJson.contains("\"brightnessBoostNightPct\":112"))

        val btCmd = com.openzeekr.app.carbridge.CarBtBridgeClient.buildHudConfigJson(
            hudConfigJson = hudJson,
            reqId = "hc_42",
            nowSec = 1_765_000_000L,
        )
        assertTrue(btCmd.contains("\"cmd\":\"hud_cfg\""))
        assertTrue(btCmd.contains("\"reqId\":\"hc_42\""))
        assertTrue(btCmd.contains("\"brightnessBoostDayPct\":160"))
        assertTrue(btCmd.contains("\"brightnessBoostNightPct\":112"))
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
        val baseHud = io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.buildConfigJson(
            true,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.CROP_SPLIT_LEFT_RAIL,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.POS_CENTER,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.SIZE_MEDIUM,
            io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.VERT_MIDDLE,
            50, -20, 100, 80, 100, 72, 50,
            85, 60, 55, 140, 110, 8,
            false, false, false, false, false,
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
    fun rapidClimateHandoffAndHvacProbeWireContractsWork() {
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

        val probeCmd = com.openzeekr.app.carbridge.CarBtBridgeClient.buildHvacProbeJson(
            reqId = "hp_1",
            nowSec = 1_765_000_000L,
        )
        assertTrue(probeCmd.contains("\"cmd\":\"hvac_probe\""))
        assertTrue(probeCmd.contains("\"reqId\":\"hp_1\""))

        val probeMsg = com.openzeekr.app.sentryntfy.SentryNtfyClient.RawNtfyMessage(
            id = "m1",
            timeSec = 1_765_000_005L,
            title = "Car HVAC probe",
            message = "Live HVAC: auto=0 fan=lvl=9",
            tags = listOf("car", "hvac_probe", "ack", "req_hp_1", "ok"),
            attachmentUrl = null,
            attachmentBytes = null,
        )
        assertTrue(probeMsg.isHvacProbeReply)
        assertTrue(probeMsg.isSilentControlReply)
        assertTrue(probeMsg.isAckOk)
        assertEquals("hp_1", probeMsg.requestIdTag)
    }
}




