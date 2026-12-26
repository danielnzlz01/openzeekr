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

        val isManual = inputData.getBoolean(KEY_MANUAL, false)
        runCheck(applicationContext, deps, isManual = isManual)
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
        when (val res = sendConfirmedWindowClose(deps, "overheat_rain_rescue_retry")) {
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
                    appContext = applicationContext,
                    retryAttempt = retryAttempt,
                    zoneLabel = zoneLabel,
                    rawErr = res.message,
                )
            }
        }
        return Result.success()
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

        private suspend fun sendConfirmedWindowClose(
            deps: Deps,
            trigger: String,
        ): CallResult<Unit> {
            return when (
                val outcome = deps.commandTracker.sendAndAwaitConfirmation(
                    cmd = Command.WINDOW_CLOSE,
                    trigger = trigger,
                )
            ) {
                is com.openzeekr.app.remote.CommandExecutionTracker.ExecutionOutcome.Confirmed -> CallResult.Ok(Unit)
                is com.openzeekr.app.remote.CommandExecutionTracker.ExecutionOutcome.Failed -> {
                    // Some firmware builds don't emit a window-close inbox push; verify via live status readback.
                    val readback = (deps.control.status() as? CallResult.Ok)?.value
                    val climate = readback?.additionalVehicleStatus?.climateStatus
                    if (climate != null && climate.windowsOpen == false && climate.windowsVenting == false) {
                        CallResult.Ok(Unit)
                    } else {
                        CallResult.Err(outcome.reason)
                    }
                }
            }
        }

        /**
         * Canonical parked-vs-active check matching `VehicleScreen` and `VehicleStatusHolder`.
         *
         * IMPORTANT: Do NOT treat `usageMode == "1"` as driving — on Zeekr SEA vehicles,
         * `usageMode == "1"` is parked/inactive standby! Only `speed > 0`, a non-`"engine-off"`
         * [engineStatus], or an explicit `"DRIVING"` [usageMode] means the vehicle is active.
         */
        internal fun isVehicleActive(
            speed: Int?,
            engineStatus: String?,
            usageMode: String?,
        ): Boolean {
            val moving = (speed ?: 0) > 0
            val engineOn = !engineStatus.isNullOrBlank() && !engineStatus.equals("engine-off", ignoreCase = true)
            val drivingMode = usageMode.equals("DRIVING", ignoreCase = true)
            return moving || engineOn || drivingMode
        }

        /**
         * Runs one Cabin Overheat Protection evaluation directly (shared by both background
         * periodic [doWork] and immediate foreground manual checks from [CabinOverheatSection]).
         *
         * Always updates [CabinOverheatStore.lastSummary] on manual checks (and on every
         * meaningful automatic state) so the UI card never stays stale after tapping Check.
         */
        suspend fun runCheck(
            context: Context,
            deps: Deps,
            isManual: Boolean,
        ): String {
            val appContext = context.applicationContext
            val store = CabinOverheatStore.get(appContext)
            val secrets = deps.config.current()
            if (secrets.vin.isBlank() || !secrets.cloudReady) {
                if (isManual) {
                    val msg = appContext.getString(R.string.overheat_status_not_ready)
                    store.update { it.copy(lastSummary = msg) }
                    return msg
                }
                return ""
            }

            val cfg = store.current()
            if (!cfg.enabled && !isManual) return ""

            val sunshadeStore = AutoSunshadeStore.get(appContext)
            val sunshadeCfg = sunshadeStore.current()
            val nowZoned = ZonedDateTime.now()
            val timeStr = nowZoned.toLocalTime().format(TIME_FMT)
            val nowMs = System.currentTimeMillis()
            if (!isManual) {
                val fastCoords = resolveSolarCoords(appContext, sunshadeStore, deps.vehicleState.state.value?.basicVehicleStatus?.position)
                val solar = SolarCalculator.evaluateByElevation(
                    now = nowZoned,
                    latDeg = fastCoords?.first ?: Double.NaN,
                    lonDeg = fastCoords?.second ?: Double.NaN,
                    amCloseElevDeg = sunshadeCfg.amCloseElevDeg,
                    pmOpenElevDeg = sunshadeCfg.pmOpenElevDeg,
                )
                if (solar.desiredAction != SolarCalculator.SunshadeAction.CLOSE) {
                    if (cfg.lastStageActivated == 1) {
                        Logx.w("overheat", "daylight ended while Stage 1 vented -> checking windows to seal overnight")
                        val st = (deps.control.status() as? CallResult.Ok)?.value
                        val climate = st?.additionalVehicleStatus?.climateStatus
                        val vented = climate?.windowsOpen == true || climate?.windowsVenting == true
                        if (vented) {
                            when (val closeRes = sendConfirmedWindowClose(deps, "overheat_sunset_seal")) {
                                is CallResult.Ok -> {
                                    val summary = appContext.getString(R.string.overheat_status_sunset_sealed, timeStr)
                                    store.update { it.copy(lastStageActivated = 0, lastSummary = summary) }
                                    AutomationStatusNotifier.postCompleted(
                                        context = appContext,
                                        notificationId = NOTIF_ID_RESULT,
                                        category = CarNotificationCategory.SECURITY,
                                        title = appContext.getString(R.string.overheat_notif_title),
                                        body = summary,
                                        silent = true,
                                    )
                                }
                                is CallResult.Err -> {
                                    handleUrgentWindowCloseFailure(
                                        appContext = appContext,
                                        retryAttempt = 0,
                                        zoneLabel = "Trusted Area",
                                        rawErr = closeRes.message,
                                    )
                                }
                            }
                        } else if (st != null) {
                            store.update { it.copy(lastStageActivated = 0) }
                        }
                    } else {
                        Logx.d(
                            "overheat",
                            "outside solar daylight (${solar.today.sunrise.toLocalTime()}..${solar.today.sunset.toLocalTime()}) -> skipping",
                        )
                    }
                    return ""
                }

                // Short-circuit before waking Zeekr Cloud when windows aren't vented and no cooling can fire.
                if (cfg.lastStageActivated != 1) {
                    if (cfg.cyclesThisPark >= cfg.maxCyclesPerPark) {
                        Logx.d("overheat", "pre-cloud skip: max cycles (${cfg.cyclesThisPark}/${cfg.maxCyclesPerPark}) reached")
                        return ""
                    }
                    if (cfg.manualGraceUntilMs > 0L && nowMs < cfg.manualGraceUntilMs) {
                        Logx.d("overheat", "pre-cloud skip: manual override grace active")
                        return ""
                    }
                }
            }

            val status = when (val st = deps.control.status()) {
                is CallResult.Ok -> st.value
                is CallResult.Err -> {
                    Logx.w("overheat", "status fetch failed: ${st.message}")
                    val reason = CloudRetryPolicy.friendlyReason(appContext, st.message)
                    val summary = appContext.getString(R.string.overheat_status_offline, timeStr, reason)
                    store.update { it.copy(lastSummary = summary) }
                    return summary
                }
            }

            // Passively share this fresh status with Parked Drain Tracker (zero extra wake-ups).
            com.openzeekr.app.parkeddrain.ParkedDrainWorker.onLiveStatus(appContext, status)

            val climate = status.additionalVehicleStatus?.climateStatus
            val interiorC = climate?.interiorTemp?.trim()?.toDoubleOrNull() ?: Double.NaN
            val roundedC = if (interiorC.isNaN()) null else interiorC.roundToInt()

            // Abort auto-cooling if the vehicle is actively driving / running (still report live temp on manual tap!).
            val basic = status.basicVehicleStatus
            if (isVehicleActive(basic?.speed, basic?.engineStatus, basic?.usageMode)) {
                Logx.d(
                    "overheat",
                    "vehicle active (speed=${basic?.speed}, engineStatus=${basic?.engineStatus}, usageMode=${basic?.usageMode}) -> skipping auto-cool",
                )
                if (isManual) {
                    val summary = if (roundedC != null) {
                        appContext.getString(R.string.overheat_status_active_temp, roundedC, timeStr)
                    } else {
                        appContext.getString(R.string.overheat_status_active_no_temp, timeStr)
                    }
                    store.update { it.copy(lastSummary = summary) }
                    return summary
                }
                return ""
            }

            val windowsVented = climate?.windowsOpen == true || climate?.windowsVenting == true
            val ev = status.additionalVehicleStatus?.electricVehicleStatus
            val soc = ev?.stateOfCharge?.trim()?.toIntOrNull() ?: ev?.chargeLevel?.trim()?.toIntOrNull()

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
                        lastSummary = appContext.getString(R.string.overheat_status_manual_grace, timeStr),
                    )
                }
                Logx.d("overheat", "detected manual A/C shutoff -> pausing thermal actions for 1h")
                graceUntil
            } else {
                cfg.manualGraceUntilMs
            }

            // Evaluate Trusted Areas (fail-closed: NEVER use phone GPS fallback for window venting,
            // otherwise a missing car fix while the owner is at home could vent windows in a public lot!).
            val zoneVerdict = if (secrets.sentryExclusionZones.isNotEmpty()) {
                BtAutoSentryLocation.evaluateZones(
                    appContext,
                    status,
                    secrets.sentryExclusionZones,
                    allowPhoneFallback = false,
                )
            } else {
                BtAutoSentryLocation.ZoneVerdict.OutsideZones("no-zones-configured")
            }
            val insideSafeZone = zoneVerdict is BtAutoSentryLocation.ZoneVerdict.InsideZone
            val zoneName = (zoneVerdict as? BtAutoSentryLocation.ZoneVerdict.InsideZone)?.zoneName.orEmpty()
            val zoneLabel = zoneName.ifBlank { "Trusted Area" }
            val valetActive = com.openzeekr.app.parkgate.ValetModeStore.get(appContext).current().isValetActive
            val allowSafeZoneVent = cfg.safeZoneVentEnabled && !valetActive

            // Keep AutoSunshade's cached location fresh whenever the car reports valid GPS.
            val coords = BtAutoSentryLocation.extractTrustedCarCoords(status.basicVehicleStatus?.position)
                ?: resolveSolarCoords(appContext, sunshadeStore, status.basicVehicleStatus?.position)
            if (coords != null && BtAutoSentryLocation.extractTrustedCarCoords(status.basicVehicleStatus?.position) != null) {
                sunshadeStore.cacheLocation(coords.first, coords.second)
            }

            // Query weather whenever Stage 1 Safe-Zone venting is under consideration OR windows are currently vented.
            val wantsStage1Check = insideSafeZone && allowSafeZoneVent &&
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
                safeZoneVentEnabled = allowSafeZoneVent,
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

            when (decision) {
                OverheatDecision.BelowThreshold -> {
                    val summary = appContext.getString(
                        R.string.overheat_status_comfortable,
                        roundedC ?: 0,
                        timeStr,
                    )
                    if (isManual || effectiveGraceUntilMs <= nowMs) {
                        store.update { it.copy(lastSummary = summary) }
                    }
                    return summary
                }

                is OverheatDecision.Skip -> {
                    Logx.d("overheat", "skipped (${decision.reason}) at cabin=${interiorC}C, safeZone=$insideSafeZone")
                    val summary = when (decision.reason) {
                        "outside_safe_zone_awaiting_ac" -> if (roundedC != null) {
                            appContext.getString(R.string.overheat_status_public_lot_sealed, roundedC, cfg.acThresholdC)
                        } else {
                            appContext.getString(R.string.overheat_status_no_temp, timeStr)
                        }
                        "no_cabin_temp" -> appContext.getString(R.string.overheat_status_no_temp, timeStr)
                        "low_soc" -> appContext.getString(
                            R.string.overheat_status_low_soc,
                            roundedC ?: 0,
                            timeStr,
                            soc ?: 0,
                            cfg.minSocPct,
                        )
                        "max_cycles" -> appContext.getString(
                            R.string.overheat_status_max_cycles,
                            roundedC ?: 0,
                            timeStr,
                        )
                        "cooldown" -> appContext.getString(
                            R.string.overheat_status_cooldown,
                            roundedC ?: 0,
                            timeStr,
                        )
                        "manual_grace" -> appContext.getString(R.string.overheat_status_manual_grace, timeStr)
                        else -> if (roundedC != null) {
                            appContext.getString(R.string.overheat_status_comfortable, roundedC, timeStr)
                        } else {
                            appContext.getString(R.string.overheat_status_no_temp, timeStr)
                        }
                    }
                    store.update { it.copy(lastSummary = summary) }
                    return summary
                }

                OverheatDecision.CloseWindowsRainRescue -> {
                    Logx.w("overheat", "rain detected while windows vented -> sealing windows immediately!")
                    return when (val closeRes = sendConfirmedWindowClose(deps, "overheat_rain_rescue")) {
                        is CallResult.Ok -> {
                            val summary = appContext.getString(
                                R.string.overheat_status_rain_sealed,
                                zoneLabel,
                                timeStr,
                            )
                            store.update { it.copy(lastStageActivated = 0, lastSummary = summary) }
                            AutomationStatusNotifier.postCompleted(
                                context = appContext,
                                notificationId = NOTIF_ID_RESULT,
                                category = CarNotificationCategory.SECURITY,
                                title = appContext.getString(R.string.overheat_notif_title),
                                body = summary,
                                silent = false,
                            )
                            summary
                        }
                        is CallResult.Err -> {
                            handleUrgentWindowCloseFailure(
                                appContext = appContext,
                                retryAttempt = 0,
                                zoneLabel = zoneLabel,
                                rawErr = closeRes.message,
                            )
                            val reason = CloudRetryPolicy.friendlyReason(appContext, closeRes.message)
                            val summary = appContext.getString(
                                R.string.overheat_status_cmd_failed,
                                roundedC ?: 0,
                                timeStr,
                                reason,
                            )
                            store.update { it.copy(lastSummary = summary) }
                            summary
                        }
                    }
                }

                is OverheatDecision.VentSafeZone -> {
                    var ventSucceeded = false
                    if (decision.crackWindows) {
                        val ntfyCfg = com.openzeekr.app.sentryntfy.SentryNtfyStore.get(appContext).current()
                        if (ntfyCfg.isConfigured) {
                            val localOut = com.openzeekr.app.carbridge.CarRemoteActions.sendCarAction(
                                appContext,
                                "window_vent",
                                "Vent windows",
                            )
                            ventSucceeded = localOut.ok
                            if (ventSucceeded) {
                                Logx.d("overheat", "Stage 1 window_vent succeeded via car bridge: ${localOut.summary}")
                            }
                        }
                        if (!ventSucceeded) {
                            val ventRes = com.openzeekr.app.resilience.CloudCommandChain.sendCommand(
                                deps.control,
                                Command.WINDOW_VENT,
                                minGapMs = 2_500L,
                            )
                            ventSucceeded = ventRes is CallResult.Ok
                            if (!ventSucceeded) {
                                Logx.w("overheat", "Stage 1 WINDOW_VENT failed: ${(ventRes as? CallResult.Err)?.message}")
                            }
                        }
                    }
                    return when (
                        val fanRes = com.openzeekr.app.resilience.CloudCommandChain.sendCommand(
                            deps.control,
                            Command.CABIN_ON,
                            minGapMs = 3_500L,
                        )
                    ) {
                        is CallResult.Ok -> {
                            val summary = when {
                                decision.crackWindows && ventSucceeded -> appContext.getString(
                                    R.string.overheat_status_vented_safe,
                                    roundedC ?: cfg.ventThresholdC,
                                    zoneLabel,
                                    timeStr,
                                )
                                decision.crackWindows && !ventSucceeded -> appContext.getString(
                                    R.string.overheat_status_fan_only,
                                    roundedC ?: cfg.ventThresholdC,
                                    zoneLabel,
                                    timeStr,
                                )
                                else -> appContext.getString(
                                    R.string.overheat_status_fan_rain_safe,
                                    roundedC ?: cfg.ventThresholdC,
                                    zoneLabel,
                                    timeStr,
                                )
                            }
                            store.update {
                                it.copy(
                                    cyclesThisPark = it.cyclesThisPark + 1,
                                    lastStageActivated = if (ventSucceeded) 1 else 0,
                                    lastActionAtMs = nowMs,
                                    lastSummary = summary,
                                )
                            }
                            com.openzeekr.app.parkeddrain.ParkedDrainStore.get(appContext).markOverheatTriggered()
                            AutomationStatusNotifier.postCompleted(
                                context = appContext,
                                notificationId = NOTIF_ID_RESULT,
                                category = CarNotificationCategory.SECURITY,
                                title = appContext.getString(R.string.overheat_notif_title),
                                body = summary,
                                silent = true,
                            )
                            summary
                        }
                        is CallResult.Err -> {
                            val reason = CloudRetryPolicy.friendlyReason(appContext, fanRes.message)
                            val summary = appContext.getString(
                                R.string.overheat_status_cmd_failed,
                                roundedC ?: cfg.ventThresholdC,
                                timeStr,
                                reason,
                            )
                            store.update {
                                it.copy(
                                    // Preserve Stage 1 marker if windows actually cracked before fan failed!
                                    lastStageActivated = if (ventSucceeded) 1 else it.lastStageActivated,
                                    lastSummary = summary,
                                )
                            }
                            summary
                        }
                    }
                }

                is OverheatDecision.RunFullAc -> {
                    if (decision.closeWindowsFirst) {
                        val closeRes = com.openzeekr.app.resilience.CloudCommandChain.sendCommand(
                            deps.control,
                            Command.WINDOW_CLOSE,
                            minGapMs = 2_500L,
                        )
                        if (closeRes is CallResult.Err && rainConfirmed) {
                            handleUrgentWindowCloseFailure(
                                appContext = appContext,
                                retryAttempt = 0,
                                zoneLabel = zoneLabel,
                                rawErr = closeRes.message,
                            )
                        }
                    }
                    val targetStr = String.format(Locale.US, "%.1f", cfg.targetCoolC.toDouble())
                    return when (
                        val acRes = com.openzeekr.app.resilience.CloudCommandChain.sendCommand(
                            deps.control,
                            Command.CLIMATE_ZAF,
                            listOf(
                                ServiceParameter("AC", "true"),
                                ServiceParameter("AC.temp", targetStr),
                                ServiceParameter("AC.duration", "15"),
                            ),
                            minGapMs = if (decision.closeWindowsFirst) 4_000L else 2_500L,
                        )
                    ) {
                        is CallResult.Ok -> {
                            val summary = appContext.getString(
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
                            com.openzeekr.app.parkeddrain.ParkedDrainStore.get(appContext).markOverheatTriggered()
                            AutomationStatusNotifier.postCompleted(
                                context = appContext,
                                notificationId = NOTIF_ID_RESULT,
                                category = CarNotificationCategory.SECURITY,
                                title = appContext.getString(R.string.overheat_notif_title),
                                body = summary,
                                silent = true,
                            )
                            summary
                        }
                        is CallResult.Err -> {
                            val reason = CloudRetryPolicy.friendlyReason(appContext, acRes.message)
                            val summary = appContext.getString(
                                R.string.overheat_status_cmd_failed,
                                roundedC ?: cfg.acThresholdC,
                                timeStr,
                                reason,
                            )
                            store.update { it.copy(lastSummary = summary) }
                            summary
                        }
                    }
                }
            }
        }

        private fun handleUrgentWindowCloseFailure(
            appContext: Context,
            retryAttempt: Int,
            zoneLabel: String,
            rawErr: String?,
        ) {
            val reason = CloudRetryPolicy.friendlyReason(appContext, rawErr)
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
                    context = appContext,
                    notificationId = NOTIF_ID_RESULT,
                    category = CarNotificationCategory.SECURITY,
                    title = appContext.getString(
                        R.string.overheat_rain_retry_title,
                        attemptNum,
                        schedule.size,
                    ),
                    body = appContext.getString(
                        R.string.overheat_rain_retry_body,
                        reason,
                        nextDelaySec,
                    ),
                    attemptNumber = attemptNum,
                    maxRetries = schedule.size,
                    cancelActionLabel = appContext.getString(R.string.resilience_action_cancel),
                    cancelPendingIntent = buildCancelRainRetryIntent(appContext),
                )
                enqueueUrgentWindowClose(
                    context = appContext,
                    retryAttempt = attemptNum,
                    delaySec = nextDelaySec,
                    zoneName = zoneLabel,
                )
            } else {
                Logx.e("overheat", "urgent WINDOW_CLOSE exhausted retries ($rawErr) -> alerting user!")
                AutomationStatusNotifier.postFailure(
                    context = appContext,
                    notificationId = NOTIF_ID_RESULT,
                    category = CarNotificationCategory.SECURITY,
                    title = appContext.getString(R.string.overheat_rain_fail_title),
                    body = appContext.getString(R.string.overheat_rain_fail_body, reason),
                    alertUser = true,
                    retryActionLabel = appContext.getString(R.string.overheat_action_close_windows),
                    retryPendingIntent = buildCloseWindowsNowIntent(appContext, zoneLabel),
                )
            }
        }

        private fun buildCloseWindowsNowIntent(appContext: Context, zoneLabel: String): PendingIntent {
            val intent = Intent(appContext, CabinOverheatActionReceiver::class.java).apply {
                action = CabinOverheatReceiver.ACTION_CLOSE_WINDOWS_NOW
                putExtra(CabinOverheatReceiver.EXTRA_ZONE_NAME, zoneLabel)
            }
            return PendingIntent.getBroadcast(
                appContext,
                REQ_CLOSE_NOW,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun buildCancelRainRetryIntent(appContext: Context): PendingIntent {
            val intent = Intent(appContext, CabinOverheatActionReceiver::class.java).apply {
                action = CabinOverheatReceiver.ACTION_CANCEL_RAIN_RETRY
            }
            return PendingIntent.getBroadcast(
                appContext,
                REQ_CANCEL_RETRY,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private suspend fun resolveSolarCoords(
            appContext: Context,
            sunshadeStore: AutoSunshadeStore,
            cachedPosition: com.openzeekr.app.net.model.PositionVo?,
        ): Pair<Double, Double>? {
            BtAutoSentryLocation.extractTrustedCarCoords(cachedPosition)?.let { return it }
            val c = sunshadeStore.current()
            if (c.cachedLat != null && c.cachedLon != null) return c.cachedLat to c.cachedLon
            BtAutoSentryLocation.phoneLocation(appContext)?.let { loc ->
                if (SolarCalculator.isValidCoordinate(loc.latitude, loc.longitude)) {
                    sunshadeStore.cacheLocation(loc.latitude, loc.longitude)
                    return loc.latitude to loc.longitude
                }
            }
            return null
        }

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
                if (retryAttempt > 0) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE,
                builder.build(),
            )
        }
    }
}
