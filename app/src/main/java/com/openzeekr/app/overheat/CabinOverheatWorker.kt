package com.openzeekr.app.overheat

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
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
import com.openzeekr.app.DepsHolder
import com.openzeekr.app.R
import com.openzeekr.app.autosunshade.AutoSunshadeStore
import com.openzeekr.app.autosunshade.SolarCalculator
import com.openzeekr.app.btautosentry.BtAutoSentryLocation
import com.openzeekr.app.net.model.ServiceParameter
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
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
        val cfg = store.current()
        val isManual = inputData.getBoolean(KEY_MANUAL, false)
        if (!cfg.enabled && !isManual) return Result.success()

        val secrets = deps.config.current()
        if (secrets.vin.isBlank() || !secrets.cloudReady) return Result.success()

        val sunshadeStore = AutoSunshadeStore.get(applicationContext)
        val sunshadeCfg = sunshadeStore.current()
        val nowZoned = ZonedDateTime.now()
        val nowLocal = nowZoned.toLocalTime()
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
        val ev = status.additionalVehicleStatus?.electricVehicleStatus
        val soc = ev?.chargeLevel?.trim()?.toIntOrNull() ?: ev?.stateOfCharge?.trim()?.toIntOrNull()
        val nowMs = System.currentTimeMillis()
        val timeStr = nowLocal.format(TIME_FMT)

        // Detect manual override: if we fired Stage 2 A/C within the last 12 min (AC.duration=15m)
        // and the car now reports acOn == false, the user turned A/C off manually -> 1h grace!
        if (!isManual &&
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
            Logx.d("overheat", "detected manual A/C shutoff -> pausing for 1h")
            return Result.success()
        }

        // Evaluate Trusted Areas (fail-closed: ONLY InsideZone counts as safe for window venting!).
        val zoneVerdict = if (secrets.sentryExclusionZones.isNotEmpty()) {
            BtAutoSentryLocation.evaluateZones(applicationContext, status, secrets.sentryExclusionZones)
        } else {
            BtAutoSentryLocation.ZoneVerdict.OutsideZones("no-zones-configured")
        }
        val insideSafeZone = zoneVerdict is BtAutoSentryLocation.ZoneVerdict.InsideZone
        val zoneName = (zoneVerdict as? BtAutoSentryLocation.ZoneVerdict.InsideZone)?.zoneName.orEmpty()

        // Keep AutoSunshade's cached location fresh whenever the car reports valid GPS.
        val coords = BtAutoSentryLocation.extractTrustedCarCoords(status.basicVehicleStatus?.position)
        if (coords != null) {
            sunshadeStore.cacheLocation(coords.first, coords.second)
        }
        // Only query Open-Meteo when we're actually inside a Safe Zone and warm enough for Stage 1.
        val isDry = if (insideSafeZone && cfg.safeZoneVentEnabled && interiorC >= cfg.ventThresholdC && interiorC < cfg.acThresholdC && coords != null) {
            RainCheckClient.isCurrentlyDry(coords.first, coords.second)
        } else {
            false
        }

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
            manualGraceUntilMs = if (isManual) 0L else cfg.manualGraceUntilMs,
            lastStageActivated = if (isManual) 0 else cfg.lastStageActivated,
            lastActionAtMs = if (isManual) 0L else cfg.lastActionAtMs,
            windowsCurrentlyVented = climate?.windowsOpen == true,
        )

        val roundedC = if (interiorC.isNaN()) null else interiorC.roundToInt()

        when (decision) {
            OverheatDecision.BelowThreshold -> {
                val summary = applicationContext.getString(
                    R.string.overheat_status_comfortable,
                    roundedC ?: 0,
                    timeStr,
                )
                store.update { it.copy(lastSummary = summary) }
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

            is OverheatDecision.VentSafeZone -> {
                if (decision.crackWindows) {
                    deps.control.send(Command.WINDOW_VENT)
                    delay(1_200L)
                }
                val fanRes = deps.control.send(Command.CABIN_ON)
                if (fanRes is CallResult.Ok) {
                    val summary = if (decision.crackWindows) {
                        applicationContext.getString(R.string.overheat_status_vented_safe, roundedC ?: cfg.ventThresholdC, zoneName, timeStr)
                    } else {
                        applicationContext.getString(R.string.overheat_status_fan_rain_safe, roundedC ?: cfg.ventThresholdC, zoneName, timeStr)
                    }
                    store.update {
                        it.copy(
                            cyclesThisPark = it.cyclesThisPark + 1,
                            lastStageActivated = 1,
                            lastActionAtMs = nowMs,
                            lastSummary = summary,
                        )
                    }
                    postNotification(applicationContext.getString(R.string.overheat_notif_title), summary)
                }
            }

            is OverheatDecision.RunFullAc -> {
                if (decision.closeWindowsFirst) {
                    deps.control.send(Command.WINDOW_CLOSE)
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
                    postNotification(applicationContext.getString(R.string.overheat_notif_title), summary)
                }
            }
        }
        return Result.success()
    }

    private fun postNotification(title: String, body: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        CarNotifier.ensureChannels(applicationContext)
        val launchPi = applicationContext.packageManager
            .getLaunchIntentForPackage(applicationContext.packageName)
            ?.let {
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
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .apply { if (launchPi != null) setContentIntent(launchPi) }
            .build()
        runCatching { NotificationManagerCompat.from(applicationContext).notify(NOTIF_ID_RESULT, notif) }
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
        private const val WORK_PARKED = "cabin_overheat_parked_watch"
        private const val WORK_MANUAL = "cabin_overheat_manual_check"
        private const val NOTIF_ID_PROGRESS = 42_810
        private const val NOTIF_ID_RESULT = 42_811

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

        fun enqueueManualCheck(context: Context) {
            val req = OneTimeWorkRequestBuilder<CabinOverheatWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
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
