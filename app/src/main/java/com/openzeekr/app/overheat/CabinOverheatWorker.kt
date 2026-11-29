package com.openzeekr.app.overheat

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.openzeekr.app.Deps
import com.openzeekr.app.DepsHolder
import com.openzeekr.app.R
import com.openzeekr.app.autosunshade.AutoSunshadeStore
import com.openzeekr.app.autosunshade.SolarCalculator
import com.openzeekr.app.btautosentry.BtAutoSentryLocation
import com.openzeekr.app.net.model.ServiceParameter
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.resilience.AutomationStatusNotifier
import com.openzeekr.app.resilience.CloudRetryPolicy
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.CarNotifier
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.delay
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Periodic / on-demand worker enforcing Two-Stage Cabin Overheat Protection while parked.
 *
 * Security & safety invariants:
 *  - Window cracking (`Command.WINDOW_VENT`) is **strictly confined** to verified Trusted Areas
 *    (`ZoneVerdict.InsideZone`) AND verified dry weather (`RainCheckClient.isCurrentlyDry`).
 *  - Outside Trusted Areas (or when GPS is unavailable — fail-closed), windows are **never**
 *    cracked; only sealed-cabin A/C (`Command.CLIMATE_ZAF`) runs at Stage 2.
 *  - If rain starts while windows are vented, `CloseWindowsRainRescue` seals the windows
 *    immediately with an urgent bounded retry loop + 1-tap `Close windows now` fallback banner.
 *  - Active only during solar daylight (Sunrise -> Sunset) using the same [SolarCalculator] and
 *    [AutoSunshadeStore] offsets configured for Auto Sunshade so the car is never woken at night.
 */
class CabinOverheatWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        CarNotifier.ensureChannels(applicationContext)
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.SECURITY.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(applicationContext.getString(R.string.overheat_notif_checking))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .build()
        return ForegroundInfo(NOTIF_ID_PROGRESS, notif)
    }

    override suspend fun doWork(): Result {
        val deps = (applicationContext as? DepsHolder)?.deps ?: return Result.failure()
        val store = CabinOverheatStore.get(applicationContext)
        val secrets = deps.config.current()
        if (secrets.vin.isBlank() || !secrets.cloudReady) return Result.success()

        if (inputData.getBoolean(KEY_URGENT_CLOSE, false)) {
            val retryAttempt = inputData.getInt(KEY_RETRY_ATTEMPT, 0).coerceAtLeast(0)
            val zoneName = inputData.getString(KEY_ZONE_NAME).orEmpty()
            return runUrgentWindowClose(deps, store, retryAttempt, zoneName)
        }

        val cfg = store.current()
        val isManual = inputData.getBoolean(KEY_MANUAL, false)
        if (!cfg.enabled && !isManual) return Result.success()

        val sunshadeStore = AutoSunshadeStore.get(applicationContext)
        val sunshadeCfg = sunshadeStore.current()
        val nowZoned = ZonedDateTime.now()
        val nowLocal = nowZoned.toLocalTime()
        val timeStr = nowLocal.format(TIME_FMT)
        if (!isManual) {
            val fastCoords = resolveSolarCoords(sunshadeStore, deps.vehicleState.state.value?.basicVehicleStatus?.position)
            val solar = SolarCalculator.evaluate(
                now = nowZoned,
                latDeg = fastCoords?.first ?: Double.NaN,
                lonDeg = fastCoords?.second ?: Double.NaN,
                sunriseOffsetMin = sunshadeCfg.sunriseOffsetMin,
                sunsetOffsetMin = sunshadeCfg.sunsetOffsetMin,
            )
            if (solar.desiredAction != SolarCalculator.SunshadeAction.CLOSE) {
                Logx.d(
                    "overheat",
                    "outside solar daylight (${solar.today.sunrise.toLocalTime()}..${solar.today.sunset.toLocalTime()}) -> skipping",
                )
                return Result.success()
            }
        }

        val status = when (val st = deps.control.status()) {
            is CallResult.Ok -> st.value
            is CallResult.Err -> {
                Logx.w("overheat", "status fetch failed: ${st.message}")
                val reason = CloudRetryPolicy.friendlyReason(applicationContext, st.message)
                store.update {
                    it.copy(
                        lastSummary = applicationContext.getString(
                            R.string.overheat_status_offline,
                            timeStr,
                            reason,
                        ),
                    )
                }
                return Result.success()
            }
        }

        // Abort if the vehicle is actively driving / running.
        val speed = status.basicVehicleStatus?.speed ?: 0
        val usageMode = status.basicVehicleStatus?.usageMode.orEmpty()
        if (speed > 0 || usageMode == "1" || usageMode.equals("DRIVING", ignoreCase = true)) {
            Logx.d("overheat", "vehicle active (speed=$speed, usageMode=$usageMode) -> skipping")
            return Result.success()
        }

        val climate = status.additionalVehicleStatus?.climateStatus
        val interiorC = climate?.interiorTemp?.trim()?.toDoubleOrNull() ?: Double.NaN
        val windowsVented = climate?.windowsOpen == true || climate?.windowsVenting == true
        val ev = status.additionalVehicleStatus?.electricVehicleStatus
        val soc = ev?.chargeLevel?.trim()?.toIntOrNull() ?: ev?.stateOfCharge?.trim()?.toIntOrNull()
        val nowMs = System.currentTimeMillis()

        // Detect manual override: if we fired Stage 2 A/C within the last 12 min (AC.duration=15m)
        // and the car now reports acOn == false, the user turned A/C off manually -> 1h grace!
        val effectiveGraceUntilMs = if (!isManual &&
            cfg.lastStageActivated == 2 &&
            (nowMs - cfg.lastActionAtMs) in 90_000L..(12 * 60_000L) &&
            climate?.acOn == false
        ) {
            val graceUntil = nowMs + CabinOverheatStore.MANUAL_GRACE_MS
            store.update {
                it.copy(
                    lastStageActivated = 0,
                    manualGraceUntilMs = graceUntil,
                    lastSummary = applicationContext.getString(R.string.overheat_status_manual_grace, timeStr),
                )
            }
            Logx.d("overheat", "detected manual A/C shutoff -> pausing thermal actions for 1h")
            graceUntil
        } else {
            cfg.manualGraceUntilMs
        }

        // Evaluate Trusted Areas (fail-closed: ONLY InsideZone counts as safe for window venting!).
        val zoneVerdict = if (secrets.sentryExclusionZones.isNotEmpty()) {
            BtAutoSentryLocation.evaluateZones(applicationContext, status, secrets.sentryExclusionZones)
        } else {
            BtAutoSentryLocation.ZoneVerdict.OutsideZones("no-zones-configured")
        }
        val insideSafeZone = zoneVerdict is BtAutoSentryLocation.ZoneVerdict.InsideZone
        val zoneName = (zoneVerdict as? BtAutoSentryLocation.ZoneVerdict.InsideZone)?.zoneName.orEmpty()
        val zoneLabel = zoneName.ifBlank { "Trusted Area" }

        // Keep AutoSunshade's cached location fresh whenever the car reports valid GPS.
        val coords = BtAutoSentryLocation.extractTrustedCarCoords(status.basicVehicleStatus?.position)
            ?: resolveSolarCoords(sunshadeStore, status.basicVehicleStatus?.position)
        if (coords != null && BtAutoSentryLocation.extractTrustedCarCoords(status.basicVehicleStatus?.position) != null) {
            sunshadeStore.cacheLocation(coords.first, coords.second)
        }

        // Query Open-Meteo whenever Stage 1 Safe-Zone venting is under consideration OR windows are currently vented.
        val wantsStage1Check = insideSafeZone && cfg.safeZoneVentEnabled &&
            !interiorC.isNaN() && interiorC >= cfg.ventThresholdC && interiorC < cfg.acThresholdC
        val weather = if (coords != null && (wantsStage1Check || windowsVented)) {
            RainCheckClient.checkWeather(coords.first, coords.second)
        } else {
            RainCheckClient.WeatherVerdict.UNKNOWN
        }
        val isDry = weather == RainCheckClient.WeatherVerdict.DRY
        val rainConfirmed = weather == RainCheckClient.WeatherVerdict.WET

        val decision = CabinOverheatStore.decideAction(
            interiorTempC = interiorC,
            isInsideSafeZone = insideSafeZone,
            safeZoneVentEnabled = cfg.safeZoneVentEnabled,
            isDryWeather = isDry,
            ventThresholdC = cfg.ventThresholdC,
            acThresholdC = cfg.acThresholdC,
            socPct = soc,
            minSocPct = cfg.minSocPct,
            cyclesThisPark = if (isManual) 0 else cfg.cyclesThisPark,
            maxCyclesPerPark = cfg.maxCyclesPerPark,
            nowMs = nowMs,
            manualGraceUntilMs = if (isManual) 0L else effectiveGraceUntilMs,
            lastStageActivated = if (isManual) 0 else store.current().lastStageActivated,
            lastActionAtMs = if (isManual) 0L else cfg.lastActionAtMs,
            windowsCurrentlyVented = windowsVented,
            isRainConfirmed = rainConfirmed,
        )

        val roundedC = if (interiorC.isNaN()) null else interiorC.roundToInt()

        when (decision) {
            OverheatDecision.BelowThreshold -> {
                if (effectiveGraceUntilMs <= nowMs) {
                    val summary = applicationContext.getString(
                        R.string.overheat_status_comfortable,
                        roundedC ?: 0,
                        timeStr,
                    )
                    store.update { it.copy(lastSummary = summary) }
                }
            }

            is OverheatDecision.Skip -> {
                Logx.d("overheat", "skipped (${decision.reason}) at cabin=${interiorC}C, safeZone=$insideSafeZone")
                if (decision.reason == "outside_safe_zone_awaiting_ac" && roundedC != null) {
                    store.update {
                        it.copy(
                            lastSummary = applicationContext.getString(
                                R.string.overheat_status_public_lot_sealed,
                                roundedC,
                                cfg.acThresholdC,
                            ),
                        )
                    }
                }
            }

            OverheatDecision.CloseWindowsRainRescue -> {
                Logx.w("overheat", "rain detected while windows vented -> sealing windows immediately!")
                when (val closeRes = deps.control.send(Command.WINDOW_CLOSE)) {
                    is CallResult.Ok -> {
                        val summary = applicationContext.getString(
                            R.string.overheat_status_rain_sealed,
                            zoneLabel,
                            timeStr,
                        )
                        store.update { it.copy(lastStageActivated = 0, lastSummary = summary) }
                        AutomationStatusNotifier.postCompleted(
                            context = applicationContext,
                            notificationId = NOTIF_ID_RESULT,
                            category = CarNotificationCategory.SECURITY,
                            title = applicationContext.getString(R.string.overheat_notif_title),
                            body = summary,
                            silent = false,
                        )
                    }
                    is CallResult.Err -> {
                        handleUrgentWindowCloseFailure(
                            retryAttempt = 0,
                            zoneLabel = zoneLabel,
                            rawErr = closeRes.message,
                        )
                    }
                }
            }

            is OverheatDecision.VentSafeZone -> {
                if (decision.crackWindows) {
                    deps.control.send(Command.WINDOW_VENT)
                    delay(1_200L)
                }
                val fanRes = deps.control.send(Command.CABIN_ON)
                if (fanRes is CallResult.Ok) {
                    val summary = if (decision.crackWindows) {
                        applicationContext.getString(
                            R.string.overheat_status_vented_safe,
                            roundedC ?: cfg.ventThresholdC,
                            zoneLabel,
                            timeStr,
                        )
                    } else {
                        applicationContext.getString(
                            R.string.overheat_status_fan_rain_safe,
                            roundedC ?: cfg.ventThresholdC,
                            zoneLabel,
                            timeStr,
                        )
                    }
                    store.update {
                        it.copy(
                            cyclesThisPark = it.cyclesThisPark + 1,
                            lastStageActivated = 1,
                            lastActionAtMs = nowMs,
                            lastSummary = summary,
                        )
                    }
                    AutomationStatusNotifier.postCompleted(
                        context = applicationContext,
                        notificationId = NOTIF_ID_RESULT,
                        category = CarNotificationCategory.SECURITY,
                        title = applicationContext.getString(R.string.overheat_notif_title),
                        body = summary,
                        silent = true,
                    )
                }
            }

            is OverheatDecision.RunFullAc -> {
                if (decision.closeWindowsFirst) {
                    val closeRes = deps.control.send(Command.WINDOW_CLOSE)
                    if (closeRes is CallResult.Err && rainConfirmed) {
                        handleUrgentWindowCloseFailure(
                            retryAttempt = 0,
                            zoneLabel = zoneLabel,
                            rawErr = closeRes.message,
                        )
                    }
                    delay(1_500L)
                }
                val targetStr = String.format(Locale.US, "%.1f", cfg.targetCoolC.toDouble())
                val acRes = deps.control.send(
                    Command.CLIMATE_ZAF,
                    listOf(
                        ServiceParameter("AC", "true"),
                        ServiceParameter("AC.temp", targetStr),
                        ServiceParameter("AC.duration", "15"),
                    ),
                )
                if (acRes is CallResult.Ok) {
                    val summary = applicationContext.getString(
                        R.string.overheat_status_ac_running,
                        roundedC ?: cfg.acThresholdC,
                        cfg.targetCoolC,
                        timeStr,
                    )
                    store.update {
                        it.copy(
                            cyclesThisPark = it.cyclesThisPark + 1,
                            lastStageActivated = 2,
                            lastActionAtMs = nowMs,
                            lastSummary = summary,
                        )
                    }
                    AutomationStatusNotifier.postCompleted(
                        context = applicationContext,
                        notificationId = NOTIF_ID_RESULT,
                        category = CarNotificationCategory.SECURITY,
                        title = applicationContext.getString(R.string.overheat_notif_title),
                        body = summary,
                        silent = true,
                    )
                }
            }
        }
        return Result.success()
    }

    private suspend fun runUrgentWindowClose(
        deps: Deps,
        store: CabinOverheatStore,
        retryAttempt: Int,
        zoneName: String,
    ): Result {
        val zoneLabel = zoneName.ifBlank { "Trusted Area" }
        val timeStr = ZonedDateTime.now().toLocalTime().format(TIME_FMT)
        when (val res = deps.control.send(Command.WINDOW_CLOSE)) {
            is CallResult.Ok -> {
                val summary = applicationContext.getString(
                    R.string.overheat_status_rain_sealed,
                    zoneLabel,
                    timeStr,
                )
                store.update { it.copy(lastStageActivated = 0, lastSummary = summary) }
                AutomationStatusNotifier.postCompleted(
                    context = applicationContext,
                    notificationId = NOTIF_ID_RESULT,
                    category = CarNotificationCategory.SECURITY,
                    title = applicationContext.getString(R.string.overheat_notif_title),
                    body = summary,
                    recoveredAfterAttempt = retryAttempt,
                    silent = false,
                )
            }
            is CallResult.Err -> {
                handleUrgentWindowCloseFailure(
                    retryAttempt = retryAttempt,
                    zoneLabel = zoneLabel,
                    rawErr = res.message,
                )
            }
        }
        return Result.success()
    }

    private fun handleUrgentWindowCloseFailure(
        retryAttempt: Int,
        zoneLabel: String,
        rawErr: String?,
    ) {
        val reason = CloudRetryPolicy.friendlyReason(applicationContext, rawErr)
        val schedule = CloudRetryPolicy.URGENT_WINDOW_CLOSE_BACKOFF_SEC
        val nextDelaySec = if (CloudRetryPolicy.isTransient(rawErr)) {
            CloudRetryPolicy.nextDelaySeconds(retryAttempt, schedule)
        } else {
            null
        }
        if (nextDelaySec != null) {
            val attemptNum = retryAttempt + 1
            Logx.w("overheat", "urgent WINDOW_CLOSE failed ($rawErr) -> retry $attemptNum/${schedule.size} in ${nextDelaySec}s")
            AutomationStatusNotifier.postRetrying(
                context = applicationContext,
                notificationId = NOTIF_ID_RESULT,
                category = CarNotificationCategory.SECURITY,
                title = applicationContext.getString(
                    R.string.overheat_rain_retry_title,
                    attemptNum,
                    schedule.size,
                ),
                body = applicationContext.getString(
                    R.string.overheat_rain_retry_body,
                    reason,
                    nextDelaySec,
                ),
                attemptNumber = attemptNum,
                maxRetries = schedule.size,
                cancelActionLabel = applicationContext.getString(R.string.resilience_action_cancel),
                cancelPendingIntent = buildCancelRainRetryIntent(),
            )
            enqueueUrgentWindowClose(
                context = applicationContext,
                retryAttempt = attemptNum,
                delaySec = nextDelaySec,
                zoneName = zoneLabel,
            )
        } else {
            Logx.e("overheat", "urgent WINDOW_CLOSE exhausted retries ($rawErr) -> alerting user!")
            AutomationStatusNotifier.postFailure(
                context = applicationContext,
                notificationId = NOTIF_ID_RESULT,
                category = CarNotificationCategory.SECURITY,
                title = applicationContext.getString(R.string.overheat_rain_fail_title),
                body = applicationContext.getString(R.string.overheat_rain_fail_body, reason),
                alertUser = true,
                retryActionLabel = applicationContext.getString(R.string.overheat_action_close_windows),
                retryPendingIntent = buildCloseWindowsNowIntent(zoneLabel),
            )
        }
    }

    private fun buildCloseWindowsNowIntent(zoneLabel: String): PendingIntent {
        val intent = Intent(applicationContext, CabinOverheatReceiver::class.java).apply {
            action = CabinOverheatReceiver.ACTION_CLOSE_WINDOWS_NOW
            putExtra(CabinOverheatReceiver.EXTRA_ZONE_NAME, zoneLabel)
        }
        return PendingIntent.getBroadcast(
            applicationContext,
            REQ_CLOSE_NOW,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildCancelRainRetryIntent(): PendingIntent {
        val intent = Intent(applicationContext, CabinOverheatReceiver::class.java).apply {
            action = CabinOverheatReceiver.ACTION_CANCEL_RAIN_RETRY
        }
        return PendingIntent.getBroadcast(
            applicationContext,
            REQ_CANCEL_RETRY,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private suspend fun resolveSolarCoords(
        sunshadeStore: AutoSunshadeStore,
        cachedPosition: com.openzeekr.app.net.model.PositionVo?,
    ): Pair<Double, Double>? {
        BtAutoSentryLocation.extractTrustedCarCoords(cachedPosition)?.let { return it }
        val c = sunshadeStore.current()
        if (c.cachedLat != null && c.cachedLon != null) return c.cachedLat to c.cachedLon
        BtAutoSentryLocation.phoneLocation(applicationContext)?.let { loc ->
            if (SolarCalculator.isValidCoordinate(loc.latitude, loc.longitude)) {
                sunshadeStore.cacheLocation(loc.latitude, loc.longitude)
                return loc.latitude to loc.longitude
            }
        }
        return null
    }

    companion object {
        private const val KEY_MANUAL = "manual_check"
        private const val KEY_URGENT_CLOSE = "urgent_window_close"
        private const val KEY_RETRY_ATTEMPT = "retry_attempt"
        private const val KEY_ZONE_NAME = "zone_name"
        private const val WORK_PARKED = "cabin_overheat_parked_watch"
        private const val WORK_MANUAL = "cabin_overheat_manual_check"
        private const val WORK_URGENT_CLOSE = "cabin_overheat_urgent_window_close"
        private const val NOTIF_ID_PROGRESS = 42_810
        internal const val NOTIF_ID_RESULT = 42_811
        private const val REQ_CLOSE_NOW = 42_812
        private const val REQ_CANCEL_RETRY = 42_813

        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

        private val NET_CONSTRAINTS = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        /**
         * Returns `true` when [now] falls within solar daylight (Sunrise -> Sunset), using the
         * same [SolarCalculator] and sunrise/sunset offsets defined in Auto Sunshade.
         */
        internal fun isDaylight(
            now: ZonedDateTime,
            latDeg: Double,
            lonDeg: Double,
            sunriseOffsetMin: Int = 0,
            sunsetOffsetMin: Int = 0,
        ): Boolean {
            val solar = SolarCalculator.evaluate(
                now = now,
                latDeg = latDeg,
                lonDeg = lonDeg,
                sunriseOffsetMin = sunriseOffsetMin,
                sunsetOffsetMin = sunsetOffsetMin,
            )
            return solar.desiredAction == SolarCalculator.SunshadeAction.CLOSE
        }

        fun startParkedWatch(context: Context) {
            val req = PeriodicWorkRequestBuilder<CabinOverheatWorker>(15, TimeUnit.MINUTES)
                .setInitialDelay(10, TimeUnit.MINUTES)
                .setConstraints(NET_CONSTRAINTS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                WORK_PARKED,
                ExistingPeriodicWorkPolicy.UPDATE,
                req,
            )
        }

        fun stopParkedWatch(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_PARKED)
        }

        fun cancelUrgentClose(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_URGENT_CLOSE)
        }

        fun enqueueUrgentWindowClose(
            context: Context,
            retryAttempt: Int,
            delaySec: Int,
            zoneName: String = "",
        ) {
            val builder = OneTimeWorkRequestBuilder<CabinOverheatWorker>()
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(
                    workDataOf(
                        KEY_URGENT_CLOSE to true,
                        KEY_RETRY_ATTEMPT to retryAttempt,
                        KEY_ZONE_NAME to zoneName,
                    ),
                )
            if (delaySec > 0) {
                builder.setInitialDelay(delaySec.toLong(), TimeUnit.SECONDS)
            } else {
                builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_URGENT_CLOSE,
                ExistingWorkPolicy.REPLACE,
                builder.build(),
            )
        }

        fun enqueueManualCheck(context: Context) {
            val req = OneTimeWorkRequestBuilder<CabinOverheatWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(workDataOf(KEY_MANUAL to true))
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_MANUAL,
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }
    }
}
