package com.openzeekr.app.devbridge

import com.openzeekr.app.backup.BackupSerializer
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.ui.ParkingSpotMemoStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditImprovementsTest {

    private val strictJson = Json { isLenient = false; ignoreUnknownKeys = true }

    @Test
    fun finiteDoubleOrNullProducesStrictRfc8259Json() {
        val obj = buildJsonObject {
            put("ok", DevBridgeManager.finiteDoubleOrNull(19.4326))
            put("nan", DevBridgeManager.finiteDoubleOrNull(Double.NaN))
            put("posInf", DevBridgeManager.finiteDoubleOrNull(Double.POSITIVE_INFINITY))
            put("negInf", DevBridgeManager.finiteDoubleOrNull(Double.NEGATIVE_INFINITY))
            put("nil", DevBridgeManager.finiteDoubleOrNull(null))
        }
        val raw = strictJson.encodeToString(JsonObject.serializer(), obj)
        assertFalse(raw.contains("NaN"))
        assertFalse(raw.contains("Infinity"))
        val parsed = strictJson.parseToJsonElement(raw).jsonObject
        assertEquals(19.4326, (parsed["ok"] as JsonPrimitive).doubleOrNull!!, 1e-6)
        assertTrue(parsed["nan"] is JsonNull)
        assertTrue(parsed["posInf"] is JsonNull)
        assertTrue(parsed["negInf"] is JsonNull)
        assertTrue(parsed["nil"] is JsonNull)
    }

    @Test
    fun backupSerializerPreservesNewUiPrefsAndCarLogFilesAndRejectsUnknownFiles() {
        val encoded = BackupSerializer.encodePayload(
            prefMaps = mapOf(
                "openzeekr_app_language.prefs" to mapOf("lang" to "en"),
                "openzeekr_ui_collapse_v1" to mapOf("settings_dev_bridge" to true),
                "oz_car_map_style_v1" to mapOf("style" to "dark"),
                "oz_frequent_place_hidden_v1" to mapOf("hidden_json" to "[]"),
                "evil_creds_prefs" to mapOf("password" to "nope"),
            ),
            ntfySection = null,
            exportedAtMs = 1_765_000_000_000L,
            dataFiles = mapOf(
                "oz_trips_v2.json" to """[{"id":1,"distKm":12.5}]""",
                "oz_charges_v2.json" to """[{"id":2,"startSoc":20,"endSoc":80}]""",
                "../evil.json" to "bad",
            ),
        )
        val decoded = BackupSerializer.decodePayload(encoded)
        assertNotNull(decoded)
        decoded!!
        assertEquals("en", decoded.prefs["openzeekr_app_language.prefs"]?.get("lang"))
        assertEquals(true, decoded.prefs["openzeekr_ui_collapse_v1"]?.get("settings_dev_bridge"))
        assertEquals("dark", decoded.prefs["oz_car_map_style_v1"]?.get("style"))
        assertEquals("[]", decoded.prefs["oz_frequent_place_hidden_v1"]?.get("hidden_json"))
        assertFalse(decoded.prefs.containsKey("evil_creds_prefs"))

        assertEquals("""[{"id":1,"distKm":12.5}]""", decoded.files["oz_trips_v2.json"])
        assertEquals("""[{"id":2,"startSoc":20,"endSoc":80}]""", decoded.files["oz_charges_v2.json"])
        assertFalse(decoded.files.containsKey("../evil.json"))
    }

    @Test
    fun parseParkPhotoReplyValidatesImageMagicHeader() {
        val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A)
        val htmlBytes = "<html>error</html>".toByteArray()

        assertTrue(ParkingSpotMemoStore.isValidImageMagic(jpegBytes))
        assertTrue(ParkingSpotMemoStore.isValidImageMagic(pngBytes))
        assertFalse(ParkingSpotMemoStore.isValidImageMagic(htmlBytes))

        val okJpeg = CarBtBridgeClient.parseParkPhotoReply(
            CarBtBridgeClient.BtReply(
                ok = true,
                reqId = "t1",
                tags = "park_photo,ok",
                title = "",
                message = """{"tsSec":1765000000,"cached":true}""",
                cfgVersion = null,
                binary = jpegBytes,
            ),
        )
        assertNotNull(okJpeg)
        assertEquals(1765000000L, okJpeg!!.capturedAtSec)
        assertTrue(okJpeg.cached)

        val badHtml = CarBtBridgeClient.parseParkPhotoReply(
            CarBtBridgeClient.BtReply(
                ok = true,
                reqId = "t2",
                tags = "park_photo,ok",
                title = "",
                message = """{"tsSec":1765000000}""",
                cfgVersion = null,
                binary = htmlBytes,
            ),
        )
        assertNull(badHtml)
    }

    @Test
    fun selfTestCjkLineCounterDetectsResidualChineseOnly() {
        val clean = "Session: configured 1m ago\nCamera: surround streaming\nSentry: OFF"
        val (cleanCount, cleanSample) = DevBridgeSelfTest.countCjkLines(clean)
        assertEquals(0, cleanCount)
        assertNull(cleanSample)

        val dirty = "OK line\n12-20 15:11 停滞监控: paused\nAnother OK line"
        val (dirtyCount, dirtySample) = DevBridgeSelfTest.countCjkLines(dirty)
        assertEquals(1, dirtyCount)
        assertTrue(dirtySample!!.contains("停滞监控"))
    }
}
