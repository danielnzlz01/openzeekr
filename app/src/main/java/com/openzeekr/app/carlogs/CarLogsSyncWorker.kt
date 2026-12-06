package com.openzeekr.app.carlogs

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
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
 *  - Automatically falls back to **`ntfy`** (`cmd: "sync_logs"`) when away from the car so manual
 *    syncs work remotely whenever the head unit is awake (e.g., charging or in Sentry Mode).
 */
class CarLogsSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val btOnly = inputData.getBoolean(KEY_BT_ONLY, false)
        syncNow(applicationContext, allowNtfyFallback = !btOnly)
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
        private const val KEY_BT_ONLY = "bt_only"

        /** Lightweight BT-only auto-sync triggered ~6 s after car BT ACL connect. */
        fun enqueueBtAutoSync(context: Context) {
            val appCtx = context.applicationContext
            if (!SentryNtfyStore.get(appCtx).current().isConfigured) return
            val req = OneTimeWorkRequestBuilder<CarLogsSyncWorker>()
                .setInitialDelay(6, TimeUnit.SECONDS)
                .setInputData(androidx.work.workDataOf(KEY_BT_ONLY to true))
                .build()
            WorkManager.getInstance(appCtx)
                .enqueueUniqueWork(WORK_BT_AUTO, ExistingWorkPolicy.REPLACE, req)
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
