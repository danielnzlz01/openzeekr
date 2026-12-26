package com.openzeekr.app.voice

import com.openzeekr.app.devbridge.DevBridgeManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JarvisVoiceTest {

    @Test
    fun safetyPolicyNeverConfirmsCloseOrLock() {
        val away = VoiceSafetyPolicy.VehicleSafetyContext(
            atCar = false, gear = "P", speedKmh = 0f, confirmTrunkWhenParked = true,
        )
        assertEquals(
            VoiceSafetyPolicy.DecisionKind.ALLOW,
            VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.SAFE_OR_CLOSE, away).kind,
        )
        assertEquals(
            VoiceSafetyPolicy.ActionKey.SAFE_OR_CLOSE,
            VoiceSafetyPolicy.classifyToolCall("control_locks", mapOf("action" to "lock")),
        )
        assertEquals(
            VoiceSafetyPolicy.ActionKey.SAFE_OR_CLOSE,
            VoiceSafetyPolicy.classifyToolCall("control_locks", mapOf("action" to "secure_all")),
        )
        assertEquals(
            VoiceSafetyPolicy.ActionKey.SAFE_OR_CLOSE,
            VoiceSafetyPolicy.classifyToolCall("control_trunk", mapOf("action" to "close")),
        )
        assertEquals(
            VoiceSafetyPolicy.ActionKey.SAFE_OR_CLOSE,
            VoiceSafetyPolicy.classifyToolCall("control_sunshade", mapOf("action" to "open")),
        )
    }

    @Test
    fun safetyPolicyConfirmsAllPhysicalOpensWhenAwayFromCar() {
        val away = VoiceSafetyPolicy.VehicleSafetyContext(
            atCar = false, gear = "P", speedKmh = 0f, confirmTrunkWhenParked = false,
        )
        assertEquals(VoiceSafetyPolicy.DecisionKind.CONFIRM, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.UNLOCK, away).kind)
        assertEquals(VoiceSafetyPolicy.DecisionKind.CONFIRM, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.DOOR_OPEN, away).kind)
        assertEquals(VoiceSafetyPolicy.DecisionKind.CONFIRM, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.TRUNK_OPEN, away).kind)
        assertEquals(VoiceSafetyPolicy.DecisionKind.CONFIRM, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.FRUNK_OPEN, away).kind)
        assertEquals(VoiceSafetyPolicy.DecisionKind.CONFIRM, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.WINDOWS_OPEN_OR_VENT, away).kind)
    }

    @Test
    fun safetyPolicyGuardsTrunkInParkDriveAndMoving() {
        val parkedConfirmOn = VoiceSafetyPolicy.VehicleSafetyContext(
            atCar = true, gear = "P", speedKmh = 0f, confirmTrunkWhenParked = true,
        )
        val parkedConfirmOff = parkedConfirmOn.copy(confirmTrunkWhenParked = false)
        val driveStopped = VoiceSafetyPolicy.VehicleSafetyContext(
            atCar = true, gear = "D", speedKmh = 0f, confirmTrunkWhenParked = false,
        )
        val driveMoving = VoiceSafetyPolicy.VehicleSafetyContext(
            atCar = true, gear = "D", speedKmh = 18f, confirmTrunkWhenParked = false,
        )

        assertEquals(VoiceSafetyPolicy.ActionKey.DOOR_OPEN, VoiceSafetyPolicy.classifyToolCall("control_doors", mapOf("action" to "open", "door" to "driver")))
        assertEquals(VoiceSafetyPolicy.ActionKey.SAFE_OR_CLOSE, VoiceSafetyPolicy.classifyToolCall("control_doors", mapOf("action" to "close", "door" to "driver")))

        assertEquals(VoiceSafetyPolicy.DecisionKind.CONFIRM, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.TRUNK_OPEN, parkedConfirmOn).kind)
        assertEquals(VoiceSafetyPolicy.DecisionKind.ALLOW, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.TRUNK_OPEN, parkedConfirmOff).kind)
        assertEquals(VoiceSafetyPolicy.DecisionKind.ALLOW, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.FRUNK_OPEN, parkedConfirmOn).kind)
        assertEquals(VoiceSafetyPolicy.DecisionKind.ALLOW, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.DOOR_OPEN, parkedConfirmOn).kind)
        assertEquals(VoiceSafetyPolicy.DecisionKind.ALLOW, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.UNLOCK, parkedConfirmOn).kind)
        assertEquals(VoiceSafetyPolicy.DecisionKind.CONFIRM, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.TRUNK_OPEN, driveStopped).kind)
        assertEquals(VoiceSafetyPolicy.DecisionKind.CONFIRM, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.DOOR_OPEN, driveStopped).kind)
        assertEquals(VoiceSafetyPolicy.DecisionKind.BLOCK, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.TRUNK_OPEN, driveMoving).kind)
        assertEquals(VoiceSafetyPolicy.DecisionKind.BLOCK, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.FRUNK_OPEN, driveMoving).kind)
        assertEquals(VoiceSafetyPolicy.DecisionKind.BLOCK, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.DOOR_OPEN, driveMoving).kind)
    }

    @Test
    fun confirmationReplyParserHandlesEnglishAndSpanish() {
        assertEquals(true, VoiceSafetyPolicy.parseConfirmationReply("YES"))
        assertEquals(true, VoiceSafetyPolicy.parseConfirmationReply("Sí, ábrela"))
        assertEquals(true, VoiceSafetyPolicy.parseConfirmationReply("claro dale"))
        assertEquals(false, VoiceSafetyPolicy.parseConfirmationReply("NO"))
        assertEquals(false, VoiceSafetyPolicy.parseConfirmationReply("mejor no cancelar"))
        assertNull(VoiceSafetyPolicy.parseConfirmationReply("UNCLEAR"))
    }

    @Test
    fun wavEncoderProducesValidRiffHeaderAndGeminiParserExtractsFunctionCalls() {
        val pcm = ByteArray(320)
        val wav = VoiceAudioRecorder.encodePcm16ToWav(pcm)
        assertEquals(364, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))

        val sampleResp = """
            {
              "candidates": [{
                "content": {
                  "role": "model",
                  "parts": [
                    {"text": "Internal thinking that must not be spoken", "thought": true},
                    {"text": "Listo, puse el clima a 20 grados."},
                    {"functionCall": {"name": "set_climate", "args": {"ac_on": true, "temp_c": 20}}},
                    {"functionCall": {"name": "control_sunshade", "args": {"action": "close"}}}
                  ]
                }
              }]
            }
        """.trimIndent()
        val parsed = GeminiVoiceClient.parseGenerateContentResponse(sampleResp)
        assertEquals("Listo, puse el clima a 20 grados.", parsed.text)
        assertEquals(2, parsed.toolCalls.size)
        assertEquals("set_climate", parsed.toolCalls[0].name)
        assertEquals("20", parsed.toolCalls[0].args["temp_c"])
        assertEquals("control_sunshade", parsed.toolCalls[1].name)
        assertEquals("close", parsed.toolCalls[1].args["action"])

        assertEquals(VoiceAssistantConfig.DEFAULT_MODEL, VoiceAssistantConfig.normalizeModelName("gemini-2.5-flash"))
        assertEquals(VoiceAssistantConfig.DEFAULT_MODEL, VoiceAssistantConfig.normalizeModelName("models/gemini-2.5-flash"))
        assertEquals("gemini-3.5-flash", VoiceAssistantConfig.normalizeModelName("models/gemini-3.5-flash"))

        val scrubbed = DevBridgeManager.scrubSensitiveLine("x-goog-api-key: AIzaSyTestKey1234567890abcdefXYZ")
        assertFalse(scrubbed.contains("AIza"))
        assertTrue(scrubbed.contains("<REDACTED"))
    }

    @Test
    fun adaptiveVadRaisesThresholdsWithAmbientNoiseAndMatchesFrequentPlaces() {
        val (quietStart, quietKeep) = VoiceAudioRecorder.adaptiveThresholds(120.0)
        val (cabinStart, cabinKeep) = VoiceAudioRecorder.adaptiveThresholds(600.0)
        assertTrue(quietStart > quietKeep)
        assertTrue(cabinStart > quietStart)
        assertTrue(cabinStart > cabinKeep)

        val places = listOf(
            com.openzeekr.app.energy.DiscoveredPlace("zone:casa suiza", "Casa Suiza", 19.4, -99.1, 12, true),
            com.openzeekr.app.energy.DiscoveredPlace("gps:19.500,-99.200", "Casa Yeimi", 19.5, -99.2, 5, false),
            com.openzeekr.app.energy.DiscoveredPlace("gps:19.300,-99.150", "Oficina Santa Fe", 19.3, -99.15, 8, false),
        )
        assertEquals("Casa Yeimi", VoiceToolExecutor.matchSavedPlace("casa yeimi", places)?.label)
        assertEquals("Casa Yeimi", VoiceToolExecutor.matchSavedPlace("la casa de yeimí", places)?.label)
        assertEquals("Casa Suiza", VoiceToolExecutor.matchSavedPlace("Casa Suiza", places)?.label)
        assertEquals("Oficina Santa Fe", VoiceToolExecutor.matchSavedPlace("oficina", places)?.label)
        assertNull(VoiceToolExecutor.matchSavedPlace("Playa del Carmen", places))
    }

    @Test
    fun headlightsOffBlockedWhileDrivingAndDriveProfilesRoundTripCleanly() {
        assertEquals(
            VoiceSafetyPolicy.ActionKey.HEADLIGHTS_OFF,
            VoiceSafetyPolicy.classifyToolCall("control_headlights", mapOf("mode" to "off")),
        )
        assertEquals(
            VoiceSafetyPolicy.ActionKey.SAFE_OR_CLOSE,
            VoiceSafetyPolicy.classifyToolCall("control_headlights", mapOf("mode" to "auto")),
        )

        val parked = VoiceSafetyPolicy.VehicleSafetyContext(atCar = true, gear = "P", speedKmh = 0f, confirmTrunkWhenParked = true)
        val driveStopped = parked.copy(gear = "D", speedKmh = 0f)
        val driveMoving = parked.copy(gear = "D", speedKmh = 35f)
        assertEquals(VoiceSafetyPolicy.DecisionKind.ALLOW, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.HEADLIGHTS_OFF, parked).kind)
        assertEquals(VoiceSafetyPolicy.DecisionKind.BLOCK, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.HEADLIGHTS_OFF, driveStopped).kind)
        assertEquals(VoiceSafetyPolicy.DecisionKind.BLOCK, VoiceSafetyPolicy.evaluate(VoiceSafetyPolicy.ActionKey.HEADLIGHTS_OFF, driveMoving).kind)

        val builtIn = com.openzeekr.app.carbridge.DriveProfilesConfig.BUILT_IN
        assertEquals("comfort", builtIn.defaultProfile.accel)
        assertEquals("standard", builtIn.defaultProfile.steer)
        assertEquals("standard", builtIn.defaultProfile.damp)
        assertEquals("standard", builtIn.defaultProfile.brake)
        assertEquals("sport", builtIn.sportProfile.accel)
        assertEquals("comfort", builtIn.comfortProfile.damp)

        val custom = builtIn.copy(
            defaultProfile = builtIn.defaultProfile.copy(steer = "sport", damp = "comfort"),
        )
        val parsed = com.openzeekr.app.carbridge.DriveProfilesConfig.fromJson(custom.toJson())
        assertEquals(custom, parsed)

        val helloEvent = com.openzeekr.app.carbridge.CarBtEventService.parseEventLine("""{"event":"hello","tsSec":1798258000}""")
        assertEquals("hello", helloEvent?.name)
        val declJson = GeminiVoiceClient.buildToolDeclarations().toString()
        assertFalse(declJson.contains("test_rear_shade"))

        val okOutcome = listOf(GeminiVoiceClient.ToolOutcome("control_doors", true, "close driver door · Done (BT)"))
        assertEquals("Listo.", GeminiVoiceClient.fallbackOutcomeReply(okOutcome, preferSpanish = true))
        assertEquals("Done.", GeminiVoiceClient.fallbackOutcomeReply(okOutcome, preferSpanish = false))
        val errOutcome = listOf(GeminiVoiceClient.ToolOutcome("control_doors", false, "offline"))
        assertTrue(GeminiVoiceClient.fallbackOutcomeReply(errOutcome, preferSpanish = true).contains("No se pudo"))
    }
}
