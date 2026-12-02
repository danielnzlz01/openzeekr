package com.openzeekr.app.carbridge

import android.content.Context
import com.openzeekr.app.Deps
import com.openzeekr.app.R
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.resilience.AutomationStatusNotifier
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * High-level remote car actions backed by `zeekr-shortcut-car` over `ntfy` with seamless Zeekr
 * Cloud fallback and verified confirmation notifications:
 *  - **Close & Secure All**: closes all 4 windows, all doors & tailgate, locks central lock, and
 *    verifies readback.
 *  - **Find My Car (Flash Lights Only)**: flashes hazard + welcome lights without honking.
 */
object CarRemoteActions {

    private const val NOTIF_ID_SECURE_ALL = 7201

    data class ActionOutcome(
        val ok: Boolean,
        val summary: String,
    )

    suspend fun closeAndSecureAll(
        context: Context,
        deps: Deps,
        armSentry: Boolean = false,
        onStatus: (String) -> Unit = {},
    ): ActionOutcome {
        val appCtx = context.applicationContext
        val ntfy = SentryNtfyStore.get(appCtx).current()
        onStatus(appCtx.getString(R.string.car_action_secure_all_progress))

        if (ntfy.isConfigured) {
            val reqId = SentryNtfyClient.newRequestId()
            val pub = withContext(Dispatchers.IO) {
                SentryNtfyClient.publishSecureAll(
                    serverUrl = ntfy.serverUrl,
                    topic = ntfy.topic,
                    armSentry = armSentry,
                    reqId = reqId,
                )
            }
            if (pub.isSuccess) {
                val ack = withContext(Dispatchers.IO) {
                    SentryNtfyClient.awaitSecureAck(ntfy.serverUrl, ntfy.topic, reqId, maxWaitMs = 16_000L)
                }
                if (ack != null) {
                    if (ack.ok) {
                        val body = appCtx.getString(
                            R.string.car_action_secure_all_ok_body,
                            ack.message.ifBlank { "ECARX" },
                        )
                        AutomationStatusNotifier.postCompleted(
                            context = appCtx,
                            notificationId = NOTIF_ID_SECURE_ALL,
                            category = CarNotificationCategory.SECURITY,
                            title = appCtx.getString(R.string.car_action_secure_all_ok_title),
                            body = body,
                            silent = false,
                        )
                        deps.vehicleState.refreshAfterCommand()
                        return ActionOutcome(true, body)
                    } else {
                        val body = appCtx.getString(
                            R.string.car_action_secure_all_warn_body,
                            ack.message.ifBlank { "incomplete" },
                        )
                        AutomationStatusNotifier.postFailure(
                            context = appCtx,
                            notificationId = NOTIF_ID_SECURE_ALL,
                            category = CarNotificationCategory.SECURITY,
                            title = appCtx.getString(R.string.car_action_secure_all_warn_title),
                            body = body,
                            alertUser = true,
                        )
                        return ActionOutcome(false, body)
                    }
                }
            }
            onStatus(appCtx.getString(R.string.car_action_secure_all_cloud_fallback))
        }

        // Cloud fallback: close windows, close tailgate if open, then central lock, and verify via status()
        val steps = mutableListOf<String>()
        if (deps.control.send(Command.WINDOW_CLOSE) is CallResult.Ok) {
            steps += "windows"
            delay(1_200L)
        }
        val curSafety = deps.vehicleState.state.value?.additionalVehicleStatus?.drivingSafetyStatus
        val trunkOpen = curSafety?.trunkOpenStatus?.let { it.isNotBlank() && it != "0" } == true
        if (trunkOpen && deps.capabilities.state.value.tailgate) {
            if (deps.control.send(Command.TRUNK_LOCK) is CallResult.Ok) {
                steps += "trunk"
                delay(1_500L)
            }
        }
        val lockRes = deps.vehicleControl.send(Command.LOCK)
        if (lockRes is CallResult.Err) {
            val body = appCtx.getString(R.string.car_action_secure_all_warn_body, lockRes.message)
            AutomationStatusNotifier.postFailure(
                context = appCtx,
                notificationId = NOTIF_ID_SECURE_ALL,
                category = CarNotificationCategory.SECURITY,
                title = appCtx.getString(R.string.car_action_secure_all_warn_title),
                body = body,
                alertUser = true,
            )
            return ActionOutcome(false, body)
        }
        steps += "lock"
        delay(3_500L)
        val verify = deps.control.status()
        val verifiedSafety = (verify as? CallResult.Ok)?.value?.additionalVehicleStatus?.drivingSafetyStatus
        val lockedNow = verifiedSafety?.centralLockingStatus == "1"
        val openDoors = listOfNotNull(
            "driver".takeIf { verifiedSafety?.doorOpenStatusDriver?.let { it.isNotBlank() && it != "0" } == true },
            "passenger".takeIf { verifiedSafety?.doorOpenStatusPassenger?.let { it.isNotBlank() && it != "0" } == true },
            "rear-L".takeIf { verifiedSafety?.doorOpenStatusDriverRear?.let { it.isNotBlank() && it != "0" } == true },
            "rear-R".takeIf { verifiedSafety?.doorOpenStatusPassengerRear?.let { it.isNotBlank() && it != "0" } == true },
            "trunk".takeIf { verifiedSafety?.trunkOpenStatus?.let { it.isNotBlank() && it != "0" } == true },
        )
        deps.vehicleState.refreshAfterCommand()
        return if (openDoors.isEmpty() && (verifiedSafety == null || lockedNow)) {
            val body = appCtx.getString(
                R.string.car_action_secure_all_ok_body,
                "Cloud: ${steps.joinToString(", ")}",
            )
            AutomationStatusNotifier.postCompleted(
                context = appCtx,
                notificationId = NOTIF_ID_SECURE_ALL,
                category = CarNotificationCategory.SECURITY,
                title = appCtx.getString(R.string.car_action_secure_all_ok_title),
                body = body,
                silent = false,
            )
            ActionOutcome(true, body)
        } else {
            val reason = if (openDoors.isNotEmpty()) "open: ${openDoors.joinToString(", ")}" else "unlocked"
            val body = appCtx.getString(R.string.car_action_secure_all_warn_body, reason)
            AutomationStatusNotifier.postFailure(
                context = appCtx,
                notificationId = NOTIF_ID_SECURE_ALL,
                category = CarNotificationCategory.SECURITY,
                title = appCtx.getString(R.string.car_action_secure_all_warn_title),
                body = body,
                alertUser = true,
            )
            ActionOutcome(false, body)
        }
    }

    suspend fun findCarFlashLights(
        context: Context,
        deps: Deps,
    ): ActionOutcome {
        val appCtx = context.applicationContext
        val ntfy = SentryNtfyStore.get(appCtx).current()
        if (ntfy.isConfigured) {
            val reqId = SentryNtfyClient.newRequestId()
            val pub = withContext(Dispatchers.IO) {
                SentryNtfyClient.publishFindLights(ntfy.serverUrl, ntfy.topic, reqId)
            }
            if (pub.isSuccess) {
                val ack = withContext(Dispatchers.IO) {
                    SentryNtfyClient.awaitFindAck(ntfy.serverUrl, ntfy.topic, reqId, maxWaitMs = 5_000L)
                }
                if (ack != null && ack.ok) {
                    Logx.d("carbridge", "find_lights confirmed by car head unit")
                    return ActionOutcome(true, appCtx.getString(R.string.car_action_find_lights_ok))
                }
            }
        }
        return when (val r = deps.vehicleControl.send(Command.FLASH)) {
            is CallResult.Ok -> ActionOutcome(true, appCtx.getString(R.string.car_action_find_lights_ok))
            is CallResult.Err -> ActionOutcome(false, appCtx.getString(R.string.car_action_find_lights_err, r.message))
        }
    }
}
