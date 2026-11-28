package com.openzeekr.app.smartclimate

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
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.openzeekr.app.DepsHolder
import com.openzeekr.app.MainActivity
import com.openzeekr.app.R
import com.openzeekr.app.net.model.ServiceParameter
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.CarNotifier
import com.openzeekr.app.util.Logx
import com.openzeekr.app.widget.QuickActionWidget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Executes and renews the "Hold Until In Car" climate loop every 10 minutes (before Zeekr's
 * 15-minute `ZAF` window expires), dynamically stepping from Rapid Cool (`16.0 °C`) to the
 * configured comfort target (default `20.0 °C`) once the cabin cools down.
 */
class SmartClimateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        CarNotifier.ensureChannels(applicationContext)
        val cfg = SmartClimateStore.get(applicationContext).current()
        val targetStr = SmartClimateStore.formatCompactTemp(cfg.targetTempC)
        val titleRes = if (cfg.activeMode == SmartClimateStore.Mode.HEAT) {
            R.string.smart_climate_notif_title_heat
        } else {
            R.string.smart_climate_notif_title_cool
        }
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.VEHICLE.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(applicationContext.getString(titleRes, targetStr))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setOngoing(true)
            .build()
        return ForegroundInfo(NOTIF_ID_PROGRESS, notif)
    }

    override suspend fun doWork(): Result {
        val action = inputData.getString(KEY_ACTION) ?: ACTION_CYCLE
        if (action == ACTION_STOP_REMOTE) {
            val turnOffSeatVent = inputData.getBoolean(KEY_STOP_SEAT_VENT, false)
            sendAcOffBestEffort(turnOffSeatVent)
            dismissHoldNotification(applicationContext)
            refreshSurfaces(applicationContext)
            return Result.success()
        }

        val store = SmartClimateStore.get(applicationContext)
        val cfg = store.current()
        if (cfg.activeMode == SmartClimateStore.Mode.OFF) {
            dismissHoldNotification(applicationContext)
            refreshSurfaces(applicationContext)
            return Result.success()
        }

        val deps = (applicationContext as? DepsHolder)?.deps ?: return Result.failure()
        val secrets = deps.config.current()
        if (secrets.vin.isBlank() || !secrets.cloudReady) {
            store.update {
                it.copy(
                    activeMode = SmartClimateStore.Mode.OFF,
                    startedAtMs = 0L,
                    lastSummary = applicationContext.getString(R.string.widget_status_sign_in),
                )
            }
            dismissHoldNotification(applicationContext)
            refreshSurfaces(applicationContext)
            return Result.success()
        }

        val isInitial = inputData.getBoolean(KEY_IS_INITIAL, false)
        // Fetch live vehicle status so we know interiorTemp, SoC, and whether the car started driving.
        // If status() fails transiently on initial start, fall back to the cached VehicleStatusHolder state.
        val status = when (val st = deps.control.status()) {
            is CallResult.Ok -> st.value
            is CallResult.Err -> {
                Logx.w("smartclimate", "status poll failed (${st.message}), falling back to cached state")
                deps.vehicleState.state.value
            }
        }

        // Re-check store in case user cancelled while status() was in flight!
        val latestCfg = store.current()
        if (latestCfg.activeMode == SmartClimateStore.Mode.OFF) {
            dismissHoldNotification(applicationContext)
            refreshSurfaces(applicationContext)
            return Result.success()
        }

        val basic = status?.basicVehicleStatus
        val speedKmh = basic?.speed ?: 0
        val engineOn = basic?.engineStatus?.let {
            it.isNotBlank() && !it.equals("engine-off", ignoreCase = true) && it != "0"
        } ?: false
        val climate = status?.additionalVehicleStatus?.climateStatus
        val interiorTempC = climate?.interiorTemp?.trim()?.toDoubleOrNull()
        val ev = status?.additionalVehicleStatus?.electricVehicleStatus
        val socPct = ev?.stateOfCharge?.trim()?.toIntOrNull()
            ?: ev?.chargeLevel?.trim()?.toIntOrNull()
        val seatCoolSupported = deps.capabilities.state.value.seatCool
        val nowMs = System.currentTimeMillis()
        val timeStr = LocalTime.now().format(TIME_FMT)

        val decision = SmartClimateStore.evaluateCycle(
            cfg = latestCfg,
            nowMs = nowMs,
            isInitialStart = isInitial,
            interiorTempC = interiorTempC,
            socPct = socPct,
            speedKmh = speedKmh,
            engineOn = engineOn,
            seatCoolSupported = seatCoolSupported,
        )

        when (decision) {
            is SmartClimateStore.CycleDecision.StopMaxHold -> {
                val hadSeatVent = latestCfg.seatVentSentInSession
                store.update {
                    it.copy(
                        activeMode = SmartClimateStore.Mode.OFF,
                        startedAtMs = 0L,
                        currentSetpointSentC = 0.0,
                        seatVentSentInSession = false,
                        lastSummary = applicationContext.getString(
                            R.string.smart_climate_status_stopped_max,
                            decision.maxMinutes,
                            timeStr,
                        ),
                    )
                }
                cancelRenewalWork(applicationContext)
                sendAcOffBestEffort(hadSeatVent)
                dismissHoldNotification(applicationContext)
                refreshSurfaces(applicationContext)
                return Result.success()
            }

            SmartClimateStore.CycleDecision.StopVehicleActive -> {
                // User is in the car driving -> stop phone renewal loop WITHOUT turning off their A/C!
                store.update {
                    it.copy(
                        activeMode = SmartClimateStore.Mode.OFF,
                        startedAtMs = 0L,
                        currentSetpointSentC = 0.0,
                        seatVentSentInSession = false,
                        lastSummary = applicationContext.getString(R.string.smart_climate_status_stopped_driving, timeStr),
                    )
                }
                cancelRenewalWork(applicationContext)
                dismissHoldNotification(applicationContext)
                refreshSurfaces(applicationContext)
                return Result.success()
            }

            is SmartClimateStore.CycleDecision.StopLowSoc -> {
                val hadSeatVent = latestCfg.seatVentSentInSession
                store.update {
                    it.copy(
                        activeMode = SmartClimateStore.Mode.OFF,
                        startedAtMs = 0L,
                        currentSetpointSentC = 0.0,
                        seatVentSentInSession = false,
                        lastSummary = applicationContext.getString(
                            R.string.smart_climate_status_stopped_soc,
                            decision.socPct,
                            decision.minSocPct,
                            timeStr,
                        ),
                    )
                }
                cancelRenewalWork(applicationContext)
                if (!isInitial) sendAcOffBestEffort(hadSeatVent)
                dismissHoldNotification(applicationContext)
                refreshSurfaces(applicationContext)
                return Result.success()
            }

            is SmartClimateStore.CycleDecision.SendSetpoint -> {
                val tempParam = String.format(Locale.US, "%.1f", decision.setpointC)
                val acParams = listOf(
                    ServiceParameter("AC", "true"),
                    ServiceParameter("AC.temp", tempParam),
                    ServiceParameter("AC.duration", "15"),
                )
                when (val res = deps.control.send(Command.CLIMATE_ZAF, acParams)) {
                    is CallResult.Ok -> {
                        var seatSent = latestCfg.seatVentSentInSession
                        if (decision.enableDriverSeatVent) {
                            delay(800L)
                            val seatParams = listOf(
                                ServiceParameter("SV.11", "true"),
                                ServiceParameter("SV.11.level", "3"),
                                ServiceParameter("SV.11.duration", "15"),
                                ServiceParameter("SH.11", "false"),
                            )
                            if (deps.control.send(Command.CLIMATE_ZAF, seatParams) is CallResult.Ok) {
                                seatSent = true
                            }
                        } else if (seatSent && !decision.isRapidPhase) {
                            // Cabin reached comfort target -> gently turn off Lv 3 seat blast.
                            delay(800L)
                            deps.control.send(Command.CLIMATE_ZAF, listOf(ServiceParameter("SV.11", "false")))
                            seatSent = false
                        }

                        val elapsedMin = if (latestCfg.startedAtMs > 0L) {
                            ((nowMs - latestCfg.startedAtMs).coerceAtLeast(0L) / 60_000L).toInt()
                        } else {
                            0
                        }
                        val targetLabel = SmartClimateStore.formatCompactTemp(latestCfg.targetTempC)
                        val cabinLabel = interiorTempC?.let {
                            String.format(Locale.US, "%.0f °C", it)
                        } ?: "—"
                        val summary = buildActiveSummary(
                            mode = latestCfg.activeMode,
                            isRapid = decision.isRapidPhase,
                            targetLabel = targetLabel,
                            cabinLabel = cabinLabel,
                            elapsedMin = elapsedMin,
                        )

                        val updated = store.update {
                            it.copy(
                                currentSetpointSentC = decision.setpointC,
                                lastCabinTempC = interiorTempC,
                                seatVentSentInSession = seatSent,
                                lastSummary = summary,
                            )
                        }
                        deps.vehicleState.refreshAfterCommand()
                        postHoldNotification(updated, summary)
                        refreshSurfaces(applicationContext)
                        scheduleNextRenewal(applicationContext)
                        Logx.d("smartclimate", "sent ZAF AC.temp=$tempParam (cabin=$cabinLabel) -> scheduled 10m renewal")
                    }

                    is CallResult.Err -> {
                        Logx.w("smartclimate", "ZAF command failed: ${res.message}")
                        if (isInitial) {
                            store.update {
                                it.copy(
                                    activeMode = SmartClimateStore.Mode.OFF,
                                    startedAtMs = 0L,
                                    currentSetpointSentC = 0.0,
                                    lastSummary = applicationContext.getString(
                                        R.string.smart_climate_status_err,
                                        res.message ?: "error",
                                    ),
                                )
                            }
                            dismissHoldNotification(applicationContext)
                            refreshSurfaces(applicationContext)
                        } else {
                            // Transient network blip during a hold session -> retry on next renewal window.
                            scheduleNextRenewal(applicationContext, delayMinutes = 3L)
                        }
                    }
                }
                return Result.success()
            }
        }
    }

    private suspend fun sendAcOffBestEffort(turnOffSeatVent: Boolean) {
        val deps = (applicationContext as? DepsHolder)?.deps ?: return
        val secrets = deps.config.current()
        if (secrets.vin.isBlank() || !secrets.cloudReady) return
        // Hard stop: shut down A/C, driver seat cooling/heating (even if tapped right after start
        // before seatVentSentInSession flipped), and cabin ventilation fan.
        runCatching {
            deps.control.send(Command.CLIMATE_ZAF, listOf(ServiceParameter("AC", "false")))
        }
        runCatching {
            delay(600L)
            deps.control.send(
                Command.CLIMATE_ZAF,
                listOf(
                    ServiceParameter("SV.11", "false"),
                    ServiceParameter("SH.11", "false"),
                ),
            )
        }
        runCatching {
            delay(600L)
            deps.control.send(Command.CABIN_OFF)
        }
        runCatching { deps.vehicleState.refreshAfterCommand() }
    }

    private fun buildActiveSummary(
        mode: SmartClimateStore.Mode,
        isRapid: Boolean,
        targetLabel: String,
        cabinLabel: String,
        elapsedMin: Int,
    ): String {
        val resId = when {
            mode == SmartClimateStore.Mode.HEAT && isRapid -> R.string.smart_climate_status_rapid_heat
            mode == SmartClimateStore.Mode.HEAT -> R.string.smart_climate_status_holding_heat
            isRapid -> R.string.smart_climate_status_rapid_cool
            else -> R.string.smart_climate_status_holding_cool
        }
        return applicationContext.getString(resId, targetLabel, cabinLabel, elapsedMin)
    }

    private fun postHoldNotification(cfg: SmartClimateStore.Config, summary: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        CarNotifier.ensureChannels(applicationContext)
        val targetStr = SmartClimateStore.formatCompactTemp(cfg.targetTempC)
        val titleRes = if (cfg.activeMode == SmartClimateStore.Mode.HEAT) {
            R.string.smart_climate_notif_title_heat
        } else {
            R.string.smart_climate_notif_title_cool
        }
        val openAppIntent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            applicationContext,
            REQ_OPEN_APP,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(applicationContext, SmartClimateActionReceiver::class.java).apply {
            action = SmartClimateActionReceiver.ACTION_STOP_USER
        }
        val stopPi = PendingIntent.getBroadcast(
            applicationContext,
            REQ_STOP_HOLD,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.VEHICLE.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(applicationContext.getString(titleRes, targetStr))
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setOngoing(true)
            .setContentIntent(contentPi)
            .addAction(
                com.openzeekr.core.R.drawable.ic_logo,
                applicationContext.getString(R.string.smart_climate_notif_action_stop),
                stopPi,
            )
            .build()
        NotificationManagerCompat.from(applicationContext).notify(NOTIF_ID_HOLD, notif)
    }

    companion object {
        private const val WORK_IMMEDIATE = "smart_climate_exec_now"
        private const val WORK_RENEW = "smart_climate_hold_renew"
        private const val KEY_ACTION = "action"
        private const val KEY_IS_INITIAL = "is_initial"
        private const val KEY_STOP_SEAT_VENT = "stop_seat_vent"
        private const val ACTION_CYCLE = "cycle"
        private const val ACTION_STOP_REMOTE = "stop_remote"
        private const val RENEW_INTERVAL_MINUTES = 10L
        private const val NOTIF_ID_PROGRESS = 4400
        private const val NOTIF_ID_HOLD = 4401
        private const val REQ_OPEN_APP = 4410
        private const val REQ_STOP_HOLD = 4411
        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
        private val uiRefreshScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** Toggles [mode] (if already running in [mode], stops and turns A/C off; else starts [mode]). */
        fun toggleMode(context: Context, mode: SmartClimateStore.Mode) {
            val appCtx = context.applicationContext
            val current = SmartClimateStore.get(appCtx).current().activeMode
            if (current == mode) {
                val timeStr = LocalTime.now().format(TIME_FMT)
                stopHold(
                    context = appCtx,
                    sendAcOff = true,
                    reasonSummary = appCtx.getString(R.string.smart_climate_status_stopped_user, timeStr),
                )
            } else {
                startMode(appCtx, mode)
            }
        }

        /** Starts (or switches to) [mode] immediately and updates all Lock/AOD/Home widgets & QS tile. */
        fun startMode(context: Context, mode: SmartClimateStore.Mode) {
            if (mode == SmartClimateStore.Mode.OFF) return
            val appCtx = context.applicationContext
            val store = SmartClimateStore.get(appCtx)
            val nowMs = System.currentTimeMillis()
            val cfg = store.current()
            val targetStr = SmartClimateStore.formatCompactTemp(cfg.targetTempC)
            val initialSetpoint = if (mode == SmartClimateStore.Mode.HEAT) {
                SmartClimateStore.RAPID_HEAT_TEMP_C
            } else {
                SmartClimateStore.RAPID_COOL_TEMP_C
            }
            val startRes = if (mode == SmartClimateStore.Mode.HEAT) {
                R.string.smart_climate_status_starting_heat
            } else {
                R.string.smart_climate_status_starting_cool
            }
            store.update {
                it.copy(
                    activeMode = mode,
                    startedAtMs = nowMs,
                    currentSetpointSentC = initialSetpoint,
                    lastSummary = appCtx.getString(startRes, targetStr),
                )
            }
            cancelRenewalWork(appCtx)
            refreshSurfaces(appCtx)

            val req = OneTimeWorkRequestBuilder<SmartClimateWorker>()
                .setInputData(workDataOf(KEY_ACTION to ACTION_CYCLE, KEY_IS_INITIAL to true))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                )
                .build()
            WorkManager.getInstance(appCtx)
                .enqueueUniqueWork(WORK_IMMEDIATE, ExistingWorkPolicy.REPLACE, req)
        }

        /**
         * Stops any active hold session.
         * - When [sendAcOff] is `true` (manual widget/tile/button stop), sends `CLIMATE_ZAF(AC=false)`.
         * - When [sendAcOff] is `false` (`ACTION_ACL_CONNECTED` car entry), cancels phone renewals
         *   without shutting off the car's climate while the user sits down.
         */
        fun stopHold(context: Context, sendAcOff: Boolean, reasonSummary: String) {
            val appCtx = context.applicationContext
            val store = SmartClimateStore.get(appCtx)
            val prev = store.current()
            if (prev.activeMode == SmartClimateStore.Mode.OFF && !sendAcOff) return
            val hadSeatVent = prev.seatVentSentInSession
            store.update {
                it.copy(
                    activeMode = SmartClimateStore.Mode.OFF,
                    startedAtMs = 0L,
                    currentSetpointSentC = 0.0,
                    seatVentSentInSession = false,
                    lastSummary = reasonSummary,
                )
            }
            cancelRenewalWork(appCtx)
            WorkManager.getInstance(appCtx).cancelUniqueWork(WORK_IMMEDIATE)
            dismissHoldNotification(appCtx)
            refreshSurfaces(appCtx)

            if (sendAcOff) {
                val req = OneTimeWorkRequestBuilder<SmartClimateWorker>()
                    .setInputData(
                        workDataOf(
                            KEY_ACTION to ACTION_STOP_REMOTE,
                            KEY_STOP_SEAT_VENT to hadSeatVent,
                        ),
                    )
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .setConstraints(
                        Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                    )
                    .build()
                WorkManager.getInstance(appCtx)
                    .enqueueUniqueWork(WORK_IMMEDIATE, ExistingWorkPolicy.REPLACE, req)
            }
        }

        private fun scheduleNextRenewal(context: Context, delayMinutes: Long = RENEW_INTERVAL_MINUTES) {
            val req = OneTimeWorkRequestBuilder<SmartClimateWorker>()
                .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
                .setInputData(workDataOf(KEY_ACTION to ACTION_CYCLE, KEY_IS_INITIAL to false))
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                )
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(WORK_RENEW, ExistingWorkPolicy.REPLACE, req)
        }

        private fun cancelRenewalWork(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_RENEW)
        }

        internal fun dismissHoldNotification(context: Context) {
            NotificationManagerCompat.from(context.applicationContext).cancel(NOTIF_ID_HOLD)
        }

        /** Refreshes Lock Screen / AOD brief widgets, Quick Settings Tile, and Glance Home widgets. */
        fun refreshSurfaces(context: Context) {
            val appCtx = context.applicationContext
            SmartClimateLockWidget.refreshAll(appCtx)
            SmartClimateTileService.requestRefresh(appCtx)
            uiRefreshScope.launch {
                QuickActionWidget.refreshAll(appCtx)
            }
        }
    }
}
