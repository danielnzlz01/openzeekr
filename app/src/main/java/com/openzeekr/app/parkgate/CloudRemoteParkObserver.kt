package com.openzeekr.app.parkgate

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.openzeekr.app.Deps
import com.openzeekr.app.DepsHolder
import com.openzeekr.app.MainActivity
import com.openzeekr.app.R
import com.openzeekr.app.autosunshade.AutoSunshadeStore
import com.openzeekr.app.autosunshade.AutoSunshadeWorker
import com.openzeekr.app.btautosentry.BtAutoSentryLocation
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.btautosentry.SentryLockWidget
import com.openzeekr.app.carbridge.CarBridgeStore
import com.openzeekr.app.carbridge.TelemetryMerger
import com.openzeekr.app.carlogs.CarLogsSyncWorker
import com.openzeekr.app.net.model.VehicleStatusBean
import com.openzeekr.app.overheat.CabinOverheatStore
import com.openzeekr.app.overheat.CabinOverheatWorker
import com.openzeekr.app.parkeddrain.ParkedDrainStore
import com.openzeekr.app.parkeddrain.ParkedDrainWorker
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.resilience.AutomationStatusNotifier
import com.openzeekr.app.resilience.CloudCommandChain
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.sentryntfy.SentryNtfyWorker
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.CarNotifier
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.delay
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Zero-wake Zeekr Cloud observer for **remote drivers** (e.g., family member driving without the
 * owner's phone when `zeekr-shortcut-car` isn't running on the head unit).
 *
 * Uses `TspApi.vehicleStatus(latest = "false")` — Zeekr Cloud's server-cached T-Box snapshot — so
 * periodic idle checks incur **zero 12V car wakeups**.
 *
 * When a remote drive transitions to a fresh parked stop:
 *  - Evaluates Trusted Areas strictly via **car Cloud GPS** (fail-closed; never uses the phone's
 *    location at home).
 *  - Arms **Auto-Sentry** (`Command.SENTINEL_ON`) if locked outside Trusted Areas and not already
 *    armed (posting a single useful confirmation notification).
 *  - If parked, closed, and **left unlocked outside Trusted Areas** for >= 5 min, posts one
 *    actionable notification with a 1-tap **Lock + Sentry** button (silent inside Trusted Areas).
 *  - Coordinates **Cabin Overheat watch**, **Parked Drain baseline**, **Sentry ntfy watch**,
 *    **Cloud Journey Trip backfill**, and **Auto-Sunshade parked catch-up**.
 */
class CloudRemoteParkObserverWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val deps = (applicationContext as? DepsHolder)?.deps ?: return Result.failure()
        val secrets = deps.config.current()
        if (secrets.vin.isBlank() || !secrets.cloudReady) return Result.success()

        // Stand down completely while the owner's phone is in the car (BT connected) or Valet Mode
        // already owns Cloud polling.
        if (BtAutoSentryStore.get(applicationContext).isTargetDeviceConnected(applicationContext)) {
            return Result.success()
        }
        if (ValetModeStore.get(applicationContext).current().isValetActive) {
            return Result.success()
        }
        if (!CloudRemoteParkObserver.anyCloudFallbackFeatureEnabled(applicationContext)) {
            return Result.success()
        }

        val status = when (val st = deps.control.status()) {
            is CallResult.Ok -> st.value
            is CallResult.Err -> {
                Logx.d("remotepark", "cloud observer status unavailable: ${st.message}")
                return Result.success()
            }
        }

        CloudRemoteParkObserver.processCloudStatus(applicationContext, deps, status)
        return Result.success()
    }
}

object CloudRemoteParkObserver {

    private const val PREFS_NAME = "oz_cloud_remote_park_v1"
    private const val K_WAS_DRIVING = "was_driving"
    private const val K_LAST_ODO = "last_odo"
    private const val K_LAST_PARK_MS = "last_park_ms"
    private const val K_HANDLED_PARK_KEY = "handled_park_key"
    private const val K_UNLOCKED_SINCE_MS = "unlocked_since_ms"
    private const val K_UNLOCKED_ALERT_KEY = "unlocked_alert_key"
    private const val K_LAST_LOCAL_BT_MS = "last_local_bt_ms"
    private const val K_LAST_REMOTE_DRIVE_MS = "last_remote_drive_ms"
    private const val K_NOTIFIED_REMOTE_DRIVE = "notified_remote_drive"

    private const val WORK_PERIODIC = "oz_cloud_remote_park_periodic"
    private const val WORK_ACTIVE_DRIVE = "oz_cloud_remote_park_active_drive"

    internal const val NOTIF_ID_REMOTE_SENTRY = 0x5E71
    internal const val NOTIF_ID_REMOTE_UNLOCKED = 0x5E72
    internal const val NOTIF_ID_REMOTE_DRIVE = 0x5E74
    private const val REQ_REMOTE_LOCK_SENTRY = 0x5E73

    internal const val FRESH_PARK_WINDOW_MS = 25 * 60_000L
    internal const val REMOTE_UNLOCKED_ALERT_DELAY_MS = 5 * 60_000L
    internal const val LOCAL_BT_SUPPRESS_WINDOW_MS = 8 * 60_000L
    private const val ACTIVE_DRIVE_RECHECK_MIN = 3L

    data class PersistedState(
        val wasDriving: Boolean = false,
        val lastOdoKm: Int = -1,
        val lastParkMs: Long = 0L,
        val handledParkKey: String = "",
        val unlockedSinceMs: Long = 0L,
        val unlockedAlertedParkKey: String = "",
        val lastLocalBtActivityMs: Long = 0L,
        val notifiedRemoteDrive: Boolean = false,
    )

    sealed interface TransitionAction {
        data object None : TransitionAction
        /** Car is actively moving/driving remotely -> schedule fast 3-min check; [notifyStarted] is true once per drive. */
        data class TrackActiveRemoteDrive(val notifyStarted: Boolean = false) : TransitionAction
        /** Fresh locked & closed remote park -> run Cloud Auto-Sentry + parked watches + trip backfill. */
        data class HandleNewLockedPark(val parkKey: String, val parkTimeMs: Long) : TransitionAction
        /** Remote park settled unlocked & closed for >= 5 min -> check zone & alert if outside Trusted Area. */
        data class CheckRemoteUnlockedAlert(val parkKey: String) : TransitionAction
        /** Remote park is unlocked/open and still settling -> re-check in 3 min. */
        data object WaitSettlingUnlocked : TransitionAction
    }

    data class TransitionResult(
        val nextState: PersistedState,
        val action: TransitionAction,
    )

    internal fun buildParkKey(parkTimeMs: Long, odoKm: Int?): String {
        val bucketMin = if (parkTimeMs > 0L) parkTimeMs / 60_000L else 0L
        return "${bucketMin}_${odoKm ?: -1}"
    }

    /**
     * Pure deterministic transition engine for remote-driver Cloud status snapshots (unit-tested).
     */
    internal fun evaluateTransition(
        prev: PersistedState,
        snap: CarParkSnapshot,
        parkTimeMs: Long,
        nowMs: Long,
        phoneBtConnected: Boolean,
    ): TransitionResult {
        val odoInt = snap.odometerKm?.roundToInt() ?: -1
        if (phoneBtConnected) {
            val parkKey = if (snap.isParkedAndClosed) buildParkKey(parkTimeMs, odoInt.takeIf { it > 0 }) else prev.handledParkKey
            return TransitionResult(
                nextState = prev.copy(
                    wasDriving = snap.isMovingOrActive,
                    lastOdoKm = if (odoInt > 0) odoInt else prev.lastOdoKm,
                    lastParkMs = if (parkTimeMs > 0L) parkTimeMs else prev.lastParkMs,
                    handledParkKey = parkKey,
                    unlockedSinceMs = 0L,
                    lastLocalBtActivityMs = nowMs,
                    notifiedRemoteDrive = false,
                ),
                action = TransitionAction.None,
            )
        }

        // Suppress right after local BT disconnect so ParkGateWorker owns the owner's own park cleanly.
        val recentLocalBt = prev.lastLocalBtActivityMs > 0L &&
            (nowMs - prev.lastLocalBtActivityMs) in 0L..LOCAL_BT_SUPPRESS_WINDOW_MS

        if (snap.isMovingOrActive) {
            val shouldNotifyStart = !recentLocalBt && !prev.wasDriving && !prev.notifiedRemoteDrive
            return TransitionResult(
                nextState = prev.copy(
                    wasDriving = true,
                    lastOdoKm = if (odoInt > 0) odoInt else prev.lastOdoKm,
                    unlockedSinceMs = 0L,
                    notifiedRemoteDrive = prev.notifiedRemoteDrive || shouldNotifyStart,
                ),
                action = if (recentLocalBt) TransitionAction.None else TransitionAction.TrackActiveRemoteDrive(notifyStarted = shouldNotifyStart),
            )
        }

        // Vehicle is stationary / not active.
        val odoAdvanced = prev.lastOdoKm > 0 && odoInt > prev.lastOdoKm
        val parkTimeAdvanced = parkTimeMs > 0L && prev.lastParkMs > 0L && parkTimeMs > prev.lastParkMs + 60_000L
        val effectiveParkMs = when {
            parkTimeMs in (nowMs - 24 * 3600_000L)..(nowMs + 5 * 60_000L) -> parkTimeMs
            prev.wasDriving -> nowMs
            else -> prev.lastParkMs
        }
        val parkKey = buildParkKey(effectiveParkMs, odoInt.takeIf { it > 0 })

        // First-ever observation without prior baseline: seed state silently without arming on an old park.
        if (prev.lastOdoKm < 0 && prev.lastParkMs <= 0L && !prev.wasDriving) {
            return TransitionResult(
                nextState = prev.copy(
                    wasDriving = false,
                    lastOdoKm = odoInt,
                    lastParkMs = effectiveParkMs,
                    handledParkKey = parkKey,
                    unlockedSinceMs = 0L,
                    notifiedRemoteDrive = false,
                ),
                action = TransitionAction.None,
            )
        }

        val isNewPark = (prev.wasDriving || odoAdvanced || parkTimeAdvanced) && parkKey != prev.handledParkKey
        val parkAgeMs = if (effectiveParkMs > 0L) (nowMs - effectiveParkMs).coerceAtLeast(0L) else 0L
        val parkIsFresh = prev.wasDriving || parkAgeMs <= FRESH_PARK_WINDOW_MS

        if (snap.locked && snap.isParkedAndClosed) {
            val next = prev.copy(
                wasDriving = false,
                lastOdoKm = if (odoInt > 0) odoInt else prev.lastOdoKm,
                lastParkMs = if (effectiveParkMs > 0L) effectiveParkMs else prev.lastParkMs,
                handledParkKey = parkKey,
                unlockedSinceMs = 0L,
                notifiedRemoteDrive = false,
            )
            return if (isNewPark && parkIsFresh && !recentLocalBt) {
                TransitionResult(next, TransitionAction.HandleNewLockedPark(parkKey, effectiveParkMs.takeIf { it > 0L } ?: nowMs))
            } else {
                TransitionResult(next, TransitionAction.None)
            }
        }

        // Parked, closed, UNLOCKED after a remote drive -> wait 5 min before posting an actionable alert.
        if (!snap.locked && snap.isParkedAndClosed && isNewPark && parkIsFresh && !recentLocalBt) {
            val since = if (prev.unlockedSinceMs > 0L) prev.unlockedSinceMs else nowMs
            val unlockedForMs = (nowMs - since).coerceAtLeast(0L)
            return if (unlockedForMs >= REMOTE_UNLOCKED_ALERT_DELAY_MS && parkKey != prev.unlockedAlertedParkKey) {
                TransitionResult(
                    nextState = prev.copy(
                        lastOdoKm = if (odoInt > 0) odoInt else prev.lastOdoKm,
                        lastParkMs = if (effectiveParkMs > 0L) effectiveParkMs else prev.lastParkMs,
                        unlockedSinceMs = since,
                        unlockedAlertedParkKey = parkKey,
                        notifiedRemoteDrive = false,
                    ),
                    action = TransitionAction.CheckRemoteUnlockedAlert(parkKey),
                )
            } else {
                TransitionResult(
                    nextState = prev.copy(
                        lastOdoKm = if (odoInt > 0) odoInt else prev.lastOdoKm,
                        lastParkMs = if (effectiveParkMs > 0L) effectiveParkMs else prev.lastParkMs,
                        unlockedSinceMs = since,
                        notifiedRemoteDrive = false,
                    ),
                    action = TransitionAction.WaitSettlingUnlocked,
                )
            }
        }

        return TransitionResult(
            nextState = prev.copy(
                lastOdoKm = if (odoInt > 0) odoInt else prev.lastOdoKm,
                lastParkMs = if (effectiveParkMs > 0L) effectiveParkMs else prev.lastParkMs,
                notifiedRemoteDrive = false,
            ),
            action = if (prev.wasDriving && !recentLocalBt) TransitionAction.WaitSettlingUnlocked else TransitionAction.None,
        )
    }

    fun anyCloudFallbackFeatureEnabled(context: Context): Boolean {
        val appCtx = context.applicationContext
        val btSentry = BtAutoSentryStore.get(appCtx).current().enabled
        val overheat = CabinOverheatStore.get(appCtx).current().enabled
        val drain = ParkedDrainStore.get(appCtx).current().enabled
        val sunshade = AutoSunshadeStore.get(appCtx).current().enabled
        val ntfy = SentryNtfyStore.get(appCtx).current().let { it.enabled && it.isConfigured }
        return btSentry || overheat || drain || sunshade || ntfy
    }

    private const val K_OWNER_NEARBY_MS_CSV = "owner_nearby_ms_csv"
    internal const val GUEST_GPS_OWNER_THRESHOLD_M = 50.0
    private const val OWNER_NEARBY_WINDOW_SLACK_MS = 10 * 60_000L

    enum class GuestGpsVerdict {
        OWNER_NEARBY,
        GUEST_CONFIRMED,
        UNKNOWN_GPS,
    }

    /**
     * Pure GPS separation check to avoid false Guest Drive alerts when the owner drives with
     * phone Bluetooth turned off: if phone and car are within [thresholdMeters] (default 50 m),
     * treat as [GuestGpsVerdict.OWNER_NEARBY]; if farther, [GuestGpsVerdict.GUEST_CONFIRMED].
     */
    internal fun evaluateGuestDriveGpsGuard(
        phoneLat: Double?,
        phoneLon: Double?,
        carLat: Double?,
        carLon: Double?,
        thresholdMeters: Double = GUEST_GPS_OWNER_THRESHOLD_M,
    ): GuestGpsVerdict {
        if (phoneLat == null || phoneLon == null || carLat == null || carLon == null) {
            return GuestGpsVerdict.UNKNOWN_GPS
        }
        if (!BtAutoSentryLocation.isValidLatLng(phoneLat, phoneLon) ||
            !BtAutoSentryLocation.isValidLatLng(carLat, carLon)
        ) {
            return GuestGpsVerdict.UNKNOWN_GPS
        }
        val distM = BtAutoSentryLocation.distanceMeters(phoneLat, phoneLon, carLat, carLon)
        return if (distM <= thresholdMeters) GuestGpsVerdict.OWNER_NEARBY else GuestGpsVerdict.GUEST_CONFIRMED
    }

    /** Records an instant when the owner's phone was confirmed near/in the car (BT connect or <= 50 m GPS). */
    fun noteOwnerNearbyActivity(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = parseOwnerNearbyTimestamps(prefs.getString(K_OWNER_NEARBY_MS_CSV, "").orEmpty())
        val updated = (existing + nowMs).distinct().sorted().takeLast(16)
        prefs.edit()
            .putString(K_OWNER_NEARBY_MS_CSV, updated.joinToString(","))
            .apply()
    }

    /** True if owner BT or <= 50 m phone GPS confirmed owner presence during `[tripStartSec, tripEndSec]`. */
    fun wasOwnerNearbyDuring(context: Context, tripStartSec: Long, tripEndSec: Long): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val stamps = parseOwnerNearbyTimestamps(prefs.getString(K_OWNER_NEARBY_MS_CSV, "").orEmpty())
        val lastBt = prefs.getLong(K_LAST_LOCAL_BT_MS, 0L)
        return matchesOwnerNearbyWindow(stamps, lastBt, tripStartSec, tripEndSec)
    }

    internal fun matchesOwnerNearbyWindow(
        ownerNearbyStampsMs: List<Long>,
        lastLocalBtMs: Long,
        tripStartSec: Long,
        tripEndSec: Long,
    ): Boolean {
        if (tripStartSec <= 0L || tripEndSec < tripStartSec) return false
        val winStart = tripStartSec * 1000L - OWNER_NEARBY_WINDOW_SLACK_MS
        val winEnd = tripEndSec * 1000L + OWNER_NEARBY_WINDOW_SLACK_MS
        if (lastLocalBtMs in winStart..winEnd) return true
        return ownerNearbyStampsMs.any { it in winStart..winEnd }
    }

    private fun parseOwnerNearbyTimestamps(raw: String): List<Long> =
        raw.split(",").mapNotNull { it.trim().toLongOrNull()?.takeIf { v -> v > 0L } }

    /** Records local owner BT connect/disconnect so CloudRemoteParkObserver defers to ParkGateWorker. */
    fun noteLocalBtActivity(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putLong(K_LAST_LOCAL_BT_MS, nowMs)
            .putLong(K_UNLOCKED_SINCE_MS, 0L)
            .putBoolean(K_NOTIFIED_REMOTE_DRIVE, false)
            .apply()
        noteOwnerNearbyActivity(appCtx, nowMs)
        WorkManager.getInstance(appCtx).cancelUniqueWork(WORK_ACTIVE_DRIVE)
        // Late BT connect while driving immediately dismisses any live "Guest drive started" alert.
        runCatching {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIF_ID_REMOTE_DRIVE)
        }
    }

    /** Epoch ms of the most recent local owner BT connect/disconnect with the car (0 if unknown). */
    fun lastLocalBtActivityMs(context: Context): Long =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(K_LAST_LOCAL_BT_MS, 0L)

    /** Records that a remote driver moved/parked the car without the owner's phone connected. */
    fun noteRemoteDriveActivity(context: Context, nowMs: Long = System.currentTimeMillis()) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(K_LAST_REMOTE_DRIVE_MS, nowMs)
            .apply()
    }

    /** True if a remote drive was observed AFTER the owner's most recent local BT session. */
    fun hadRemoteDriveSinceLocalBt(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val remoteMs = prefs.getLong(K_LAST_REMOTE_DRIVE_MS, 0L)
        if (remoteMs <= 0L) return false
        val localMs = prefs.getLong(K_LAST_LOCAL_BT_MS, 0L)
        return remoteMs > localMs
    }

    /** Schedules (or cancels) the zero-wake 15-min periodic Cloud observer. */
    fun syncSchedule(context: Context) {
        val appCtx = context.applicationContext
        val wm = WorkManager.getInstance(appCtx)
        val deps = (appCtx as? DepsHolder)?.deps
        val cloudReady = deps?.config?.current()?.let { it.vin.isNotBlank() && it.cloudReady } == true
        if (!cloudReady || !anyCloudFallbackFeatureEnabled(appCtx)) {
            wm.cancelUniqueWork(WORK_PERIODIC)
            wm.cancelUniqueWork(WORK_ACTIVE_DRIVE)
            return
        }
        val req = PeriodicWorkRequestBuilder<CloudRemoteParkObserverWorker>(15, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .build()
        wm.enqueueUniquePeriodicWork(WORK_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    private fun enqueueActiveDriveRecheck(context: Context, delayMin: Long = ACTIVE_DRIVE_RECHECK_MIN) {
        val req = OneTimeWorkRequestBuilder<CloudRemoteParkObserverWorker>()
            .setInitialDelay(delayMin.coerceAtLeast(1L), TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(WORK_ACTIVE_DRIVE, ExistingWorkPolicy.REPLACE, req)
    }

    /** Passive hook invoked whenever foreground `VehicleStatusHolder` receives a fresh Cloud status. Returns true when handled. */
    suspend fun onPassiveCloudStatus(context: Context, deps: Deps, status: VehicleStatusBean): Boolean {
        val appCtx = context.applicationContext
        if (ValetModeStore.get(appCtx).current().isValetActive) return false
        if (!anyCloudFallbackFeatureEnabled(appCtx)) return false
        processCloudStatus(appCtx, deps, status)
        return true
    }

    private val processMutex = kotlinx.coroutines.sync.Mutex()

    suspend fun processCloudStatus(context: Context, deps: Deps, status: VehicleStatusBean) {
        processMutex.lock()
        try {
            processCloudStatusLocked(context, deps, status)
        } finally {
            processMutex.unlock()
        }
    }

    private suspend fun processCloudStatusLocked(context: Context, deps: Deps, status: VehicleStatusBean) {
        val appCtx = context.applicationContext
        val btConnected = BtAutoSentryStore.get(appCtx).isTargetDeviceConnected(appCtx)
        val nowMs = System.currentTimeMillis()
        val snap = ValetModeStore.extractSnapshot(status)
        val rawParkMs = status.parkTimeMs?.let { TelemetryMerger.normalizeCloudTimestampMs(it, 0L) } ?: 0L

        val prev = readState(appCtx)
        val transition = evaluateTransition(
            prev = prev,
            snap = snap,
            parkTimeMs = rawParkMs,
            nowMs = nowMs,
            phoneBtConnected = btConnected,
        )
        writeState(appCtx, transition.nextState)

        // Passively keep Parked Drain accurate (closes stale park if car started driving remotely).
        ParkedDrainWorker.onLiveStatus(appCtx, status)

        // Persist live driving breadcrumbs, drive origin, and last-parked anchor across tab switches & background polls.
        val cloudPos = status.basicVehicleStatus?.position
        com.openzeekr.app.ui.LiveDriveTrailStore.get(appCtx).onVehicleSnapshot(
            lat = cloudPos?.latitude,
            lng = cloudPos?.longitude,
            isDriving = snap.isMovingOrActive,
            locked = snap.locked,
            parkedSinceMs = rawParkMs.takeIf { it > 0L },
            nowMs = nowMs,
        )

        when (val act = transition.action) {
            TransitionAction.None -> Unit

            is TransitionAction.TrackActiveRemoteDrive -> {
                val rawLat = cloudPos?.latitude
                val rawLon = cloudPos?.longitude
                val validCarCoords = rawLat != null && rawLon != null && BtAutoSentryLocation.isValidLatLng(rawLat, rawLon)
                val carLat = if (validCarCoords) rawLat else null
                val carLon = if (validCarCoords) rawLon else null
                val phoneFix = if (carLat != null && carLon != null) {
                    BtAutoSentryLocation.lastKnownPhoneLocation(appCtx)
                        ?: BtAutoSentryLocation.phoneLocation(appCtx)
                } else {
                    null
                }
                val gpsVerdict = evaluateGuestDriveGpsGuard(
                    phoneLat = phoneFix?.latitude,
                    phoneLon = phoneFix?.longitude,
                    carLat = carLat,
                    carLon = carLon,
                )
                if (gpsVerdict == GuestGpsVerdict.OWNER_NEARBY) {
                    noteOwnerNearbyActivity(appCtx, nowMs)
                    Logx.d("remotepark", "remote drive suppressed: owner phone within ${GUEST_GPS_OWNER_THRESHOLD_M.toInt()}m of car (BT off)")
                } else {
                    noteRemoteDriveActivity(appCtx, nowMs)
                    Logx.d("remotepark", "remote drive detected (speed=${snap.speedKmh}, odo=${snap.odometerKm}, gps=$gpsVerdict, notify=${act.notifyStarted}) -> re-checking in ${ACTIVE_DRIVE_RECHECK_MIN}m")
                    if (act.notifyStarted) {
                        val btCfg = BtAutoSentryStore.get(appCtx).current()
                        val deviceLabel = btCfg.deviceName.ifBlank { "Zeekr" }
                        val speedKmh = snap.speedKmh?.takeIf { it > 0 }
                        val body = if (speedKmh != null) {
                            appCtx.getString(R.string.remote_drive_started_speed_body, deviceLabel, speedKmh)
                        } else {
                            appCtx.getString(R.string.remote_drive_started_body, deviceLabel)
                        }
                        AutomationStatusNotifier.postCompleted(
                            context = appCtx,
                            notificationId = NOTIF_ID_REMOTE_DRIVE,
                            category = CarNotificationCategory.SECURITY,
                            title = appCtx.getString(R.string.remote_drive_started_title),
                            body = body,
                            silent = false,
                        )
                    }
                    enqueueActiveDriveRecheck(appCtx, ACTIVE_DRIVE_RECHECK_MIN)
                }
            }

            TransitionAction.WaitSettlingUnlocked -> {
                Logx.d("remotepark", "remote park settling unlocked/open -> re-checking in ${ACTIVE_DRIVE_RECHECK_MIN}m")
                enqueueActiveDriveRecheck(appCtx, ACTIVE_DRIVE_RECHECK_MIN)
            }

            is TransitionAction.HandleNewLockedPark -> {
                noteRemoteDriveActivity(appCtx, nowMs)
                handleRemoteLockedPark(appCtx, deps, status, act.parkTimeMs)
            }

            is TransitionAction.CheckRemoteUnlockedAlert -> {
                noteRemoteDriveActivity(appCtx, nowMs)
                handleRemoteUnlockedAlert(appCtx, deps, status)
            }
        }
    }

    private suspend fun handleRemoteLockedPark(
        appCtx: Context,
        deps: Deps,
        status: VehicleStatusBean,
        parkTimeMs: Long,
    ) {
        val btCfg = BtAutoSentryStore.get(appCtx).current()
        val deviceLabel = btCfg.deviceName.ifBlank { "Zeekr" }
        val zones = deps.config.current().sentryExclusionZones
        val verdict = BtAutoSentryLocation.evaluateZones(
            context = appCtx,
            status = status,
            zones = zones,
            allowPhoneFallback = false, // Strict car GPS only — owner's phone is away!
        )

        var sentryConfirmed: Boolean? = null
        val ctrlState = (deps.control.controlState() as? CallResult.Ok)?.value
        val alreadyArmed = ctrlState?.get("vstdModeState")?.trim() == "1"

        if (alreadyArmed) {
            sentryConfirmed = true
            SentryLockWidget.updateState(appCtx, armed = true)
            Logx.d("remotepark", "remote park already has Sentry ON -> coordinating watches only")
        } else if (btCfg.enabled && verdict is BtAutoSentryLocation.ZoneVerdict.OutsideZones) {
            val bridgeStore = CarBridgeStore.get(appCtx)
            if (bridgeStore.hasRecentManualSentryOff()) {
                Logx.d("remotepark", "skipping remote Auto-Sentry: car reported manual Sentry OFF")
            } else {
                when (val res = CloudCommandChain.sendCommand(deps.control, Command.SENTINEL_ON)) {
                    is CallResult.Ok -> {
                        delay(4_000L)
                        val verify = (deps.control.controlState() as? CallResult.Ok)?.value
                        val confirmed = verify?.get("vstdModeState")?.trim() == "1"
                        sentryConfirmed = confirmed
                        SentryLockWidget.updateState(appCtx, armed = true)
                        Logx.d("remotepark", "remote Auto-Sentry armed via Cloud (confirmed=$confirmed)")
                        AutomationStatusNotifier.postCompleted(
                            context = appCtx,
                            notificationId = NOTIF_ID_REMOTE_SENTRY,
                            category = CarNotificationCategory.SECURITY,
                            title = appCtx.getString(R.string.remote_park_sentry_armed_title),
                            body = appCtx.getString(R.string.remote_park_sentry_armed_body, deviceLabel),
                            silent = false,
                        )
                    }
                    is CallResult.Err -> {
                        Logx.w("remotepark", "remote Auto-Sentry Cloud arm failed: ${res.message}")
                    }
                }
            }
        } else {
            Logx.d("remotepark", "remote park Auto-Sentry skipped (enabled=${btCfg.enabled}, verdict=$verdict)")
        }

        // Coordinate parked watches for this new remote park stop.
        if (CabinOverheatStore.get(appCtx).current().enabled) {
            CabinOverheatStore.get(appCtx).resetParkedSession()
            CabinOverheatWorker.startParkedWatch(appCtx)
        }
        if (ParkedDrainStore.get(appCtx).current().enabled) {
            ParkedDrainWorker.recordBaselineFromParkGate(
                context = appCtx,
                deps = deps,
                status = status,
                startTimeMs = parkTimeMs,
                sentryConfirmed = sentryConfirmed,
            )
        }
        val ntfyCfg = SentryNtfyStore.get(appCtx).current()
        if (ntfyCfg.enabled && ntfyCfg.isConfigured) {
            SentryNtfyWorker.startParkedWatch(appCtx)
        }
        // Backfill missing trip from Zeekr Cloud Journey API if car app didn't log it.
        runCatching { CarLogsSyncWorker.backfillFromCloudJourney(appCtx, deps) }

        // If Auto-Sunshade is enabled, allow parked Cloud catch-up (e.g. daytime close after remote drive).
        if (AutoSunshadeStore.get(appCtx).current().enabled) {
            AutoSunshadeWorker.enqueueParkedRemoteCatchup(appCtx)
        }
    }

    private suspend fun handleRemoteUnlockedAlert(
        appCtx: Context,
        deps: Deps,
        status: VehicleStatusBean,
    ) {
        val btCfg = BtAutoSentryStore.get(appCtx).current()
        if (!btCfg.enabled) return
        val zones = deps.config.current().sentryExclusionZones
        val verdict = BtAutoSentryLocation.evaluateZones(
            context = appCtx,
            status = status,
            zones = zones,
            allowPhoneFallback = false,
        )
        // Stay completely silent if parked unlocked inside a Trusted Area (e.g., Home garage) or unknown GPS.
        if (verdict !is BtAutoSentryLocation.ZoneVerdict.OutsideZones) {
            Logx.d("remotepark", "remote park unlocked inside Trusted Area / unknown GPS ($verdict) -> silent")
            return
        }

        val deviceLabel = btCfg.deviceName.ifBlank { "Zeekr" }
        CarNotifier.ensureChannels(appCtx)
        val openPi = PendingIntent.getActivity(
            appCtx,
            NOTIF_ID_REMOTE_UNLOCKED,
            Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val lockPi = PendingIntent.getBroadcast(
            appCtx,
            REQ_REMOTE_LOCK_SENTRY,
            Intent(appCtx, ParkGateActionReceiver::class.java).apply {
                action = ParkGateReceiver.ACTION_LOCK_AND_SENTRY
                putExtra(ParkGateReceiver.EXTRA_DEVICE_NAME, deviceLabel)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = appCtx.getString(R.string.remote_park_unlocked_title)
        val body = appCtx.getString(R.string.remote_park_unlocked_body, deviceLabel)
        val notif = NotificationCompat.Builder(appCtx, CarNotificationCategory.SECURITY.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .addAction(
                0,
                appCtx.getString(R.string.parkgate_action_lock_and_sentry),
                lockPi,
            )
            .build()
        val mgr = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        runCatching { mgr?.notify(NOTIF_ID_REMOTE_UNLOCKED, notif) }
    }

    private fun readState(context: Context): PersistedState {
        val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return PersistedState(
            wasDriving = p.getBoolean(K_WAS_DRIVING, false),
            lastOdoKm = p.getInt(K_LAST_ODO, -1),
            lastParkMs = p.getLong(K_LAST_PARK_MS, 0L),
            handledParkKey = p.getString(K_HANDLED_PARK_KEY, "").orEmpty(),
            unlockedSinceMs = p.getLong(K_UNLOCKED_SINCE_MS, 0L),
            unlockedAlertedParkKey = p.getString(K_UNLOCKED_ALERT_KEY, "").orEmpty(),
            lastLocalBtActivityMs = p.getLong(K_LAST_LOCAL_BT_MS, 0L),
            notifiedRemoteDrive = p.getBoolean(K_NOTIFIED_REMOTE_DRIVE, false),
        )
    }

    private fun writeState(context: Context, s: PersistedState) {
        val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        p.edit()
            .putBoolean(K_WAS_DRIVING, s.wasDriving)
            .putInt(K_LAST_ODO, s.lastOdoKm)
            .putLong(K_LAST_PARK_MS, s.lastParkMs)
            .putString(K_HANDLED_PARK_KEY, s.handledParkKey)
            .putLong(K_UNLOCKED_SINCE_MS, s.unlockedSinceMs)
            .putString(K_UNLOCKED_ALERT_KEY, s.unlockedAlertedParkKey)
            .putLong(K_LAST_LOCAL_BT_MS, s.lastLocalBtActivityMs)
            .putBoolean(K_NOTIFIED_REMOTE_DRIVE, s.notifiedRemoteDrive)
            .apply()
    }
}
