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
        )
        val root = Json.parseToJsonElement(raw).jsonObject
        assertEquals("car_cfg", root["cmd"]!!.jsonPrimitive.content)
        assertEquals("r_100_abc", root["reqId"]!!.jsonPrimitive.content)
        assertEquals(42L, root["cfgVersion"]!!.jsonPrimitive.long)

        val sun = root["sunshade"]!!.jsonObject
        assertEquals(-90, sun["riseOffsetMin"]!!.jsonPrimitive.int)
        assertEquals(120, sun["setOffsetMin"]!!.jsonPrimitive.int)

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
}
