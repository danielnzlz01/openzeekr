package com.openzeekr.app.carlogs

import com.openzeekr.app.sentryntfy.SentryNtfyClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLogsStoreTest {

    @Test
    fun parseSyncPayloadAndMerge_preservesReceiptOverridesAndComputesTariffs() {
        val raw = """
            {
              "latestTripId": 3,
              "latestChargeId": 2,
              "trips": [
                {"id": 3, "startSec": 1733500000, "endSec": 1733501800, "distKm": 20.0, "startSoc": 80, "endSoc": 76, "startRangeKm": 400, "endRangeKm": 380, "avgSpeedKmh": 40.0, "maxSpeedKmh": 85, "regenPct": 28, "avgOutC": 21.5, "startZone": "Home", "endZone": "Work"}
              ],
              "charges": [
                {"id": 1, "startSec": 1733505000, "endSec": 1733508600, "startSoc": 30, "endSoc": 80, "startRangeKm": 150, "endRangeKm": 400, "startBattC": 22.0, "peakBattC": 36.0, "zoneName": "Home"},
                {"id": 2, "startSec": 1733510000, "endSec": 1733511800, "startSoc": 40, "endSoc": 70, "startRangeKm": 200, "endRangeKm": 350, "startBattC": 25.0, "peakBattC": 42.0, "zoneName": ""}
              ]
            }
        """.trimIndent()

        val delta = CarLogsStore.parseSyncPayloadJson(raw)
        assertNotNull(delta)
        assertEquals(1, delta!!.trips.size)
        assertEquals(2, delta.charges.size)
        assertEquals(3L, delta.latestTripId)
        assertEquals(2L, delta.latestChargeId)

        // Efficiency check: 4% of 100 kWh = 4 kWh over 20 km = 200 Wh/km
        val trip = delta.trips[0]
        assertEquals(200, trip.whPerKm(100.0))
        assertEquals(30, trip.durationMin)

        // Tariff check: Home 50 kWh * 3.50 = 175.00 MXN; Public 30 kWh * 8.50 = 255.00 MXN
        val tariffs = TariffConfig(currency = "MXN", batteryCapacityKwh = 100.0, homeRatePerKwh = 3.50, publicRatePerKwh = 8.50, homeZoneName = "Home")
        val homeCharge = delta.charges.first { it.id == 1L }
        val pubCharge = delta.charges.first { it.id == 2L }
        assertTrue(homeCharge.isHomeCharge("Home"))
        assertEquals(175.0, homeCharge.effectiveCost(tariffs), 0.01)
        assertEquals(255.0, pubCharge.effectiveCost(tariffs), 0.01)

        // Receipt override on public charge survives re-sync merge!
        val edited = pubCharge.copy(paidCost = 290.0, exactKwh = 31.5, chargerName = "VEMO DC", note = "Santa Fe")
        val (mergedCharges, added) = CarLogsStore.mergeCharges(listOf(edited), listOf(pubCharge, homeCharge))
        assertEquals(1, added)
        val afterPub = mergedCharges.first { it.id == 2L }
        assertEquals(290.0, afterPub.effectiveCost(tariffs), 0.01)
        assertEquals(31.5, afterPub.effectiveKwh(100.0), 0.01)
        assertEquals("VEMO DC", afterPub.chargerName)

        // Monthly summary & CSV export
        val state = CarLogsState(trips = delta.trips, charges = mergedCharges, tariffs = tariffs)
        val summary = state.monthlySummary(nowMs = 1733515000L * 1000L)
        assertEquals(81.5, summary.totalChargedKwh, 0.01)
        assertEquals(465.0, summary.totalChargeCost, 0.01)
        assertEquals(1, summary.homeSessions)
        assertEquals(1, summary.publicSessions)
        assertEquals(20.0, summary.totalTripKm, 0.01)
        assertEquals(200, summary.avgWhPerKm)

        val csv = CarLogsStore.buildCsv(state)
        assertTrue(csv.contains("VEMO DC"))
        assertTrue(csv.contains("Home,Work"))

        // Silent reply tag check
        val msg = SentryNtfyClient.RawNtfyMessage(
            id = "m_logs", timeSec = 100L, title = "Logs", message = raw,
            tags = listOf("car", "logs", "sync", "req_r1", "ok"),
            attachmentUrl = null, attachmentBytes = null,
        )
        assertTrue(msg.isLogsSyncReply)
        assertTrue(msg.isSilentControlReply)
    }

    @Test
    fun sanitizeStaleSameZoneTrips_clearsIdenticalStartEndZonesOnly() {
        val polluted = TripLogEntry(
            id = 1L, startSec = 1000L, endSec = 3900L, distKm = 48.0,
            startSoc = 61, endSoc = 51, startRangeKm = 300, endRangeKm = 250,
            avgSpeedKmh = 58.0, maxSpeedKmh = 154, regenPct = 41,
            startZone = "Casa Suiza", endZone = "Casa Suiza",
        )
        val valid = TripLogEntry(
            id = 2L, startSec = 5000L, endSec = 6000L, distKm = 10.0,
            startSoc = 80, endSoc = 78, startRangeKm = 400, endRangeKm = 390,
            avgSpeedKmh = 40.0, maxSpeedKmh = 70, regenPct = 35,
            startZone = "Casa Suiza", endZone = "Work",
        )
        val cleaned = CarLogsStore.sanitizeStaleSameZoneTrips(listOf(polluted, valid))
        assertEquals("", cleaned[0].startZone)
        assertEquals("", cleaned[0].endZone)
        assertEquals("Casa Suiza", cleaned[1].startZone)
        assertEquals("Work", cleaned[1].endZone)
    }

    @Test
    fun tripModeSplitAndHvacBadgesFormatMixedTripsCleanly() {
        assertEquals("Comfort", formatTripDriveModeBadge("comfort", 0, 0))
        assertEquals("Comfort (35% Sport)", formatTripDriveModeBadge("comfort", 35, 0))
        assertEquals("Comfort (40% Standard)", formatTripDriveModeBadge("comfort", 0, 40))
        assertEquals("Comfort (25% Sport · 20% Std)", formatTripDriveModeBadge("comfort", 25, 20))
        assertEquals("Sport (65%)", formatTripDriveModeBadge("sport", 65, 0))
        assertEquals("Sport", formatTripDriveModeBadge("sport", 98, 0))
        assertEquals("Standard (20% Sport)", formatTripDriveModeBadge("standard", 20, 60))
        assertEquals(null, formatTripDriveModeBadge("", 0, 0))

        assertEquals(null, formatTripHvacBadge(null))
        assertEquals("AC Off", formatTripHvacBadge(0))
        assertEquals("AC Off", formatTripHvacBadge(4))
        assertEquals("AC 45%", formatTripHvacBadge(45))
        assertEquals("AC", formatTripHvacBadge(96))
        assertEquals("AC", formatTripHvacBadge(100))
    }
}
