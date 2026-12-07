package com.openzeekr.app.carlogs

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Incremental Trip & Charging Logs sync coordinator:
 *  - Always tries **Classic BT RFCOMM first** (zero cellular/data needed when entering the car).
 *  - Automatically retries once over BT (+35 s) if the head unit's RFCOMM socket was still waking
 *    up at initial BT connect (+8 s).
 *  - Schedules a lightweight post-drive sync (+30 s after BT disconnect, once the car finalizes
 *    the finished trip) via `ntfy` while the head unit is still awake (or as soon as phone signal
 *    returns).
 *  - Also invoked alongside live Telemetry whenever the user taps **Sync now**.
 */
class CarLogsSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val btOnly = inputData.getBoolean(KEY_BT_ONLY, false)
        val attempt = inputData.getInt(KEY_ATTEMPT, 0)
        if (btOnly && attempt > 0 && CarBtBridgeClient.isCarBtLinkActive(applicationContext)) {
            CarBtBridgeClient.resetFailureCooldown()
        }
        val outcome = syncNow(applicationContext, allowNtfyFallback = !btOnly)
        if (shouldScheduleBtRetry(btOnly = btOnly, attempt = attempt, ok = outcome.ok) &&
            CarBtBridgeClient.isCarBtLinkActive(applicationContext)
        ) {
            Logx.d("carlogs", "BT auto-sync attempt #0 missed (head unit waking?) -> retrying in ${BT_RETRY_DELAY_SEC}s")
            enqueueBtAutoSync(applicationContext, delaySec = BT_RETRY_DELAY_SEC, attempt = 1)
        }
        return Result.success()
    }

    data class SyncOutcome(
        val ok: Boolean,
        val addedTrips: Int = 0,
        val addedCharges: Int = 0,
        val transport: String = "",
    )

    companion object {
        private const val WORK_BT_AUTO = "oz_car_logs_bt_autosync"
        private const val WORK_POST_DRIVE = "oz_car_logs_post_drive"
        private const val KEY_BT_ONLY = "bt_only"
        private const val KEY_ATTEMPT = "attempt"
        private const val BT_INITIAL_DELAY_SEC = 8L
        private const val BT_RETRY_DELAY_SEC = 35L
        private const val POST_DRIVE_DELAY_SEC = 30L

        internal fun shouldScheduleBtRetry(btOnly: Boolean, attempt: Int, ok: Boolean): Boolean =
            btOnly && !ok && attempt == 0

        /** Lightweight BT-only auto-sync triggered after car BT ACL connect (with one +35 s retry). */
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
                        KEY_BT_ONLY to true,
                        KEY_ATTEMPT to attempt,
                    ),
                )
                .build()
            WorkManager.getInstance(appCtx)
                .enqueueUniqueWork(WORK_BT_AUTO, ExistingWorkPolicy.REPLACE, req)
        }

        /**
         * Post-drive incremental sync queued ~30 s after car BT disconnect (after the car's 20 s
         * park settle / screen-off trip finalization). Uses `NetworkType.CONNECTED` so if the phone
         * had no signal on exit, it pulls the finished trip as soon as connectivity returns.
         */
        fun enqueuePostDriveSync(context: Context) {
            val appCtx = context.applicationContext
            if (!SentryNtfyStore.get(appCtx).current().isConfigured) return
            val req = OneTimeWorkRequestBuilder<CarLogsSyncWorker>()
                .setInitialDelay(POST_DRIVE_DELAY_SEC, TimeUnit.SECONDS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setInputData(
                    androidx.work.workDataOf(
                        KEY_BT_ONLY to false,
                        KEY_ATTEMPT to 0,
                    ),
                )
                .build()
            WorkManager.getInstance(appCtx)
                .enqueueUniqueWork(WORK_POST_DRIVE, ExistingWorkPolicy.REPLACE, req)
        }

        /**
         * Syncs incremental Trip & Charge logs: BT RFCOMM first, then `ntfy` fallback when
         * [allowNtfyFallback] is true.
         */
        suspend fun syncNow(
            context: Context,
            allowNtfyFallback: Boolean = true,
        ): SyncOutcome = withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            val ntfy = SentryNtfyStore.get(appCtx).current()
            if (!ntfy.isConfigured) return@withContext SyncOutcome(ok = false)

            val store = CarLogsStore.get(appCtx)
            val cur = store.current()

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
            ) ?: return@withContext SyncOutcome(ok = false)

            val delta = CarLogsStore.parseSyncPayloadJson(ntfyRaw) ?: return@withContext SyncOutcome(ok = false)
            CarBtBridgeClient.noteTransport("ntfy")
            val (tAdd, cAdd) = store.mergeSyncDelta(delta, transport = "ntfy")
            Logx.d("carlogs", "ntfy sync_logs ok: +$tAdd trips, +$cAdd charges")
            SyncOutcome(ok = true, addedTrips = tAdd, addedCharges = cAdd, transport = "ntfy")
        }
    }
}
