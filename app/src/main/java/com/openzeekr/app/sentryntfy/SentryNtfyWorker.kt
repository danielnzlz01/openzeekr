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
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Background worker for the `ntfy` Sentry photo & on-demand snapshot bridge (Plan v3 Parts B & C):
 *  - `MODE_POLL`: always downloads every alert photo into the gallery up to the user's daily MB cap,
 *    folds multi-trigger wind/foliage bursts into a single silently-updating notification
 *    ("Sentry ×5 in 14 min · likely wind/foliage"), surfaces `Mute 1 h` / `Mute until I'm back` /
 *    `It's real` actions when >=4 alerts land in 30 min, and ALWAYS alerts loudly on `ALARM`!
 *  - `MODE_DOWNLOAD_ONE`: downloads a deferred snapshot on-demand; if `ntfy.sh` already purged the
 *    attachment after 3 hours (HTTP 404/410), automatically asks the car over `<topic>-cmd`
 *    (`cmd = "event"`) for the original USB photo!
 *  - `MODE_MANUAL_CMD`: sends `snap` / `enhance` (optionally arming Sentry first) to `<topic>-cmd`
 *    and awaits the car's `manual,req_<id>` reply for up to 60 s.
 *  - `MODE_FLASH_HORN`: triggers `Command.FLASH_HORN` with bounded offline retry.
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
            MODE_MANUAL_CMD -> runManualCommand(
                cmd = inputData.getString(KEY_CMD).orEmpty().ifBlank { CMD_SNAP },
                view = SnapshotView.fromWire(inputData.getString(KEY_VIEW)),
                quality = SnapshotQuality.fromWire(inputData.getString(KEY_QUALITY)),
                armSentryFirst = inputData.getBoolean(KEY_ARM_FIRST, false),
            )
            MODE_FLASH_HORN -> runFlashHorn(retryAttempt)
            MODE_WARN_PRESET -> runWarnPreset()
            else -> runPoll(notifyNew = inputData.getBoolean(KEY_NOTIFY, true))
        }
    }

    private suspend fun runPoll(notifyNew: Boolean): Result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        SentryGalleryExporter.pruneIfDue(applicationContext)
        val store = SentryNtfyStore.get(applicationContext)
        val cfg = store.current()
        if (!cfg.enabled || !cfg.isConfigured) return@withContext Result.success()

        val since = cfg.lastCursorId.ifBlank { "12h" }
        val res = SentryNtfyClient.pollMessages(cfg.serverUrl, cfg.topic, since)
        val messages = res.getOrElse { e ->
            val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            Logx.w("sentryntfy", "poll failed: ${e.message}")
            val reason = CloudRetryPolicy.friendlyReason(applicationContext, e.message)
            store.update {
                it.copy(lastSyncSummary = applicationContext.getString(R.string.sentry_ntfy_sync_err, timeStr, reason))
            }
            return@withContext Result.success()
        }

        val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        val existingIds = cfg.events.map { it.id }.toHashSet()
        // If the car recently published anything on ntfy (live status, alert, ack), flush pending car_cfg sync!
        val nowSec = System.currentTimeMillis() / 1000L
        if (messages.any { (nowSec - it.timeSec) in 0L..300L }) {
            com.openzeekr.app.carbridge.CarBridgeSyncWorker.flushIfPendingOnCarAwake(applicationContext)
        }
        // Surface all unread car-side offline ValetGuard alerts prominently without polluting Sentry photo gallery.
        // On a fresh/blank cursor ("12h"), avoid replaying stale alerts unless Valet Mode is active and the alert is recent.
        val valetActive = com.openzeekr.app.parkgate.ValetModeStore.get(applicationContext).current().isValetActive
        val valetAlerts = messages.filter {
            it.isValetAlert &&
                it.id != cfg.lastCursorId &&
                (cfg.lastCursorId.isNotBlank() || (valetActive && (nowSec - it.timeSec) in 0L..600L))
        }
        for (alert in valetAlerts) {
            if (alert.title.contains("geofence", ignoreCase = true) ||
                alert.message.contains("geofence", ignoreCase = true)
            ) {
                com.openzeekr.app.parkgate.ValetModeStore.get(applicationContext).noteCarGeofenceAlert()
            }
            if (alert.title.contains("speed", ignoreCase = true) ||
                alert.message.contains("km/h", ignoreCase = true) ||
                alert.title.contains("velocidad", ignoreCase = true)
            ) {
                com.openzeekr.app.parkgate.ValetModeStore.get(applicationContext).noteCarSpeedAlert()
            }
            if (notifyNew) {
                AutomationStatusNotifier.postFailure(
                    context = applicationContext,
                    notificationId = valetAlertNotificationId(alert.title, alert.message),
                    category = CarNotificationCategory.SECURITY,
                    title = alert.title,
                    body = alert.message,
                    alertUser = true,
                )
            }
        }
        // Silently ingest car status / park_snap telemetry & trip/charge log deltas cached in ntfy
        val passive = ingestSilentCarMessages(applicationContext, messages)
        if (passive.statusUpdated || passive.addedTrips > 0 || passive.addedCharges > 0) {
            Logx.d(
                "sentryntfy",
                "passive ntfy ingest: status=${passive.statusUpdated}(parkSnap=${passive.statusIsParkSnap}) " +
                    "+${passive.addedTrips} trips, +${passive.addedCharges} charges",
            )
        }
        // Ignore manual error replies, silent control/status replies, and car valet alerts
        val fresh = messages.filter {
            it.id !in existingIds && !it.isErrorReply && !it.isSilentControlReply && !it.isValetAlert
        }
        val lastId = messages.lastOrNull()?.id ?: cfg.lastCursorId
        if (fresh.isEmpty()) {
            store.update {
                it.copy(
                    lastCursorId = lastId,
                    lastSyncSummary = applicationContext.getString(R.string.sentry_ntfy_sync_none, timeStr),
                )
            }
            return@withContext Result.success()
        }

        val wifiUnmetered = SentryNtfyStore.isUnmeteredWifi(applicationContext)
        val todayKey = java.time.LocalDate.now().toString()
        var runningTodayBytes = cfg.effectiveTodayBytes(todayKey)
        var addedBytes = 0L
        var runningLastCaptureSec = cfg.lastCarCaptureAtSec
        val runningAlertTimes = cfg.events.filter { !it.isManualSnapshot }.map { it.timeSec }.toMutableList()

        val newEvents = ArrayList<SentryNtfyEvent>(fresh.size)
        var latestAlertEvent: SentryNtfyEvent? = null
        var latestBurstEval: BurstEvaluation? = null
        var latestAlarmEvent: SentryNtfyEvent? = null
        var latestAlarmEval: BurstEvaluation? = null
        var anyLoudInBatch = false
        val failedDownloadIds = ArrayList<String>()

        for (raw in fresh) {
            val isManual = raw.isManualReply
            val isAlarm = !isManual && raw.isAlarm
            val hasAtt = !raw.attachmentUrl.isNullOrBlank()
            val isNoPhoto = !hasAtt && raw.isNoPhotoAlert

            val burstEval = if (!isManual) {
                SentryNtfyStore.evaluateAlertBurst(
                    eventTimeSec = raw.timeSec,
                    isAlarm = isAlarm,
                    priorAlertTimesDesc = runningAlertTimes,
                    quietWindowMin = cfg.burstCooldownMin,
                    mutedUntilSec = cfg.mutedUntilSec,
                    mutedUntilBack = cfg.mutedUntilBack,
                    nowSec = nowSec,
                )
            } else {
                null
            }

            val autoDownload = if (isManual) {
                hasAtt
            } else {
                SentryNtfyStore.shouldAutoDownloadPhoto(
                    mode = cfg.photoMode,
                    hasAttachment = hasAtt,
                    attachmentBytes = raw.attachmentBytes,
                    todayDownloadedBytes = runningTodayBytes,
                    dailyCapMb = cfg.dailyCapMb,
                    isUnmeteredWifi = wifiUnmetered,
                )
            }

            var savedFileName: String? = null
            if (autoDownload && raw.attachmentUrl != null) {
                val fileName = if (isManual) "snap_${raw.id}.jpg" else "sentry_${raw.id}.jpg"
                val dl = SentryNtfyClient.downloadSnapshot(raw.attachmentUrl, store.photoFile(fileName))
                dl.onSuccess { bytes ->
                    savedFileName = fileName
                    runningTodayBytes += bytes
                    addedBytes += bytes
                    runningLastCaptureSec = maxOf(runningLastCaptureSec, raw.timeSec)
                }.onFailure { err ->
                    failedDownloadIds += raw.id
                    Logx.w("sentryntfy", "auto snapshot download failed for id=${raw.id}: ${err.message}")
                }
            }

            val ev = SentryNtfyEvent(
                id = raw.id,
                timeSec = raw.timeSec,
                title = raw.title,
                message = raw.message,
                attachmentUrl = raw.attachmentUrl,
                attachmentBytes = raw.attachmentBytes,
                localFileName = savedFileName,
                isAlarm = isAlarm,
                isManualSnapshot = isManual,
                viewWire = raw.viewTag?.wire ?: "all",
                qualityWire = raw.qualityTag?.wire ?: "standard",
                isNoPhoto = isNoPhoto,
            )
            if (savedFileName != null) {
                SentryGalleryExporter.exportIfEnabled(applicationContext, store.photoFile(savedFileName!!), ev)
            }
            newEvents += ev
            if (!isManual) {
                if (isAlarm) {
                    com.openzeekr.app.parkgate.ValetModeStore.get(applicationContext).recordSentryAlarmDuringValet()
                    latestAlarmEvent = ev
                    latestAlarmEval = burstEval
                }
                runningAlertTimes += raw.timeSec
                latestAlertEvent = ev
                latestBurstEval = burstEval
                if (burstEval?.shouldAlertLoudly == true) {
                    anyLoudInBatch = true
                }
            }
        }

        store.update { cur ->
            val baseBytes = cur.effectiveTodayBytes(todayKey)
            cur.copy(
                lastCursorId = lastId,
                usageDayKey = todayKey,
                todayDownloadedBytes = baseBytes + addedBytes,
                lastCarCaptureAtSec = maxOf(cur.lastCarCaptureAtSec, runningLastCaptureSec),
                events = (newEvents + cur.events),
                lastSyncSummary = applicationContext.getString(R.string.sentry_ntfy_sync_new, newEvents.size, timeStr),
            )
        }

        // Retry ALL failed attachment downloads in the batch (bounded to latest 5 with staggered backoff).
        val retryTargets = selectBatchRetryIds(failedDownloadIds)
        retryTargets.forEachIndexed { idx, retryId ->
            enqueueDownloadOne(applicationContext, retryId, retryAttempt = 0, delaySec = 15 + idx * 5)
        }

        // A break-in ALARM in the batch ALWAYS takes precedence over any subsequent routine motion alert!
        val lead = latestAlarmEvent ?: latestAlertEvent
        val eval = if (latestAlarmEvent != null) latestAlarmEval else latestBurstEval
        if (notifyNew && lead != null && eval != null) {
            if (!eval.isMuted || lead.isAlarm) {
                postEventNotification(
                    context = applicationContext,
                    store = store,
                    event = lead,
                    burstEval = eval,
                    silent = if (lead.isAlarm) false else !anyLoudInBatch,
                )
            }

            // Hybrid exterior light/horn deterrence via Zeekr Cloud (works while locked in Sentry mode)
            val bridgeCfg = com.openzeekr.app.carbridge.CarBridgeStore.get(applicationContext).current()
            val eventAgeSec = (nowSec - lead.timeSec).coerceAtLeast(0L)
            val sinceLastFlashSec = (nowSec - lastAutoCloudLightAtSec).coerceAtLeast(0L)
            val cloudCmd = resolveAutoCloudLightCommand(
                isAlarm = lead.isAlarm,
                tier3 = bridgeCfg.tier3Deter,
                tier4 = bridgeCfg.tier4Deter,
                eventAgeSec = eventAgeSec,
                sinceLastFlashSec = sinceLastFlashSec,
            )
            if (cloudCmd != null) {
                val deps = (applicationContext as? DepsHolder)?.deps
                val secrets = deps?.config?.current()
                if (deps != null && secrets != null && secrets.vin.isNotBlank() && secrets.cloudReady) {
                    lastAutoCloudLightAtSec = nowSec
                    when (val res = com.openzeekr.app.resilience.CloudCommandChain.sendCommand(deps.control, cloudCmd)) {
                        is CallResult.Ok -> Logx.d("sentryntfy", "auto cloud light deterrence sent: ${cloudCmd.name} (alarm=${lead.isAlarm})")
                        is CallResult.Err -> Logx.w("sentryntfy", "auto cloud light deterrence failed (${cloudCmd.name}): ${res.message}")
                    }
                }
            }
        }
        Result.success()
    }

    private suspend fun runDownloadOne(eventId: String, retryAttempt: Int): Result {
        if (eventId.isBlank()) return Result.success()
        val store = SentryNtfyStore.get(applicationContext)
        val cfg = store.current()
        val ev = cfg.events.firstOrNull { it.id == eventId } ?: return Result.success()
        val url = ev.attachmentUrl
        val fileName = "sentry_${ev.id}.jpg"

        if (ev.isNoPhoto && url.isNullOrBlank()) {
            store.markEventDownloadFinished(
                ev.id,
                errorMessage = applicationContext.getString(R.string.sentry_ntfy_text_only_badge),
            )
            return Result.success()
        }

        store.markEventDownloadStarted(
            ev.id,
            statusLabel = applicationContext.getString(R.string.sentry_ntfy_dl_downloading),
        )

        if (!url.isNullOrBlank()) {
            val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                SentryNtfyClient.downloadSnapshot(url, store.photoFile(fileName))
            }
            if (res.isSuccess) {
                val bytes = res.getOrDefault(0L)
                Logx.d("sentryntfy", "downloaded snapshot on-demand for id=${ev.id} (${bytes / 1024} KB)")
                val updated = store.markPhotoDownloaded(ev.id, fileName, downloadedBytes = bytes)
                if (updated != null) {
                    SentryGalleryExporter.exportIfEnabled(applicationContext, store.photoFile(fileName), updated)
                    postEventNotification(applicationContext, store, updated, burstEval = null, silent = true)
                }
                return Result.success()
            }

            val err = res.exceptionOrNull()
            // Plan v3 Part B: if ntfy.sh deleted the attachment (3h expiry -> HTTP 404/410), ask the car for the USB original!
            val ageSec = (System.currentTimeMillis() / 1000L) - ev.timeSec
            if (SentryNtfyClient.isAttachmentExpiredError(err?.message) || ageSec >= 3 * 3600L) {
                Logx.d("sentryntfy", "ntfy attachment expired for id=${ev.id} -> requesting original USB photo from car")
                return recoverEventPhotoFromCarUsb(store, cfg, ev, fileName)
            }

            Logx.w("sentryntfy", "on-demand snapshot failed for id=${ev.id} (attempt=$retryAttempt): ${err?.message}")
            val reason = CloudRetryPolicy.friendlyReason(applicationContext, err?.message)
            store.markEventDownloadFinished(
                ev.id,
                errorMessage = applicationContext.getString(R.string.sentry_ntfy_dl_weak_signal_err, reason),
            )
            val schedule = CloudRetryPolicy.NTFY_SNAPSHOT_BACKOFF_SEC
            val nextDelaySec = CloudRetryPolicy.nextDelaySeconds(retryAttempt, schedule)
            if (nextDelaySec != null) {
                val attemptNum = retryAttempt + 1
                val note = applicationContext.getString(R.string.sentry_ntfy_loading_photo, attemptNum, schedule.size)
                postEventNotification(
                    context = applicationContext,
                    store = store,
                    event = ev,
                    burstEval = null,
                    silent = true,
                    statusNote = note,
                    showLoadingProgress = true,
                )
                enqueueDownloadOne(applicationContext, eventId, retryAttempt = attemptNum, delaySec = nextDelaySec)
            } else {
                val failNote = applicationContext.getString(R.string.sentry_ntfy_load_failed_note, reason)
                postEventNotification(
                    context = applicationContext,
                    store = store,
                    event = ev,
                    burstEval = null,
                    silent = true,
                    statusNote = failNote,
                )
            }
            return Result.success()
        }

        // No attachment URL at all -> try USB recovery directly
        return recoverEventPhotoFromCarUsb(store, cfg, ev, fileName)
    }

    private suspend fun recoverEventPhotoFromCarUsb(
        store: SentryNtfyStore,
        cfg: SentryNtfyConfig,
        ev: SentryNtfyEvent,
        destFileName: String,
    ): Result {
        if (!cfg.isConfigured) {
            store.markEventDownloadFinished(ev.id, errorMessage = null)
            return Result.success()
        }
        store.updateEventDownloadStatus(ev.id, applicationContext.getString(R.string.sentry_ntfy_dl_recovering_usb))
        val reqId = SentryNtfyClient.newRequestId()
        postEventNotification(
            context = applicationContext,
            store = store,
            event = ev,
            burstEval = null,
            silent = true,
            statusNote = applicationContext.getString(R.string.sentry_ntfy_usb_fetching_note),
            showLoadingProgress = true,
        )
        val cmdSentAtSec = System.currentTimeMillis() / 1000L
        val btReply = com.openzeekr.app.carbridge.CarBtBridgeClient.requestSnapshot(
            context = applicationContext,
            topic = cfg.topic,
            cmd = CMD_EVENT,
            reqId = reqId,
            view = SnapshotView.ALL,
            quality = SnapshotQuality.STANDARD,
            eventTimeSec = ev.timeSec,
            eventId = ev.id,
        )
        if (btReply != null) {
            if (btReply.ok && com.openzeekr.app.carbridge.CarBtBridgeClient.isValidJpegOrPng(btReply.binary)) {
                val outFile = store.photoFile(destFileName)
                val wrote = runCatching {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        outFile.writeBytes(btReply.binary)
                    }
                    btReply.binary.size.toLong()
                }
                wrote.onSuccess { bytes ->
                    val updated = store.markPhotoDownloaded(
                        eventId = ev.id,
                        fileName = destFileName,
                        downloadedBytes = bytes,
                        capturedAtSec = System.currentTimeMillis() / 1000L,
                    )
                    if (updated != null) {
                        SentryGalleryExporter.exportIfEnabled(applicationContext, outFile, updated)
                        postEventNotification(applicationContext, store, updated, burstEval = null, silent = true)
                    }
                }
                if (wrote.isSuccess) return Result.success()
            } else if (!btReply.ok && btReply.message.isNotBlank()) {
                store.markEventDownloadFinished(ev.id, errorMessage = btReply.message)
                postEventNotification(
                    context = applicationContext,
                    store = store,
                    event = ev,
                    burstEval = null,
                    silent = true,
                    statusNote = btReply.message,
                )
                return Result.success()
            }
        }

        val pub = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            SentryNtfyClient.publishSnapshotCommand(
                serverUrl = cfg.serverUrl,
                topic = cfg.topic,
                cmd = CMD_EVENT,
                reqId = reqId,
                view = SnapshotView.ALL,
                quality = SnapshotQuality.STANDARD,
                eventTimeSec = ev.timeSec,
                eventId = ev.id,
            )
        }
        if (pub.isFailure) {
            val reason = CloudRetryPolicy.friendlyReason(applicationContext, pub.exceptionOrNull()?.message)
            val errMsg = applicationContext.getString(R.string.sentry_ntfy_dl_weak_signal_err, reason)
            store.markEventDownloadFinished(ev.id, errorMessage = errMsg)
            postEventNotification(
                context = applicationContext,
                store = store,
                event = ev,
                burstEval = null,
                silent = true,
                statusNote = errMsg,
            )
            return Result.success()
        }

        when (
            val outcome = SentryNtfyClient.awaitSnapshotReplyOutcome(
                serverUrl = cfg.serverUrl,
                topic = cfg.topic,
                reqId = reqId,
                targetEventId = ev.id,
                minTimeSec = cmdSentAtSec - 2L,
                maxWaitMs = 55_000L,
                since = "1m",
            )
        ) {
            is SentryNtfyClient.SnapshotReplyOutcome.Matched -> {
                val match = outcome.message
                if (match.isErrorReply || match.attachmentUrl.isNullOrBlank()) {
                    val errMsg = match.message.ifBlank { applicationContext.getString(R.string.sentry_ntfy_usb_failed_note) }
                    store.markEventDownloadFinished(ev.id, errorMessage = errMsg)
                    postEventNotification(
                        context = applicationContext,
                        store = store,
                        event = ev,
                        burstEval = null,
                        silent = true,
                        statusNote = errMsg,
                    )
                    return Result.success()
                }
                val dl = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    SentryNtfyClient.downloadSnapshot(match.attachmentUrl, store.photoFile(destFileName))
                }
                dl.onSuccess { bytes ->
                    val updated = store.markPhotoDownloaded(
                        eventId = ev.id,
                        fileName = destFileName,
                        downloadedBytes = bytes,
                        capturedAtSec = System.currentTimeMillis() / 1000L,
                    )
                    if (updated != null) {
                        SentryGalleryExporter.exportIfEnabled(applicationContext, store.photoFile(destFileName), updated)
                        postEventNotification(applicationContext, store, updated, burstEval = null, silent = true)
                    }
                }.onFailure { err ->
                    val reason = CloudRetryPolicy.friendlyReason(applicationContext, err.message)
                    val errMsg = applicationContext.getString(R.string.sentry_ntfy_dl_weak_signal_err, reason)
                    store.markEventDownloadFinished(ev.id, errorMessage = errMsg)
                    postEventNotification(
                        context = applicationContext,
                        store = store,
                        event = ev,
                        burstEval = null,
                        silent = true,
                        statusNote = errMsg,
                    )
                }
                return Result.success()
            }
            is SentryNtfyClient.SnapshotReplyOutcome.NetworkError -> {
                val reason = CloudRetryPolicy.friendlyReason(applicationContext, outcome.reason)
                val errMsg = applicationContext.getString(R.string.sentry_ntfy_dl_weak_signal_err, reason)
                store.markEventDownloadFinished(ev.id, errorMessage = errMsg)
                postEventNotification(
                    context = applicationContext,
                    store = store,
                    event = ev,
                    burstEval = null,
                    silent = true,
                    statusNote = errMsg,
                )
                return Result.success()
            }
            SentryNtfyClient.SnapshotReplyOutcome.TimedOutCarNoReply -> {
                val errMsg = applicationContext.getString(R.string.sentry_ntfy_usb_timeout_note)
                store.markEventDownloadFinished(ev.id, errorMessage = errMsg)
                postEventNotification(
                    context = applicationContext,
                    store = store,
                    event = ev,
                    burstEval = null,
                    silent = true,
                    statusNote = errMsg,
                )
                return Result.success()
            }
        }
    }

    private suspend fun runManualCommand(
        cmd: String,
        view: SnapshotView,
        quality: SnapshotQuality,
        armSentryFirst: Boolean,
    ): Result {
        val store = SentryNtfyStore.get(applicationContext)
        val cfg = store.current()
        if (!cfg.isConfigured) {
            store.setManualStatus(ManualSnapshotStatus.Error(applicationContext.getString(R.string.sentry_ntfy_snap_not_configured)))
            return Result.success()
        }

        val reqId = SentryNtfyClient.newRequestId()
        store.setManualStatus(
            ManualSnapshotStatus.Waiting(
                reqId = reqId,
                cmd = cmd,
                view = view,
                quality = quality,
                startedAtMs = System.currentTimeMillis(),
            ),
        )

        if (armSentryFirst) {
            val deps = (applicationContext as? DepsHolder)?.deps
            if (deps != null) {
                when (val armRes = com.openzeekr.app.resilience.CloudCommandChain.sendCommand(deps.control, Command.SENTINEL_ON)) {
                    is CallResult.Ok -> {
                        com.openzeekr.app.btautosentry.SentryLockWidget.updateState(applicationContext, armed = true)
                        delay(6_000L) // Give head unit dark-recording & SnapshotCommands stream a moment to wake
                    }
                    is CallResult.Err -> {
                        store.setManualStatus(ManualSnapshotStatus.Error(armRes.message))
                        return Result.success()
                    }
                }
            }
        } else {
            val btReply = com.openzeekr.app.carbridge.CarBtBridgeClient.requestSnapshot(
                context = applicationContext,
                topic = cfg.topic,
                cmd = cmd,
                reqId = reqId,
                view = view,
                quality = quality,
            )
            if (btReply != null) {
                if (btReply.ok && com.openzeekr.app.carbridge.CarBtBridgeClient.isValidJpegOrPng(btReply.binary)) {
                    val fileName = "snap_$reqId.jpg"
                    val outFile = store.photoFile(fileName)
                    val writeRes = runCatching {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            outFile.writeBytes(btReply.binary)
                        }
                        btReply.binary.size.toLong()
                    }
                    if (writeRes.isSuccess) {
                        val bytes = writeRes.getOrThrow()
                        val nowSec = System.currentTimeMillis() / 1000L
                        val snapEvent = SentryNtfyEvent(
                            id = reqId,
                            timeSec = nowSec,
                            title = btReply.title.ifBlank { "Live snapshot · ${view.wire.uppercase(Locale.ROOT)}" },
                            message = btReply.message,
                            attachmentUrl = null,
                            attachmentBytes = bytes,
                            localFileName = fileName,
                            isManualSnapshot = true,
                            viewWire = view.wire,
                            qualityWire = quality.wire,
                        )
                        store.recordManualSnapshot(
                            event = snapEvent,
                            downloadedBytes = bytes,
                            capturedAtSec = nowSec,
                        )
                        SentryGalleryExporter.exportIfEnabled(applicationContext, outFile, snapEvent)
                        store.setManualStatus(ManualSnapshotStatus.Ready(snapEvent.id, System.currentTimeMillis()))
                        Logx.d("sentryntfy", "manual $cmd delivered via BT RFCOMM (${bytes / 1024} KB)")
                        return Result.success()
                    }
                } else if (!btReply.ok && btReply.message.isNotBlank()) {
                    store.setManualStatus(ManualSnapshotStatus.Error(btReply.message))
                    return Result.success()
                }
            }
        }

        val pub = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            SentryNtfyClient.publishSnapshotCommand(
                serverUrl = cfg.serverUrl,
                topic = cfg.topic,
                cmd = cmd,
                reqId = reqId,
                view = view,
                quality = quality,
            )
        }
        if (pub.isFailure) {
            val reason = CloudRetryPolicy.friendlyReason(applicationContext, pub.exceptionOrNull()?.message)
            store.setManualStatus(ManualSnapshotStatus.Error(applicationContext.getString(R.string.sentry_ntfy_snap_network_err, reason)))
            return Result.success()
        }

        when (
            val outcome = SentryNtfyClient.awaitSnapshotReplyOutcome(
                serverUrl = cfg.serverUrl,
                topic = cfg.topic,
                reqId = reqId,
                maxWaitMs = 55_000L,
                since = "1m",
            )
        ) {
            is SentryNtfyClient.SnapshotReplyOutcome.Matched -> {
                val match = outcome.message
                if (match.isErrorReply || match.attachmentUrl.isNullOrBlank()) {
                    val errText = match.message.ifBlank { applicationContext.getString(R.string.sentry_ntfy_snap_car_refused) }
                    store.setManualStatus(ManualSnapshotStatus.Error(errText))
                    return Result.success()
                }
                val fileName = "snap_${match.id}.jpg"
                val dl = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    SentryNtfyClient.downloadSnapshot(match.attachmentUrl, store.photoFile(fileName))
                }
                dl.onSuccess { bytes ->
                    val nowSec = System.currentTimeMillis() / 1000L
                    val snapEvent = SentryNtfyEvent(
                        id = match.id,
                        timeSec = match.timeSec,
                        title = match.title,
                        message = match.message,
                        attachmentUrl = match.attachmentUrl,
                        attachmentBytes = bytes,
                        localFileName = fileName,
                        isManualSnapshot = true,
                        viewWire = match.viewTag?.wire ?: view.wire,
                        qualityWire = match.qualityTag?.wire ?: quality.wire,
                    )
                    // Never overwrite lastCursorId here: runPoll deduplicates by event ID and must not skip
                    // unread Sentry alerts/alarms that arrived between the previous poll and match.id.
                    // Commit event + downloaded bytes atomically so pruneOrphanPhotos keeps snap_<id>.jpg!
                    store.recordManualSnapshot(
                        event = snapEvent,
                        downloadedBytes = bytes,
                        capturedAtSec = nowSec,
                    )
                    SentryGalleryExporter.exportIfEnabled(applicationContext, store.photoFile(fileName), snapEvent)
                    store.setManualStatus(ManualSnapshotStatus.Ready(snapEvent.id, System.currentTimeMillis()))
                }.onFailure { e ->
                    val reason = CloudRetryPolicy.friendlyReason(applicationContext, e.message)
                    store.setManualStatus(ManualSnapshotStatus.Error(applicationContext.getString(R.string.sentry_ntfy_snap_network_err, reason)))
                }
                return Result.success()
            }
            is SentryNtfyClient.SnapshotReplyOutcome.NetworkError -> {
                // Weak mobile data / dropped cellular stream -> NEVER blame car sleep or tell user to arm Sentry!
                val reason = CloudRetryPolicy.friendlyReason(applicationContext, outcome.reason)
                store.setManualStatus(
                    ManualSnapshotStatus.Error(
                        applicationContext.getString(R.string.sentry_ntfy_snap_network_err, reason),
                    ),
                )
                return Result.success()
            }
            SentryNtfyClient.SnapshotReplyOutcome.TimedOutCarNoReply -> {
                val liveStatus = com.openzeekr.app.carbridge.CarBridgeStore.get(applicationContext).currentLiveStatus()
                val deps = (applicationContext as? DepsHolder)?.deps
                val cloudBean = deps?.vehicleState?.state?.value
                    ?: (deps?.control?.status() as? CallResult.Ok)?.value
                val cloudDriving = cloudBean?.basicVehicleStatus?.let { b ->
                    com.openzeekr.app.overheat.CabinOverheatWorker.isVehicleActive(
                        speed = b.speed,
                        engineStatus = b.engineStatus,
                        usageMode = b.usageMode,
                    )
                } == true
                val status = resolveManualTimeoutStatus(
                    liveStatus = liveStatus,
                    view = view,
                    quality = quality,
                    sentryArmedTimeoutMsg = applicationContext.getString(R.string.sentry_ntfy_snap_timeout_sentry_armed),
                    cloudDrivingOfflineMsg = if (cloudDriving) {
                        applicationContext.getString(R.string.sentry_ntfy_snap_timeout_car_driving_offline)
                    } else {
                        null
                    },
                )
                store.setManualStatus(status)
                if (status is ManualSnapshotStatus.TimeoutHeadUnitAsleep) {
                    val armRetryPi = PendingIntent.getBroadcast(
                        applicationContext,
                        REQ_ARM_AND_SNAP,
                        Intent(applicationContext, SentryNtfyActionReceiver::class.java).apply {
                            action = SentryNtfyReceiver.ACTION_ARM_SENTRY_AND_SNAP
                            putExtra(SentryNtfyReceiver.EXTRA_VIEW, view.wire)
                            putExtra(SentryNtfyReceiver.EXTRA_QUALITY, quality.wire)
                        },
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                    AutomationStatusNotifier.postFailure(
                        context = applicationContext,
                        notificationId = NOTIF_ID_SNAP_STATUS,
                        category = CarNotificationCategory.SECURITY,
                        title = applicationContext.getString(R.string.sentry_ntfy_snap_timeout_title),
                        body = applicationContext.getString(R.string.sentry_ntfy_snap_timeout_body),
                        alertUser = false,
                        retryActionLabel = applicationContext.getString(R.string.sentry_ntfy_action_arm_retry),
                        retryPendingIntent = armRetryPi,
                    )
                }
                return Result.success()
            }
        }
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
                        cancelPendingIntent = buildCancelFlashRetryIntent(applicationContext),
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
                        retryPendingIntent = buildFlashHornPendingIntent(applicationContext),
                    )
                }
            }
        }
        return Result.success()
    }

    private suspend fun runWarnPreset(): Result {
        val ntfyCfg = SentryNtfyStore.get(applicationContext).current()
        if (!ntfyCfg.isConfigured) return Result.success()
        val bridge = com.openzeekr.app.carbridge.CarBridgeStore.get(applicationContext).current()
        val reqId = SentryNtfyClient.newRequestId()
        val btReply = com.openzeekr.app.carbridge.CarBtBridgeClient.sendWarnPreset(
            context = applicationContext,
            topic = ntfyCfg.topic,
            preset = "sentry",
            lang = bridge.voiceLang,
            chime = true,
            lights = true,
            reqId = reqId,
        )
        if (btReply != null) {
            val body = if (btReply.ok) {
                applicationContext.getString(R.string.deter_warn_confirmed)
            } else {
                applicationContext.getString(R.string.deter_warn_failed, btReply.message)
            }
            AutomationStatusNotifier.postCompleted(
                context = applicationContext,
                notificationId = NOTIF_ID_ACTION,
                category = CarNotificationCategory.SECURITY,
                title = applicationContext.getString(R.string.deter_notif_action_warn),
                body = body,
                silent = true,
            )
            return Result.success()
        }
        val pub = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            SentryNtfyClient.publishWarnPreset(
                serverUrl = ntfyCfg.serverUrl,
                topic = ntfyCfg.topic,
                preset = "sentry",
                lang = bridge.voiceLang,
                chime = true,
                lights = true,
                reqId = reqId,
            )
        }
        if (pub.isSuccess) {
            val ack = SentryNtfyClient.awaitWarnAck(ntfyCfg.serverUrl, ntfyCfg.topic, reqId, maxWaitMs = 9_000L)
            val body = when {
                ack == null -> {
                    val deps = (applicationContext as? DepsHolder)?.deps
                    val cloudRes = if (deps != null && deps.config.current().cloudReady) {
                        com.openzeekr.app.resilience.CloudCommandChain.sendCommand(deps.control, Command.FLASH_HORN)
                    } else {
                        null
                    }
                    if (cloudRes is CallResult.Ok) {
                        applicationContext.getString(R.string.deter_warn_cloud_fallback_ok)
                    } else {
                        applicationContext.getString(R.string.deter_warn_queued)
                    }
                }
                ack.ok -> applicationContext.getString(R.string.deter_warn_confirmed)
                else -> applicationContext.getString(R.string.deter_warn_failed, ack.message)
            }
            AutomationStatusNotifier.postCompleted(
                context = applicationContext,
                notificationId = NOTIF_ID_ACTION,
                category = CarNotificationCategory.SECURITY,
                title = applicationContext.getString(R.string.deter_notif_action_warn),
                body = body,
                silent = ack != null,
            )
        }
        return Result.success()
    }

    data class PassiveIngestResult(
        val statusUpdated: Boolean = false,
        val statusIsParkSnap: Boolean = false,
        val statusTimestampMs: Long = 0L,
        val addedTrips: Int = 0,
        val addedCharges: Int = 0,
    )

    companion object {
        private const val KEY_MODE = "mode"
        private const val KEY_EVENT_ID = "event_id"
        private const val KEY_NOTIFY = "notify"
        private const val KEY_RETRY_ATTEMPT = "retry_attempt"
        private const val KEY_CMD = "snap_cmd"
        private const val KEY_VIEW = "snap_view"
        private const val KEY_QUALITY = "snap_quality"
        private const val KEY_ARM_FIRST = "arm_sentry_first"

        private const val MODE_POLL = "poll"
        private const val MODE_DOWNLOAD_ONE = "download_one"
        private const val MODE_MANUAL_CMD = "manual_cmd"
        private const val MODE_FLASH_HORN = "flash_horn"
        private const val MODE_WARN_PRESET = "warn_preset"

        const val CMD_SNAP = "snap"
        const val CMD_ENHANCE = "enhance"
        const val CMD_EVENT = "event"

        private const val WORK_POLL_ONCE = "sentry_ntfy_poll_once"
        private const val WORK_FCM_FOLLOWUP = "sentry_ntfy_fcm_followup"
        private const val WORK_PARKED_WATCH = "sentry_ntfy_parked_watch"
        private const val WORK_DL_PREFIX = "sentry_ntfy_dl_"
        private const val WORK_FLASH = "sentry_ntfy_flash_horn"
        private const val WORK_WARN = "sentry_ntfy_warn_preset"
        private const val WORK_MANUAL_CMD = "sentry_ntfy_manual_cmd"

        private const val NOTIF_ID_SYNC = 42_710
        internal const val NOTIF_ID_ALERT = 42_711
        private const val REQ_FLASH_HORN = 42_712
        internal const val NOTIF_ID_ACTION = 42_713
        private const val REQ_CANCEL_FLASH_HORN = 42_714
        private const val REQ_MUTE_1H = 42_715
        private const val REQ_MUTE_BACK = 42_716
        private const val REQ_MARK_REAL = 42_717
        private const val REQ_ARM_AND_SNAP = 42_718
        private const val NOTIF_ID_SNAP_STATUS = 42_719
        private const val REQ_WARN_PRESET = 42_720
        internal const val NOTIF_ID_VALET_CAR = 42_721
        internal const val NOTIF_ID_VALET_CAR_SPEED = 42_722
        internal const val NOTIF_ID_VALET_CAR_GEO = 42_723
        internal const val NOTIF_ID_VALET_CAR_TRUNK = 42_724
        internal const val NOTIF_ID_VALET_CAR_SEAT = 42_725

        internal fun valetAlertNotificationId(title: String, message: String): Int {
            val combined = "$title $message"
            return when {
                combined.contains("geofence", ignoreCase = true) -> NOTIF_ID_VALET_CAR_GEO
                combined.contains("speed", ignoreCase = true) ||
                    combined.contains("km/h", ignoreCase = true) ||
                    combined.contains("velocidad", ignoreCase = true) -> NOTIF_ID_VALET_CAR_SPEED
                combined.contains("trunk", ignoreCase = true) ||
                    combined.contains("frunk", ignoreCase = true) -> NOTIF_ID_VALET_CAR_TRUNK
                combined.contains("seat", ignoreCase = true) -> NOTIF_ID_VALET_CAR_SEAT
                else -> NOTIF_ID_VALET_CAR
            }
        }

        private const val MAX_NOTIF_BITMAP_DIM_PX = 1024
        private const val AUTO_CLOUD_LIGHT_MAX_AGE_SEC = 90L
        private const val AUTO_CLOUD_LIGHT_COOLDOWN_SEC = 60L

        @Volatile
        private var lastAutoCloudLightAtSec: Long = 0L

        internal const val MAX_BATCH_RETRY_DOWNLOADS = 5
        internal const val KNOWN_SENTRY_ARMED_MAX_AGE_MS = 12L * 3600L * 1000L

        /** Selects up to the latest [maxCount] unique failed download IDs from a poll batch. */
        internal fun selectBatchRetryIds(
            failedIds: List<String>,
            maxCount: Int = MAX_BATCH_RETRY_DOWNLOADS,
        ): List<String> = failedIds.asReversed().distinct().take(maxCount).asReversed()

        /**
         * Resolves a car-no-reply timeout: if cached [liveStatus] shows Sentry is already armed
         * recently (`1..4`), report a weak-signal error instead of telling the user to arm Sentry!
         */
        internal fun resolveManualTimeoutStatus(
            liveStatus: com.openzeekr.app.carbridge.CarLiveStatus?,
            view: SnapshotView,
            quality: SnapshotQuality,
            sentryArmedTimeoutMsg: String,
            nowMs: Long = System.currentTimeMillis(),
            cloudDrivingOfflineMsg: String? = null,
        ): ManualSnapshotStatus {
            if (!cloudDrivingOfflineMsg.isNullOrBlank()) {
                return ManualSnapshotStatus.Error(cloudDrivingOfflineMsg)
            }
            val knownArmed = liveStatus != null &&
                (liveStatus.sentry ?: 0) in 1..4 &&
                liveStatus.receivedAtMs > 0L &&
                (nowMs - liveStatus.receivedAtMs) in 0L..KNOWN_SENTRY_ARMED_MAX_AGE_MS
            return if (knownArmed) {
                ManualSnapshotStatus.Error(sentryArmedTimeoutMsg)
            } else {
                ManualSnapshotStatus.TimeoutHeadUnitAsleep(view = view, quality = quality)
            }
        }

        /**
         * Pure decision rule for triggering Zeekr Cloud exterior lights (`Command.FLASH`) or
         * lights + horn (`Command.FLASH_HORN`) when a fresh Sentry alert/alarm arrives.
         */
        internal fun resolveAutoCloudLightCommand(
            isAlarm: Boolean,
            tier3: com.openzeekr.app.carbridge.DeterTierProfile,
            tier4: com.openzeekr.app.carbridge.DeterTierProfile,
            eventAgeSec: Long,
            sinceLastFlashSec: Long,
        ): Command? {
            if (eventAgeSec < 0L || eventAgeSec > AUTO_CLOUD_LIGHT_MAX_AGE_SEC) return null
            if (sinceLastFlashSec < AUTO_CLOUD_LIGHT_COOLDOWN_SEC) return null
            val profile = if (isAlarm) tier4 else tier3
            if (!profile.enabled) return null
            return when (profile.cloudLights) {
                "flash" -> Command.FLASH
                "flash_horn" -> Command.FLASH_HORN
                else -> null
            }
        }

        private val NET_CONSTRAINTS = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        private fun decodeNotificationBitmap(file: java.io.File): android.graphics.Bitmap? = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return@runCatching null
            var sample = 1
            val maxDim = maxOf(w, h)
            while (maxDim / (sample * 2) >= MAX_NOTIF_BITMAP_DIM_PX) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        }.getOrNull()

        internal fun repostAsConfirmedReal(context: Context, eventId: String) {
            val appCtx = context.applicationContext
            val store = SentryNtfyStore.get(appCtx)
            val ev = store.current().events.firstOrNull { it.id == eventId }
                ?: store.current().events.firstOrNull { !it.isManualSnapshot }
                ?: return
            postEventNotification(
                context = appCtx,
                store = store,
                event = ev,
                burstEval = null,
                silent = false,
            )
        }

        internal fun postEventNotification(
            context: Context,
            store: SentryNtfyStore,
            event: SentryNtfyEvent,
            burstEval: BurstEvaluation?,
            silent: Boolean = false,
            statusNote: String? = null,
            showLoadingProgress: Boolean = false,
        ) {
            val appCtx = context.applicationContext
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(appCtx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            CarNotifier.ensureChannels(appCtx)

            val launchPi = PendingIntent.getActivity(
                appCtx,
                NOTIF_ID_ALERT,
                SentryDeepLink.buildEventLaunchIntent(appCtx, event.id),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val titleText = when {
                event.isAlarm -> appCtx.getString(R.string.sentry_ntfy_alarm_banner_title)
                burstEval?.isBurstFollowUp == true -> appCtx.getString(
                    R.string.sentry_ntfy_burst_banner_title,
                    burstEval.countInBurst,
                    burstEval.spanMinutes,
                )
                else -> event.title
            }

            val bodyText = buildString {
                if (burstEval?.isBurstFollowUp == true && !event.isAlarm) {
                    val savedToGallery = event.localFileName != null && store.current().saveToGallery
                    if (savedToGallery) {
                        append(appCtx.getString(R.string.sentry_ntfy_burst_wind_sub))
                        if (event.message.isNotBlank()) {
                            append(" · ").append(event.message)
                        }
                    } else {
                        append(event.message.ifBlank { appCtx.getString(R.string.sentry_ntfy_default_msg) })
                    }
                } else {
                    append(event.message.ifBlank { appCtx.getString(R.string.sentry_ntfy_default_msg) })
                }
                if (!statusNote.isNullOrBlank()) {
                    append("\n").append(statusNote)
                }
            }

            val bitmap = event.localFileName
                ?.let { store.photoFile(it) }
                ?.takeIf { it.exists() }
                ?.let { decodeNotificationBitmap(it) }

            val effectiveSilent = if (event.isAlarm) false else silent
            fun createBaseBuilder(): NotificationCompat.Builder {
                val b = NotificationCompat.Builder(appCtx, CarNotificationCategory.SECURITY.channelId)
                    .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
                    .setContentTitle(titleText)
                    .setContentText(bodyText)
                    .setAutoCancel(!showLoadingProgress)
                    .setOngoing(showLoadingProgress)
                    .setSilent(effectiveSilent)
                    .setOnlyAlertOnce(effectiveSilent)
                    .setPriority(
                        when {
                            event.isAlarm -> NotificationCompat.PRIORITY_MAX
                            effectiveSilent -> NotificationCompat.PRIORITY_LOW
                            else -> NotificationCompat.PRIORITY_HIGH
                        },
                    )
                    .setProgress(if (showLoadingProgress) 1 else 0, 0, showLoadingProgress)
                b.setContentIntent(launchPi)

                if (burstEval?.showMuteActions == true && !event.isAlarm) {
                    // >= 4 alerts in 30 min -> Mute 1 h · Mute until I'm back · It's real
                    b.addAction(
                        0,
                        appCtx.getString(R.string.sentry_ntfy_action_mute_1h),
                        PendingIntent.getBroadcast(
                            appCtx,
                            REQ_MUTE_1H,
                            Intent(appCtx, SentryNtfyActionReceiver::class.java).setAction(SentryNtfyReceiver.ACTION_MUTE_1H),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        ),
                    )
                    b.addAction(
                        0,
                        appCtx.getString(R.string.sentry_ntfy_action_mute_back),
                        PendingIntent.getBroadcast(
                            appCtx,
                            REQ_MUTE_BACK,
                            Intent(appCtx, SentryNtfyActionReceiver::class.java).setAction(SentryNtfyReceiver.ACTION_MUTE_UNTIL_BACK),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        ),
                    )
                    b.addAction(
                        0,
                        appCtx.getString(R.string.sentry_ntfy_action_mark_real),
                        PendingIntent.getBroadcast(
                            appCtx,
                            REQ_MARK_REAL,
                            Intent(appCtx, SentryNtfyActionReceiver::class.java).apply {
                                action = SentryNtfyReceiver.ACTION_MARK_REAL
                                putExtra(SentryNtfyReceiver.EXTRA_EVENT_ID, event.id)
                            },
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        ),
                    )
                } else {
                    b.addAction(0, appCtx.getString(R.string.deter_notif_action_warn), buildWarnPendingIntent(appCtx))
                    b.addAction(0, appCtx.getString(R.string.sentry_ntfy_action_flash_horn), buildFlashHornPendingIntent(appCtx))
                    if (bitmap == null && event.hasRemotePhoto && !showLoadingProgress) {
                        val kb = ((event.attachmentBytes ?: 95_000L) + 1023L) / 1024L
                        val loadPi = PendingIntent.getBroadcast(
                            appCtx,
                            event.id.hashCode(),
                            Intent(appCtx, SentryNtfyActionReceiver::class.java).apply {
                                action = SentryNtfyReceiver.ACTION_LOAD_SNAPSHOT
                                putExtra(SentryNtfyReceiver.EXTRA_EVENT_ID, event.id)
                            },
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        )
                        b.addAction(0, appCtx.getString(R.string.sentry_ntfy_action_load_photo, kb), loadPi)
                    }
                }
                return b
            }

            val builder = createBaseBuilder()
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
            }

            val mgr = NotificationManagerCompat.from(appCtx)
            val posted = runCatching { mgr.notify(NOTIF_ID_ALERT, builder.build()) }
            if (posted.isFailure && bitmap != null) {
                // Retry without bitmap so Binder TransactionTooLargeException / OOM never drops an ALARM!
                Logx.w("sentryntfy", "notify with bitmap failed (${posted.exceptionOrNull()?.message}) -> retrying text-only")
                val textFallback = createBaseBuilder()
                    .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
                runCatching { mgr.notify(NOTIF_ID_ALERT, textFallback.build()) }
            }
        }

        private fun buildWarnPendingIntent(context: Context): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                REQ_WARN_PRESET,
                Intent(context, SentryNtfyActionReceiver::class.java).apply {
                    action = SentryNtfyReceiver.ACTION_WARN_PRESET
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        fun enqueueWarnPreset(context: Context) {
            val appCtx = context.applicationContext
            val allowOfflineBt = com.openzeekr.app.carbridge.CarBtBridgeClient.isCarBtLinkActive(appCtx)
            val req = OneTimeWorkRequestBuilder<SentryNtfyWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .apply {
                    if (!allowOfflineBt) setConstraints(NET_CONSTRAINTS)
                }
                .setInputData(workDataOf(KEY_MODE to MODE_WARN_PRESET))
                .build()
            WorkManager.getInstance(appCtx).enqueueUniqueWork(
                WORK_WARN,
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        private fun buildFlashHornPendingIntent(context: Context): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                REQ_FLASH_HORN,
                Intent(context, SentryNtfyActionReceiver::class.java).apply {
                    action = SentryNtfyReceiver.ACTION_FLASH_HORN
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        private fun buildCancelFlashRetryIntent(context: Context): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                REQ_CANCEL_FLASH_HORN,
                Intent(context, SentryNtfyActionReceiver::class.java).apply {
                    action = SentryNtfyReceiver.ACTION_CANCEL_FLASH_RETRY
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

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

        fun enqueueManualCommand(
            context: Context,
            cmd: String,
            view: SnapshotView,
            quality: SnapshotQuality,
            armSentryFirst: Boolean = false,
        ) {
            val appCtx = context.applicationContext
            AutomationStatusNotifier.dismiss(appCtx, NOTIF_ID_SNAP_STATUS)
            val allowOfflineBt = !armSentryFirst && com.openzeekr.app.carbridge.CarBtBridgeClient.isCarBtLinkActive(appCtx)
            val req = OneTimeWorkRequestBuilder<SentryNtfyWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .apply {
                    if (!allowOfflineBt) setConstraints(NET_CONSTRAINTS)
                }
                .setInputData(
                    workDataOf(
                        KEY_MODE to MODE_MANUAL_CMD,
                        KEY_CMD to cmd,
                        KEY_VIEW to view.wire,
                        KEY_QUALITY to quality.wire,
                        KEY_ARM_FIRST to armSentryFirst,
                    ),
                )
                .build()
            WorkManager.getInstance(appCtx).enqueueUniqueWork(
                WORK_MANUAL_CMD,
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }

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

        fun startParkedWatch(context: Context) {
            val appCtx = context.applicationContext
            val cfg = SentryNtfyStore.get(appCtx).current()
            if (!cfg.enabled || !cfg.isConfigured) return
            val req = PeriodicWorkRequestBuilder<SentryNtfyWorker>(15, TimeUnit.MINUTES)
                .setInitialDelay(2, TimeUnit.MINUTES)
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(workDataOf(KEY_MODE to MODE_POLL, KEY_NOTIFY to true))
                .build()
            WorkManager.getInstance(appCtx).enqueueUniquePeriodicWork(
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

        /**
         * Pure extractor choosing the newest valid `car,status` (including `park_snap`) snapshot
         * from a batch of `ntfy` messages, preserving its original capture timestamp (never
         * stamping a cached snapshot with the later poll time).
         */
        internal fun parseNewestPassiveStatus(
            messages: List<SentryNtfyClient.RawNtfyMessage>,
            nowMs: Long = System.currentTimeMillis(),
        ): Pair<com.openzeekr.app.carbridge.CarLiveStatus, String>? {
            var best: Pair<com.openzeekr.app.carbridge.CarLiveStatus, String>? = null
            var bestTs = Long.MIN_VALUE
            for (raw in messages) {
                if (!raw.isStatusReply || raw.isErrorReply) continue
                val msgTimeMs = if (raw.timeSec > 0L) raw.timeSec * 1000L else nowMs
                val parsed = com.openzeekr.app.carbridge.CarBridgeStore.parseLiveStatusJson(
                    raw.message,
                    receivedAtMs = msgTimeMs.coerceAtMost(nowMs),
                ) ?: continue
                val captureMs = (if (parsed.carTsSec > 0L) parsed.carTsSec * 1000L else msgTimeMs)
                    .coerceAtMost(nowMs)
                val tagged = parsed.copy(
                    receivedAtMs = captureMs,
                    transport = if (raw.isParkSnap) "park_snap" else "ntfy",
                )
                if (captureMs >= bestTs) {
                    bestTs = captureMs
                    best = tagged to raw.message
                }
            }
            return best
        }

        /**
         * Silently ingests cached `car,status` (`park_snap` or on-demand) and `car,logs,sync,ok`
         * messages from an `ntfy` poll batch into [com.openzeekr.app.carbridge.CarBridgeStore]
         * and [com.openzeekr.app.carlogs.CarLogsStore] without surfacing them as Sentry photo alerts.
         */
        fun ingestSilentCarMessages(
            context: Context,
            messages: List<SentryNtfyClient.RawNtfyMessage>,
            nowMs: Long = System.currentTimeMillis(),
        ): PassiveIngestResult {
            if (messages.isEmpty()) return PassiveIngestResult()
            val appCtx = context.applicationContext
            var statusUpdated = false
            var statusIsParkSnap = false
            var statusTsMs = 0L

            val newestStatus = parseNewestPassiveStatus(messages, nowMs)
            if (newestStatus != null) {
                val (status, rawJson) = newestStatus
                statusTsMs = com.openzeekr.app.carbridge.CarBridgeStore.effectiveTimestampMs(status)
                statusIsParkSnap = status.transport == "park_snap"
                statusUpdated = com.openzeekr.app.carbridge.CarBridgeStore.get(appCtx)
                    .updateLiveStatusIfNewer(status, rawJson)
            }

            var addedTrips = 0
            var addedCharges = 0
            val logsStore = com.openzeekr.app.carlogs.CarLogsStore.get(appCtx)
            for (raw in messages) {
                if (!raw.isLogsSyncReply || !raw.isAckOk || raw.isErrorReply) continue
                val delta = com.openzeekr.app.carlogs.CarLogsStore.parseSyncPayloadJson(raw.message) ?: continue
                val transport = if (raw.isParkSnap) "park_snap" else "ntfy"
                val msgMs = if (raw.timeSec > 0L) (raw.timeSec * 1000L).coerceAtMost(nowMs) else nowMs
                val (tAdd, cAdd) = logsStore.mergeSyncDelta(
                    delta = delta,
                    transport = transport,
                    nowMs = msgMs,
                    preserveNewerTimestamp = true,
                )
                addedTrips += tAdd
                addedCharges += cAdd
            }

            // Silently ingest auto-pushed 4-cam park spot photo (e.g., when another driver without
            // OpenZeekr BT parks outside a Trusted Area). Deduplicated by ntfy message ID so a
            // cleared or driven-away memo never resurrects, and never overwrites a HIGH BT photo
            // from the same park session.
            val newestParkPhoto = messages
                .filter {
                    it.isParkPhotoReply && it.isParkSnap && it.isAckOk && !it.isErrorReply &&
                        !it.attachmentUrl.isNullOrBlank()
                }
                .maxByOrNull { it.timeSec }
            if (newestParkPhoto != null) {
                val memoStore = com.openzeekr.app.ui.ParkingSpotMemoStore.get(appCtx)
                if (!memoStore.isNtfyMessageIngested(newestParkPhoto.id)) {
                    val meta = SentryNtfyClient.parseParkPhotoMeta(newestParkPhoto.message, newestParkPhoto.timeSec)
                    val capturedAtMs = (meta.tsSec * 1000L).coerceAtMost(nowMs)
                    val ageMs = nowMs - capturedAtMs
                    val existing = memoStore.current()
                    val alreadyHasBtSamePark = existing.hasPhoto &&
                        existing.photoSource == "car_4cam_bt" &&
                        kotlin.math.abs(existing.savedAtMs - capturedAtMs) <= 180_000L
                    if (ageMs in 0L..(3L * 3600_000L) && !alreadyHasBtSamePark) {
                        val bytes = SentryNtfyClient.downloadSnapshotBytes(newestParkPhoto.attachmentUrl!!).getOrNull()
                        if (bytes != null && bytes.isNotEmpty()) {
                            memoStore.savePhotoBytes(
                                jpegBytes = bytes,
                                source = "car_4cam_ntfy",
                                lat = meta.lat,
                                lng = meta.lon,
                                capturedAtMs = capturedAtMs,
                            )
                            memoStore.markNtfyMessageIngested(newestParkPhoto.id)
                        }
                    } else if (alreadyHasBtSamePark) {
                        memoStore.markNtfyMessageIngested(newestParkPhoto.id)
                    }
                }
            }

            return PassiveIngestResult(
                statusUpdated = statusUpdated,
                statusIsParkSnap = statusIsParkSnap,
                statusTimestampMs = statusTsMs,
                addedTrips = addedTrips,
                addedCharges = addedCharges,
            )
        }
    }
}
