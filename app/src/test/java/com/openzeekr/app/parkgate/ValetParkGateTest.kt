package com.openzeekr.app.parkgate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ValetParkGateTest {

    private fun snap(
        speed: Int = 0,
        engineOn: Boolean = false,
        inUse: Boolean = false,
        odoKm: Double? = 100.0,
        locked: Boolean = false,
        openPart: String? = null,
    ) = CarParkSnapshot(
        speedKmh = speed,
        engineOn = engineOn,
        inUse = inUse,
        odometerKm = odoKm,
        locked = locked,
        openPart = openPart,
        carLat = 19.4326,
        carLon = -99.1332,
    )

    @Test fun valetCyclesHandedToMovingToSettledAskAndAutoLocksAfterTwoMinutesThenCyclesAgain() {
        val t0 = 1_000_000L
        val cfg = ValetModeConfig(
            settledDelayMin = 5,
            unlockedAction = ValetUnlockedAction.ASK,
            autoExtendedWaitMin = 60,
        )
        var session = ActiveValetSession(
            startedAtMs = t0,
            phase = ValetPhase.HANDED,
            initialOdometerKm = 100.0,
            lastOdometerKm = 100.0,
        )

        // 1. Valet drives off -> MOVING (movesCount = 1)
        val step1 = ValetModeStore.stepValetStateMachine(
            session = session,
            snap = snap(speed = 18, engineOn = true, odoKm = 100.4),
            cfg = cfg,
            nowMs = t0 + 30_000L,
        )
        session = step1.nextSession!!
        assertEquals(ValetPhase.MOVING, session.phase)
        assertEquals(1, session.movesCount)
        assertEquals(ValetDirective.KeepPolling, step1.directive)

        // 2. Valet parks (speed=0, engineOff, unlocked, closed) at t+1m -> starts 5m settled timer
        val tPark = t0 + 60_000L
        val step2 = ValetModeStore.stepValetStateMachine(
            session = session,
            snap = snap(speed = 0, engineOn = false, odoKm = 100.8, locked = false),
            cfg = cfg,
            nowMs = tPark,
        )
        session = step2.nextSession!!
        assertEquals(tPark, session.settledCandidateSinceMs)
        assertEquals(ValetDirective.KeepPolling, step2.directive)

        // 3. After 5 min settled while still unlocked -> ASK prompt ("Valet left it unlocked: Lock & arm?")
        val tSettled = tPark + 5 * 60_000L
        val step3 = ValetModeStore.stepValetStateMachine(
            session = session,
            snap = snap(speed = 0, engineOn = false, odoKm = 100.8, locked = false),
            cfg = cfg,
            nowMs = tSettled,
        )
        session = step3.nextSession!!
        assertEquals(ValetPhase.FORGOT_LOCK, session.phase)
        assertEquals(ValetDirective.PromptAskToLock, step3.directive)

        // 4. Owner doesn't respond within 2 min -> Auto-lock executes!
        val step4 = ValetModeStore.stepValetStateMachine(
            session = session,
            snap = snap(speed = 0, engineOn = false, odoKm = 100.8, locked = false),
            cfg = cfg,
            nowMs = tSettled + 2 * 60_000L,
        )
        assertEquals(ValetDirective.ExecuteAutoLock("ask_timeout"), step4.directive)
        session = step4.nextSession!!.copy(
            phase = ValetPhase.SECURED,
            lockedByAppCount = 1,
            watchesArmedThisStop = true,
            askPromptedAtMs = 0L,
        )

        // 5. Valet moves car a 2nd time to the pickup lane and locks it with the fob!
        val tMove2 = tSettled + 20 * 60_000L
        val step5 = ValetModeStore.stepValetStateMachine(
            session = session,
            snap = snap(speed = 12, engineOn = true, odoKm = 101.4, locked = false),
            cfg = cfg,
            nowMs = tMove2,
        )
        session = step5.nextSession!!
        assertEquals(ValetPhase.MOVING, session.phase)
        assertEquals(2, session.movesCount)

        val tPark2 = tMove2 + 60_000L
        session = ValetModeStore.stepValetStateMachine(
            session = session,
            snap = snap(speed = 0, engineOn = false, odoKm = 101.4, locked = true),
            cfg = cfg,
            nowMs = tPark2,
        ).nextSession!!

        val step6 = ValetModeStore.stepValetStateMachine(
            session = session,
            snap = snap(speed = 0, engineOn = false, odoKm = 101.4, locked = true),
            cfg = cfg,
            nowMs = tPark2 + 5 * 60_000L,
        )
        session = step6.nextSession!!
        assertEquals(ValetPhase.SECURED, session.phase)
        assertEquals(ValetDirective.ArmSecuredWatches, step6.directive)

        // 6. Owner returns -> exact return summary!
        val summary = ValetModeStore.formatReturnSummary(session, finalOdometerKm = 101.4)
        assertEquals("Valet: 2 moves · 1.4 km · locked by OpenZeekr once · 0 Sentry alarms", summary)
    }

    @Test fun valetAutoModeLocksImmediatelyOnceSettledAndOpenPartNotifiesEveryFiveMinutes() {
        val t0 = 5_000_000L
        val autoCfg = ValetModeConfig(settledDelayMin = 3, unlockedAction = ValetUnlockedAction.AUTO)
        var s = ActiveValetSession(startedAtMs = t0, settledCandidateSinceMs = t0)

        // Open door prevents lock and schedules 5-min (300 s) re-check
        val openStep = ValetModeStore.stepValetStateMachine(
            session = s,
            snap = snap(locked = false, openPart = "Rear left door"),
            cfg = autoCfg,
            nowMs = t0 + 3 * 60_000L,
        )
        assertEquals(ValetPhase.OPEN_PART, openStep.nextSession!!.phase)
        assertEquals(ValetDirective.NotifyOpenPart("Rear left door"), openStep.directive)
        assertEquals(300, openStep.nextPollDelaySec)

        // Door closed while still unlocked in AUTO mode -> locks straight away!
        val lockStep = ValetModeStore.stepValetStateMachine(
            session = openStep.nextSession!!,
            snap = snap(locked = false, openPart = null),
            cfg = autoCfg,
            nowMs = t0 + 8 * 60_000L,
        )
        assertEquals(ValetDirective.ExecuteAutoLock("auto"), lockStep.directive)
    }

    @Test fun valetExpiresAfterTwelveHoursAndPhoneWithin150mSuppressesMovingWithoutPhoneAlert() {
        val t0 = 10_000L
        val expired = ValetModeStore.stepValetStateMachine(
            session = ActiveValetSession(startedAtMs = t0),
            snap = snap(),
            cfg = ValetModeConfig(),
            nowMs = t0 + ValetModeStore.MAX_VALET_DURATION_MS + 1_000L,
        )
        assertNull(expired.nextSession)
        assertEquals(ValetDirective.ExpiredMaxDuration, expired.directive)

        // Phone right inside the car (~20 m GPS jitter) -> suppressed!
        assertTrue(
            ValetModeStore.isPhoneWithCar(
                phoneLat = 19.4326,
                phoneLon = -99.1332,
                carLat = 19.4327,
                carLon = -99.1332,
            ),
        )
        // Phone 500 m away -> NOT with car -> Valet? alert fires!
        assertFalse(
            ValetModeStore.isPhoneWithCar(
                phoneLat = 19.4326,
                phoneLon = -99.1332,
                carLat = 19.4380,
                carLon = -99.1332,
            ),
        )
    }

    @Test fun valetCapsAutoLockRetriesDetectsSubKmGpsReparksAndBacksOffSecuredPolls() {
        val t0 = 100_000L
        val autoCfg = ValetModeConfig(settledDelayMin = 3, unlockedAction = ValetUnlockedAction.AUTO)

        // 1. After 3 failed auto-lock attempts, stops issuing ExecuteAutoLock (no 12h alarm storm!)
        val exhaustedSession = ActiveValetSession(
            startedAtMs = t0,
            phase = ValetPhase.FORGOT_LOCK,
            settledCandidateSinceMs = t0,
            autoLockAttemptsThisStop = ValetModeStore.MAX_AUTO_LOCK_ATTEMPTS,
        )
        val exhaustedStep = ValetModeStore.stepValetStateMachine(
            session = exhaustedSession,
            snap = snap(locked = false),
            cfg = autoCfg,
            nowMs = t0 + 5 * 60_000L,
        )
        assertEquals(ValetDirective.KeepPolling, exhaustedStep.directive)
        assertEquals(300, exhaustedStep.nextPollDelaySec)

        // 2. Sub-km GPS displacement (~110 m) with unchanged integer odometer still detects a new move!
        val securedAtSpotA = ActiveValetSession(
            startedAtMs = t0,
            phase = ValetPhase.SECURED,
            initialOdometerKm = 100.0,
            lastOdometerKm = 100.0,
            settledCandidateSinceMs = t0,
            watchesArmedThisStop = true,
            lastParkedLat = 19.4326,
            lastParkedLon = -99.1332,
            securedPollsCount = 6,
        )
        val reparkedSpotB = CarParkSnapshot(
            speedKmh = 0,
            engineOn = false,
            inUse = false,
            odometerKm = 100.0,
            locked = true,
            openPart = null,
            carLat = 19.4336, // ~111 m north
            carLon = -99.1332,
        )
        val gpsMoveStep = ValetModeStore.stepValetStateMachine(
            session = securedAtSpotA,
            snap = reparkedSpotB,
            cfg = autoCfg,
            nowMs = t0 + 10 * 60_000L,
        )
        assertEquals(ValetPhase.MOVING, gpsMoveStep.nextSession!!.phase)
        assertEquals(1, gpsMoveStep.nextSession!!.movesCount)
        assertFalse(gpsMoveStep.nextSession!!.watchesArmedThisStop)

        // 3. SECURED polling backs off 180s -> 300s -> 600s -> 900s
        assertEquals(180, ValetModeStore.securedPollDelaySec(1))
        assertEquals(300, ValetModeStore.securedPollDelaySec(3))
        assertEquals(600, ValetModeStore.securedPollDelaySec(7))
        assertEquals(900, ValetModeStore.securedPollDelaySec(12))
    }

    @Test fun alreadyArmedBanner_confirmsCarSideArmingOutsideTrustedZones() {
        // Car armed offline outside Trusted Area -> confirm on phone as soon as signal returns
        assertTrue(
            ParkGateWorker.shouldPostAlreadyArmedBanner(
                alreadyArmed = true,
                postArmedBanner = true,
                forceArmSentry = false,
                autoSentryEnabled = true,
                insideTrustedZone = false,
            ),
        )
        // Inside Trusted Area -> stay quiet (no home spam)
        assertFalse(
            ParkGateWorker.shouldPostAlreadyArmedBanner(
                alreadyArmed = true,
                postArmedBanner = true,
                forceArmSentry = false,
                autoSentryEnabled = true,
                insideTrustedZone = true,
            ),
        )
        // Auto-Sentry disabled -> stay quiet unless forced by explicit Lock+Sentry button
        assertFalse(
            ParkGateWorker.shouldPostAlreadyArmedBanner(
                alreadyArmed = true,
                postArmedBanner = true,
                forceArmSentry = false,
                autoSentryEnabled = false,
                insideTrustedZone = false,
            ),
        )
        assertTrue(
            ParkGateWorker.shouldPostAlreadyArmedBanner(
                alreadyArmed = true,
                postArmedBanner = true,
                forceArmSentry = true,
                autoSentryEnabled = false,
                insideTrustedZone = true,
            ),
        )
        // Valet mode (postArmedBanner=false) or not armed -> no banner
        assertFalse(
            ParkGateWorker.shouldPostAlreadyArmedBanner(
                alreadyArmed = true,
                postArmedBanner = false,
                forceArmSentry = true,
                autoSentryEnabled = true,
                insideTrustedZone = false,
            ),
        )
        assertFalse(
            ParkGateWorker.shouldPostAlreadyArmedBanner(
                alreadyArmed = false,
                postArmedBanner = true,
                forceArmSentry = true,
                autoSentryEnabled = true,
                insideTrustedZone = false,
            ),
        )
    }

    @Test fun handoverAnchorAndOdometerRejectStaleHomeCacheAndHandlePostHandover() {
        val now = 1_766_000_000_000L
        val home = 19.3500 to -99.2000
        val restaurant = 19.4326 to -99.1332
        val phoneSpot = 19.4328 to -99.1330

        // 1. Stale 2-hour-old Cloud cache (Home) MUST NOT be latched when activating Valet away from BT
        val staleAnchor = ValetModeStore.selectHandoverAnchor(
            liveCarAnchor = null,
            liveCarReceivedAtMs = 0L,
            cloudAnchor = home,
            cloudUpdateTimeRaw = now - 2 * 3600_000L,
            phoneAnchor = phoneSpot,
            phoneFixTimeMs = now - 10_000L,
            btConnected = false,
            lastLocalBtActivityMs = now - 20 * 60_000L, // disconnected 20 min ago -> phone may be elsewhere
            nowMs = now,
        )
        assertNull(staleAnchor)

        // 2. Activating 2 min AFTER handover (BT disconnected 2m ago): fresh phone GPS latches drop-off curb
        val recentPostHandover = ValetModeStore.selectHandoverAnchor(
            liveCarAnchor = null,
            liveCarReceivedAtMs = 0L,
            cloudAnchor = home,
            cloudUpdateTimeRaw = now - 2 * 3600_000L,
            phoneAnchor = phoneSpot,
            phoneFixTimeMs = now - 15_000L,
            btConnected = false,
            lastLocalBtActivityMs = now - 2 * 60_000L,
            nowMs = now,
        )
        assertEquals(phoneSpot, recentPostHandover)

        // 3. Fresh live car GPS takes priority over Cloud and phone GPS
        val livePreferred = ValetModeStore.selectHandoverAnchor(
            liveCarAnchor = restaurant,
            liveCarReceivedAtMs = now - 20_000L,
            cloudAnchor = home,
            cloudUpdateTimeRaw = now - 20_000L,
            phoneAnchor = phoneSpot,
            phoneFixTimeMs = now - 5_000L,
            btConnected = true,
            lastLocalBtActivityMs = now,
            nowMs = now,
        )
        assertEquals(restaurant, livePreferred)

        // 4. Stale cached odometer is rejected (seeded from fresh Cloud poll instead); fresh (<3m) is accepted
        assertNull(
            ValetModeStore.selectHandoverOdometer(
                explicitOdoKm = null,
                cachedOdoKm = 12_340.0,
                cloudUpdateTimeRaw = now - 10 * 60_000L,
                nowMs = now,
            ),
        )
        assertEquals(
            12_355.0,
            ValetModeStore.selectHandoverOdometer(
                explicitOdoKm = null,
                cachedOdoKm = 12_355.0,
                cloudUpdateTimeRaw = (now - 45_000L) / 1000L, // epoch seconds also normalized
                nowMs = now,
            )!!,
            0.001,
        )

        // 5. Distinct notification IDs for trunk, seat, speed, geofence alerts
        val idGeo = com.openzeekr.app.sentryntfy.SentryNtfyWorker.valetAlertNotificationId("Valet geofence alert", "450 m")
        val idSpeed = com.openzeekr.app.sentryntfy.SentryNtfyWorker.valetAlertNotificationId("Valet speed alert", "45 km/h")
        val idTrunk = com.openzeekr.app.sentryntfy.SentryNtfyWorker.valetAlertNotificationId("Valet trunk opened", "Trunk opened")
        val idSeat = com.openzeekr.app.sentryntfy.SentryNtfyWorker.valetAlertNotificationId("Valet seat alert", "Passenger seat")
        assertEquals(4, setOf(idGeo, idSpeed, idTrunk, idSeat).size)
    }
}
