package com.openzeekr.app.sentryntfy

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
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
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.resilience.AutomationStatusNotifier
import com.openzeekr.app.resilience.CloudRetryPolicy
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.CarNotifier
import com.openzeekr.app.util.Logx
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Background worker for the `ntfy` Sentry photo bridge:
 *  - `MODE_POLL`: pulls new messages since the last cursor, applies the burst-cooldown +
 *    `PhotoDownloadMode` data budget, downloads at most the first snapshot in a burst when allowed,
 *    and posts a rich notification (with on-demand **Load snapshot** + **Flash + Horn** actions).
 *  - `MODE_DOWNLOAD_ONE`: downloads one specific event's JPEG on-demand with bounded retry and
 *    upgrades its alert banner in-place to `BigPictureStyle`.
 *  - `MODE_FLASH_HORN`: sends `Command.FLASH_HORN` with bounded offline retry and a single
 *    self-updating status banner.
 */
class SentryNtfyWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        CarNotifier.ensureChannels(applicationContext)
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.SECURITY.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(applicationContext.getString(R.string.sentry_ntfy_notif_syncing))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .build()
        return ForegroundInfo(NOTIF_ID_SYNC, notif)
    }

    override suspend fun doWork(): Result {
        val retryAttempt = inputData.getInt(KEY_RETRY_ATTEMPT, 0).coerceAtLeast(0)
        return when (inputData.getString(KEY_MODE) ?: MODE_POLL) {
            MODE_DOWNLOAD_ONE -> runDownloadOne(inputData.getString(KEY_EVENT_ID).orEmpty(), retryAttempt)
            MODE_FLASH_HORN -> runFlashHorn(retryAttempt)
            else -> runPoll(notifyNew = inputData.getBoolean(KEY_NOTIFY, true))
        }
    }

    private fun runPoll(notifyNew: Boolean): Result {
        val store = SentryNtfyStore.get(applicationContext)
        val cfg = store.current()
        if (!cfg.enabled || !cfg.isConfigured) return Result.success()

        val since = cfg.lastCursorId.ifBlank { "12h" }
        val res = SentryNtfyClient.pollMessages(cfg.serverUrl, cfg.topic, since)
        val messages = res.getOrElse { e ->
            val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            Logx.w("sentryntfy", "poll failed: ${e.message}")
            val reason = CloudRetryPolicy.friendlyReason(applicationContext, e.message)
            store.update {
                it.copy(lastSyncSummary = applicationContext.getString(R.string.sentry_ntfy_sync_err, timeStr, reason))
            }
            return Result.success()
        }

        val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        val existingIds = cfg.events.map { it.id }.toHashSet()
        val fresh = messages.filter { it.id !in existingIds }
        if (fresh.isEmpty()) {
            store.update {
                it.copy(lastSyncSummary = applicationContext.getString(R.string.sentry_ntfy_sync_none, timeStr))
            }
            return Result.success()
        }

        val wifiUnmetered = SentryNtfyStore.isUnmeteredWifi(applicationContext)
        var runningAutoPhotoSec = cfg.lastAutoPhotoAtSec
        val newEvents = ArrayList<SentryNtfyEvent>(fresh.size)
        var latestLeadEvent: SentryNtfyEvent? = null
        var failedAutoDownloadId: String? = null
        var burstSuppressedCount = 0

        for (raw in fresh) {
            val hasAtt = !raw.attachmentUrl.isNullOrBlank()
            val insideBurst = hasAtt && SentryNtfyStore.isInsideBurstWindow(
                eventTimeSec = raw.timeSec,
                lastAutoPhotoAtSec = runningAutoPhotoSec,
                burstCooldownMin = cfg.burstCooldownMin,
            )
            val autoDownload = SentryNtfyStore.shouldAutoDownloadPhoto(
                mode = cfg.photoMode,
                hasAttachment = hasAtt,
                eventTimeSec = raw.timeSec,
                lastAutoPhotoAtSec = runningAutoPhotoSec,
                burstCooldownMin = cfg.burstCooldownMin,
                isUnmeteredWifi = wifiUnmetered,
            )

            var savedFileName: String? = null
            if (autoDownload && raw.attachmentUrl != null) {
                val fileName = "sentry_${raw.id}.jpg"
                val dl = SentryNtfyClient.downloadSnapshot(raw.attachmentUrl, store.photoFile(fileName))
                if (dl.isSuccess) {
                    savedFileName = fileName
                    runningAutoPhotoSec = maxOf(runningAutoPhotoSec, raw.timeSec)
                } else {
                    failedAutoDownloadId = raw.id
                    Logx.w("sentryntfy", "auto snapshot download failed for id=${raw.id}: ${dl.exceptionOrNull()?.message}")
                }
            } else if (insideBurst) {
                burstSuppressedCount++
            }

            val ev = SentryNtfyEvent(
                id = raw.id,
                timeSec = raw.timeSec,
                title = raw.title,
                message = raw.message,
                attachmentUrl = raw.attachmentUrl,
                attachmentBytes = raw.attachmentBytes,
                localFileName = savedFileName,
                suppressedInBurst = insideBurst,
            )
            newEvents += ev
            if (savedFileName != null || latestLeadEvent == null) {
                latestLeadEvent = ev
            }
        }

        val lastId = messages.lastOrNull()?.id ?: cfg.lastCursorId
        store.update { cur ->
            cur.copy(
                lastCursorId = lastId,
                lastAutoPhotoAtSec = runningAutoPhotoSec,
                events = (newEvents + cur.events),
                lastSyncSummary = applicationContext.getString(R.string.sentry_ntfy_sync_new, newEvents.size, timeStr),
            )
        }

        if (notifyNew && latestLeadEvent != null) {
            postEventNotification(store, latestLeadEvent, burstSuppressedCount)
            if (failedAutoDownloadId != null && failedAutoDownloadId == latestLeadEvent.id) {
                enqueueDownloadOne(applicationContext, failedAutoDownloadId, retryAttempt = 0, delaySec = 15)
            }
        }
        return Result.success()
    }

    private fun runDownloadOne(eventId: String, retryAttempt: Int): Result {
        if (eventId.isBlank()) return Result.success()
        val store = SentryNtfyStore.get(applicationContext)
        val ev = store.current().events.firstOrNull { it.id == eventId } ?: return Result.success()
        val url = ev.attachmentUrl ?: return Result.success()
        val fileName = "sentry_${ev.id}.jpg"
        val res = SentryNtfyClient.downloadSnapshot(url, store.photoFile(fileName))
        res.onSuccess { bytes ->
            Logx.d("sentryntfy", "downloaded snapshot on-demand for id=${ev.id} (${bytes / 1024} KB, attempt=$retryAttempt)")
            val updated = store.markPhotoDownloaded(ev.id, fileName)
            if (updated != null) {
                postEventNotification(store, updated, suppressedFollowUps = 0, silent = true)
            }
        }.onFailure { e ->
            Logx.w("sentryntfy", "on-demand snapshot failed for id=${ev.id} (attempt=$retryAttempt): ${e.message}")
            val schedule = CloudRetryPolicy.NTFY_SNAPSHOT_BACKOFF_SEC
            val nextDelaySec = CloudRetryPolicy.nextDelaySeconds(retryAttempt, schedule)
            if (nextDelaySec != null) {
                val attemptNum = retryAttempt + 1
                val note = applicationContext.getString(
                    R.string.sentry_ntfy_loading_photo,
                    attemptNum,
                    schedule.size,
                )
                postEventNotification(
                    store = store,
                    event = ev,
                    suppressedFollowUps = 0,
                    silent = true,
                    statusNote = note,
                    showLoadingProgress = true,
                )
                enqueueDownloadOne(
                    context = applicationContext,
                    eventId = eventId,
                    retryAttempt = attemptNum,
                    delaySec = nextDelaySec,
                )
            } else {
                val reason = CloudRetryPolicy.friendlyReason(applicationContext, e.message)
                val failNote = applicationContext.getString(R.string.sentry_ntfy_load_failed_note, reason)
                postEventNotification(
                    store = store,
                    event = ev,
                    suppressedFollowUps = 0,
                    silent = true,
                    statusNote = failNote,
                    showLoadingProgress = false,
                )
            }
        }
        return Result.success()
    }

    private suspend fun runFlashHorn(retryAttempt: Int): Result {
        val deps = (applicationContext as? DepsHolder)?.deps ?: return Result.failure()
        when (val res = deps.control.send(Command.FLASH_HORN)) {
            is CallResult.Ok -> {
                Logx.d("sentryntfy", "FLASH_HORN sent OK (retryAttempt=$retryAttempt)")
                AutomationStatusNotifier.postCompleted(
                    context = applicationContext,
                    notificationId = NOTIF_ID_ACTION,
                    category = CarNotificationCategory.SECURITY,
                    title = applicationContext.getString(R.string.sentry_ntfy_flash_ok_title),
                    body = applicationContext.getString(R.string.sentry_ntfy_flash_ok_body),
                    recoveredAfterAttempt = retryAttempt,
                    silent = true,
                )
            }
            is CallResult.Err -> {
                Logx.w("sentryntfy", "FLASH_HORN failed (retryAttempt=$retryAttempt): ${res.message}")
                val reason = CloudRetryPolicy.friendlyReason(applicationContext, res.message)
                val schedule = CloudRetryPolicy.FLASH_HORN_BACKOFF_SEC
                val nextDelaySec = if (CloudRetryPolicy.isTransient(res.message)) {
                    CloudRetryPolicy.nextDelaySeconds(retryAttempt, schedule)
                } else {
                    null
                }
                if (nextDelaySec != null) {
                    val attemptNum = retryAttempt + 1
                    AutomationStatusNotifier.postRetrying(
                        context = applicationContext,
                        notificationId = NOTIF_ID_ACTION,
                        category = CarNotificationCategory.SECURITY,
                        title = applicationContext.getString(
                            R.string.sentry_ntfy_flash_retry_title,
                            attemptNum,
                            schedule.size,
                        ),
                        body = applicationContext.getString(
                            R.string.sentry_ntfy_flash_retry_body,
                            reason,
                            nextDelaySec,
                        ),
                        attemptNumber = attemptNum,
                        maxRetries = schedule.size,
                        cancelActionLabel = applicationContext.getString(R.string.resilience_action_cancel),
                        cancelPendingIntent = buildCancelFlashRetryIntent(),
                    )
                    enqueueFlashHorn(
                        context = applicationContext,
                        retryAttempt = attemptNum,
                        delaySec = nextDelaySec,
                    )
                } else {
                    AutomationStatusNotifier.postFailure(
                        context = applicationContext,
                        notificationId = NOTIF_ID_ACTION,
                        category = CarNotificationCategory.SECURITY,
                        title = applicationContext.getString(R.string.sentry_ntfy_flash_fail_title),
                        body = applicationContext.getString(R.string.sentry_ntfy_flash_fail_body, reason),
                        alertUser = true,
                        retryActionLabel = applicationContext.getString(R.string.resilience_action_retry),
                        retryPendingIntent = buildFlashHornPendingIntent(),
                    )
                }
            }
        }
        return Result.success()
    }

    private fun buildFlashHornPendingIntent(): PendingIntent =
        PendingIntent.getBroadcast(
            applicationContext,
            REQ_FLASH_HORN,
            Intent(applicationContext, SentryNtfyReceiver::class.java).apply {
                action = SentryNtfyReceiver.ACTION_FLASH_HORN
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun buildCancelFlashRetryIntent(): PendingIntent =
        PendingIntent.getBroadcast(
            applicationContext,
            REQ_CANCEL_FLASH_HORN,
            Intent(applicationContext, SentryNtfyReceiver::class.java).apply {
                action = SentryNtfyReceiver.ACTION_CANCEL_FLASH_RETRY
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun postEventNotification(
        store: SentryNtfyStore,
        event: SentryNtfyEvent,
        suppressedFollowUps: Int,
        silent: Boolean = false,
        statusNote: String? = null,
        showLoadingProgress: Boolean = false,
    ) {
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
                    NOTIF_ID_ALERT,
                    it.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }

        val bodyText = buildString {
            append(event.message.ifBlank { applicationContext.getString(R.string.sentry_ntfy_default_msg) })
            if (suppressedFollowUps > 0) {
                append(" · ")
                append(applicationContext.getString(R.string.sentry_ntfy_burst_note, suppressedFollowUps))
            }
            if (!statusNote.isNullOrBlank()) {
                append("\n")
                append(statusNote)
            }
        }

        val bitmap = event.localFileName
            ?.let { store.photoFile(it) }
            ?.takeIf { it.exists() }
            ?.let { f -> runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull() }

        val flashPi = buildFlashHornPendingIntent()

        val builder = NotificationCompat.Builder(applicationContext, CarNotificationCategory.SECURITY.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(event.title)
            .setContentText(bodyText)
            .setAutoCancel(!showLoadingProgress)
            .setOngoing(showLoadingProgress)
            .setSilent(silent)
            .setOnlyAlertOnce(silent)
            .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
            .setProgress(if (showLoadingProgress) 1 else 0, 0, showLoadingProgress)
            .addAction(0, applicationContext.getString(R.string.sentry_ntfy_action_flash_horn), flashPi)

        if (launchPi != null) builder.setContentIntent(launchPi)

        if (bitmap != null) {
            builder.setLargeIcon(bitmap)
            builder.setStyle(
                NotificationCompat.BigPictureStyle()
                    .bigPicture(bitmap)
                    .bigLargeIcon(null as android.graphics.Bitmap?)
                    .setSummaryText(bodyText),
            )
        } else {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            if (event.hasRemotePhoto && !showLoadingProgress) {
                val kb = ((event.attachmentBytes ?: 95_000L) + 1023L) / 1024L
                val loadPi = PendingIntent.getBroadcast(
                    applicationContext,
                    event.id.hashCode(),
                    Intent(applicationContext, SentryNtfyReceiver::class.java).apply {
                        action = SentryNtfyReceiver.ACTION_LOAD_SNAPSHOT
                        putExtra(SentryNtfyReceiver.EXTRA_EVENT_ID, event.id)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                builder.addAction(
                    0,
                    applicationContext.getString(R.string.sentry_ntfy_action_load_photo, kb),
                    loadPi,
                )
            }
        }

        runCatching { NotificationManagerCompat.from(applicationContext).notify(NOTIF_ID_ALERT, builder.build()) }
    }

    companion object {
        private const val KEY_MODE = "mode"
        private const val KEY_EVENT_ID = "event_id"
        private const val KEY_NOTIFY = "notify"
        private const val KEY_RETRY_ATTEMPT = "retry_attempt"

        private const val MODE_POLL = "poll"
        private const val MODE_DOWNLOAD_ONE = "download_one"
        private const val MODE_FLASH_HORN = "flash_horn"

        private const val WORK_POLL_ONCE = "sentry_ntfy_poll_once"
        private const val WORK_FCM_FOLLOWUP = "sentry_ntfy_fcm_followup"
        private const val WORK_PARKED_WATCH = "sentry_ntfy_parked_watch"
        private const val WORK_DL_PREFIX = "sentry_ntfy_dl_"
        private const val WORK_FLASH = "sentry_ntfy_flash_horn"

        private const val NOTIF_ID_SYNC = 42_710
        private const val NOTIF_ID_ALERT = 42_711
        private const val REQ_FLASH_HORN = 42_712
        internal const val NOTIF_ID_ACTION = 42_713
        private const val REQ_CANCEL_FLASH_HORN = 42_714

        private val NET_CONSTRAINTS = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        /** Immediate sync (e.g. "Check now" button in Security tab). */
        fun enqueueManualPoll(context: Context) {
            val req = OneTimeWorkRequestBuilder<SentryNtfyWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(workDataOf(KEY_MODE to MODE_POLL, KEY_NOTIFY to true))
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_POLL_ONCE,
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        /**
         * Two-shot FCM wakeup: checks at `+4 s` for fast uploads AND schedules a `+60 s` follow-up
         * so slow head-unit LTE uploads in underground garages are never missed.
         */
        fun enqueueFcmWakeup(context: Context) {
            val store = SentryNtfyStore.get(context)
            val cfg = store.current()
            if (!cfg.enabled || !cfg.isConfigured) return
            val wm = WorkManager.getInstance(context.applicationContext)

            val fastReq = OneTimeWorkRequestBuilder<SentryNtfyWorker>()
                .setInitialDelay(4, TimeUnit.SECONDS)
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(workDataOf(KEY_MODE to MODE_POLL, KEY_NOTIFY to true))
                .build()
            wm.enqueueUniqueWork(WORK_POLL_ONCE, ExistingWorkPolicy.REPLACE, fastReq)

            val followUpReq = OneTimeWorkRequestBuilder<SentryNtfyWorker>()
                .setInitialDelay(60, TimeUnit.SECONDS)
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(workDataOf(KEY_MODE to MODE_POLL, KEY_NOTIFY to true))
                .build()
            wm.enqueueUniqueWork(WORK_FCM_FOLLOWUP, ExistingWorkPolicy.REPLACE, followUpReq)
        }

        fun enqueueDownloadOne(
            context: Context,
            eventId: String,
            retryAttempt: Int = 0,
            delaySec: Int = 0,
        ) {
            val builder = OneTimeWorkRequestBuilder<SentryNtfyWorker>()
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(
                    workDataOf(
                        KEY_MODE to MODE_DOWNLOAD_ONE,
                        KEY_EVENT_ID to eventId,
                        KEY_RETRY_ATTEMPT to retryAttempt,
                    ),
                )
            if (delaySec > 0) {
                builder.setInitialDelay(delaySec.toLong(), TimeUnit.SECONDS)
            } else {
                builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_DL_PREFIX + eventId,
                ExistingWorkPolicy.REPLACE,
                builder.build(),
            )
        }

        fun enqueueFlashHorn(
            context: Context,
            retryAttempt: Int = 0,
            delaySec: Int = 0,
        ) {
            val builder = OneTimeWorkRequestBuilder<SentryNtfyWorker>()
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(
                    workDataOf(
                        KEY_MODE to MODE_FLASH_HORN,
                        KEY_RETRY_ATTEMPT to retryAttempt,
                    ),
                )
            if (delaySec > 0) {
                builder.setInitialDelay(delaySec.toLong(), TimeUnit.SECONDS)
            } else {
                builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_FLASH,
                ExistingWorkPolicy.REPLACE,
                builder.build(),
            )
        }

        fun cancelFlashHorn(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_FLASH)
        }

        /** Lightweight 15-min parked check while away from the car; cancelled on BT reconnect. */
        fun startParkedWatch(context: Context) {
            val req = PeriodicWorkRequestBuilder<SentryNtfyWorker>(15, TimeUnit.MINUTES)
                .setInitialDelay(2, TimeUnit.MINUTES)
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(workDataOf(KEY_MODE to MODE_POLL, KEY_NOTIFY to true))
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                WORK_PARKED_WATCH,
                ExistingPeriodicWorkPolicy.UPDATE,
                req,
            )
        }

        fun stopParkedWatch(context: Context) {
            val wm = WorkManager.getInstance(context.applicationContext)
            wm.cancelUniqueWork(WORK_PARKED_WATCH)
            wm.cancelUniqueWork(WORK_FCM_FOLLOWUP)
        }
    }
}
