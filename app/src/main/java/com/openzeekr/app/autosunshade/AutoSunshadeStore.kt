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
    /** Legacy sunrise offset (kept for CabinOverheat backward compat; sunshade uses amCloseElevDeg). */
    val sunriseOffsetMin: Int = 0,
    /** Legacy sunset offset (kept for CabinOverheat backward compat; sunshade uses pmOpenElevDeg). */
    val sunsetOffsetMin: Int = 0,
    /** Morning sun elevation cutoff in degrees (0..35°, default 12°): closes shade once sun climbs above this angle. */
    val amCloseElevDeg: Int = SolarCalculator.DEFAULT_AM_CLOSE_ELEV_DEG,
    /** Afternoon sun elevation cutoff in degrees (0..35°, default 22°): opens shade once sun drops below this angle. */
    val pmOpenElevDeg: Int = SolarCalculator.DEFAULT_PM_OPEN_ELEV_DEG,
    /**
     * Legacy cloud catch-up (re-open at night when Zeekr Shortcut is not used).
     * Cloudy-day open works independently of this flag when managed in-car by Zeekr Shortcut.
     */
    val btCatchUpEnabled: Boolean = true,
    /**
     * When `true`, connecting to car Bluetooth during daylight checks Open-Meteo / MET Norway
     * cloud cover & precipitation and opens the sunshade when overcast, foggy, or rainy.
     */
    val cloudyDayOpenEnabled: Boolean = true,
    /** Minimum cloud cover percentage (70..100, default 85%) required for dry overcast opening. */
    val cloudyMinCoverPct: Int = AutoSunshadeStore.DEFAULT_CLOUDY_MIN_PCT,
    /** Skip cloudy-day opening if cabin temperature is already >= [cloudyMaxCabinTempC] (default 30 °C). */
    val cloudySkipHotCabin: Boolean = true,
    val cloudyMaxCabinTempC: Int = AutoSunshadeStore.DEFAULT_CLOUDY_MAX_CABIN_C,
    /** Optional: skip parked sunrise close & parked cloudy watch inside Covered Trusted Areas. */
    val skipTrustedAreas: Boolean = false,
    /** Names of Trusted Areas explicitly marked as Covered parking (e.g. Home indoor garage). */
    val coveredZoneNames: Set<String> = emptySet(),
    /**
     * When `true`, Zeekr Shortcut on the car head unit handles offline Bluetooth sunset opens and
     * driving sunrise closes locally; OpenZeekr only tracks night trips and sends a cloud Sunrise
     * close if the car is left parked overnight after a night trip.
     */
    val managedInCarByShortcut: Boolean = false,
    /** Period key ("YYYY-MM-DD:SUNSET") of the most recent night that had a BT trip (shade opened). */
    val nightTripOpenedKey: String = "",
    /** Cached WGS-84 coordinates (vehicle cloud GPS preferred, else Android LocationManager). */
    val cachedLat: Double? = null,
    val cachedLon: Double? = null,
    /** Period key ("YYYY-MM-DD:SUNRISE" / "YYYY-MM-DD:SUNSET") of last completed solar action. */
    val lastCompletedPeriodKey: String = "",
    /** Period key ("YYYY-MM-DD:SUNRISE") where parked sunrise close was skipped inside a Covered Trusted Area. */
    val parkedSkippedSunriseKey: String = "",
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

sealed interface MidDriveWeatherDecision {
    data class OpenForClouds(val sky: CloudySkyClient.SkySnapshot) : MidDriveWeatherDecision
    data class CloseForSun(val sky: CloudySkyClient.SkySnapshot) : MidDriveWeatherDecision
    data object NoChange : MidDriveWeatherDecision
}

/**
 * Isolated preferences store for Auto Sunshade (Sunrise / Sunset + Cloudy Daylight Open),
 * completely separate from upstream `ConfigStore` so future rebases stay conflict-free.
 */
class AutoSunshadeStore private constructor(private val prefs: SharedPreferences) {

    private val _state = MutableStateFlow(read())
    val state: StateFlow<AutoSunshadeConfig> = _state.asStateFlow()

    fun current(): AutoSunshadeConfig = _state.value

    @Synchronized
    fun reload() {
        _state.value = read()
    }

    @Synchronized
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
        parkedSkippedSunriseKey: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        update { cur ->
            cur.copy(
                lastCompletedPeriodKey = completedPeriodKey ?: cur.lastCompletedPeriodKey,
                parkedSkippedSunriseKey = parkedSkippedSunriseKey ?: cur.parkedSkippedSunriseKey,
                openedForCloudsPeriodKey = openedForCloudsPeriodKey ?: cur.openedForCloudsPeriodKey,
                lastActionSummary = summary,
                lastActionAtMs = nowMs,
            )
        }
    }

    fun markNightTripOpened(sunsetPeriodKey: String) {
        if (!sunsetPeriodKey.endsWith(":SUNSET")) return
        if (_state.value.nightTripOpenedKey == sunsetPeriodKey) return
        update { it.copy(nightTripOpenedKey = sunsetPeriodKey) }
    }

    fun toggleCoveredZone(zoneName: String) {
        val clean = zoneName.trim()
        if (clean.isEmpty()) return
        update { cur ->
            val existingMatch = cur.coveredZoneNames.firstOrNull { it.equals(clean, ignoreCase = true) }
            val next = if (existingMatch != null) {
                cur.coveredZoneNames - existingMatch
            } else {
                cur.coveredZoneNames + clean
            }
            cur.copy(coveredZoneNames = next)
        }
    }

    fun removeCoveredZone(zoneName: String) {
        val clean = zoneName.trim()
        if (clean.isEmpty()) return
        update { cur ->
            val next = cur.coveredZoneNames.filterNot { it.equals(clean, ignoreCase = true) }.toSet()
            if (next.size == cur.coveredZoneNames.size) cur else cur.copy(coveredZoneNames = next)
        }
    }

    fun setCarBtConnected(connected: Boolean) {
        prefs.edit().putBoolean(K_CAR_BT_CONNECTED, connected).apply()
    }

    fun lastMidDriveActuationAtMs(): Long = prefs.getLong(K_LAST_MID_DRIVE_ACT_MS, 0L)

    fun markMidDriveActuated(nowMs: Long = System.currentTimeMillis()) {
        prefs.edit().putLong(K_LAST_MID_DRIVE_ACT_MS, nowMs).apply()
    }

    fun isMidDriveManualOverride(): Boolean = prefs.getBoolean(K_MID_DRIVE_MANUAL_OVERRIDE, false)

    fun setMidDriveManualOverride(active: Boolean) {
        prefs.edit().putBoolean(K_MID_DRIVE_MANUAL_OVERRIDE, active).apply()
    }

    fun resetMidDriveSession() {
        prefs.edit()
            .putBoolean(K_MID_DRIVE_MANUAL_OVERRIDE, false)
            .putLong(K_LAST_MID_DRIVE_ACT_MS, 0L)
            .apply()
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
        val covered = prefs.getStringSet(K_COVERED_ZONES, emptySet())
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        return sanitize(
            AutoSunshadeConfig(
                enabled = prefs.getBoolean(K_ENABLED, false),
                sunriseOffsetMin = prefs.getInt(K_SUNRISE_OFFSET, 0),
                sunsetOffsetMin = prefs.getInt(K_SUNSET_OFFSET, 0),
                amCloseElevDeg = prefs.getInt(K_AM_CLOSE_ELEV_DEG, SolarCalculator.DEFAULT_AM_CLOSE_ELEV_DEG),
                pmOpenElevDeg = prefs.getInt(K_PM_OPEN_ELEV_DEG, SolarCalculator.DEFAULT_PM_OPEN_ELEV_DEG),
                btCatchUpEnabled = prefs.getBoolean(K_BT_CATCHUP, true),
                cloudyDayOpenEnabled = prefs.getBoolean(K_CLOUDY_OPEN, true),
                cloudyMinCoverPct = prefs.getInt(K_CLOUDY_MIN_PCT, DEFAULT_CLOUDY_MIN_PCT),
                cloudySkipHotCabin = prefs.getBoolean(K_CLOUDY_SKIP_HOT, true),
                cloudyMaxCabinTempC = prefs.getInt(K_CLOUDY_MAX_CABIN_C, DEFAULT_CLOUDY_MAX_CABIN_C),
                skipTrustedAreas = prefs.getBoolean(K_SKIP_TRUSTED, false),
                coveredZoneNames = covered,
                managedInCarByShortcut = prefs.getBoolean(K_MANAGED_IN_CAR, false),
                nightTripOpenedKey = prefs.getString(K_NIGHT_TRIP_OPENED, "").orEmpty(),
                cachedLat = if (validLoc) lat else null,
                cachedLon = if (validLoc) lon else null,
                lastCompletedPeriodKey = prefs.getString(K_LAST_PERIOD, "").orEmpty(),
                parkedSkippedSunriseKey = prefs.getString(K_PARKED_SKIPPED_SUNRISE, "").orEmpty(),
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
            putInt(K_AM_CLOSE_ELEV_DEG, c.amCloseElevDeg)
            putInt(K_PM_OPEN_ELEV_DEG, c.pmOpenElevDeg)
            putBoolean(K_BT_CATCHUP, c.btCatchUpEnabled)
            putBoolean(K_CLOUDY_OPEN, c.cloudyDayOpenEnabled)
            putInt(K_CLOUDY_MIN_PCT, c.cloudyMinCoverPct)
            putBoolean(K_CLOUDY_SKIP_HOT, c.cloudySkipHotCabin)
            putInt(K_CLOUDY_MAX_CABIN_C, c.cloudyMaxCabinTempC)
            putBoolean(K_SKIP_TRUSTED, c.skipTrustedAreas)
            putStringSet(K_COVERED_ZONES, c.coveredZoneNames.toSet())
            putBoolean(K_MANAGED_IN_CAR, c.managedInCarByShortcut)
            putString(K_NIGHT_TRIP_OPENED, c.nightTripOpenedKey)
            if (c.cachedLat != null && c.cachedLon != null) {
                putLong(K_CACHED_LAT, c.cachedLat.toBits())
                putLong(K_CACHED_LON, c.cachedLon.toBits())
            } else {
                remove(K_CACHED_LAT)
                remove(K_CACHED_LON)
            }
            putString(K_LAST_PERIOD, c.lastCompletedPeriodKey)
            putString(K_PARKED_SKIPPED_SUNRISE, c.parkedSkippedSunriseKey)
            putString(K_OPENED_CLOUDS_PERIOD, c.openedForCloudsPeriodKey)
            putString(K_LAST_SUMMARY, c.lastActionSummary)
            putLong(K_LAST_AT_MS, c.lastActionAtMs)
        }.apply()
    }

    companion object {
        const val MIN_OFFSET_MIN = -120
        const val MAX_OFFSET_MIN = 120
        val OFFSET_PRESETS_MIN = listOf(-120, -90, -60, -30, -15, 0, 15, 30, 60, 90, 120)
        val ELEV_PRESETS_DEG = listOf(0, 5, 10, 12, 15, 18, 20, 22, 25, 30, 35)
        const val MIN_CLOUDY_PCT = 70
        const val MAX_CLOUDY_PCT = 100
        const val DEFAULT_CLOUDY_MIN_PCT = 85
        const val DEFAULT_CLOUDY_MAX_CABIN_C = 30
        const val BT_CONNECT_DEBOUNCE_MS = 180_000L // 3 minutes (reset on disconnect)
        const val MID_DRIVE_COOLDOWN_MS = 20 * 60_000L // 20 minutes between automatic mid-drive reversals
        const val MOVING_EXIT_SPEED_KMH = 15 // speed threshold indicating active departure from a covered zone
        const val MIN_SOC_PERCENT = 15

        private const val PREFS_NAME = "openzeekr_auto_sunshade.prefs"
        private const val K_ENABLED = "enabled"
        private const val K_SUNRISE_OFFSET = "sunrise_offset_min"
        private const val K_SUNSET_OFFSET = "sunset_offset_min"
        private const val K_AM_CLOSE_ELEV_DEG = "am_close_elev_deg"
        private const val K_PM_OPEN_ELEV_DEG = "pm_open_elev_deg"
        private const val K_BT_CATCHUP = "bt_catchup_enabled"
        private const val K_CLOUDY_OPEN = "cloudy_day_open_enabled"
        private const val K_CLOUDY_MIN_PCT = "cloudy_min_cover_pct"
        private const val K_CLOUDY_SKIP_HOT = "cloudy_skip_hot_cabin"
        private const val K_CLOUDY_MAX_CABIN_C = "cloudy_max_cabin_c"
        private const val K_SKIP_TRUSTED = "skip_trusted_areas"
        private const val K_COVERED_ZONES = "covered_zone_names"
        private const val K_MANAGED_IN_CAR = "managed_in_car_by_shortcut"
        private const val K_NIGHT_TRIP_OPENED = "night_trip_opened_key"
        private const val K_CACHED_LAT = "cached_lat_bits"
        private const val K_CACHED_LON = "cached_lon_bits"
        private const val K_LAST_PERIOD = "last_completed_period"
        private const val K_PARKED_SKIPPED_SUNRISE = "parked_skipped_sunrise_key"
        private const val K_OPENED_CLOUDS_PERIOD = "opened_for_clouds_period"
        private const val K_LAST_SUMMARY = "last_action_summary"
        private const val K_LAST_AT_MS = "last_action_at_ms"
        private const val K_CAR_BT_CONNECTED = "car_bt_connected"
        private const val K_LAST_MID_DRIVE_ACT_MS = "last_mid_drive_act_ms"
        private const val K_MID_DRIVE_MANUAL_OVERRIDE = "mid_drive_manual_override"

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
            amCloseElevDeg = c.amCloseElevDeg.coerceIn(SolarCalculator.MIN_ELEV_DEG, SolarCalculator.MAX_ELEV_DEG),
            pmOpenElevDeg = c.pmOpenElevDeg.coerceIn(SolarCalculator.MIN_ELEV_DEG, SolarCalculator.MAX_ELEV_DEG),
            cloudyMinCoverPct = c.cloudyMinCoverPct.coerceIn(MIN_CLOUDY_PCT, MAX_CLOUDY_PCT),
            cloudyMaxCabinTempC = c.cloudyMaxCabinTempC.coerceIn(24, 38),
            coveredZoneNames = c.coveredZoneNames.map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
            cachedLat = c.cachedLat?.takeIf { c.cachedLon != null && SolarCalculator.isValidCoordinate(it, c.cachedLon) },
            cachedLon = c.cachedLon?.takeIf { c.cachedLat != null && SolarCalculator.isValidCoordinate(c.cachedLat, it) },
        )

        /** True when [zoneName] is explicitly checked as Covered parking. */
        fun isZoneCovered(zoneName: String?, coveredZoneNames: Set<String>): Boolean {
            val clean = zoneName?.trim().orEmpty()
            if (clean.isEmpty() || coveredZoneNames.isEmpty()) return false
            return coveredZoneNames.any { it.equals(clean, ignoreCase = true) }
        }

        /**
         * Given a Sunrise period key (e.g. `"2026-12-02:SUNRISE"`), returns the preceding night's
         * Sunset period key (`"2026-12-01:SUNSET"`). Used to check whether a trip between sunset
         * and sunrise opened the sunshade.
         */
        internal fun endingNightOpenPeriodKey(sunrisePeriodKey: String): String? {
            if (!sunrisePeriodKey.endsWith(":SUNRISE")) return null
            val datePart = sunrisePeriodKey.removeSuffix(":SUNRISE")
            val date = runCatching { java.time.LocalDate.parse(datePart) }.getOrNull() ?: return null
            return SolarCalculator.periodKey(date.minusDays(1), SolarCalculator.SunshadeAction.OPEN)
        }

        /**
         * Pure decision helper shared between [AutoSunshadeWorker] and JVM unit tests for baseline
         * sunrise/sunset schedule & catch-up (when cloudy-daylight override is not active).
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
            TriggerSource.CLOUDY_PARKED_WATCH -> true
            TriggerSource.DRIVING_CLOUDY_WATCH -> true
            TriggerSource.REMOTE_PARK_CATCHUP -> desiredAction == SolarCalculator.SunshadeAction.CLOSE
            TriggerSource.MANUAL -> true
        }

        /**
         * Returns `true` at Sunrise when the car is parked and locked (`centralLockingStatus == "1"`)
         * AND no night trip opened the sunshade (`openedByNightTrip == false`). When a night trip
         * opened the shade (and the car's key-fob setting keeps sunshade state as-is on lock),
         * Sunrise MUST still close it even when parked & locked!
         */
        internal fun shouldSkipParkedLockedSunrise(
            trigger: TriggerSource,
            effectiveAction: SolarCalculator.SunshadeAction,
            isCarBtConnected: Boolean,
            centralLockingStatus: String?,
            openedByNightTrip: Boolean = false,
        ): Boolean = !openedByNightTrip &&
            trigger == TriggerSource.SOLAR_ALARM &&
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
                // Already opened for clouds today (and key-fob keeps sunshade open) -> 0 duplicate opens!
                return if (wasOpenedForClouds) {
                    DaytimeBtDecision.NoActionNeeded
                } else {
                    DaytimeBtDecision.OpenForCloudySky(sky!!)
                }
            }

            return when {
                wasOpenedForClouds -> DaytimeBtDecision.CloseSunnyAfterCloudyOpen
                missedSunrise -> DaytimeBtDecision.CloseMissedSunrise
                else -> DaytimeBtDecision.NoActionNeeded
            }
        }

        /**
         * Pure provenance check: true only when the sunshade is known to be open from an automated
         * daytime or overnight source that should close once sun breaks out:
         *  - Opened earlier today for clouds (`openedForCloudsPeriodKey == currentPeriodKey`), OR
         *  - Opened offline today by the car's ECARX rain/wiper sensor (`rainOpenedToday`), OR
         *  - Overnight auto-open that missed sunrise (e.g. parked sunrise skipped inside a covered
         *    home garage, or `managedInCarByShortcut` night trip not yet closed today) while the
         *    live shade still reads open (`liveShadeOpen`).
         *
         * Returns `false` if the driver manually opened the sunshade, so mid-drive watch never
         * fights the driver's manual choice (even across stops/trips).
         */
        internal fun isAutomatedOpenEligibleForMidDriveSunClose(
            cfg: AutoSunshadeConfig,
            currentPeriodKey: String,
            rainOpenedToday: Boolean,
            liveShadeOpen: Boolean,
        ): Boolean {
            if (cfg.openedForCloudsPeriodKey == currentPeriodKey) return true
            if (rainOpenedToday) return true
            val endingNightKey = endingNightOpenPeriodKey(currentPeriodKey)
            val openedByNightTrip = endingNightKey != null && cfg.nightTripOpenedKey == endingNightKey
            val missedSunrise = currentPeriodKey != cfg.lastCompletedPeriodKey
            val skippedCoveredSunrise = cfg.parkedSkippedSunriseKey == currentPeriodKey
            return liveShadeOpen && (skippedCoveredSunrise || (missedSunrise && openedByNightTrip))
        }

        /**
         * Pure covered-zone guard for [TriggerSource.DRIVING_CLOUDY_WATCH] `CloseForSun`:
         *  - Outside covered zones (or when `skipTrustedAreas` is off): never defers (so stopping
         *    in `P` on a sunny street to open the trunk still closes normally!).
         *  - Inside a `covered = true` zone: defers while stationary or crawling (`< 15 km/h`),
         *    and allows closing immediately once actively driving out (`speed >= 15 km/h` OR right
         *    after the car's sustained `drive_departed` BT push event unless shifted back to `P`).
         */
        internal fun shouldDeferMidDriveCloseInCoveredZone(
            skipTrustedAreas: Boolean,
            insideCoveredZone: Boolean,
            liveSpeedKmh: Int?,
            liveGear: String?,
            triggeredByDeparture: Boolean = false,
            movingSpeedKmh: Int = MOVING_EXIT_SPEED_KMH,
        ): Boolean {
            if (!skipTrustedAreas || !insideCoveredZone) return false
            if (triggeredByDeparture && !liveGear.equals("P", ignoreCase = true)) return false
            return (liveSpeedKmh ?: 0) < movingSpeedKmh
        }

        /**
         * Pure two-way evaluation for the daytime [TriggerSource.DRIVING_CLOUDY_WATCH]:
         *  - Opens mid-drive (or syncs cloudy state when already open from last night) if
         *    overcast/fog/rain arrives and cabin isn't hot.
         *  - Closes mid-drive if sun clearly breaks back out AND the shade's open state came from
         *    automated provenance (hysteresis buffer + 20-min cooldown).
         *  - Stops automatically for the rest of the drive if [manualOverride] is active.
         */
        internal fun resolveMidDriveWeatherCheck(
            cfg: AutoSunshadeConfig,
            currentPeriodKey: String,
            interiorTempC: Double?,
            sky: CloudySkyClient.SkySnapshot?,
            nowMs: Long,
            lastMidDriveActMs: Long,
            manualOverride: Boolean,
            rainOpenedToday: Boolean = false,
            liveShadeOpen: Boolean = false,
            cooldownMs: Long = MID_DRIVE_COOLDOWN_MS,
        ): MidDriveWeatherDecision {
            if (!cfg.enabled || !cfg.cloudyDayOpenEnabled || manualOverride || sky == null) {
                return MidDriveWeatherDecision.NoChange
            }
            if (lastMidDriveActMs > 0L && (nowMs - lastMidDriveActMs) in 0L until cooldownMs) {
                return MidDriveWeatherDecision.NoChange
            }

            val alreadyOpenForClouds = cfg.openedForCloudsPeriodKey == currentPeriodKey
            if (!alreadyOpenForClouds && CloudySkyClient.isSkyCloudyForOpen(sky, cfg.cloudyMinCoverPct)) {
                val cabinHot = cfg.cloudySkipHotCabin && interiorTempC != null && !interiorTempC.isNaN() &&
                    interiorTempC >= cfg.cloudyMaxCabinTempC.toDouble()
                return if (cabinHot) MidDriveWeatherDecision.NoChange else MidDriveWeatherDecision.OpenForClouds(sky)
            }

            val eligibleForSunClose = isAutomatedOpenEligibleForMidDriveSunClose(
                cfg = cfg,
                currentPeriodKey = currentPeriodKey,
                rainOpenedToday = rainOpenedToday,
                liveShadeOpen = liveShadeOpen,
            )
            if (eligibleForSunClose && CloudySkyClient.isSkySunnyForMidDriveClose(sky, cfg.cloudyMinCoverPct)) {
                return MidDriveWeatherDecision.CloseForSun(sky)
            }

            return MidDriveWeatherDecision.NoChange
        }
    }
}

enum class TriggerSource {
    SOLAR_ALARM,
    BT_CONNECT,
    CLOUDY_PARKED_WATCH,
    DRIVING_CLOUDY_WATCH,
    REMOTE_PARK_CATCHUP,
    MANUAL,
}
