package com.openzeekr.app.carbridge

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.openzeekr.app.R
import com.openzeekr.app.resilience.CloudRetryPolicy
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.util.Logx
import java.util.concurrent.TimeUnit

/**
 * Confirmed settings sync worker (`OpenZeekr -> zeekr-shortcut-car` via `ntfy <topic>-cmd`).
 *
 * Publishes the unified versioned `cmd: "car_cfg"` payload, waits up to ~8 seconds for the car's
 * `car,cfg,ack,req_<id>,ok` reply, and updates [CarBridgeStore]:
 *  - Confirmed -> `✓ Synced` (`syncedCfgVersion = localCfgVersion`).
 *  - Unconfirmed (car asleep or parked underground) -> keeps `pendingSync = true` so the next car
 *    Bluetooth connection or incoming car `ntfy` wakeup flushes the settings automatically.
 */
class CarBridgeSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val ntfyCfg = SentryNtfyStore.get(applicationContext).current()
        if (!ntfyCfg.isConfigured) {
            return Result.success()
        }

        val bridgeStore = CarBridgeStore.get(applicationContext)
        val cur = bridgeStore.current()
        val force = inputData.getBoolean(KEY_FORCE, false)
        val isBtCatchUp = inputData.getBoolean(KEY_BT_CATCHUP, false)
        val attempt = inputData.getInt(KEY_ATTEMPT, 0)

        if (!force && !cur.syncRequested) {
            return Result.success()
        }

        val nowSec = System.currentTimeMillis() / 1000L
        val targetVersion = if (cur.localCfgVersion > 0L) cur.localCfgVersion else nowSec.coerceAtLeast(1L)
        val targetFp = bridgeStore.computeCurrentFingerprint(applicationContext, cur)
        val reqId = SentryNtfyClient.newRequestId(nowSec)
        val payload = bridgeStore.buildCarConfigPayloadJson(applicationContext, reqId = reqId, nowSec = nowSec)

        bridgeStore.setSyncing(true)
        val pub = SentryNtfyClient.publishCarConfig(ntfyCfg.serverUrl, ntfyCfg.topic, payload)
        if (pub.isFailure) {
            val reason = CloudRetryPolicy.friendlyReason(applicationContext, pub.exceptionOrNull()?.message)
            Logx.w("carbridge", "car_cfg publish failed: $reason")
            bridgeStore.recordSyncPending(reason)
            scheduleBtFollowUpIfNeeded(isBtCatchUp, attempt)
            return Result.success()
        }

        val ack = SentryNtfyClient.awaitCfgAck(
            serverUrl = ntfyCfg.serverUrl,
            topic = ntfyCfg.topic,
            reqId = reqId,
            maxWaitMs = ACK_WAIT_MS,
        )
        if (ack != null && ack.ok) {
            val confirmedVer = maxOf(targetVersion, ack.carVersion ?: 0L)
            bridgeStore.recordSyncConfirmed(confirmedVer, syncedFingerprint = targetFp)
            Logx.d("carbridge", "car_cfg confirmed by car (v=$confirmedVer)")
            return Result.success()
        }

        val errMsg = if (ack != null && !ack.ok) {
            ack.message.ifBlank { applicationContext.getString(R.string.car_bridge_sync_car_rejected) }
        } else {
            applicationContext.getString(R.string.car_bridge_sync_waiting_car)
        }
        Logx.d("carbridge", "car_cfg not confirmed yet ($errMsg); keeping syncRequested=true")
        bridgeStore.recordSyncPending(errMsg)
        scheduleBtFollowUpIfNeeded(isBtCatchUp, attempt)
        return Result.success()
    }

    private fun scheduleBtFollowUpIfNeeded(isBtCatchUp: Boolean, attempt: Int) {
        if (isBtCatchUp && attempt == 0 && CarBridgeStore.get(applicationContext).current().syncRequested) {
            enqueue(
                context = applicationContext,
                delaySec = BT_FOLLOWUP_DELAY_SEC,
                force = false,
                isBtCatchUp = true,
                attempt = 1,
            )
        }
    }

    companion object {
        private const val WORK_NAME = "openzeekr_car_bridge_sync"
        private const val KEY_FORCE = "force"
        private const val KEY_BT_CATCHUP = "bt_catchup"
        private const val KEY_ATTEMPT = "attempt"
        private const val ACK_WAIT_MS = 8_000L
        private const val BT_INITIAL_DELAY_SEC = 8L
        private const val BT_FOLLOWUP_DELAY_SEC = 45L

        /** Immediately pushes the current config to the car and awaits `car,cfg,ack`. */
        fun syncNow(context: Context, force: Boolean = true) {
            enqueue(context, delaySec = 0L, force = force, isBtCatchUp = false, attempt = 0)
        }

        /**
         * Called on car Bluetooth connect: only flushes if the user explicitly tapped `Sync now`
         * (or triggered a live Valet session) while the car was asleep/offline.
         */
        fun enqueueBtCatchUpIfPending(context: Context) {
            val appCtx = context.applicationContext
            if (!SentryNtfyStore.get(appCtx).current().isConfigured) return
            if (!CarBridgeStore.get(appCtx).current().syncRequested) return
            Logx.d("carbridge", "BT connected with queued car_cfg sync -> scheduling catch-up in ${BT_INITIAL_DELAY_SEC}s")
            enqueue(appCtx, delaySec = BT_INITIAL_DELAY_SEC, force = false, isBtCatchUp = true, attempt = 0)
        }

        /** Called whenever any live message arrives from the car over `ntfy` while a manual sync is waiting. */
        fun flushIfPendingOnCarAwake(context: Context) {
            val appCtx = context.applicationContext
            if (!SentryNtfyStore.get(appCtx).current().isConfigured) return
            if (!CarBridgeStore.get(appCtx).current().syncRequested) return
            Logx.d("carbridge", "Car awake on ntfy with queued car_cfg sync -> flushing now")
            enqueue(appCtx, delaySec = 0L, force = false, isBtCatchUp = false, attempt = 0)
        }

        private fun enqueue(
            context: Context,
            delaySec: Long,
            force: Boolean,
            isBtCatchUp: Boolean,
            attempt: Int,
        ) {
            val appCtx = context.applicationContext
            val req = OneTimeWorkRequestBuilder<CarBridgeSyncWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .apply {
                    if (delaySec > 0L) setInitialDelay(delaySec, TimeUnit.SECONDS)
                }
                .setInputData(
                    workDataOf(
                        KEY_FORCE to force,
                        KEY_BT_CATCHUP to isBtCatchUp,
                        KEY_ATTEMPT to attempt,
                    ),
                )
                .build()
            WorkManager.getInstance(appCtx)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, req)
        }
    }
}
