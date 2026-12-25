package com.openzeekr.app.parkgate

import com.openzeekr.app.carbridge.CarLiveStatus
import com.openzeekr.app.carbridge.CarRemoteActions
import com.openzeekr.app.carbridge.TelemetryMerger
import com.openzeekr.app.carlogs.CarLogsStore
import com.openzeekr.app.carlogs.TripLogEntry
import com.openzeekr.app.config.GeoZone
import com.openzeekr.app.net.model.BasicVehicleStatusVo
import com.openzeekr.app.net.model.JourneyTrip
import com.openzeekr.app.net.model.VehicleStatusBean
import com.openzeekr.app.sentryntfy.ManualSnapshotStatus
import com.openzeekr.app.sentryntfy.SentryNtfyWorker
import com.openzeekr.app.sentryntfy.SnapshotQuality
import com.openzeekr.app.sentryntfy.SnapshotView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudFallbackTest {

    private fun parkedSnap(
        odo: Double = 10_000.0,
        locked: Boolean = true,
        openPart: String? = null,
    ) = CarParkSnapshot(
        speedKmh = 0,
        engineOn = false,
        inUse = false,
        odometerKm = odo,
        locked = locked,
        openPart = openPart,
        carLat = 19.4326,
        carLon = -99.1332,
    )

    private fun drivingSnap(odo: Double = 10_005.0, speed: Int = 52) = CarParkSnapshot(
        speedKmh = speed,
        engineOn = true,
        inUse = true,
        odometerKm = odo,
        locked = false,
        openPart = null,
        carLat = 19.4400,
        carLon = -99.1400,
    )

    @Test
    fun remoteObserver_firstPollSeedsSilently_thenDriveToLockedParkArmsOnce() {
        val t0 = 1_700_000_000_000L
        val seed = CloudRemoteParkObserver.evaluateTransition(
            prev = CloudRemoteParkObserver.PersistedState(),
            snap = parkedSnap(odo = 10_000.0, locked = true),
            parkTimeMs = t0 - 3_600_000L,
            nowMs = t0,
            phoneBtConnected = false,
        )
        assertEquals(CloudRemoteParkObserver.TransitionAction.None, seed.action)

        // Remote driver starts driving (without owner's phone BT)
        val t1 = t0 + 15 * 60_000L
        val driving = CloudRemoteParkObserver.evaluateTransition(
            prev = seed.nextState,
            snap = drivingSnap(odo = 10_004.0, speed = 45),
            parkTimeMs = t0 - 3_600_000L,
            nowMs = t1,
            phoneBtConnected = false,
        )
        assertEquals(CloudRemoteParkObserver.TransitionAction.TrackActiveRemoteDrive(notifyStarted = true), driving.action)
        assertTrue(driving.nextState.wasDriving)
        assertTrue(driving.nextState.notifiedRemoteDrive)

        // Second 3-min check during the same drive -> tracks without duplicating the notification
        val stillDriving = CloudRemoteParkObserver.evaluateTransition(
            prev = driving.nextState,
            snap = drivingSnap(odo = 10_008.0, speed = 55),
            parkTimeMs = t0 - 3_600_000L,
            nowMs = t1 + 3 * 60_000L,
            phoneBtConnected = false,
        )
        assertEquals(CloudRemoteParkObserver.TransitionAction.TrackActiveRemoteDrive(notifyStarted = false), stillDriving.action)

        // Remote driver parks & locks at mall
        val t2 = t1 + 6 * 60_000L
        val parked = CloudRemoteParkObserver.evaluateTransition(
            prev = stillDriving.nextState,
            snap = parkedSnap(odo = 10_012.0, locked = true),
            parkTimeMs = t2 - 60_000L,
            nowMs = t2,
            phoneBtConnected = false,
        )
        assertTrue(parked.action is CloudRemoteParkObserver.TransitionAction.HandleNewLockedPark)
        assertFalse(parked.nextState.notifiedRemoteDrive)

        // Repeat poll at same park stop -> does NOT re-trigger
        val repeat = CloudRemoteParkObserver.evaluateTransition(
            prev = parked.nextState,
            snap = parkedSnap(odo = 10_012.0, locked = true),
            parkTimeMs = t2 - 60_000L,
            nowMs = t2 + 15 * 60_000L,
            phoneBtConnected = false,
        )
        assertEquals(CloudRemoteParkObserver.TransitionAction.None, repeat.action)
    }

    @Test
    fun remoteObserver_lockedParkedSpeedGlitch_ignoresJitterButStillAlertsOnTow() {
        val t0 = 1_700_000_000_000L
        val seed = CloudRemoteParkObserver.evaluateTransition(
            prev = CloudRemoteParkObserver.PersistedState(),
            snap = parkedSnap(odo = 11_040.0, locked = true),
            parkTimeMs = t0 - 30 * 60_000L,
            nowMs = t0,
            phoneBtConnected = false,
        )
        assertEquals(CloudRemoteParkObserver.TransitionAction.None, seed.action)

        // Sentry wakeup reports a 1 km/h T-Box speed flicker (and even inUse=true) while locked & engine off
        val glitch = parkedSnap(odo = 11_040.0, locked = true).copy(speedKmh = 1, inUse = true)
        assertFalse(glitch.isMovingOrActive)
        val t1 = t0 + 15 * 60_000L
        val res1 = CloudRemoteParkObserver.evaluateTransition(
            prev = seed.nextState,
            snap = glitch,
            parkTimeMs = t0 - 30 * 60_000L,
            nowMs = t1,
            phoneBtConnected = false,
        )
        assertEquals(CloudRemoteParkObserver.TransitionAction.None, res1.action)
        assertFalse(res1.nextState.wasDriving)

        // Next poll returns to 0 km/h -> must NOT emit a fake HandleNewLockedPark ("Remote park (Cloud)")
        val res2 = CloudRemoteParkObserver.evaluateTransition(
            prev = res1.nextState,
            snap = parkedSnap(odo = 11_040.0, locked = true),
            parkTimeMs = t0 - 30 * 60_000L,
            nowMs = t1 + 60_000L,
            phoneBtConnected = false,
        )
        assertEquals(CloudRemoteParkObserver.TransitionAction.None, res2.action)

        // Genuine flatbed tow at 18 km/h while locked -> MUST still alert!
        val tow = parkedSnap(odo = 11_040.0, locked = true).copy(speedKmh = 18)
        assertTrue(tow.isMovingOrActive)
        val res3 = CloudRemoteParkObserver.evaluateTransition(
            prev = res2.nextState,
            snap = tow,
            parkTimeMs = t0 - 30 * 60_000L,
            nowMs = t1 + 120_000L,
            phoneBtConnected = false,
        )
        assertEquals(CloudRemoteParkObserver.TransitionAction.TrackActiveRemoteDrive(notifyStarted = true), res3.action)
    }

    @Test
    fun remoteObserver_unlockedRemotePark_waitsFiveMinThenAlertsOnce() {
        val t0 = 1_700_000_000_000L
        val driving = CloudRemoteParkObserver.PersistedState(
            wasDriving = true,
            lastOdoKm = 10_010,
            lastParkMs = t0 - 3_600_000L,
            handledParkKey = "old_10000",
        )
        val parkTime = t0 - 30_000L
        val firstUnlocked = CloudRemoteParkObserver.evaluateTransition(
            prev = driving,
            snap = parkedSnap(odo = 10_015.0, locked = false),
            parkTimeMs = parkTime,
            nowMs = t0,
            phoneBtConnected = false,
        )
        assertEquals(CloudRemoteParkObserver.TransitionAction.WaitSettlingUnlocked, firstUnlocked.action)

        // 5 minutes later, still parked & closed but unlocked -> alert once
        val tAlert = t0 + CloudRemoteParkObserver.REMOTE_UNLOCKED_ALERT_DELAY_MS
        val alertStep = CloudRemoteParkObserver.evaluateTransition(
            prev = firstUnlocked.nextState,
            snap = parkedSnap(odo = 10_015.0, locked = false),
            parkTimeMs = parkTime,
            nowMs = tAlert,
            phoneBtConnected = false,
        )
        assertTrue(alertStep.action is CloudRemoteParkObserver.TransitionAction.CheckRemoteUnlockedAlert)

        // Next poll still unlocked -> no duplicate alert
        val repeatStep = CloudRemoteParkObserver.evaluateTransition(
            prev = alertStep.nextState,
            snap = parkedSnap(odo = 10_015.0, locked = false),
            parkTimeMs = parkTime,
            nowMs = tAlert + 3 * 60_000L,
            phoneBtConnected = false,
        )
        assertEquals(CloudRemoteParkObserver.TransitionAction.WaitSettlingUnlocked, repeatStep.action)
    }

    @Test
    fun remoteObserver_phoneBtConnected_alwaysStandsDown() {
        val t0 = 1_700_000_000_000L
        val res = CloudRemoteParkObserver.evaluateTransition(
            prev = CloudRemoteParkObserver.PersistedState(wasDriving = true, lastOdoKm = 10_000),
            snap = parkedSnap(odo = 10_010.0, locked = true),
            parkTimeMs = t0,
            nowMs = t0 + 10_000L,
            phoneBtConnected = true,
        )
        assertEquals(CloudRemoteParkObserver.TransitionAction.None, res.action)
    }

    @Test
    fun telemetryMerger_drivingWithStaleParkSnap_flagsCarAppOfflineAndSuppressesStaleFields() {
        val nowMs = 1_700_000_000_000L
        val staleMs = nowMs - 2 * 3_600_000L
        val staleParkSnap = CarLiveStatus(
            carTsSec = staleMs / 1000L,
            receivedAtMs = staleMs,
            transport = "park_snap",
            screenOn = false,
            recording = false,
            btBridge = "idle",
            valetActive = false,
            soc = 78,
        )
        val cloudDriving = VehicleStatusBean(
            updateTime = nowMs - 30_000L,
            basicVehicleStatus = BasicVehicleStatusVo(
                speed = 64,
                engineStatus = "engine-on",
                usageMode = "DRIVING",
            ),
        )
        val merged = TelemetryMerger.merge(
            car = staleParkSnap,
            cloud = cloudDriving,
            nowMs = nowMs,
            localValetActive = true,
        )
        assertTrue(merged.cloudDrivingCarAppOffline)
        assertNull(merged.screenOn)
        assertNull(merged.recording)
        assertNull(merged.btBridge)
        assertEquals(true, merged.valetActive?.value)
    }

    @Test
    fun sentryNtfyTimeout_drivingOffline_returnsSpecificDiagnosis() {
        val msg = "Car is driving via Zeekr Cloud, but Zeekr Shortcut did not reply."
        val st = SentryNtfyWorker.resolveManualTimeoutStatus(
            liveStatus = null,
            view = SnapshotView.ALL,
            quality = SnapshotQuality.STANDARD,
            sentryArmedTimeoutMsg = "Sentry armed timeout",
            cloudDrivingOfflineMsg = msg,
        )
        assertTrue(st is ManualSnapshotStatus.Error)
        assertEquals(msg, (st as ManualSnapshotStatus.Error).message)
    }

    @Test
    fun carRemoteActions_cloudFallbackMatrixIsAccurate() {
        assertTrue(CarRemoteActions.hasCloudFallback("charge_port"))
        assertTrue(CarRemoteActions.hasCloudFallback("defrost_front"))
        assertTrue(CarRemoteActions.hasCloudFallback("close_doors"))
        assertTrue(CarRemoteActions.hasCloudFallback("smart_comfort"))
        assertFalse(CarRemoteActions.hasCloudFallback("seat_vent_driver"))
        assertFalse(CarRemoteActions.hasCloudFallback("fold_mirrors"))
    }

    @Test
    fun valetSpeedFallback_alertsOverThresholdAndRespectsCarDedupAndCooldown() {
        val now = 1_700_000_000_000L
        // At limit + 1 -> hysteresis ignores
        assertFalse(ValetModeStore.shouldAlertRemoteSpeed(61, 60, 0L, 0L, now))
        // At limit + 2 -> triggers
        assertTrue(ValetModeStore.shouldAlertRemoteSpeed(62, 60, 0L, 0L, now))
        // Suppressed within 60 s of car-side alert
        assertFalse(ValetModeStore.shouldAlertRemoteSpeed(85, 60, 0L, now - 30_000L, now))
        // Suppressed within 3 min of previous remote Cloud alert
        assertFalse(ValetModeStore.shouldAlertRemoteSpeed(85, 60, now - 120_000L, 0L, now))
        // Re-arms after 3 min cooldown
        assertTrue(ValetModeStore.shouldAlertRemoteSpeed(85, 60, now - 200_000L, 0L, now))
    }

    @Test
    fun carLogsCloudBackfill_assignsNegativeIdDeduplicatesAndUpgradesOnCarSync() {
        val zones = listOf(GeoZone(name = "Home", lat = 19.4326, lng = -99.1332, radiusMeters = 200.0))
        val jt = JourneyTrip(
            tripId = 777,
            reportTime = 1_700_001_000_000L,
            startTime = 1_700_000_000_000L,
            endTime = 1_700_000_900_000L,
            startOdometer = 10_000,
            endOdometer = 10_012,
            distanceKm = 12,
            avgSpeedKmh = 48,
            electricConsumption = 18.5,
            electricRegeneration = null,
            fuelConsumption = null,
            startLat = 19.4326,
            startLon = -99.1332,
            endLat = 19.4500,
            endLon = -99.1600,
        )
        val cloudTrip = CarLogsStore.fromCloudJourneyTrip(jt, zones)
        assertNotNull(cloudTrip)
        assertEquals(-777L, cloudTrip!!.id)
        assertEquals("Home", cloudTrip.startZone)
        assertEquals("", cloudTrip.endZone)
        assertEquals(185, cloudTrip.whPerKm(100.0))

        // Merge cloud trip into empty list
        val (afterCloud, added1) = CarLogsStore.mergeCloudTrips(emptyList(), listOf(cloudTrip))
        assertEquals(1, added1)
        assertEquals(-777L, afterCloud.single().id)

        // Duplicate cloud trip (different ID, overlapping time) is skipped
        val dupCloud = cloudTrip.copy(id = -888L, startSec = cloudTrip.startSec + 45L)
        val (afterDup, added2) = CarLogsStore.mergeCloudTrips(afterCloud, listOf(dupCloud))
        assertEquals(0, added2)
        assertEquals(1, afterDup.size)

        // Later, richer car-side trip (positive ID) arrives covering the same drive -> replaces negative placeholder!
        val carTrip = TripLogEntry(
            id = 42L,
            startSec = cloudTrip.startSec + 10L,
            endSec = cloudTrip.endSec - 5L,
            distKm = 12.3,
            startSoc = 80,
            endSoc = 77,
            startRangeKm = 400,
            endRangeKm = 385,
            avgSpeedKmh = 48.2,
            maxSpeedKmh = 78,
            regenPct = 22,
            startZone = "Home",
        )
        val (upgraded, carAdded) = CarLogsStore.mergeTrips(afterCloud, listOf(carTrip))
        assertEquals(1, carAdded)
        assertEquals(1, upgraded.size)
        assertEquals(42L, upgraded.single().id)
    }
}
