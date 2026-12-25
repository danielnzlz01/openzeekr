package com.openzeekr.app.parkgate

import android.content.Context
import android.content.SharedPreferences
import com.openzeekr.app.btautosentry.BtAutoSentryLocation
import com.openzeekr.app.net.model.VehicleStatusBean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

enum class ValetUnlockedAction {
    /** Notify "Valet left it unlocked: Lock & arm?"; auto-locks if no response within 2 min. */
    ASK,
    /** Locks straight away once settled and notifies the owner. */
    AUTO,
}

enum class ValetPhase {
    HANDED,
    MOVING,
    SETTLED,
    SECURED,
    FORGOT_LOCK,
    OPEN_PART,
}

data class CarParkSnapshot(
    val speedKmh: Int,
    val engineOn: Boolean,
    val inUse: Boolean,
    val odometerKm: Double?,
    val locked: Boolean,
    val openPart: String?,
    val carLat: Double?,
    val carLon: Double?,
) {
    /**
     * True when the car is genuinely moving or active (ignoring 1-4 km/h parked T-Box wakeup/GPS
     * speed flickers, and requiring >= 10 km/h when locked with engine OFF so Sentry wakeups
     * never trigger false "Car is on the move" alerts or fake "Remote park" chains).
     */
    val isMovingOrActive: Boolean
        get() = if (locked && !engineOn) {
            speedKmh >= LOCKED_TOW_MIN_SPEED_KMH
        } else {
            engineOn || inUse || speedKmh >= UNLOCKED_MOVING_MIN_SPEED_KMH
        }

    val isParkedAndClosed: Boolean
        get() = !isMovingOrActive && openPart == null

    companion object {
        const val UNLOCKED_MOVING_MIN_SPEED_KMH = 5
        const val LOCKED_TOW_MIN_SPEED_KMH = 10
    }
}

data class ActiveValetSession(
    val startedAtMs: Long,
    val phase: ValetPhase = ValetPhase.HANDED,
    val initialOdometerKm: Double? = null,
    val lastOdometerKm: Double? = null,
    /** Epoch ms when the car first became stationary + engine off + not in use at current odometer (0 = moving). */
    val settledCandidateSinceMs: Long = 0L,
    /** Epoch ms when the `ASK` notification was posted (0 = not waiting for 2m ASK timeout). */
    val askPromptedAtMs: Long = 0L,
    /** True if the user tapped "Leave unlocked" for the current settled stop (resets if valet moves car again). */
    val userSkippedLockThisStop: Boolean = false,
    val movesCount: Int = 0,
    val lockedByAppCount: Int = 0,
    val sentryAlarmsCount: Int = 0,
    val lastNotifiedOpenPart: String = "",
    /** True once ParkGate baseline/watches + Sentry have been armed for the current SECURED stop. */
    val watchesArmedThisStop: Boolean = false,
    /**
     * True once car Bluetooth has been observed disconnected during this Valet session.
     * Prevents Valet Mode from immediately self-terminating 10 s after manual handover while the
     * owner is still standing next to the car with phone BT connected.
     */
    val sawBtDisconnect: Boolean = true,
    /** Failed automatic lock attempts for the current stop (resets on MOVING or SECURED). */
    val autoLockAttemptsThisStop: Int = 0,
    /** Last known parked car GPS coordinates to detect sub-km moves when integer odometer hasn't ticked. */
    val lastParkedLat: Double? = null,
    val lastParkedLon: Double? = null,
    /** Consecutive SECURED polls for adaptive backoff (3m -> 5m -> 10m -> 15m). */
    val securedPollsCount: Int = 0,
    /** Handover GPS anchor for offline + remote Valet Geofence (300 m default). */
    val anchorLat: Double? = null,
    val anchorLon: Double? = null,
    val lastGeofenceAlertAtMs: Long = 0L,
    val lastGeofenceAlertDistM: Int = 0,
    val geofenceBreachCount: Int = 0,
)

data class ValetModeConfig(
    /** Minutes of 0 km/h + engine off + not in use + unchanged odometer required to count as Settled (3 / 5 / 10). */
    val settledDelayMin: Int = ValetModeStore.DEFAULT_SETTLED_DELAY_MIN,
    /** Behaviour when car settles unlocked with all doors/trunk closed (`ASK` default or `AUTO`). */
    val unlockedAction: ValetUnlockedAction = ValetUnlockedAction.ASK,
    /** Automatic-mode extended wait when car moves without phone: 30 / 60 (default 1 h) / 120 / 180 min. */
    val autoExtendedWaitMin: Int = ValetModeStore.DEFAULT_AUTO_EXTENDED_WAIT_MIN,
    val activeSession: ActiveValetSession? = null,
    val lastReturnSummary: String = "",
) {
    val isValetActive: Boolean get() = activeSession != null
}

sealed interface ValetDirective {
    data object KeepPolling : ValetDirective
    /** Car is already locked & closed -> arm Sentry + start parked watches if not yet armed this stop. */
    data object ArmSecuredWatches : ValetDirective
    /** Prompt user: "Valet left it unlocked: Lock & arm?" (2-minute countdown started). */
    data object PromptAskToLock : ValetDirective
    /** Send `Command.LOCK`, verify `centralLockingStatus == "1"`, then arm Sentry & parked watches. */
    data class ExecuteAutoLock(val reason: String) : ValetDirective
    /** Notify user that [openPart] prevents locking; re-check every 5 min. */
    data class NotifyOpenPart(val openPart: String) : ValetDirective
    /** 12-hour cap reached -> end Valet Mode cleanly. */
    data object ExpiredMaxDuration : ValetDirective
}

data class ValetStepResult(
    val nextSession: ActiveValetSession?,
    val directive: ValetDirective,
    val nextPollDelaySec: Int,
)

/**
 * Isolated store & pure state machine for Manual Valet Mode and ParkGate Automatic-mode settings.
 */
class ValetModeStore private constructor(private val prefs: SharedPreferences) {

    private val lock = Any()
    private val _state = MutableStateFlow(read())
    val state: StateFlow<ValetModeConfig> = _state.asStateFlow()
    @Volatile private var lastAlarmRecordedAtMs: Long = 0L
    @Volatile private var lastCarGeofenceAlertAtMs: Long = 0L
    @Volatile private var lastCarSpeedAlertAtMs: Long = 0L
    @Volatile private var lastRemoteSpeedAlertAtMs: Long = 0L

    fun noteCarGeofenceAlert(nowMs: Long = System.currentTimeMillis()) {
        lastCarGeofenceAlertAtMs = nowMs
    }

    fun noteCarSpeedAlert(nowMs: Long = System.currentTimeMillis()) {
        lastCarSpeedAlertAtMs = nowMs
    }

    fun wasCarGeofenceAlertRecent(nowMs: Long = System.currentTimeMillis(), windowMs: Long = 60_000L): Boolean =
        lastCarGeofenceAlertAtMs > 0L && (nowMs - lastCarGeofenceAlertAtMs) in 0L..windowMs

    /**
     * Evaluates & records a remote Zeekr Cloud Valet speed breach (deduped against car-side
     * `ValetGuard` alerts and throttled to once per 3 minutes).
     */
    fun shouldAlertAndRecordRemoteSpeed(
        speedKmh: Int,
        maxSpeedKmh: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val allowed = shouldAlertRemoteSpeed(
            speedKmh = speedKmh,
            maxSpeedKmh = maxSpeedKmh,
            lastRemoteAlertAtMs = lastRemoteSpeedAlertAtMs,
            lastCarAlertAtMs = lastCarSpeedAlertAtMs,
            nowMs = nowMs,
        )
        if (allowed) {
            lastRemoteSpeedAlertAtMs = nowMs
        }
        return allowed
    }

    fun current(): ValetModeConfig = _state.value

    fun update(transform: (ValetModeConfig) -> ValetModeConfig): ValetModeConfig = synchronized(lock) {
        val next = sanitize(transform(_state.value))
        write(next)
        _state.value = next
        next
    }

    fun startValetSession(
        initialOdometerKm: Number? = null,
        sawBtDisconnect: Boolean = true,
        anchorLat: Double? = null,
        anchorLon: Double? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): ActiveValetSession = synchronized(lock) {
        val odo = initialOdometerKm?.toDouble()
        val validAnchor = anchorLat != null && anchorLon != null &&
            BtAutoSentryLocation.isValidLatLng(anchorLat, anchorLon)
        val session = ActiveValetSession(
            startedAtMs = nowMs,
            phase = ValetPhase.HANDED,
            initialOdometerKm = odo,
            lastOdometerKm = odo,
            sawBtDisconnect = sawBtDisconnect,
            anchorLat = if (validAnchor) anchorLat else null,
            anchorLon = if (validAnchor) anchorLon else null,
        )
        update { it.copy(activeSession = session) }
        session
    }

    fun reload() = synchronized(lock) {
        _state.value = read()
    }

    /** Records a remote geofence breach alert (or resets last alert distance once back inside radius). */
    fun evaluateAndRecordRemoteGeofence(
        carLat: Double?,
        carLon: Double?,
        radiusM: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): RemoteGeofenceVerdict = synchronized(lock) {
        val cur = _state.value
        val s = cur.activeSession ?: return RemoteGeofenceVerdict.None
        val verdict = evaluateRemoteGeofence(s, carLat, carLon, radiusM, nowMs)
        if (verdict.updatedSession != null && verdict.updatedSession != s) {
            val next = sanitize(cur.copy(activeSession = verdict.updatedSession))
            write(next)
            _state.value = next
        }
        verdict
    }

    fun markBtDisconnected() {
        update { cur ->
            val s = cur.activeSession ?: return@update cur
            if (s.sawBtDisconnect) return@update cur
            cur.copy(activeSession = s.copy(sawBtDisconnect = true))
        }
    }

    /**
     * Atomically computes and persists a Valet state-machine step against the live session.
     * Returns `null` if the session was ended or replaced while `status()` was in flight,
     * preventing lost updates or session resurrection.
     */
    fun stepAndPersist(
        expectedStartedAtMs: Long,
        snap: CarParkSnapshot,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<ActiveValetSession, ValetStepResult>? = synchronized(lock) {
        val cur = _state.value
        val live = cur.activeSession ?: return null
        if (live.startedAtMs != expectedStartedAtMs) return null
        val step = stepValetStateMachine(live, snap, cur, nowMs)
        if (step.directive != ValetDirective.ExpiredMaxDuration && step.nextSession != null) {
            val next = sanitize(cur.copy(activeSession = step.nextSession))
            write(next)
            _state.value = next
        }
        live to step
    }

    /** Ends Valet Mode on BT reconnect (or manual stop) and returns the formatted summary if a session existed. */
    fun finishValetSession(finalOdometerKm: Number? = null): String? = synchronized(lock) {
        val existing = _state.value.activeSession ?: return null
        val summary = formatReturnSummary(existing, finalOdometerKm?.toDouble())
        val next = sanitize(
            _state.value.copy(
                activeSession = null,
                lastReturnSummary = summary,
            ),
        )
        write(next)
        _state.value = next
        summary
    }

    fun markLockedByAppAndSecured() {
        update { cur ->
            val s = cur.activeSession ?: return@update cur
            cur.copy(
                activeSession = s.copy(
                    phase = ValetPhase.SECURED,
                    askPromptedAtMs = 0L,
                    autoLockAttemptsThisStop = 0,
                    securedPollsCount = 0,
                    lockedByAppCount = s.lockedByAppCount + 1,
                    watchesArmedThisStop = true,
                    lastNotifiedOpenPart = "",
                ),
            )
        }
    }

    fun recordAutoLockAttempt(): Int = synchronized(lock) {
        val cur = _state.value
        val s = cur.activeSession ?: return 0
        val nextAttempts = s.autoLockAttemptsThisStop + 1
        val next = sanitize(cur.copy(activeSession = s.copy(autoLockAttemptsThisStop = nextAttempts)))
        write(next)
        _state.value = next
        nextAttempts
    }

    fun markWatchesArmedForStop() {
        update { cur ->
            val s = cur.activeSession ?: return@update cur
            cur.copy(
                activeSession = s.copy(
                    phase = ValetPhase.SECURED,
                    autoLockAttemptsThisStop = 0,
                    watchesArmedThisStop = true,
                    lastNotifiedOpenPart = "",
                ),
            )
        }
    }

    fun skipAutoLockForCurrentStop() {
        update { cur ->
            val s = cur.activeSession ?: return@update cur
            cur.copy(
                activeSession = s.copy(
                    askPromptedAtMs = 0L,
                    userSkippedLockThisStop = true,
                ),
            )
        }
    }

    fun recordSentryAlarmDuringValet(nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        if (lastAlarmRecordedAtMs > 0L && (nowMs - lastAlarmRecordedAtMs) in 0 until ALARM_DEDUPE_WINDOW_MS) {
            return@synchronized
        }
        val cur = _state.value
        val s = cur.activeSession ?: return@synchronized
        lastAlarmRecordedAtMs = nowMs
        val next = sanitize(cur.copy(activeSession = s.copy(sentryAlarmsCount = s.sentryAlarmsCount + 1)))
        write(next)
        _state.value = next
    }

    private fun read(): ValetModeConfig {
        val hasActive = prefs.getBoolean(K_ACTIVE, false)
        val session = if (hasActive) {
            val initOdo = if (prefs.contains(K_INIT_ODO)) Double.fromBits(prefs.getLong(K_INIT_ODO, 0L)) else null
            val lastOdo = if (prefs.contains(K_LAST_ODO)) Double.fromBits(prefs.getLong(K_LAST_ODO, 0L)) else null
            val parkedLat = if (prefs.contains(K_PARKED_LAT)) Double.fromBits(prefs.getLong(K_PARKED_LAT, 0L)) else null
            val parkedLon = if (prefs.contains(K_PARKED_LON)) Double.fromBits(prefs.getLong(K_PARKED_LON, 0L)) else null
            val anchorLat = if (prefs.contains(K_ANCHOR_LAT)) Double.fromBits(prefs.getLong(K_ANCHOR_LAT, 0L)) else null
            val anchorLon = if (prefs.contains(K_ANCHOR_LON)) Double.fromBits(prefs.getLong(K_ANCHOR_LON, 0L)) else null
            ActiveValetSession(
                startedAtMs = prefs.getLong(K_STARTED_MS, System.currentTimeMillis()),
                phase = runCatching {
                    ValetPhase.valueOf(prefs.getString(K_PHASE, ValetPhase.HANDED.name).orEmpty())
                }.getOrDefault(ValetPhase.HANDED),
                initialOdometerKm = initOdo,
                lastOdometerKm = lastOdo,
                settledCandidateSinceMs = prefs.getLong(K_SETTLED_SINCE_MS, 0L),
                askPromptedAtMs = prefs.getLong(K_ASK_AT_MS, 0L),
                userSkippedLockThisStop = prefs.getBoolean(K_SKIPPED_STOP, false),
                movesCount = prefs.getInt(K_MOVES, 0),
                lockedByAppCount = prefs.getInt(K_LOCKED_COUNT, 0),
                sentryAlarmsCount = prefs.getInt(K_ALARMS_COUNT, 0),
                lastNotifiedOpenPart = prefs.getString(K_LAST_OPEN_PART, "").orEmpty(),
                watchesArmedThisStop = prefs.getBoolean(K_WATCHES_ARMED, false),
                sawBtDisconnect = prefs.getBoolean(K_SAW_BT_DISCONNECT, true),
                autoLockAttemptsThisStop = prefs.getInt(K_AUTO_LOCK_ATTEMPTS, 0),
                lastParkedLat = parkedLat,
                lastParkedLon = parkedLon,
                securedPollsCount = prefs.getInt(K_SECURED_POLLS, 0),
                anchorLat = anchorLat,
                anchorLon = anchorLon,
                lastGeofenceAlertAtMs = prefs.getLong(K_GEO_ALERT_MS, 0L),
                lastGeofenceAlertDistM = prefs.getInt(K_GEO_ALERT_DIST, 0),
                geofenceBreachCount = prefs.getInt(K_GEO_BREACH_COUNT, 0),
            )
        } else {
            null
        }
        return sanitize(
            ValetModeConfig(
                settledDelayMin = prefs.getInt(K_SETTLED_DELAY_MIN, DEFAULT_SETTLED_DELAY_MIN),
                unlockedAction = runCatching {
                    ValetUnlockedAction.valueOf(prefs.getString(K_UNLOCKED_ACTION, ValetUnlockedAction.ASK.name).orEmpty())
                }.getOrDefault(ValetUnlockedAction.ASK),
                autoExtendedWaitMin = prefs.getInt(K_AUTO_EXT_MIN, DEFAULT_AUTO_EXTENDED_WAIT_MIN),
                activeSession = session,
                lastReturnSummary = prefs.getString(K_LAST_SUMMARY, "").orEmpty(),
            ),
        )
    }

    private fun write(c: ValetModeConfig) {
        prefs.edit().apply {
            putInt(K_SETTLED_DELAY_MIN, c.settledDelayMin)
            putString(K_UNLOCKED_ACTION, c.unlockedAction.name)
            putInt(K_AUTO_EXT_MIN, c.autoExtendedWaitMin)
            putString(K_LAST_SUMMARY, c.lastReturnSummary)
            val s = c.activeSession
            if (s == null) {
                putBoolean(K_ACTIVE, false)
                remove(K_STARTED_MS)
                remove(K_PHASE)
                remove(K_INIT_ODO)
                remove(K_LAST_ODO)
                remove(K_SETTLED_SINCE_MS)
                remove(K_ASK_AT_MS)
                remove(K_SKIPPED_STOP)
                remove(K_MOVES)
                remove(K_LOCKED_COUNT)
                remove(K_ALARMS_COUNT)
                remove(K_LAST_OPEN_PART)
                remove(K_WATCHES_ARMED)
                remove(K_SAW_BT_DISCONNECT)
                remove(K_AUTO_LOCK_ATTEMPTS)
                remove(K_PARKED_LAT)
                remove(K_PARKED_LON)
                remove(K_SECURED_POLLS)
                remove(K_ANCHOR_LAT)
                remove(K_ANCHOR_LON)
                remove(K_GEO_ALERT_MS)
                remove(K_GEO_ALERT_DIST)
                remove(K_GEO_BREACH_COUNT)
            } else {
                putBoolean(K_ACTIVE, true)
                putLong(K_STARTED_MS, s.startedAtMs)
                putString(K_PHASE, s.phase.name)
                if (s.initialOdometerKm != null) putLong(K_INIT_ODO, s.initialOdometerKm.toBits()) else remove(K_INIT_ODO)
                if (s.lastOdometerKm != null) putLong(K_LAST_ODO, s.lastOdometerKm.toBits()) else remove(K_LAST_ODO)
                putLong(K_SETTLED_SINCE_MS, s.settledCandidateSinceMs)
                putLong(K_ASK_AT_MS, s.askPromptedAtMs)
                putBoolean(K_SKIPPED_STOP, s.userSkippedLockThisStop)
                putInt(K_MOVES, s.movesCount)
                putInt(K_LOCKED_COUNT, s.lockedByAppCount)
                putInt(K_ALARMS_COUNT, s.sentryAlarmsCount)
                putString(K_LAST_OPEN_PART, s.lastNotifiedOpenPart)
                putBoolean(K_WATCHES_ARMED, s.watchesArmedThisStop)
                putBoolean(K_SAW_BT_DISCONNECT, s.sawBtDisconnect)
                putInt(K_AUTO_LOCK_ATTEMPTS, s.autoLockAttemptsThisStop)
                if (s.lastParkedLat != null) putLong(K_PARKED_LAT, s.lastParkedLat.toBits()) else remove(K_PARKED_LAT)
                if (s.lastParkedLon != null) putLong(K_PARKED_LON, s.lastParkedLon.toBits()) else remove(K_PARKED_LON)
                putInt(K_SECURED_POLLS, s.securedPollsCount)
                if (s.anchorLat != null) putLong(K_ANCHOR_LAT, s.anchorLat.toBits()) else remove(K_ANCHOR_LAT)
                if (s.anchorLon != null) putLong(K_ANCHOR_LON, s.anchorLon.toBits()) else remove(K_ANCHOR_LON)
                putLong(K_GEO_ALERT_MS, s.lastGeofenceAlertAtMs)
                putInt(K_GEO_ALERT_DIST, s.lastGeofenceAlertDistM)
                putInt(K_GEO_BREACH_COUNT, s.geofenceBreachCount)
            }
        }.apply()
    }

    data class RemoteGeofenceVerdict(
        val outside: Boolean,
        val shouldAlert: Boolean,
        val distanceM: Int,
        val updatedSession: ActiveValetSession? = null,
    ) {
        companion object {
            val None = RemoteGeofenceVerdict(outside = false, shouldAlert = false, distanceM = 0)
        }
    }

    companion object {
        const val DEFAULT_SETTLED_DELAY_MIN = 5
        val SETTLED_DELAY_OPTIONS_MIN = listOf(3, 5, 10)
        const val DEFAULT_AUTO_EXTENDED_WAIT_MIN = 60
        val AUTO_EXTENDED_WAIT_OPTIONS_MIN = listOf(30, 60, 120, 180)

        const val ASK_AUTO_LOCK_TIMEOUT_MS = 2 * 60_000L // 2 minutes
        const val MAX_VALET_DURATION_MS = 12 * 60 * 60_000L // 12 hours
        const val MAX_AUTO_LOCK_ATTEMPTS = 3
        const val PHONE_WITH_CAR_RADIUS_METERS = 150.0
        const val ODOMETER_MOVE_THRESHOLD_KM = 0.08 // ~80 m
        const val GPS_MOVE_THRESHOLD_METERS = 50.0 // detects sub-km reparks when integer odometer hasn't ticked
        const val REMOTE_GEO_ALERT_COOLDOWN_MS = 60_000L
        const val REMOTE_GEO_DISTANCE_STEP_M = 150
        private const val ALARM_DEDUPE_WINDOW_MS = 20_000L

        private const val PREFS_NAME = "openzeekr_valet_parkgate.prefs"
        private const val K_SETTLED_DELAY_MIN = "settled_delay_min"
        private const val K_UNLOCKED_ACTION = "unlocked_action"
        private const val K_AUTO_EXT_MIN = "auto_ext_wait_min"
        private const val K_LAST_SUMMARY = "last_return_summary"
        private const val K_ACTIVE = "valet_active"
        private const val K_STARTED_MS = "valet_started_ms"
        private const val K_PHASE = "valet_phase"
        private const val K_INIT_ODO = "valet_init_odo"
        private const val K_LAST_ODO = "valet_last_odo"
        private const val K_SETTLED_SINCE_MS = "valet_settled_since_ms"
        private const val K_ASK_AT_MS = "valet_ask_at_ms"
        private const val K_SKIPPED_STOP = "valet_skipped_stop"
        private const val K_MOVES = "valet_moves"
        private const val K_LOCKED_COUNT = "valet_locked_count"
        private const val K_ALARMS_COUNT = "valet_alarms_count"
        private const val K_LAST_OPEN_PART = "valet_last_open_part"
        private const val K_WATCHES_ARMED = "valet_watches_armed"
        private const val K_SAW_BT_DISCONNECT = "valet_saw_bt_disconnect"
        private const val K_AUTO_LOCK_ATTEMPTS = "valet_auto_lock_attempts"
        private const val K_PARKED_LAT = "valet_parked_lat"
        private const val K_PARKED_LON = "valet_parked_lon"
        private const val K_SECURED_POLLS = "valet_secured_polls"
        private const val K_ANCHOR_LAT = "valet_anchor_lat"
        private const val K_ANCHOR_LON = "valet_anchor_lon"
        private const val K_GEO_ALERT_MS = "valet_geo_alert_ms"
        private const val K_GEO_ALERT_DIST = "valet_geo_alert_dist"
        private const val K_GEO_BREACH_COUNT = "valet_geo_breach_count"

        /** Pure remote Valet geofence evaluator (unit-tested in `CarBridgeTest`). */
        fun evaluateRemoteGeofence(
            session: ActiveValetSession,
            carLat: Double?,
            carLon: Double?,
            radiusM: Int,
            nowMs: Long,
        ): RemoteGeofenceVerdict {
            if (radiusM < 100 || carLat == null || carLon == null || !BtAutoSentryLocation.isValidLatLng(carLat, carLon)) {
                return RemoteGeofenceVerdict.None
            }
            val aLat = session.anchorLat
            val aLon = session.anchorLon
            if (aLat == null || aLon == null || !BtAutoSentryLocation.isValidLatLng(aLat, aLon)) {
                return RemoteGeofenceVerdict(
                    outside = false,
                    shouldAlert = false,
                    distanceM = 0,
                    updatedSession = session.copy(anchorLat = carLat, anchorLon = carLon),
                )
            }
            val distM = BtAutoSentryLocation.distanceMeters(aLat, aLon, carLat, carLon).toInt()
            if (distM <= radiusM) {
                return if (session.lastGeofenceAlertDistM > 0) {
                    RemoteGeofenceVerdict(
                        outside = false,
                        shouldAlert = false,
                        distanceM = distM,
                        updatedSession = session.copy(lastGeofenceAlertDistM = 0),
                    )
                } else {
                    RemoteGeofenceVerdict(outside = false, shouldAlert = false, distanceM = distM)
                }
            }
            val cooldownElapsed = session.lastGeofenceAlertAtMs == 0L ||
                (nowMs - session.lastGeofenceAlertAtMs) >= REMOTE_GEO_ALERT_COOLDOWN_MS
            val escalated = session.lastGeofenceAlertDistM > 0 &&
                distM >= session.lastGeofenceAlertDistM + REMOTE_GEO_DISTANCE_STEP_M
            return if (cooldownElapsed || escalated) {
                RemoteGeofenceVerdict(
                    outside = true,
                    shouldAlert = true,
                    distanceM = distM,
                    updatedSession = session.copy(
                        lastGeofenceAlertAtMs = nowMs,
                        lastGeofenceAlertDistM = distM,
                        geofenceBreachCount = session.geofenceBreachCount + 1,
                    ),
                )
            } else {
                RemoteGeofenceVerdict(outside = true, shouldAlert = false, distanceM = distM)
            }
        }

        @Volatile private var INSTANCE: ValetModeStore? = null

        fun get(context: Context): ValetModeStore =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: ValetModeStore(
                    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                ).also { INSTANCE = it }
            }

        internal fun sanitize(c: ValetModeConfig): ValetModeConfig = c.copy(
            settledDelayMin = if (c.settledDelayMin in SETTLED_DELAY_OPTIONS_MIN) c.settledDelayMin else DEFAULT_SETTLED_DELAY_MIN,
            autoExtendedWaitMin = if (c.autoExtendedWaitMin in AUTO_EXTENDED_WAIT_OPTIONS_MIN) {
                c.autoExtendedWaitMin
            } else {
                DEFAULT_AUTO_EXTENDED_WAIT_MIN
            },
        )

        private fun isPartOpen(value: String?): Boolean =
            value == "1" || value.equals("open", ignoreCase = true) || value.equals("true", ignoreCase = true)

        /** Extracts parked/moving/lock/door/odometer/GPS telemetry from [bean]. */
        fun extractSnapshot(bean: VehicleStatusBean): CarParkSnapshot {
            val basic = bean.basicVehicleStatus
            val speed = (basic?.speed ?: 0).coerceAtLeast(0)
            val engineOn = basic?.engineStatus?.let {
                it.isNotBlank() &&
                    !it.equals("engine-off", ignoreCase = true) &&
                    !it.equals("off", ignoreCase = true) &&
                    it != "0"
            } ?: false
            // Zeekr SEA usageMode: 0=Abandoned, 1=Inactive, 2=Convenience (parked), 3=Active, 13=Driving.
            val usage = basic?.usageMode?.trim().orEmpty()
            val inUse = usage.isNotEmpty() &&
                usage != "0" &&
                usage != "1" &&
                usage != "2" &&
                !usage.equals("abandoned", ignoreCase = true) &&
                !usage.equals("inactive", ignoreCase = true) &&
                !usage.equals("convenience", ignoreCase = true) &&
                (usage.equals("driving", ignoreCase = true) || usage.equals("active", ignoreCase = true) || usage == "3" || usage == "13")

            val safety = bean.additionalVehicleStatus?.drivingSafetyStatus
            val openPart = when {
                isPartOpen(safety?.doorOpenStatusDriver) -> "Driver door"
                isPartOpen(safety?.doorOpenStatusPassenger) -> "Passenger door"
                isPartOpen(safety?.doorOpenStatusDriverRear) -> "Rear left door"
                isPartOpen(safety?.doorOpenStatusPassengerRear) -> "Rear right door"
                isPartOpen(safety?.trunkOpenStatus) -> "Trunk"
                isPartOpen(safety?.engineHoodOpenStatus) -> "Hood"
                else -> null
            }
            val locked = safety?.centralLockingStatus == "1"
            val odo = bean.additionalVehicleStatus?.maintenanceStatus?.odometer?.toDouble()
            val coords = BtAutoSentryLocation.extractTrustedCarCoords(basic?.position)
            return CarParkSnapshot(
                speedKmh = speed,
                engineOn = engineOn,
                inUse = inUse,
                odometerKm = odo,
                locked = locked,
                openPart = openPart,
                carLat = coords?.first,
                carLon = coords?.second,
            )
        }

        /**
         * Returns `true` when phone GPS is within [radiusMeters] (default 150 m) of the car's GPS,
         * suppressing Automatic mode's *"Car is moving without your phone. Valet?"* alert when you
         * drive your own car with Bluetooth turned off.
         */
        fun isPhoneWithCar(
            phoneLat: Double?,
            phoneLon: Double?,
            carLat: Double?,
            carLon: Double?,
            radiusMeters: Double = PHONE_WITH_CAR_RADIUS_METERS,
        ): Boolean {
            if (phoneLat == null || phoneLon == null || carLat == null || carLon == null) return false
            if (phoneLat.isNaN() || phoneLon.isNaN() || carLat.isNaN() || carLon.isNaN()) return false
            return haversineMeters(phoneLat, phoneLon, carLat, carLon) <= radiusMeters
        }

        internal fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6_371_000.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2) * sin(dLat / 2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLon / 2) * sin(dLon / 2)
            return 2 * r * atan2(sqrt(a.coerceIn(0.0, 1.0)), sqrt((1.0 - a).coerceAtLeast(0.0)))
        }

        internal fun securedPollDelaySec(securedPollsCount: Int): Int = when {
            securedPollsCount <= 2 -> 180 // first ~9 min: 3 min
            securedPollsCount <= 5 -> 300 // next ~15 min: 5 min
            securedPollsCount <= 9 -> 600 // next ~40 min: 10 min
            else -> 900                   // steady state: 15 min (prevents TCU drain over 12h)
        }

        /**
         * Pure transition step for Manual Valet Mode (`Handed -> Moving -> Settled -> Secured / ForgotLock / OpenPart -> Moving`).
         */
        fun stepValetStateMachine(
            session: ActiveValetSession,
            snap: CarParkSnapshot,
            cfg: ValetModeConfig,
            nowMs: Long,
        ): ValetStepResult {
            if (nowMs - session.startedAtMs >= MAX_VALET_DURATION_MS) {
                return ValetStepResult(
                    nextSession = null,
                    directive = ValetDirective.ExpiredMaxDuration,
                    nextPollDelaySec = 0,
                )
            }

            val seedInitOdo = session.initialOdometerKm ?: snap.odometerKm
            val prevOdo = session.lastOdometerKm ?: snap.odometerKm
            val odoIncreased = prevOdo != null && snap.odometerKm != null &&
                (snap.odometerKm - prevOdo) >= ODOMETER_MOVE_THRESHOLD_KM
            val gpsMoved = session.lastParkedLat != null && session.lastParkedLon != null &&
                snap.carLat != null && snap.carLon != null &&
                haversineMeters(session.lastParkedLat, session.lastParkedLon, snap.carLat, snap.carLon) >= GPS_MOVE_THRESHOLD_METERS
            val distanceMoved = odoIncreased || gpsMoved
            val nextLat = snap.carLat ?: session.lastParkedLat
            val nextLon = snap.carLon ?: session.lastParkedLon

            if (snap.isMovingOrActive) {
                val enteredNewMove = session.phase != ValetPhase.MOVING
                val nextMoves = if (enteredNewMove) session.movesCount + 1 else max(1, session.movesCount)
                val updated = session.copy(
                    phase = ValetPhase.MOVING,
                    initialOdometerKm = seedInitOdo,
                    lastOdometerKm = snap.odometerKm ?: prevOdo,
                    settledCandidateSinceMs = 0L,
                    askPromptedAtMs = 0L,
                    userSkippedLockThisStop = false,
                    watchesArmedThisStop = false,
                    autoLockAttemptsThisStop = 0,
                    securedPollsCount = 0,
                    lastNotifiedOpenPart = "",
                    lastParkedLat = nextLat,
                    lastParkedLon = nextLon,
                    movesCount = nextMoves,
                )
                return ValetStepResult(
                    nextSession = updated,
                    directive = ValetDirective.KeepPolling,
                    nextPollDelaySec = 60,
                )
            }

            // Car is now stationary, engine off, and not in use.
            // If odometer or GPS moved between polls (e.g. final 400 m into a parking bay, or quick re-park),
            // record the new move if we weren't already in MOVING and start a fresh N-min settled timer at nowMs!
            val baseSession = if (distanceMoved) {
                val quickMove = if (session.phase != ValetPhase.MOVING) session.movesCount + 1 else max(1, session.movesCount)
                session.copy(
                    phase = ValetPhase.MOVING,
                    settledCandidateSinceMs = nowMs,
                    askPromptedAtMs = 0L,
                    userSkippedLockThisStop = false,
                    watchesArmedThisStop = false,
                    autoLockAttemptsThisStop = 0,
                    securedPollsCount = 0,
                    lastNotifiedOpenPart = "",
                    lastParkedLat = nextLat,
                    lastParkedLon = nextLon,
                    movesCount = quickMove,
                )
            } else {
                session.copy(
                    lastParkedLat = nextLat,
                    lastParkedLon = nextLon,
                )
            }

            val candidateStart = if (baseSession.settledCandidateSinceMs > 0L) baseSession.settledCandidateSinceMs else nowMs
            val settledMs = (nowMs - candidateStart).coerceAtLeast(0L)
            val requiredSettledMs = cfg.settledDelayMin.coerceIn(3, 10) * 60_000L

            // If still waiting for the N-minute settled window to complete:
            if (settledMs < requiredSettledMs) {
                val remainingSec = ((requiredSettledMs - settledMs) / 1000L).toInt().coerceIn(30, 60)
                val updated = baseSession.copy(
                    initialOdometerKm = seedInitOdo,
                    lastOdometerKm = snap.odometerKm ?: prevOdo,
                    settledCandidateSinceMs = candidateStart,
                )
                return ValetStepResult(
                    nextSession = updated,
                    directive = ValetDirective.KeepPolling,
                    nextPollDelaySec = remainingSec,
                )
            }

            // Car HAS settled for >= N minutes!
            // 1. Already locked & all doors/trunk closed -> Secured!
            if (snap.locked && snap.openPart == null) {
                val needArm = !baseSession.watchesArmedThisStop
                val nextSecuredCount = if (needArm) 1 else baseSession.securedPollsCount + 1
                val updated = baseSession.copy(
                    phase = ValetPhase.SECURED,
                    initialOdometerKm = seedInitOdo,
                    lastOdometerKm = snap.odometerKm ?: prevOdo,
                    settledCandidateSinceMs = candidateStart,
                    askPromptedAtMs = 0L,
                    autoLockAttemptsThisStop = 0,
                    securedPollsCount = nextSecuredCount,
                    lastNotifiedOpenPart = "",
                    watchesArmedThisStop = true,
                )
                return ValetStepResult(
                    nextSession = updated,
                    directive = if (needArm) ValetDirective.ArmSecuredWatches else ValetDirective.KeepPolling,
                    nextPollDelaySec = securedPollDelaySec(nextSecuredCount),
                )
            }

            // 2. A door, trunk, or hood is open -> cannot lock; notify & re-check every 5 min!
            if (snap.openPart != null) {
                val shouldNotify = baseSession.lastNotifiedOpenPart != snap.openPart || baseSession.phase != ValetPhase.OPEN_PART
                val updated = baseSession.copy(
                    phase = ValetPhase.OPEN_PART,
                    initialOdometerKm = seedInitOdo,
                    lastOdometerKm = snap.odometerKm ?: prevOdo,
                    settledCandidateSinceMs = candidateStart,
                    askPromptedAtMs = 0L,
                    lastNotifiedOpenPart = snap.openPart,
                )
                return ValetStepResult(
                    nextSession = updated,
                    directive = if (shouldNotify) ValetDirective.NotifyOpenPart(snap.openPart) else ValetDirective.KeepPolling,
                    nextPollDelaySec = 300, // 5 min re-check
                )
            }

            // 3. Unlocked with all closures shut -> Forgotten-lock protection!
            if (baseSession.userSkippedLockThisStop) {
                val updated = baseSession.copy(
                    phase = ValetPhase.SETTLED,
                    initialOdometerKm = seedInitOdo,
                    lastOdometerKm = snap.odometerKm ?: prevOdo,
                    settledCandidateSinceMs = candidateStart,
                )
                return ValetStepResult(
                    nextSession = updated,
                    directive = ValetDirective.KeepPolling,
                    nextPollDelaySec = 300,
                )
            }

            // Cap automatic lock attempts per stop to avoid 12-hour 60s alarm/command storms in dead zones.
            if (baseSession.autoLockAttemptsThisStop >= MAX_AUTO_LOCK_ATTEMPTS) {
                val updated = baseSession.copy(
                    phase = ValetPhase.FORGOT_LOCK,
                    initialOdometerKm = seedInitOdo,
                    lastOdometerKm = snap.odometerKm ?: prevOdo,
                    settledCandidateSinceMs = candidateStart,
                )
                return ValetStepResult(
                    nextSession = updated,
                    directive = ValetDirective.KeepPolling,
                    nextPollDelaySec = 300,
                )
            }

            val retryBackoffSec = when (baseSession.autoLockAttemptsThisStop) {
                0 -> 60
                1 -> 180
                else -> 300
            }

            return when (cfg.unlockedAction) {
                ValetUnlockedAction.AUTO -> {
                    val updated = baseSession.copy(
                        phase = ValetPhase.FORGOT_LOCK,
                        initialOdometerKm = seedInitOdo,
                        lastOdometerKm = snap.odometerKm ?: prevOdo,
                        settledCandidateSinceMs = candidateStart,
                    )
                    ValetStepResult(
                        nextSession = updated,
                        directive = ValetDirective.ExecuteAutoLock("auto"),
                        nextPollDelaySec = retryBackoffSec,
                    )
                }
                ValetUnlockedAction.ASK -> {
                    if (baseSession.askPromptedAtMs <= 0L) {
                        val updated = baseSession.copy(
                            phase = ValetPhase.FORGOT_LOCK,
                            initialOdometerKm = seedInitOdo,
                            lastOdometerKm = snap.odometerKm ?: prevOdo,
                            settledCandidateSinceMs = candidateStart,
                            askPromptedAtMs = nowMs,
                        )
                        ValetStepResult(
                            nextSession = updated,
                            directive = ValetDirective.PromptAskToLock,
                            nextPollDelaySec = (ASK_AUTO_LOCK_TIMEOUT_MS / 1000L).toInt(), // 120s
                        )
                    } else if (nowMs - baseSession.askPromptedAtMs >= ASK_AUTO_LOCK_TIMEOUT_MS) {
                        val updated = baseSession.copy(
                            phase = ValetPhase.FORGOT_LOCK,
                            initialOdometerKm = seedInitOdo,
                            lastOdometerKm = snap.odometerKm ?: prevOdo,
                            settledCandidateSinceMs = candidateStart,
                        )
                        ValetStepResult(
                            nextSession = updated,
                            directive = ValetDirective.ExecuteAutoLock("ask_timeout"),
                            nextPollDelaySec = retryBackoffSec,
                        )
                    } else {
                        val remSec = ((ASK_AUTO_LOCK_TIMEOUT_MS - (nowMs - baseSession.askPromptedAtMs)) / 1000L)
                            .toInt().coerceIn(15, 120)
                        ValetStepResult(
                            nextSession = baseSession,
                            directive = ValetDirective.KeepPolling,
                            nextPollDelaySec = remSec,
                        )
                    }
                }
            }
        }

        /**
         * Formats the BT-reconnect return summary:
         * e.g. `"Valet: 2 moves · 1.4 km · locked by OpenZeekr once · 0 Sentry alarms"`.
         */
        fun formatReturnSummary(session: ActiveValetSession, finalOdometerKm: Double?): String {
            val endOdo = finalOdometerKm ?: session.lastOdometerKm
            val kmDelta = if (session.initialOdometerKm != null && endOdo != null) {
                (endOdo - session.initialOdometerKm).coerceAtLeast(0.0)
            } else {
                0.0
            }
            val movesWord = if (session.movesCount == 1) "1 move" else "${session.movesCount} moves"
            val kmPart = String.format(Locale.US, "%.1f km", kmDelta)
            val lockPart = when (session.lockedByAppCount) {
                0 -> "locked by valet"
                1 -> "locked by OpenZeekr once"
                else -> "locked by OpenZeekr ${session.lockedByAppCount}×"
            }
            val alarmPart = if (session.sentryAlarmsCount == 1) "1 Sentry alarm" else "${session.sentryAlarmsCount} Sentry alarms"
            return "Valet: $movesWord · $kmPart · $lockPart · $alarmPart"
        }
        internal const val HANDOVER_CACHE_MAX_AGE_MS = 3 * 60_000L
        internal const val RECENT_BT_HANDOVER_WINDOW_MS = 5 * 60_000L

        /** Normalizes Zeekr Cloud `updateTime` (seconds or milliseconds) and checks if it is within [maxAgeMs]. */
        internal fun isStatusFresh(
            updateTimeRaw: Long?,
            nowMs: Long,
            maxAgeMs: Long = HANDOVER_CACHE_MAX_AGE_MS,
        ): Boolean {
            if (updateTimeRaw == null || updateTimeRaw <= 0L) return false
            val tsMs = if (updateTimeRaw < 10_000_000_000L) updateTimeRaw * 1000L else updateTimeRaw
            return (nowMs - tsMs) in 0L..maxAgeMs
        }

        /**
         * Chooses the safest Valet Geofence anchor at handover without ever latching stale
         * hours-old cached Home coordinates:
         *  1. Fresh live car GPS (`receivedAtMs` <= 3 min).
         *  2. Fresh Cloud car GPS (`updateTime` <= 3 min).
         *  3. Fresh phone GPS (<= 3 min) ONLY while BT is connected or disconnected <= 5 min ago.
         *  4. Otherwise `null`, letting `ValetGuard` & the first fresh Cloud poll auto-latch.
         */
        internal fun selectHandoverAnchor(
            liveCarAnchor: Pair<Double, Double>?,
            liveCarReceivedAtMs: Long,
            cloudAnchor: Pair<Double, Double>?,
            cloudUpdateTimeRaw: Long?,
            phoneAnchor: Pair<Double, Double>?,
            phoneFixTimeMs: Long,
            btConnected: Boolean,
            lastLocalBtActivityMs: Long,
            nowMs: Long,
        ): Pair<Double, Double>? {
            if (liveCarAnchor != null &&
                BtAutoSentryLocation.isValidLatLng(liveCarAnchor.first, liveCarAnchor.second) &&
                liveCarReceivedAtMs > 0L &&
                (nowMs - liveCarReceivedAtMs) in 0L..HANDOVER_CACHE_MAX_AGE_MS
            ) {
                return liveCarAnchor
            }
            if (cloudAnchor != null &&
                BtAutoSentryLocation.isValidLatLng(cloudAnchor.first, cloudAnchor.second) &&
                isStatusFresh(cloudUpdateTimeRaw, nowMs)
            ) {
                return cloudAnchor
            }
            val recentBtHandover = btConnected ||
                (lastLocalBtActivityMs > 0L && (nowMs - lastLocalBtActivityMs) in 0L..RECENT_BT_HANDOVER_WINDOW_MS)
            if (recentBtHandover &&
                phoneAnchor != null &&
                BtAutoSentryLocation.isValidLatLng(phoneAnchor.first, phoneAnchor.second) &&
                phoneFixTimeMs > 0L &&
                (nowMs - phoneFixTimeMs) in 0L..HANDOVER_CACHE_MAX_AGE_MS
            ) {
                return phoneAnchor
            }
            return null
        }

        /**
         * Seeds initial Valet odometer only from an explicit value or a fresh (< 3 min) Cloud
         * status so activating Valet Mode after driving doesn't attribute the owner's own trip
         * mileage to the valet.
         */
        internal fun selectHandoverOdometer(
            explicitOdoKm: Number?,
            cachedOdoKm: Number?,
            cloudUpdateTimeRaw: Long?,
            nowMs: Long,
        ): Double? {
            if (explicitOdoKm != null) return explicitOdoKm.toDouble()
            if (cachedOdoKm != null && isStatusFresh(cloudUpdateTimeRaw, nowMs)) {
                return cachedOdoKm.toDouble()
            }
            return null
        }

        /**
         * Pure Valet remote Cloud speed-limit check: alerts when speed exceeds [maxSpeedKmh] by at
         * least 2 km/h, suppressing duplicates within 60 s of a car-side alert or 3 min of a prior
         * remote Cloud speed alert.
         */
        internal fun shouldAlertRemoteSpeed(
            speedKmh: Int,
            maxSpeedKmh: Int,
            lastRemoteAlertAtMs: Long,
            lastCarAlertAtMs: Long,
            nowMs: Long,
        ): Boolean {
            if (maxSpeedKmh <= 0 || speedKmh < maxSpeedKmh + 2) return false
            if (lastCarAlertAtMs > 0L && (nowMs - lastCarAlertAtMs) in 0L..60_000L) return false
            if (lastRemoteAlertAtMs > 0L && (nowMs - lastRemoteAlertAtMs) in 0L..180_000L) return false
            return true
        }
    }
}
