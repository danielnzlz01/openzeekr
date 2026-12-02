package com.openzeekr.app.parkeddrain

import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.openzeekr.app.Deps
import com.openzeekr.app.DepsHolder
import com.openzeekr.app.R
import com.openzeekr.app.btautosentry.BtAutoSentryLocation
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.btautosentry.SentryLockWidget
import com.openzeekr.app.net.model.VehicleStatusBean
import com.openzeekr.app.overheat.CabinOverheatWorker
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.resilience.AutomationStatusNotifier
import com.openzeekr.app.resilience.CloudRetryPolicy
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.CarNotifier
import com.openzeekr.app.util.Logx
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Passive, zero-extra-wake-up Parked Drain Tracker worker + live-status observer.
 *
 * Lifecycle:
 *  - On car Bluetooth disconnect ([enqueueParkStart], +15 s settle delay): captures one start
 *    snapshot (SOC, range, odometer, ambient temp, Trusted Area, Sentry state).
 *  - While parked: NEVER wakes the car on a timer; passively observes snapshots whenever the user
 *    opens OpenZeekr ([onLiveStatus]) or other automations refresh status.
 *  - On car Bluetooth reconnect ([enqueueParkEnd], +20 s walk-by debounce): ignores brief walk-by
 *    BT blips if BT already dropped again while still parked; otherwise captures one end snapshot,
 *    excludes charging/brief stops/odometer jumps, and saves the completed parked drain session.
 */
class ParkedDrainWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        CarNotifier.ensureChannels(applicationContext)
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.CHARGING.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(applicationContext.getString(R.string.drain_checking))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .build()
        return ForegroundInfo(NOTIF_ID_PROGRESS, notif)
    }

    override suspend fun doWork(): Result {
        val deps = (applicationContext as? DepsHolder)?.deps ?: return Result.failure()
        val store = ParkedDrainStore.get(applicationContext)
        val cfg = store.current()
        if (!cfg.enabled) return Result.success()

        val secrets = deps.config.current()
        if (secrets.vin.isBlank() || !secrets.cloudReady) return Result.success()

        val mode = inputData.getString(KEY_MODE).orEmpty()
        val retryAttempt = inputData.getInt(KEY_RETRY_ATTEMPT, 0).coerceAtLeast(0)
        val eventTimeMs = inputData.getLong(KEY_EVENT_TIME_MS, System.currentTimeMillis())

        return when (mode) {
            MODE_START -> handleParkStart(deps, store, eventTimeMs, retryAttempt)
            MODE_END -> handleParkEnd(deps, store, eventTimeMs, retryAttempt)
            else -> Result.success()
        }
    }

    private suspend fun handleParkStart(
        deps: Deps,
        store: ParkedDrainStore,
        disconnectTimeMs: Long,
        retryAttempt: Int,
    ): Result {
        // If user already reconnected to the car before the settle delay elapsed, skip starting a park.
        if (BtAutoSentryStore.get(applicationContext).isTargetDeviceConnected(applicationContext)) {
            Logx.d("parkdrain", "start cancelled: car BT already reconnected")
            return Result.success()
        }

        val nowMs = System.currentTimeMillis()
        val timeStr = ZonedDateTime.now().toLocalTime().format(TIME_FMT)
        val liveResult = deps.control.status()
        val status = when (liveResult) {
            is CallResult.Ok -> liveResult.value
            is CallResult.Err -> {
                // Fall back to fresh foreground cache (< 5 min old) if phone/car is temporarily offline.
                val cached = deps.vehicleState.state.value
                val cachedAgeMs = cached?.updateTime?.let { nowMs - it } ?: Long.MAX_VALUE
                if (cached != null && cachedAgeMs in 0..MAX_CACHED_START_AGE_MS) {
                    Logx.d("parkdrain", "start offline (${liveResult.message}) -> using fresh cached status")
                    cached
                } else {
                    // Preserve a pending active park so when network returns we can still capture start SOC.
                    val existing = store.current().activeSession
                    if (existing == null) {
                        store.update {
                            it.copy(
                                activeSession = ActiveParkSession(startTimeMs = disconnectTimeMs),
                                lastSummary = applicationContext.getString(R.string.drain_status_started_pending, timeStr),
                            )
                        }
                    }
                    val nextDelay = if (CloudRetryPolicy.isTransient(liveResult.message)) {
                        START_END_RETRY_SEC.getOrNull(retryAttempt)
                    } else {
                        null
                    }
                    if (nextDelay != null) {
                        Logx.w("parkdrain", "start status failed (${liveResult.message}) -> retry #${retryAttempt + 1} in ${nextDelay}s")
                        enqueueParkStart(applicationContext, disconnectTimeMs, delaySec = nextDelay, retryAttempt = retryAttempt + 1)
                    }
                    return Result.success()
                }
            }
        }

        val sentryConfirmed = fetchSentryArmedBestEffort(deps)
        startOrRefreshActivePark(applicationContext, deps, store, status, disconnectTimeMs, sentryConfirmed)
        return Result.success()
    }

    private suspend fun handleParkEnd(
        deps: Deps,
        store: ParkedDrainStore,
        reconnectTimeMs: Long,
        retryAttempt: Int,
    ): Result {
        val active = store.current().activeSession ?: return Result.success()
        val nowMs = System.currentTimeMillis()

        // Guard against stale late ends (> 5 min after reconnect) so driving drain never leaks into parked drain!
        if ((nowMs - reconnectTimeMs) > MAX_END_FINALIZE_LAG_MS) {
            Logx.w("parkdrain", "skipping stale end (${(nowMs - reconnectTimeMs) / 1000}s after reconnect)")
            store.update {
                it.copy(
                    activeSession = null,
                    lastSummary = applicationContext.getString(R.string.drain_status_excluded_drove),
                )
            }
            return Result.success()
        }

        val btConnected = BtAutoSentryStore.get(applicationContext).isTargetDeviceConnected(applicationContext)

        val status = when (val r = deps.control.status()) {
            is CallResult.Ok -> r.value
            is CallResult.Err -> {
                val nextDelay = if (CloudRetryPolicy.isTransient(r.message)) {
                    START_END_RETRY_SEC.getOrNull(retryAttempt)
                } else {
                    null
                }
                if (nextDelay != null && (nowMs - reconnectTimeMs + nextDelay * 1000L) <= MAX_END_FINALIZE_LAG_MS) {
                    Logx.w("parkdrain", "end status failed (${r.message}) -> retry #${retryAttempt + 1} in ${nextDelay}s")
                    store.update { cfg ->
                        cfg.copy(activeSession = cfg.activeSession?.copy(pendingEndAtMs = reconnectTimeMs))
                    }
                    enqueueParkEnd(applicationContext, reconnectTimeMs, delaySec = nextDelay, retryAttempt = retryAttempt + 1)
                } else {
                    Logx.w("parkdrain", "end status unavailable offline (${r.message}) -> leaving active park until next live refresh")
                }
                return Result.success()
            }
        }

        val isDriving = CabinOverheatWorker.isVehicleActive(
            speed = status.basicVehicleStatus?.speed,
            engineStatus = status.basicVehicleStatus?.engineStatus,
            usageMode = status.basicVehicleStatus?.usageMode,
        )
        // Walk-by BT glitch protection: if BT already disconnected again AND car is still parked, keep park running!
        if (!btConnected && !isDriving) {
            Logx.d("parkdrain", "brief walk-by BT blip (BT disconnected & car still parked) -> keeping active park")
            onLiveStatus(applicationContext, status)
            return Result.success()
        }

        val effectiveEndMs = reconnectTimeMs.coerceAtLeast(active.startTimeMs)
        finalizeActiveWithStatus(applicationContext, store, active, status, endTimeMs = effectiveEndMs)
        return Result.success()
    }

    companion object {
        private const val KEY_MODE = "mode"
        private const val KEY_RETRY_ATTEMPT = "retry_attempt"
        private const val KEY_EVENT_TIME_MS = "event_time_ms"
        private const val MODE_START = "start"
        private const val MODE_END = "end"
        private const val WORK_START = "parked_drain_start"
        private const val WORK_END = "parked_drain_end"
        private const val NOTIF_ID_PROGRESS = 42_910
        internal const val NOTIF_ID_DRAIN_ALERT = 42_911

        private const val START_SETTLE_DELAY_SEC = 15
        private const val END_DEBOUNCE_DELAY_SEC = 20
        private const val MAX_CACHED_START_AGE_MS = 5 * 60_000L
        private const val MAX_END_FINALIZE_LAG_MS = 5 * 60_000L
        private val START_END_RETRY_SEC = intArrayOf(30, 60, 120)

        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
        private val NET_CONSTRAINTS = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        fun cancelPendingWork(context: Context) {
            val wm = WorkManager.getInstance(context.applicationContext)
            wm.cancelUniqueWork(WORK_START)
            wm.cancelUniqueWork(WORK_END)
        }

        fun enqueueParkStart(
            context: Context,
            eventTimeMs: Long = System.currentTimeMillis(),
            delaySec: Int = START_SETTLE_DELAY_SEC,
            retryAttempt: Int = 0,
        ) {
            val wm = WorkManager.getInstance(context.applicationContext)
            wm.cancelUniqueWork(WORK_END)
            val req = OneTimeWorkRequestBuilder<ParkedDrainWorker>()
                .setConstraints(NET_CONSTRAINTS)
                .setInitialDelay(delaySec.toLong(), TimeUnit.SECONDS)
                .setInputData(
                    workDataOf(
                        KEY_MODE to MODE_START,
                        KEY_EVENT_TIME_MS to eventTimeMs,
                        KEY_RETRY_ATTEMPT to retryAttempt,
                    ),
                )
                .build()
            wm.enqueueUniqueWork(
                WORK_START,
                if (retryAttempt > 0) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        fun enqueueParkEnd(
            context: Context,
            eventTimeMs: Long = System.currentTimeMillis(),
            delaySec: Int = END_DEBOUNCE_DELAY_SEC,
            retryAttempt: Int = 0,
        ) {
            val wm = WorkManager.getInstance(context.applicationContext)
            wm.cancelUniqueWork(WORK_START)
            val req = OneTimeWorkRequestBuilder<ParkedDrainWorker>()
                .setConstraints(NET_CONSTRAINTS)
                .setInitialDelay(delaySec.toLong(), TimeUnit.SECONDS)
                .setInputData(
                    workDataOf(
                        KEY_MODE to MODE_END,
                        KEY_EVENT_TIME_MS to eventTimeMs,
                        KEY_RETRY_ATTEMPT to retryAttempt,
                    ),
                )
                .build()
            wm.enqueueUniqueWork(
                WORK_END,
                if (retryAttempt > 0) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        /**
         * Direct on-demand check called by the UI button in [ParkedDrainSection].
         * Updates the active park (or starts one immediately if the car is already parked),
         * returning a fresh summary string for immediate snackbar + card feedback.
         */
        suspend fun refreshNow(context: Context, deps: Deps): String {
            val appCtx = context.applicationContext
            val store = ParkedDrainStore.get(appCtx)
            val secrets = deps.config.current()
            if (secrets.vin.isBlank() || !secrets.cloudReady) {
                val msg = appCtx.getString(R.string.drain_status_not_ready)
                store.update { it.copy(lastSummary = msg) }
                return msg
            }

            val timeStr = ZonedDateTime.now().toLocalTime().format(TIME_FMT)
            val status = when (val r = deps.control.status()) {
                is CallResult.Ok -> r.value
                is CallResult.Err -> {
                    val reason = CloudRetryPolicy.friendlyReason(appCtx, r.message)
                    val msg = appCtx.getString(R.string.drain_status_offline, timeStr, reason)
                    store.update { it.copy(lastSummary = msg) }
                    return msg
                }
            }
            val sentryConfirmed = fetchSentryArmedBestEffort(deps)
            val driving = CabinOverheatWorker.isVehicleActive(
                speed = status.basicVehicleStatus?.speed,
                engineStatus = status.basicVehicleStatus?.engineStatus,
                usageMode = status.basicVehicleStatus?.usageMode,
            )

            val existing = store.current().activeSession
            if (existing != null) {
                if (driving) {
                    finalizeActiveWithStatus(appCtx, store, existing, status, endTimeMs = System.currentTimeMillis())
                } else {
                    onLiveStatus(appCtx, status, sentryConfirmed)
                }
                return store.current().lastSummary
            }

            if (driving) {
                val soc = extractSocPct(status)?.roundToInt() ?: 0
                val msg = appCtx.getString(R.string.drain_status_active_driving, soc, timeStr)
                store.update { it.copy(lastSummary = msg) }
                return msg
            }

            // Car is parked and no active session yet -> start tracking right now so user sees live tracking immediately!
            startOrRefreshActivePark(
                appCtx = appCtx,
                deps = deps,
                store = store,
                status = status,
                startTimeMs = System.currentTimeMillis(),
                sentryConfirmed = sentryConfirmed,
            )
            return store.current().lastSummary
        }

        /**
         * Passive observer called whenever foreground [com.openzeekr.app.remote.VehicleStatusHolder]
         * receives a fresh [VehicleStatusBean]. Zero extra cloud calls!
         */
        fun onLiveStatus(
            context: Context,
            status: VehicleStatusBean,
            sentryConfirmed: Boolean? = null,
        ) {
            val appCtx = context.applicationContext
            val store = ParkedDrainStore.get(appCtx)
            val cfg = store.current()
            if (!cfg.enabled) return
            val active = cfg.activeSession ?: return

            val nowMs = System.currentTimeMillis()
            val timeStr = ZonedDateTime.now().toLocalTime().format(TIME_FMT)
            val soc = extractSocPct(status)
            val rangeKm = extractRangeKm(status)
            val extTemp = status.additionalVehicleStatus?.climateStatus?.exteriorTemp?.trim()?.toDoubleOrNull()
            val intTemp = status.additionalVehicleStatus?.climateStatus?.interiorTemp?.trim()?.toDoubleOrNull()
            val odo = status.additionalVehicleStatus?.maintenanceStatus?.odometer
            val elec = status.additionalVehicleStatus?.electricVehicleStatus
            val isChargingNow = elec?.chargingActive == true || elec?.pluggedIn == true
            val isDriving = CabinOverheatWorker.isVehicleActive(
                speed = status.basicVehicleStatus?.speed,
                engineStatus = status.basicVehicleStatus?.engineStatus,
                usageMode = status.basicVehicleStatus?.usageMode,
            )
            val odometerJumped = active.startOdometerKm != null && odo != null &&
                (odo - active.startOdometerKm) > ParkedDrainStore.MAX_PARKED_ODOMETER_DRIFT_KM
            val resolvedSentry = sentryConfirmed ?: (SentryLockWidget.lastConfirmedArmed(appCtx) == true)

            // If we were waiting for an offline start snapshot, backfill startSocPct cleanly before anything else.
            if (active.startSocPct == null && soc != null && !isDriving) {
                val updated = active.copy(
                    startSocPct = soc,
                    startRangeKm = rangeKm,
                    startExteriorTempC = extTemp,
                    startInteriorTempC = intTemp,
                    startOdometerKm = odo,
                    lastUpdateTimeMs = active.startTimeMs,
                    lastSocPct = soc,
                    lastRangeKm = rangeKm,
                    lastExteriorTempC = extTemp,
                    lastOdometerKm = odo,
                    sentryArmed = active.sentryArmed || resolvedSentry,
                    wasCharged = active.wasCharged || isChargingNow,
                )
                store.update {
                    it.copy(
                        activeSession = updated,
                        lastSummary = appCtx.getString(R.string.drain_status_started, soc.roundToInt(), timeStr),
                    )
                }
                return
            }

            // If the car started driving (even with phone BT off!) or odometer jumped, finalize automatically!
            if (isDriving || odometerJumped) {
                finalizeActiveWithStatus(appCtx, store, active, status, endTimeMs = nowMs)
                return
            }

            val startSoc = active.startSocPct
            val charged = active.wasCharged || isChargingNow || (startSoc != null && soc != null && soc > startSoc + 0.5)
            val sentryOn = active.sentryArmed || resolvedSentry

            val alert = if (cfg.highDrainAlertEnabled) {
                ParkedDrainStore.evaluateHighDrainAlert(
                    startSocPct = startSoc,
                    currentSocPct = soc,
                    durationMs = active.elapsedMs(nowMs),
                    wasCharged = charged,
                    alreadyAlerted = active.highDrainAlerted,
                    sentryArmed = sentryOn,
                    thresholdPctPerHour = cfg.highDrainPctPerHour,
                )
            } else {
                null
            }
            if (alert != null) {
                postHighDrainNotification(appCtx, alert)
            }

            val updated = active.copy(
                lastUpdateTimeMs = nowMs,
                lastSocPct = soc ?: active.lastSocPct,
                lastRangeKm = rangeKm ?: active.lastRangeKm,
                lastExteriorTempC = extTemp ?: active.lastExteriorTempC,
                lastOdometerKm = odo ?: active.lastOdometerKm,
                sentryArmed = sentryOn,
                wasCharged = charged,
                highDrainAlerted = active.highDrainAlerted || alert != null,
                pendingEndAtMs = 0L,
            )
            val summary = if (charged) {
                appCtx.getString(R.string.drain_active_charged)
            } else if (updated.startSocPct != null && updated.lastSocPct != null) {
                val drop = (updated.startSocPct - updated.lastSocPct).coerceAtLeast(0.0).roundToInt()
                appCtx.getString(
                    R.string.drain_status_updated,
                    ParkedDrainStore.formatDuration(updated.elapsedMs(nowMs)),
                    updated.startSocPct.roundToInt(),
                    updated.lastSocPct.roundToInt(),
                    drop,
                    timeStr,
                )
            } else {
                cfg.lastSummary
            }
            store.update { it.copy(activeSession = updated, lastSummary = summary) }
        }

        internal suspend fun recordBaselineFromParkGate(
            context: Context,
            deps: Deps,
            status: VehicleStatusBean,
            startTimeMs: Long,
            sentryConfirmed: Boolean?,
        ) {
            val appCtx = context.applicationContext
            val store = ParkedDrainStore.get(appCtx)
            if (!store.current().enabled) return
            startOrRefreshActivePark(appCtx, deps, store, status, startTimeMs, sentryConfirmed)
        }

        private suspend fun startOrRefreshActivePark(
            appCtx: Context,
            deps: Deps,
            store: ParkedDrainStore,
            status: VehicleStatusBean,
            startTimeMs: Long,
            sentryConfirmed: Boolean?,
        ) {
            val existing = store.current().activeSession
            val odo = status.additionalVehicleStatus?.maintenanceStatus?.odometer
            // If an active session already exists for the exact same parked car (odometer unchanged),
            // preserve the original start time & start SOC instead of resetting on a second BT drop!
            if (existing != null && existing.startSocPct != null) {
                val sameSpot = existing.startOdometerKm == null || odo == null ||
                    kotlin.math.abs(odo - existing.startOdometerKm) <= ParkedDrainStore.MAX_PARKED_ODOMETER_DRIFT_KM
                if (sameSpot) {
                    Logx.d("parkdrain", "active park already running at same odometer -> updating live snapshot instead of resetting")
                    onLiveStatus(appCtx, status, sentryConfirmed)
                    return
                }
            }

            val soc = extractSocPct(status)
            val rangeKm = extractRangeKm(status)
            val climate = status.additionalVehicleStatus?.climateStatus
            val extTemp = climate?.exteriorTemp?.trim()?.toDoubleOrNull()
            val intTemp = climate?.interiorTemp?.trim()?.toDoubleOrNull()
            val elec = status.additionalVehicleStatus?.electricVehicleStatus
            val chargingNow = elec?.chargingActive == true || elec?.pluggedIn == true

            val zones = deps.config.current().sentryExclusionZones
            val zoneLabel = if (zones.isNotEmpty()) {
                when (val v = BtAutoSentryLocation.evaluateZones(appCtx, status, zones)) {
                    is BtAutoSentryLocation.ZoneVerdict.InsideZone -> v.zoneName
                    else -> ""
                }
            } else {
                ""
            }
            val sentryOn = sentryConfirmed ?: (SentryLockWidget.lastConfirmedArmed(appCtx) == true)
            val timeStr = ZonedDateTime.now().toLocalTime().format(TIME_FMT)
            val session = ActiveParkSession(
                startTimeMs = startTimeMs,
                startSocPct = soc,
                startRangeKm = rangeKm,
                startExteriorTempC = extTemp,
                startInteriorTempC = intTemp,
                startOdometerKm = odo,
                lastUpdateTimeMs = startTimeMs,
                lastSocPct = soc,
                lastRangeKm = rangeKm,
                lastExteriorTempC = extTemp,
                lastOdometerKm = odo,
                zoneLabel = zoneLabel,
                sentryArmed = sentryOn,
                overheatTriggered = false,
                wasCharged = chargingNow,
            )
            val summary = if (soc != null) {
                appCtx.getString(R.string.drain_status_started, soc.roundToInt(), timeStr)
            } else {
                appCtx.getString(R.string.drain_status_started_pending, timeStr)
            }
            store.update { it.copy(activeSession = session, lastSummary = summary) }
            Logx.d("parkdrain", "park started: soc=$soc%, zone='$zoneLabel', sentry=$sentryOn, charging=$chargingNow")
        }

        private fun finalizeActiveWithStatus(
            appCtx: Context,
            store: ParkedDrainStore,
            active: ActiveParkSession,
            status: VehicleStatusBean,
            endTimeMs: Long,
        ) {
            val endSoc = extractSocPct(status) ?: active.lastSocPct
            val endRange = extractRangeKm(status) ?: active.lastRangeKm
            val endExtTemp = status.additionalVehicleStatus?.climateStatus?.exteriorTemp?.trim()?.toDoubleOrNull()
                ?: active.lastExteriorTempC
            val endOdo = status.additionalVehicleStatus?.maintenanceStatus?.odometer ?: active.lastOdometerKm
            val elec = status.additionalVehicleStatus?.electricVehicleStatus
            val chargingNow = elec?.chargingActive == true || elec?.pluggedIn == true
            val timeStr = ZonedDateTime.now().toLocalTime().format(TIME_FMT)

            if (endSoc == null) {
                store.update { it.copy(activeSession = null) }
                return
            }

            val outcome = ParkedDrainStore.finalizeSession(
                active = active,
                endTimeMs = endTimeMs,
                endSocPct = endSoc,
                endRangeKm = endRange,
                endExteriorTempC = endExtTemp,
                endOdometerKm = endOdo,
                wasChargedNow = chargingNow,
            )

            when (outcome) {
                is FinalizeParkOutcome.Recorded -> {
                    val rec = outcome.session
                    val cfg = store.current()
                    if (cfg.highDrainAlertEnabled) {
                        val alert = ParkedDrainStore.evaluateHighDrainAlert(
                            startSocPct = rec.startSocPct,
                            currentSocPct = rec.endSocPct,
                            durationMs = rec.durationMs,
                            wasCharged = false,
                            alreadyAlerted = active.highDrainAlerted,
                            sentryArmed = rec.sentryArmed,
                            thresholdPctPerHour = cfg.highDrainPctPerHour,
                        )
                        if (alert != null) postHighDrainNotification(appCtx, alert)
                    }
                    val summary = appCtx.getString(
                        R.string.drain_status_recorded,
                        ParkedDrainStore.formatDuration(rec.durationMs),
                        rec.startSocPct.roundToInt(),
                        rec.endSocPct.roundToInt(),
                        rec.drainSocPct.roundToInt(),
                        rec.drainPctPerHour,
                    )
                    store.update {
                        it.copy(
                            activeSession = null,
                            history = (listOf(rec) + it.history).take(ParkedDrainStore.MAX_HISTORY),
                            lastSummary = summary,
                        )
                    }
                    Logx.d("parkdrain", "park recorded: $summary (sentry=${rec.sentryArmed}, overheat=${rec.overheatTriggered})")
                }

                FinalizeParkOutcome.DiscardCharged -> {
                    store.update {
                        it.copy(
                            activeSession = null,
                            lastSummary = appCtx.getString(R.string.drain_status_excluded_charged, timeStr),
                        )
                    }
                    Logx.d("parkdrain", "park ended: excluded (charging detected)")
                }

                FinalizeParkOutcome.DiscardTooShort -> {
                    store.update {
                        it.copy(
                            activeSession = null,
                            lastSummary = appCtx.getString(R.string.drain_status_excluded_short),
                        )
                    }
                    Logx.d("parkdrain", "park ended: discarded (< 15 min)")
                }

                FinalizeParkOutcome.DiscardDroveAway -> {
                    store.update {
                        it.copy(
                            activeSession = null,
                            lastSummary = appCtx.getString(R.string.drain_status_excluded_drove),
                        )
                    }
                    Logx.d("parkdrain", "park ended: discarded (odometer jumped before end snapshot)")
                }

                FinalizeParkOutcome.DiscardNoStartSoc -> {
                    store.update { it.copy(activeSession = null) }
                }
            }
        }

        private suspend fun fetchSentryArmedBestEffort(deps: Deps): Boolean? =
            when (val r = deps.control.controlState()) {
                is CallResult.Ok -> r.value["vstdModeState"] == "1"
                is CallResult.Err -> null
            }

        private fun postHighDrainNotification(context: Context, alert: HighDrainAlert) {
            val sentryLabel = context.getString(
                if (alert.sentryArmed) R.string.drain_tag_sentry_on else R.string.drain_tag_sentry_off,
            )
            AutomationStatusNotifier.postFailure(
                context = context,
                notificationId = NOTIF_ID_DRAIN_ALERT,
                category = CarNotificationCategory.CHARGING,
                title = context.getString(R.string.drain_notif_title),
                body = context.getString(
                    R.string.drain_notif_body,
                    alert.drainSocPct.roundToInt(),
                    ParkedDrainStore.formatDuration(alert.durationMs),
                    alert.ratePctPerHour,
                    sentryLabel,
                ),
                alertUser = true,
            )
        }

        internal fun extractSocPct(status: VehicleStatusBean): Double? {
            val ev = status.additionalVehicleStatus?.electricVehicleStatus
            return ev?.stateOfCharge?.trim()?.toDoubleOrNull()
                ?: ev?.chargeLevel?.trim()?.toDoubleOrNull()
        }

        internal fun extractRangeKm(status: VehicleStatusBean): Double? {
            val ev = status.additionalVehicleStatus?.electricVehicleStatus
            return ev?.distanceToEmptyOnBatteryOnly?.trim()?.takeIf { it.isNotBlank() && it != "0" }?.toDoubleOrNull()
                ?: status.basicVehicleStatus?.distanceToEmpty?.trim()?.takeIf { it.isNotBlank() && it != "0" }?.toDoubleOrNull()
        }
    }
}
