package com.openzeekr.app.btautosentry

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
import com.openzeekr.app.DepsHolder
import com.openzeekr.app.R
import com.openzeekr.app.net.model.VehicleStatusBean
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.remote.RemoteControlRepository
import com.openzeekr.app.remote.SENTRY_REGION_UNAVAILABLE
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.CarNotifier
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.ceil

/**
 * Debounced background worker that verifies vehicle lock state and arms Sentry via cloud after
 * the car's classic Bluetooth disconnects — WITHOUT Digital Key (BLE) and WITHOUT issuing any
 * lock command from the app.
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
        val deviceLabel = inputData.getString(KEY_DEVICE_NAME).orEmpty().trim().ifBlank { mac.ifBlank { "Bluetooth" } }

        val initialCfg = store.current()
        if (!initialCfg.enabled) {
            Logx.d("btsentry", "worker aborted before delay: feature disabled")
            return Result.success()
        }
        if (mac.isNotEmpty() && store.isAclConnected(mac)) {
            Logx.d("btsentry", "worker aborted before delay: $mac already reconnected")
            return Result.success()
        }
        val secrets = deps.config.current()
        if (secrets.vin.isBlank() || !secrets.cloudReady) {
            Logx.w("btsentry", "worker aborted: account/VIN not configured for cloud access")
            return Result.success()
        }

        // 1. Initial debounce window (default 20 s). Cancelled immediately if ACL_CONNECTED fires.
        val delaySec = initialCfg.initialDelaySec.coerceIn(
            BtAutoSentryStore.MIN_INITIAL_DELAY_SEC,
            BtAutoSentryStore.MAX_INITIAL_DELAY_SEC,
        )
        Logx.d("btsentry", "waiting ${delaySec}s initial delay after disconnect from \"$deviceLabel\"")
        delay(delaySec * 1000L)

        // Re-verify gates after the debounce window.
        val cfg = store.current()
        if (!cfg.enabled) {
            Logx.d("btsentry", "worker aborted after delay: feature disabled")
            return Result.success()
        }
        if (mac.isNotEmpty() && store.isAclConnected(mac)) {
            Logx.d("btsentry", "worker aborted after delay: $mac reconnected during debounce")
            return Result.success()
        }
        if (deps.config.current().vin.isBlank()) {
            Logx.w("btsentry", "worker aborted after delay: signed out / blank VIN")
            return Result.success()
        }

        // 2. Poll cloud status every 15 s up to lockWaitTimeoutSec (default 120 s = 8 attempts).
        val timeoutSec = cfg.lockWaitTimeoutSec.coerceIn(
            BtAutoSentryStore.MIN_LOCK_TIMEOUT_SEC,
            BtAutoSentryStore.MAX_LOCK_TIMEOUT_SEC,
        )
        val maxAttempts = ceil(timeoutSec.toDouble() / BtAutoSentryStore.POLL_INTERVAL_SEC)
            .toInt()
            .coerceAtLeast(1)

        var sawCloudStatus = false
        var lastOpenPart: String? = null
        var verifiedOutsideZones = false

        for (attempt in 1..maxAttempts) {
            if (isStopped || !store.current().enabled) {
                Logx.d("btsentry", "poll #$attempt/$maxAttempts stopped")
                return Result.success()
            }
            if (mac.isNotEmpty() && store.isAclConnected(mac)) {
                Logx.d("btsentry", "poll #$attempt/$maxAttempts aborted: $mac reconnected")
                return Result.success()
            }

            // 2a. Check if Sentry is already enabled -> stop silently.
            when (val ctrlState = deps.control.controlState()) {
                is CallResult.Ok -> {
                    if (ctrlState.value["vstdModeState"] == "1") {
                        Logx.d("btsentry", "poll #$attempt/$maxAttempts: Sentry already enabled - stopping silently")
                        return Result.success()
                    }
                }
                is CallResult.Err -> {
                    Logx.d("btsentry", "poll #$attempt/$maxAttempts: controlState check failed (${ctrlState.message})")
                }
            }

            // 2b. Fetch vehicle status (lock, closures, and car cloud GPS).
            when (val st = deps.control.status()) {
                is CallResult.Ok -> {
                    sawCloudStatus = true
                    val bean = st.value

                    // Evaluate Trusted Areas immediately on the first valid status so we never
                    // waste 2 minutes polling (or post a skip notice) when parked unlocked at Home.
                    val zones = deps.config.current().sentryExclusionZones
                    when (val verdict = BtAutoSentryLocation.evaluateZones(applicationContext, bean, zones)) {
                        is BtAutoSentryLocation.ZoneVerdict.InsideZone -> {
                            Logx.d(
                                "btsentry",
                                "poll #$attempt/$maxAttempts: inside trusted area \"${verdict.zoneName}\" (${verdict.source}) - stopping silently",
                            )
                            return Result.success()
                        }
                        is BtAutoSentryLocation.ZoneVerdict.OutsideZones -> {
                            verifiedOutsideZones = true
                            Logx.d("btsentry", "poll #$attempt/$maxAttempts: outside ${zones.size} exclusion zone(s) via ${verdict.source}")
                        }
                        BtAutoSentryLocation.ZoneVerdict.LocationUnavailable -> {
                            verifiedOutsideZones = false
                            Logx.w("btsentry", "poll #$attempt/$maxAttempts: location unavailable (no trusted car GPS or phone fix)")
                        }
                    }

                    when (val readiness = evaluateLockReadiness(bean)) {
                        LockReadiness.ReadyToArm -> {
                            if (!verifiedOutsideZones) {
                                // Fail-safe: location could not be determined -> abort without arming.
                                Logx.w("btsentry", "vehicle is locked, but location cannot be determined - aborting fail-closed without arming")
                                return Result.success()
                            }
                            if (mac.isNotEmpty() && store.isAclConnected(mac)) {
                                Logx.d("btsentry", "aborted right before arming: $mac reconnected")
                                return Result.success()
                            }

                            Logx.d("btsentry", "poll #$attempt/$maxAttempts: vehicle locked & closures shut -> sending SENTINEL_ON")
                            when (val sendRes = deps.control.send(Command.SENTINEL_ON)) {
                                is CallResult.Ok -> {
                                    when (confirmSentryArmed(deps.control)) {
                                        SentryConfirmation.CONFIRMED -> {
                                            Logx.d("btsentry", "Sentry armed & confirmed via vstdModeState=1")
                                            postNotification(
                                                title = applicationContext.getString(R.string.bt_sentry_notif_armed_title),
                                                body = applicationContext.getString(R.string.bt_sentry_notif_armed_body, deviceLabel),
                                                silent = false,
                                            )
                                            return Result.success()
                                        }
                                        SentryConfirmation.READBACK_UNAVAILABLE -> {
                                            Logx.w("btsentry", "SENTINEL_ON accepted, controlState readback unavailable")
                                            postNotification(
                                                title = applicationContext.getString(R.string.bt_sentry_notif_armed_title),
                                                body = applicationContext.getString(R.string.bt_sentry_notif_sent_body, deviceLabel),
                                                silent = false,
                                            )
                                            return Result.success()
                                        }
                                        SentryConfirmation.STILL_OFF -> {
                                            Logx.w("btsentry", "SENTINEL_ON accepted (200) on attempt #$attempt, but vstdModeState stayed 0")
                                            if (attempt == maxAttempts) {
                                                postNotification(
                                                    title = applicationContext.getString(R.string.bt_sentry_notif_failed_title),
                                                    body = applicationContext.getString(R.string.bt_sentry_notif_skipped_unlocked_body, timeoutSec, deviceLabel),
                                                    silent = true,
                                                )
                                                return Result.success()
                                            }
                                        }
                                    }
                                }
                                is CallResult.Err -> {
                                    Logx.w("btsentry", "SENTINEL_ON failed on attempt #$attempt: ${sendRes.message}")
                                    if (sendRes.message == SENTRY_REGION_UNAVAILABLE || attempt == maxAttempts) {
                                        postNotification(
                                            title = applicationContext.getString(R.string.bt_sentry_notif_failed_title),
                                            body = sendRes.message,
                                            silent = true,
                                        )
                                        return Result.success()
                                    }
                                }
                            }
                        }
                        LockReadiness.VehicleActive -> {
                            lastOpenPart = null
                            Logx.d("btsentry", "poll #$attempt/$maxAttempts: vehicle still active/moving - waiting")
                        }
                        is LockReadiness.NotLocked -> {
                            lastOpenPart = readiness.openPart
                            Logx.d(
                                "btsentry",
                                "poll #$attempt/$maxAttempts: vehicle not ready (locked=false or open=${readiness.openPart ?: "none"}) - waiting",
                            )
                        }
                    }
                }
                is CallResult.Err -> {
                    Logx.w("btsentry", "poll #$attempt/$maxAttempts: status fetch failed (${st.message})")
                }
            }

            if (attempt < maxAttempts) {
                delay(BtAutoSentryStore.POLL_INTERVAL_SEC * 1000L)
            }
        }

        // 3. Timeout reached without vehicle locking -> abort and post silent notification.
        if (!sawCloudStatus) {
            Logx.w("btsentry", "Auto-Sentry skipped: vehicle status unreachable across $maxAttempts attempts")
            postNotification(
                title = applicationContext.getString(R.string.bt_sentry_notif_skipped_offline),
                body = applicationContext.getString(R.string.bt_sentry_notif_skipped_offline_body, deviceLabel),
                silent = true,
            )
        } else {
            val openPart = lastOpenPart
            val body = if (openPart != null) {
                applicationContext.getString(R.string.bt_sentry_notif_skipped_open_body, openPart, timeoutSec, deviceLabel)
            } else {
                applicationContext.getString(R.string.bt_sentry_notif_skipped_unlocked_body, timeoutSec, deviceLabel)
            }
            Logx.d("btsentry", "Auto-Sentry skipped after ${timeoutSec}s: vehicle not locked (open=${openPart ?: "none"})")
            postNotification(
                title = applicationContext.getString(R.string.bt_sentry_notif_skipped_unlocked),
                body = body,
                silent = true,
            )
        }
        return Result.success()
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

    private fun postNotification(title: String, body: String, silent: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Logx.d("btsentry", "skipping notification \"$title\": POST_NOTIFICATIONS not granted")
            return
        }
        CarNotifier.ensureChannels(applicationContext)
        val launch = applicationContext.packageManager.getLaunchIntentForPackage(applicationContext.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = launch?.let {
            PendingIntent.getActivity(
                applicationContext,
                NOTIF_ID_RESULT,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val n = NotificationCompat.Builder(applicationContext, CarNotificationCategory.SECURITY.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
            .setSilent(silent)
            .setOnlyAlertOnce(silent)
            .setAutoCancel(true)
            .apply { pi?.let { setContentIntent(it) } }
            .build()
        runCatching { NotificationManagerCompat.from(applicationContext).notify(NOTIF_ID_RESULT, n) }
    }

    companion object {
        private const val KEY_MAC = "bt_mac"
        private const val KEY_DEVICE_NAME = "bt_device_name"
        private const val WORK_PREFIX = "bt_auto_sentry_"
        private const val NOTIF_ID_PROGRESS = 0x5E40
        private const val NOTIF_ID_RESULT = 0x5E41
        private val CONFIRM_DELAYS_MS = longArrayOf(3_000L, 4_000L, 5_000L)

        internal fun workNameFor(mac: String): String =
            WORK_PREFIX + mac.trim().uppercase(Locale.ROOT)

        fun enqueue(context: Context, mac: String, deviceName: String) {
            val req = OneTimeWorkRequestBuilder<BtAutoSentryWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(
                    workDataOf(
                        KEY_MAC to mac.trim(),
                        KEY_DEVICE_NAME to deviceName.trim(),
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
