package com.openzeekr.app.remote

import com.openzeekr.app.net.model.InboxMessage
import com.openzeekr.app.net.model.RemoteControlResponse
import com.openzeekr.app.net.model.ServiceParameter
import com.openzeekr.app.net.model.VehicleStatusBean
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * End-to-end execution tracker for cloud vehicle commands (Plan v3 Part A).
 *
 * Zeekr's `/ms-remote-control` HTTP 200 only proves the cloud *accepted* the request — NOT that
 * the car executed it. Real proof is Zeekr's own operation record ("Registro de operaciones: …" /
 * "Operation record: …") arriving via FCM push or the Vehicle inbox, or an authoritative state
 * readback (`vstdModeState` for Sentry).
 *
 * Also captures a `before -> after` telemetry snapshot (`speed`, `EPB`, `engineStatus`,
 * `usageMode`, `carMode`, `lock`, `updateTime` age, `btConnected`) so mid-flight Park -> Drive
 * transitions, moving refusals, back-to-back busy commands, and offline cars are pinpointed both
 * in the failure notification and in `Logx` (Settings -> Share debug log).
 */
class CommandExecutionTracker(
    private val control: RemoteControlRepository,
    private val inbox: InboxRepository,
    private val vehicleState: VehicleStatusHolder,
    private val scope: CoroutineScope,
    var isBtConnectedProvider: () -> Boolean? = { null },
    var onUnconfirmedUiTimeout: ((Command, String) -> Unit)? = null,
) {

    enum class TargetGroup {
        SUNSHADE,
        SUNROOF,
        WINDOWS,
        CLIMATE,
        DEFROST,
        CABIN_VENT,
        SENTRY,
    }

    enum class ActionPolarity {
        OPEN_OR_ON,
        CLOSE_OR_OFF,
        VENT,
    }

    data class TelemetrySnapshot(
        val capturedAtMs: Long,
        val statusUpdateTimeMs: Long? = null,
        val speedKmh: Int? = null,
        val epbStatus: String? = null,
        val engineStatus: String? = null,
        val usageMode: String? = null,
        val carMode: String? = null,
        val centralLockStatus: String? = null,
        val btConnected: Boolean? = null,
    ) {
        val statusAgeSec: Long?
            get() = statusUpdateTimeMs?.takeIf { it > 0L }?.let { ((capturedAtMs - it) / 1000L).coerceAtLeast(0L) }

        val isFreshForTransition: Boolean
            get() = statusUpdateTimeMs != null && (statusAgeSec ?: Long.MAX_VALUE) < FRESH_BEFORE_MAX_SEC

        val isMoving: Boolean
            get() = (speedKmh ?: 0) > 0

        val isEpbEngaged: Boolean?
            get() = when (epbStatus?.trim()) {
                "1", "engaged", "closed", "true" -> true
                "0", "released", "open", "false" -> false
                else -> null
            }

        val isEngineOn: Boolean
            get() = engineStatus?.trim()?.let {
                it.isNotEmpty() && !it.equals("engine-off", ignoreCase = true) && it != "0"
            } ?: false

        val isDrivingUsage: Boolean
            get() = usageMode?.trim()?.equals("DRIVING", ignoreCase = true) == true

        fun toLogString(): String =
            "speed=${speedKmh ?: "?"},epb=${epbStatus ?: "?"},eng=${engineStatus ?: "?"}," +
                "usage=${usageMode ?: "?"},mode=${carMode ?: "?"},lock=${centralLockStatus ?: "?"}," +
                "age=${statusAgeSec?.let { "${it}s" } ?: "?"},bt=${btConnected ?: "?"}"

        fun toCompactHumanSummary(): String {
            val parts = ArrayList<String>(4)
            when (isEpbEngaged) {
                true -> parts += "EPB on (Park)"
                false -> parts += "EPB off (Drive)"
                null -> {}
            }
            parts += "${speedKmh ?: 0} km/h"
            parts += if (isEngineOn || isDrivingUsage) "car on" else "engine-off"
            when (centralLockStatus) {
                "1" -> parts += "locked"
                "0" -> parts += "unlocked"
            }
            return parts.joinToString(" · ")
        }
    }

    sealed interface TrackState {
        val command: Command
        val trigger: String

        data class WaitingForCar(
            override val command: Command,
            override val trigger: String,
            val operationId: String?,
            val sentAtMs: Long,
        ) : TrackState

        data class Confirmed(
            override val command: Command,
            override val trigger: String,
            val latencyMs: Long,
            val source: String,
        ) : TrackState

        data class Failed(
            override val command: Command,
            override val trigger: String,
            val reason: String,
            val timedOutWaitingForCar: Boolean,
        ) : TrackState
    }

    sealed interface ExecutionOutcome {
        data class Confirmed(val response: RemoteControlResponse, val latencyMs: Long, val source: String) : ExecutionOutcome
        data class Failed(
            val reason: String,
            val timedOutWaitingForCar: Boolean,
            val isTransient: Boolean,
        ) : ExecutionOutcome
    }

    private class PendingEntry(
        val group: TargetGroup,
        val command: Command,
        val polarity: ActionPolarity,
        val trigger: String,
        @Volatile var operationId: String?,
        val sentAtMs: Long,
        val gapFromPrevMs: Long?,
        val before: TelemetrySnapshot,
        val confirmedSignal: CompletableDeferred<String> = CompletableDeferred(),
    )

    private data class ConfirmedRecord(
        val group: TargetGroup,
        val polarity: ActionPolarity,
        val operationId: String?,
        val sentAtMs: Long,
        val confirmedAtMs: Long,
    )

    private val inFlight = ConcurrentHashMap<TargetGroup, PendingEntry>()
    private val lastCommandSentAtMs = ConcurrentHashMap<TargetGroup, Long>()
    private val recentlyConfirmed = CopyOnWriteArrayList<ConfirmedRecord>()
    private val reserveLock = Any()

    private val _states = MutableStateFlow<Map<TargetGroup, TrackState>>(emptyMap())
    val states: StateFlow<Map<TargetGroup, TrackState>> = _states.asStateFlow()

    fun stateFor(group: TargetGroup): TrackState? = _states.value[group]

    fun isGroupBusy(group: TargetGroup): Boolean = inFlight.containsKey(group)

    /**
     * Atomically reserves [group] before `control.send()` so rapid double-taps can't slip past
     * and ultra-fast FCM confirmations arriving before HTTP unwind still match.
     * Allows newer `CLIMATE_ZAF` temperature adjustments to supersede an in-flight climate setpoint.
     */
    private fun tryReserveSlot(
        group: TargetGroup,
        cmd: Command,
        polarity: ActionPolarity,
        trigger: String,
        nowMs: Long,
        beforeSnap: TelemetrySnapshot,
    ): Pair<PendingEntry?, PendingEntry?> = synchronized(reserveLock) {
        val existing = inFlight[group]
        val isActive = existing != null && (nowMs - existing.sentAtMs) < CONFIRM_TIMEOUT_MS
        val canSupersede = isActive &&
            group == TargetGroup.CLIMATE &&
            cmd == Command.CLIMATE_ZAF &&
            (existing?.command == Command.CLIMATE_ZAF || existing?.command == Command.AC_ON)
        if (isActive && !canSupersede) {
            return@synchronized null to existing
        }
        val prevAt = lastCommandSentAtMs.put(group, nowMs)
        val gapMs = prevAt?.let { (nowMs - it).coerceAtLeast(0L) }
        val entry = PendingEntry(
            group = group,
            command = cmd,
            polarity = polarity,
            trigger = trigger,
            operationId = null,
            sentAtMs = nowMs,
            gapFromPrevMs = gapMs,
            before = beforeSnap,
        )
        inFlight[group] = entry
        if (canSupersede) {
            existing?.confirmedSignal?.complete("superseded")
        }
        entry to null
    }

    /**
     * Dispatches [cmd] from an interactive UI screen:
     *  1. Blocks overlapping commands on the same [TargetGroup] while waiting for car confirmation.
     *  2. Emits [TrackState.WaitingForCar] immediately after cloud HTTP 200 ("Sent… waiting for car").
     *  3. Monitors real-time FCM pushes AND polls the Vehicle inbox at +15s, +30s, +60s, +90s in the
     *     background, calling [onSettled] when confirmed or timed out.
     */
    suspend fun sendFromUi(
        cmd: Command,
        extraParams: List<ServiceParameter> = emptyList(),
        trigger: String = "manual",
        onWaitingForCar: (() -> Unit)? = null,
        onSettled: ((ExecutionOutcome) -> Unit)? = null,
    ): CallResult<RemoteControlResponse> {
        val group = targetGroupOf(cmd, extraParams)
            ?: return control.send(cmd, extraParams)

        val nowMs = System.currentTimeMillis()
        val beforeSnap = captureCurrentSnapshot(nowMs)
        val polarity = polarityOf(cmd, extraParams)
        val (entry, blocking) = tryReserveSlot(group, cmd, polarity, trigger, nowMs, beforeSnap)
        if (entry == null) {
            val active = blocking!!
            val waitSec = ((nowMs - active.sentAtMs) / 1000L).coerceAtLeast(1L)
            val msg = "Another command still in progress (${active.command.title}, ${waitSec}s ago)"
            Logx.w("cmdtrace", "cmd=${cmd.name} trigger=$trigger BLOCKED_BUSY active=${active.command.name} elapsed=${nowMs - active.sentAtMs}ms")
            // Do NOT overwrite active WaitingForCar state!
            return CallResult.Err(msg)
        }

        val sendRes = try {
            control.send(cmd, extraParams)
        } catch (t: Throwable) {
            inFlight.remove(group, entry)
            throw t
        }
        if (sendRes is CallResult.Err) {
            inFlight.remove(group, entry)
            Logx.w(
                "cmdtrace",
                "cmd=${cmd.name} trigger=$trigger outcome=SEND_ERR err=\"${sendRes.message}\" " +
                    "gapPrevMs=${entry.gapFromPrevMs ?: -1} before=[${beforeSnap.toLogString()}]",
            )
            publishState(group, TrackState.Failed(cmd, trigger, sendRes.message, timedOutWaitingForCar = false))
            return sendRes
        }

        val resp = (sendRes as CallResult.Ok).value
        entry.operationId = resp.operationId
        publishState(group, TrackState.WaitingForCar(cmd, trigger, resp.operationId, entry.sentAtMs))
        onWaitingForCar?.invoke()

        Logx.d(
            "cmdtrace",
            "cmd=${cmd.name} trigger=$trigger opId=${resp.operationId ?: "none"} SENT_WAITING " +
                "gapPrevMs=${entry.gapFromPrevMs ?: -1} before=[${beforeSnap.toLogString()}]",
        )

        scope.launch {
            val outcome = awaitPendingEntry(entry, resp)
            onSettled?.invoke(outcome)
            if (outcome is ExecutionOutcome.Failed && outcome.timedOutWaitingForCar) {
                onUnconfirmedUiTimeout?.invoke(cmd, outcome.reason)
            }
        }
        return sendRes
    }

    /**
     * Dispatches [cmd] from a background automation worker and suspends up to 90 s until the car
     * confirms execution (via FCM push, Vehicle inbox at +15/+30/+60/+90s, or state readback).
     * Unconfirmed commands return [ExecutionOutcome.Failed] so automation retries & failure
     * notifications actually fire.
     */
    suspend fun sendAndAwaitConfirmation(
        cmd: Command,
        extraParams: List<ServiceParameter> = emptyList(),
        trigger: String,
    ): ExecutionOutcome {
        val group = targetGroupOf(cmd, extraParams)
        if (group == null) {
            return when (val r = control.send(cmd, extraParams)) {
                is CallResult.Ok -> ExecutionOutcome.Confirmed(r.value, 0L, "accepted")
                is CallResult.Err -> ExecutionOutcome.Failed(r.message, timedOutWaitingForCar = false, isTransient = true)
            }
        }

        val nowMs = System.currentTimeMillis()
        val beforeSnap = captureCurrentSnapshot(nowMs)
        val polarity = polarityOf(cmd, extraParams)
        val (entry, blocking) = tryReserveSlot(group, cmd, polarity, trigger, nowMs, beforeSnap)
        if (entry == null) {
            val active = blocking!!
            val msg = "Another command still in progress (${active.command.title})"
            Logx.w("cmdtrace", "cmd=${cmd.name} trigger=$trigger BLOCKED_BUSY active=${active.command.name}")
            return ExecutionOutcome.Failed(msg, timedOutWaitingForCar = false, isTransient = true)
        }

        val sendRes = try {
            control.send(cmd, extraParams)
        } catch (t: Throwable) {
            inFlight.remove(group, entry)
            throw t
        }
        if (sendRes is CallResult.Err) {
            inFlight.remove(group, entry)
            Logx.w(
                "cmdtrace",
                "cmd=${cmd.name} trigger=$trigger outcome=SEND_ERR err=\"${sendRes.message}\" " +
                    "gapPrevMs=${entry.gapFromPrevMs ?: -1} before=[${beforeSnap.toLogString()}]",
            )
            publishState(group, TrackState.Failed(cmd, trigger, sendRes.message, timedOutWaitingForCar = false))
            return ExecutionOutcome.Failed(sendRes.message, timedOutWaitingForCar = false, isTransient = true)
        }

        val resp = (sendRes as CallResult.Ok).value
        entry.operationId = resp.operationId
        publishState(group, TrackState.WaitingForCar(cmd, trigger, resp.operationId, entry.sentAtMs))
        Logx.d(
            "cmdtrace",
            "cmd=${cmd.name} trigger=$trigger opId=${resp.operationId ?: "none"} SENT_WAITING " +
                "gapPrevMs=${entry.gapFromPrevMs ?: -1} before=[${beforeSnap.toLogString()}]",
        )
        return awaitPendingEntry(entry, resp)
    }

    /**
     * Called by `ZeekrFcmService` on EVERY incoming push (including silent `deliverRemoteControlPush`
     * data messages) and by `ProximityService` on polled inbox messages.
     *
     * @return `true` if this message matched an in-flight or recently confirmed command initiated by
     *         OpenZeekr — callers should suppress posting a duplicate raw notification!
     */
    fun onIncomingMessage(
        msg: InboxMessage,
        rawData: Map<String, String> = emptyMap(),
        deepLinkQuery: Map<String, String> = emptyMap(),
    ): Boolean {
        for ((group, entry) in inFlight) {
            if (matchesOperationRecord(
                    group = group,
                    polarity = entry.polarity,
                    expectedOpId = entry.operationId,
                    sentAtMs = entry.sentAtMs,
                    msg = msg,
                    rawData = rawData,
                    deepLinkQuery = deepLinkQuery,
                )
            ) {
                entry.confirmedSignal.complete("fcm_or_inbox")
                return true
            }
        }
        // Suppress duplicate raw banners arriving later via ProximityService 5-min inbox poll or late FCM
        val nowMs = System.currentTimeMillis()
        recentlyConfirmed.removeAll { (nowMs - it.confirmedAtMs) > RECENTLY_CONFIRMED_TTL_MS }
        for (rec in recentlyConfirmed) {
            if (matchesOperationRecord(
                    group = rec.group,
                    polarity = rec.polarity,
                    expectedOpId = rec.operationId,
                    sentAtMs = rec.sentAtMs,
                    msg = msg,
                    rawData = rawData,
                    deepLinkQuery = deepLinkQuery,
                )
            ) {
                return true
            }
        }
        return false
    }

    private suspend fun awaitPendingEntry(
        entry: PendingEntry,
        resp: RemoteControlResponse,
    ): ExecutionOutcome {
        val pollJob = scope.launch {
            var prevSec = 0
            for (offsetSec in INBOX_POLL_OFFSETS_SEC) {
                val waitSec = (offsetSec - prevSec).coerceAtLeast(1)
                prevSec = offsetSec
                delay(waitSec * 1_000L)
                if (entry.confirmedSignal.isCompleted) return@launch

                // 1. Poll Vehicle inbox for matching "Registro de operaciones" record
                when (val r = inbox.messages(pageSize = 10)) {
                    is CallResult.Ok -> {
                        val hit = r.value.firstOrNull { m ->
                            matchesOperationRecord(
                                group = entry.group,
                                polarity = entry.polarity,
                                expectedOpId = entry.operationId,
                                sentAtMs = entry.sentAtMs,
                                msg = m,
                            )
                        }
                        if (hit != null) {
                            entry.confirmedSignal.complete("inbox_poll_+${offsetSec}s")
                            return@launch
                        }
                    }
                    is CallResult.Err -> {}
                }

                // 2. For Sentry (RSM), `vstdModeState` is an authoritative car-side readback too
                if (entry.group == TargetGroup.SENTRY) {
                    when (val cs = control.controlState()) {
                        is CallResult.Ok -> {
                            val armed = cs.value["vstdModeState"] == "1"
                            val wantArmed = entry.polarity == ActionPolarity.OPEN_OR_ON
                            if (armed == wantArmed) {
                                entry.confirmedSignal.complete("vstdModeState_+${offsetSec}s")
                                return@launch
                            }
                        }
                        is CallResult.Err -> {}
                    }
                }
            }
        }

        val confirmedSource = withTimeoutOrNull(CONFIRM_TIMEOUT_MS) {
            entry.confirmedSignal.await()
        }
        pollJob.cancel()
        inFlight.remove(entry.group, entry)

        val endMs = System.currentTimeMillis()
        if (confirmedSource != null) {
            val latencyMs = (endMs - entry.sentAtMs).coerceAtLeast(0L)
            recentlyConfirmed.add(
                ConfirmedRecord(
                    group = entry.group,
                    polarity = entry.polarity,
                    operationId = entry.operationId,
                    sentAtMs = entry.sentAtMs,
                    confirmedAtMs = endMs,
                ),
            )
            if (confirmedSource != "superseded") {
                Logx.d(
                    "cmdtrace",
                    "cmd=${entry.command.name} trigger=${entry.trigger} opId=${entry.operationId ?: "none"} " +
                        "outcome=CONFIRMED(${latencyMs}ms via $confirmedSource) before=[${entry.before.toLogString()}]",
                )
                publishState(entry.group, TrackState.Confirmed(entry.command, entry.trigger, latencyMs, confirmedSource))
                vehicleState.refreshAfterCommand()
            }
            return ExecutionOutcome.Confirmed(resp, latencyMs, confirmedSource)
        }

        // 90 s timeout -> take fresh AFTER telemetry snapshot so we catch P->D / 0->moving transitions!
        val afterBean = (control.status() as? CallResult.Ok)?.value
        val afterSnap = afterBean?.let { snapshotFromBean(it, System.currentTimeMillis(), isBtConnectedProvider()) }
        val diagnosis = diagnoseTimeoutFailure(entry.before, afterSnap)

        Logx.w(
            "cmdtrace",
            "cmd=${entry.command.name} trigger=${entry.trigger} opId=${entry.operationId ?: "none"} " +
                "outcome=TIMEOUT(${endMs - entry.sentAtMs}ms) reason=\"${diagnosis.reason}\" " +
                "gapPrevMs=${entry.gapFromPrevMs ?: -1} " +
                "before=[${entry.before.toLogString()}] after=[${afterSnap?.toLogString() ?: "unreachable"}]",
        )
        publishState(
            entry.group,
            TrackState.Failed(entry.command, entry.trigger, diagnosis.reason, timedOutWaitingForCar = true),
        )
        return ExecutionOutcome.Failed(
            reason = diagnosis.reason,
            timedOutWaitingForCar = true,
            isTransient = diagnosis.isTransient,
        )
    }

    private fun captureCurrentSnapshot(nowMs: Long): TelemetrySnapshot {
        val cached = vehicleState.state.value
        return if (cached != null) {
            snapshotFromBean(cached, nowMs, isBtConnectedProvider())
        } else {
            TelemetrySnapshot(capturedAtMs = nowMs, btConnected = isBtConnectedProvider())
        }
    }

    private fun publishState(group: TargetGroup, state: TrackState) {
        _states.update { it + (group to state) }
    }

    data class TimeoutDiagnosis(
        val reason: String,
        val isTransient: Boolean,
    )

    companion object {
        const val CONFIRM_TIMEOUT_MS = 92_000L
        val INBOX_POLL_OFFSETS_SEC = intArrayOf(15, 30, 60, 90)
        private const val CLOCK_SKEW_GRACE_MS = 15_000L
        private const val STALE_STATUS_SEC = 10 * 60L // 10 minutes
        private const val FRESH_BEFORE_MAX_SEC = 120L // 2 minutes
        private const val RECENTLY_CONFIRMED_TTL_MS = 10 * 60_000L // 10 minutes (covers 5-min inbox poll)
        private val json = Json { ignoreUnknownKeys = true }

        fun snapshotFromBean(
            bean: VehicleStatusBean,
            capturedAtMs: Long,
            btConnected: Boolean? = null,
        ): TelemetrySnapshot {
            val basic = bean.basicVehicleStatus
            val safety = bean.additionalVehicleStatus?.drivingSafetyStatus
            return TelemetrySnapshot(
                capturedAtMs = capturedAtMs,
                statusUpdateTimeMs = bean.updateTime,
                speedKmh = basic?.speed,
                epbStatus = safety?.electricParkBrakeStatus,
                engineStatus = basic?.engineStatus,
                usageMode = basic?.usageMode,
                carMode = basic?.carMode,
                centralLockStatus = safety?.centralLockingStatus,
                btConnected = btConnected,
            )
        }

        fun targetGroupOf(cmd: Command, extraParams: List<ServiceParameter> = emptyList()): TargetGroup? = when (cmd) {
            Command.SUNSHADE_OPEN, Command.SUNSHADE_CLOSE -> TargetGroup.SUNSHADE
            Command.SUNROOF_OPEN, Command.SUNROOF_CLOSE -> TargetGroup.SUNROOF
            Command.WINDOW_OPEN, Command.WINDOW_CLOSE, Command.WINDOW_VENT -> TargetGroup.WINDOWS
            Command.AC_ON, Command.AC_OFF -> TargetGroup.CLIMATE
            Command.DEFROST_ON, Command.DEFROST_OFF -> TargetGroup.DEFROST
            Command.CABIN_ON, Command.CABIN_OFF -> TargetGroup.CABIN_VENT
            Command.CLIMATE_ZAF -> {
                val hasAc = extraParams.any { it.key.equals("AC", ignoreCase = true) }
                if (hasAc) TargetGroup.CLIMATE else null
            }
            Command.SENTINEL_ON, Command.SENTINEL_OFF -> TargetGroup.SENTRY
            else -> null
        }

        fun polarityOf(cmd: Command, extraParams: List<ServiceParameter> = emptyList()): ActionPolarity = when (cmd) {
            Command.WINDOW_VENT -> ActionPolarity.VENT
            Command.SUNSHADE_OPEN, Command.SUNROOF_OPEN, Command.WINDOW_OPEN,
            Command.AC_ON, Command.CABIN_ON, Command.DEFROST_ON, Command.SENTINEL_ON -> ActionPolarity.OPEN_OR_ON
            Command.CLIMATE_ZAF -> {
                val acFalse = extraParams.any { it.key.equals("AC", ignoreCase = true) && it.value.equals("false", ignoreCase = true) }
                if (acFalse) ActionPolarity.CLOSE_OR_OFF else ActionPolarity.OPEN_OR_ON
            }
            else -> ActionPolarity.CLOSE_OR_OFF
        }

        /**
         * Pure diagnostic classifier comparing `before` (at send) and `after` (at 90 s timeout)
         * to pinpoint mid-flight Park -> Drive transitions, moving refusals, stale/offline cars,
         * or stationary powered-on states.
         */
        fun diagnoseTimeoutFailure(
            before: TelemetrySnapshot,
            after: TelemetrySnapshot?,
        ): TimeoutDiagnosis {
            // 1. Mid-flight transition checks (only when `before` came from fresh telemetry, not a stale/empty cache):
            if (after != null && before.isFreshForTransition) {
                if (!before.isMoving && after.isMoving) {
                    return TimeoutDiagnosis(
                        reason = "Car started moving mid-command (0 → ${after.speedKmh} km/h)",
                        isTransient = false,
                    )
                }
                if (before.isEpbEngaged == true && after.isEpbEngaged == false) {
                    return TimeoutDiagnosis(
                        reason = "Car shifted out of Park mid-command (EPB released)",
                        isTransient = true,
                    )
                }
                if (!before.isEngineOn && !before.isDrivingUsage && (after.isEngineOn || after.isDrivingUsage)) {
                    return TimeoutDiagnosis(
                        reason = "Car powered on / shifted to Drive mid-command",
                        isTransient = true,
                    )
                }
            }

            // 2. Car was moving (before or observed at timeout when `before` was unavailable/stale):
            if (before.isMoving) {
                return TimeoutDiagnosis(
                    reason = "Car was moving (${before.speedKmh} km/h)",
                    isTransient = false,
                )
            }
            if (after != null && after.isMoving) {
                return TimeoutDiagnosis(
                    reason = "Car was moving (${after.speedKmh} km/h)",
                    isTransient = false,
                )
            }

            // 3. Car offline / unreachable or stale status updateTime:
            if (after == null) {
                val ageMin = before.statusAgeSec?.let { it / 60L }
                val suffix = if (ageMin != null && ageMin >= 2L) " (last seen ${ageMin}m ago)" else ""
                return TimeoutDiagnosis(
                    reason = "Car offline / unreachable$suffix",
                    isTransient = true,
                )
            }
            val latestAgeSec = after.statusAgeSec ?: before.statusAgeSec
            if (latestAgeSec != null && latestAgeSec >= STALE_STATUS_SEC) {
                val mins = (latestAgeSec / 60L).coerceAtLeast(1L)
                return TimeoutDiagnosis(
                    reason = "Car offline (status ${mins} min old)",
                    isTransient = true,
                )
            }

            // 4. Car stationary with compact telemetry summary so any other refusal is transparent:
            return TimeoutDiagnosis(
                reason = "Car didn't execute (${after.toCompactHumanSummary()})",
                isTransient = true,
            )
        }

        private fun extractNestedJsonField(rawData: Map<String, String>, deepLinkQuery: Map<String, String>, vararg keys: String): String? {
            for (k in keys) {
                rawData[k]?.takeIf { it.isNotBlank() }?.let { return it }
                deepLinkQuery[k]?.takeIf { it.isNotBlank() }?.let { return it }
            }
            val blobs = listOfNotNull(deepLinkQuery["data"], rawData["data"])
            for (blob in blobs) {
                val obj = runCatching { json.parseToJsonElement(blob) as? JsonObject }.getOrNull() ?: continue
                for (k in keys) {
                    val v = (obj[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    if (v != null) return v
                }
            }
            return null
        }

        /**
         * Matches Zeekr's operation record ("Registro de operaciones: se abrió el parasol" /
         * "Operation record: sunshade opened" / structured `operationId` push) against an
         * in-flight command.
         */
        fun matchesOperationRecord(
            group: TargetGroup,
            polarity: ActionPolarity,
            expectedOpId: String?,
            sentAtMs: Long,
            msg: InboxMessage,
            rawData: Map<String, String> = emptyMap(),
            deepLinkQuery: Map<String, String> = emptyMap(),
        ): Boolean {
            val msgTime = msg.timeMs
            if (msgTime != null && msgTime > 0L && msgTime < (sentAtMs - CLOCK_SKEW_GRACE_MS)) {
                return false
            }

            // 1. Exact structured operationId / sessionId match (including nested `data` JSON blob)
            val pushedOpId = extractNestedJsonField(rawData, deepLinkQuery, "operationId", "sessionId")
            if (!expectedOpId.isNullOrBlank() && !pushedOpId.isNullOrBlank() && expectedOpId == pushedOpId) {
                val statusField = extractNestedJsonField(rawData, deepLinkQuery, "status", "result")
                    .orEmpty().lowercase(Locale.ROOT)
                if ("fail" !in statusField && "err" !in statusField && "timeout" !in statusField) {
                    return true
                }
            }

            // 2. Fallback keyword matching requires a valid timestamp >= sentAtMs - CLOCK_SKEW_GRACE_MS
            // so an undated or unparseable historical inbox entry can never false-confirm a command.
            if (msgTime == null || msgTime <= 0L) {
                return false
            }

            // Normalize title + body + hints (strip accents for reliable Spanish matching: abrió -> abrio)
            val rawCombined = buildString {
                append(msg.title.orEmpty()).append(' ')
                append(msg.body.orEmpty()).append(' ')
                append(rawData["title"].orEmpty()).append(' ')
                append(rawData["content"].orEmpty()).append(' ')
                append(deepLinkQuery["title"].orEmpty()).append(' ')
                append(deepLinkQuery["content"].orEmpty())
            }
            val norm = stripAccents(rawCombined).lowercase(Locale.ROOT)
            if (norm.isBlank()) return false

            // Reject explicit failure records so a failed op record never counts as ✓!
            if (FAILURE_KEYWORDS.any { it in norm }) return false

            val partMatched = PART_KEYWORDS[group]?.any { it in norm } == true
            if (!partMatched) return false

            val hasOpen = OPEN_ON_KEYWORDS.any { it in norm }
            val hasClose = CLOSE_OFF_KEYWORDS.any { it in norm }
            val hasVent = VENT_KEYWORDS.any { it in norm }

            // Guard polarity conflict (e.g. "Se inició el cierre del parasol" contains "inicio" + "cierre")
            return when (polarity) {
                ActionPolarity.VENT -> hasVent || (hasOpen && !hasClose)
                ActionPolarity.OPEN_OR_ON -> hasOpen && !hasClose
                ActionPolarity.CLOSE_OR_OFF -> hasClose
            }
        }

        internal fun stripAccents(input: String): String =
            Normalizer.normalize(input, Normalizer.Form.NFD)
                .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")

        private val PART_KEYWORDS: Map<TargetGroup, List<String>> = mapOf(
            TargetGroup.SUNSHADE to listOf(
                "parasol", "cortin", "persiana", "estores", "techo panoramico",
                "sunshade", "sun-shield", "sun shield", "sun curtain", "roller blind", "shade",
                "遮阳帘", "天幕帘",
            ),
            TargetGroup.SUNROOF to listOf(
                "techo solar", "quemacocos", "sunroof", "moonroof", "天窗",
            ),
            TargetGroup.WINDOWS to listOf(
                "ventana", "ventanilla", "cristal", "window", "车窗",
            ),
            TargetGroup.CLIMATE to listOf(
                "aire acondicionado", "climatiza", "clima", "calefaccion",
                "air condition", "climate", "a/c", "空调", "极速升温", "极速降温",
            ),
            TargetGroup.DEFROST to listOf(
                "desempan", "descongel", "deshielo", "parabrisas", "defrost", "除霜",
            ),
            TargetGroup.CABIN_VENT to listOf(
                "ventilacion", "ventil", "aireacion", "cabin vent", "ventilation", "通风", "透气",
            ),
            TargetGroup.SENTRY to listOf(
                "centinela", "modo guardia", "vigilancia", "sentry", "sentinel", "guard mode", "哨兵",
            ),
        )

        private val OPEN_ON_KEYWORDS = listOf(
            "abrio", "abiert", "abrieron", "apertura", "abrir",
            "encendio", "encendid", "activo", "activad", "inicio", "iniciad",
            "opened", "open", "started", "turned on", "enabled", "activated",
            "打开", "已开", "开启", "启动",
        )

        private val CLOSE_OFF_KEYWORDS = listOf(
            "cerro", "cerrad", "cerraron", "cierre", "cerrar",
            "apago", "apagad", "desactivo", "desactivad", "detuvo", "detenid",
            "closed", "close", "stopped", "turned off", "disabled", "deactivated",
            "关闭", "已关", "停止",
        )

        private val VENT_KEYWORDS = listOf(
            "ventil", "rendija", "crack", "透气", "通风",
        )

        private val FAILURE_KEYWORDS = listOf(
            "fallo", "fallid", "no se pudo", "no ha podido", "rechazad", "cancelad",
            "error", "failed", "unable to", "could not", "couldn't", "timed out", "timeout",
            "rejected", "cancelled", "canceled", "unsuccessful", "失败", "未成功",
        )
    }
}
