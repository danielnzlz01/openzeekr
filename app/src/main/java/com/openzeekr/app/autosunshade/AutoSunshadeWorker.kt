package com.openzeekr.app.autosunshade

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.openzeekr.app.Deps
import com.openzeekr.app.DepsHolder
import com.openzeekr.app.R
import com.openzeekr.app.btautosentry.BtAutoSentryLocation
import com.openzeekr.app.net.model.VehicleStatusBean
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.CarNotifier
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.delay
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Executes Sunrise (close) and Sunset (open) sunshade automation via cloud TSP (`Command.SUNSHADE_*`).
 *
 * Designed specifically for Zeekr 7X behavior where locking the vehicle automatically closes the
 * sunshade:
 *  - Scheduled `SOLAR_ALARM` fires at Sunset (open) and Sunrise (close), then re-arms the next event.
 *  - `BT_CONNECT` after sunset re-opens the sunshade on every night drive (short 5 s settle delay,
 *    3-minute chatter debounce cleared on disconnect).
 *  - `BT_CONNECT` / `BT_DISCONNECT` during daylight only closes if today's `SUNRISE` close hasn't
 *    already completed, avoiding redundant daytime calls.
 */
class AutoSunshadeWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        CarNotifier.ensureChannels(applicationContext)
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.SECURITY.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(applicationContext.getString(R.string.auto_sunshade_notif_running_title))
            .setContentText(applicationContext.getString(R.string.auto_sunshade_notif_running_body))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setSilent(true)
            .setOngoing(true)
            .build()
        return ForegroundInfo(NOTIF_ID_PROGRESS, notif)
    }

    override suspend fun doWork(): Result {
        val deps = (applicationContext as? DepsHolder)?.deps ?: return Result.failure()
        val store = AutoSunshadeStore.get(applicationContext)
        val trigger = runCatching {
            TriggerSource.valueOf(inputData.getString(KEY_TRIGGER) ?: TriggerSource.SOLAR_ALARM.name)
        }.getOrDefault(TriggerSource.SOLAR_ALARM)
        val expectedPeriod = inputData.getString(KEY_EXPECTED_PERIOD).orEmpty()
        val deviceLabel = inputData.getString(KEY_DEVICE_NAME).orEmpty().ifBlank { "Bluetooth" }

        try {
            val cfg = store.current()
            if (!cfg.enabled) {
                Logx.d("sunshade", "worker aborted ($trigger): feature disabled")
                return Result.success()
            }
            val secrets = deps.config.current()
            if (secrets.vin.isBlank() || !secrets.cloudReady) {
                Logx.w("sunshade", "worker aborted ($trigger): account/VIN not ready for cloud")
                return Result.success()
            }

            // Early quick check before touching the network on BT_DISCONNECT at night.
            val preNow = ZonedDateTime.now()
            val preCoords = resolveFastCoords(store, deps.vehicleState.state.value)
            val preState = SolarCalculator.evaluate(
                now = preNow,
                latDeg = preCoords?.first ?: Double.NaN,
                lonDeg = preCoords?.second ?: Double.NaN,
                sunriseOffsetMin = cfg.sunriseOffsetMin,
                sunsetOffsetMin = cfg.sunsetOffsetMin,
            )
            if (trigger == TriggerSource.BT_DISCONNECT &&
                !AutoSunshadeStore.shouldDispatch(
                    trigger = trigger,
                    desiredAction = preState.desiredAction,
                    currentPeriodKey = preState.currentPeriodKey,
                    lastCompletedPeriodKey = cfg.lastCompletedPeriodKey,
                )
            ) {
                Logx.d("sunshade", "BT_DISCONNECT skipped silently (${preState.desiredAction}, period=${preState.currentPeriodKey})")
                return Result.success()
            }

            // Small settle delay for Bluetooth events so the car wakes / finishes parking first.
            when (trigger) {
                TriggerSource.BT_CONNECT -> delay(BT_CONNECT_SETTLE_MS)
                TriggerSource.BT_DISCONNECT -> delay(BT_DISCONNECT_SETTLE_MS)
                TriggerSource.SOLAR_ALARM -> {
                    // If AlarmManager woke up slightly before the target minute, wait briefly so
                    // SolarCalculator crosses cleanly into the new period.
                    val waitMs = preState.nextEvent.triggerAt.toInstant().toEpochMilli() -
                        preNow.toInstant().toEpochMilli()
                    if (expectedPeriod == preState.nextEvent.periodKey && waitMs in 1L..EARLY_ALARM_TOLERANCE_MS) {
                        delay(waitMs + 1_000L)
                    }
                }
                TriggerSource.MANUAL -> Unit
            }

            // Re-check enabled flag after any delay.
            val liveCfg = store.current()
            if (!liveCfg.enabled) return Result.success()

            // Fetch fresh vehicle status (refreshes GPS for exact solar times, checks SoC & Trusted Areas).
            val status: VehicleStatusBean? = when (val st = deps.control.status()) {
                is CallResult.Ok -> st.value
                is CallResult.Err -> {
                    Logx.w("sunshade", "status fetch failed ($trigger): ${st.message} (using cached status/coords)")
                    deps.vehicleState.state.value
                }
            }

            // Refresh coordinates: live car GPS -> cached car/store GPS -> native Android LocationManager.
            val coords = resolveAndCacheCoords(store, status)
            val now = ZonedDateTime.now()
            val solar = SolarCalculator.evaluate(
                now = now,
                latDeg = coords?.first ?: Double.NaN,
                lonDeg = coords?.second ?: Double.NaN,
                sunriseOffsetMin = liveCfg.sunriseOffsetMin,
                sunsetOffsetMin = liveCfg.sunsetOffsetMin,
            )

            // On BT_DISCONNECT, parking/locking the 7X closes the shade -> clear any cloudy-open marker.
            if (trigger == TriggerSource.BT_DISCONNECT && liveCfg.openedForCloudsPeriodKey.isNotEmpty()) {
                store.update { it.copy(openedForCloudsPeriodKey = "") }
            }

            val timeStr = now.format(TIME_FMT)
            var effectiveAction = solar.desiredAction
            var reasonOverride: String? = null
            var nextOpenedCloudsKey: String? = null

            if (trigger == TriggerSource.BT_CONNECT && solar.desiredAction == SolarCalculator.SunshadeAction.CLOSE) {
                val interiorTempC = status?.additionalVehicleStatus?.climateStatus?.interiorTemp
                    ?.trim()?.toDoubleOrNull()
                val hotCabinBlocked = liveCfg.cloudyDayOpenEnabled &&
                    liveCfg.cloudySkipHotCabin &&
                    interiorTempC != null &&
                    interiorTempC >= liveCfg.cloudyMaxCabinTempC.toDouble()
                val sky = if (liveCfg.cloudyDayOpenEnabled && !hotCabinBlocked && coords != null) {
                    CloudySkyClient.fetchCurrentSky(coords.first, coords.second)
                } else {
                    null
                }
                when (
                    val dec = AutoSunshadeStore.resolveDaytimeBtConnect(
                        cfg = liveCfg,
                        currentPeriodKey = solar.currentPeriodKey,
                        interiorTempC = interiorTempC,
                        sky = sky,
                    )
                ) {
                    DaytimeBtDecision.NoActionNeeded -> {
                        Logx.d("sunshade", "daytime BT_CONNECT: sunny & sunrise already handled -> no action")
                        return Result.success()
                    }
                    is DaytimeBtDecision.SkipHotCabin -> {
                        val hotMsg = applicationContext.getString(
                            R.string.auto_sunshade_status_skipped_hot_cabin,
                            dec.cabinTempC,
                            dec.maxCabinTempC,
                            timeStr,
                        )
                        Logx.d("sunshade", "daytime BT_CONNECT: $hotMsg")
                        if (!dec.closeMissedSunrise) {
                            store.recordOutcome(summary = hotMsg)
                            return Result.success()
                        }
                        effectiveAction = SolarCalculator.SunshadeAction.CLOSE
                        nextOpenedCloudsKey = ""
                    }
                    is DaytimeBtDecision.OpenForCloudySky -> {
                        effectiveAction = SolarCalculator.SunshadeAction.OPEN
                        reasonOverride = applicationContext.getString(
                            R.string.auto_sunshade_reason_bt_cloudy,
                            deviceLabel,
                            CloudySkyClient.describeSky(dec.sky),
                        )
                        nextOpenedCloudsKey = solar.currentPeriodKey
                    }
                    DaytimeBtDecision.CloseSunnyAfterCloudyOpen -> {
                        effectiveAction = SolarCalculator.SunshadeAction.CLOSE
                        reasonOverride = applicationContext.getString(
                            R.string.auto_sunshade_reason_bt_sunny_clear,
                            deviceLabel,
                        )
                        nextOpenedCloudsKey = ""
                    }
                    DaytimeBtDecision.CloseMissedSunrise -> {
                        effectiveAction = SolarCalculator.SunshadeAction.CLOSE
                        nextOpenedCloudsKey = ""
                    }
                }
            } else {
                if (!AutoSunshadeStore.shouldDispatch(
                        trigger = trigger,
                        desiredAction = solar.desiredAction,
                        currentPeriodKey = solar.currentPeriodKey,
                        lastCompletedPeriodKey = liveCfg.lastCompletedPeriodKey,
                    )
                ) {
                    Logx.d("sunshade", "worker deduped ($trigger): period ${solar.currentPeriodKey} already handled")
                    return Result.success()
                }
                if (effectiveAction == SolarCalculator.SunshadeAction.CLOSE) {
                    nextOpenedCloudsKey = ""
                }
            }

            // Optional Trusted Areas skip (applies to scheduled sunrise/sunset alarms only, never
            // blocking BT-connect opens when you're actually getting in to drive!).
            if (trigger == TriggerSource.SOLAR_ALARM && liveCfg.skipTrustedAreas && secrets.sentryExclusionZones.isNotEmpty()) {
                when (val zone = BtAutoSentryLocation.evaluateZones(applicationContext, status, secrets.sentryExclusionZones)) {
                    is BtAutoSentryLocation.ZoneVerdict.InsideZone -> {
                        val msg = applicationContext.getString(R.string.auto_sunshade_status_skipped_zone, zone.zoneName)
                        Logx.d("sunshade", "scheduled $effectiveAction skipped inside trusted area '${zone.zoneName}'")
                        store.recordOutcome(summary = msg, completedPeriodKey = solar.currentPeriodKey)
                        return Result.success()
                    }
                    else -> Unit
                }
            }

            // Low-battery safety guard (never wake/actuate a nearly empty HV pack).
            val ev = status?.additionalVehicleStatus?.electricVehicleStatus
            val soc = ev?.chargeLevel?.trim()?.toIntOrNull()
                ?: ev?.stateOfCharge?.trim()?.toIntOrNull()
            if (soc != null && soc < AutoSunshadeStore.MIN_SOC_PERCENT) {
                val msg = applicationContext.getString(R.string.auto_sunshade_status_skipped_soc, soc)
                Logx.w("sunshade", "skipped $effectiveAction: low HV SoC=$soc%")
                store.recordOutcome(summary = msg)
                return Result.success()
            }

            val cmd = if (effectiveAction == SolarCalculator.SunshadeAction.OPEN) {
                Command.SUNSHADE_OPEN
            } else {
                Command.SUNSHADE_CLOSE
            }
            Logx.d("sunshade", "sending $cmd (trigger=$trigger, period=${solar.currentPeriodKey}, soc=${soc ?: "?"}%)")

            when (val res = deps.control.send(cmd)) {
                is CallResult.Ok -> {
                    val reason = reasonOverride ?: triggerLabel(trigger, deviceLabel)
                    val summary = if (effectiveAction == SolarCalculator.SunshadeAction.OPEN) {
                        applicationContext.getString(R.string.auto_sunshade_status_opened, reason, timeStr)
                    } else {
                        applicationContext.getString(R.string.auto_sunshade_status_closed, reason, timeStr)
                    }
                    Logx.d("sunshade", "$cmd OK -> $summary")
                    store.recordOutcome(
                        summary = summary,
                        completedPeriodKey = solar.currentPeriodKey,
                        openedForCloudsPeriodKey = nextOpenedCloudsKey,
                    )
                    postNotification(
                        title = applicationContext.getString(
                            if (effectiveAction == SolarCalculator.SunshadeAction.OPEN) {
                                R.string.auto_sunshade_notif_opened_title
                            } else {
                                R.string.auto_sunshade_notif_closed_title
                            },
                        ),
                        body = summary,
                        silent = true,
                    )
                }
                is CallResult.Err -> {
                    val summary = applicationContext.getString(
                        R.string.auto_sunshade_status_failed,
                        timeStr,
                        res.message,
                    )
                    Logx.w("sunshade", "$cmd failed ($trigger): ${res.message}")
                    // Do NOT mark period completed on failure so BT catch-up can retry cleanly.
                    store.recordOutcome(summary = summary)
                }
            }
            return Result.success()
        } finally {
            // Always re-arm the next Sunrise/Sunset transition after a solar alarm (or whenever
            // fresh coordinates were cached) so tomorrow's alarm is guaranteed to fire.
            if (store.current().enabled) {
                AutoSunshadeScheduler.syncSchedule(applicationContext, ZonedDateTime.now().plusSeconds(2))
            }
        }
    }

    private fun resolveFastCoords(
        store: AutoSunshadeStore,
        cachedStatus: VehicleStatusBean?,
    ): Pair<Double, Double>? {
        BtAutoSentryLocation.extractTrustedCarCoords(cachedStatus?.basicVehicleStatus?.position)?.let { return it }
        val c = store.current()
        if (c.cachedLat != null && c.cachedLon != null) return c.cachedLat to c.cachedLon
        return null
    }

    private suspend fun resolveAndCacheCoords(
        store: AutoSunshadeStore,
        status: VehicleStatusBean?,
    ): Pair<Double, Double>? {
        BtAutoSentryLocation.extractTrustedCarCoords(status?.basicVehicleStatus?.position)?.let { (lat, lon) ->
            store.cacheLocation(lat, lon)
            return lat to lon
        }
        val cur = store.current()
        if (cur.cachedLat != null && cur.cachedLon != null) {
            return cur.cachedLat to cur.cachedLon
        }
        BtAutoSentryLocation.phoneLocation(applicationContext)?.let { loc ->
            if (SolarCalculator.isValidCoordinate(loc.latitude, loc.longitude)) {
                store.cacheLocation(loc.latitude, loc.longitude)
                return loc.latitude to loc.longitude
            }
        }
        return null
    }

    private fun triggerLabel(trigger: TriggerSource, deviceLabel: String): String = when (trigger) {
        TriggerSource.SOLAR_ALARM -> applicationContext.getString(R.string.auto_sunshade_reason_solar)
        TriggerSource.BT_CONNECT -> applicationContext.getString(R.string.auto_sunshade_reason_bt_connect, deviceLabel)
        TriggerSource.BT_DISCONNECT -> applicationContext.getString(R.string.auto_sunshade_reason_bt_disconnect, deviceLabel)
        TriggerSource.MANUAL -> applicationContext.getString(R.string.auto_sunshade_reason_manual)
    }

    private fun postNotification(title: String, body: String, silent: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        CarNotifier.ensureChannels(applicationContext)
        val launchIntent = applicationContext.packageManager.getLaunchIntentForPackage(applicationContext.packageName)
        val pi = launchIntent?.let {
            PendingIntent.getActivity(
                applicationContext,
                NOTIF_ID_RESULT,
                it.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.SECURITY.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setSilent(silent)
            .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_DEFAULT)
            .apply { if (pi != null) setContentIntent(pi) }
            .build()
        runCatching { NotificationManagerCompat.from(applicationContext).notify(NOTIF_ID_RESULT, notif) }
    }

    companion object {
        const val KEY_TRIGGER = "trigger"
        const val KEY_EXPECTED_PERIOD = "expected_period"
        const val KEY_DEVICE_NAME = "device_name"

        private const val WORK_SOLAR_NOW = "auto_sunshade_solar_now"
        private const val WORK_BT_EVENT = "auto_sunshade_bt_event"
        private const val NOTIF_ID_PROGRESS = 42_610
        private const val NOTIF_ID_RESULT = 42_612
        private const val BT_CONNECT_SETTLE_MS = 5_000L
        private const val BT_DISCONNECT_SETTLE_MS = 15_000L
        private const val EARLY_ALARM_TOLERANCE_MS = 90_000L
        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

        fun enqueueSolarAlarm(context: Context, expectedPeriodKey: String) {
            val req = OneTimeWorkRequestBuilder<AutoSunshadeWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(
                    workDataOf(
                        KEY_TRIGGER to TriggerSource.SOLAR_ALARM.name,
                        KEY_EXPECTED_PERIOD to expectedPeriodKey,
                    ),
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_SOLAR_NOW,
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        fun enqueueBtEvent(context: Context, trigger: TriggerSource, deviceName: String) {
            val req = OneTimeWorkRequestBuilder<AutoSunshadeWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(
                    workDataOf(
                        KEY_TRIGGER to trigger.name,
                        KEY_DEVICE_NAME to deviceName,
                    ),
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_BT_EVENT,
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        fun cancelBtWork(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_BT_EVENT)
        }
    }
}
