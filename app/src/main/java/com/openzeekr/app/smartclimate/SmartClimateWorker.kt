package com.openzeekr.app.smartclimate

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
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
import com.openzeekr.app.resilience.AutomationStatusNotifier
import com.openzeekr.app.resilience.CloudRetryPolicy
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.CarNotifier
import com.openzeekr.app.util.Logx
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.widget.QuickActionWidget
import com.openzeekr.app.widget.WidgetConfirmGuard
import kotlinx.coroutines.CancellationException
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
 *
 * Includes resilient fallbacks & a single self-updating notification (`NOTIF_ID_HOLD`):
 *  - Initial start retries (`15s -> 45s -> 90s`) when waking a sleeping/offline car (`088028`).
 *  - Guaranteed Hard-Stop retries (`15s -> 30s -> 60s -> 2m`) so tapping Stop in an elevator
 *    still shuts off A/C, seat vent, and cabin fan as soon as signal returns (cancelled automatically
 *    if you enter the car before signal returns).
 */
class SmartClimateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        CarNotifier.ensureChannels(applicationContext)
        val action = inputData.getString(KEY_ACTION) ?: ACTION_CYCLE
        val titleText = if (action == ACTION_STOP_REMOTE) {
            applicationContext.getString(R.string.smart_climate_action_stop_now)
        } else {
            val cfg = SmartClimateStore.get(applicationContext).current()
            val targetStr = SmartClimateStore.formatCompactTemp(cfg.targetTempC)
            val titleRes = if (cfg.activeMode == SmartClimateStore.Mode.HEAT) {
                R.string.smart_climate_notif_title_heat
            } else {
                R.string.smart_climate_notif_title_cool
            }
            applicationContext.getString(titleRes, targetStr)
        }
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.VEHICLE.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(titleText)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setOngoing(true)
            .build()
        return ForegroundInfo(NOTIF_ID_PROGRESS, notif)
    }

    override suspend fun doWork(): Result {
        val action = inputData.getString(KEY_ACTION) ?: ACTION_CYCLE
        val retryAttempt = inputData.getInt(KEY_RETRY_ATTEMPT, 0)
        if (action == ACTION_STOP_REMOTE) {
            return executeHardStop(retryAttempt)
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
                    retryAttempt = 0,
                    lastSummary = applicationContext.getString(R.string.widget_status_sign_in),
                )
            }
            dismissHoldNotification(applicationContext)
            refreshSurfaces(applicationContext)
            return Result.success()
        }

        val isInitial = inputData.getBoolean(KEY_IS_INITIAL, false)
        val statusResult = deps.control.status()
        val liveStatus = (statusResult as? CallResult.Ok)?.value
        if (statusResult is CallResult.Err) {
            Logx.w("smartclimate", "status poll failed (${statusResult.message}); using neutral driving fields")
        }

        // Re-check store in case user cancelled while status() was in flight!
        val latestCfg = store.current()
        if (isStopped || latestCfg.activeMode == SmartClimateStore.Mode.OFF) {
            dismissHoldNotification(applicationContext)
            refreshSurfaces(applicationContext)
            return Result.success()
        }
        val sessionMode = latestCfg.activeMode
        val sessionStartedAt = latestCfg.startedAtMs

        // Only trust live status for speed/engineOn/interiorTempC (stale foreground cache can falsely look like driving!)
        val basic = liveStatus?.basicVehicleStatus
        val speedKmh = basic?.speed ?: 0
        val engineOn = basic?.engineStatus?.let {
            it.isNotBlank() && !it.equals("engine-off", ignoreCase = true) && it != "0"
        } ?: false
        val climate = liveStatus?.additionalVehicleStatus?.climateStatus
        val interiorTempC = climate?.interiorTemp?.trim()?.toDoubleOrNull()
        val ev = (liveStatus ?: deps.vehicleState.state.value)?.additionalVehicleStatus?.electricVehicleStatus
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
                stopHold(
                    context = applicationContext,
                    sendAcOff = true,
                    reasonSummary = applicationContext.getString(
                        R.string.smart_climate_status_stopped_max,
                        decision.maxMinutes,
                        timeStr,
                    ),
                )
                return Result.success()
            }

            SmartClimateStore.CycleDecision.StopVehicleActive -> {
                // User is in the car driving -> stop phone renewal loop WITHOUT turning off their A/C!
                stopHold(
                    context = applicationContext,
                    sendAcOff = false,
                    reasonSummary = applicationContext.getString(R.string.smart_climate_status_stopped_driving, timeStr),
                )
                return Result.success()
            }

            is SmartClimateStore.CycleDecision.StopLowSoc -> {
                stopHold(
                    context = applicationContext,
                    sendAcOff = !isInitial,
                    reasonSummary = applicationContext.getString(
                        R.string.smart_climate_status_stopped_soc,
                        decision.socPct,
                        decision.minSocPct,
                        timeStr,
                    ),
                )
                return Result.success()
            }

            is SmartClimateStore.CycleDecision.SendSetpoint -> {
                val tempParam = String.format(Locale.US, "%.1f", decision.setpointC)
                val acParams = listOf(
                    ServiceParameter("AC", "true"),
                    ServiceParameter("AC.temp", tempParam),
                    ServiceParameter("AC.duration", "15"),
                )
                when (val res = com.openzeekr.app.resilience.CloudCommandChain.sendCommand(deps.control, Command.CLIMATE_ZAF, acParams)) {
                    is CallResult.Ok -> {
                        // Verify session was not stopped or switched while send() was in flight!
                        val postCfg = store.current()
                        if (isStopped || postCfg.activeMode != sessionMode || postCfg.startedAtMs != sessionStartedAt) {
                            return Result.success()
                        }

                        var seatSent = postCfg.seatVentSentInSession
                        if (decision.enableDriverSeatVent) {
                            val seatParams = listOf(
                                ServiceParameter("rce.ventilation.front-left", "3"),
                            )
                            if (com.openzeekr.app.resilience.CloudCommandChain.sendCommand(
                                    deps.control,
                                    Command.SEAT_COOL_RCE2,
                                    seatParams,
                                    minGapMs = 2_500L,
                                ) is CallResult.Ok
                            ) {
                                seatSent = true
                            }
                        } else if (seatSent && (!decision.isRapidPhase || postCfg.activeMode != SmartClimateStore.Mode.COOL)) {
                            com.openzeekr.app.resilience.CloudCommandChain.sendCommand(
                                deps.control,
                                Command.SEAT_COOL_RCE2,
                                listOf(ServiceParameter("rce.ventilation.front-left", "0")),
                                minGapMs = 2_500L,
                            )
                            seatSent = false
                        }

                        val afterSeatCfg = store.current()
                        if (isStopped || afterSeatCfg.activeMode != sessionMode || afterSeatCfg.startedAtMs != sessionStartedAt) {
                            return Result.success()
                        }

                        val elapsedMin = if (afterSeatCfg.startedAtMs > 0L) {
                            ((nowMs - afterSeatCfg.startedAtMs).coerceAtLeast(0L) / 60_000L).toInt()
                        } else {
                            0
                        }
                        val targetLabel = SmartClimateStore.formatCompactTemp(afterSeatCfg.targetTempC)
                        val cabinLabel = interiorTempC?.let {
                            String.format(Locale.US, "%.0f °C", it)
                        } ?: "—"
                        val baseSummary = buildActiveSummary(
                            mode = afterSeatCfg.activeMode,
                            isRapid = decision.isRapidPhase,
                            targetLabel = targetLabel,
                            cabinLabel = cabinLabel,
                            elapsedMin = elapsedMin,
                        )
                        val summary = if (retryAttempt > 0) {
                            "$baseSummary (${applicationContext.getString(R.string.resilience_recovered_suffix, retryAttempt)})"
                        } else {
                            baseSummary
                        }

                        val updated = store.update {
                            if (it.activeMode != sessionMode || it.startedAtMs != sessionStartedAt) return@update it
                            it.copy(
                                currentSetpointSentC = decision.setpointC,
                                lastCabinTempC = interiorTempC,
                                seatVentSentInSession = seatSent,
                                retryAttempt = 0,
                                lastSummary = summary,
                            )
                        }
                        if (updated.activeMode != sessionMode || updated.startedAtMs != sessionStartedAt) {
                            return Result.success()
                        }
                        deps.vehicleState.refreshAfterCommand()
                        postHoldNotification(updated, summary)
                        refreshSurfaces(applicationContext)
                        scheduleNextRenewal(applicationContext, append = !isInitial)
                        pushClimateHandoffAsync(
                            context = applicationContext,
                            tempC = updated.targetTempC,
                            mode = updated.activeMode.name.lowercase(Locale.US),
                            validMinutes = 45L,
                            rapid = decision.isRapidPhase,
                        )
                        Logx.d("smartclimate", "sent ZAF AC.temp=$tempParam (cabin=$cabinLabel) -> scheduled 10m renewal")
                    }

                    is CallResult.Err -> {
                        val postCfg = store.current()
                        if (isStopped || postCfg.activeMode != sessionMode || postCfg.startedAtMs != sessionStartedAt) {
                            return Result.success()
                        }
                        val friendly = CloudRetryPolicy.friendlyReason(applicationContext, res.message)
                        Logx.w("smartclimate", "ZAF command failed (initial=$isInitial, attempt=$retryAttempt): ${res.message}")
                        if (isInitial) {
                            val nextDelaySec = if (CloudRetryPolicy.isTransient(res.message)) {
                                CloudRetryPolicy.nextDelaySeconds(retryAttempt, CloudRetryPolicy.CLIMATE_START_BACKOFF_SEC)
                            } else {
                                null
                            }
                            if (nextDelaySec != null) {
                                val nextAttemptNum = retryAttempt + 1
                                val maxRetries = CloudRetryPolicy.CLIMATE_START_BACKOFF_SEC.size
                                val retryBody = applicationContext.getString(
                                    R.string.smart_climate_retry_start_body,
                                    friendly,
                                    nextDelaySec,
                                )
                                store.update {
                                    if (it.activeMode != sessionMode || it.startedAtMs != sessionStartedAt) return@update it
                                    it.copy(retryAttempt = nextAttemptNum, lastSummary = retryBody)
                                }
                                refreshSurfaces(applicationContext)
                                AutomationStatusNotifier.postRetrying(
                                    context = applicationContext,
                                    notificationId = NOTIF_ID_HOLD,
                                    category = CarNotificationCategory.VEHICLE,
                                    title = applicationContext.getString(
                                        R.string.smart_climate_retry_start_title,
                                        nextAttemptNum,
                                        maxRetries,
                                    ),
                                    body = retryBody,
                                    attemptNumber = nextAttemptNum,
                                    maxRetries = maxRetries,
                                    cancelActionLabel = applicationContext.getString(R.string.smart_climate_notif_action_stop),
                                    cancelPendingIntent = buildStopPendingIntent(),
                                )
                                scheduleInitialRetry(nextAttemptNum, nextDelaySec)
                            } else {
                                val failedMode = sessionMode
                                store.update {
                                    if (it.activeMode != sessionMode || it.startedAtMs != sessionStartedAt) return@update it
                                    it.copy(
                                        activeMode = SmartClimateStore.Mode.OFF,
                                        startedAtMs = 0L,
                                        currentSetpointSentC = 0.0,
                                        retryAttempt = 0,
                                        lastSummary = applicationContext.getString(
                                            R.string.smart_climate_status_err,
                                            friendly,
                                        ),
                                    )
                                }
                                refreshSurfaces(applicationContext)
                                val retryPi = PendingIntent.getBroadcast(
                                    applicationContext,
                                    REQ_RETRY_START,
                                    Intent(applicationContext, SmartClimateActionReceiver::class.java).apply {
                                        this.action = SmartClimateActionReceiver.ACTION_RETRY_START
                                        putExtra(SmartClimateActionReceiver.EXTRA_MODE, failedMode.name)
                                    },
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                                )
                                AutomationStatusNotifier.postFailure(
                                    context = applicationContext,
                                    notificationId = NOTIF_ID_HOLD,
                                    category = CarNotificationCategory.VEHICLE,
                                    title = applicationContext.getString(R.string.smart_climate_fail_start_title),
                                    body = applicationContext.getString(R.string.smart_climate_fail_start_body, friendly),
                                    alertUser = true,
                                    retryActionLabel = applicationContext.getString(R.string.resilience_action_retry),
                                    retryPendingIntent = retryPi,
                                )
                            }
                        } else if (CloudRetryPolicy.isTransient(res.message)) {
                            // Transient network blip during an already-active hold session -> retry in 3 min.
                            scheduleNextRenewal(applicationContext, delayMinutes = 3L, append = true)
                        } else {
                            // Permanent auth/config error during renewal -> stop hold and alert user once.
                            store.update {
                                if (it.activeMode != sessionMode || it.startedAtMs != sessionStartedAt) return@update it
                                it.copy(
                                    activeMode = SmartClimateStore.Mode.OFF,
                                    startedAtMs = 0L,
                                    currentSetpointSentC = 0.0,
                                    seatVentSentInSession = false,
                                    retryAttempt = 0,
                                    lastSummary = applicationContext.getString(R.string.smart_climate_status_err, friendly),
                                )
                            }
                            refreshSurfaces(applicationContext)
                            AutomationStatusNotifier.postFailure(
                                context = applicationContext,
                                notificationId = NOTIF_ID_HOLD,
                                category = CarNotificationCategory.VEHICLE,
                                title = applicationContext.getString(R.string.smart_climate_fail_start_title),
                                body = applicationContext.getString(R.string.smart_climate_fail_start_body, friendly),
                                alertUser = true,
                            )
                        }
                    }
                }
                return Result.success()
            }
        }
    }

    private suspend fun executeHardStop(retryAttempt: Int): Result {
        // Abort stop-retry if user started a brand new Smart Climate session or already entered the car!
        if (SmartClimateStore.get(applicationContext).current().activeMode != SmartClimateStore.Mode.OFF) {
            return Result.success()
        }
        val requestedAtMs = inputData.getLong(KEY_STOP_REQUESTED_AT_MS, 0L)
        if (requestedAtMs > 0L && (System.currentTimeMillis() - requestedAtMs) > MAX_STOP_STALE_MS) {
            Logx.d("smartclimate", "skipping stale offline hard-stop (>15m old; ZAF window already expired)")
            dismissHoldNotification(applicationContext)
            return Result.success()
        }
        if (BtAutoSentryStore.get(applicationContext).isTargetDeviceConnected(applicationContext)) {
            Logx.d("smartclimate", "skipping queued offline hard-stop: car Bluetooth is now connected")
            dismissHoldNotification(applicationContext)
            return Result.success()
        }

        val stopSeatHeat = inputData.getBoolean(KEY_STOP_SEAT_HEAT, true)
        val stopSeatVent = inputData.getBoolean(KEY_STOP_SEAT_VENT, true)
        when (val res = sendHardStopCommands(stopSeatHeat = stopSeatHeat, stopSeatVent = stopSeatVent)) {
            is CallResult.Ok -> {
                if (isStopped || SmartClimateStore.get(applicationContext).current().activeMode != SmartClimateStore.Mode.OFF) {
                    return Result.success()
                }
                val timeStr = LocalTime.now().format(TIME_FMT)
                if (retryAttempt > 0) {
                    AutomationStatusNotifier.postCompleted(
                        context = applicationContext,
                        notificationId = NOTIF_ID_HOLD,
                        category = CarNotificationCategory.VEHICLE,
                        title = applicationContext.getString(R.string.smart_climate_stop_recovered_title),
                        body = applicationContext.getString(R.string.smart_climate_stop_recovered_body, timeStr),
                        recoveredAfterAttempt = retryAttempt,
                        silent = true,
                    )
                } else {
                    dismissHoldNotification(applicationContext)
                }
                refreshSurfaces(applicationContext)
            }
            is CallResult.Err -> {
                if (isStopped || SmartClimateStore.get(applicationContext).current().activeMode != SmartClimateStore.Mode.OFF) {
                    return Result.success()
                }
                val friendly = CloudRetryPolicy.friendlyReason(applicationContext, res.message)
                val nextDelaySec = if (CloudRetryPolicy.isTransient(res.message)) {
                    CloudRetryPolicy.nextDelaySeconds(retryAttempt, CloudRetryPolicy.CLIMATE_STOP_BACKOFF_SEC)
                } else {
                    null
                }
                if (nextDelaySec != null) {
                    val nextAttemptNum = retryAttempt + 1
                    val maxRetries = CloudRetryPolicy.CLIMATE_STOP_BACKOFF_SEC.size
                    val retryBody = applicationContext.getString(
                        R.string.smart_climate_retry_stop_body,
                        friendly,
                        nextDelaySec,
                    )
                    Logx.w("smartclimate", "Hard-stop AC=false failed ($friendly) -> retry $nextAttemptNum/$maxRetries in ${nextDelaySec}s")
                    SmartClimateStore.get(applicationContext).update { it.copy(lastSummary = retryBody) }
                    AutomationStatusNotifier.postRetrying(
                        context = applicationContext,
                        notificationId = NOTIF_ID_HOLD,
                        category = CarNotificationCategory.VEHICLE,
                        title = applicationContext.getString(
                            R.string.smart_climate_retry_stop_title,
                            nextAttemptNum,
                            maxRetries,
                        ),
                        body = retryBody,
                        attemptNumber = nextAttemptNum,
                        maxRetries = maxRetries,
                    )
                    scheduleStopRetry(nextAttemptNum, nextDelaySec, requestedAtMs, stopSeatHeat, stopSeatVent)
                } else {
                    Logx.w("smartclimate", "Hard-stop AC=false exhausted retries: ${res.message}")
                    AutomationStatusNotifier.postFailure(
                        context = applicationContext,
                        notificationId = NOTIF_ID_HOLD,
                        category = CarNotificationCategory.VEHICLE,
                        title = applicationContext.getString(R.string.smart_climate_fail_stop_title),
                        body = applicationContext.getString(R.string.smart_climate_fail_stop_body, friendly),
                        alertUser = true,
                        retryActionLabel = applicationContext.getString(R.string.smart_climate_action_stop_now),
                        retryPendingIntent = buildStopPendingIntent(),
                    )
                }
            }
        }
        return Result.success()
    }

    /**
     * Hard-stops A/C (`AC=false`), plus driver seat heating (`SH.11=false`) and/or driver seat
     * ventilation (`RCE_2` `rce.ventilation.front-left=0`) only when active in the stopped session,
     * followed by cabin ventilation (`CABIN_OFF`). Returns the primary `AC=false` [CallResult].
     */
    private suspend fun sendHardStopCommands(
        stopSeatHeat: Boolean = true,
        stopSeatVent: Boolean = true,
    ): CallResult<*> {
        val deps = (applicationContext as? DepsHolder)?.deps
            ?: return CallResult.Err("App not initialized")
        val secrets = deps.config.current()
        if (secrets.vin.isBlank() || !secrets.cloudReady) return CallResult.Ok(Unit)

        val acOff = runCatching {
            com.openzeekr.app.resilience.CloudCommandChain.sendCommand(
                deps.control,
                Command.CLIMATE_ZAF,
                listOf(ServiceParameter("AC", "false")),
                minGapMs = 2_000L,
            )
        }.getOrElse {
            if (it is CancellationException) throw it
            CallResult.Err(it.message ?: "Network error")
        }
        if (acOff is CallResult.Err) return acOff

        if (stopSeatHeat) {
            runCatching {
                com.openzeekr.app.resilience.CloudCommandChain.sendCommand(
                    deps.control,
                    Command.CLIMATE_ZAF,
                    listOf(ServiceParameter("SH.11", "false")),
                    minGapMs = 2_000L,
                )
            }.onFailure { if (it is CancellationException) throw it }
        }
        if (stopSeatVent) {
            runCatching {
                com.openzeekr.app.resilience.CloudCommandChain.sendCommand(
                    deps.control,
                    Command.SEAT_COOL_RCE2,
                    listOf(ServiceParameter("rce.ventilation.front-left", "0")),
                    minGapMs = 2_000L,
                )
            }.onFailure { if (it is CancellationException) throw it }
        }
        runCatching {
            com.openzeekr.app.resilience.CloudCommandChain.sendCommand(
                deps.control,
                Command.CABIN_OFF,
                minGapMs = 2_000L,
            )
        }.onFailure { if (it is CancellationException) throw it }
        runCatching { deps.vehicleState.refreshAfterCommand() }
            .onFailure { if (it is CancellationException) throw it }
        return acOff
    }

    private fun scheduleInitialRetry(nextAttempt: Int, delaySec: Int) {
        val req = OneTimeWorkRequestBuilder<SmartClimateWorker>()
            .setInitialDelay(delaySec.toLong(), TimeUnit.SECONDS)
            .setConstraints(NET_CONSTRAINTS)
            .setInputData(
                workDataOf(
                    KEY_ACTION to ACTION_CYCLE,
                    KEY_IS_INITIAL to true,
                    KEY_RETRY_ATTEMPT to nextAttempt,
                ),
            )
            .build()
        WorkManager.getInstance(applicationContext)
            .enqueueUniqueWork(WORK_IMMEDIATE, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    private fun scheduleStopRetry(
        nextAttempt: Int,
        delaySec: Int,
        requestedAtMs: Long,
        stopSeatHeat: Boolean,
        stopSeatVent: Boolean,
    ) {
        val req = OneTimeWorkRequestBuilder<SmartClimateWorker>()
            .setInitialDelay(delaySec.toLong(), TimeUnit.SECONDS)
            .setConstraints(NET_CONSTRAINTS)
            .setInputData(
                workDataOf(
                    KEY_ACTION to ACTION_STOP_REMOTE,
                    KEY_RETRY_ATTEMPT to nextAttempt,
                    KEY_STOP_REQUESTED_AT_MS to requestedAtMs,
                    KEY_STOP_SEAT_HEAT to stopSeatHeat,
                    KEY_STOP_SEAT_VENT to stopSeatVent,
                ),
            )
            .build()
        WorkManager.getInstance(applicationContext)
            .enqueueUniqueWork(WORK_STOP, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    private fun buildStopPendingIntent(): PendingIntent {
        val stopIntent = Intent(applicationContext, SmartClimateActionReceiver::class.java).apply {
            action = SmartClimateActionReceiver.ACTION_STOP_USER
        }
        return PendingIntent.getBroadcast(
            applicationContext,
            REQ_STOP_HOLD,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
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
        if (!AutomationStatusNotifier.canPost(applicationContext)) return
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
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.VEHICLE.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(applicationContext.getString(titleRes, targetStr))
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(0, 0, false)
            .setContentIntent(contentPi)
            .addAction(
                com.openzeekr.core.R.drawable.ic_logo,
                applicationContext.getString(R.string.smart_climate_notif_action_stop),
                buildStopPendingIntent(),
            )
            .build()
        runCatching { NotificationManagerCompat.from(applicationContext).notify(NOTIF_ID_HOLD, notif) }
    }

    companion object {
        private const val WORK_IMMEDIATE = "smart_climate_exec_now"
        private const val WORK_RENEW = "smart_climate_hold_renew"
        private const val WORK_STOP = "smart_climate_hard_stop"
        private const val KEY_ACTION = "action"
        private const val KEY_IS_INITIAL = "is_initial"
        private const val KEY_RETRY_ATTEMPT = "retry_attempt"
        private const val KEY_STOP_REQUESTED_AT_MS = "stop_requested_at_ms"
        private const val KEY_STOP_SEAT_HEAT = "stop_seat_heat"
        private const val KEY_STOP_SEAT_VENT = "stop_seat_vent"
        private const val ACTION_CYCLE = "cycle"
        private const val ACTION_STOP_REMOTE = "stop_remote"
        private const val RENEW_INTERVAL_MINUTES = 10L
        private const val MAX_STOP_STALE_MS = 15 * 60_000L
        private const val NOTIF_ID_PROGRESS = 4400
        private const val NOTIF_ID_HOLD = 4401
        private const val REQ_OPEN_APP = 4410
        private const val REQ_STOP_HOLD = 4411
        private const val REQ_RETRY_START = 4412
        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
        private val NET_CONSTRAINTS = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        private val uiRefreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** Toggles [mode] (if already running in [mode], hard-stops A/C + seat vent + fan; else starts [mode]). */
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

        /** Starts (or switches to) [mode] immediately and updates all Lock/AOD/Home widgets & QS tiles. */
        fun startMode(context: Context, mode: SmartClimateStore.Mode) {
            if (mode == SmartClimateStore.Mode.OFF) return
            val appCtx = context.applicationContext
            WidgetConfirmGuard.clearPending(appCtx, WidgetConfirmGuard.GuardedAction.SMART_COOL)
            WidgetConfirmGuard.clearPending(appCtx, WidgetConfirmGuard.GuardedAction.SMART_HEAT)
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
                    retryAttempt = 0,
                    lastSummary = appCtx.getString(startRes, targetStr),
                )
            }
            val wm = WorkManager.getInstance(appCtx)
            wm.cancelUniqueWork(WORK_RENEW)
            wm.cancelUniqueWork(WORK_STOP)
            refreshSurfaces(appCtx)

            val req = OneTimeWorkRequestBuilder<SmartClimateWorker>()
                .setInputData(
                    workDataOf(
                        KEY_ACTION to ACTION_CYCLE,
                        KEY_IS_INITIAL to true,
                        KEY_RETRY_ATTEMPT to 0,
                    ),
                )
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(NET_CONSTRAINTS)
                .build()
            wm.enqueueUniqueWork(WORK_IMMEDIATE, ExistingWorkPolicy.REPLACE, req)
        }

        /**
         * Called on car `ACTION_ACL_CONNECTED`. Always cancels any queued offline `WORK_STOP` (so
         * tapping Stop in an underground garage never shuts off A/C mid-drive once signal returns),
         * and cleanly finishes any active Hold Until In Car session without shutting off A/C.
         * Returns the async BT/ntfy handoff [kotlinx.coroutines.Job] if launched so a BroadcastReceiver
         * can keep the process awake via `goAsync()` until handoff completes.
         */
        fun onCarBluetoothConnected(context: Context, reasonSummary: String): kotlinx.coroutines.Job? {
            val appCtx = context.applicationContext
            WorkManager.getInstance(appCtx).cancelUniqueWork(WORK_STOP)
            val cur = SmartClimateStore.get(appCtx).current()
            return if (cur.activeMode != SmartClimateStore.Mode.OFF) {
                // Re-send handoff as you enter so even a car that was asleep when Smart Climate started
                // latches your target temperature onto native ECARX HVAC for the entire drive!
                val handoffJob = pushClimateHandoffAsync(
                    context = appCtx,
                    tempC = cur.targetTempC,
                    mode = cur.activeMode.name.lowercase(Locale.US),
                    validMinutes = 10L,
                )
                stopHold(context = appCtx, sendAcOff = false, reasonSummary = reasonSummary)
                handoffJob
            } else {
                dismissHoldNotification(appCtx)
                null
            }
        }

        /**
         * Stops any active hold session.
         * - When [sendAcOff] is `true` (manual widget/tile/button stop), sends `CLIMATE_ZAF(AC=false)`
         *   + seat cooling/heating off (only if started by the session) + `CABIN_OFF` with automatic offline retries.
         * - When [sendAcOff] is `false` (`ACTION_ACL_CONNECTED` car entry), cancels phone renewals
         *   without shutting off the car's climate while the user sits down.
         */
        fun stopHold(context: Context, sendAcOff: Boolean, reasonSummary: String) {
            val appCtx = context.applicationContext
            WidgetConfirmGuard.clearPending(appCtx, WidgetConfirmGuard.GuardedAction.SMART_COOL)
            WidgetConfirmGuard.clearPending(appCtx, WidgetConfirmGuard.GuardedAction.SMART_HEAT)
            val store = SmartClimateStore.get(appCtx)
            val prev = store.current()
            if (prev.activeMode == SmartClimateStore.Mode.OFF && !sendAcOff) return
            val stopSeatHeat = prev.activeMode == SmartClimateStore.Mode.HEAT || prev.activeMode == SmartClimateStore.Mode.OFF
            val stopSeatVent = prev.seatVentSentInSession || prev.activeMode == SmartClimateStore.Mode.OFF
            store.update {
                it.copy(
                    activeMode = SmartClimateStore.Mode.OFF,
                    startedAtMs = 0L,
                    currentSetpointSentC = 0.0,
                    seatVentSentInSession = false,
                    retryAttempt = 0,
                    lastSummary = reasonSummary,
                )
            }
            val wm = WorkManager.getInstance(appCtx)
            wm.cancelUniqueWork(WORK_RENEW)
            wm.cancelUniqueWork(WORK_IMMEDIATE)
            if (!sendAcOff) {
                wm.cancelUniqueWork(WORK_STOP)
            }
            dismissHoldNotification(appCtx)
            refreshSurfaces(appCtx)

            if (sendAcOff) {
                pushClimateHandoffAsync(context = appCtx, tempC = 0.0, mode = "off", validMinutes = 0L)
                val req = OneTimeWorkRequestBuilder<SmartClimateWorker>()
                    .setInputData(
                        workDataOf(
                            KEY_ACTION to ACTION_STOP_REMOTE,
                            KEY_RETRY_ATTEMPT to 0,
                            KEY_STOP_REQUESTED_AT_MS to System.currentTimeMillis(),
                            KEY_STOP_SEAT_HEAT to stopSeatHeat,
                            KEY_STOP_SEAT_VENT to stopSeatVent,
                        ),
                    )
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .setConstraints(NET_CONSTRAINTS)
                    .build()
                wm.enqueueUniqueWork(WORK_STOP, ExistingWorkPolicy.REPLACE, req)
            }
        }

        private fun pushClimateHandoffAsync(
            context: Context,
            tempC: Double,
            mode: String,
            validMinutes: Long,
            rapid: Boolean? = null,
        ): kotlinx.coroutines.Job? {
            val appCtx = context.applicationContext
            if (!com.openzeekr.app.carbridge.CarBridgeStore.get(appCtx).current().preserveSmartClimateHandoff) {
                return null
            }
            val ntfy = com.openzeekr.app.sentryntfy.SentryNtfyStore.get(appCtx).current()
            if (!ntfy.isConfigured) return null
            val nowSec = System.currentTimeMillis() / 1000L
            val validUntil = if (validMinutes > 0L) nowSec + validMinutes * 60L else 0L
            val reqId = com.openzeekr.app.sentryntfy.SentryNtfyClient.newRequestId()
            return uiRefreshScope.launch {
                val btReply = com.openzeekr.app.carbridge.CarBtBridgeClient.sendClimateHandoff(
                    context = appCtx,
                    topic = ntfy.topic,
                    tempC = tempC,
                    mode = mode,
                    validUntilSec = validUntil,
                    reqId = reqId,
                    nowSec = nowSec,
                    rapid = rapid,
                )
                if (btReply != null && btReply.ok) {
                    Logx.d("smartclimate", "Climate handoff confirmed locally via BT RFCOMM")
                    return@launch
                }
                com.openzeekr.app.sentryntfy.SentryNtfyClient.publishClimateHandoff(
                    serverUrl = ntfy.serverUrl,
                    topic = ntfy.topic,
                    tempC = tempC,
                    mode = mode,
                    validUntilSec = validUntil,
                    reqId = reqId,
                    nowSec = nowSec,
                    rapid = rapid,
                )
            }
        }

        private fun scheduleNextRenewal(
            context: Context,
            delayMinutes: Long = RENEW_INTERVAL_MINUTES,
            append: Boolean = false,
        ) {
            val req = OneTimeWorkRequestBuilder<SmartClimateWorker>()
                .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
                .setInputData(
                    workDataOf(
                        KEY_ACTION to ACTION_CYCLE,
                        KEY_IS_INITIAL to false,
                        KEY_RETRY_ATTEMPT to 0,
                    ),
                )
                .setConstraints(NET_CONSTRAINTS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_RENEW,
                if (append) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        private fun cancelRenewalWork(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_RENEW)
        }

        internal fun dismissHoldNotification(context: Context) {
            runCatching { NotificationManagerCompat.from(context.applicationContext).cancel(NOTIF_ID_HOLD) }
        }

        /** Refreshes Lock Screen / AOD brief widgets, Quick Settings Tiles, and Glance Home widgets. */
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
