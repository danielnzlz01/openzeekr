package com.openzeekr.app.autosunshade

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.SharedPreferences
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

data class AutoSunshadeConfig(
    val enabled: Boolean = false,
    /** Offset applied to Sunrise (close) in minutes (-60..+60). */
    val sunriseOffsetMin: Int = 0,
    /** Offset applied to Sunset (open) in minutes (-60..+60). */
    val sunsetOffsetMin: Int = 0,
    /**
     * Re-open on every nighttime Bluetooth connect (essential on Zeekr 7X because locking the car
     * automatically closes the sunshade) and catch up missed sunrise closes on BT events.
     */
    val btCatchUpEnabled: Boolean = true,
    /**
     * When `true` (and [btCatchUpEnabled] is `true`), connecting to car Bluetooth during daylight
     * checks Open-Meteo cloud cover / precipitation and opens the sunshade when overcast, foggy,
     * or rainy (soft light without solar heating).
     */
    val cloudyDayOpenEnabled: Boolean = true,
    /** Minimum cloud cover percentage (70..100, default 85%) required for dry overcast opening. */
    val cloudyMinCoverPct: Int = AutoSunshadeStore.DEFAULT_CLOUDY_MIN_PCT,
    /** Skip cloudy-day opening if cabin temperature is already >= [cloudyMaxCabinTempC] (default 30 °C). */
    val cloudySkipHotCabin: Boolean = true,
    val cloudyMaxCabinTempC: Int = AutoSunshadeStore.DEFAULT_CLOUDY_MAX_CABIN_C,
    /** Optional: skip scheduled sunrise/sunset alarms while parked inside Trusted Areas. */
    val skipTrustedAreas: Boolean = false,
    /** Cached WGS-84 coordinates (vehicle cloud GPS preferred, else Android LocationManager). */
    val cachedLat: Double? = null,
    val cachedLon: Double? = null,
    /** Period key ("YYYY-MM-DD:SUNRISE" / "YYYY-MM-DD:SUNSET") of last completed solar action. */
    val lastCompletedPeriodKey: String = "",
    /** Tracks if the sunshade was opened for cloudy weather during a daytime period ("YYYY-MM-DD:SUNRISE"). */
    val openedForCloudsPeriodKey: String = "",
    /** Human-readable status of the most recent automation run (shown in the Schedule card). */
    val lastActionSummary: String = "",
    val lastActionAtMs: Long = 0L,
)

sealed interface DaytimeBtDecision {
    data class OpenForCloudySky(val sky: CloudySkyClient.SkySnapshot) : DaytimeBtDecision
    data object CloseSunnyAfterCloudyOpen : DaytimeBtDecision
    data object CloseMissedSunrise : DaytimeBtDecision
    data class SkipHotCabin(
        val cabinTempC: Int,
        val maxCabinTempC: Int,
        val closeMissedSunrise: Boolean,
    ) : DaytimeBtDecision
    data object NoActionNeeded : DaytimeBtDecision
}

/**
 * Isolated preferences store for Auto Sunshade (Sunrise / Sunset + Cloudy Daylight Open),
 * completely separate from upstream `ConfigStore` so future rebases stay conflict-free.
 */
class AutoSunshadeStore private constructor(private val prefs: SharedPreferences) {

    private val _state = MutableStateFlow(read())
    val state: StateFlow<AutoSunshadeConfig> = _state.asStateFlow()

    fun current(): AutoSunshadeConfig = _state.value

    fun update(transform: (AutoSunshadeConfig) -> AutoSunshadeConfig): AutoSunshadeConfig {
        val next = sanitize(transform(_state.value))
        write(next)
        _state.value = next
        return next
    }

    fun cacheLocation(lat: Double, lon: Double) {
        if (!SolarCalculator.isValidCoordinate(lat, lon)) return
        val cur = _state.value
        if (cur.cachedLat == lat && cur.cachedLon == lon) return
        update { it.copy(cachedLat = lat, cachedLon = lon) }
    }

    fun recordOutcome(
        summary: String,
        completedPeriodKey: String? = null,
        openedForCloudsPeriodKey: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        update { cur ->
            cur.copy(
                lastCompletedPeriodKey = completedPeriodKey ?: cur.lastCompletedPeriodKey,
                openedForCloudsPeriodKey = openedForCloudsPeriodKey ?: cur.openedForCloudsPeriodKey,
                lastActionSummary = summary,
                lastActionAtMs = nowMs,
            )
        }
    }

    fun setCarBtConnected(connected: Boolean) {
        prefs.edit().putBoolean(K_CAR_BT_CONNECTED, connected).apply()
    }

    /**
     * True if Bluetooth is currently on and the phone has an active connection to the car.
     * Used so Sunset timers only actuate when you're actually driving across sunset (avoiding
     * wasted parked motor cycles).
     */
    fun isCarBtCurrentlyConnected(context: Context): Boolean {
        val appCtx = context.applicationContext
        val mgr = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        if (mgr?.adapter?.isEnabled != true) return false
        return prefs.getBoolean(K_CAR_BT_CONNECTED, false) ||
            BtAutoSentryStore.get(appCtx).isTargetDeviceConnected(appCtx)
    }

    /**
     * 3-minute per-MAC debounce for BT-connect actions so multi-profile Bluetooth reconnect bursts
     * (HFP + A2DP) don't send duplicate commands. Cleared immediately on `ACTION_ACL_DISCONNECTED`.
     */
    fun tryAcquireBtConnectDebounce(mac: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val key = btConnectKey(mac)
        val last = prefs.getLong(key, 0L)
        if (last > 0L && (nowMs - last) in 0 until BT_CONNECT_DEBOUNCE_MS) {
            return false
        }
        prefs.edit().putLong(key, nowMs).apply()
        return true
    }

    fun clearBtConnectDebounce(mac: String) {
        prefs.edit().remove(btConnectKey(mac)).apply()
    }

    private fun btConnectKey(mac: String): String =
        "bt_connect_ts_" + mac.trim().uppercase().replace(":", "_")

    private fun read(): AutoSunshadeConfig {
        val hasLat = prefs.contains(K_CACHED_LAT) && prefs.contains(K_CACHED_LON)
        val lat = if (hasLat) Double.fromBits(prefs.getLong(K_CACHED_LAT, 0L)) else null
        val lon = if (hasLat) Double.fromBits(prefs.getLong(K_CACHED_LON, 0L)) else null
        val validLoc = lat != null && lon != null && SolarCalculator.isValidCoordinate(lat, lon)
        return sanitize(
            AutoSunshadeConfig(
                enabled = prefs.getBoolean(K_ENABLED, false),
                sunriseOffsetMin = prefs.getInt(K_SUNRISE_OFFSET, 0),
                sunsetOffsetMin = prefs.getInt(K_SUNSET_OFFSET, 0),
                btCatchUpEnabled = prefs.getBoolean(K_BT_CATCHUP, true),
                cloudyDayOpenEnabled = prefs.getBoolean(K_CLOUDY_OPEN, true),
                cloudyMinCoverPct = prefs.getInt(K_CLOUDY_MIN_PCT, DEFAULT_CLOUDY_MIN_PCT),
                cloudySkipHotCabin = prefs.getBoolean(K_CLOUDY_SKIP_HOT, true),
                cloudyMaxCabinTempC = prefs.getInt(K_CLOUDY_MAX_CABIN_C, DEFAULT_CLOUDY_MAX_CABIN_C),
                skipTrustedAreas = prefs.getBoolean(K_SKIP_TRUSTED, false),
                cachedLat = if (validLoc) lat else null,
                cachedLon = if (validLoc) lon else null,
                lastCompletedPeriodKey = prefs.getString(K_LAST_PERIOD, "").orEmpty(),
                openedForCloudsPeriodKey = prefs.getString(K_OPENED_CLOUDS_PERIOD, "").orEmpty(),
                lastActionSummary = prefs.getString(K_LAST_SUMMARY, "").orEmpty(),
                lastActionAtMs = prefs.getLong(K_LAST_AT_MS, 0L),
            ),
        )
    }

    private fun write(c: AutoSunshadeConfig) {
        prefs.edit().apply {
            putBoolean(K_ENABLED, c.enabled)
            putInt(K_SUNRISE_OFFSET, c.sunriseOffsetMin)
            putInt(K_SUNSET_OFFSET, c.sunsetOffsetMin)
            putBoolean(K_BT_CATCHUP, c.btCatchUpEnabled)
            putBoolean(K_CLOUDY_OPEN, c.cloudyDayOpenEnabled)
            putInt(K_CLOUDY_MIN_PCT, c.cloudyMinCoverPct)
            putBoolean(K_CLOUDY_SKIP_HOT, c.cloudySkipHotCabin)
            putInt(K_CLOUDY_MAX_CABIN_C, c.cloudyMaxCabinTempC)
            putBoolean(K_SKIP_TRUSTED, c.skipTrustedAreas)
            if (c.cachedLat != null && c.cachedLon != null) {
                putLong(K_CACHED_LAT, c.cachedLat.toBits())
                putLong(K_CACHED_LON, c.cachedLon.toBits())
            } else {
                remove(K_CACHED_LAT)
                remove(K_CACHED_LON)
            }
            putString(K_LAST_PERIOD, c.lastCompletedPeriodKey)
            putString(K_OPENED_CLOUDS_PERIOD, c.openedForCloudsPeriodKey)
            putString(K_LAST_SUMMARY, c.lastActionSummary)
            putLong(K_LAST_AT_MS, c.lastActionAtMs)
        }.apply()
    }

    companion object {
        const val MIN_OFFSET_MIN = -60
        const val MAX_OFFSET_MIN = 60
        const val MIN_CLOUDY_PCT = 70
        const val MAX_CLOUDY_PCT = 100
        const val DEFAULT_CLOUDY_MIN_PCT = 85
        const val DEFAULT_CLOUDY_MAX_CABIN_C = 30
        const val BT_CONNECT_DEBOUNCE_MS = 180_000L // 3 minutes (reset on disconnect)
        const val MIN_SOC_PERCENT = 15

        private const val PREFS_NAME = "openzeekr_auto_sunshade.prefs"
        private const val K_ENABLED = "enabled"
        private const val K_SUNRISE_OFFSET = "sunrise_offset_min"
        private const val K_SUNSET_OFFSET = "sunset_offset_min"
        private const val K_BT_CATCHUP = "bt_catchup_enabled"
        private const val K_CLOUDY_OPEN = "cloudy_day_open_enabled"
        private const val K_CLOUDY_MIN_PCT = "cloudy_min_cover_pct"
        private const val K_CLOUDY_SKIP_HOT = "cloudy_skip_hot_cabin"
        private const val K_CLOUDY_MAX_CABIN_C = "cloudy_max_cabin_c"
        private const val K_SKIP_TRUSTED = "skip_trusted_areas"
        private const val K_CACHED_LAT = "cached_lat_bits"
        private const val K_CACHED_LON = "cached_lon_bits"
        private const val K_LAST_PERIOD = "last_completed_period"
        private const val K_OPENED_CLOUDS_PERIOD = "opened_for_clouds_period"
        private const val K_LAST_SUMMARY = "last_action_summary"
        private const val K_LAST_AT_MS = "last_action_at_ms"
        private const val K_CAR_BT_CONNECTED = "car_bt_connected"

        @Volatile private var INSTANCE: AutoSunshadeStore? = null

        fun get(context: Context): AutoSunshadeStore =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: AutoSunshadeStore(
                    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                ).also { INSTANCE = it }
            }

        internal fun sanitize(c: AutoSunshadeConfig): AutoSunshadeConfig = c.copy(
            sunriseOffsetMin = c.sunriseOffsetMin.coerceIn(MIN_OFFSET_MIN, MAX_OFFSET_MIN),
            sunsetOffsetMin = c.sunsetOffsetMin.coerceIn(MIN_OFFSET_MIN, MAX_OFFSET_MIN),
            cloudyMinCoverPct = c.cloudyMinCoverPct.coerceIn(MIN_CLOUDY_PCT, MAX_CLOUDY_PCT),
            cloudyMaxCabinTempC = c.cloudyMaxCabinTempC.coerceIn(24, 38),
            cachedLat = c.cachedLat?.takeIf { c.cachedLon != null && SolarCalculator.isValidCoordinate(it, c.cachedLon) },
            cachedLon = c.cachedLon?.takeIf { c.cachedLat != null && SolarCalculator.isValidCoordinate(c.cachedLat, it) },
        )

        /**
         * Pure decision helper shared between [AutoSunshadeWorker] and JVM unit tests for baseline
         * sunrise/sunset schedule & catch-up (when cloudy-daylight override is not active).
         *
         * Sunset `SOLAR_ALARM` opens **only** when [isCarBtConnected] is `true` (driving across
         * sunset) so a parked car never wastes motor cycles or cloud wakeups; subsequent night
         * drives still open immediately on `BT_CONNECT`.
         */
        internal fun shouldDispatch(
            trigger: TriggerSource,
            desiredAction: SolarCalculator.SunshadeAction,
            currentPeriodKey: String,
            lastCompletedPeriodKey: String,
            isCarBtConnected: Boolean = true,
        ): Boolean = when (trigger) {
            TriggerSource.SOLAR_ALARM -> when (desiredAction) {
                SolarCalculator.SunshadeAction.OPEN ->
                    isCarBtConnected && currentPeriodKey != lastCompletedPeriodKey
                SolarCalculator.SunshadeAction.CLOSE ->
                    currentPeriodKey != lastCompletedPeriodKey
            }
            TriggerSource.BT_CONNECT -> when (desiredAction) {
                SolarCalculator.SunshadeAction.OPEN -> true
                SolarCalculator.SunshadeAction.CLOSE -> currentPeriodKey != lastCompletedPeriodKey
            }
            TriggerSource.BT_DISCONNECT -> when (desiredAction) {
                SolarCalculator.SunshadeAction.OPEN -> false
                SolarCalculator.SunshadeAction.CLOSE -> currentPeriodKey != lastCompletedPeriodKey
            }
            TriggerSource.MANUAL -> true
        }

        /**
         * Returns `true` at Sunrise when the car is parked and locked (`centralLockingStatus == "1"`):
         * because locking the Zeekr 7X auto-closes the sunshade and Sunset no longer opens it while
         * parked, skipping `SUNSHADE_CLOSE` avoids an unnecessary wakeup and motor cycle.
         */
        internal fun shouldSkipParkedLockedSunrise(
            trigger: TriggerSource,
            effectiveAction: SolarCalculator.SunshadeAction,
            isCarBtConnected: Boolean,
            centralLockingStatus: String?,
        ): Boolean = trigger == TriggerSource.SOLAR_ALARM &&
            effectiveAction == SolarCalculator.SunshadeAction.CLOSE &&
            !isCarBtConnected &&
            centralLockingStatus == "1"

        /**
         * Pure evaluation for daytime (`SunshadeAction.CLOSE`) `BT_CONNECT` when
         * [AutoSunshadeConfig.cloudyDayOpenEnabled] is enabled.
         */
        internal fun resolveDaytimeBtConnect(
            cfg: AutoSunshadeConfig,
            currentPeriodKey: String,
            interiorTempC: Double?,
            sky: CloudySkyClient.SkySnapshot?,
        ): DaytimeBtDecision {
            val missedSunrise = currentPeriodKey != cfg.lastCompletedPeriodKey
            val wasOpenedForClouds = cfg.openedForCloudsPeriodKey == currentPeriodKey

            if (!cfg.cloudyDayOpenEnabled) {
                return if (missedSunrise) DaytimeBtDecision.CloseMissedSunrise else DaytimeBtDecision.NoActionNeeded
            }

            if (cfg.cloudySkipHotCabin && interiorTempC != null && !interiorTempC.isNaN() &&
                interiorTempC >= cfg.cloudyMaxCabinTempC.toDouble()
            ) {
                return DaytimeBtDecision.SkipHotCabin(
                    cabinTempC = interiorTempC.roundToInt(),
                    maxCabinTempC = cfg.cloudyMaxCabinTempC,
                    closeMissedSunrise = missedSunrise || wasOpenedForClouds,
                )
            }

            if (CloudySkyClient.isSkyCloudyForOpen(sky, cfg.cloudyMinCoverPct)) {
                return DaytimeBtDecision.OpenForCloudySky(sky!!)
            }

            return when {
                wasOpenedForClouds -> DaytimeBtDecision.CloseSunnyAfterCloudyOpen
                missedSunrise -> DaytimeBtDecision.CloseMissedSunrise
                else -> DaytimeBtDecision.NoActionNeeded
            }
        }
    }
}

enum class TriggerSource {
    SOLAR_ALARM,
    BT_CONNECT,
    BT_DISCONNECT,
    MANUAL,
}
