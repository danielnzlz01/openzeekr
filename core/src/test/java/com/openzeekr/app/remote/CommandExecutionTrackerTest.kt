package com.openzeekr.app.remote

import com.openzeekr.app.net.model.InboxMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandExecutionTrackerTest {

    @Test
    fun `spanish english and chinese operation records match exact part and action`() {
        val sentAt = 1_733_000_000_000L

        val spanishOpen = InboxMessage(
            id = "m1",
            title = "Registro de operaciones",
            body = "Registro de operaciones: se abrió el parasol",
            category = "VEHICLE",
            redirectUrl = null,
            imageUrl = null,
            timeMs = sentAt + 8_000L,
            read = false,
        )
        assertTrue(
            CommandExecutionTracker.matchesOperationRecord(
                group = CommandExecutionTracker.TargetGroup.SUNSHADE,
                polarity = CommandExecutionTracker.ActionPolarity.OPEN_OR_ON,
                expectedOpId = null,
                sentAtMs = sentAt,
                msg = spanishOpen,
            ),
        )
        // Wrong polarity (close vs open) must NOT match
        assertFalse(
            CommandExecutionTracker.matchesOperationRecord(
                group = CommandExecutionTracker.TargetGroup.SUNSHADE,
                polarity = CommandExecutionTracker.ActionPolarity.CLOSE_OR_OFF,
                expectedOpId = null,
                sentAtMs = sentAt,
                msg = spanishOpen,
            ),
        )
        // Wrong part (sunroof vs sunshade) must NOT match
        assertFalse(
            CommandExecutionTracker.matchesOperationRecord(
                group = CommandExecutionTracker.TargetGroup.SUNROOF,
                polarity = CommandExecutionTracker.ActionPolarity.OPEN_OR_ON,
                expectedOpId = null,
                sentAtMs = sentAt,
                msg = spanishOpen,
            ),
        )

        // Older message from before we sent the command must NOT match
        val staleRecord = spanishOpen.copy(timeMs = sentAt - 60_000L)
        assertFalse(
            CommandExecutionTracker.matchesOperationRecord(
                group = CommandExecutionTracker.TargetGroup.SUNSHADE,
                polarity = CommandExecutionTracker.ActionPolarity.OPEN_OR_ON,
                expectedOpId = null,
                sentAtMs = sentAt,
                msg = staleRecord,
            ),
        )

        // Explicit failure operation record must NOT count as confirmed
        val failedRecord = spanishOpen.copy(body = "Registro de operaciones: falló al abrir el parasol")
        assertFalse(
            CommandExecutionTracker.matchesOperationRecord(
                group = CommandExecutionTracker.TargetGroup.SUNSHADE,
                polarity = CommandExecutionTracker.ActionPolarity.OPEN_OR_ON,
                expectedOpId = null,
                sentAtMs = sentAt,
                msg = failedRecord,
            ),
        )

        // Structured operationId match
        val opIdPush = InboxMessage(
            id = "m2",
            title = "Zeekr",
            body = "",
            category = "TRS",
            redirectUrl = null,
            imageUrl = null,
            timeMs = sentAt + 3_000L,
            read = false,
        )
        assertTrue(
            CommandExecutionTracker.matchesOperationRecord(
                group = CommandExecutionTracker.TargetGroup.WINDOWS,
                polarity = CommandExecutionTracker.ActionPolarity.VENT,
                expectedOpId = "op_998877",
                sentAtMs = sentAt,
                msg = opIdPush,
                rawData = mapOf("operationId" to "op_998877", "status" to "SUCCESS"),
            ),
        )
    }

    @Test
    fun `before and after telemetry pinpoints P to D shift moving and offline states`() {
        val t0 = 1_733_000_000_000L
        val parkedBefore = CommandExecutionTracker.TelemetrySnapshot(
            capturedAtMs = t0,
            statusUpdateTimeMs = t0 - 5_000L,
            speedKmh = 0,
            epbStatus = "1",
            engineStatus = "engine-off",
            usageMode = "1",
            centralLockStatus = "0",
            btConnected = true,
        )

        // Case 1: Shifted out of Park & started rolling mid-command
        val rollingAfter = parkedBefore.copy(
            capturedAtMs = t0 + 90_000L,
            statusUpdateTimeMs = t0 + 88_000L,
            speedKmh = 28,
            epbStatus = "0",
            engineStatus = "running",
            usageMode = "DRIVING",
        )
        val diagMovingMid = CommandExecutionTracker.diagnoseTimeoutFailure(parkedBefore, rollingAfter)
        assertTrue(diagMovingMid.reason.contains("started moving mid-command"))
        assertFalse(diagMovingMid.isTransient)

        // Case 2: EPB released (shifted P -> D) while still at 0 km/h
        val epbReleasedAfter = parkedBefore.copy(
            capturedAtMs = t0 + 90_000L,
            statusUpdateTimeMs = t0 + 88_000L,
            speedKmh = 0,
            epbStatus = "0",
            engineStatus = "running",
        )
        val diagPtoD = CommandExecutionTracker.diagnoseTimeoutFailure(parkedBefore, epbReleasedAfter)
        assertTrue(diagPtoD.reason.contains("shifted out of Park mid-command"))
        assertTrue(diagPtoD.isTransient)

        // Case 3: Already moving when command was sent
        val movingAtSend = parkedBefore.copy(speedKmh = 45, epbStatus = "0", engineStatus = "running")
        val diagAlreadyMoving = CommandExecutionTracker.diagnoseTimeoutFailure(movingAtSend, movingAtSend)
        assertEquals("Car was moving (45 km/h)", diagAlreadyMoving.reason)
        assertFalse(diagAlreadyMoving.isTransient)

        // Case 4: Car offline / stale status
        val staleAfter = parkedBefore.copy(
            capturedAtMs = t0 + 90_000L,
            statusUpdateTimeMs = t0 - 25 * 60_000L,
        )
        val diagStale = CommandExecutionTracker.diagnoseTimeoutFailure(parkedBefore, staleAfter)
        assertTrue(diagStale.reason.contains("Car offline"))
        assertTrue(diagStale.isTransient)
    }
}
