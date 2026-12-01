package com.openzeekr.app.widget

import com.openzeekr.app.autosunshade.AutoSunshadeStore
import com.openzeekr.app.autosunshade.CloudySkyClient
import com.openzeekr.app.autosunshade.SolarCalculator
import com.openzeekr.app.autosunshade.TriggerSource
import com.openzeekr.app.sentryntfy.SentryGalleryExporter
import com.openzeekr.app.sentryntfy.SentryNtfyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class OpenZeekrV03014Test {

    @Test
    fun galleryExporterBuildsDescriptiveFilenames() {
        val alert = SentryNtfyEvent(
            id = "evt_9876",
            timeSec = 1_796_126_400L, // 2026-12-01 12:00:00 UTC
            title = "Sentry",
            message = "Motion",
            isAlarm = false,
            isManualSnapshot = false,
        )
        assertEquals(
            "Sentry_20261201_120000_alert_9876.jpg",
            SentryGalleryExporter.buildDisplayName(alert, ZoneOffset.UTC),
        )

        val alarm = alert.copy(id = "alm_1234", isAlarm = true)
        assertEquals(
            "Sentry_20261201_120000_ALARM_1234.jpg",
            SentryGalleryExporter.buildDisplayName(alarm, ZoneOffset.UTC),
        )

        val snap = alert.copy(
            id = "snp_ab12",
            isManualSnapshot = true,
            viewWire = "front",
            qualityWire = "high",
        )
        assertEquals(
            "Snap_20261201_120000_front_high_ab12.jpg",
            SentryGalleryExporter.buildDisplayName(snap, ZoneOffset.UTC),
        )
    }

    @Test
    fun cloudySkyParsesMetNorwayFallbackJson() {
        val raw = """
            {
              "properties": {
                "timeseries": [
                  {
                    "data": {
                      "instant": {
                        "details": {
                          "cloud_area_fraction": 92.4
                        }
                      },
                      "next_1_hours": {
                        "summary": {
                          "symbol_code": "heavyrain"
                        }
                      }
                    }
                  }
                ]
              }
            }
        """.trimIndent()
        val snap = CloudySkyClient.parseMetNorwaySnapshot(raw)
        assertNotNull(snap)
        assertEquals(92, snap!!.cloudCoverPct)
        assertEquals(61, snap.weatherCode)
        assertEquals(CloudySkyClient.SOURCE_MET_NORWAY, snap.source)
        assertTrue(CloudySkyClient.isSkyCloudyForOpen(snap, 85))
    }

    @Test
    fun endingNightKeyAndParkedSunriseRespectNightTrip() {
        assertEquals(
            "2026-12-01:SUNSET",
            AutoSunshadeStore.endingNightOpenPeriodKey("2026-12-02:SUNRISE"),
        )
        assertNull(AutoSunshadeStore.endingNightOpenPeriodKey("2026-12-01:SUNSET"))

        // No night trip -> skip parked & locked sunrise (0 wakeups)
        assertTrue(
            AutoSunshadeStore.shouldSkipParkedLockedSunrise(
                trigger = TriggerSource.SOLAR_ALARM,
                effectiveAction = SolarCalculator.SunshadeAction.CLOSE,
                isCarBtConnected = false,
                centralLockingStatus = "1",
                openedByNightTrip = false,
            ),
        )

        // Night trip DID open the shade -> do NOT skip parked & locked sunrise!
        assertFalse(
            AutoSunshadeStore.shouldSkipParkedLockedSunrise(
                trigger = TriggerSource.SOLAR_ALARM,
                effectiveAction = SolarCalculator.SunshadeAction.CLOSE,
                isCarBtConnected = false,
                centralLockingStatus = "1",
                openedByNightTrip = true,
            ),
        )
    }

    @Test
    fun widgetConfirmGuardProtectsBothOnAndOffFromPocketBumps() {
        val action = WidgetConfirmGuard.GuardedAction.VALET
        val t0 = 10_000L

        // Tap #1 when OFF -> arms turningOn = true
        val first = WidgetConfirmGuard.evaluateTap(null, action, currentlyActive = false, nowMs = t0)
        assertEquals(WidgetConfirmGuard.TapOutcome.Armed(turningOn = true), first)

        val pending = WidgetConfirmGuard.PendingConfirmation(
            action = action,
            turningOn = true,
            armedAtMs = t0,
            expiresAtMs = t0 + WidgetConfirmGuard.ARM_WINDOW_MS,
        )

        // Rapid pocket mash (< 350 ms) -> debounced
        assertEquals(
            WidgetConfirmGuard.TapOutcome.Debounced,
            WidgetConfirmGuard.evaluateTap(pending, action, currentlyActive = false, nowMs = t0 + 150L),
        )

        // Intentional Tap #2 (after 350 ms, within 12 s) -> confirmed!
        assertEquals(
            WidgetConfirmGuard.TapOutcome.Confirmed(turningOn = true),
            WidgetConfirmGuard.evaluateTap(pending, action, currentlyActive = false, nowMs = t0 + 1_200L),
        )

        // Expired after 12 s -> re-arms instead of firing!
        assertEquals(
            WidgetConfirmGuard.TapOutcome.Armed(turningOn = false),
            WidgetConfirmGuard.evaluateTap(pending, action, currentlyActive = true, nowMs = t0 + 13_000L),
        )
    }
}
