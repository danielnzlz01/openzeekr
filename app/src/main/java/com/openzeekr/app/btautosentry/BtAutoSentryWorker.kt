package com.openzeekr.app.btautosentry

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
import com.openzeekr.app.R
import com.openzeekr.app.net.model.VehicleStatusBean
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.remote.RemoteControlRepository
import com.openzeekr.app.remote.SENTRY_REGION_UNAVAILABLE
import com.openzeekr.app.resilience.AutomationStatusNotifier
import com.openzeekr.app.resilience.CloudRetryPolicy
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.CarNotifier
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.delay
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Debounced background worker that verifies vehicle lock state and arms Sentry via cloud after
 * the car's classic Bluetooth disconnects — WITHOUT Digital Key (BLE) and WITHOUT issuing any
 * lock command from the app.
 *
 * Uses a hybrid two-phase stepped schedule so lock-wait windows up to 20 minutes require minimal
 * cloud calls and never hit Android WorkManager's 10-minute single-worker execution cap:
 *  - **Fast Phase (0–5 min, in-process expedited worker):** 20 s initial delay, then every 15 s
 *    (0–2 min) and every 30 s (2–5 min).
 *  - **Slow Phase (5–20 min, chained delayed one-shot workers):** schedules single-shot follow-ups
 *    every 60 s (5–10 min) and every 120 s (10–20 min) under the same unique work name, so
 *    `ACTION_ACL_CONNECTED` still cancels the entire chain immediately.
 */
class BtAutoSentryWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    internal sealed interface LockReadiness {
        data object ReadyToArm : LockReadiness
        data object VehicleActive : LockReadiness
        data class NotLocked(val openPart: String? = null) : LockReadiness
    }

    private sealed interface PollOutcome {
        data object TerminalDone : PollOutcome
        data class KeepWaiting(
            val sawCloudStatus: Boolean,
            val lastOpenPart: String?,
            val verifiedOutsideZones: Boolean,
            val hadNetworkError: Boolean,
        ) : PollOutcome
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        CarNotifier.ensureChannels(applicationContext)
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.SECURITY.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(applicationContext.getString(R.string.bt_sentry_notif_checking_title))
            .setContentText(applicationContext.getString(R.string.bt_sentry_notif_checking_body))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setSilent(true)
            .setOngoing(true)
            .build()
        return ForegroundInfo(NOTIF_ID_PROGRESS, notif)
    }

    override suspend fun doWork(): Result {
        val deps = (applicationContext as? DepsHolder)?.deps ?: return Result.failure()
        val store = BtAutoSentryStore.get(applicationContext)
        val mac = inputData.getString(KEY_MAC).orEmpty().trim()
        val deviceLabel = inputData.getString(KEY_DEVICE_NAME).orEmpty().trim()
            .ifBlank { mac.ifBlank { "Bluetooth" } }
        val startIdx = inputData.getInt(KEY_OFFSET_IDX, 0).coerceAtLeast(0)
        val immediate = inputData.getBoolean(KEY_IMMEDIATE, false)

        val initialCfg = store.current()
        if (!initialCfg.enabled) {
            Logx.d("btsentry", "worker aborted: feature disabled")
            return Result.success()
        }
        if (mac.isNotEmpty() && store.isAclConnected(mac)) {
            Logx.d("btsentry", "worker aborted: $mac already reconnected")
            return Result.success()
        }
        val secrets = deps.config.current()
        if (secrets.vin.isBlank() || !secrets.cloudReady) {
            Logx.w("btsentry", "worker aborted: account/VIN not configured for cloud access")
            return Result.success()
        }

        val timeoutSec = inputData.getInt(KEY_TIMEOUT_SEC, initialCfg.lockWaitTimeoutSec).coerceIn(
            BtAutoSentryStore.MIN_LOCK_TIMEOUT_SEC,
            BtAutoSentryStore.MAX_LOCK_TIMEOUT_SEC,
        )
        val offsets = BtAutoSentryStore.buildPollOffsetsSec(timeoutSec)
        if (startIdx >= offsets.size) return Result.success()

        // Follow-up phase (5–20 min): run a single check and chain the next delayed step if still unlocked.
        if (startIdx > 0) {
            val prevSawStatus = inputData.getBoolean(KEY_SAW_STATUS, false)
            val prevOpen = inputData.getString(KEY_LAST_OPEN)?.takeIf { it.isNotBlank() }
            val prevOutside = inputData.getBoolean(KEY_VERIFIED_OUTSIDE, false)
            val prevHadNetErr = inputData.getBoolean(KEY_HAD_NET_ERR, false)
            val isFinal = startIdx == offsets.lastIndex

            return when (
                val out = runSinglePoll(
                    deps = deps,
                    store = store,
                    mac = mac,
                    deviceLabel = deviceLabel,
                    attemptNum = startIdx + 1,
                    totalAttempts = offsets.size,
                    elapsedSec = offsets[startIdx],
                    timeoutSec = timeoutSec,
                    isFinalAttempt = isFinal,
                    prevSawCloudStatus = prevSawStatus,
                    prevOpenPart = prevOpen,
                    prevVerifiedOutside = prevOutside,
                    prevHadNetErr = prevHadNetErr,
                )
            ) {
                PollOutcome.TerminalDone -> Result.success()
                is PollOutcome.KeepWaiting -> {
                    val nextIdx = startIdx + 1
                    if (nextIdx < offsets.size) {
                        val gapSec = (offsets[nextIdx] - offsets[startIdx]).coerceAtLeast(15)
                        enqueueFollowUp(
                            mac = mac,
                            deviceName = deviceLabel,
                            timeoutSec = timeoutSec,
                            nextIdx = nextIdx,
                            delaySec = gapSec,
                            sawCloudStatus = out.sawCloudStatus,
                            lastOpenPart = out.lastOpenPart,
                            verifiedOutsideZones = out.verifiedOutsideZones,
                            hadNetErr = out.hadNetworkError,
                        )
                    } else {
                        postSkipSummary(mac, deviceLabel, timeoutSec, out.sawCloudStatus, out.lastOpenPart)
                    }
                    Result.success()
                }
            }
        }

        // Fast phase (startIdx == 0): initial debounce window (default 20 s), skipped on manual Retry Arm.
        if (!immediate) {
            val delaySec = initialCfg.initialDelaySec.coerceIn(
                BtAutoSentryStore.MIN_INITIAL_DELAY_SEC,
                BtAutoSentryStore.MAX_INITIAL_DELAY_SEC,
            )
            Logx.d(
                "btsentry",
                "waiting ${delaySec}s initial delay after disconnect from \"$deviceLabel\" (window=${timeoutSec / 60}m, maxChecks=${offsets.size})",
            )
            delay(delaySec * 1000L)
        } else {
            AutomationStatusNotifier.dismiss(applicationContext, NOTIF_ID_RESULT)
        }

        if (!store.current().enabled || (mac.isNotEmpty() && store.isAclConnected(mac)) || deps.config.current().vin.isBlank()) {
            Logx.d("btsentry", "worker aborted after initial delay (disabled, reconnected, or signed out)")
            return Result.success()
        }

        var sawCloudStatus = false
        var lastOpenPart: String? = null
        var verifiedOutsideZones = false
        var hadNetworkError = false
        val lastInProcessIdx = offsets.indexOfLast { it <= BtAutoSentryStore.IN_PROCESS_CAP_SEC }.coerceAtLeast(0)

        for (idx in 0..lastInProcessIdx) {
            if (isStopped || !store.current().enabled || (mac.isNotEmpty() && store.isAclConnected(mac))) {
                Logx.d("btsentry", "poll #${idx + 1}/${offsets.size} stopped or reconnected")
                return Result.success()
            }

            val isFinalOverall = idx == offsets.lastIndex
            when (
                val out = runSinglePoll(
                    deps = deps,
                    store = store,
                    mac = mac,
                    deviceLabel = deviceLabel,
                    attemptNum = idx + 1,
                    totalAttempts = offsets.size,
                    elapsedSec = offsets[idx],
                    timeoutSec = timeoutSec,
                    isFinalAttempt = isFinalOverall,
                    prevSawCloudStatus = sawCloudStatus,
                    prevOpenPart = lastOpenPart,
                    prevVerifiedOutside = verifiedOutsideZones,
                    prevHadNetErr = hadNetworkError,
                )
            ) {
                PollOutcome.TerminalDone -> return Result.success()
                is PollOutcome.KeepWaiting -> {
                    sawCloudStatus = out.sawCloudStatus
                    lastOpenPart = out.lastOpenPart
                    verifiedOutsideZones = out.verifiedOutsideZones
                    hadNetworkError = out.hadNetworkError
                }
            }

            if (idx < lastInProcessIdx) {
                val waitSec = (offsets[idx + 1] - offsets[idx]).coerceAtLeast(5)
                delay(waitSec * 1000L)
            }
        }

        // Hand off to chained slow-phase checks if the configured window extends past 5 minutes.
        val nextIdx = lastInProcessIdx + 1
        if (nextIdx < offsets.size) {
            val gapSec = (offsets[nextIdx] - offsets[lastInProcessIdx]).coerceAtLeast(15)
            Logx.d("btsentry", "fast phase complete at ${offsets[lastInProcessIdx]}s -> scheduling check #${nextIdx + 1}/${offsets.size} in ${gapSec}s")
            enqueueFollowUp(
                mac = mac,
                deviceName = deviceLabel,
                timeoutSec = timeoutSec,
                nextIdx = nextIdx,
                delaySec = gapSec,
                sawCloudStatus = sawCloudStatus,
                lastOpenPart = lastOpenPart,
                verifiedOutsideZones = verifiedOutsideZones,
                hadNetErr = hadNetworkError,
            )
        } else {
            postSkipSummary(mac, deviceLabel, timeoutSec, sawCloudStatus, lastOpenPart)
        }
        return Result.success()
    }

    private suspend fun runSinglePoll(
        deps: Deps,
        store: BtAutoSentryStore,
        mac: String,
        deviceLabel: String,
        attemptNum: Int,
        totalAttempts: Int,
        elapsedSec: Int,
        timeoutSec: Int,
        isFinalAttempt: Boolean,
        prevSawCloudStatus: Boolean,
        prevOpenPart: String?,
        prevVerifiedOutside: Boolean,
        prevHadNetErr: Boolean,
    ): PollOutcome {
        var sawCloudStatus = prevSawCloudStatus
        var lastOpenPart = prevOpenPart
        var verifiedOutsideZones = prevVerifiedOutside
        var hadNetErr = prevHadNetErr

        // 1. Check if Sentry is already enabled -> stop silently.
        when (val ctrlState = deps.control.controlState()) {
            is CallResult.Ok -> {
                if (ctrlState.value["vstdModeState"] == "1") {
                    Logx.d("btsentry", "poll #$attemptNum/$totalAttempts (+${elapsedSec}s): Sentry already enabled - stopping silently")
                    SentryLockWidget.updateState(applicationContext, armed = true)
                    if (hadNetErr) AutomationStatusNotifier.dismiss(applicationContext, NOTIF_ID_RESULT)
                    return PollOutcome.TerminalDone
                }
            }
            is CallResult.Err -> {
                Logx.d("btsentry", "poll #$attemptNum/$totalAttempts (+${elapsedSec}s): controlState failed (${ctrlState.message})")
            }
        }

        // 2. Fetch vehicle status (lock, closures, and car cloud GPS).
        when (val st = deps.control.status()) {
            is CallResult.Ok -> {
                sawCloudStatus = true
                val bean = st.value

                val zones = deps.config.current().sentryExclusionZones
                when (val verdict = BtAutoSentryLocation.evaluateZones(applicationContext, bean, zones)) {
                    is BtAutoSentryLocation.ZoneVerdict.InsideZone -> {
                        Logx.d(
                            "btsentry",
                            "poll #$attemptNum/$totalAttempts (+${elapsedSec}s): " +
                                "inside trusted area \"${verdict.zoneName}\" (${verdict.source}) - stopping",
                        )
                        if (hadNetErr) AutomationStatusNotifier.dismiss(applicationContext, NOTIF_ID_RESULT)
                        return PollOutcome.TerminalDone
                    }
                    is BtAutoSentryLocation.ZoneVerdict.OutsideZones -> {
                        verifiedOutsideZones = true
                        Logx.d("btsentry", "poll #$attemptNum/$totalAttempts (+${elapsedSec}s): outside ${zones.size} zone(s) via ${verdict.source}")
                    }
                    BtAutoSentryLocation.ZoneVerdict.LocationUnavailable -> {
                        verifiedOutsideZones = false
                        Logx.w("btsentry", "poll #$attemptNum/$totalAttempts (+${elapsedSec}s): location unavailable")
                    }
                }

                when (val readiness = evaluateLockReadiness(bean)) {
                    LockReadiness.ReadyToArm -> {
                        if (!verifiedOutsideZones) {
                            Logx.w("btsentry", "vehicle is locked, but location cannot be determined - aborting fail-closed without arming")
                            if (hadNetErr) AutomationStatusNotifier.dismiss(applicationContext, NOTIF_ID_RESULT)
                            return PollOutcome.TerminalDone
                        }
                        if (mac.isNotEmpty() && store.isAclConnected(mac)) {
                            Logx.d("btsentry", "aborted right before arming: $mac reconnected")
                            if (hadNetErr) AutomationStatusNotifier.dismiss(applicationContext, NOTIF_ID_RESULT)
                            return PollOutcome.TerminalDone
                        }

                        Logx.d("btsentry", "poll #$attemptNum/$totalAttempts (+${elapsedSec}s): vehicle locked & closures shut -> sending SENTINEL_ON")
                        val recoveryAttempt = if (hadNetErr) (attemptNum - 1).coerceAtLeast(1) else 0
                        when (val sendRes = deps.control.send(Command.SENTINEL_ON)) {
                            is CallResult.Ok -> {
                                when (confirmSentryArmed(deps.control)) {
                                    SentryConfirmation.CONFIRMED -> {
                                        Logx.d("btsentry", "Sentry armed & confirmed via vstdModeState=1")
                                        SentryLockWidget.updateState(applicationContext, armed = true)
                                        AutomationStatusNotifier.postCompleted(
                                            context = applicationContext,
                                            notificationId = NOTIF_ID_RESULT,
                                            category = CarNotificationCategory.SECURITY,
                                            title = applicationContext.getString(R.string.bt_sentry_notif_armed_title),
                                            body = applicationContext.getString(R.string.bt_sentry_notif_armed_body, deviceLabel),
                                            recoveredAfterAttempt = recoveryAttempt,
                                            silent = false,
                                        )
                                        return PollOutcome.TerminalDone
                                    }
                                    SentryConfirmation.READBACK_UNAVAILABLE -> {
                                        Logx.w("btsentry", "SENTINEL_ON accepted, controlState readback unavailable")
                                        SentryLockWidget.updateState(applicationContext, armed = true)
                                        AutomationStatusNotifier.postCompleted(
                                            context = applicationContext,
                                            notificationId = NOTIF_ID_RESULT,
                                            category = CarNotificationCategory.SECURITY,
                                            title = applicationContext.getString(R.string.bt_sentry_notif_armed_title),
                                            body = applicationContext.getString(R.string.bt_sentry_notif_sent_body, deviceLabel),
                                            recoveredAfterAttempt = recoveryAttempt,
                                            silent = false,
                                        )
                                        return PollOutcome.TerminalDone
                                    }
                                    SentryConfirmation.STILL_OFF -> {
                                        Logx.w("btsentry", "SENTINEL_ON accepted (200) on attempt #$attemptNum, but vstdModeState stayed 0")
                                        if (isFinalAttempt) {
                                            postRetryableFailure(
                                                mac = mac,
                                                deviceLabel = deviceLabel,
                                                title = applicationContext.getString(R.string.bt_sentry_notif_failed_title),
                                                body = applicationContext.getString(
                                                    R.string.bt_sentry_notif_skipped_unlocked_body,
                                                    (timeoutSec / 60).coerceAtLeast(1),
                                                    deviceLabel,
                                                ),
                                            )
                                            return PollOutcome.TerminalDone
                                        }
                                    }
                                }
                            }
                            is CallResult.Err -> {
                                Logx.w("btsentry", "SENTINEL_ON failed on attempt #$attemptNum: ${sendRes.message}")
                                val isPerm = sendRes.message == SENTRY_REGION_UNAVAILABLE ||
                                    !CloudRetryPolicy.isTransient(sendRes.message)
                                if (isPerm) {
                                    AutomationStatusNotifier.postFailure(
                                        context = applicationContext,
                                        notificationId = NOTIF_ID_RESULT,
                                        category = CarNotificationCategory.SECURITY,
                                        title = applicationContext.getString(R.string.bt_sentry_notif_failed_title),
                                        body = sendRes.message,
                                        alertUser = false,
                                    )
                                    return PollOutcome.TerminalDone
                                }
                                if (isFinalAttempt) {
                                    postRetryableFailure(
                                        mac = mac,
                                        deviceLabel = deviceLabel,
                                        title = applicationContext.getString(R.string.bt_sentry_notif_failed_title),
                                        body = CloudRetryPolicy.friendlyReason(applicationContext, sendRes.message),
                                    )
                                    return PollOutcome.TerminalDone
                                }
                                hadNetErr = true
                                postWaitingForSignal(mac, deviceLabel, attemptNum, totalAttempts, sendRes.message)
                            }
                        }
                    }
                    LockReadiness.VehicleActive -> {
                        lastOpenPart = null
                        if (hadNetErr) AutomationStatusNotifier.dismiss(applicationContext, NOTIF_ID_RESULT)
                        Logx.d("btsentry", "poll #$attemptNum/$totalAttempts (+${elapsedSec}s): vehicle still active/moving - waiting")
                    }
                    is LockReadiness.NotLocked -> {
                        lastOpenPart = readiness.openPart
                        if (hadNetErr) AutomationStatusNotifier.dismiss(applicationContext, NOTIF_ID_RESULT)
                        Logx.d(
                            "btsentry",
                            "poll #$attemptNum/$totalAttempts (+${elapsedSec}s): vehicle not ready (open=${readiness.openPart ?: "none"}) - waiting",
                        )
                    }
                }
            }
            is CallResult.Err -> {
                Logx.w("btsentry", "poll #$attemptNum/$totalAttempts (+${elapsedSec}s): status fetch failed (${st.message})")
                if (CloudRetryPolicy.isTransient(st.message)) {
                    hadNetErr = true
                    if (!sawCloudStatus && !isFinalAttempt && attemptNum >= 2) {
                        postWaitingForSignal(mac, deviceLabel, attemptNum, totalAttempts, st.message)
                    }
                }
            }
        }

        return PollOutcome.KeepWaiting(
            sawCloudStatus = sawCloudStatus,
            lastOpenPart = lastOpenPart,
            verifiedOutsideZones = verifiedOutsideZones,
            hadNetworkError = hadNetErr,
        )
    }

    private fun postWaitingForSignal(
        mac: String,
        deviceLabel: String,
        attemptNum: Int,
        totalAttempts: Int,
        rawErr: String?,
    ) {
        val reason = CloudRetryPolicy.friendlyReason(applicationContext, rawErr)
        AutomationStatusNotifier.postRetrying(
            context = applicationContext,
            notificationId = NOTIF_ID_RESULT,
            category = CarNotificationCategory.SECURITY,
            title = applicationContext.getString(R.string.bt_sentry_waiting_signal_title),
            body = applicationContext.getString(
                R.string.bt_sentry_waiting_signal_body,
                attemptNum,
                totalAttempts,
                deviceLabel,
                reason,
            ),
            attemptNumber = attemptNum,
            maxRetries = totalAttempts,
            cancelActionLabel = applicationContext.getString(R.string.resilience_action_cancel),
            cancelPendingIntent = buildCancelPendingIntent(mac),
        )
    }

    private fun postRetryableFailure(
        mac: String,
        deviceLabel: String,
        title: String,
        body: String,
    ) {
        AutomationStatusNotifier.postFailure(
            context = applicationContext,
            notificationId = NOTIF_ID_RESULT,
            category = CarNotificationCategory.SECURITY,
            title = title,
            body = body,
            alertUser = false,
            retryActionLabel = applicationContext.getString(R.string.bt_sentry_action_retry_arm),
            retryPendingIntent = buildRetryArmPendingIntent(mac, deviceLabel),
        )
    }

    private fun buildRetryArmPendingIntent(mac: String, deviceLabel: String): PendingIntent {
        val intent = Intent(applicationContext, BtAutoSentryReceiver::class.java).apply {
            action = BtAutoSentryReceiver.ACTION_RETRY_ARM
            putExtra(BtAutoSentryReceiver.EXTRA_MAC, mac)
            putExtra(BtAutoSentryReceiver.EXTRA_DEVICE_NAME, deviceLabel)
        }
        return PendingIntent.getBroadcast(
            applicationContext,
            REQ_RETRY_ARM,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildCancelPendingIntent(mac: String): PendingIntent {
        val intent = Intent(applicationContext, BtAutoSentryReceiver::class.java).apply {
            action = BtAutoSentryReceiver.ACTION_CANCEL_WAIT
            putExtra(BtAutoSentryReceiver.EXTRA_MAC, mac)
        }
        return PendingIntent.getBroadcast(
            applicationContext,
            REQ_CANCEL_WAIT,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun enqueueFollowUp(
        mac: String,
        deviceName: String,
        timeoutSec: Int,
        nextIdx: Int,
        delaySec: Int,
        sawCloudStatus: Boolean,
        lastOpenPart: String?,
        verifiedOutsideZones: Boolean,
        hadNetErr: Boolean,
    ) {
        val req = OneTimeWorkRequestBuilder<BtAutoSentryWorker>()
            .setInitialDelay(delaySec.toLong(), TimeUnit.SECONDS)
            .setConstraints(NET_CONSTRAINTS)
            .setInputData(
                workDataOf(
                    KEY_MAC to mac,
                    KEY_DEVICE_NAME to deviceName,
                    KEY_TIMEOUT_SEC to timeoutSec,
                    KEY_OFFSET_IDX to nextIdx,
                    KEY_SAW_STATUS to sawCloudStatus,
                    KEY_LAST_OPEN to (lastOpenPart ?: ""),
                    KEY_VERIFIED_OUTSIDE to verifiedOutsideZones,
                    KEY_HAD_NET_ERR to hadNetErr,
                ),
            )
            .build()
        WorkManager.getInstance(applicationContext).enqueueUniqueWork(
            workNameFor(mac),
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            req,
        )
    }

    private fun postSkipSummary(
        mac: String,
        deviceLabel: String,
        timeoutSec: Int,
        sawCloudStatus: Boolean,
        lastOpenPart: String?,
    ) {
        val mins = (timeoutSec / 60).coerceAtLeast(1)
        if (!sawCloudStatus) {
            Logx.w("btsentry", "Auto-Sentry skipped: vehicle status unreachable across ${mins}m window")
            postRetryableFailure(
                mac = mac,
                deviceLabel = deviceLabel,
                title = applicationContext.getString(R.string.bt_sentry_notif_skipped_offline),
                body = applicationContext.getString(R.string.bt_sentry_notif_skipped_offline_body, deviceLabel),
            )
        } else {
            val body = if (lastOpenPart != null) {
                applicationContext.getString(R.string.bt_sentry_notif_skipped_open_body, lastOpenPart, mins, deviceLabel)
            } else {
                applicationContext.getString(R.string.bt_sentry_notif_skipped_unlocked_body, mins, deviceLabel)
            }
            Logx.d("btsentry", "Auto-Sentry skipped after ${mins}m: vehicle not locked (open=${lastOpenPart ?: "none"})")
            postRetryableFailure(
                mac = mac,
                deviceLabel = deviceLabel,
                title = applicationContext.getString(R.string.bt_sentry_notif_skipped_unlocked),
                body = body,
            )
        }
    }

    private enum class SentryConfirmation { CONFIRMED, STILL_OFF, READBACK_UNAVAILABLE }

    /** Poll `getVehicleState` briefly after `SENTINEL_ON` to confirm `vstdModeState == "1"`. */
    private suspend fun confirmSentryArmed(control: RemoteControlRepository): SentryConfirmation {
        var anyReadOk = false
        for (waitMs in CONFIRM_DELAYS_MS) {
            delay(waitMs)
            when (val r = control.controlState()) {
                is CallResult.Ok -> {
                    anyReadOk = true
                    if (r.value["vstdModeState"] == "1") return SentryConfirmation.CONFIRMED
                }
                is CallResult.Err -> {}
            }
        }
        return if (anyReadOk) SentryConfirmation.STILL_OFF else SentryConfirmation.READBACK_UNAVAILABLE
    }

    companion object {
        private const val KEY_MAC = "bt_mac"
        private const val KEY_DEVICE_NAME = "bt_device_name"
        private const val KEY_TIMEOUT_SEC = "timeout_sec"
        private const val KEY_OFFSET_IDX = "offset_idx"
        private const val KEY_SAW_STATUS = "saw_status"
        private const val KEY_LAST_OPEN = "last_open"
        private const val KEY_VERIFIED_OUTSIDE = "verified_outside"
        private const val KEY_HAD_NET_ERR = "had_net_err"
        private const val KEY_IMMEDIATE = "immediate"

        private const val WORK_PREFIX = "bt_auto_sentry_"
        private const val NOTIF_ID_PROGRESS = 0x5E40
        internal const val NOTIF_ID_RESULT = 0x5E41
        private const val REQ_RETRY_ARM = 0x5E42
        private const val REQ_CANCEL_WAIT = 0x5E43
        private val CONFIRM_DELAYS_MS = longArrayOf(3_000L, 4_000L, 5_000L)

        private val NET_CONSTRAINTS = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        internal fun workNameFor(mac: String): String =
            WORK_PREFIX + mac.trim().uppercase(Locale.ROOT)

        fun enqueue(
            context: Context,
            mac: String,
            deviceName: String,
            immediate: Boolean = false,
        ) {
            val timeoutSec = BtAutoSentryStore.get(context).current().lockWaitTimeoutSec
            val req = OneTimeWorkRequestBuilder<BtAutoSentryWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(
                    workDataOf(
                        KEY_MAC to mac.trim(),
                        KEY_DEVICE_NAME to deviceName.trim(),
                        KEY_TIMEOUT_SEC to timeoutSec,
                        KEY_OFFSET_IDX to 0,
                        KEY_IMMEDIATE to immediate,
                    ),
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                workNameFor(mac),
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        fun cancelForMac(context: Context, mac: String) {
            runCatching {
                WorkManager.getInstance(context).cancelUniqueWork(workNameFor(mac))
            }
        }

        private fun isPartOpen(value: String?): Boolean =
            value == "1" || value.equals("open", ignoreCase = true) || value.equals("true", ignoreCase = true)

        /**
         * Pure evaluation of whether [bean] shows the car parked, locked, and with all doors,
         * trunk, and hood closed.
         */
        internal fun evaluateLockReadiness(bean: VehicleStatusBean): LockReadiness {
            val basic = bean.basicVehicleStatus
            val moving = (basic?.speed ?: 0) > 0
            val engineOn = basic?.engineStatus?.let {
                it.isNotBlank() && !it.equals("engine-off", ignoreCase = true) && it != "0"
            } ?: false
            if (moving || engineOn) return LockReadiness.VehicleActive

            val safety = bean.additionalVehicleStatus?.drivingSafetyStatus
                ?: return LockReadiness.NotLocked()

            val openPart = when {
                isPartOpen(safety.doorOpenStatusDriver) -> "driver door"
                isPartOpen(safety.doorOpenStatusPassenger) -> "passenger door"
                isPartOpen(safety.doorOpenStatusDriverRear) -> "rear driver door"
                isPartOpen(safety.doorOpenStatusPassengerRear) -> "rear passenger door"
                isPartOpen(safety.trunkOpenStatus) -> "trunk"
                isPartOpen(safety.engineHoodOpenStatus) -> "hood"
                else -> null
            }
            if (openPart != null) return LockReadiness.NotLocked(openPart = openPart)
            if (safety.centralLockingStatus != "1") return LockReadiness.NotLocked()
            return LockReadiness.ReadyToArm
        }
    }
}
