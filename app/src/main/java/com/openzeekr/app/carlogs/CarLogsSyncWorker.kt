package com.openzeekr.app.carlogs

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.openzeekr.app.carbridge.CarBridgeStore
import com.openzeekr.app.carbridge.CarBridgeSyncWorker
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.sentryntfy.SentryNtfyWorker
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Unified Trip/Charge Logs + Telemetry + Park/Exit Sync coordinator:
 *  - **BT Entry (`MODE_BT_AUTO`, +8 s on `ACL_CONNECTED`):** zero-data BT RFCOMM sync of both
 *    incremental Trip/Charge logs AND live Telemetry snapshot (with one +35 s retry if waking).
 *  - **BT Exit (`MODE_BT_EXIT`, +2 s on AA drop while Classic BT ACL is still active):** instant
 *    local zero-signal backup syncing Telemetry + Logs + pending `car_cfg` before leaving the car.
 *  - **Post-Drive (`MODE_POST_DRIVE`, +15 s on `ACL_DISCONNECTED`, `NetworkType.CONNECTED`):**
 *    polls `ntfy` cache first for the car's silent `park_snap` telemetry + trip delta (succeeds
 *    even if the head unit is already asleep), falls back to a short live ping if no recent
 *    `park_snap` arrived, flushes pending `car_cfg`, and refreshes Zeekr Cloud.
 */
class CarLogsSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val mode = inputData.getString(KEY_MODE)
            ?: if (inputData.getBoolean(KEY_BT_ONLY, false)) MODE_BT_AUTO else MODE_POST_DRIVE
        val attempt = inputData.getInt(KEY_ATTEMPT, 0)

        return when (mode) {
            MODE_BT_AUTO -> runBtAutoSync(attempt)
            MODE_BT_EXIT -> runBtExitSync()
            MODE_BT_PARK_PHOTO -> runBtParkPhotoPull()
            else -> runPostDriveSync()
        }
    }

    private suspend fun runBtParkPhotoPull(): Result {
        val ntfy = SentryNtfyStore.get(applicationContext).current()
        if (!ntfy.isConfigured) return Result.success()
        if (!CarBtBridgeClient.isCarBtLinkActive(applicationContext)) {
            Logx.d("carlogs", "BT park photo pull skipped: Classic BT ACL not connected")
            return Result.success()
        }
        CarBtBridgeClient.resetFailureCooldown()
        val parkPhoto = runCatching {
            CarBtBridgeClient.requestParkSpotPhoto(applicationContext, ntfy.topic, force = false)
        }.getOrNull()
        val saved = if (parkPhoto != null) {
            val live = CarBridgeStore.get(applicationContext).currentLiveStatus()
            com.openzeekr.app.ui.ParkingSpotMemoStore.get(applicationContext).savePhotoBytes(
                jpegBytes = parkPhoto.jpegBytes,
                source = "car_4cam_bt",
                lat = parkPhoto.lat ?: live?.lat,
                lng = parkPhoto.lon ?: live?.lon,
                capturedAtMs = if (parkPhoto.capturedAtSec > 0L) parkPhoto.capturedAtSec * 1000L else System.currentTimeMillis(),
            )
        } else {
            false
        }
        if (saved) {
            runCatching { refreshBtTelemetryOnce(applicationContext, ntfy.topic) }
        }
        Logx.d(
            "carlogs",
            "BT park photo pull done: saved=$saved bytes=${parkPhoto?.jpegBytes?.size ?: 0}",
        )
        return Result.success()
    }

    private suspend fun runBtAutoSync(attempt: Int): Result {
        if (attempt > 0 && CarBtBridgeClient.isCarBtLinkActive(applicationContext)) {
            CarBtBridgeClient.resetFailureCooldown()
        }
        val ntfy = SentryNtfyStore.get(applicationContext).current()
        if (!ntfy.isConfigured) return Result.success()

        val statusOk = refreshBtTelemetryOnce(applicationContext, ntfy.topic)
        val outcome = syncNow(applicationContext, allowNtfyFallback = false)
        if (shouldScheduleBtRetry(btOnly = true, attempt = attempt, ok = outcome.ok || statusOk) &&
            CarBtBridgeClient.isCarBtLinkActive(applicationContext)
        ) {
            Logx.d("carlogs", "BT auto-sync attempt #0 missed (head unit waking?) -> retrying in ${BT_RETRY_DELAY_SEC}s")
            enqueueBtAutoSync(applicationContext, delaySec = BT_RETRY_DELAY_SEC, attempt = 1)
        }
        return Result.success()
    }

    private suspend fun runBtExitSync(): Result {
        val ntfy = SentryNtfyStore.get(applicationContext).current()
        if (!ntfy.isConfigured) return Result.success()
        if (!CarBtBridgeClient.isCarBtLinkActive(applicationContext)) {
            Logx.d("carlogs", "BT exit sync skipped: Classic BT ACL no longer connected")
            return Result.success()
        }
        CarBtBridgeClient.resetFailureCooldown()
        val statusOk = refreshBtTelemetryOnce(applicationContext, ntfy.topic)
        val logsOutcome = syncNow(applicationContext, allowNtfyFallback = false)
        if (CarBridgeStore.get(applicationContext).current().syncRequested) {
            CarBridgeSyncWorker.syncNow(applicationContext, force = false)
        }
        val memoStore = com.openzeekr.app.ui.ParkingSpotMemoStore.get(applicationContext)
        val existingMemo = memoStore.current()
        val alreadyFreshBt = existingMemo.hasPhoto &&
            existingMemo.photoSource == "car_4cam_bt" &&
            (System.currentTimeMillis() - existingMemo.savedAtMs) in 0L..90_000L
        val parkPhoto = if (alreadyFreshBt) {
            null
        } else {
            runCatching {
                CarBtBridgeClient.requestParkSpotPhoto(applicationContext, ntfy.topic, force = false)
            }.getOrNull()
        }
        val parkPhotoSaved = if (alreadyFreshBt) {
            true
        } else if (parkPhoto != null) {
            val live = CarBridgeStore.get(applicationContext).currentLiveStatus()
            memoStore.savePhotoBytes(
                jpegBytes = parkPhoto.jpegBytes,
                source = "car_4cam_bt",
                lat = parkPhoto.lat ?: live?.lat,
                lng = parkPhoto.lon ?: live?.lon,
                capturedAtMs = if (parkPhoto.capturedAtSec > 0L) parkPhoto.capturedAtSec * 1000L else System.currentTimeMillis(),
            )
        } else {
            false
        }
        Logx.d(
            "carlogs",
            "BT exit sync done: telemetry=$statusOk logs=${logsOutcome.ok}(+${logsOutcome.addedTrips}t/+${logsOutcome.addedCharges}c) parkPhoto=$parkPhotoSaved",
        )
        return Result.success()
    }

    private suspend fun runPostDriveSync(): Result = withContext(Dispatchers.IO) {
        val appCtx = applicationContext
        val ntfy = SentryNtfyStore.get(appCtx).current()
        if (ntfy.isConfigured) {
            val nowMs = System.currentTimeMillis()
            // 1. Pull cached ntfy messages first so car's silent +5s park_snap & trip delta are
            //    ingested immediately even if the head unit is already deeply asleep.
            val polled = SentryNtfyClient.pollMessages(ntfy.serverUrl, ntfy.topic, "20m").getOrNull()
            val passive = if (!polled.isNullOrEmpty()) {
                SentryNtfyWorker.ingestSilentCarMessages(appCtx, polled, nowMs = nowMs)
            } else {
                SentryNtfyWorker.PassiveIngestResult()
            }
            val recentParkSnap = isRecentParkSnap(
                isParkSnap = passive.statusIsParkSnap,
                statusTimestampMs = passive.statusTimestampMs,
                nowMs = nowMs,
            )
            Logx.d(
                "carlogs",
                "PostDriveSync cache poll: parkSnap=$recentParkSnap statusUpdated=${passive.statusUpdated} " +
                    "+${passive.addedTrips}t/+${passive.addedCharges}c",
            )

            // 2. If no recent park_snap arrived, try a short live ntfy telemetry + logs ping.
            if (!recentParkSnap) {
                val liveReply = runCatching {
                    SentryNtfyClient.requestLiveStatusWithRaw(
                        serverUrl = ntfy.serverUrl,
                        topic = ntfy.topic,
                        maxWaitMs = POST_DRIVE_LIVE_PING_MS,
                    )
                }.getOrNull()
                if (liveReply != null) {
                    CarBtBridgeClient.noteTransport("ntfy")
                    CarBridgeStore.get(appCtx).updateLiveStatusIfNewer(
                        liveReply.status.copy(transport = "ntfy"),
                        liveReply.rawJson,
                    )
                }
                syncNow(appCtx, allowNtfyFallback = true)
            }

            // 3. Flush any pending car_cfg changes while the car may still be awake.
            if (CarBridgeStore.get(appCtx).current().syncRequested) {
                CarBridgeSyncWorker.flushIfPendingOnCarAwake(appCtx)
            }
        }

        // 4. Refresh Zeekr Cloud (status + Sentry controlState) so both Cloud and Car-Local timestamps are fresh.
        runCatching {
            val vs = (appCtx as? com.openzeekr.app.DepsHolder)?.deps?.vehicleState
            vs?.refresh()
            vs?.refreshControlState()
        }
        Result.success()
    }

    data class SyncOutcome(
        val ok: Boolean,
        val addedTrips: Int = 0,
        val addedCharges: Int = 0,
        val transport: String = "",
    )

    companion object {
        private const val WORK_BT_AUTO = "oz_car_logs_bt_autosync"
        private const val WORK_BT_EXIT = "oz_car_logs_bt_exit_sync"
        private const val WORK_BT_PARK_PHOTO = "oz_car_logs_bt_park_photo"
        private const val WORK_POST_DRIVE = "oz_car_logs_post_drive"
        private const val KEY_MODE = "mode"
        private const val KEY_BT_ONLY = "bt_only"
        private const val KEY_ATTEMPT = "attempt"
        private const val MODE_BT_AUTO = "bt_auto"
        private const val MODE_BT_EXIT = "bt_exit"
        private const val MODE_BT_PARK_PHOTO = "bt_park_photo"
        private const val MODE_POST_DRIVE = "post_drive"
        private const val BT_INITIAL_DELAY_SEC = 8L
        private const val BT_RETRY_DELAY_SEC = 35L
        private const val BT_EXIT_DELAY_SEC = 2L
        private const val BT_EXIT_DEBOUNCE_MS = 20_000L
        private const val BT_PARK_PHOTO_DEBOUNCE_MS = 5_000L
        private const val POST_DRIVE_DELAY_SEC = 15L
        private const val POST_DRIVE_LIVE_PING_MS = 7_000L
        internal const val RECENT_PARK_SNAP_WINDOW_MS = 180_000L

        @Volatile
        private var lastBtExitEnqueuedAtMs: Long = 0L

        @Volatile
        private var lastBtParkPhotoEnqueuedAtMs: Long = 0L

        internal fun shouldScheduleBtRetry(btOnly: Boolean, attempt: Int, ok: Boolean): Boolean =
            btOnly && !ok && attempt == 0

        internal fun isRecentParkSnap(
            isParkSnap: Boolean,
            statusTimestampMs: Long,
            nowMs: Long,
        ): Boolean = isParkSnap && statusTimestampMs > 0L && (nowMs - statusTimestampMs) in 0L..RECENT_PARK_SNAP_WINDOW_MS

        /** Lightweight zero-data BT auto-sync on car BT ACL connect (telemetry + logs, with +35 s retry). */
        fun enqueueBtAutoSync(
            context: Context,
            delaySec: Long = BT_INITIAL_DELAY_SEC,
            attempt: Int = 0,
        ) {
            val appCtx = context.applicationContext
            if (!SentryNtfyStore.get(appCtx).current().isConfigured) return
            val req = OneTimeWorkRequestBuilder<CarLogsSyncWorker>()
                .setInitialDelay(delaySec.coerceAtLeast(1L), TimeUnit.SECONDS)
                .setInputData(
                    androidx.work.workDataOf(
                        KEY_MODE to MODE_BT_AUTO,
                        KEY_BT_ONLY to true,
                        KEY_ATTEMPT to attempt,
                    ),
                )
                .build()
            WorkManager.getInstance(appCtx)
                .enqueueUniqueWork(WORK_BT_AUTO, ExistingWorkPolicy.REPLACE, req)
        }

        /**
         * Immediate zero-delay BT pull triggered when the car signals `park_photo_ready` over
         * AA/HUD or the Classic BT event channel right after `D -> P` capture finishes.
         */
        fun enqueueBtParkPhotoPull(context: Context) {
            val appCtx = context.applicationContext
            if (!SentryNtfyStore.get(appCtx).current().isConfigured) return
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastBtParkPhotoEnqueuedAtMs < BT_PARK_PHOTO_DEBOUNCE_MS) return
            lastBtParkPhotoEnqueuedAtMs = nowMs
            val req = OneTimeWorkRequestBuilder<CarLogsSyncWorker>()
                .setInputData(
                    androidx.work.workDataOf(
                        KEY_MODE to MODE_BT_PARK_PHOTO,
                        KEY_BT_ONLY to true,
                        KEY_ATTEMPT to 0,
                    ),
                )
                .build()
            WorkManager.getInstance(appCtx)
                .enqueueUniqueWork(WORK_BT_PARK_PHOTO, ExistingWorkPolicy.REPLACE, req)
            Logx.d("carlogs", "Queued immediate BT HIGH park photo pull")
        }

        /**
         * Fast debounced BT-only exit sync triggered when AA projection drops while Classic BT ACL
         * is still connected — works in zero-signal underground garages before stepping out.
         */
        fun enqueueBtExitSync(context: Context) {
            val appCtx = context.applicationContext
            if (!SentryNtfyStore.get(appCtx).current().isConfigured) return
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastBtExitEnqueuedAtMs < BT_EXIT_DEBOUNCE_MS) return
            lastBtExitEnqueuedAtMs = nowMs
            val req = OneTimeWorkRequestBuilder<CarLogsSyncWorker>()
                .setInitialDelay(BT_EXIT_DELAY_SEC, TimeUnit.SECONDS)
                .setInputData(
                    androidx.work.workDataOf(
                        KEY_MODE to MODE_BT_EXIT,
                        KEY_BT_ONLY to true,
                        KEY_ATTEMPT to 0,
                    ),
                )
                .build()
            WorkManager.getInstance(appCtx)
                .enqueueUniqueWork(WORK_BT_EXIT, ExistingWorkPolicy.KEEP, req)
            Logx.d("carlogs", "Queued fast BT exit sync (+${BT_EXIT_DELAY_SEC}s)")
        }

        /**
         * Unified post-drive sync queued +15 s after car BT disconnect with `NetworkType.CONNECTED`
         * so garage exits without phone signal run automatically as soon as Wi-Fi/LTE returns.
         */
        fun enqueuePostDriveSync(context: Context) {
            val appCtx = context.applicationContext
            val req = OneTimeWorkRequestBuilder<CarLogsSyncWorker>()
                .setInitialDelay(POST_DRIVE_DELAY_SEC, TimeUnit.SECONDS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setInputData(
                    androidx.work.workDataOf(
                        KEY_MODE to MODE_POST_DRIVE,
                        KEY_BT_ONLY to false,
                        KEY_ATTEMPT to 0,
                    ),
                )
                .build()
            WorkManager.getInstance(appCtx)
                .enqueueUniqueWork(WORK_POST_DRIVE, ExistingWorkPolicy.REPLACE, req)
        }

        private suspend fun refreshBtTelemetryOnce(context: Context, topic: String): Boolean =
            withContext(Dispatchers.IO) {
                val reply = runCatching {
                    CarBtBridgeClient.requestLiveStatusWithRaw(context = context, topic = topic)
                }.getOrNull() ?: return@withContext false
                CarBridgeStore.get(context).updateLiveStatusIfNewer(
                    reply.status.copy(transport = "bt"),
                    reply.rawJson,
                )
                Logx.d("carlogs", "BT telemetry refreshed (soc=${reply.status.soc}, locked=${reply.status.locked})")
                true
            }

        /**
         * Best-effort fallback that imports missing trips from Zeekr Cloud Journey API when
         * `zeekr-shortcut-car` did not run on the head unit (e.g., remote driver cold boot).
         * Returns the number of newly added Cloud trips, or `-1` if Cloud was unavailable/errored.
         */
        suspend fun backfillFromCloudJourney(
            context: Context,
            deps: com.openzeekr.app.Deps? = null,
            days: Int = 7,
        ): Int = withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            val d = deps ?: (appCtx as? com.openzeekr.app.DepsHolder)?.deps ?: return@withContext -1
            val secrets = d.config.current()
            if (secrets.vin.isBlank() || !secrets.cloudReady) return@withContext -1
            when (val res = d.journey.trips(page = 1, pageSize = 20, days = days, attempts = 3)) {
                is com.openzeekr.app.remote.CallResult.Ok -> {
                    val added = CarLogsStore.get(appCtx).mergeCloudJourneyTrips(
                        journeyTrips = res.value.trips,
                        zones = secrets.sentryExclusionZones,
                    )
                    if (added > 0) {
                        Logx.d("carlogs", "Cloud Journey backfill imported +$added missing trips")
                    }
                    added
                }
                is com.openzeekr.app.remote.CallResult.Err -> {
                    Logx.d("carlogs", "Cloud Journey backfill skipped: ${res.message}")
                    -1
                }
            }
        }

        /**
         * Syncs incremental Trip & Charge logs: BT RFCOMM first, then `ntfy` fallback when
         * [allowNtfyFallback] is true, and finally Zeekr Cloud Journey trip backfill if the car
         * app did not reply.
         */
        suspend fun syncNow(
            context: Context,
            allowNtfyFallback: Boolean = true,
        ): SyncOutcome = withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            val ntfy = SentryNtfyStore.get(appCtx).current()
            val store = CarLogsStore.get(appCtx)
            val cur = store.current()

            if (ntfy.isConfigured) {
                val btRaw = CarBtBridgeClient.requestSyncLogs(
                    context = appCtx,
                    topic = ntfy.topic,
                    sinceTripId = cur.lastTripId,
                    sinceChargeId = cur.lastChargeId,
                    limit = 25,
                )
                if (btRaw != null) {
                    val delta = CarLogsStore.parseSyncPayloadJson(btRaw)
                    if (delta != null) {
                        val (tAdd, cAdd) = store.mergeSyncDelta(delta, transport = "bt")
                        Logx.d("carlogs", "BT sync_logs ok: +$tAdd trips, +$cAdd charges")
                        return@withContext SyncOutcome(ok = true, addedTrips = tAdd, addedCharges = cAdd, transport = "BT")
                    }
                }

                if (!allowNtfyFallback) {
                    return@withContext SyncOutcome(ok = false)
                }

                val ntfyRaw = SentryNtfyClient.requestSyncLogs(
                    serverUrl = ntfy.serverUrl,
                    topic = ntfy.topic,
                    sinceTripId = cur.lastTripId,
                    sinceChargeId = cur.lastChargeId,
                    limit = 25,
                )
                if (ntfyRaw != null) {
                    val delta = CarLogsStore.parseSyncPayloadJson(ntfyRaw)
                    if (delta != null) {
                        CarBtBridgeClient.noteTransport("ntfy")
                        val (tAdd, cAdd) = store.mergeSyncDelta(delta, transport = "ntfy")
                        Logx.d("carlogs", "ntfy sync_logs ok: +$tAdd trips, +$cAdd charges")
                        return@withContext SyncOutcome(ok = true, addedTrips = tAdd, addedCharges = cAdd, transport = "ntfy")
                    }
                }
            } else if (!allowNtfyFallback) {
                return@withContext SyncOutcome(ok = false)
            }

            // Car app unreachable (or ntfy not configured) -> fall back to Zeekr Cloud Journey trips.
            val cloudAdded = backfillFromCloudJourney(appCtx)
            if (cloudAdded >= 0) {
                return@withContext SyncOutcome(
                    ok = true,
                    addedTrips = cloudAdded,
                    addedCharges = 0,
                    transport = "Cloud",
                )
            }
            SyncOutcome(ok = false)
        }
    }
}
