package com.openzeekr.app.carbridge

import android.content.Context
import com.openzeekr.app.Deps
import com.openzeekr.app.R
import com.openzeekr.app.btautosentry.BtAutoSentryLocation
import com.openzeekr.app.btautosentry.SentryLockWidget
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.resilience.AutomationStatusNotifier
import com.openzeekr.app.resilience.CloudCommandChain
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.sentryntfy.SentryNtfyWorker
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * High-level remote car actions backed by `zeekr-shortcut-car` over `ntfy` with seamless Zeekr
 * Cloud fallback and verified confirmation notifications:
 *  - **Close & Secure All**: closes all 4 windows, all doors & tailgate via ECARX, executes a
 *    full exterior lock via Zeekr Cloud/BLE (so side mirrors fold, handles retract, and perimeter
 *    alarm arms), and automatically arms Sentry Mode whenever outside configured Trusted Areas.
 *  - **Find My Car (Flash Lights Only)**: flashes hazard + welcome lights without honking.
 */
object CarRemoteActions {

    private const val NOTIF_ID_SECURE_ALL = 7201

    private val _securingAll = MutableStateFlow(false)
    val securingAll: StateFlow<Boolean> = _securingAll.asStateFlow()

    private val _findingLights = MutableStateFlow(false)
    val findingLights: StateFlow<Boolean> = _findingLights.asStateFlow()

    data class ActionOutcome(
        val ok: Boolean,
        val summary: String,
    )

    private data class SentryDecision(
        val shouldArm: Boolean,
        val detailNote: String,
    )

    private suspend fun resolveSentryDecision(
        appCtx: Context,
        deps: Deps,
        explicitArmSentry: Boolean?,
    ): SentryDecision {
        if (explicitArmSentry == true) {
            return SentryDecision(true, appCtx.getString(R.string.car_action_sentry_armed_short))
        }
        if (explicitArmSentry == false) {
            return SentryDecision(false, "")
        }
        val zones = deps.config.current().sentryExclusionZones
        if (zones.isEmpty()) {
            return SentryDecision(true, appCtx.getString(R.string.car_action_sentry_armed_short))
        }
        // Prefer fresh local head-unit GPS if present, otherwise vehicle cloud GPS -> phone GPS
        val live = CarBridgeStore.get(appCtx).currentLiveStatus()
        val verdict = if (live != null && live.isFresh() && live.lat != null && live.lon != null &&
            BtAutoSentryLocation.isValidLatLng(live.lat, live.lon)
        ) {
            BtAutoSentryLocation.classifyPoint(live.lat, live.lon, zones, source = "car-live-telemetry")
        } else {
            BtAutoSentryLocation.evaluateZones(appCtx, deps.vehicleState.state.value, zones)
        }
        return when (verdict) {
            is BtAutoSentryLocation.ZoneVerdict.OutsideZones ->
                SentryDecision(true, appCtx.getString(R.string.car_action_sentry_armed_short))
            is BtAutoSentryLocation.ZoneVerdict.InsideZone ->
                SentryDecision(false, appCtx.getString(R.string.car_action_sentry_skipped_zone, verdict.zoneName))
            BtAutoSentryLocation.ZoneVerdict.LocationUnavailable ->
                SentryDecision(false, appCtx.getString(R.string.car_action_sentry_skipped_no_loc))
        }
    }

    suspend fun closeAndSecureAll(
        context: Context,
        deps: Deps,
        armSentry: Boolean? = null,
        onStatus: (String) -> Unit = {},
    ): ActionOutcome {
        if (!_securingAll.compareAndSet(false, true)) {
            return ActionOutcome(false, context.applicationContext.getString(R.string.car_action_secure_all_progress))
        }
        try {
            val appCtx = context.applicationContext
            val ntfy = SentryNtfyStore.get(appCtx).current()
            onStatus(appCtx.getString(R.string.car_action_secure_all_progress))

            val sentryDecision = resolveSentryDecision(appCtx, deps, armSentry)
            val wantSentry = sentryDecision.shouldArm

            if (ntfy.isConfigured) {
                val reqId = SentryNtfyClient.newRequestId()
                val btReply = CarBtBridgeClient.sendSecureAll(appCtx, ntfy.topic, wantSentry, reqId)
                val ack = if (btReply != null) {
                    SentryNtfyClient.ActionAckResult(ok = btReply.ok, message = btReply.message)
                } else {
                    val pub = withContext(Dispatchers.IO) {
                        SentryNtfyClient.publishSecureAll(
                            serverUrl = ntfy.serverUrl,
                            topic = ntfy.topic,
                            armSentry = wantSentry,
                            reqId = reqId,
                        )
                    }
                    if (pub.isSuccess) {
                        withContext(Dispatchers.IO) {
                            SentryNtfyClient.awaitSecureAck(ntfy.serverUrl, ntfy.topic, reqId, maxWaitMs = 16_000L)
                        }
                    } else {
                        null
                    }
                }
                if (ack != null) {
                        if (ack.ok) {
                            // Hybrid exterior lock: ECARX SETTING_FUNC_CENTRAL_LOCK is the interior lock
                            // button (does not fold mirrors or trigger full exterior lock/Sentry transition).
                            // Wait briefly for ECARX closures to settle, then serialize exterior Command.LOCK
                            // through CloudCommandChain so mirrors fold and Sentry arms cleanly!
                            delay(1_500L)
                            val exteriorLockRes = CloudCommandChain.sendSerialized(
                                label = "SECURE_ALL_EXTERIOR_LOCK",
                                minGapMs = 1_500L,
                            ) {
                                deps.vehicleControl.send(Command.LOCK)
                            }
                            if (exteriorLockRes is CallResult.Err) {
                                val reason = "exterior lock failed (${exteriorLockRes.message})"
                                val body = appCtx.getString(R.string.car_action_secure_all_warn_body, reason)
                                AutomationStatusNotifier.postFailure(
                                    context = appCtx,
                                    notificationId = NOTIF_ID_SECURE_ALL,
                                    category = CarNotificationCategory.SECURITY,
                                    title = appCtx.getString(R.string.car_action_secure_all_warn_title),
                                    body = body,
                                    alertUser = true,
                                )
                                deps.vehicleState.refreshAfterCommand()
                                return ActionOutcome(false, body)
                            }
                            if (wantSentry) {
                                SentryLockWidget.updateState(appCtx, armed = true)
                                if (ntfy.enabled && ntfy.isConfigured) {
                                    SentryNtfyWorker.startParkedWatch(appCtx)
                                }
                            }
                            val details = buildList {
                                add(ack.message.ifBlank { "ECARX" })
                                add(appCtx.getString(R.string.car_action_mirrors_locked_short))
                                if (sentryDecision.detailNote.isNotBlank()) add(sentryDecision.detailNote)
                            }.joinToString(" · ")
                            val body = appCtx.getString(R.string.car_action_secure_all_ok_body, details)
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
                onStatus(appCtx.getString(R.string.car_action_secure_all_cloud_fallback))
            }

            // Cloud fallback: serialize WINDOW_CLOSE -> TRUNK_LOCK (+ wait until closed) -> LOCK (+ wait
            // until locked) -> SENTINEL_ON through CloudCommandChain so earlier commands finish cleanly.
            val steps = mutableListOf<String>()
            if (CloudCommandChain.sendCommand(deps.control, Command.WINDOW_CLOSE, minGapMs = 2_000L) is CallResult.Ok) {
                steps += "windows"
            }
            val curSafety = deps.vehicleState.state.value?.additionalVehicleStatus?.drivingSafetyStatus
            val trunkOpen = curSafety?.trunkOpenStatus?.let { it.isNotBlank() && it != "0" } == true
            if (trunkOpen && deps.capabilities.state.value.tailgate) {
                if (CloudCommandChain.sendCommand(deps.control, Command.TRUNK_LOCK, minGapMs = 2_500L) is CallResult.Ok) {
                    steps += "trunk"
                    // Powered tailgate takes several seconds to latch before LOCK can succeed cleanly.
                    CloudCommandChain.awaitStatusCondition(
                        control = deps.control,
                        initialDelayMs = 3_000L,
                        pollIntervalMs = 3_000L,
                        maxWaitMs = 12_000L,
                    ) { bean ->
                        bean.additionalVehicleStatus?.drivingSafetyStatus?.trunkOpenStatus == "0"
                    }
                }
            }
            val lockRes = CloudCommandChain.sendSerialized(
                label = "SECURE_ALL_CLOUD_LOCK",
                minGapMs = 2_500L,
            ) {
                deps.vehicleControl.send(Command.LOCK)
            }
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

            // Wait for central lock readback to confirm before arming Sentry Mode.
            val (_, verifyBean) = CloudCommandChain.awaitStatusCondition(
                control = deps.control,
                initialDelayMs = 3_000L,
                pollIntervalMs = 3_000L,
                maxWaitMs = 10_000L,
            ) { bean ->
                bean.additionalVehicleStatus?.drivingSafetyStatus?.centralLockingStatus == "1"
            }
            val verifiedSafety = verifyBean?.additionalVehicleStatus?.drivingSafetyStatus
            val lockedNow = verifiedSafety?.centralLockingStatus == "1"
            val openDoors = listOfNotNull(
                "driver".takeIf { verifiedSafety?.doorOpenStatusDriver?.let { it.isNotBlank() && it != "0" } == true },
                "passenger".takeIf { verifiedSafety?.doorOpenStatusPassenger?.let { it.isNotBlank() && it != "0" } == true },
                "rear-L".takeIf { verifiedSafety?.doorOpenStatusDriverRear?.let { it.isNotBlank() && it != "0" } == true },
                "rear-R".takeIf { verifiedSafety?.doorOpenStatusPassengerRear?.let { it.isNotBlank() && it != "0" } == true },
                "trunk".takeIf { verifiedSafety?.trunkOpenStatus?.let { it.isNotBlank() && it != "0" } == true },
                "hood".takeIf { verifiedSafety?.engineHoodOpenStatus?.let { it.isNotBlank() && it != "0" } == true },
            )
            if (verifiedSafety != null && lockedNow && openDoors.isEmpty()) {
                if (wantSentry) {
                    if (CloudCommandChain.sendCommand(deps.control, Command.SENTINEL_ON, minGapMs = 2_500L) is CallResult.Ok) {
                        steps += appCtx.getString(R.string.car_action_sentry_armed_short)
                        SentryLockWidget.updateState(appCtx, armed = true)
                        if (ntfy.enabled && ntfy.isConfigured) {
                            SentryNtfyWorker.startParkedWatch(appCtx)
                        }
                    }
                } else if (sentryDecision.detailNote.isNotBlank()) {
                    steps += sentryDecision.detailNote
                }
                deps.vehicleState.refreshAfterCommand()
                val body = appCtx.getString(
                    R.string.car_action_secure_all_ok_body,
                    "Cloud: ${steps.joinToString(" · ")}",
                )
                AutomationStatusNotifier.postCompleted(
                    context = appCtx,
                    notificationId = NOTIF_ID_SECURE_ALL,
                    category = CarNotificationCategory.SECURITY,
                    title = appCtx.getString(R.string.car_action_secure_all_ok_title),
                    body = body,
                    silent = false,
                )
                return ActionOutcome(true, body)
            } else {
                deps.vehicleState.refreshAfterCommand()
                val reason = when {
                    verifiedSafety == null -> "lock status unverified"
                    openDoors.isNotEmpty() -> "open: ${openDoors.joinToString(", ")}"
                    else -> "unlocked"
                }
                val body = appCtx.getString(R.string.car_action_secure_all_warn_body, reason)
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
        } finally {
            _securingAll.value = false
        }
    }

    suspend fun findCarFlashLights(
        context: Context,
        deps: Deps,
    ): ActionOutcome {
        if (!_findingLights.compareAndSet(false, true)) {
            return ActionOutcome(false, context.applicationContext.getString(R.string.car_action_find_lights_progress))
        }
        try {
            val appCtx = context.applicationContext
            return when (val r = CloudCommandChain.sendSerialized("FIND_FLASH") { deps.vehicleControl.send(Command.FLASH) }) {
                is CallResult.Ok -> ActionOutcome(true, appCtx.getString(R.string.car_action_find_lights_ok))
                is CallResult.Err -> ActionOutcome(false, appCtx.getString(R.string.car_action_find_lights_err, r.message))
            }
        } finally {
            _findingLights.value = false
        }
    }

    /** Quick Car Actions that have a direct Zeekr Cloud TSP fallback when the car app isn't running. */
    fun hasCloudFallback(action: String): Boolean = when (action.trim().lowercase()) {
        "charge_port", "defrost_front", "close_doors", "smart_comfort" -> true
        else -> false
    }

    /**
     * Executes a Quick Car Action (`cmd: "car_action"`) via local Classic BT RFCOMM first,
     * falling back to `ntfy`, and finally to Zeekr Cloud TSP for supported actions when
     * `zeekr-shortcut-car` isn't running on the head unit.
     */
    suspend fun sendCarAction(
        context: Context,
        action: String,
        label: String,
    ): ActionOutcome {
        val appCtx = context.applicationContext
        val ntfy = SentryNtfyStore.get(appCtx).current()
        if (ntfy.isConfigured) {
            val reqId = SentryNtfyClient.newRequestId()
            val btReply = CarBtBridgeClient.sendCarAction(appCtx, ntfy.topic, action, reqId)
            if (btReply != null) {
                return if (btReply.ok) {
                    ActionOutcome(true, appCtx.getString(R.string.car_qa_done_fmt, label, "BT"))
                } else {
                    ActionOutcome(false, appCtx.getString(R.string.car_qa_failed_fmt, label, btReply.message.ifBlank { "error" }))
                }
            }
            val pub = withContext(Dispatchers.IO) {
                SentryNtfyClient.publishCarAction(ntfy.serverUrl, ntfy.topic, action, reqId)
            }
            if (pub.isSuccess) {
                val ack = withContext(Dispatchers.IO) {
                    SentryNtfyClient.awaitActionAck(ntfy.serverUrl, ntfy.topic, reqId, maxWaitMs = 12_000L)
                }
                if (ack != null) {
                    CarBtBridgeClient.noteTransport("ntfy")
                    return if (ack.ok) {
                        ActionOutcome(true, appCtx.getString(R.string.car_qa_done_fmt, label, "ntfy"))
                    } else {
                        ActionOutcome(false, appCtx.getString(R.string.car_qa_failed_fmt, label, ack.message.ifBlank { "error" }))
                    }
                }
            }
        }

        // Zeekr Cloud fallback when car app isn't running or ntfy isn't configured.
        val cloudOutcome = tryCloudQuickActionFallback(appCtx, action, label)
        if (cloudOutcome != null) return cloudOutcome

        return if (!ntfy.isConfigured) {
            ActionOutcome(false, appCtx.getString(R.string.car_bridge_sync_not_configured))
        } else {
            ActionOutcome(false, appCtx.getString(R.string.car_qa_offline))
        }
    }

    private suspend fun tryCloudQuickActionFallback(
        appCtx: Context,
        action: String,
        label: String,
    ): ActionOutcome? {
        if (!hasCloudFallback(action)) return null
        val deps = (appCtx as? com.openzeekr.app.DepsHolder)?.deps ?: return null
        if (!deps.config.current().cloudReady) return null

        val res: CallResult<*> = when (action.trim().lowercase()) {
            "charge_port" -> {
                val status = deps.vehicleState.state.value ?: (deps.control.status() as? CallResult.Ok)?.value
                val isOpen = status?.additionalVehicleStatus?.electricVehicleStatus?.chargePortOpen == true
                val cmd = if (isOpen) Command.CHARGE_LID_CLOSE else Command.CHARGE_LID_OPEN
                CloudCommandChain.sendCommand(deps.control, cmd)
            }
            "defrost_front" -> {
                val status = deps.vehicleState.state.value ?: (deps.control.status() as? CallResult.Ok)?.value
                val rawDefrost = status?.additionalVehicleStatus?.climateStatus?.defrost?.trim()
                val isOn = rawDefrost == "1" || rawDefrost.equals("true", ignoreCase = true)
                val cmd = if (isOn) Command.DEFROST_OFF else Command.DEFROST_ON
                CloudCommandChain.sendCommand(deps.control, cmd)
            }
            "close_doors" -> {
                CloudCommandChain.sendCommand(deps.control, Command.WINDOW_CLOSE, minGapMs = 1_500L)
                val safety = deps.vehicleState.state.value?.additionalVehicleStatus?.drivingSafetyStatus
                val trunkOpen = safety?.trunkOpenStatus?.let { it.isNotBlank() && it != "0" } == true
                if (trunkOpen && deps.capabilities.state.value.tailgate) {
                    CloudCommandChain.sendCommand(deps.control, Command.TRUNK_LOCK, minGapMs = 2_000L)
                }
                CloudCommandChain.sendSerialized("QA_CLOSE_DOORS_LOCK", minGapMs = 2_000L) {
                    deps.vehicleControl.send(Command.LOCK)
                }
            }
            "smart_comfort" -> {
                val targetTemp = com.openzeekr.app.smartclimate.SmartClimateStore.get(appCtx).current().targetTempC
                val tempStr = String.format(java.util.Locale.US, "%.1f", targetTemp)
                CloudCommandChain.sendCommand(
                    deps.control,
                    Command.CLIMATE_ZAF,
                    listOf(
                        com.openzeekr.app.net.model.ServiceParameter("AC", "true"),
                        com.openzeekr.app.net.model.ServiceParameter("AC.temp", tempStr),
                        com.openzeekr.app.net.model.ServiceParameter("AC.duration", "15"),
                    ),
                )
            }
            else -> return null
        }

        return when (res) {
            is CallResult.Ok -> {
                deps.vehicleState.refreshAfterCommand()
                ActionOutcome(true, appCtx.getString(R.string.car_qa_done_fmt, label, "Cloud"))
            }
            is CallResult.Err -> {
                ActionOutcome(false, appCtx.getString(R.string.car_qa_failed_fmt, label, res.message))
            }
        }
    }
}
