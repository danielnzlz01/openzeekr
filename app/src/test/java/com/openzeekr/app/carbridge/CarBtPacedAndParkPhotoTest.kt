package com.openzeekr.app.carbridge

import com.openzeekr.app.sentryntfy.SentryNtfyClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

class CarBtPacedAndParkPhotoTest {

    @Test
    fun readFramePacedReadsMultiChunkBinaryAndEmitsExactAckCount() {
        val json = """{"ok":true,"reqId":"r1","tags":"car,park_photo,ok","title":"Park spot photo","message":"{}","transport":"bt"}"""
        val payload = ByteArray(25_000) { i -> ((i * 31) and 0xFF).toByte() }
        val wireOut = ByteArrayOutputStream()
        DataOutputStream(wireOut).use { dos ->
            val jb = json.toByteArray(Charsets.UTF_8)
            dos.writeInt(jb.size)
            dos.write(jb)
            dos.writeInt(payload.size)
            dos.write(payload)
        }
        val ackSink = ByteArrayOutputStream()
        val frame = CarBtBridgeClient.readFramePaced(
            ByteArrayInputStream(wireOut.toByteArray()),
            ackSink,
        )
        assertEquals(json, frame.json)
        assertArrayEquals(payload, frame.binary)
        // 25_000 / 4096 = 6 full chunks + 1 remainder chunk = 7 ACK bytes
        val acks = ackSink.toByteArray()
        assertEquals(7, acks.size)
        for (b in acks) {
            assertEquals(CarBtBridgeClient.PACED_ACK_BYTE.toByte(), b)
        }
    }

    @Test
    fun injectAuthAddsPacedFlagAndChunkSizeOnlyWhenRequested() {
        val token = "0123456789abcdef0123456789abcdef"
        val plain = CarBtBridgeClient.injectAuth("""{"cmd":"status"}""", token, paced = false)
        val paced = CarBtBridgeClient.injectAuth("""{"cmd":"park_photo"}""", token, paced = true)
        assertNotNull(plain)
        assertNotNull(paced)
        assertFalse(plain!!.contains("\"paced\""))
        assertTrue(paced!!.contains("\"paced\":true"))
        assertTrue(paced.contains("\"pacedChunkBytes\":4096"))
    }

    @Test
    fun parkingPhotoDisplayNameUsesZeekrParkTimestampFormat() {
        val name = com.openzeekr.app.sentryntfy.SentryGalleryExporter.buildParkingPhotoDisplayName(
            savedAtMs = 1_766_275_200_000L, // 2025-12-21T00:00:00Z
            zone = java.time.ZoneOffset.UTC,
        )
        assertEquals("ZeekrPark_20251221_000000.jpg", name)
    }

    @Test
    fun eventServiceParsesParkPhotoReadyLine() {
        val ev = CarBtEventService.parseEventLine("""{"event":"park_photo_ready","tsSec":1797804868}""")
        assertNotNull(ev)
        assertEquals("park_photo_ready", ev!!.name)
        assertEquals(1797804868L, ev.tsSec)
        assertNull(CarBtEventService.parseEventLine("not json"))
        assertNull(CarBtEventService.parseEventLine("""{"tsSec":123}"""))
    }

    @Test
    fun parkPhotoNtfyReplyIsSilentControlReplyAndParsesMeta() {
        val msg = SentryNtfyClient.RawNtfyMessage(
            id = "m123",
            timeSec = 1797805000L,
            title = "Park spot photo",
            message = """{"tsSec":1797804995,"lat":19.3725,"lon":-99.1405,"bytes":280000,"cached":true}""",
            tags = listOf("car", "park_photo", "ok", "park_snap"),
            attachmentUrl = "https://ntfy.sh/file/abc.jpg",
            attachmentBytes = 280_000L,
        )
        assertTrue(msg.isParkPhotoReply)
        assertTrue(msg.isParkSnap)
        assertTrue(msg.isSilentControlReply)
        assertTrue(msg.isAckOk)

        val meta = SentryNtfyClient.parseParkPhotoMeta(msg.message, msg.timeSec)
        assertEquals(1797804995L, meta.tsSec)
        assertEquals(19.3725, meta.lat!!, 0.0001)
        assertEquals(-99.1405, meta.lon!!, 0.0001)
        assertTrue(meta.cached)
    }

    @Test
    fun diagJsonCommandSupportsReuseStagedRetryFlagAndLogxOpsCapturesBtEvents() {
        val fresh = CarBtBridgeClient.buildDiagJsonCommand(reqId = "d0", nowSec = 100L, reuseStaged = false)
        val retry = CarBtBridgeClient.buildDiagJsonCommand(reqId = "d1", nowSec = 101L, reuseStaged = true)
        assertFalse(fresh.contains("\"reuseStaged\""))
        assertTrue(retry.contains("\"reuseStaged\":true"))
        assertFalse(fresh.contains("\"offset\""))

        // Even with HTTP & BLE verbose logging OFF, operational carbridge/carlogs lines are retained for Dev Bridge
        com.openzeekr.app.util.Logx.clear()
        com.openzeekr.app.util.Logx.setHttp(false)
        com.openzeekr.app.util.Logx.setBle(false)
        com.openzeekr.app.util.Logx.d("http", "secret-http-body-should-not-buffer")
        com.openzeekr.app.util.Logx.d("carbridge", "BT diag_json paced ok")
        val ops = com.openzeekr.app.util.Logx.opsLinesSnapshot()
        assertTrue(ops.any { it.contains("BT diag_json paced ok") })
        assertFalse(ops.any { it.contains("secret-http-body-should-not-buffer") })
        com.openzeekr.app.util.Logx.clear()
    }

    @Test
    fun diagStateAndGenericCarAcksAreSilentControlReplies() {
        val diagState = SentryNtfyClient.RawNtfyMessage(
            id = "ds1",
            timeSec = 1797805552L,
            title = "Car diag state",
            message = """{"ts":1797805552,"app_version":"4.25.5.53-alpha"}""",
            tags = listOf("car", "diag_state", "ack", "req_r1", "ok"),
            attachmentUrl = null,
            attachmentBytes = 0L,
        )
        assertTrue(diagState.isDiagStateReply)
        assertTrue(diagState.isSilentControlReply)

        val diagJson = diagState.copy(id = "dj1", tags = listOf("car", "diag_json", "ack", "req_r2", "ok"))
        assertTrue(diagJson.isDiagJsonReply)
        assertTrue(diagJson.isSilentControlReply)

        val futureAck = diagState.copy(id = "fa1", tags = listOf("car", "future_probe", "ack", "ok"))
        assertTrue(futureAck.isGenericCarAck)
        assertTrue(futureAck.isSilentControlReply)

        val realSentry = SentryNtfyClient.RawNtfyMessage(
            id = "s1",
            timeSec = 1797805600L,
            title = "Sentry alert",
            message = "Motion detected near car",
            tags = listOf("car", "sentry", "alert"),
            attachmentUrl = "https://ntfy.sh/file/s1.jpg",
            attachmentBytes = 120_000L,
        )
        assertFalse(realSentry.isSilentControlReply)
    }
}
