package com.openzeekr.app.parkeddrain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class ParkedDrainTest {

    @Test fun finalizeRecordsValidParkAndComputesRatesAndKwh() {
        val startMs = 1_700_000_000_000L
        val endMs = startMs + 4 * 3_600_000L // 4 hours
        val active = ActiveParkSession(
            startTimeMs = startMs,
            startSocPct = 80.0,
            startRangeKm = 400.0,
            startExteriorTempC = 24.0,
            startOdometerKm = 12_500,
            zoneLabel = "Public",
            sentryArmed = true,
            overheatTriggered = false,
        )

        val outcome = ParkedDrainStore.finalizeSession(
            active = active,
            endTimeMs = endMs,
            endSocPct = 76.0,
            endRangeKm = 382.0,
            endExteriorTempC = 20.0,
            endOdometerKm = 12_500,
        )
        assertTrue(outcome is FinalizeParkOutcome.Recorded)
        val rec = (outcome as FinalizeParkOutcome.Recorded).session
        assertEquals(4.0, rec.drainSocPct, 0.001)
        assertEquals(1.0, rec.drainPctPerHour, 0.001)
        assertEquals(24.0, rec.drainPctPerDay, 0.001)
        assertEquals(18.0, rec.drainRangeKm!!, 0.001)
        assertEquals(22.0, rec.avgExteriorTempC!!, 0.001)
        assertEquals(3.0, rec.estimatedKwh(75), 0.001)
        assertTrue(rec.sentryArmed)
        assertFalse(rec.overheatTriggered)
    }

    @Test fun finalizeExcludesBriefStopsChargingAndOdometerDriveAway() {
        val startMs = 1_700_000_000_000L
        val base = ActiveParkSession(
            startTimeMs = startMs,
            startSocPct = 70.0,
            startOdometerKm = 5_000,
        )

        // 1. Short stop (10 min < 15 min) -> discarded
        assertEquals(
            FinalizeParkOutcome.DiscardTooShort,
            ParkedDrainStore.finalizeSession(
                active = base,
                endTimeMs = startMs + 10 * 60_000L,
                endSocPct = 70.0,
                endRangeKm = null,
                endExteriorTempC = null,
                endOdometerKm = 5_000,
            ),
        )

        // 2. Charging occurred (SOC rose or wasCharged flag set) -> excluded
        assertEquals(
            FinalizeParkOutcome.DiscardCharged,
            ParkedDrainStore.finalizeSession(
                active = base,
                endTimeMs = startMs + 2 * 3_600_000L,
                endSocPct = 85.0,
                endRangeKm = null,
                endExteriorTempC = null,
                endOdometerKm = 5_000,
            ),
        )
        assertEquals(
            FinalizeParkOutcome.DiscardCharged,
            ParkedDrainStore.finalizeSession(
                active = base.copy(wasCharged = true),
                endTimeMs = startMs + 2 * 3_600_000L,
                endSocPct = 70.0,
                endRangeKm = null,
                endExteriorTempC = null,
                endOdometerKm = 5_000,
            ),
        )

        // 3. Odometer jumped > 2 km (missed reconnect & drove away) -> excluded
        assertEquals(
            FinalizeParkOutcome.DiscardDroveAway,
            ParkedDrainStore.finalizeSession(
                active = base,
                endTimeMs = startMs + 2 * 3_600_000L,
                endSocPct = 62.0,
                endRangeKm = null,
                endExteriorTempC = null,
                endOdometerKm = 5_018,
            ),
        )
    }

    @Test fun computeStatsProducesDurationWeightedSentryOnVsOffComparison() {
        val t0 = 1_700_000_000_000L
        val sessions = listOf(
            // Sentry ON: 2h lost 2% + 6h lost 6% -> weighted avg 1.0%/h (24%/day)
            ParkedDrainSession(1L, t0, t0 + 2 * 3_600_000L, 80.0, 78.0, sentryArmed = true),
            ParkedDrainSession(2L, t0, t0 + 6 * 3_600_000L, 78.0, 72.0, sentryArmed = true),
            // Sentry OFF: 10h lost 1% -> 0.1%/h (2.4%/day)
            ParkedDrainSession(3L, t0, t0 + 10 * 3_600_000L, 72.0, 71.0, sentryArmed = false),
            // Short 20 min stop (< 30 min stats minimum) should NOT skew Sentry OFF average!
            ParkedDrainSession(4L, t0, t0 + 20 * 60_000L, 71.0, 70.0, sentryArmed = false),
        )

        val stats = ParkedDrainStore.computeStats(sessions, batteryCapacityKwh = 75)
        assertEquals(4, stats.totalSessions)
        assertEquals(2, stats.sentryOnCount)
        assertEquals(1.0, stats.sentryOnAvgPctPerHour!!, 0.001)
        assertEquals(24.0, stats.sentryOnAvgPctPerDay!!, 0.001)
        assertEquals(1, stats.sentryOffCount)
        assertEquals(0.1, stats.sentryOffAvgPctPerHour!!, 0.001)
        assertEquals(2.4, stats.sentryOffAvgPctPerDay!!, 0.001)
    }

    @Test fun highDrainAlertGuardsAgainstOnePercentBmsJitterAndCharging() {
        // 1% drop over 20 min (naive 3%/h) -> MUST NOT alert (< 1h and < 2% drop)
        assertNull(
            ParkedDrainStore.evaluateHighDrainAlert(
                startSocPct = 70.0,
                currentSocPct = 69.0,
                durationMs = 20 * 60_000L,
                wasCharged = false,
                alreadyAlerted = false,
                sentryArmed = true,
                thresholdPctPerHour = 2.0,
            ),
        )

        // 1% drop over 1h -> MUST NOT alert (< 2% min drop)
        assertNull(
            ParkedDrainStore.evaluateHighDrainAlert(
                startSocPct = 70.0,
                currentSocPct = 69.0,
                durationMs = 60 * 60_000L,
                wasCharged = false,
                alreadyAlerted = false,
                sentryArmed = true,
                thresholdPctPerHour = 0.5,
            ),
        )

        // 5% drop over 2h (2.5%/h >= 2.0%/h) -> alerts!
        val alert = ParkedDrainStore.evaluateHighDrainAlert(
            startSocPct = 70.0,
            currentSocPct = 65.0,
            durationMs = 2 * 3_600_000L,
            wasCharged = false,
            alreadyAlerted = false,
            sentryArmed = true,
            thresholdPctPerHour = 2.0,
        )
        assertNotNull(alert)
        assertEquals(5.0, alert!!.drainSocPct, 0.001)
        assertEquals(2.5, alert.ratePctPerHour, 0.001)

        // Already alerted or charging -> suppressed
        assertNull(
            ParkedDrainStore.evaluateHighDrainAlert(
                startSocPct = 70.0,
                currentSocPct = 65.0,
                durationMs = 2 * 3_600_000L,
                wasCharged = false,
                alreadyAlerted = true,
                sentryArmed = true,
                thresholdPctPerHour = 2.0,
            ),
        )
        assertNull(
            ParkedDrainStore.evaluateHighDrainAlert(
                startSocPct = 70.0,
                currentSocPct = 65.0,
                durationMs = 2 * 3_600_000L,
                wasCharged = true,
                alreadyAlerted = false,
                sentryArmed = true,
                thresholdPctPerHour = 2.0,
            ),
        )
    }

    @Test fun manualJsonCodecAndCsvExportRoundTripCleanly() {
        val active = ActiveParkSession(
            startTimeMs = 1_700_000_000_000L,
            startSocPct = 82.0,
            startRangeKm = 410.0,
            startExteriorTempC = 27.5,
            startInteriorTempC = 33.0,
            startOdometerKm = 9_800,
            lastUpdateTimeMs = 1_700_003_600_000L,
            lastSocPct = 81.0,
            lastRangeKm = 405.0,
            lastExteriorTempC = 26.0,
            lastOdometerKm = 9_800,
            zoneLabel = "Home",
            sentryArmed = false,
            overheatTriggered = true,
            wasCharged = false,
            highDrainAlerted = false,
        )
        val decodedActive = ParkedDrainStore.decodeActive(ParkedDrainStore.encodeActive(active))
        assertEquals(active, decodedActive)

        val history = listOf(
            ParkedDrainSession(
                id = 1_700_000_000_000L,
                startTimeMs = 1_700_000_000_000L,
                endTimeMs = 1_700_014_400_000L,
                startSocPct = 82.0,
                endSocPct = 79.0,
                startRangeKm = 410.0,
                endRangeKm = 395.0,
                avgExteriorTempC = 25.0,
                zoneLabel = "Work, Lot A",
                sentryArmed = true,
                overheatTriggered = true,
            ),
        )
        val decodedHistory = ParkedDrainStore.decodeHistory(ParkedDrainStore.encodeHistory(history))
        assertEquals(history, decodedHistory)

        val csv = ParkedDrainStore.buildCsv(history, batteryCapacityKwh = 75, zone = ZoneOffset.UTC)
        assertTrue(csv.contains("start_time,end_time,duration_min"))
        assertTrue(csv.contains("240,82.0,79.0,3.0,0.75,18.0,2.25,15.0,on,true,\"Work, Lot A\",25.0"))
        assertEquals("2h 15m", ParkedDrainStore.formatDuration((2 * 60 + 15) * 60_000L))
        assertEquals("1d 3h", ParkedDrainStore.formatDuration(27 * 3_600_000L))
    }

    @Test fun briefSentryToggleAndMixedSessionsDoNotPolluteSentryOnStats() {
        val t0 = 1_700_000_000_000L
        // Scenario 1: Parked 2h with Sentry OFF, turned ON for 4 min, then turned OFF -> MUST classify as Sentry OFF!
        val brief = ActiveParkSession(
            startTimeMs = t0,
            startSocPct = 61.0,
            sentryArmed = false,
            sentryCurrentlyArmed = false,
            sentryStateSinceMs = t0,
        )
            .withSentryState(true, t0 + 30 * 60_000L)
            .withSentryState(false, t0 + 34 * 60_000L)
        assertEquals(false, brief.sentryCurrentlyArmed)
        val briefOut = ParkedDrainStore.finalizeSession(
            active = brief,
            endTimeMs = t0 + 120 * 60_000L,
            endSocPct = 61.0,
            endRangeKm = null,
            endExteriorTempC = null,
            endOdometerKm = null,
        ) as FinalizeParkOutcome.Recorded
        assertEquals(ParkedDrainSession.SENTRY_MODE_OFF, briefOut.session.sentryMode)
        assertEquals(false, briefOut.session.sentryArmed)

        // Scenario 2: Parked 100 min, Sentry ON for 30 min (30%) -> Mixed, excluded from BOTH averages!
        val mixed = ActiveParkSession(
            startTimeMs = t0,
            startSocPct = 70.0,
            sentryArmed = false,
            sentryCurrentlyArmed = false,
            sentryStateSinceMs = t0,
        )
            .withSentryState(true, t0 + 10 * 60_000L)
            .withSentryState(false, t0 + 40 * 60_000L)
        val mixedOut = ParkedDrainStore.finalizeSession(
            active = mixed,
            endTimeMs = t0 + 100 * 60_000L,
            endSocPct = 69.0,
            endRangeKm = null,
            endExteriorTempC = null,
            endOdometerKm = null,
        ) as FinalizeParkOutcome.Recorded
        assertEquals(ParkedDrainSession.SENTRY_MODE_MIXED, mixedOut.session.sentryMode)
        assertEquals(30 * 60_000L, mixedOut.session.sentryArmedDurationMs)

        // Scenario 3: Legacy 0% Sentry ON cleanup migration reclassifies polluted 0% row to mixed
        val legacyZero = ParkedDrainSession(
            id = 1L,
            startTimeMs = t0,
            endTimeMs = t0 + 102 * 60_000L,
            startSocPct = 61.0,
            endSocPct = 61.0,
            sentryArmed = true,
        )
        val validSentry = ParkedDrainSession(
            id = 2L,
            startTimeMs = t0 + 200_000L,
            endTimeMs = t0 + 200_000L + 120 * 60_000L,
            startSocPct = 80.0,
            endSocPct = 79.0,
            sentryArmed = true,
        )
        val migrated = ParkedDrainStore.migrateLegacyZeroDrainSentryOn(listOf(legacyZero, validSentry))
        assertEquals(ParkedDrainSession.SENTRY_MODE_MIXED, migrated[0].sentryMode)
        assertEquals(ParkedDrainSession.SENTRY_MODE_ON, migrated[1].sentryMode)

        val stats = ParkedDrainStore.computeStats(migrated + mixedOut.session + briefOut.session, batteryCapacityKwh = 75)
        assertEquals(1, stats.sentryOnCount)
        assertEquals(0.5, stats.sentryOnAvgPctPerHour!!, 0.001)
        assertEquals(1, stats.sentryOffCount)
        assertEquals(0.0, stats.sentryOffAvgPctPerHour!!, 0.001)
    }
}
