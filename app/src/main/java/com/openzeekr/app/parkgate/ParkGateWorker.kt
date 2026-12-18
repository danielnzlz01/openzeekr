package com.openzeekr.app.parkgate

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.openzeekr.app.Deps
import com.openzeekr.app.DepsHolder
import com.openzeekr.app.MainActivity
import com.openzeekr.app.R
import com.openzeekr.app.btautosentry.BtAutoSentryLocation
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.btautosentry.SentryLockWidget
import com.openzeekr.app.net.model.VehicleStatusBean
import com.openzeekr.app.overheat.CabinOverheatStore
import com.openzeekr.app.overheat.CabinOverheatWorker
import com.openzeekr.app.parkeddrain.ParkedDrainWorker
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.remote.RemoteControlRepository
import com.openzeekr.app.remote.SENTRY_REGION_UNAVAILABLE
import com.openzeekr.app.resilience.AutomationStatusNotifier
import com.openzeekr.app.resilience.CloudRetryPolicy
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.sentryntfy.SentryNtfyWorker
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.CarNotifier
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.delay
import java.util.concurrent.TimeUnit

/**
 * Unified post-disconnect Park Gate & Manual Valet Mode coordinator (Plan v3 Part D).
 *
 * Replaces duplicate per-feature Bluetooth disconnect reactions:
 *  - When the car is **parked + locked + closed**, arms Auto-Sentry (reusing `vstdModeState == "1"`
 *    confirmation), records the Parked Drain baseline, starts the Cabin Overheat watch, and starts
 *    the Sentry ntfy watch — all from a single status check.
 *  - **Automatic mode (Valet OFF):** cautious — extends wait to 30m/1h/2h/3h if moving without
 *    your phone (suppressed within 150 m so driving with BT off never false-alerts), and posts
 *    "Car still unlocked" with a **Lock + Sentry** button at timeout (never auto-locks by itself).
 *  - **Manual Valet Mode (Valet ON):** cycles `Handed -> Moving -> Settled -> Secured / ForgotLock / OpenPart -> Moving`
 *    up to 12 hours or until car Bluetooth reconnects.
 */
class ParkGateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        CarNotifier.ensureChannels(applicationContext)
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.SECURITY.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(applicationContext.getString(R.string.parkgate_notif_checking_title))
            .setContentText(applicationContext.getString(R.string.parkgate_notif_checking_body))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setSilent(true)
            .setOngoing(true)
            .build()
        return ForegroundInfo(NOTIF_ID_PROGRESS, notif)
    }

    override suspend fun doWork(): Result {
        val deps = (applicationContext as? DepsHolder)?.deps ?: return Result.failure()
        val secrets = deps.config.current()
        if (secrets.vin.isBlank() || !secrets.cloudReady) return Result.success()

        val mode = inputData.getString(KEY_MODE) ?: MODE_AUTO_GATE
        val mac = inputData.getString(KEY_MAC).orEmpty().trim()
        val deviceLabel = inputData.getString(KEY_DEVICE_NAME).orEmpty().trim()
            .ifBlank { BtAutoSentryStore.get(applicationContext).current().deviceName.ifBlank { "Zeekr" } }

        return when (mode) {
            MODE_LOCK_AND_SENTRY -> runExplicitLockAndSentry(deps, deviceLabel)
            MODE_VALET_LOOP -> runValetStep(deps, deviceLabel)
            MODE_VALET_FINISH -> runValetReconnectSummary(deps)
            else -> runAutomaticGate(deps, mac, deviceLabel)
        }
    }

    // =========================================================================
    // 1. Explicit "Lock + Sentry" button (from Automatic timeout or Valet ASK)
    // =========================================================================

    private suspend fun runExplicitLockAndSentry(deps: Deps, deviceLabel: String): Result {
        AutomationStatusNotifier.dismiss(applicationContext, NOTIF_ID_ALERT)
        val valetStore = ValetModeStore.get(applicationContext)
        val wasValet = valetStore.current().isValetActive
        if (wasValet) {
            // Dismiss ASK prompt and pause scheduled VALET_LOOP so the 2-min timer can't double-lock.
            AutomationStatusNotifier.dismiss(applicationContext, NOTIF_ID_VALET)
            WorkManager.getInstance(applicationContext).cancelUniqueWork(WORK_VALET_LOOP)
        }

        val lockedBean = sendLockAndVerify(deps)
        if (lockedBean == null) {
            postLockFailedWithRetry(
                id = if (wasValet) NOTIF_ID_VALET else NOTIF_ID_ALERT,
                deviceLabel = deviceLabel,
                reason = "unconfirmed",
                loud = true,
            )
            if (wasValet && valetStore.current().isValetActive) {
                enqueueValetPoll(applicationContext, deviceLabel, delaySec = 60, append = false)
            }
            return Result.success()
        }

        val sentryArmed = armSentryAndCoordinateWatches(
            deps = deps,
            status = lockedBean,
            deviceLabel = deviceLabel,
            startTimeMs = System.currentTimeMillis(),
            forceArmSentry = true,
            postArmedBanner = !wasValet,
        )
        if (wasValet) {
            valetStore.markLockedByAppAndSecured()
            ValetLockWidget.refreshAll(applicationContext)
            postSimpleSecurityAlert(
                id = NOTIF_ID_VALET,
                title = applicationContext.getString(R.string.valet_notif_autolocked_title),
                body = applicationContext.getString(
                    R.string.valet_notif_autolocked_body,
                    deviceLabel,
                    valetStore.current().settledDelayMin,
                ),
                loud = false,
            )
            if (valetStore.current().isValetActive) {
                enqueueValetPoll(applicationContext, deviceLabel, delaySec = 180, append = false)
            }
        } else {
            Logx.d("parkgate", "explicit Lock + Sentry completed (sentryArmed=$sentryArmed)")
        }
        return Result.success()
    }

    // =========================================================================
    // 2. Manual Valet Mode cycling loop
    // =========================================================================

    private suspend fun runValetStep(deps: Deps, deviceLabel: String): Result {
        val valetStore = ValetModeStore.get(applicationContext)
        val cfg = valetStore.current()
        val session = cfg.activeSession ?: return Result.success()

        val btConnected = BtAutoSentryStore.get(applicationContext).isTargetDeviceConnected(applicationContext)
        if (!btConnected && !session.sawBtDisconnect) {
            valetStore.markBtDisconnected()
        }
        if (btConnected) {
            if (session.sawBtDisconnect) {
                // Owner returned and reconnected to car BT -> finalize Valet Mode and post summary!
                return runValetReconnectSummary(deps)
            }
            // Still standing next to the car during key handover -> keep Valet active and wait for disconnect.
            Logx.d("parkgate", "valet waiting for initial BT disconnect during handover -> re-checking in 30s")
            enqueueValetPoll(applicationContext, deviceLabel, delaySec = 30, append = true)
            return Result.success()
        }

        val status = when (val st = deps.control.status()) {
            is CallResult.Ok -> st.value
            is CallResult.Err -> {
                Logx.w("parkgate", "valet poll status failed: ${st.message} -> retrying in 60s")
                if (valetStore.current().isValetActive) {
                    enqueueValetPoll(applicationContext, deviceLabel, delaySec = 60, append = true)
                }
                return Result.success()
            }
        }

        val snap = ValetModeStore.extractSnapshot(status)
        val nowMs = System.currentTimeMillis()
        // Atomically advance against live session so user Stop / Leave-unlocked during status() is never clobbered!
        val stepped = valetStore.stepAndPersist(
            expectedStartedAtMs = session.startedAtMs,
            snap = snap,
            nowMs = nowMs,
        ) ?: return Result.success()
        val prevSession = stepped.first
        val step = stepped.second

        if (step.directive == ValetDirective.ExpiredMaxDuration || step.nextSession == null) {
            val summary = valetStore.finishValetSession(snap.odometerKm)
            AutomationStatusNotifier.dismiss(applicationContext, NOTIF_ID_VALET_ACTIVE)
            AutomationStatusNotifier.dismiss(applicationContext, NOTIF_ID_VALET_GEOFENCE)
            AutomationStatusNotifier.dismiss(applicationContext, NOTIF_ID_VALET_SPEED)
            ValetLockWidget.refreshAll(applicationContext)
            com.openzeekr.app.carbridge.CarBridgeStore.get(applicationContext).markDirty(valetSessionChange = true)
            com.openzeekr.app.carbridge.CarBridgeSyncWorker.syncNow(applicationContext, force = true)
            if (summary != null) {
                postSimpleSecurityAlert(
                    id = NOTIF_ID_VALET,
                    title = applicationContext.getString(R.string.valet_notif_return_title),
                    body = summary,
                    loud = false,
                )
            }
            return Result.success()
        }

        // If the valet started moving the car again after a SECURED stop, stop Cabin Overheat
        // and clear Sentry widget, but keep ntfy polling alive so car-side ValetGuard alerts arrive!
        if (prevSession.watchesArmedThisStop && !step.nextSession.watchesArmedThisStop) {
            Logx.d("parkgate", "valet car moved after SECURED stop -> stopping Cabin Overheat & clearing Sentry widget")
            CabinOverheatWorker.stopParkedWatch(applicationContext)
            SentryLockWidget.updateState(applicationContext, armed = false)
        }

        // Poll ntfy on every active Valet cycle so car-side ValetGuard alerts (trunk, frunk,
        // passenger seat, speed, geofence) arrive on the phone within ~1 min while driving.
        val ntfyCfg = SentryNtfyStore.get(applicationContext).current()
        if (ntfyCfg.enabled && ntfyCfg.isConfigured) {
            SentryNtfyWorker.enqueueManualPoll(applicationContext)
        }

        ValetLockWidget.refreshAll(applicationContext)
        // Passively keep ParkedDrain updated if a session is running
        ParkedDrainWorker.onLiveStatus(applicationContext, status)

        // Remote Valet Geofence check (complements offline car-side ValetGuard when car is online via Zeekr Cloud)
        val geoRadiusM = com.openzeekr.app.carbridge.CarBridgeStore.get(applicationContext).current().valetGeofenceRadiusM
        val geoVerdict = valetStore.evaluateAndRecordRemoteGeofence(
            carLat = snap.carLat,
            carLon = snap.carLon,
            radiusM = geoRadiusM,
            nowMs = nowMs,
        )
        if (geoVerdict.shouldAlert) {
            if (valetStore.wasCarGeofenceAlertRecent(nowMs)) {
                Logx.d("parkgate", "valet remote geofence (${geoVerdict.distanceM}m) suppressed: car-side alert arrived <60s ago")
            } else {
                Logx.w("parkgate", "valet remote geofence BREACH: ${geoVerdict.distanceM}m > ${geoRadiusM}m")
                postSimpleSecurityAlert(
                    id = NOTIF_ID_VALET_GEOFENCE,
                    title = applicationContext.getString(R.string.valet_geofence_alert_title),
                    body = applicationContext.getString(
                        R.string.valet_geofence_alert_body,
                        deviceLabel,
                        geoVerdict.distanceM,
                        geoRadiusM,
                    ),
                    loud = true,
                )
            }
        }

        // Remote Valet Max-Speed check (Cloud fallback when car-side ValetGuard isn't running)
        val maxSpeedKmh = com.openzeekr.app.carbridge.CarBridgeStore.get(applicationContext).current().valetMaxSpeedKmh
        if (valetStore.shouldAlertAndRecordRemoteSpeed(snap.speedKmh, maxSpeedKmh, nowMs)) {
            Logx.w("parkgate", "valet remote speed BREACH: ${snap.speedKmh} km/h > ${maxSpeedKmh} km/h")
            postSimpleSecurityAlert(
                id = NOTIF_ID_VALET_SPEED,
                title = applicationContext.getString(R.string.valet_speed_alert_title),
                body = applicationContext.getString(
                    R.string.valet_speed_alert_body,
                    deviceLabel,
                    snap.speedKmh,
                    maxSpeedKmh,
                ),
                loud = true,
            )
        }

        when (val dir = step.directive) {
            ValetDirective.KeepPolling -> Unit

            ValetDirective.ArmSecuredWatches -> {
                Logx.d("parkgate", "valet car already locked & settled -> arming Sentry + parked watches")
                armSentryAndCoordinateWatches(
                    deps = deps,
                    status = status,
                    deviceLabel = deviceLabel,
                    startTimeMs = nowMs,
                    forceArmSentry = true,
                    postArmedBanner = false,
                )
                valetStore.markWatchesArmedForStop()
            }

            ValetDirective.PromptAskToLock -> {
                Logx.d("parkgate", "valet car settled unlocked -> posting 2-min ASK prompt")
                postValetAskNotification(deviceLabel, cfg.settledDelayMin)
            }

            is ValetDirective.ExecuteAutoLock -> {
                Logx.d("parkgate", "valet auto-locking (${dir.reason}) -> sending LOCK & verifying")
                val lockedBean = sendLockAndVerify(deps)
                if (lockedBean != null) {
                    armSentryAndCoordinateWatches(
                        deps = deps,
                        status = lockedBean,
                        deviceLabel = deviceLabel,
                        startTimeMs = nowMs,
                        forceArmSentry = true,
                        postArmedBanner = false,
                    )
                    valetStore.markLockedByAppAndSecured()
                    ValetLockWidget.refreshAll(applicationContext)
                    postSimpleSecurityAlert(
                        id = NOTIF_ID_VALET,
                        title = applicationContext.getString(R.string.valet_notif_autolocked_title),
                        body = applicationContext.getString(
                            R.string.valet_notif_autolocked_body,
                            deviceLabel,
                            cfg.settledDelayMin,
                        ),
                        loud = true,
                    )
                } else {
                    val attempts = valetStore.recordAutoLockAttempt()
                    postLockFailedWithRetry(
                        id = NOTIF_ID_VALET,
                        deviceLabel = deviceLabel,
                        reason = if (attempts >= ValetModeStore.MAX_AUTO_LOCK_ATTEMPTS) {
                            "gave up auto-retrying after $attempts attempts"
                        } else {
                            "lock readback still unlocked ($attempts/${ValetModeStore.MAX_AUTO_LOCK_ATTEMPTS})"
                        },
                        loud = attempts == 1,
                    )
                }
            }

            is ValetDirective.NotifyOpenPart -> {
                Logx.w("parkgate", "valet car settled with ${dir.openPart} open -> notifying & re-checking in 5m")
                postSimpleSecurityAlert(
                    id = NOTIF_ID_VALET,
                    title = applicationContext.getString(R.string.valet_notif_open_part_title, dir.openPart),
                    body = applicationContext.getString(R.string.valet_notif_open_part_body, dir.openPart),
                    loud = true,
                )
            }

            ValetDirective.ExpiredMaxDuration -> return Result.success()
        }

        if (valetStore.current().isValetActive) {
            val nextDelay = if (geoVerdict.outside) {
                minOf(step.nextPollDelaySec.coerceAtLeast(30), 30)
            } else {
                step.nextPollDelaySec.coerceAtLeast(30)
            }
            enqueueValetPoll(
                applicationContext,
                deviceLabel,
                delaySec = nextDelay,
                append = true,
            )
        }
        return Result.success()
    }

    private suspend fun runValetReconnectSummary(deps: Deps): Result {
        val valetStore = ValetModeStore.get(applicationContext)
        if (!valetStore.current().isValetActive) return Result.success()

        val statusBean = when (val st = deps.control.status()) {
            is CallResult.Ok -> {
                ParkedDrainWorker.onLiveStatus(applicationContext, st.value)
                st.value
            }
            is CallResult.Err -> deps.vehicleState.state.value
        }
        val finalOdo = statusBean?.additionalVehicleStatus?.maintenanceStatus?.odometer
        val summary = valetStore.finishValetSession(finalOdo) ?: return Result.success()
        AutomationStatusNotifier.dismiss(applicationContext, NOTIF_ID_VALET_ACTIVE)
        AutomationStatusNotifier.dismiss(applicationContext, NOTIF_ID_VALET_GEOFENCE)
        AutomationStatusNotifier.dismiss(applicationContext, NOTIF_ID_VALET_SPEED)
        ValetLockWidget.refreshAll(applicationContext)
        com.openzeekr.app.carbridge.CarBridgeStore.get(applicationContext).markDirty(valetSessionChange = true)
        com.openzeekr.app.carbridge.CarBridgeSyncWorker.syncNow(applicationContext, force = true)
        Logx.d("parkgate", "valet finished on BT reconnect -> $summary")
        postSimpleSecurityAlert(
            id = NOTIF_ID_VALET,
            title = applicationContext.getString(R.string.valet_notif_return_title),
            body = summary,
            loud = false,
        )
        return Result.success()
    }

    // =========================================================================
    // 3. Automatic Park Gate (cautious mode when Valet Mode is OFF)
    // =========================================================================

    private suspend fun runAutomaticGate(deps: Deps, mac: String, deviceLabel: String): Result {
        val valetStore = ValetModeStore.get(applicationContext)
        if (valetStore.current().isValetActive) {
            return runValetStep(deps, deviceLabel)
        }

        val btStore = BtAutoSentryStore.get(applicationContext)
        val btCfg = btStore.current()
        val drainEnabled = com.openzeekr.app.parkeddrain.ParkedDrainStore.get(applicationContext).current().enabled
        val overheatEnabled = CabinOverheatStore.get(applicationContext).current().enabled
        val ntfyEnabled = SentryNtfyStore.get(applicationContext).current().let { it.enabled && it.isConfigured }

        if (!btCfg.enabled && !drainEnabled && !overheatEnabled && !ntfyEnabled) {
            return Result.success()
        }
        if (mac.isNotEmpty() && btStore.isAclConnected(mac)) {
            return Result.success()
        }

        val stepIdx = inputData.getInt(KEY_STEP_IDX, 0).coerceAtLeast(0)
        val disconnectMs = inputData.getLong(KEY_DISCONNECT_MS, System.currentTimeMillis())
        var baselineOdo = inputData.getDouble(KEY_BASE_ODO, Double.NaN).takeIf { !it.isNaN() }
        var baselineLat = inputData.getDouble(KEY_BASE_LAT, Double.NaN).takeIf { !it.isNaN() }
        var baselineLon = inputData.getDouble(KEY_BASE_LON, Double.NaN).takeIf { !it.isNaN() }
        var extendedActive = inputData.getBoolean(KEY_EXTENDED, false)
        var alertedMoving = inputData.getBoolean(KEY_ALERTED_MOVING, false)
        var watchesStartedUnlocked = inputData.getBoolean(KEY_WATCHES_STARTED, false)
        var lastOpenPart = inputData.getString(KEY_LAST_OPEN)?.takeIf { it.isNotBlank() }
        val immediate = inputData.getBoolean(KEY_IMMEDIATE, false)

        if (stepIdx == 0 && !immediate) {
            val settleSec = btCfg.initialDelaySec.coerceIn(
                BtAutoSentryStore.MIN_INITIAL_DELAY_SEC,
                BtAutoSentryStore.MAX_INITIAL_DELAY_SEC,
            )
            delay(settleSec * 1000L)
            if ((mac.isNotEmpty() && btStore.isAclConnected(mac)) || valetStore.current().isValetActive) {
                if (valetStore.current().isValetActive) return runValetStep(deps, deviceLabel)
                return Result.success()
            }
        }

        val valetCfg = valetStore.current()
        val baseWindowSec = btCfg.lockWaitTimeoutSec.coerceIn(
            BtAutoSentryStore.MIN_LOCK_TIMEOUT_SEC,
            BtAutoSentryStore.MAX_LOCK_TIMEOUT_SEC,
        )
        val extWindowSec = valetCfg.autoExtendedWaitMin * 60

        val status = when (val st = deps.control.status()) {
            is CallResult.Ok -> st.value
            is CallResult.Err -> {
                val elapsedSec = ((System.currentTimeMillis() - disconnectMs) / 1000L).toInt()
                val maxSec = if (extendedActive) extWindowSec else baseWindowSec
                if (elapsedSec < maxSec) {
                    enqueueAutoFollowUp(
                        mac = mac,
                        deviceName = deviceLabel,
                        disconnectMs = disconnectMs,
                        nextStepIdx = stepIdx + 1,
                        delaySec = nextAutoPollDelaySec(elapsedSec, extendedActive),
                        baseOdo = baselineOdo,
                        baseLat = baselineLat,
                        baseLon = baselineLon,
                        extended = extendedActive,
                        alertedMoving = alertedMoving,
                        watchesStarted = watchesStartedUnlocked,
                        lastOpen = lastOpenPart,
                    )
                } else if (btCfg.enabled) {
                    val bridgeStore = com.openzeekr.app.carbridge.CarBridgeStore.get(applicationContext)
                    when {
                        bridgeStore.hasRecentOfflineSentryStandby() -> {
                            Logx.d("parkgate", "cloud unreachable but car pre-armed Sentry Standby locally -> posting offline confirmation")
                            SentryLockWidget.updateState(applicationContext, armed = true)
                            AutomationStatusNotifier.postCompleted(
                                context = applicationContext,
                                notificationId = NOTIF_ID_ALERT,
                                category = CarNotificationCategory.SECURITY,
                                title = applicationContext.getString(R.string.bt_sentry_notif_offline_prearmed_title),
                                body = applicationContext.getString(R.string.bt_sentry_notif_offline_prearmed_body, deviceLabel),
                                silent = false,
                            )
                        }
                        bridgeStore.hasRecentManualSentryOff() -> {
                            Logx.d("parkgate", "cloud unreachable and driver manually turned Sentry OFF in P -> staying silent")
                        }
                        bridgeStore.hasRecentTrustedZoneSkip() -> {
                            Logx.d("parkgate", "cloud unreachable and car confirmed Trusted Zone skip -> staying silent")
                        }
                        else -> {
                            Logx.w("parkgate", "automatic ParkGate cloud status timed out (${st.message}) -> notifying user")
                            postAutoSentrySkippedWithAction(
                                deviceLabel = deviceLabel,
                                title = applicationContext.getString(R.string.bt_sentry_notif_skipped_offline),
                                body = applicationContext.getString(R.string.bt_sentry_notif_skipped_offline_body, deviceLabel),
                            )
                        }
                    }
                }
                return Result.success()
            }
        }

        val snap = ValetModeStore.extractSnapshot(status)
        if (baselineOdo == null && snap.odometerKm != null) {
            baselineOdo = snap.odometerKm
        }
        if (baselineLat == null && snap.carLat != null && snap.carLon != null) {
            baselineLat = snap.carLat
            baselineLon = snap.carLon
        }
        val odoMoved = baselineOdo != null && snap.odometerKm != null &&
            (snap.odometerKm - baselineOdo) >= ValetModeStore.ODOMETER_MOVE_THRESHOLD_KM
        val gpsMoved = baselineLat != null && baselineLon != null &&
            snap.carLat != null && snap.carLon != null &&
            ValetModeStore.haversineMeters(baselineLat, baselineLon, snap.carLat, snap.carLon) >= ValetModeStore.GPS_MOVE_THRESHOLD_METERS
        val carMoved = odoMoved || gpsMoved

        // Check if parked + locked + all doors/trunk closed!
        if (snap.locked && snap.isParkedAndClosed) {
            Logx.d("parkgate", "car parked + locked + closed -> coordinating Auto-Sentry, Drain, Overheat & ntfy watches")
            armSentryAndCoordinateWatches(
                deps = deps,
                status = status,
                deviceLabel = deviceLabel,
                startTimeMs = System.currentTimeMillis(),
                forceArmSentry = false,
                postArmedBanner = true,
            )
            return Result.success()
        }

        val elapsedSec = ((System.currentTimeMillis() - disconnectMs) / 1000L).toInt().coerceAtLeast(0)

        // Private unlocked home-garage support: if parked + closed for >= 60s inside a Trusted Area (or when
        // Auto-Sentry is OFF), start Parked Drain & Cabin Overheat without requiring central lock!
        if (!snap.locked && snap.isParkedAndClosed && !watchesStartedUnlocked && elapsedSec >= 60) {
            val zones = deps.config.current().sentryExclusionZones
            val insideTrustedZone = zones.isNotEmpty() &&
                BtAutoSentryLocation.evaluateZones(applicationContext, status, zones) is BtAutoSentryLocation.ZoneVerdict.InsideZone
            if (!btCfg.enabled || insideTrustedZone) {
                Logx.d("parkgate", "unlocked park in Trusted Area / Sentry OFF -> starting Parked Drain & Overheat watches")
                startNonSentryParkedWatches(
                    deps = deps,
                    status = status,
                    startTimeMs = System.currentTimeMillis(),
                    sentryConfirmed = false,
                )
                watchesStartedUnlocked = true
                if (!btCfg.enabled) return Result.success()
            }
        }

        lastOpenPart = snap.openPart

        // If moving / engine on / odometer or GPS moved after phone disconnected -> extend wait!
        // Require stepIdx >= 1 or positive displacement so stale t+20s end-of-drive telemetry never false-alerts.
        if ((snap.isMovingOrActive && stepIdx >= 1) || carMoved) {
            extendedActive = true
            if (!alertedMoving) {
                val phoneLoc = BtAutoSentryLocation.phoneLocation(applicationContext)
                val phoneWithCar = ValetModeStore.isPhoneWithCar(
                    phoneLat = phoneLoc?.latitude,
                    phoneLon = phoneLoc?.longitude,
                    carLat = snap.carLat,
                    carLon = snap.carLon,
                )
                val provenAway = phoneLoc != null && !phoneWithCar
                val provenMovedWithoutPhone = phoneLoc == null && carMoved && elapsedSec >= 120
                if (provenAway || provenMovedWithoutPhone) {
                    alertedMoving = true
                    Logx.w("parkgate", "car moving without phone (provenAway=$provenAway, carMoved=$carMoved) -> posting Valet? alert")
                    postMovingWithoutPhoneAlert(deviceLabel, valetCfg.autoExtendedWaitMin)
                } else if (phoneWithCar) {
                    alertedMoving = true
                    Logx.d("parkgate", "car moving but phone is within 150m (BT off drive) -> suppressing Valet? alert")
                }
            }
        }

        val activeLimitSec = if (extendedActive) extWindowSec else baseWindowSec

        if (elapsedSec < activeLimitSec) {
            val delaySec = nextAutoPollDelaySec(elapsedSec, extendedActive)
            enqueueAutoFollowUp(
                mac = mac,
                deviceName = deviceLabel,
                disconnectMs = disconnectMs,
                nextStepIdx = stepIdx + 1,
                delaySec = delaySec,
                baseOdo = baselineOdo,
                baseLat = baselineLat,
                baseLon = baselineLon,
                extended = extendedActive,
                alertedMoving = alertedMoving,
                watchesStarted = watchesStartedUnlocked,
                lastOpen = lastOpenPart,
            )
        } else {
            // Timeout reached while still unlocked -> notify with "Lock + Sentry" button (NEVER auto-lock!)
            if (btCfg.enabled) {
                val durationLabel = formatWaitLabel(activeLimitSec / 60)
                val body = if (lastOpenPart != null) {
                    applicationContext.getString(R.string.parkgate_still_open_body, deviceLabel, lastOpenPart, durationLabel)
                } else {
                    applicationContext.getString(R.string.parkgate_still_unlocked_body, deviceLabel, durationLabel)
                }
                Logx.d("parkgate", "automatic ParkGate timeout ($durationLabel) -> posting 'Car still unlocked' with Lock + Sentry action")
                postStillUnlockedNotification(deviceLabel, body)
            }
        }
        return Result.success()
    }

    // =========================================================================
    // Shared helpers: Lock verification, Sentry arming & watch coordination
    // =========================================================================

    private suspend fun sendLockAndVerify(deps: Deps): VehicleStatusBean? {
        val sendRes = com.openzeekr.app.resilience.CloudCommandChain.sendCommand(deps.control, Command.LOCK)
        if (sendRes is CallResult.Err) {
            Logx.w("parkgate", "Command.LOCK failed: ${sendRes.message}")
            return null
        }
        for (waitMs in LOCK_CONFIRM_DELAYS_MS) {
            delay(waitMs)
            when (val st = deps.control.status()) {
                is CallResult.Ok -> {
                    if (st.value.additionalVehicleStatus?.drivingSafetyStatus?.centralLockingStatus == "1") {
                        return st.value
                    }
                }
                is CallResult.Err -> Unit
            }
        }
        return null
    }

    private suspend fun armSentryAndCoordinateWatches(
        deps: Deps,
        status: VehicleStatusBean,
        deviceLabel: String,
        startTimeMs: Long,
        forceArmSentry: Boolean,
        postArmedBanner: Boolean,
    ): Boolean {
        val btCfg = BtAutoSentryStore.get(applicationContext).current()
        val zoneVerdict: BtAutoSentryLocation.ZoneVerdict? = if (forceArmSentry) {
            BtAutoSentryLocation.ZoneVerdict.OutsideZones("forced")
        } else if (btCfg.enabled) {
            val zones = deps.config.current().sentryExclusionZones
            BtAutoSentryLocation.evaluateZones(applicationContext, status, zones)
        } else {
            null
        }
        val outsideZones = zoneVerdict is BtAutoSentryLocation.ZoneVerdict.OutsideZones

        var sentryArmed = false
        when (val ctrl = deps.control.controlState()) {
            is CallResult.Ok -> if (ctrl.value["vstdModeState"] == "1") {
                sentryArmed = true
                SentryLockWidget.updateState(applicationContext, armed = true)
            }
            is CallResult.Err -> Unit
        }

        val insideTrustedZone = zoneVerdict is BtAutoSentryLocation.ZoneVerdict.InsideZone
        val manualOffOverride = !forceArmSentry &&
            com.openzeekr.app.carbridge.CarBridgeStore.get(applicationContext).hasRecentManualSentryOff()
        val shouldArmSentry = !sentryArmed && !manualOffOverride && (forceArmSentry || (btCfg.enabled && outsideZones))
        if (manualOffOverride) {
            Logx.d("parkgate", "Skipping Cloud SENTINEL_ON: driver manually turned Sentry OFF in P")
        }
        if (shouldArmSentry) {
            when (val res = com.openzeekr.app.resilience.CloudCommandChain.sendCommand(deps.control, Command.SENTINEL_ON)) {
                is CallResult.Ok -> {
                    val confirmed = confirmSentryArmed(deps.control)
                    sentryArmed = confirmed != SentryConfirm.STILL_OFF
                    if (sentryArmed) {
                        SentryLockWidget.updateState(applicationContext, armed = true)
                        if (postArmedBanner) {
                            AutomationStatusNotifier.postCompleted(
                                context = applicationContext,
                                notificationId = NOTIF_ID_ALERT,
                                category = CarNotificationCategory.SECURITY,
                                title = applicationContext.getString(R.string.bt_sentry_notif_armed_title),
                                body = applicationContext.getString(
                                    if (confirmed == SentryConfirm.CONFIRMED) R.string.bt_sentry_notif_armed_body else R.string.bt_sentry_notif_sent_body,
                                    deviceLabel,
                                ),
                                silent = false,
                            )
                        }
                    } else if (postArmedBanner) {
                        Logx.w("parkgate", "SENTINEL_ON readback still OFF after confirmation delays")
                        AutomationStatusNotifier.postFailure(
                            context = applicationContext,
                            notificationId = NOTIF_ID_ALERT,
                            category = CarNotificationCategory.SECURITY,
                            title = applicationContext.getString(R.string.bt_sentry_notif_failed_title),
                            body = applicationContext.getString(R.string.valet_notif_lock_failed_body, deviceLabel, "Sentry still off"),
                            alertUser = true,
                        )
                    }
                }
                is CallResult.Err -> {
                    Logx.w("parkgate", "SENTINEL_ON failed: ${res.message}")
                    if (res.message != SENTRY_REGION_UNAVAILABLE && postArmedBanner) {
                        AutomationStatusNotifier.postFailure(
                            context = applicationContext,
                            notificationId = NOTIF_ID_ALERT,
                            category = CarNotificationCategory.SECURITY,
                            title = applicationContext.getString(R.string.bt_sentry_notif_failed_title),
                            body = CloudRetryPolicy.friendlyReason(applicationContext, res.message),
                            alertUser = true,
                        )
                    }
                }
            }
        } else if (shouldPostAlreadyArmedBanner(
                alreadyArmed = sentryArmed,
                postArmedBanner = postArmedBanner,
                forceArmSentry = forceArmSentry,
                autoSentryEnabled = btCfg.enabled,
                insideTrustedZone = insideTrustedZone,
            )
        ) {
            Logx.d("parkgate", "Sentry already confirmed armed on car -> posting confirmation banner")
            AutomationStatusNotifier.postCompleted(
                context = applicationContext,
                notificationId = NOTIF_ID_ALERT,
                category = CarNotificationCategory.SECURITY,
                title = applicationContext.getString(R.string.bt_sentry_notif_armed_title),
                body = applicationContext.getString(R.string.bt_sentry_notif_armed_car_body, deviceLabel),
                silent = false,
            )
        } else if (!sentryArmed && !forceArmSentry && btCfg.enabled && postArmedBanner &&
            zoneVerdict is BtAutoSentryLocation.ZoneVerdict.LocationUnavailable
        ) {
            Logx.w("parkgate", "Auto-Sentry skipped: location unavailable with Trusted Areas configured -> notifying user")
            postAutoSentrySkippedWithAction(
                deviceLabel = deviceLabel,
                title = applicationContext.getString(R.string.bt_sentry_notif_skipped_no_loc_title),
                body = applicationContext.getString(R.string.bt_sentry_notif_skipped_no_loc_body, deviceLabel),
            )
        }

        startNonSentryParkedWatches(
            deps = deps,
            status = status,
            startTimeMs = startTimeMs,
            sentryConfirmed = sentryArmed,
        )

        val ntfyCfg = SentryNtfyStore.get(applicationContext).current()
        if (ntfyCfg.enabled && ntfyCfg.isConfigured) {
            SentryNtfyWorker.startParkedWatch(applicationContext)
        }
        return sentryArmed
    }

    private suspend fun startNonSentryParkedWatches(
        deps: Deps,
        status: VehicleStatusBean,
        startTimeMs: Long,
        sentryConfirmed: Boolean,
    ) {
        ParkedDrainWorker.recordBaselineFromParkGate(
            context = applicationContext,
            deps = deps,
            status = status,
            startTimeMs = startTimeMs,
            sentryConfirmed = sentryConfirmed,
        )

        val overheatStore = CabinOverheatStore.get(applicationContext)
        if (overheatStore.current().enabled) {
            overheatStore.resetParkedSession()
            CabinOverheatWorker.startParkedWatch(applicationContext)
        }
    }

    private enum class SentryConfirm { CONFIRMED, STILL_OFF, READBACK_UNAVAILABLE }

    private suspend fun confirmSentryArmed(control: RemoteControlRepository): SentryConfirm {
        var anyRead = false
        for (waitMs in SENTRY_CONFIRM_DELAYS_MS) {
            delay(waitMs)
            when (val r = control.controlState()) {
                is CallResult.Ok -> {
                    anyRead = true
                    if (r.value["vstdModeState"] == "1") return SentryConfirm.CONFIRMED
                }
                is CallResult.Err -> Unit
            }
        }
        return if (anyRead) SentryConfirm.STILL_OFF else SentryConfirm.READBACK_UNAVAILABLE
    }

    // =========================================================================
    // Notifications
    // =========================================================================

    private fun postMovingWithoutPhoneAlert(deviceLabel: String, extWaitMin: Int) {
        if (!AutomationStatusNotifier.canPost(applicationContext)) return
        CarNotifier.ensureChannels(applicationContext)
        val mgr = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val contentPi = PendingIntent.getActivity(
            applicationContext,
            REQ_OPEN_APP,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val valetPi = PendingIntent.getBroadcast(
            applicationContext,
            REQ_ENABLE_VALET,
            Intent(applicationContext, ParkGateActionReceiver::class.java).apply {
                action = ParkGateReceiver.ACTION_ENABLE_VALET
                putExtra(ParkGateReceiver.EXTRA_DEVICE_NAME, deviceLabel)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val body = applicationContext.getString(
            R.string.parkgate_moving_no_phone_body,
            deviceLabel,
            formatWaitLabel(extWaitMin),
        )
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.SECURITY.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(applicationContext.getString(R.string.parkgate_moving_no_phone_title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(contentPi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, applicationContext.getString(R.string.parkgate_action_enable_valet), valetPi)
            .build()
        runCatching { mgr.notify(NOTIF_ID_ALERT, notif) }
    }

    private fun postStillUnlockedNotification(deviceLabel: String, body: String) {
        postAutoSentrySkippedWithAction(
            deviceLabel = deviceLabel,
            title = applicationContext.getString(R.string.parkgate_still_unlocked_title),
            body = body,
        )
    }

    private fun postAutoSentrySkippedWithAction(deviceLabel: String, title: String, body: String) {
        if (!AutomationStatusNotifier.canPost(applicationContext)) return
        CarNotifier.ensureChannels(applicationContext)
        val mgr = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val contentPi = PendingIntent.getActivity(
            applicationContext,
            REQ_OPEN_APP,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val lockPi = PendingIntent.getBroadcast(
            applicationContext,
            REQ_LOCK_AND_SENTRY,
            Intent(applicationContext, ParkGateActionReceiver::class.java).apply {
                action = ParkGateReceiver.ACTION_LOCK_AND_SENTRY
                putExtra(ParkGateReceiver.EXTRA_DEVICE_NAME, deviceLabel)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.SECURITY.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(contentPi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, applicationContext.getString(R.string.parkgate_action_lock_and_sentry), lockPi)
            .build()
        runCatching { mgr.notify(NOTIF_ID_ALERT, notif) }
    }

    private fun postLockFailedWithRetry(id: Int, deviceLabel: String, reason: String, loud: Boolean) {
        if (!AutomationStatusNotifier.canPost(applicationContext)) return
        CarNotifier.ensureChannels(applicationContext)
        val mgr = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val contentPi = PendingIntent.getActivity(
            applicationContext,
            REQ_OPEN_APP,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val lockPi = PendingIntent.getBroadcast(
            applicationContext,
            REQ_LOCK_AND_SENTRY,
            Intent(applicationContext, ParkGateActionReceiver::class.java).apply {
                action = ParkGateReceiver.ACTION_LOCK_AND_SENTRY
                putExtra(ParkGateReceiver.EXTRA_DEVICE_NAME, deviceLabel)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val body = applicationContext.getString(R.string.valet_notif_lock_failed_body, deviceLabel, reason)
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.SECURITY.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(applicationContext.getString(R.string.valet_notif_lock_failed_title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(contentPi)
            .setAutoCancel(true)
            .setSilent(!loud)
            .setPriority(if (loud) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .addAction(0, applicationContext.getString(R.string.parkgate_action_lock_and_sentry), lockPi)
            .build()
        runCatching { mgr.notify(id, notif) }
    }

    private fun postValetAskNotification(deviceLabel: String, settledMin: Int) {
        if (!AutomationStatusNotifier.canPost(applicationContext)) return
        CarNotifier.ensureChannels(applicationContext)
        val mgr = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val contentPi = PendingIntent.getActivity(
            applicationContext,
            REQ_OPEN_APP,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val lockPi = PendingIntent.getBroadcast(
            applicationContext,
            REQ_LOCK_AND_SENTRY,
            Intent(applicationContext, ParkGateActionReceiver::class.java).apply {
                action = ParkGateReceiver.ACTION_LOCK_AND_SENTRY
                putExtra(ParkGateReceiver.EXTRA_DEVICE_NAME, deviceLabel)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val skipPi = PendingIntent.getBroadcast(
            applicationContext,
            REQ_KEEP_UNLOCKED,
            Intent(applicationContext, ParkGateActionReceiver::class.java).apply {
                action = ParkGateReceiver.ACTION_KEEP_UNLOCKED
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val body = applicationContext.getString(R.string.valet_notif_ask_body, settledMin)
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.SECURITY.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(applicationContext.getString(R.string.valet_notif_ask_title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(contentPi)
            .setDeleteIntent(skipPi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, applicationContext.getString(R.string.parkgate_action_lock_and_sentry), lockPi)
            .addAction(0, applicationContext.getString(R.string.valet_action_leave_unlocked), skipPi)
            .build()
        runCatching { mgr.notify(NOTIF_ID_VALET, notif) }
    }

    private fun postSimpleSecurityAlert(id: Int, title: String, body: String, loud: Boolean) {
        if (!AutomationStatusNotifier.canPost(applicationContext)) return
        CarNotifier.ensureChannels(applicationContext)
        val mgr = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val contentPi = PendingIntent.getActivity(
            applicationContext,
            REQ_OPEN_APP,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.SECURITY.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(contentPi)
            .setAutoCancel(true)
            .setSilent(!loud)
            .setPriority(if (loud) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .build()
        runCatching { mgr.notify(id, notif) }
    }

    private fun formatWaitLabel(mins: Int): String =
        if (mins >= 60 && mins % 60 == 0) "${mins / 60} h" else "$mins min"

    private fun nextAutoPollDelaySec(elapsedSec: Int, extended: Boolean): Int = when {
        elapsedSec < 120 -> 20
        elapsedSec < 300 -> 30
        elapsedSec < 600 -> 60
        extended -> 180
        else -> 120
    }

    private fun enqueueAutoFollowUp(
        mac: String,
        deviceName: String,
        disconnectMs: Long,
        nextStepIdx: Int,
        delaySec: Int,
        baseOdo: Double?,
        baseLat: Double?,
        baseLon: Double?,
        extended: Boolean,
        alertedMoving: Boolean,
        watchesStarted: Boolean,
        lastOpen: String?,
    ) {
        val req = OneTimeWorkRequestBuilder<ParkGateWorker>()
            .setInitialDelay(delaySec.toLong(), TimeUnit.SECONDS)
            .setConstraints(NET_CONSTRAINTS)
            .setInputData(
                workDataOf(
                    KEY_MODE to MODE_AUTO_GATE,
                    KEY_MAC to mac,
                    KEY_DEVICE_NAME to deviceName,
                    KEY_DISCONNECT_MS to disconnectMs,
                    KEY_STEP_IDX to nextStepIdx,
                    KEY_BASE_ODO to (baseOdo ?: Double.NaN),
                    KEY_BASE_LAT to (baseLat ?: Double.NaN),
                    KEY_BASE_LON to (baseLon ?: Double.NaN),
                    KEY_EXTENDED to extended,
                    KEY_ALERTED_MOVING to alertedMoving,
                    KEY_WATCHES_STARTED to watchesStarted,
                    KEY_LAST_OPEN to (lastOpen ?: ""),
                ),
            )
            .build()
        WorkManager.getInstance(applicationContext).enqueueUniqueWork(
            WORK_PARK_GATE,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            req,
        )
    }

    companion object {
        private const val KEY_MODE = "mode"
        private const val KEY_MAC = "mac"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_DISCONNECT_MS = "disconnect_ms"
        private const val KEY_STEP_IDX = "step_idx"
        private const val KEY_BASE_ODO = "base_odo"
        private const val KEY_BASE_LAT = "base_lat"
        private const val KEY_BASE_LON = "base_lon"
        private const val KEY_EXTENDED = "extended"
        private const val KEY_ALERTED_MOVING = "alerted_moving"
        private const val KEY_WATCHES_STARTED = "watches_started"
        private const val KEY_LAST_OPEN = "last_open"
        private const val KEY_IMMEDIATE = "immediate"

        private const val MODE_AUTO_GATE = "auto_gate"
        private const val MODE_LOCK_AND_SENTRY = "lock_and_sentry"
        private const val MODE_VALET_LOOP = "valet_loop"
        private const val MODE_VALET_FINISH = "valet_finish"

        internal const val WORK_PARK_GATE = "openzeekr_park_gate"
        internal const val WORK_VALET_LOOP = "openzeekr_valet_loop"
        private const val WORK_LOCK_ACTION = "openzeekr_park_gate_lock"

        private const val NOTIF_ID_PROGRESS = 0x5E60
        internal const val NOTIF_ID_ALERT = 0x5E61
        internal const val NOTIF_ID_VALET = 0x5E62
        internal const val NOTIF_ID_VALET_ACTIVE = 0x5E67
        internal const val NOTIF_ID_VALET_GEOFENCE = 0x5E69
        internal const val NOTIF_ID_VALET_SPEED = 0x5E6A

        private const val REQ_OPEN_APP = 0x5E63
        private const val REQ_LOCK_AND_SENTRY = 0x5E64
        private const val REQ_ENABLE_VALET = 0x5E65
        private const val REQ_KEEP_UNLOCKED = 0x5E66
        private const val REQ_END_VALET = 0x5E68

        private val LOCK_CONFIRM_DELAYS_MS = longArrayOf(3_000L, 4_000L, 5_000L)
        private val SENTRY_CONFIRM_DELAYS_MS = longArrayOf(3_000L, 4_000L, 5_000L)

        private val NET_CONSTRAINTS = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        /**
         * Pure decision for confirming Sentry via notification when `controlState()` reports it is
         * already armed (e.g., armed locally by `OfflineAutoSentry` on the car while the phone had
         * no signal or before the phone's settle timer elapsed).
         */
        internal fun shouldPostAlreadyArmedBanner(
            alreadyArmed: Boolean,
            postArmedBanner: Boolean,
            forceArmSentry: Boolean,
            autoSentryEnabled: Boolean,
            insideTrustedZone: Boolean,
        ): Boolean = alreadyArmed && postArmedBanner && (forceArmSentry || (autoSentryEnabled && !insideTrustedZone))

        /**
         * Posts (or refreshes) the silent ongoing **"Valet Mode active"** status notification
         * with a 1-tap **"End Valet"** action button.
         */
        fun postValetActiveNotification(context: Context, deviceLabel: String) {
            val appCtx = context.applicationContext
            if (!AutomationStatusNotifier.canPost(appCtx)) return
            CarNotifier.ensureChannels(appCtx)
            val mgr = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val cfg = ValetModeStore.get(appCtx).current()
            val contentPi = PendingIntent.getActivity(
                appCtx,
                REQ_OPEN_APP,
                Intent(appCtx, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val endPi = PendingIntent.getBroadcast(
                appCtx,
                REQ_END_VALET,
                Intent(appCtx, ParkGateActionReceiver::class.java).apply {
                    action = ParkGateReceiver.ACTION_STOP_VALET
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val body = appCtx.getString(R.string.valet_notif_active_body, deviceLabel, cfg.settledDelayMin)
            val notif = NotificationCompat.Builder(appCtx, CarNotificationCategory.SECURITY.channelId)
                .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
                .setContentTitle(appCtx.getString(R.string.valet_notif_active_title))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(contentPi)
                .setOngoing(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .addAction(0, appCtx.getString(R.string.valet_action_end_valet), endPi)
                .build()
            runCatching { mgr.notify(NOTIF_ID_VALET_ACTIVE, notif) }
        }

        /**
         * Unified user entry point for enabling Valet Mode from the Security tab, Lock/Home widgets,
         * Quick Panel tile, or "Car moving without phone" notification.
         */
        fun startValetFromUser(
            context: Context,
            deviceName: String? = null,
            initialOdometerKm: Number? = null,
            delaySec: Int = 10,
        ) {
            val appCtx = context.applicationContext
            val valetStore = ValetModeStore.get(appCtx)
            if (valetStore.current().isValetActive) return
            val nowMs = System.currentTimeMillis()
            val cachedStatus = (appCtx as? DepsHolder)?.deps?.vehicleState?.state?.value
            val cloudUpdateRaw = cachedStatus?.updateTime
            val odo = ValetModeStore.selectHandoverOdometer(
                explicitOdoKm = initialOdometerKm,
                cachedOdoKm = cachedStatus?.additionalVehicleStatus?.maintenanceStatus?.odometer,
                cloudUpdateTimeRaw = cloudUpdateRaw,
                nowMs = nowMs,
            )
            val cloudAnchor = BtAutoSentryLocation.extractTrustedCarCoords(cachedStatus?.basicVehicleStatus?.position)
            val liveStatus = com.openzeekr.app.carbridge.CarBridgeStore.get(appCtx).currentLiveStatus()
            val liveAnchor = liveStatus?.let { st ->
                if (st.lat != null && st.lon != null && BtAutoSentryLocation.isValidLatLng(st.lat, st.lon)) {
                    st.lat to st.lon
                } else null
            }
            val phoneLoc = BtAutoSentryLocation.lastKnownPhoneLocation(appCtx, ValetModeStore.HANDOVER_CACHE_MAX_AGE_MS)
            val phoneAnchor = phoneLoc?.let { it.latitude to it.longitude }
            val btConnected = BtAutoSentryStore.get(appCtx).isTargetDeviceConnected(appCtx)
            val lastBtMs = CloudRemoteParkObserver.lastLocalBtActivityMs(appCtx)
            val anchor = ValetModeStore.selectHandoverAnchor(
                liveCarAnchor = liveAnchor,
                liveCarReceivedAtMs = liveStatus?.receivedAtMs ?: 0L,
                cloudAnchor = cloudAnchor,
                cloudUpdateTimeRaw = cloudUpdateRaw,
                phoneAnchor = phoneAnchor,
                phoneFixTimeMs = phoneLoc?.time ?: 0L,
                btConnected = btConnected,
                lastLocalBtActivityMs = lastBtMs,
                nowMs = nowMs,
            )
            val label = deviceName?.takeIf { it.isNotBlank() }
                ?: BtAutoSentryStore.get(appCtx).current().deviceName.ifBlank { "Zeekr" }
            valetStore.startValetSession(
                initialOdometerKm = odo,
                sawBtDisconnect = !btConnected,
                anchorLat = anchor?.first,
                anchorLon = anchor?.second,
                nowMs = nowMs,
            )
            com.openzeekr.app.widget.WidgetConfirmGuard.clearPending(
                appCtx,
                com.openzeekr.app.widget.WidgetConfirmGuard.GuardedAction.VALET,
            )
            AutomationStatusNotifier.dismiss(appCtx, NOTIF_ID_ALERT)
            cancelAutomaticGate(appCtx)
            postValetActiveNotification(appCtx, label)
            enqueueValetPoll(appCtx, label, delaySec = delaySec, append = false)
            val ntfyCfg = SentryNtfyStore.get(appCtx).current()
            if (ntfyCfg.enabled && ntfyCfg.isConfigured) {
                SentryNtfyWorker.startParkedWatch(appCtx)
            }
            ValetLockWidget.refreshAll(appCtx)
            com.openzeekr.app.carbridge.CarBridgeStore.get(appCtx).markDirty(valetSessionChange = true)
            com.openzeekr.app.carbridge.CarBridgeSyncWorker.syncNow(appCtx, force = true)
        }

        /**
         * Unified user entry point for manually stopping Valet Mode from the Security tab,
         * ongoing notification ("End Valet"), widgets, or Quick Panel tile.
         */
        fun stopValetFromUser(context: Context, finalOdometerKm: Number? = null): String? {
            val appCtx = context.applicationContext
            val odo = finalOdometerKm ?: (appCtx as? DepsHolder)?.deps?.vehicleState?.state?.value
                ?.additionalVehicleStatus?.maintenanceStatus?.odometer
            val summary = ValetModeStore.get(appCtx).finishValetSession(odo)
            com.openzeekr.app.widget.WidgetConfirmGuard.clearPending(
                appCtx,
                com.openzeekr.app.widget.WidgetConfirmGuard.GuardedAction.VALET,
            )
            cancelValetLoop(appCtx)
            ValetLockWidget.refreshAll(appCtx)
            com.openzeekr.app.carbridge.CarBridgeStore.get(appCtx).markDirty(valetSessionChange = true)
            com.openzeekr.app.carbridge.CarBridgeSyncWorker.syncNow(appCtx, force = true)
            return summary
        }

        fun enqueueDisconnectGate(
            context: Context,
            mac: String,
            deviceName: String,
            immediate: Boolean = false,
        ) {
            val appCtx = context.applicationContext
            val valetStore = ValetModeStore.get(appCtx)
            if (valetStore.current().isValetActive) {
                valetStore.markBtDisconnected()
                enqueueValetPoll(appCtx, deviceName, delaySec = 10, append = false)
                return
            }
            val req = OneTimeWorkRequestBuilder<ParkGateWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(
                    workDataOf(
                        KEY_MODE to MODE_AUTO_GATE,
                        KEY_MAC to mac.trim(),
                        KEY_DEVICE_NAME to deviceName.trim(),
                        KEY_DISCONNECT_MS to System.currentTimeMillis(),
                        KEY_STEP_IDX to 0,
                        KEY_IMMEDIATE to immediate,
                    ),
                )
                .build()
            WorkManager.getInstance(appCtx).enqueueUniqueWork(
                WORK_PARK_GATE,
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        fun enqueueValetPoll(
            context: Context,
            deviceName: String = "Zeekr",
            delaySec: Int = 0,
            append: Boolean = false,
        ) {
            val builder = OneTimeWorkRequestBuilder<ParkGateWorker>()
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(
                    workDataOf(
                        KEY_MODE to MODE_VALET_LOOP,
                        KEY_DEVICE_NAME to deviceName,
                    ),
                )
            if (delaySec > 0) {
                builder.setInitialDelay(delaySec.toLong(), TimeUnit.SECONDS)
            } else {
                builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_VALET_LOOP,
                if (append) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE,
                builder.build(),
            )
        }

        fun enqueueExplicitLockAndSentry(context: Context, deviceName: String = "Zeekr") {
            val req = OneTimeWorkRequestBuilder<ParkGateWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(
                    workDataOf(
                        KEY_MODE to MODE_LOCK_AND_SENTRY,
                        KEY_DEVICE_NAME to deviceName,
                    ),
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_LOCK_ACTION,
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        fun enqueueValetReconnectFinish(context: Context) {
            val req = OneTimeWorkRequestBuilder<ParkGateWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(workDataOf(KEY_MODE to MODE_VALET_FINISH))
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_VALET_LOOP,
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        fun cancelAutomaticGate(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_PARK_GATE)
            AutomationStatusNotifier.dismiss(context, NOTIF_ID_ALERT)
        }

        fun cancelValetLoop(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_VALET_LOOP)
            AutomationStatusNotifier.dismiss(context, NOTIF_ID_VALET)
            AutomationStatusNotifier.dismiss(context, NOTIF_ID_VALET_ACTIVE)
            AutomationStatusNotifier.dismiss(context, NOTIF_ID_VALET_GEOFENCE)
            AutomationStatusNotifier.dismiss(context, NOTIF_ID_VALET_SPEED)
        }
    }
}
