package com.openzeekr.app.carbridge

import android.content.Context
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
import com.openzeekr.app.R
import com.openzeekr.app.resilience.CloudRetryPolicy
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.CarNotifier
import com.openzeekr.app.util.Logx
import java.util.concurrent.TimeUnit

/**
 * Confirmed settings sync worker (`OpenZeekr -> zeekr-shortcut-car` via `ntfy <topic>-cmd`).
 *
 * Publishes the unified versioned `cmd: "car_cfg"` payload, waits up to ~15 seconds for the car's
 * `car,cfg,ack,req_<id>,ok` reply, and updates [CarBridgeStore]:
 *  - Confirmed -> `✓ Synced` (`syncedCfgVersion = localCfgVersion`).
 *  - Unconfirmed (car asleep or parked underground) -> keeps `pendingSync = true` so the next car
 *    Bluetooth connection or incoming car `ntfy` wakeup flushes the settings automatically.
 */
class CarBridgeSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        CarNotifier.ensureChannels(applicationContext)
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.VEHICLE.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(applicationContext.getString(R.string.car_bridge_sync_triggered))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .build()
        return ForegroundInfo(NOTIF_ID_SYNC, notif)
    }

    override suspend fun doWork(): Result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runWork()
    }

    private suspend fun runWork(): Result {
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
        val sunSnap = com.openzeekr.app.autosunshade.AutoSunshadeStore.get(applicationContext).current()
        val valetSnap = com.openzeekr.app.parkgate.ValetModeStore.get(applicationContext).current().activeSession
        val secrets = (applicationContext as? com.openzeekr.app.DepsHolder)?.deps?.config?.current()
        val btSentryEnabled = com.openzeekr.app.btautosentry.BtAutoSentryStore.get(applicationContext).current().enabled
        val autoSentryEnabled = (secrets?.autoSentryOnLock == true) || btSentryEnabled
        val trustedZones = secrets?.sentryExclusionZones.orEmpty()
        val targetFp = CarBridgeStore.computeConfigFingerprint(
            sunshadeEnabled = sunSnap.enabled,
            sunriseOffsetMin = sunSnap.sunriseOffsetMin,
            sunsetOffsetMin = sunSnap.sunsetOffsetMin,
            bridge = cur,
            autoSentryEnabled = autoSentryEnabled,
            trustedZones = trustedZones,
            sunshadeSkipCoveredZones = sunSnap.skipTrustedAreas,
            coveredZoneNames = sunSnap.coveredZoneNames,
            amCloseElevDeg = sunSnap.amCloseElevDeg,
            pmOpenElevDeg = sunSnap.pmOpenElevDeg,
        )
        val reqId = SentryNtfyClient.newRequestId(nowSec)
        val payload = CarBridgeStore.buildCarConfigPayloadJson(
            reqId = reqId,
            cfgVersion = targetVersion,
            nowSec = nowSec,
            sunriseOffsetMin = sunSnap.sunriseOffsetMin,
            sunsetOffsetMin = sunSnap.sunsetOffsetMin,
            bridge = cur,
            valetActive = valetSnap != null,
            valetExpiresAtSec = if (valetSnap != null) (valetSnap.startedAtMs / 1000L) + 12L * 3600L else 0L,
            sunshadeEnabled = sunSnap.enabled,
            sunshadeLat = sunSnap.cachedLat,
            sunshadeLon = sunSnap.cachedLon,
            valetAnchorLat = valetSnap?.anchorLat,
            valetAnchorLon = valetSnap?.anchorLon,
            autoSentryEnabled = autoSentryEnabled,
            trustedZones = trustedZones,
            sunshadeSkipCoveredZones = sunSnap.skipTrustedAreas,
            coveredZoneNames = sunSnap.coveredZoneNames,
            amCloseElevDeg = sunSnap.amCloseElevDeg,
            pmOpenElevDeg = sunSnap.pmOpenElevDeg,
        )

        bridgeStore.setSyncing(true)
        try {
            val btReply = CarBtBridgeClient.sendCommand(
                context = applicationContext,
                topic = ntfyCfg.topic,
                commandJson = payload,
                readTimeoutMs = 8_000L,
            )
            if (btReply != null && btReply.ok) {
                val confirmedVer = maxOf(targetVersion, btReply.cfgVersion ?: 0L)
                val liveFp = bridgeStore.computeCurrentFingerprint(applicationContext)
                bridgeStore.recordSyncConfirmed(
                    confirmedVersion = confirmedVer,
                    syncedFingerprint = targetFp,
                    currentLiveFingerprint = liveFp,
                )
                Logx.d("carbridge", "car_cfg confirmed by car via BT (v=$confirmedVer)")
                if (force) {
                    refreshTelemetryAfterSync(ntfyCfg, preferBt = true, bridgeStore = bridgeStore)
                }
                return Result.success()
            }

            val pub = SentryNtfyClient.publishCarConfig(ntfyCfg.serverUrl, ntfyCfg.topic, payload)
            if (pub.isFailure) {
                val rawErr = pub.exceptionOrNull()?.message.orEmpty()
                val isRateLimited = rawErr.contains("429")
                val reason = CloudRetryPolicy.friendlyReason(applicationContext, rawErr)
                Logx.w("carbridge", "car_cfg publish failed: $reason")
                bridgeStore.recordSyncPending(reason, keepSyncRequested = !isRateLimited)
                if (!isRateLimited) scheduleBtFollowUpIfNeeded(isBtCatchUp, attempt)
                return Result.success()
            }

            val ack = SentryNtfyClient.awaitCfgAck(
                serverUrl = ntfyCfg.serverUrl,
                topic = ntfyCfg.topic,
                reqId = reqId,
                maxWaitMs = ACK_WAIT_MS,
            )
            if (ack != null && ack.ok) {
                CarBtBridgeClient.noteTransport("ntfy")
                val confirmedVer = maxOf(targetVersion, ack.carVersion ?: 0L)
                val liveFp = bridgeStore.computeCurrentFingerprint(applicationContext)
                bridgeStore.recordSyncConfirmed(
                    confirmedVersion = confirmedVer,
                    syncedFingerprint = targetFp,
                    currentLiveFingerprint = liveFp,
                )
                Logx.d("carbridge", "car_cfg confirmed by car (v=$confirmedVer)")
                if (force) {
                    refreshTelemetryAfterSync(ntfyCfg, preferBt = false, bridgeStore = bridgeStore)
                }
                return Result.success()
            }

            val explicitRejectionOr429 = ack != null && !ack.ok
            val errMsg = if (explicitRejectionOr429) {
                ack!!.message.ifBlank { applicationContext.getString(R.string.car_bridge_sync_car_rejected) }
            } else {
                applicationContext.getString(R.string.car_bridge_sync_waiting_car)
            }
            Logx.d("carbridge", "car_cfg not confirmed ($errMsg); keepSyncRequested=${!explicitRejectionOr429}")
            bridgeStore.recordSyncPending(errMsg, keepSyncRequested = !explicitRejectionOr429)
            if (shouldPollPassiveFallbackOnTimeout(force = force, explicitRejectionOr429 = explicitRejectionOr429)) {
                pollPassiveNtfyFallback(ntfyCfg)
            }
            if (!explicitRejectionOr429) {
                scheduleBtFollowUpIfNeeded(isBtCatchUp, attempt)
            }
            return Result.success()
        } finally {
            bridgeStore.setSyncing(false)
        }
    }

    private fun pollPassiveNtfyFallback(
        ntfyCfg: com.openzeekr.app.sentryntfy.SentryNtfyConfig,
    ) {
        val polled = runCatching {
            SentryNtfyClient.pollMessages(ntfyCfg.serverUrl, ntfyCfg.topic, "12h").getOrNull()
        }.getOrNull()
        if (!polled.isNullOrEmpty()) {
            val passive = com.openzeekr.app.sentryntfy.SentryNtfyWorker.ingestSilentCarMessages(
                applicationContext,
                polled,
            )
            if (passive.statusUpdated || passive.addedTrips > 0 || passive.addedCharges > 0) {
                Logx.d(
                    "carbridge",
                    "passive ntfy fallback after sync timeout: status=${passive.statusUpdated}(parkSnap=${passive.statusIsParkSnap}) " +
                        "+${passive.addedTrips} trips, +${passive.addedCharges} charges",
                )
            }
        }
    }

    private suspend fun refreshTelemetryAfterSync(
        ntfyCfg: com.openzeekr.app.sentryntfy.SentryNtfyConfig,
        preferBt: Boolean,
        bridgeStore: CarBridgeStore,
    ) {
        val reply = runCatching {
            if (preferBt) {
                CarBtBridgeClient.requestLiveStatusWithRaw(
                    context = applicationContext,
                    topic = ntfyCfg.topic,
                )?.let { it.copy(status = it.status.copy(transport = "bt")) }
            } else {
                SentryNtfyClient.requestLiveStatusWithRaw(
                    serverUrl = ntfyCfg.serverUrl,
                    topic = ntfyCfg.topic,
                    maxWaitMs = POST_SYNC_TELEMETRY_WAIT_MS,
                )?.let { it.copy(status = it.status.copy(transport = "ntfy")) }
            }
        }.getOrNull()
        if (reply != null) {
            bridgeStore.updateLiveStatus(reply.status, reply.rawJson)
            Logx.d("carbridge", "post-sync telemetry refreshed via ${reply.status.transport}")
        }
        val logsOutcome = runCatching {
            com.openzeekr.app.carlogs.CarLogsSyncWorker.syncNow(
                context = applicationContext,
                allowNtfyFallback = true,
            )
        }.getOrNull()
        if (logsOutcome != null && logsOutcome.ok) {
            Logx.d(
                "carbridge",
                "post-sync logs refreshed via ${logsOutcome.transport}: +${logsOutcome.addedTrips} trips, +${logsOutcome.addedCharges} charges",
            )
        }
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
        private const val NOTIF_ID_SYNC = 7209
        private const val KEY_FORCE = "force"
        private const val KEY_BT_CATCHUP = "bt_catchup"
        private const val KEY_ATTEMPT = "attempt"
        internal const val ACK_WAIT_MS = 15_000L
        private const val POST_SYNC_TELEMETRY_WAIT_MS = 8_000L
        private const val BT_INITIAL_DELAY_SEC = 8L
        private const val BT_FOLLOWUP_DELAY_SEC = 45L

        internal fun shouldUseExpeditedWork(delaySec: Long): Boolean = delaySec <= 0L

        internal fun shouldAllowOfflineBt(
            delaySec: Long,
            isBtCatchUp: Boolean,
            btLinkActive: Boolean,
        ): Boolean = btLinkActive && (shouldUseExpeditedWork(delaySec) || isBtCatchUp)

        internal fun shouldPollPassiveFallbackOnTimeout(
            force: Boolean,
            explicitRejectionOr429: Boolean,
        ): Boolean = force && !explicitRejectionOr429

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
            val expedited = shouldUseExpeditedWork(delaySec)
            val allowOfflineBt = shouldAllowOfflineBt(
                delaySec = delaySec,
                isBtCatchUp = isBtCatchUp,
                btLinkActive = CarBtBridgeClient.isCarBtLinkActive(appCtx),
            )
            val req = OneTimeWorkRequestBuilder<CarBridgeSyncWorker>()
                .apply {
                    if (!allowOfflineBt) {
                        setConstraints(
                            Constraints.Builder()
                                .setRequiredNetworkType(NetworkType.CONNECTED)
                                .build(),
                        )
                    }
                    if (expedited) {
                        setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    } else {
                        setInitialDelay(delaySec, TimeUnit.SECONDS)
                    }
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
