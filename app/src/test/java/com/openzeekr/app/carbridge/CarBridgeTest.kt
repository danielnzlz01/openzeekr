package com.openzeekr.app.carbridge

import com.openzeekr.app.sentryntfy.SentryNtfyClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarBridgeTest {

    @Test
    fun buildCarConfigPayloadJson_serializesAndClampsAllSections() {
        val bridge = CarBridgeConfig(
            localCfgVersion = 42L,
            defaultComfortOnConnect = true,
            preserveSmartClimateHandoff = true,
            autoDeterOnAlarm = true,
            autoDeterOnAlert = false,
            deterVoiceEnabled = true,
            deterChimeEnabled = true,
            deterLightsEnabled = false,
            tier4Deter = DeterTierProfile.DEFAULT_TIER4.copy(
                enabled = true,
                positionLights = false,
                hazard = false,
                rearFog = false,
                highBeam = false,
                cloudLights = "none",
            ),
            voiceLang = "es",
            valetMaxSpeedKmh = 30,
            valetAutoLockIdleMin = 5,
            valetEnforceComfort = true,
            valetCabinWarnings = true,
        )
        val raw = CarBridgeStore.buildCarConfigPayloadJson(
            reqId = "r_100_abc",
            cfgVersion = 42L,
            nowSec = 1_700_000_000L,
            sunriseOffsetMin = -90,
            sunsetOffsetMin = 200, // clamped to 120
            bridge = bridge,
            valetActive = true,
            valetExpiresAtSec = 1_700_043_200L,
            amCloseElevDeg = 14,
            pmOpenElevDeg = 50, // clamped to 35
        )
        val root = Json.parseToJsonElement(raw).jsonObject
        assertEquals("car_cfg", root["cmd"]!!.jsonPrimitive.content)
        assertEquals("r_100_abc", root["reqId"]!!.jsonPrimitive.content)
        assertEquals(42L, root["cfgVersion"]!!.jsonPrimitive.long)

        val sun = root["sunshade"]!!.jsonObject
        assertEquals(-90, sun["riseOffsetMin"]!!.jsonPrimitive.int)
        assertEquals(120, sun["setOffsetMin"]!!.jsonPrimitive.int)
        assertEquals(14, sun["amCloseElevDeg"]!!.jsonPrimitive.int)
        assertEquals(35, sun["pmOpenElevDeg"]!!.jsonPrimitive.int)

        val rtd = root["readyToDrive"]!!.jsonObject
        assertTrue(rtd["defaultComfortOnConnect"]!!.jsonPrimitive.boolean)
        assertTrue(rtd["preserveSmartClimateHandoff"]!!.jsonPrimitive.boolean)

        val det = root["deterrence"]!!.jsonObject
        assertTrue(det["autoDeterOnAlarm"]!!.jsonPrimitive.boolean)
        assertFalse(det["autoDeterOnAlert"]!!.jsonPrimitive.boolean)
        assertFalse(det["lightsEnabled"]!!.jsonPrimitive.boolean)
        assertEquals("es", det["lang"]!!.jsonPrimitive.content)

        val valet = root["valet"]!!.jsonObject
        assertTrue(valet["active"]!!.jsonPrimitive.boolean)
        assertEquals(30, valet["maxSpeedKmh"]!!.jsonPrimitive.int)
        assertEquals(5, valet["autoLockIdleMin"]!!.jsonPrimitive.int)
    }

    @Test
    fun parseLiveStatusJson_parsesTelemetryAndDoorsMask() {
        val raw = """
            {"ts":1700000000,"cfgVersion":9,"valet":true,"cabinC":24.5,"outC":18.0,"soc":81,"rangeKm":412,
             "battC":22.5,"odoKm":12345,"speedKmh":0,"gear":"P","sentry":2,"driveMode":570491137,
             "doorsMask":37,"chargePortOpen":false,"shadeStep":26,"shadePct":100,"locked":false}
        """.trimIndent()
        val parsed = CarBridgeStore.parseLiveStatusJson(raw, receivedAtMs = 50_000L)
        assertNotNull(parsed)
        assertEquals(9L, parsed!!.cfgVersion)
        assertTrue(parsed.valetActive)
        assertEquals(24.5, parsed.cabinC!!, 0.01)
        assertEquals(18.0, parsed.outC!!, 0.01)
        assertEquals(81, parsed.soc)
        assertEquals(412, parsed.rangeKm)
        assertEquals(100, parsed.shadePct)
        assertEquals(false, parsed.locked)
        // doorsMask 37 = 1 (driver) + 4 (rear-left) + 32 (trunk)
        assertTrue(parsed.doorDriverOpen)
        assertFalse(parsed.doorPassengerOpen)
        assertTrue(parsed.doorRearLeftOpen)
        assertFalse(parsed.doorRearRightOpen)
        assertFalse(parsed.frunkOpen)
        assertTrue(parsed.trunkOpen)
        assertTrue(parsed.isFresh(nowMs = 100_000L))
        assertFalse(parsed.isFresh(nowMs = 200_000L))
    }

    @Test
    fun parseLiveStatusJson_rejectsMalformedText() {
        assertNull(CarBridgeStore.parseLiveStatusJson("not json"))
        assertNull(CarBridgeStore.parseLiveStatusJson(""))
    }

    @Test
    fun ntfyClient_recognizesCfgAckAndStatusRepliesAsSilentControlReplies() {
        val ndjson = listOf(
            """{"id":"m1","time":1700000001,"event":"message","title":"Config synced","message":"v42","tags":["car","cfg","ack","req_r1","v_42","ok"]}""",
            """{"id":"m2","time":1700000002,"event":"message","title":"Live status","message":"{\"ts\":1700000002,\"cabinC\":23.0}","tags":["car","status","req_r2"]}""",
            """{"id":"m3","time":1700000003,"event":"message","title":"Sentry alarm","message":"Alarm","tags":["sentry","alarm"]}""",
        ).joinToString("\n")
        val msgs = SentryNtfyClient.parseNdjson(ndjson)
        assertEquals(3, msgs.size)

        val ack = msgs[0]
        assertTrue(ack.isCfgAck)
        assertTrue(ack.isAckOk)
        assertTrue(ack.isSilentControlReply)
        assertEquals("r1", ack.requestIdTag)
        assertEquals(42L, ack.cfgVersionTag)

        val status = msgs[1]
        assertTrue(status.isStatusReply)
        assertTrue(status.isSilentControlReply)
        assertEquals("r2", status.requestIdTag)

        val alarm = msgs[2]
        assertFalse(alarm.isSilentControlReply)
        assertTrue(alarm.isAlarm)
    }

    @Test
    fun carBridgeConfig_tracksPendingSyncCleanly() {
        val fresh = CarBridgeConfig(localCfgVersion = 0L, syncedCfgVersion = 0L)
        assertFalse(fresh.pendingSync)
        assertFalse(fresh.isSynced)

        val dirty = CarBridgeConfig(localCfgVersion = 10L, syncedCfgVersion = 9L)
        assertTrue(dirty.pendingSync)
        assertFalse(dirty.isSynced)

        val synced = CarBridgeConfig(localCfgVersion = 10L, syncedCfgVersion = 10L)
        assertFalse(synced.pendingSync)
        assertTrue(synced.isSynced)
    }

    @Test
    fun phoneTtsWavSynthesizer_normalizes48kStereoTo16kMonoWav() {
        val sr = 48_000
        val frames = 480 // 10 ms -> should become 160 frames at 16 kHz
        val dataBytes = frames * 4 // stereo 16-bit
        val buf = java.nio.ByteBuffer.allocate(44 + dataBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataBytes)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(2) // stereo
        buf.putInt(sr)
        buf.putInt(sr * 4)
        buf.putShort(4)
        buf.putShort(16)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataBytes)
        for (i in 0 until frames) {
            val s = (kotlin.math.sin(2.0 * Math.PI * 500.0 * i / sr) * 12000).toInt().toShort()
            buf.putShort(s)
            buf.putShort(s)
        }
        val out = PhoneTtsWavSynthesizer.normalizeTo16kMonoWav(buf.array())
        assertEquals(44 + 160 * 2, out.size)
        val outBuf = java.nio.ByteBuffer.wrap(out).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(1.toShort(), outBuf.getShort(22)) // mono
        assertEquals(16_000, outBuf.getInt(24)) // 16 kHz
    }

    @Test
    fun ntfyClient_recognizesWarnAckAndCarValetAlerts() {
        val ndjson = listOf(
            """{"id":"w1","time":1700000010,"event":"message","title":"Exterior warning played","message":"ok","tags":["car","warn","ack","req_w1","ok"]}""",
            """{"id":"v1","time":1700000011,"event":"message","title":"Valet speed alert","message":"42 km/h","tags":["car","valet","warning"]}""",
        ).joinToString("\n")
        val msgs = SentryNtfyClient.parseNdjson(ndjson)
        assertEquals(2, msgs.size)
        assertTrue(msgs[0].isWarnAck)
        assertTrue(msgs[0].isSilentControlReply)
        assertTrue(msgs[1].isValetAlert)
        assertFalse(msgs[1].isSilentControlReply)
    }

    @Test
    fun configFingerprint_revertsToInSyncWhenSliderMovedBack() {
        val baseBridge = CarBridgeConfig(
            localCfgVersion = 10L,
            syncedCfgVersion = 10L,
            lastSyncedAtMs = 1_000L,
            defaultComfortOnConnect = true,
            valetMaxSpeedKmh = 30,
        )
        val syncedFp = CarBridgeStore.computeConfigFingerprint(
            sunshadeEnabled = true,
            sunriseOffsetMin = -30,
            sunsetOffsetMin = 15,
            bridge = baseBridge,
        )
        val confirmed = baseBridge.copy(
            syncedOverallHash = syncedFp.overall,
            syncedSunshadeHash = syncedFp.sunshade,
            syncedRtdHash = syncedFp.readyToDrive,
            syncedDeterHash = syncedFp.deterrence,
            syncedValetHash = syncedFp.valet,
            currentOverallHash = syncedFp.overall,
            outdatedSinceMs = 0L,
        )
        assertFalse(confirmed.isOutdated)
        assertTrue(confirmed.isSynced)

        // Move sunrise offset slider from -30 to -60 -> becomes Outdated at t=5000
        val movedFp = CarBridgeStore.computeConfigFingerprint(
            sunshadeEnabled = true,
            sunriseOffsetMin = -60,
            sunsetOffsetMin = 15,
            bridge = confirmed,
        )
        val outdated = CarBridgeStore.applyFingerprintDiff(confirmed, movedFp, nowMs = 5_000L)
        assertTrue(outdated.isOutdated)
        assertEquals(5_000L, outdated.outdatedSinceMs)

        // Move another slider later at t=9000 -> stays Outdated and preserves original outdatedSinceMs (5000)
        val movedAgainFp = CarBridgeStore.computeConfigFingerprint(
            sunshadeEnabled = true,
            sunriseOffsetMin = -90,
            sunsetOffsetMin = 15,
            bridge = outdated,
        )
        val stillOutdated = CarBridgeStore.applyFingerprintDiff(outdated, movedAgainFp, nowMs = 9_000L)
        assertTrue(stillOutdated.isOutdated)
        assertEquals(5_000L, stillOutdated.outdatedSinceMs)

        // Move slider RIGHT BACK to -30 -> automatically reverts to In Sync (green), zero ntfy calls needed!
        val revertedFp = CarBridgeStore.computeConfigFingerprint(
            sunshadeEnabled = true,
            sunriseOffsetMin = -30,
            sunsetOffsetMin = 15,
            bridge = stillOutdated,
        )
        val backInSync = CarBridgeStore.applyFingerprintDiff(stillOutdated, revertedFp, nowMs = 12_000L)
        assertFalse(backInSync.isOutdated)
        assertTrue(backInSync.isSynced)
        assertEquals(0L, backInSync.outdatedSinceMs)
    }

    @Test
    fun parseLiveStatusJson_parsesExpandedTelemetryFields() {
        val raw = """
            {"ts":1700000100,"cfgVersion":12,"valet":false,"cabinC":22.4,"outC":17.5,"battC":28.1,
             "soc":79,"rangeKm":390,"odoKm":14000,"speedKmh":0,"gear":"P","ign":"ON","pwrFlow":0,
             "doorsMask":0,"seatsMask":5,"drvBelt":true,"lightsMask":13,"winFL":0,"winFR":20,
             "winRL":0,"winRR":100,"hvacOn":true,"hvacDrvC":21.5,"hvacPasC":22.0,"screenOn":true,
             "recording":true,"usbFreeGb":42.3,"usbTotalGb":119.8,"lat":19.4326,"lon":-99.1332,
             "appVer":"4.25.5.3-alpha"}
        """.trimIndent()
        val parsed = CarBridgeStore.parseLiveStatusJson(raw, receivedAtMs = 90_000L)
        assertNotNull(parsed)
        assertEquals("ON", parsed!!.ign)
        assertTrue(parsed.seatDriverOccupied)
        assertFalse(parsed.seatPassengerOccupied)
        assertTrue(parsed.seatRearLeftOccupied)
        assertEquals(true, parsed.drvBelt)
        assertTrue(parsed.lowBeamOn)
        assertFalse(parsed.highBeamOn)
        assertTrue(parsed.drlOn)
        assertTrue(parsed.rearFogOn)
        assertEquals(20, parsed.winFR)
        assertEquals(100, parsed.winRR)
        assertEquals(true, parsed.hvacOn)
        assertEquals(21.5, parsed.hvacDrvC!!, 0.01)
        assertEquals(true, parsed.recording)
        assertEquals(42.3, parsed.usbFreeGb!!, 0.01)
        assertEquals("4.25.5.3-alpha", parsed.appVer)
    }

    @Test
    fun upgradeBaselineSeeding_allowsImmediateRevertToInSyncWithoutDummySync() {
        // Simulates user upgrading from v0.3.1.4 -> v0.3.1.6 where car was synced (v10 == v10)
        // but syncedOverallHash did not exist yet ("").
        val upgraded = CarBridgeConfig(
            localCfgVersion = 10L,
            syncedCfgVersion = 10L,
            lastSyncedAtMs = 50_000L,
            syncedOverallHash = "",
            valetGeofenceRadiusM = 300,
        )
        val baseFp = CarBridgeStore.computeConfigFingerprint(true, -30, 15, upgraded)
        val seeded = CarBridgeStore.applyFingerprintDiff(upgraded, baseFp, nowMs = 60_000L)
        assertEquals(baseFp.overall, seeded.syncedOverallHash)
        assertFalse(seeded.isOutdated)

        // Change geofence 300 -> 500 -> becomes Outdated
        val changed = seeded.copy(valetGeofenceRadiusM = 500)
        val changedFp = CarBridgeStore.computeConfigFingerprint(true, -30, 15, changed)
        val outdated = CarBridgeStore.applyFingerprintDiff(changed, changedFp, nowMs = 65_000L)
        assertTrue(outdated.isOutdated)

        // Revert geofence 500 -> 300 -> immediately back to In Sync!
        val reverted = outdated.copy(valetGeofenceRadiusM = 300)
        val revertedFp = CarBridgeStore.computeConfigFingerprint(true, -30, 15, reverted)
        val back = CarBridgeStore.applyFingerprintDiff(reverted, revertedFp, nowMs = 70_000L)
        assertFalse(back.isOutdated)
        assertTrue(back.isSynced)
        assertEquals(0L, back.outdatedSinceMs)
    }

    @Test
    fun valetGeofence_serializesAnchorAndEvaluatesRemoteBreachWithCooldown() {
        val cfg = CarBridgeConfig(valetGeofenceRadiusM = 300)
        val payload = CarBridgeStore.buildCarConfigPayloadJson(
            reqId = "r_geo",
            cfgVersion = 15L,
            nowSec = 1_700_000_000L,
            sunriseOffsetMin = 0,
            sunsetOffsetMin = 0,
            bridge = cfg,
            valetActive = true,
            valetExpiresAtSec = 1_700_043_200L,
            valetAnchorLat = 37.7749,
            valetAnchorLon = -122.4194,
        )
        assertTrue(payload.contains("\"geofenceRadiusM\":300"))
        assertTrue(payload.contains("\"anchorLat\":37.7749"))
        assertTrue(payload.contains("\"anchorLon\":-122.4194"))

        val session = com.openzeekr.app.parkgate.ActiveValetSession(
            startedAtMs = 1_000L,
            anchorLat = 37.7749,
            anchorLon = -122.4194,
        )
        // Inside 300 m (~111 m north)
        val inside = com.openzeekr.app.parkgate.ValetModeStore.evaluateRemoteGeofence(
            session, 37.7759, -122.4194, radiusM = 300, nowMs = 10_000L,
        )
        assertFalse(inside.outside)
        assertFalse(inside.shouldAlert)

        // Outside 300 m (~400 m north) -> alerts immediately
        val breach = com.openzeekr.app.parkgate.ValetModeStore.evaluateRemoteGeofence(
            session, 37.7785, -122.4194, radiusM = 300, nowMs = 20_000L,
        )
        assertTrue(breach.outside)
        assertTrue(breach.shouldAlert)
        assertTrue(breach.distanceM > 350)

        // 15 s later at same spot -> suppressed by 60 s cooldown
        val cooled = com.openzeekr.app.parkgate.ValetModeStore.evaluateRemoteGeofence(
            breach.updatedSession!!, 37.7785, -122.4194, radiusM = 300, nowMs = 35_000L,
        )
        assertTrue(cooled.outside)
        assertFalse(cooled.shouldAlert)

        // Moves another +200 m farther (~600 m total) -> escalates immediately
        val escalated = com.openzeekr.app.parkgate.ValetModeStore.evaluateRemoteGeofence(
            breach.updatedSession!!, 37.7804, -122.4194, radiusM = 300, nowMs = 40_000L,
        )
        assertTrue(escalated.outside)
        assertTrue(escalated.shouldAlert)
    }

    @Test
    fun parseLiveStatusJson_parsesMirrorFoldProbe() {
        val parsed = CarBridgeStore.parseLiveStatusJson("""{"ts":1700000100,"mirrorFold":1}""", 90_000L)
        assertNotNull(parsed)
        assertEquals(1, parsed!!.mirrorFold)
    }

    @Test
    fun valetSyncPending_staysPendingEvenWhenSettingsHashesMatch() {
        val fp = CarBridgeStore.computeConfigFingerprint(true, 0, 0, CarBridgeConfig())
        val cfg = CarBridgeConfig(
            localCfgVersion = 5L,
            syncedCfgVersion = 5L,
            lastSyncedAtMs = 1_000L,
            syncedOverallHash = fp.overall,
            currentOverallHash = fp.overall,
            outdatedSinceMs = 2_000L,
            syncRequested = true,
            valetSyncPending = true,
        )
        assertTrue(cfg.isOutdated)
        assertTrue(cfg.pendingSync)
        assertFalse(cfg.isSynced)
        val afterDiff = CarBridgeStore.applyFingerprintDiff(cfg, fp, nowMs = 3_000L)
        assertTrue(afterDiff.valetSyncPending)
        assertTrue(afterDiff.pendingSync)
        assertTrue(afterDiff.syncRequested)
        assertEquals(2_000L, afterDiff.outdatedSinceMs)
    }

    @Test(expected = IllegalArgumentException::class)
    fun phoneTtsWavSynthesizer_rejectsSubFrameDataChunkCleanly() {
        // Stereo 16-bit WAV has 4 bytes/frame; dataSize = 1 byte yields srcFrames = 0 -> IllegalArgumentException, not AIOOBE
        val buf = java.nio.ByteBuffer.allocate(45).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(37)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(2) // stereo
        buf.putInt(48_000)
        buf.putInt(48_000 * 4)
        buf.putShort(4)
        buf.putShort(16)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(1)
        buf.put(0)
        PhoneTtsWavSynthesizer.normalizeTo16kMonoWav(buf.array())
    }

    @Test
    fun autoSentry_serializesTrustedZonesAndTracksExactDiff() {
        val home = com.openzeekr.app.config.GeoZone("Home", 37.7749, -122.4194, 150.0)
        val payload = CarBridgeStore.buildCarConfigPayloadJson(
            reqId = "r_as",
            cfgVersion = 20L,
            nowSec = 1_700_000_000L,
            sunriseOffsetMin = 0,
            sunsetOffsetMin = 0,
            bridge = CarBridgeConfig(),
            valetActive = false,
            valetExpiresAtSec = 0L,
            autoSentryEnabled = true,
            trustedZones = listOf(home),
        )
        assertTrue(payload.contains("\"autoSentry\""))
        assertTrue(payload.contains("\"enabled\":true"))
        assertTrue(payload.contains("\"name\":\"Home\""))
        assertTrue(payload.contains("\"radiusM\":150"))

        val fpBase = CarBridgeStore.computeConfigFingerprint(true, 0, 0, CarBridgeConfig(), autoSentryEnabled = true, trustedZones = listOf(home))
        val synced = CarBridgeConfig(
            localCfgVersion = 20L,
            syncedCfgVersion = 20L,
            lastSyncedAtMs = 1_000L,
            syncedOverallHash = fpBase.overall,
            syncedAutoSentryHash = fpBase.autoSentry,
            currentOverallHash = fpBase.overall,
        )
        // Adding a zone marks Outdated; removing it returns cleanly to In Sync
        val work = com.openzeekr.app.config.GeoZone("Work", 37.3346, -122.0090, 200.0)
        val fpWithWork = CarBridgeStore.computeConfigFingerprint(true, 0, 0, synced, autoSentryEnabled = true, trustedZones = listOf(home, work))
        val outdated = CarBridgeStore.applyFingerprintDiff(synced, fpWithWork, nowMs = 5_000L)
        assertTrue(outdated.isOutdated)
        val reverted = CarBridgeStore.applyFingerprintDiff(outdated, fpBase, nowMs = 6_000L)
        assertFalse(reverted.isOutdated)
        assertTrue(reverted.isSynced)
    }

    @Test
    fun manualSyncWarning_preservedAcrossTabReopenAndClearedOnRevert() {
        val fpBase = CarBridgeStore.computeConfigFingerprint(true, 0, 0, CarBridgeConfig())
        val synced = CarBridgeConfig(
            localCfgVersion = 10L,
            syncedCfgVersion = 10L,
            lastSyncedAtMs = 1_000L,
            syncedOverallHash = fpBase.overall,
            currentOverallHash = fpBase.overall,
        )
        assertFalse(synced.hasSyncWarning)

        // User taps Sync now when hashes already match, car doesn't reply -> recordSyncPending state:
        val afterTimeout = synced.copy(
            localCfgVersion = 11L,
            syncRequested = true,
            lastSyncError = "car asleep or offline",
            syncingNow = false,
        )
        assertFalse(afterTimeout.isOutdated)
        assertTrue(afterTimeout.hasSyncWarning)

        // Re-opening Automations tab calls applyFingerprintDiff with same fpBase -> MUST keep warning!
        val afterTabReopen = CarBridgeStore.applyFingerprintDiff(afterTimeout, fpBase, nowMs = 2_000L)
        assertTrue(afterTabReopen.hasSyncWarning)
        assertTrue(afterTabReopen.syncRequested)
        assertEquals("car asleep or offline", afterTabReopen.lastSyncError)

        // Moving a setting away and back to baseline -> clears warning cleanly back to green Synced!
        val fpEdited = CarBridgeStore.computeConfigFingerprint(true, 15, 0, afterTabReopen)
        val drifted = CarBridgeStore.applyFingerprintDiff(afterTabReopen, fpEdited, nowMs = 3_000L)
        assertTrue(drifted.isOutdated)
        assertFalse(drifted.hasSyncWarning)

        val revertedBack = CarBridgeStore.applyFingerprintDiff(drifted, fpBase, nowMs = 4_000L)
        assertFalse(revertedBack.isOutdated)
        assertFalse(revertedBack.hasSyncWarning)
        assertTrue(revertedBack.isSynced)
    }

    @Test
    fun syncWorker_expeditesImmediateSyncAndUses15sAckBudget() {
        assertTrue(CarBridgeSyncWorker.shouldUseExpeditedWork(0L))
        assertFalse(CarBridgeSyncWorker.shouldUseExpeditedWork(8L))
        assertFalse(CarBridgeSyncWorker.shouldUseExpeditedWork(45L))
        assertTrue(CarBridgeSyncWorker.ACK_WAIT_MS >= 15_000L)
    }

    @Test
    fun btBridgeClient_authFramingAndReplyParsingMatchCarProtocol() {
        val topic = "zeekrsc_aB3dE5fG7hJ9kL2mN4pQ6rS8tU0vW1xY3zA5bC7d"
        val auth = CarBtBridgeClient.computeAuthToken(topic)
        assertEquals(32, auth.length)
        assertEquals(auth, CarBtBridgeClient.computeAuthToken("  $topic  "))
        assertEquals("", CarBtBridgeClient.computeAuthToken("ab"))
        assertEquals("", CarBtBridgeClient.computeAuthToken("bad topic!"))

        val signed = CarBtBridgeClient.injectAuth("""{"cmd":"status","reqId":"r1","ts":1700000000}""", auth)
        assertNotNull(signed)
        assertTrue(signed!!.contains("\"auth\":\"$auth\""))
        assertTrue(signed.contains("\"cmd\":\"status\""))

        val jpegLike = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x11, 0x22)
        val baos = java.io.ByteArrayOutputStream()
        CarBtBridgeClient.writeFrame(
            baos,
            """{"ok":true,"reqId":"r1","tags":"manual,req_r1","title":"Live","message":"ok","cfgVersion":9,"transport":"bt"}""",
            jpegLike,
        )
        val frame = CarBtBridgeClient.readFrame(java.io.ByteArrayInputStream(baos.toByteArray()))
        val reply = CarBtBridgeClient.parseReply(frame)
        assertNotNull(reply)
        assertTrue(reply!!.ok)
        assertEquals("r1", reply.reqId)
        assertEquals(9L, reply.cfgVersion)
        assertTrue(CarBtBridgeClient.isValidJpegOrPng(reply.binary))
        assertFalse(CarBtBridgeClient.isValidJpegOrPng(byteArrayOf(0x00, 0x01, 0x02, 0x03)))
    }

    @Test
    fun parseLiveStatusJson_parsesBtBridgeStatus() {
        val parsed = CarBridgeStore.parseLiveStatusJson(
            """{"ts":1700000100,"btBridge":"listening","appVer":"4.25.5.8-alpha"}""",
            receivedAtMs = 95_000L,
        )
        assertNotNull(parsed)
        assertEquals("listening", parsed!!.btBridge)
        assertEquals("4.25.5.8-alpha", parsed.appVer)
    }

    @Test
    fun perTierDeterrence_serializesIndependentTier3AndTier4ProfilesAndTracksExactDiff() {
        val t3 = DeterTierProfile(
            enabled = true,
            sound = "custom",
            voice = "step_back",
            hazard = true,
            rearFog = false,
            highBeam = true,
        )
        val t4 = DeterTierProfile(
            enabled = true,
            sound = "siren",
            voice = "owner_watching",
            hazard = true,
            rearFog = true,
            highBeam = true,
        )
        val cfg = CarBridgeConfig(
            voiceLang = "en",
            tier3Deter = t3,
            tier4Deter = t4,
        )
        val raw = CarBridgeStore.buildCarConfigPayloadJson(
            reqId = "r_deter",
            cfgVersion = 30L,
            nowSec = 1_700_000_000L,
            sunriseOffsetMin = 0,
            sunsetOffsetMin = 0,
            bridge = cfg,
            valetActive = false,
            valetExpiresAtSec = 0L,
        )
        val det = Json.parseToJsonElement(raw).jsonObject["deterrence"]!!.jsonObject
        assertEquals("en", det["lang"]!!.jsonPrimitive.content)
        assertTrue(det["autoDeterOnAlert"]!!.jsonPrimitive.boolean)
        assertTrue(det["autoDeterOnAlarm"]!!.jsonPrimitive.boolean)

        val j3 = det["tier3"]!!.jsonObject
        assertTrue(j3["enabled"]!!.jsonPrimitive.boolean)
        assertEquals("custom", j3["sound"]!!.jsonPrimitive.content)
        assertEquals("step_back", j3["voice"]!!.jsonPrimitive.content)
        assertTrue(j3["hazard"]!!.jsonPrimitive.boolean)
        assertFalse(j3["rearFog"]!!.jsonPrimitive.boolean)
        assertTrue(j3["highBeam"]!!.jsonPrimitive.boolean)

        val j4 = det["tier4"]!!.jsonObject
        assertTrue(j4["enabled"]!!.jsonPrimitive.boolean)
        assertEquals("siren", j4["sound"]!!.jsonPrimitive.content)
        assertEquals("owner_watching", j4["voice"]!!.jsonPrimitive.content)
        assertTrue(j4["hazard"]!!.jsonPrimitive.boolean)
        assertTrue(j4["rearFog"]!!.jsonPrimitive.boolean)
        assertTrue(j4["highBeam"]!!.jsonPrimitive.boolean)

        // Exact-diff fingerprint detects per-tier checkbox changes and reverts cleanly
        val fpBase = CarBridgeStore.computeConfigFingerprint(true, 0, 0, cfg)
        val synced = cfg.copy(
            localCfgVersion = 30L,
            syncedCfgVersion = 30L,
            lastSyncedAtMs = 1_000L,
            syncedOverallHash = fpBase.overall,
            syncedDeterHash = fpBase.deterrence,
            currentOverallHash = fpBase.overall,
        )
        val toggled = synced.copy(tier3Deter = t3.copy(highBeam = false))
        val fpToggled = CarBridgeStore.computeConfigFingerprint(true, 0, 0, toggled)
        val outdated = CarBridgeStore.applyFingerprintDiff(toggled, fpToggled, nowMs = 5_000L)
        assertTrue(outdated.isOutdated)

        val reverted = outdated.copy(tier3Deter = t3)
        val fpReverted = CarBridgeStore.computeConfigFingerprint(true, 0, 0, reverted)
        val back = CarBridgeStore.applyFingerprintDiff(reverted, fpReverted, nowMs = 6_000L)
        assertFalse(back.isOutdated)
        assertTrue(back.isSynced)
    }

    @Test
    fun customDeterAudioHelper_resamplesStereoAndTrimsToMaxSeconds() {
        // 3 seconds of 48 kHz stereo PCM -> downmixed & resampled to 16 kHz mono, trimmed to 2 s
        val sr = 48_000
        val frames = sr * 3
        val stereo = ShortArray(frames * 2) { i -> ((i % 200) * 50).toShort() }
        val wav = CustomDeterAudioHelper.trimAndBuild16kMonoWav(
            pcmShorts = stereo,
            sampleRate = sr,
            channels = 2,
            maxSeconds = 2,
        )
        assertEquals(44 + 16_000 * 2 * 2, wav.size)
        val bb = java.nio.ByteBuffer.wrap(wav).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(1.toShort(), bb.getShort(22)) // mono
        assertEquals(16_000, bb.getInt(24)) // 16 kHz
        assertEquals(16_000 * 2 * 2, bb.getInt(40)) // 2 s data chunk

        // Trim again to 1 second via trim16kMonoWav
        val trimmed = CustomDeterAudioHelper.trim16kMonoWav(wav, maxSeconds = 1)
        assertEquals(44 + 16_000 * 2, trimmed.size)
        val tbb = java.nio.ByteBuffer.wrap(trimmed).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + 16_000 * 2, tbb.getInt(4))
        assertEquals(16_000 * 2, tbb.getInt(40))
    }

    @Test
    fun mirrorsFolded_mapsZeroToFoldedAndOneToOpen() {
        val folded = CarBridgeStore.parseLiveStatusJson("""{"ts":1700000100,"mirrorFold":0}""", 90_000L)
        assertEquals(true, folded?.mirrorsFolded)

        val open = CarBridgeStore.parseLiveStatusJson("""{"ts":1700000100,"mirrorFold":1}""", 90_000L)
        assertEquals(false, open?.mirrorsFolded)

        val unknown = CarBridgeStore.parseLiveStatusJson("""{"ts":1700000100}""", 90_000L)
        assertNull(unknown?.mirrorsFolded)
    }

    @Test
    fun btBridge_allowsOfflineBtCatchUpSyncAndBuildsClimateHandoffPayload() {
        assertTrue(CarBridgeSyncWorker.shouldAllowOfflineBt(delaySec = 0L, isBtCatchUp = false, btLinkActive = true))
        assertTrue(CarBridgeSyncWorker.shouldAllowOfflineBt(delaySec = 8L, isBtCatchUp = true, btLinkActive = true))
        assertFalse(CarBridgeSyncWorker.shouldAllowOfflineBt(delaySec = 45L, isBtCatchUp = false, btLinkActive = true))
        assertFalse(CarBridgeSyncWorker.shouldAllowOfflineBt(delaySec = 8L, isBtCatchUp = true, btLinkActive = false))

        val raw = CarBtBridgeClient.buildClimateHandoffJson(
            tempC = 21.5,
            mode = "cool",
            validUntilSec = 1_700_001_800L,
            reqId = "r_hvac",
            nowSec = 1_700_000_000L,
        )
        val obj = Json.parseToJsonElement(raw).jsonObject
        assertEquals("climate_handoff", obj["cmd"]!!.jsonPrimitive.content)
        assertEquals("r_hvac", obj["reqId"]!!.jsonPrimitive.content)
        assertEquals("cool", obj["mode"]!!.jsonPrimitive.content)
        assertEquals(1_700_001_800L, obj["validUntilSec"]!!.jsonPrimitive.long)
    }

    @Test
    fun recircKeeperAndSmartComfort_serializeAndTrackExactDiff() {
        val baseCfg = CarBridgeConfig()
        assertFalse(baseCfg.keepRecircOnAcOff)
        assertFalse(baseCfg.autoSeatVentEnabled)
        assertFalse(baseCfg.autoSeatHeatEnabled)
        assertFalse(baseCfg.autoSteerHeatEnabled)
        assertFalse(baseCfg.autoDriverMassageEnabled)

        val custom = baseCfg.copy(
            keepRecircOnAcOff = true,
            autoSeatVentEnabled = true,
            autoSeatVentMinC = 27,
            autoSeatHeatEnabled = true,
            autoSeatHeatMaxC = 12,
            autoSteerHeatEnabled = true,
            autoDriverMassageEnabled = true,
            autoMassageDelayMin = 15,
        )
        val raw = CarBridgeStore.buildCarConfigPayloadJson(
            reqId = "r_p1",
            cfgVersion = 42L,
            nowSec = 1_700_000_000L,
            sunriseOffsetMin = 0,
            sunsetOffsetMin = 0,
            bridge = custom,
            valetActive = false,
            valetExpiresAtSec = 0L,
        )
        val rtd = Json.parseToJsonElement(raw).jsonObject["readyToDrive"]!!.jsonObject
        assertTrue(rtd["keepRecircOnAcOff"]!!.jsonPrimitive.boolean)
        assertTrue(rtd["autoSeatVentEnabled"]!!.jsonPrimitive.boolean)
        assertEquals(27, rtd["autoSeatVentMinC"]!!.jsonPrimitive.int)
        assertTrue(rtd["autoSeatHeatEnabled"]!!.jsonPrimitive.boolean)
        assertEquals(12, rtd["autoSeatHeatMaxC"]!!.jsonPrimitive.int)
        assertTrue(rtd["autoSteerHeatEnabled"]!!.jsonPrimitive.boolean)
        assertTrue(rtd["autoDriverMassageEnabled"]!!.jsonPrimitive.boolean)
        assertEquals(15, rtd["autoMassageDelayMin"]!!.jsonPrimitive.int)

        val fpBase = CarBridgeStore.computeConfigFingerprint(true, 0, 0, baseCfg)
        val fpCustom = CarBridgeStore.computeConfigFingerprint(true, 0, 0, custom)
        assertTrue(fpBase.readyToDrive != fpCustom.readyToDrive)
        assertTrue(fpBase.overall != fpCustom.overall)

        val parsed = CarBridgeStore.parseLiveStatusJson(
            """{"ts":1700000100,"ign":"DRIVING","circ":1}""",
            receivedAtMs = 95_000L,
        )
        assertNotNull(parsed)
        assertEquals("DRIVING", parsed!!.ign)
        assertEquals(1, parsed.circ)
    }

    @Test
    fun quickCarActionAndUsbPhotoBrowser_parseAndFilterSilentReplies() {
        val actJson = CarBtBridgeClient.buildCarActionJson("camp_toggle", "r_act1", 1_700_000_000L)
        val actObj = Json.parseToJsonElement(actJson).jsonObject
        assertEquals("car_action", actObj["cmd"]!!.jsonPrimitive.content)
        assertEquals("camp_toggle", actObj["action"]!!.jsonPrimitive.content)

        val entries = com.openzeekr.app.sentryntfy.SentryNtfyClient.parseUsbPhotoListJson(
            """{"files":[{"name":"shot_1.jpg","tsSec":1700000100,"bytes":512000},{"name":"../evil.jpg","tsSec":1700000200,"bytes":100}]}""",
        )
        assertEquals(1, entries.size)
        assertEquals("shot_1.jpg", entries[0].name)
        assertEquals(512000L, entries[0].bytes)

        val actionAck = com.openzeekr.app.sentryntfy.SentryNtfyClient.RawNtfyMessage(
            id = "m1", timeSec = 100L, title = "Done", message = "DONE",
            tags = listOf("car", "action", "ack", "req_r1", "ok"),
            attachmentUrl = null, attachmentBytes = null,
        )
        assertTrue(actionAck.isActionAck)
        assertTrue(actionAck.isSilentControlReply)

        val usbList = actionAck.copy(tags = listOf("car", "usb", "list", "req_r2", "ok"))
        assertTrue(usbList.isUsbListReply)
        assertTrue(usbList.isSilentControlReply)

        val usbPhoto = actionAck.copy(tags = listOf("car", "usb", "photo", "req_r3", "ok"))
        assertTrue(usbPhoto.isUsbPhotoReply)
        assertTrue(usbPhoto.isSilentControlReply)
    }

    @Test
    fun granularSeatComfort_sanitizesFingerprintsAndSerializes() {
        val allowedFront = CarBridgeStore.SEAT_DRIVER or CarBridgeStore.SEAT_PASSENGER
        // toggleSeatBit adds/removes cleanly, but refuses to clear the last remaining seat
        assertEquals(CarBridgeStore.SEAT_DRIVER, CarBridgeStore.toggleSeatBit(CarBridgeStore.SEAT_DRIVER, CarBridgeStore.SEAT_DRIVER, allowedFront))
        assertEquals(allowedFront, CarBridgeStore.toggleSeatBit(CarBridgeStore.SEAT_DRIVER, CarBridgeStore.SEAT_PASSENGER, allowedFront))
        assertEquals(CarBridgeStore.SEAT_PASSENGER, CarBridgeStore.toggleSeatBit(allowedFront, CarBridgeStore.SEAT_DRIVER, allowedFront))

        val baseCfg = CarBridgeConfig()
        val custom = baseCfg.copy(
            autoSeatVentEnabled = true,
            autoSeatVentSeats = CarBridgeStore.SEAT_DRIVER,
            autoSeatVentLevel = 1,
            autoSeatHeatEnabled = true,
            autoSeatHeatSeats = CarBridgeStore.SEAT_DRIVER or CarBridgeStore.SEAT_REAR,
            autoSeatHeatLevel = 3,
            autoSteerHeatEnabled = true,
            autoSteerHeatLevel = 2,
            autoDriverMassageEnabled = true,
            autoMassageSeats = CarBridgeStore.SEAT_DRIVER or CarBridgeStore.SEAT_PASSENGER,
            autoMassageLevel = 3,
        )
        val payload = CarBridgeStore.buildCarConfigPayloadJson(
            reqId = "r_gran",
            cfgVersion = 42L,
            nowSec = 1_700_000_000L,
            sunriseOffsetMin = 0,
            sunsetOffsetMin = 0,
            bridge = custom,
            valetActive = false,
            valetExpiresAtSec = 0L,
        )
        val rtd = Json.parseToJsonElement(payload).jsonObject["readyToDrive"]!!.jsonObject
        assertEquals(CarBridgeStore.SEAT_DRIVER, rtd["autoSeatVentSeats"]!!.jsonPrimitive.int)
        assertEquals(1, rtd["autoSeatVentLevel"]!!.jsonPrimitive.int)
        assertEquals(CarBridgeStore.SEAT_DRIVER or CarBridgeStore.SEAT_REAR, rtd["autoSeatHeatSeats"]!!.jsonPrimitive.int)
        assertEquals(3, rtd["autoSeatHeatLevel"]!!.jsonPrimitive.int)
        assertEquals(2, rtd["autoSteerHeatLevel"]!!.jsonPrimitive.int)
        assertEquals(CarBridgeStore.SEAT_DRIVER or CarBridgeStore.SEAT_PASSENGER, rtd["autoMassageSeats"]!!.jsonPrimitive.int)
        assertEquals(3, rtd["autoMassageLevel"]!!.jsonPrimitive.int)

        val fpBase = CarBridgeStore.computeConfigFingerprint(true, 0, 0, baseCfg)
        val fpCustom = CarBridgeStore.computeConfigFingerprint(true, 0, 0, custom)
        assertTrue(fpBase.readyToDrive != fpCustom.readyToDrive)

        // Clamping checks
        val clamped = CarBridgeStore.sanitize(
            baseCfg.copy(
                autoSeatVentSeats = 0,
                autoSeatVentLevel = 99,
                autoMassageLevel = 0,
            ),
        )
        assertEquals(CarBridgeStore.DEFAULT_SEAT_VENT_SEATS, clamped.autoSeatVentSeats)
        assertEquals(3, clamped.autoSeatVentLevel)
        assertEquals(1, clamped.autoMassageLevel)
    }

    @Test
    fun hybridCloudLights_defaultsAndAutoTriggerRules() {
        val base = CarBridgeConfig()
        assertEquals("flash", base.tier3Deter.cloudLights)
        assertEquals("flash_horn", base.tier4Deter.cloudLights)
        assertFalse(base.tier3Deter.hasLocalLight)
        assertFalse(base.tier4Deter.hasLocalLight)
        assertTrue(base.tier3Deter.hasCloudLights)
        assertTrue(base.tier4Deter.hasCloudLights)

        val t3On = base.tier3Deter.copy(enabled = true)
        val t4On = base.tier4Deter.copy(enabled = true)
        // Fresh Tier 3 alert -> FLASH (lights only)
        assertEquals(
            com.openzeekr.app.remote.Command.FLASH,
            com.openzeekr.app.sentryntfy.SentryNtfyWorker.resolveAutoCloudLightCommand(
                isAlarm = false, tier3 = t3On, tier4 = t4On, eventAgeSec = 10L, sinceLastFlashSec = 120L,
            ),
        )
        // Fresh Tier 4 alarm -> FLASH_HORN (lights + horn)
        assertEquals(
            com.openzeekr.app.remote.Command.FLASH_HORN,
            com.openzeekr.app.sentryntfy.SentryNtfyWorker.resolveAutoCloudLightCommand(
                isAlarm = true, tier3 = t3On, tier4 = t4On, eventAgeSec = 15L, sinceLastFlashSec = 120L,
            ),
        )
        // Stale event (> 90 s old) -> never flashes!
        assertNull(
            com.openzeekr.app.sentryntfy.SentryNtfyWorker.resolveAutoCloudLightCommand(
                isAlarm = true, tier3 = t3On, tier4 = t4On, eventAgeSec = 180L, sinceLastFlashSec = 120L,
            ),
        )
        // Cooldown (< 60 s since last flash) -> suppressed!
        assertNull(
            com.openzeekr.app.sentryntfy.SentryNtfyWorker.resolveAutoCloudLightCommand(
                isAlarm = true, tier3 = t3On, tier4 = t4On, eventAgeSec = 5L, sinceLastFlashSec = 25L,
            ),
        )
        // Tier disabled -> suppressed!
        assertNull(
            com.openzeekr.app.sentryntfy.SentryNtfyWorker.resolveAutoCloudLightCommand(
                isAlarm = false, tier3 = base.tier3Deter.copy(enabled = false), tier4 = t4On, eventAgeSec = 5L, sinceLastFlashSec = 120L,
            ),
        )
    }

    @Test
    fun carLogsSyncWorker_retriesBtAutoSyncOnceOnFirstMissOnly() {
        assertTrue(com.openzeekr.app.carlogs.CarLogsSyncWorker.shouldScheduleBtRetry(btOnly = true, attempt = 0, ok = false))
        assertFalse(com.openzeekr.app.carlogs.CarLogsSyncWorker.shouldScheduleBtRetry(btOnly = true, attempt = 0, ok = true))
        assertFalse(com.openzeekr.app.carlogs.CarLogsSyncWorker.shouldScheduleBtRetry(btOnly = true, attempt = 1, ok = false))
        assertFalse(com.openzeekr.app.carlogs.CarLogsSyncWorker.shouldScheduleBtRetry(btOnly = false, attempt = 0, ok = false))
    }

    @Test
    fun carBridgeSyncWorker_pollsPassiveNtfyFallbackOnForcedTimeoutOnly() {
        assertTrue(CarBridgeSyncWorker.shouldPollPassiveFallbackOnTimeout(force = true, explicitRejectionOr429 = false))
        assertFalse(CarBridgeSyncWorker.shouldPollPassiveFallbackOnTimeout(force = true, explicitRejectionOr429 = true))
        assertFalse(CarBridgeSyncWorker.shouldPollPassiveFallbackOnTimeout(force = false, explicitRejectionOr429 = false))
    }

    @Test
    fun telemetryScreen_passivePollOnOpenRunsWhenMissingOrStale() {
        val now = 1_750_000_000_000L
        assertTrue(shouldPassivePollOnTelemetryOpen(live = null, nowMs = now))
        val fresh = CarLiveStatus(receivedAtMs = now - 60_000L, carTsSec = (now - 60_000L) / 1000L)
        assertFalse(shouldPassivePollOnTelemetryOpen(live = fresh, nowMs = now))
        val stale = CarLiveStatus(receivedAtMs = now - TELEMETRY_PASSIVE_POLL_STALE_MS, carTsSec = (now - TELEMETRY_PASSIVE_POLL_STALE_MS) / 1000L)
        assertTrue(shouldPassivePollOnTelemetryOpen(live = stale, nowMs = now))
    }

    @Test
    fun btReply_detectsSkippedManualTag() {
        val skipped = CarBtBridgeClient.BtReply(
            ok = true, reqId = "r1", tags = "car,sunshade,ack,req_r1,act_close,ok,skipped_manual",
            title = "", message = "", cfgVersion = null,
        )
        val normal = CarBtBridgeClient.BtReply(
            ok = true, reqId = "r2", tags = "car,sunshade,ack,req_r2,act_close,ok",
            title = "", message = "", cfgVersion = null,
        )
        assertTrue(skipped.isSkippedManual)
        assertFalse(normal.isSkippedManual)
    }

    @Test
    fun btDiagJson_buildsCommandAndParsesValidJsonBinaryReply() {
        val cmdJson = CarBtBridgeClient.buildDiagJsonCommand(reqId = "dg_9", nowSec = 1_750_000_000L)
        val obj = Json.parseToJsonElement(cmdJson).jsonObject
        assertEquals("diag_json", obj["cmd"]!!.jsonPrimitive.content)
        assertEquals("dg_9", obj["reqId"]!!.jsonPrimitive.content)
        assertEquals(true, obj["gzip"]!!.jsonPrimitive.boolean)
        assertEquals(1_750_000_000L, obj["ts"]!!.jsonPrimitive.long)

        val payloadBytes = """{"schema_version":3,"text_report":"# Zeekr Diagnostics"}""".toByteArray(Charsets.UTF_8)
        val okReply = CarBtBridgeClient.BtReply(
            ok = true,
            reqId = "dg_9",
            tags = "car,diag_json,ack,req_dg_9,ok",
            title = "zeekr_diagnostics_20261216_120000.json",
            message = "Car diagnostics JSON (12 KB)",
            cfgVersion = null,
            binary = payloadBytes,
        )
        val parsed = CarBtBridgeClient.parseDiagJsonReply(okReply, fallbackStamp = "20261216_000000")
        assertNotNull(parsed)
        assertEquals("zeekr_diagnostics_20261216_120000.json", parsed!!.fileName)
        assertEquals(payloadBytes.size, parsed.jsonBytes.size)

        // Gzipped reply decompresses transparently back to full UTF-8 JSON
        val gzOut = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(gzOut).use { it.write(payloadBytes) }
        val gzReply = okReply.copy(tags = "car,diag_json,ack,req_dg_9,ok,gzip", binary = gzOut.toByteArray())
        val parsedGz = CarBtBridgeClient.parseDiagJsonReply(gzReply, fallbackStamp = "20261216_000000")
        assertNotNull(parsedGz)
        assertEquals(String(payloadBytes, Charsets.UTF_8), String(parsedGz!!.jsonBytes, Charsets.UTF_8))

        // Chunked diag_json command + chunk metadata parsing
        val chunkCmd = CarBtBridgeClient.buildDiagJsonCommand(
            reqId = "dg_c0",
            nowSec = 1_750_000_000L,
            offset = 8192,
            chunkBytes = 8192,
        )
        val chunkObj = Json.parseToJsonElement(chunkCmd).jsonObject
        assertEquals(8192L, chunkObj["offset"]!!.jsonPrimitive.long)
        assertEquals(8192L, chunkObj["chunkBytes"]!!.jsonPrimitive.long)

        val chunkReply = okReply.copy(
            tags = "car,diag_json,ack,req_dg_c0,ok,gzip,chunk",
            message = """{"fileName":"zeekr_diagnostics_20261220.json","totalBytes":65536,"offset":8192,"chunkLen":8192,"gzip":true}""",
            binary = ByteArray(16),
        )
        val meta = CarBtBridgeClient.parseDiagChunkMeta(chunkReply)
        assertNotNull(meta)
        assertEquals("zeekr_diagnostics_20261220.json", meta!!.fileName)
        assertEquals(65536, meta.totalBytes)
        assertEquals(8192, meta.offset)
        assertTrue(meta.gzip)
        assertNull(CarBtBridgeClient.parseDiagChunkMeta(okReply))

        // Path traversal or non-json filename falls back safely
        val weirdName = okReply.copy(title = "../../etc/passwd", message = "nope")
        val sanitized = CarBtBridgeClient.parseDiagJsonReply(weirdName, fallbackStamp = "20261216_000000")
        assertNotNull(sanitized)
        assertEquals("zeekr_diagnostics_20261216_000000.json", sanitized!!.fileName)

        // Non-JSON binary or failed reply rejected
        assertNull(CarBtBridgeClient.parseDiagJsonReply(okReply.copy(ok = false)))
        assertNull(CarBtBridgeClient.parseDiagJsonReply(okReply.copy(binary = ByteArray(0))))
        assertNull(CarBtBridgeClient.parseDiagJsonReply(okReply.copy(binary = "not json".toByteArray())))
    }

    @Test
    fun btBridgeClient_chunkedLargeFrameAndActiveCloseTimeoutUnblockBlockingRead() {
        // Large 130 KB binary payload spans >8 16 KB chunks cleanly
        val largeBin = ByteArray(130 * 1024 + 33) { idx -> ((idx * 17) and 0xFF).toByte() }
        val baos = java.io.ByteArrayOutputStream()
        CarBtBridgeClient.writeFrame(
            baos,
            """{"cmd":"warn_audio","reqId":"wa_big","ts":1750000000}""",
            largeBin,
        )
        val decoded = CarBtBridgeClient.readFrame(java.io.ByteArrayInputStream(baos.toByteArray()))
        assertTrue(decoded.json.contains("wa_big"))
        assertTrue(decoded.binary.contentEquals(largeBin))

        // Active timeout closes the underlying blocking pipe/socket and returns null instead of hanging forever
        val pipeOut = java.io.PipedOutputStream()
        val pipeIn = java.io.PipedInputStream(pipeOut)
        val closedByWatchdog = java.util.concurrent.atomic.AtomicBoolean(false)
        val res = kotlinx.coroutines.runBlocking {
            CarBtBridgeClient.runWithActiveCloseTimeout(
                timeoutMs = 80L,
                closeTarget = {
                    closedByWatchdog.set(true)
                    runCatching { pipeIn.close() }
                    runCatching { pipeOut.close() }
                },
            ) {
                CarBtBridgeClient.readFrame(pipeIn)
            }
        }
        assertNull(res)
        assertTrue(closedByWatchdog.get())
    }

    @Test
    fun eventVideoMatch_parsesEventPosMsAndComputesSymmetricPlusMinusRanges() {
        val parsed = CarBtBridgeClient.parseUsbEventVideoJson(
            """{"usbMounted":true,"found":true,"source":"factory_sentry","name":"usb:DVR/APARK/2026-12-17_11_58_43/2026-12-17_11_58_43_alert_360.mp4","displayName":"2026-12-17_11_58_43_alert_360.mp4","tsSec":1797530323,"bytes":127506841,"durationSec":121,"locked":true,"eventPosMs":61000,"suggestedPosMs":61000}""",
        )
        assertNotNull(parsed)
        assertTrue(parsed!!.found)
        assertEquals("factory_sentry", parsed.source)
        assertEquals(61_000L, parsed.eventPosMs)
        assertEquals(61_000L, parsed.suggestedPosMs)

        // ±10s, ±20s, ±30s centered on 61s inside a 121s Factory Sentry clip
        assertEquals(51_000L to 20_000L, com.openzeekr.app.sentryntfy.computeSymmetricClipRangeMs(61f, 10, 121))
        assertEquals(41_000L to 40_000L, com.openzeekr.app.sentryntfy.computeSymmetricClipRangeMs(61f, 20, 121))
        assertEquals(31_000L to 60_000L, com.openzeekr.app.sentryntfy.computeSymmetricClipRangeMs(61f, 30, 121))

        // Near start (5s with ±20s) clamps cleanly to [0s .. 25s] = 25s clip
        assertEquals(0L to 25_000L, com.openzeekr.app.sentryntfy.computeSymmetricClipRangeMs(5f, 20, 121))
        // Near end (115s with ±20s) clamps cleanly to [95s .. 121s] = 26s clip
        assertEquals(95_000L to 26_000L, com.openzeekr.app.sentryntfy.computeSymmetricClipRangeMs(115f, 20, 121))
    }
}
