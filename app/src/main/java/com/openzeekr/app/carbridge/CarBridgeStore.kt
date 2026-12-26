package com.openzeekr.app.carbridge

import android.content.Context
import android.content.SharedPreferences
import com.openzeekr.app.autosunshade.AutoSunshadeStore
import com.openzeekr.app.parkgate.ValetModeStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.security.MessageDigest

/**
 * Rich telemetry snapshot reported directly by `zeekr-shortcut-car` over `ntfy` (`cmd: "status"`).
 * Persisted locally so the dedicated Telemetry tab always shows the last snapshot with its exact
 * timestamp without burning `ntfy` quota on tab switches.
 */
data class CarLiveStatus(
    val carTsSec: Long,
    val receivedAtMs: Long,
    val cfgVersion: Long = 0L,
    val valetActive: Boolean = false,
    val cabinC: Double? = null,
    val outC: Double? = null,
    val soc: Int? = null,
    val rangeKm: Int? = null,
    val battC: Double? = null,
    val odoKm: Int? = null,
    val speedKmh: Int? = null,
    val gear: String? = null,
    val sentry: Int? = null,
    val driveMode: Int? = null,
    val doorsMask: Int = 0,
    val chargePortOpen: Boolean? = null,
    val shadeStep: Int? = null,
    val shadePct: Int? = null,
    val locked: Boolean? = null,
    // Expanded Telemetry tab fields (v4.25.5.3-alpha+)
    val ign: String? = null,
    val pwrFlow: Int? = null,
    val seatsMask: Int? = null,
    val drvBelt: Boolean? = null,
    val lightsMask: Int? = null,
    val winFL: Int? = null,
    val winFR: Int? = null,
    val winRL: Int? = null,
    val winRR: Int? = null,
    val hvacOn: Boolean? = null,
    val hvacDrvC: Double? = null,
    val hvacPasC: Double? = null,
    val screenOn: Boolean? = null,
    val recording: Boolean? = null,
    val usbFreeGb: Double? = null,
    val usbTotalGb: Double? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val appVer: String? = null,
    val mirrorFold: Int? = null,
    val circ: Int? = null,
    val btBridge: String? = null,
    val transport: String? = null,
    val autoSentryManualOff: Boolean = false,
    val rainOpenedToday: Boolean = false,
) {
    fun isFresh(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = FRESH_WINDOW_MS): Boolean =
        receivedAtMs > 0L && (nowMs - receivedAtMs) in 0L..maxAgeMs

    val doorDriverOpen: Boolean get() = (doorsMask and 1) != 0
    val doorPassengerOpen: Boolean get() = (doorsMask and 2) != 0
    val doorRearLeftOpen: Boolean get() = (doorsMask and 4) != 0
    val doorRearRightOpen: Boolean get() = (doorsMask and 8) != 0
    val frunkOpen: Boolean get() = (doorsMask and 16) != 0
    val trunkOpen: Boolean get() = (doorsMask and 32) != 0
    val anyDoorOpen: Boolean get() = doorsMask != 0

    val seatDriverOccupied: Boolean get() = ((seatsMask ?: 0) and 1) != 0
    val seatPassengerOccupied: Boolean get() = ((seatsMask ?: 0) and 2) != 0
    val seatRearLeftOccupied: Boolean get() = ((seatsMask ?: 0) and 4) != 0
    val seatRearCenterOccupied: Boolean get() = ((seatsMask ?: 0) and 8) != 0
    val seatRearRightOccupied: Boolean get() = ((seatsMask ?: 0) and 16) != 0

    val lowBeamOn: Boolean get() = ((lightsMask ?: 0) and 1) != 0
    val highBeamOn: Boolean get() = ((lightsMask ?: 0) and 2) != 0
    val drlOn: Boolean get() = ((lightsMask ?: 0) and 4) != 0
    val rearFogOn: Boolean get() = ((lightsMask ?: 0) and 8) != 0

    /** Field-verified on Zeekr 7X (`BCM_FUNC_FOLD_REAR_MIRROR`): `0` = folded/closed, `1` = open/unfolded. */
    val mirrorsFolded: Boolean?
        get() = when (mirrorFold) {
            0 -> true
            1 -> false
            else -> null
        }

    companion object {
        const val FRESH_WINDOW_MS = 90_000L
    }
}

/** Deterministic SHA-256 fingerprints of synced settings (excludes transient reqId/ts/version/valet session). */
data class ConfigFingerprint(
    val overall: String,
    val sunshade: String,
    val readyToDrive: String,
    val deterrence: String,
    val valet: String,
    val autoSentry: String = "",
)

/** Per-tier Sentry deterrence profile synced to `zeekr-shortcut-car` (`deterrence.tier3` / `tier4`). */
data class DeterTierProfile(
    val enabled: Boolean,
    /** `"none"` | `"chime"` | `"chirp"` | `"siren"` | `"custom"`. */
    val sound: String,
    /** `"none"` | `"sentry"` | `"step_back"` | `"owner_watching"`. */
    val voice: String,
    val hazard: Boolean = false,
    val rearFog: Boolean = false,
    val highBeam: Boolean = false,
    val positionLights: Boolean = false,
    /** Zeekr Cloud exterior signaling (`"none"` | `"flash"` | `"flash_horn"`). */
    val cloudLights: String = "flash",
) {
    val hasAudio: Boolean get() = sound != "none" || voice != "none"
    val hasLocalLight: Boolean get() = hazard || rearFog || highBeam || positionLights
    val hasCloudLights: Boolean get() = cloudLights != "none"
    val hasAnyLight: Boolean get() = hasCloudLights || hasLocalLight

    companion object {
        val DEFAULT_TIER3 = DeterTierProfile(
            enabled = false,
            sound = "chirp",
            voice = "none",
            hazard = false,
            rearFog = false,
            highBeam = false,
            positionLights = false,
            cloudLights = "flash",
        )
        val DEFAULT_TIER4 = DeterTierProfile(
            enabled = true,
            sound = "chime",
            voice = "sentry",
            hazard = false,
            rearFog = false,
            highBeam = false,
            positionLights = false,
            cloudLights = "flash_horn",
        )
    }
}

/** Single customizable Zeekr 7X Drive Profile synced to the car (`default` / `sport` / `comfort`). */
data class DriveProfileSpec(
    /** `"comfort"` | `"standard"` | `"sport"`. */
    val accel: String,
    /** `"comfort"` | `"standard"` | `"sport"`. */
    val steer: String,
    /** `"comfort"` | `"standard"` | `"sport"`. */
    val damp: String,
    /** `"comfort"` | `"standard"` | `"sport"` (saved & synced; applied once ECARX ID is mapped). */
    val brake: String,
) {
    fun sanitized(): DriveProfileSpec = DriveProfileSpec(
        accel = sanitizeLevel(accel),
        steer = sanitizeLevel(steer),
        damp = sanitizeLevel(damp),
        brake = sanitizeLevel(brake),
    )

    fun canonical(): String = "$accel/$steer/$damp/$brake"

    companion object {
        fun sanitizeLevel(raw: String?, fallback: String = "standard"): String =
            when (raw?.trim()?.lowercase(java.util.Locale.ROOT)) {
                "comfort" -> "comfort"
                "standard" -> "standard"
                "sport" -> "sport"
                else -> fallback
            }
    }
}

/** Editable set of 3 Zeekr 7X Drive Profiles (`Default`, `Sport`, `Comfort`) synced via `car_cfg`. */
data class DriveProfilesConfig(
    val defaultProfile: DriveProfileSpec = DEFAULT_PROFILE,
    val sportProfile: DriveProfileSpec = SPORT_PROFILE,
    val comfortProfile: DriveProfileSpec = COMFORT_PROFILE,
) {
    fun sanitized(): DriveProfilesConfig = DriveProfilesConfig(
        defaultProfile = defaultProfile.sanitized(),
        sportProfile = sportProfile.sanitized(),
        comfortProfile = comfortProfile.sanitized(),
    )

    fun canonicalKey(): String =
        "${defaultProfile.canonical()}|${sportProfile.canonical()}|${comfortProfile.canonical()}"

    fun forKey(name: String): DriveProfileSpec = when (name.trim().lowercase(java.util.Locale.ROOT)) {
        "sport" -> sportProfile
        "comfort" -> comfortProfile
        else -> defaultProfile
    }

    fun toJson(): String {
        val s = sanitized()
        return buildJsonObject {
            putJsonObject("default") {
                put("accel", s.defaultProfile.accel)
                put("steer", s.defaultProfile.steer)
                put("damp", s.defaultProfile.damp)
                put("brake", s.defaultProfile.brake)
            }
            putJsonObject("sport") {
                put("accel", s.sportProfile.accel)
                put("steer", s.sportProfile.steer)
                put("damp", s.sportProfile.damp)
                put("brake", s.sportProfile.brake)
            }
            putJsonObject("comfort") {
                put("accel", s.comfortProfile.accel)
                put("steer", s.comfortProfile.steer)
                put("damp", s.comfortProfile.damp)
                put("brake", s.comfortProfile.brake)
            }
        }.toString()
    }

    companion object {
        val DEFAULT_PROFILE = DriveProfileSpec("comfort", "standard", "standard", "standard")
        val SPORT_PROFILE = DriveProfileSpec("sport", "sport", "sport", "sport")
        val COMFORT_PROFILE = DriveProfileSpec("comfort", "comfort", "comfort", "comfort")
        val BUILT_IN = DriveProfilesConfig()

        private val parser = Json { ignoreUnknownKeys = true; isLenient = true }

        fun fromJson(raw: String?): DriveProfilesConfig {
            if (raw.isNullOrBlank()) return BUILT_IN
            return runCatching {
                val root = parser.parseToJsonElement(raw.trim()).jsonObject
                fun parseOne(key: String, fb: DriveProfileSpec): DriveProfileSpec {
                    val obj = (root[key] as? JsonObject) ?: return fb
                    fun str(k: String, d: String): String =
                        DriveProfileSpec.sanitizeLevel((obj[k] as? JsonPrimitive)?.contentOrNull, d)
                    return DriveProfileSpec(
                        accel = str("accel", fb.accel),
                        steer = str("steer", fb.steer),
                        damp = str("damp", fb.damp),
                        brake = str("brake", fb.brake),
                    )
                }
                DriveProfilesConfig(
                    defaultProfile = parseOne("default", DEFAULT_PROFILE),
                    sportProfile = parseOne("sport", SPORT_PROFILE),
                    comfortProfile = parseOne("comfort", COMFORT_PROFILE),
                )
            }.getOrDefault(BUILT_IN)
        }
    }
}

/**
 * Persisted configuration and confirmation state for two-way `OpenZeekr <-> zeekr-shortcut-car`
 * synchronization via `ntfy` (`cmd: "car_cfg"` / `car,cfg,ack`).
 */
data class CarBridgeConfig(
    val localCfgVersion: Long = 0L,
    val syncedCfgVersion: Long = 0L,
    val lastSyncedAtMs: Long = 0L,
    val lastSyncAttemptAtMs: Long = 0L,
    val lastSyncError: String = "",
    val syncingNow: Boolean = false,
    // Exact-diff change detection (reverts cleanly to in-sync if a slider is moved back)
    val syncedOverallHash: String = "",
    val syncedSunshadeHash: String = "",
    val syncedRtdHash: String = "",
    val syncedDeterHash: String = "",
    val syncedValetHash: String = "",
    val syncedAutoSentryHash: String = "",
    val currentOverallHash: String = "",
    val outdatedSinceMs: Long = 0L,
    /** True only when user explicitly tapped Sync Now or triggered a live session push awaiting car wake. */
    val syncRequested: Boolean = false,
    /** True when a live Valet session start/stop is awaiting car confirmation (isolated from settings hash). */
    val valetSyncPending: Boolean = false,

    // Smart Ready-to-Drive & Cabin Comfort
    val defaultComfortOnConnect: Boolean = false,
    /** `"off"` | `"comfort"` | `"standard"` | `"sport"` — applied once per drive unless overridden by Valet Mode. */
    val defaultDriveMode: String = if (defaultComfortOnConnect) "comfort" else "off",
    /** Editable Default / Sport / Comfort drive profiles synced to the car. */
    val driveProfiles: DriveProfilesConfig = DriveProfilesConfig.BUILT_IN,
    val preserveSmartClimateHandoff: Boolean = true,
    val keepRecircOnAcOff: Boolean = false,
    val autoSeatVentEnabled: Boolean = false,
    val autoSeatVentMinC: Int = CarBridgeStore.DEFAULT_SEAT_VENT_MIN_C,
    val autoSeatVentSeats: Int = CarBridgeStore.DEFAULT_SEAT_VENT_SEATS,
    /** `0` = Auto (L2 at threshold, L3 at threshold + 4°C), `1..3` = fixed level. */
    val autoSeatVentLevel: Int = CarBridgeStore.DEFAULT_SEAT_VENT_LEVEL,
    val autoSeatHeatEnabled: Boolean = false,
    val autoSeatHeatMaxC: Int = CarBridgeStore.DEFAULT_SEAT_HEAT_MAX_C,
    val autoSeatHeatSeats: Int = CarBridgeStore.DEFAULT_SEAT_HEAT_SEATS,
    /** `0` = Auto (L2 at threshold, L3 at threshold - 4°C), `1..3` = fixed level. */
    val autoSeatHeatLevel: Int = CarBridgeStore.DEFAULT_SEAT_HEAT_LEVEL,
    val autoSteerHeatEnabled: Boolean = false,
    /** `0` = Auto (L2 at threshold, L3 at threshold - 4°C), `1..3` = fixed level. */
    val autoSteerHeatLevel: Int = CarBridgeStore.DEFAULT_STEER_HEAT_LEVEL,
    val autoDriverMassageEnabled: Boolean = false,
    val autoMassageDelayMin: Int = CarBridgeStore.DEFAULT_MASSAGE_DELAY_MIN,
    val autoMassageSeats: Int = CarBridgeStore.DEFAULT_MASSAGE_SEATS,
    val autoMassageLevel: Int = CarBridgeStore.DEFAULT_MASSAGE_LEVEL,

    // Sentry Auto-Deterrence (legacy mirrors + independent per-tier profiles)
    val autoDeterOnAlarm: Boolean = true,
    val autoDeterOnAlert: Boolean = false,
    val deterVoiceEnabled: Boolean = true,
    val deterChimeEnabled: Boolean = true,
    val deterLightsEnabled: Boolean = true,
    /** Bundled voice language: `"es"` (default Spanish) or `"en"` (English). */
    val voiceLang: String = CarBridgeStore.DEFAULT_VOICE_LANG,
    val tier3Deter: DeterTierProfile = DeterTierProfile.DEFAULT_TIER3,
    val tier4Deter: DeterTierProfile = DeterTierProfile.DEFAULT_TIER4,
    /** Display label of the custom audio clip confirmed saved on the car for each tier slot. */
    val tier3CustomAudioLabel: String = "",
    val tier4CustomAudioLabel: String = "",

    // Offline Car-Side Valet Guard rules
    val valetMaxSpeedKmh: Int = CarBridgeStore.DEFAULT_VALET_MAX_SPEED_KMH,
    val valetAutoLockIdleMin: Int = CarBridgeStore.DEFAULT_VALET_IDLE_LOCK_MIN,
    val valetEnforceComfort: Boolean = true,
    val valetCabinWarnings: Boolean = true,
    /** Valet geofence radius in meters (`0` = off, default `300` m). */
    val valetGeofenceRadiusM: Int = CarBridgeStore.DEFAULT_VALET_GEOFENCE_M,
) {
    /** True when local settings (or a live Valet session change) differ from the car's last confirmed ACK. */
    val pendingSync: Boolean
        get() = when {
            valetSyncPending -> true
            syncedOverallHash.isNotEmpty() && currentOverallHash.isNotEmpty() ->
                currentOverallHash != syncedOverallHash
            lastSyncedAtMs > 0L ->
                localCfgVersion > 0L && localCfgVersion > syncedCfgVersion
            else ->
                syncRequested || (localCfgVersion > 0L && localCfgVersion > syncedCfgVersion && syncedCfgVersion > 0L)
        }

    val isSynced: Boolean
        get() = !valetSyncPending && when {
            syncedOverallHash.isNotEmpty() ->
                currentOverallHash.isEmpty() || currentOverallHash == syncedOverallHash
            else ->
                localCfgVersion > 0L && syncedCfgVersion >= localCfgVersion
        }

    /** Alias for UI clarity: settings currently differ from the car's last confirmed snapshot. */
    val isOutdated: Boolean get() = pendingSync

    /**
     * True when settings hashes already match the car's last confirmed snapshot, yet a manual
     * `Sync now` attempt is waiting for the car or failed (so the UI shows a warning + error
     * instead of falsely displaying green `Synced` with an outdated timestamp).
     */
    val hasSyncWarning: Boolean
        get() = !syncingNow && !isOutdated && (syncRequested || lastSyncError.isNotBlank())
}

/**
 * Isolated store for car-bridge settings, exact-diff sync state, and persisted live telemetry.
 * Completely independent from upstream `ConfigStore` so upstream merges stay conflict-free.
 */
class CarBridgeStore private constructor(private val prefs: SharedPreferences) {

    private val lock = Any()
    private val _state = MutableStateFlow(read())
    val state: StateFlow<CarBridgeConfig> = _state.asStateFlow()

    private val _liveStatus = MutableStateFlow(readPersistedLiveStatus())
    val liveStatus: StateFlow<CarLiveStatus?> = _liveStatus.asStateFlow()

    /** Process-scoped Telemetry refresh cooldown timestamp (survives tab switches). */
    @Volatile
    var lastTelemetryRefreshTapMs: Long = 0L

    fun current(): CarBridgeConfig = _state.value
    fun currentLiveStatus(): CarLiveStatus? = _liveStatus.value

    fun reload() = synchronized(lock) {
        _state.value = read()
        _liveStatus.value = readPersistedLiveStatus()
    }

    fun update(transform: (CarBridgeConfig) -> CarBridgeConfig): CarBridgeConfig = synchronized(lock) {
        val next = sanitize(transform(_state.value))
        write(next)
        _state.value = next
        next
    }

    /**
     * Seeds the exact-diff hash baseline once after upgrading from pre-`v0.3.1.5` (where the car
     * was already confirmed in sync via `syncedCfgVersion >= localCfgVersion` but `syncedOverallHash`
     * did not exist yet). Must run before any user edits so reverting a setting always matches!
     */
    fun ensureUpgradeBaseline(context: Context) = synchronized(lock) {
        val prev = _state.value
        if (prev.syncedOverallHash.isEmpty() && prev.lastSyncedAtMs > 0L &&
            prev.localCfgVersion > 0L && prev.syncedCfgVersion >= prev.localCfgVersion
        ) {
            val fp = computeCurrentFingerprint(context, prev)
            val seeded = prev.copy(
                syncedOverallHash = fp.overall,
                syncedSunshadeHash = fp.sunshade,
                syncedRtdHash = fp.readyToDrive,
                syncedDeterHash = fp.deterrence,
                syncedValetHash = fp.valet,
                syncedAutoSentryHash = fp.autoSentry,
                currentOverallHash = fp.overall,
                outdatedSinceMs = 0L,
            )
            write(seeded)
            _state.value = seeded
        }
    }

    /** Updates settings locally without firing `ntfy` (exact-diff state is owned by [recomputeDirtyState]). */
    fun updateCarSetting(
        nowSec: Long = System.currentTimeMillis() / 1000L,
        transform: (CarBridgeConfig) -> CarBridgeConfig,
    ): CarBridgeConfig = synchronized(lock) {
        val prev = _state.value
        val nextVer = if (prev.syncedOverallHash.isNotEmpty()) {
            maxOf(prev.localCfgVersion + 1L, nowSec.coerceAtLeast(1L))
        } else {
            prev.localCfgVersion
        }
        val next = sanitize(transform(prev).copy(localCfgVersion = nextVer, lastSyncError = ""))
        write(next)
        _state.value = next
        next
    }

    /**
     * Recomputes the exact canonical fingerprint across `AutoSunshadeStore` + `CarBridgeStore` + Auto-Sentry.
     * - If values differ from the car's confirmed snapshot -> sets `outdatedSinceMs` (preserving first drift time).
     * - If a slider/toggle was moved back to its synced value -> clears `outdatedSinceMs` and returns to green!
     * Makes ZERO `ntfy` calls.
     */
    fun recomputeDirtyState(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): CarBridgeConfig = synchronized(lock) {
        val prev = _state.value
        val fp = computeCurrentFingerprint(context, prev)
        val next = applyFingerprintDiff(prev, fp, nowMs)
        if (next != prev) {
            write(next)
            _state.value = next
        }
        next
    }

    /** Returns localized-key IDs (`"sunshade"`, `"rtd"`, `"deter"`, `"valet"`, `"autosentry"`) that differ from last confirmed sync. */
    fun changedSectionIds(context: Context): List<String> {
        val cur = _state.value
        if (cur.syncedOverallHash.isEmpty()) return emptyList()
        val fp = computeCurrentFingerprint(context, cur)
        return buildList {
            if (cur.syncedSunshadeHash.isNotEmpty() && fp.sunshade != cur.syncedSunshadeHash) add(SEC_SUNSHADE)
            if (cur.syncedRtdHash.isNotEmpty() && fp.readyToDrive != cur.syncedRtdHash) add(SEC_RTD)
            if (cur.syncedDeterHash.isNotEmpty() && fp.deterrence != cur.syncedDeterHash) add(SEC_DETER)
            if (cur.valetSyncPending || (cur.syncedValetHash.isNotEmpty() && fp.valet != cur.syncedValetHash)) add(SEC_VALET)
            if (fp.autoSentry != cur.syncedAutoSentryHash) add(SEC_AUTOSENTRY)
        }
    }

    fun computeCurrentFingerprint(
        context: Context,
        bridge: CarBridgeConfig = _state.value,
    ): ConfigFingerprint {
        val appCtx = context.applicationContext
        val sun = AutoSunshadeStore.get(appCtx).current()
        val secrets = (appCtx as? com.openzeekr.app.DepsHolder)?.deps?.config?.current()
        val btSentry = com.openzeekr.app.btautosentry.BtAutoSentryStore.get(appCtx).current().enabled
        val autoSentryEnabled = (secrets?.autoSentryOnLock == true) || btSentry
        val trustedZones = secrets?.sentryExclusionZones.orEmpty()
        return computeConfigFingerprint(
            sunshadeEnabled = sun.enabled,
            sunriseOffsetMin = sun.sunriseOffsetMin,
            sunsetOffsetMin = sun.sunsetOffsetMin,
            bridge = bridge,
            autoSentryEnabled = autoSentryEnabled,
            trustedZones = trustedZones,
            sunshadeSkipCoveredZones = sun.skipTrustedAreas,
            coveredZoneNames = sun.coveredZoneNames,
            amCloseElevDeg = sun.amCloseElevDeg,
            pmOpenElevDeg = sun.pmOpenElevDeg,
        )
    }

    /** Bumps [CarBridgeConfig.localCfgVersion] and flags an explicit sync request (used by Sync Now & live sessions). */
    fun markDirty(
        nowSec: Long = System.currentTimeMillis() / 1000L,
        requestSync: Boolean = true,
        valetSessionChange: Boolean = false,
    ): CarBridgeConfig = synchronized(lock) {
        val prev = _state.value
        val nextVer = maxOf(prev.localCfgVersion + 1L, nowSec.coerceAtLeast(1L))
        val next = prev.copy(
            localCfgVersion = nextVer,
            lastSyncError = "",
            syncRequested = requestSync || prev.syncRequested,
            valetSyncPending = valetSessionChange || prev.valetSyncPending,
        )
        write(next)
        _state.value = next
        next
    }

    fun setSyncing(syncing: Boolean) = synchronized(lock) {
        val cur = _state.value
        if (cur.syncingNow != syncing) {
            _state.value = cur.copy(syncingNow = syncing)
        }
    }

    fun recordSyncConfirmed(
        confirmedVersion: Long,
        syncedFingerprint: ConfigFingerprint? = null,
        currentLiveFingerprint: ConfigFingerprint? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): CarBridgeConfig = synchronized(lock) {
        val cur = _state.value
        val effLocal = maxOf(cur.localCfgVersion, confirmedVersion.coerceAtLeast(1L))
        val effSynced = maxOf(cur.syncedCfgVersion, confirmedVersion.coerceAtLeast(1L))
        val nextSyncedHash = syncedFingerprint?.overall ?: cur.syncedOverallHash
        val liveHash = currentLiveFingerprint?.overall ?: syncedFingerprint?.overall ?: cur.currentOverallHash
        // If user edited a slider while Sync Now was in flight, keep Outdated instead of hiding their edit!
        val editedDuringFlight = nextSyncedHash.isNotEmpty() && liveHash.isNotEmpty() && liveHash != nextSyncedHash
        val next = cur.copy(
            localCfgVersion = effLocal,
            syncedCfgVersion = effSynced,
            lastSyncedAtMs = nowMs,
            lastSyncAttemptAtMs = nowMs,
            lastSyncError = "",
            syncingNow = false,
            syncedOverallHash = nextSyncedHash,
            syncedSunshadeHash = syncedFingerprint?.sunshade ?: cur.syncedSunshadeHash,
            syncedRtdHash = syncedFingerprint?.readyToDrive ?: cur.syncedRtdHash,
            syncedDeterHash = syncedFingerprint?.deterrence ?: cur.syncedDeterHash,
            syncedValetHash = syncedFingerprint?.valet ?: cur.syncedValetHash,
            syncedAutoSentryHash = syncedFingerprint?.autoSentry ?: cur.syncedAutoSentryHash,
            currentOverallHash = liveHash,
            outdatedSinceMs = if (editedDuringFlight) (if (cur.outdatedSinceMs > 0L) cur.outdatedSinceMs else nowMs) else 0L,
            syncRequested = false,
            valetSyncPending = false,
        )
        write(next)
        _state.value = next
        next
    }

    fun recordSyncPending(
        error: String,
        keepSyncRequested: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): CarBridgeConfig = synchronized(lock) {
        val cur = _state.value
        val next = cur.copy(
            lastSyncAttemptAtMs = nowMs,
            lastSyncError = error.trim(),
            syncingNow = false,
            syncRequested = keepSyncRequested,
            outdatedSinceMs = if (cur.outdatedSinceMs > 0L) cur.outdatedSinceMs else nowMs,
        )
        write(next)
        _state.value = next
        next
    }

    fun updateLiveStatus(status: CarLiveStatus, rawJson: String? = null) {
        _liveStatus.value = status
        if (!rawJson.isNullOrBlank()) {
            prefs.edit()
                .putString(K_LAST_LIVE_JSON, rawJson)
                .putLong(K_LAST_LIVE_AT_MS, status.receivedAtMs)
                .putString(K_LAST_LIVE_TRANSPORT, status.transport.orEmpty())
                .apply()
        }
        // Only adopt car cfgVersion when this phone already has a local config history (avoid falsely
        // marking a brand-new install as synced from an older device's cfgVersion on the car).
        if (status.cfgVersion > 0L) {
            synchronized(lock) {
                val cur = _state.value
                if (cur.localCfgVersion > 0L && status.cfgVersion > cur.syncedCfgVersion) {
                    val next = cur.copy(
                        syncedCfgVersion = status.cfgVersion,
                        lastSyncedAtMs = if (cur.lastSyncedAtMs == 0L) status.receivedAtMs else cur.lastSyncedAtMs,
                    )
                    write(next)
                    _state.value = next
                }
            }
        }
    }

    /**
     * Updates the persisted [CarLiveStatus] only when [status] is strictly newer than the currently
     * cached snapshot (by `carTsSec` when available, else `receivedAtMs`). Used by passive `ntfy`
     * `park_snap` ingestion so polling older cached messages never overwrites fresher BT/live data.
     */
    fun updateLiveStatusIfNewer(status: CarLiveStatus, rawJson: String? = null): Boolean {
        val existing = _liveStatus.value
        if (!isNewerLiveStatus(candidate = status, existing = existing)) {
            return false
        }
        updateLiveStatus(status, rawJson)
        return true
    }

    /**
     * Keeps the persisted Telemetry snapshot's Sentry & Dashcam recording chips accurate whenever
     * OpenZeekr confirms Sentry ON/OFF via Zeekr Cloud (preventing stale `Sentry Alert` or stuck
     * `Dashcam: Recording` from staying on screen after turning Sentry OFF while parked & dark).
     */
    fun syncSentryStateFromCloud(armed: Boolean) {
        val cur = _liveStatus.value ?: return
        val updated = applyCloudSentryToLiveStatus(cur, armed) ?: return
        _liveStatus.value = updated
        val raw = prefs.getString(K_LAST_LIVE_JSON, null)
        if (!raw.isNullOrBlank()) {
            val patched = runCatching {
                val obj = json.parseToJsonElement(raw).jsonObject
                buildJsonObject {
                    obj.forEach { (k, v) ->
                        if (k != "sentry" && k != "recording") put(k, v)
                    }
                    updated.sentry?.let { put("sentry", it) }
                    updated.recording?.let { put("recording", it) }
                }.toString()
            }.getOrNull()
            if (patched != null) {
                prefs.edit().putString(K_LAST_LIVE_JSON, patched).apply()
            }
        }
    }

    /**
     * Records a local pre-disconnect Auto-Sentry hint pushed by `zeekr-shortcut-car` over the
     * HUD TCP link (`auto_sentry=standby|manual_off|trusted_skip`) so zero-signal underground
     * garages show an accurate offline Sentry Standby state instead of a false offline warning.
     */
    fun recordOfflineAutoSentryHint(hint: String, atMs: Long = System.currentTimeMillis()) {
        val clean = hint.trim()
        prefs.edit()
            .putString(K_OFFLINE_SENTRY_HINT, clean)
            .putLong(K_OFFLINE_SENTRY_HINT_MS, atMs)
            .apply()
        val cur = _liveStatus.value
        val updated = when (clean) {
            HINT_SENTRY_STANDBY -> (cur ?: CarLiveStatus(carTsSec = atMs / 1000L, receivedAtMs = atMs, transport = "hud")).let {
                if (it.sentry == null || it.sentry == 0) {
                    it.copy(sentry = 1, autoSentryManualOff = false, receivedAtMs = maxOf(it.receivedAtMs, atMs))
                } else {
                    it.copy(autoSentryManualOff = false)
                }
            }
            HINT_SENTRY_MANUAL_OFF -> cur?.copy(sentry = 0, autoSentryManualOff = true)
            else -> null
        }
        if (updated != null) {
            _liveStatus.value = updated
        }
    }

    /** Clears prior park-session offline Auto-Sentry hints when Bluetooth reconnects for a new drive. */
    fun clearOfflineAutoSentryHint() {
        prefs.edit()
            .remove(K_OFFLINE_SENTRY_HINT)
            .remove(K_OFFLINE_SENTRY_HINT_MS)
            .apply()
    }

    /** True when the car recently confirmed Sentry Standby/Armed locally before signal/BT dropped. */
    fun hasRecentOfflineSentryStandby(
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = OFFLINE_SENTRY_HINT_MAX_AGE_MS,
    ): Boolean = isOfflineSentryPreArmed(
        hint = prefs.getString(K_OFFLINE_SENTRY_HINT, null),
        hintAtMs = prefs.getLong(K_OFFLINE_SENTRY_HINT_MS, 0L),
        liveStatus = _liveStatus.value,
        nowMs = nowMs,
        maxAgeMs = maxAgeMs,
    )

    /** True when the driver explicitly turned Sentry OFF while in P during the current park session. */
    fun hasRecentManualSentryOff(
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = OFFLINE_SENTRY_HINT_MAX_AGE_MS,
    ): Boolean = isManualSentryOffRecent(
        hint = prefs.getString(K_OFFLINE_SENTRY_HINT, null),
        hintAtMs = prefs.getLong(K_OFFLINE_SENTRY_HINT_MS, 0L),
        liveStatus = _liveStatus.value,
        nowMs = nowMs,
        maxAgeMs = maxAgeMs,
    )

    /** True when the car recently confirmed we parked inside a Trusted Zone (Sentry intentionally skipped). */
    fun hasRecentTrustedZoneSkip(
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = OFFLINE_SENTRY_HINT_MAX_AGE_MS,
    ): Boolean {
        val hintAtMs = prefs.getLong(K_OFFLINE_SENTRY_HINT_MS, 0L)
        return hintAtMs > 0L && (nowMs - hintAtMs) in 0L..maxAgeMs &&
            prefs.getString(K_OFFLINE_SENTRY_HINT, null) == HINT_SENTRY_TRUSTED_SKIP
    }

    /**
     * Builds the unified `cmd: "car_cfg"` JSON payload combining `CarBridgeStore`,
     * `AutoSunshadeStore`, `ValetModeStore`, and Auto-Sentry Trusted Areas.
     */
    fun buildCarConfigPayloadJson(
        context: Context,
        reqId: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): String {
        val appCtx = context.applicationContext
        val bridge = current()
        val sun = AutoSunshadeStore.get(appCtx).current()
        val valet = ValetModeStore.get(appCtx).current()
        val secrets = (appCtx as? com.openzeekr.app.DepsHolder)?.deps?.config?.current()
        val btSentry = com.openzeekr.app.btautosentry.BtAutoSentryStore.get(appCtx).current().enabled
        val autoSentryEnabled = (secrets?.autoSentryOnLock == true) || btSentry
        val trustedZones = secrets?.sentryExclusionZones.orEmpty()
        val valetSession = valet.activeSession
        val valetExpiresAtSec = if (valetSession != null) {
            (valetSession.startedAtMs / 1000L) + 12L * 3600L
        } else {
            0L
        }
        val effectiveVersion = if (bridge.localCfgVersion > 0L) bridge.localCfgVersion else nowSec.coerceAtLeast(1L)
        return buildCarConfigPayloadJson(
            reqId = reqId,
            cfgVersion = effectiveVersion,
            nowSec = nowSec,
            sunriseOffsetMin = sun.sunriseOffsetMin,
            sunsetOffsetMin = sun.sunsetOffsetMin,
            bridge = bridge,
            valetActive = valetSession != null,
            valetExpiresAtSec = valetExpiresAtSec,
            sunshadeEnabled = sun.enabled,
            sunshadeLat = sun.cachedLat,
            sunshadeLon = sun.cachedLon,
            valetAnchorLat = valetSession?.anchorLat,
            valetAnchorLon = valetSession?.anchorLon,
            autoSentryEnabled = autoSentryEnabled,
            trustedZones = trustedZones,
            sunshadeSkipCoveredZones = sun.skipTrustedAreas,
            coveredZoneNames = sun.coveredZoneNames,
            amCloseElevDeg = sun.amCloseElevDeg,
            pmOpenElevDeg = sun.pmOpenElevDeg,
        )
    }

    private fun readPersistedLiveStatus(): CarLiveStatus? {
        val raw = prefs.getString(K_LAST_LIVE_JSON, null) ?: return null
        val atMs = prefs.getLong(K_LAST_LIVE_AT_MS, 0L)
        if (atMs <= 0L) return null
        val transport = prefs.getString(K_LAST_LIVE_TRANSPORT, null)?.takeIf { it.isNotBlank() }
        return parseLiveStatusJson(raw, receivedAtMs = atMs)?.copy(transport = transport)
    }

    /** Persists the display label of a custom preloaded deterrence sound confirmed on the car. */
    fun recordCustomAudioSaved(slot: String, label: String) = synchronized(lock) {
        val clean = label.trim().take(48)
        val cur = _state.value
        val next = when (slot.trim().lowercase()) {
            "tier3" -> cur.copy(tier3CustomAudioLabel = clean)
            "tier4" -> cur.copy(tier4CustomAudioLabel = clean)
            else -> return
        }
        write(next)
        _state.value = next
    }

    private fun read(): CarBridgeConfig {
        val legacyAlarm = prefs.getBoolean(K_DETER_ALARM, true)
        val legacyAlert = prefs.getBoolean(K_DETER_ALERT, false)
        val legacyVoice = prefs.getBoolean(K_DETER_VOICE, true)
        val legacyChime = prefs.getBoolean(K_DETER_CHIME, true)
        val legacyLights = prefs.getBoolean(K_DETER_LIGHTS, true)

        val tier3 = if (prefs.getBoolean(K_T3_CFG, false)) {
            val savedCloud = prefs.getString(K_T3_CLOUD_LIGHTS, null)
            val legacyAny = prefs.getBoolean(K_T3_HAZARD, true) ||
                prefs.getBoolean(K_T3_REAR_FOG, false) ||
                prefs.getBoolean(K_T3_HIGH_BEAM, false) ||
                prefs.getBoolean(K_T3_POSITION, true)
            DeterTierProfile(
                enabled = prefs.getBoolean(K_T3_ENABLED, false),
                sound = prefs.getString(K_T3_SOUND, "chirp").orEmpty(),
                voice = prefs.getString(K_T3_VOICE, "none").orEmpty(),
                hazard = false,
                rearFog = false,
                highBeam = false,
                positionLights = false,
                cloudLights = savedCloud ?: if (legacyAny) "flash" else "none",
            )
        } else {
            DeterTierProfile(
                enabled = legacyAlert,
                sound = if (legacyAlert) (if (legacyChime) "chime" else "none") else "chirp",
                voice = if (legacyAlert) (if (legacyVoice) "sentry" else "none") else "none",
                hazard = false,
                rearFog = false,
                highBeam = false,
                positionLights = false,
                cloudLights = if (!legacyAlert || legacyLights) "flash" else "none",
            )
        }

        val tier4 = if (prefs.getBoolean(K_T4_CFG, false)) {
            val savedCloud = prefs.getString(K_T4_CLOUD_LIGHTS, null)
            val legacyAny = prefs.getBoolean(K_T4_HAZARD, true) ||
                prefs.getBoolean(K_T4_REAR_FOG, true) ||
                prefs.getBoolean(K_T4_HIGH_BEAM, false) ||
                prefs.getBoolean(K_T4_POSITION, true)
            DeterTierProfile(
                enabled = prefs.getBoolean(K_T4_ENABLED, true),
                sound = prefs.getString(K_T4_SOUND, "chime").orEmpty(),
                voice = prefs.getString(K_T4_VOICE, "sentry").orEmpty(),
                hazard = false,
                rearFog = false,
                highBeam = false,
                positionLights = false,
                cloudLights = savedCloud ?: if (legacyAny) "flash_horn" else "none",
            )
        } else {
            DeterTierProfile(
                enabled = legacyAlarm,
                sound = if (legacyChime) "chime" else "none",
                voice = if (legacyVoice) "sentry" else "none",
                hazard = false,
                rearFog = false,
                highBeam = false,
                positionLights = false,
                cloudLights = if (legacyLights) "flash_horn" else "none",
            )
        }

        return sanitize(
            CarBridgeConfig(
                localCfgVersion = prefs.getLong(K_LOCAL_VER, 0L),
                syncedCfgVersion = prefs.getLong(K_SYNCED_VER, 0L),
                lastSyncedAtMs = prefs.getLong(K_LAST_SYNCED_MS, 0L),
                lastSyncAttemptAtMs = prefs.getLong(K_LAST_ATTEMPT_MS, 0L),
                lastSyncError = prefs.getString(K_LAST_ERR, "").orEmpty(),
                syncedOverallHash = prefs.getString(K_SYNCED_HASH, "").orEmpty(),
                syncedSunshadeHash = prefs.getString(K_SYNCED_SUN_HASH, "").orEmpty(),
                syncedRtdHash = prefs.getString(K_SYNCED_RTD_HASH, "").orEmpty(),
                syncedDeterHash = prefs.getString(K_SYNCED_DETER_HASH, "").orEmpty(),
                syncedValetHash = prefs.getString(K_SYNCED_VALET_HASH, "").orEmpty(),
                syncedAutoSentryHash = prefs.getString(K_SYNCED_AUTOSENTRY_HASH, "").orEmpty(),
                currentOverallHash = prefs.getString(K_CUR_HASH, "").orEmpty(),
                outdatedSinceMs = prefs.getLong(K_OUTDATED_SINCE_MS, 0L),
                syncRequested = prefs.getBoolean(K_SYNC_REQUESTED, false),
                valetSyncPending = prefs.getBoolean(K_VALET_SYNC_PENDING, false),
                defaultComfortOnConnect = prefs.getBoolean(K_COMFORT_DEFAULT, false),
                defaultDriveMode = if (prefs.contains(K_DEFAULT_DRIVE_MODE)) {
                    sanitizeDriveMode(prefs.getString(K_DEFAULT_DRIVE_MODE, "off"))
                } else {
                    if (prefs.getBoolean(K_COMFORT_DEFAULT, false)) "comfort" else "off"
                },
                driveProfiles = DriveProfilesConfig.fromJson(prefs.getString(K_DRIVE_PROFILES_JSON, null)),
                preserveSmartClimateHandoff = prefs.getBoolean(K_CLIMATE_HANDOFF, true),
                keepRecircOnAcOff = prefs.getBoolean(K_KEEP_RECIRC_AC_OFF, false),
                autoSeatVentEnabled = prefs.getBoolean(K_AUTO_SEAT_VENT, false),
                autoSeatVentMinC = prefs.getInt(K_AUTO_SEAT_VENT_MIN_C, DEFAULT_SEAT_VENT_MIN_C),
                autoSeatVentSeats = prefs.getInt(K_AUTO_SEAT_VENT_SEATS, DEFAULT_SEAT_VENT_SEATS),
                autoSeatVentLevel = prefs.getInt(K_AUTO_SEAT_VENT_LEVEL, DEFAULT_SEAT_VENT_LEVEL),
                autoSeatHeatEnabled = prefs.getBoolean(K_AUTO_SEAT_HEAT, false),
                autoSeatHeatMaxC = prefs.getInt(K_AUTO_SEAT_HEAT_MAX_C, DEFAULT_SEAT_HEAT_MAX_C),
                autoSeatHeatSeats = prefs.getInt(K_AUTO_SEAT_HEAT_SEATS, DEFAULT_SEAT_HEAT_SEATS),
                autoSeatHeatLevel = prefs.getInt(K_AUTO_SEAT_HEAT_LEVEL, DEFAULT_SEAT_HEAT_LEVEL),
                autoSteerHeatEnabled = prefs.getBoolean(K_AUTO_STEER_HEAT, false),
                autoSteerHeatLevel = prefs.getInt(K_AUTO_STEER_HEAT_LEVEL, DEFAULT_STEER_HEAT_LEVEL),
                autoDriverMassageEnabled = prefs.getBoolean(K_AUTO_DRIVER_MASSAGE, false),
                autoMassageDelayMin = prefs.getInt(K_AUTO_MASSAGE_DELAY_MIN, DEFAULT_MASSAGE_DELAY_MIN),
                autoMassageSeats = prefs.getInt(K_AUTO_MASSAGE_SEATS, DEFAULT_MASSAGE_SEATS),
                autoMassageLevel = prefs.getInt(K_AUTO_MASSAGE_LEVEL, DEFAULT_MASSAGE_LEVEL),
                autoDeterOnAlarm = tier4.enabled,
                autoDeterOnAlert = tier3.enabled,
                deterVoiceEnabled = tier4.voice != "none",
                deterChimeEnabled = tier4.sound != "none",
                deterLightsEnabled = tier4.hasAnyLight,
                voiceLang = prefs.getString(K_VOICE_LANG, DEFAULT_VOICE_LANG).orEmpty(),
                tier3Deter = tier3,
                tier4Deter = tier4,
                tier3CustomAudioLabel = prefs.getString(K_T3_CUSTOM_LABEL, "").orEmpty(),
                tier4CustomAudioLabel = prefs.getString(K_T4_CUSTOM_LABEL, "").orEmpty(),
                valetMaxSpeedKmh = prefs.getInt(K_VALET_MAX_SPEED, DEFAULT_VALET_MAX_SPEED_KMH),
                valetAutoLockIdleMin = prefs.getInt(K_VALET_IDLE_MIN, DEFAULT_VALET_IDLE_LOCK_MIN),
                valetEnforceComfort = prefs.getBoolean(K_VALET_COMFORT, true),
                valetCabinWarnings = prefs.getBoolean(K_VALET_CABIN_WARN, true),
                valetGeofenceRadiusM = prefs.getInt(K_VALET_GEOFENCE_M, DEFAULT_VALET_GEOFENCE_M),
            ),
        )
    }

    private fun write(c: CarBridgeConfig) {
        prefs.edit().apply {
            putLong(K_LOCAL_VER, c.localCfgVersion)
            putLong(K_SYNCED_VER, c.syncedCfgVersion)
            putLong(K_LAST_SYNCED_MS, c.lastSyncedAtMs)
            putLong(K_LAST_ATTEMPT_MS, c.lastSyncAttemptAtMs)
            putString(K_LAST_ERR, c.lastSyncError)
            putString(K_SYNCED_HASH, c.syncedOverallHash)
            putString(K_SYNCED_SUN_HASH, c.syncedSunshadeHash)
            putString(K_SYNCED_RTD_HASH, c.syncedRtdHash)
            putString(K_SYNCED_DETER_HASH, c.syncedDeterHash)
            putString(K_SYNCED_VALET_HASH, c.syncedValetHash)
            putString(K_SYNCED_AUTOSENTRY_HASH, c.syncedAutoSentryHash)
            putString(K_CUR_HASH, c.currentOverallHash)
            putLong(K_OUTDATED_SINCE_MS, c.outdatedSinceMs)
            putBoolean(K_SYNC_REQUESTED, c.syncRequested)
            putBoolean(K_VALET_SYNC_PENDING, c.valetSyncPending)
            putBoolean(K_COMFORT_DEFAULT, c.defaultDriveMode == "comfort")
            putString(K_DEFAULT_DRIVE_MODE, c.defaultDriveMode)
            putString(K_DRIVE_PROFILES_JSON, c.driveProfiles.toJson())
            putBoolean(K_CLIMATE_HANDOFF, c.preserveSmartClimateHandoff)
            putBoolean(K_KEEP_RECIRC_AC_OFF, c.keepRecircOnAcOff)
            putBoolean(K_AUTO_SEAT_VENT, c.autoSeatVentEnabled)
            putInt(K_AUTO_SEAT_VENT_MIN_C, c.autoSeatVentMinC)
            putInt(K_AUTO_SEAT_VENT_SEATS, c.autoSeatVentSeats)
            putInt(K_AUTO_SEAT_VENT_LEVEL, c.autoSeatVentLevel)
            putBoolean(K_AUTO_SEAT_HEAT, c.autoSeatHeatEnabled)
            putInt(K_AUTO_SEAT_HEAT_MAX_C, c.autoSeatHeatMaxC)
            putInt(K_AUTO_SEAT_HEAT_SEATS, c.autoSeatHeatSeats)
            putInt(K_AUTO_SEAT_HEAT_LEVEL, c.autoSeatHeatLevel)
            putBoolean(K_AUTO_STEER_HEAT, c.autoSteerHeatEnabled)
            putInt(K_AUTO_STEER_HEAT_LEVEL, c.autoSteerHeatLevel)
            putBoolean(K_AUTO_DRIVER_MASSAGE, c.autoDriverMassageEnabled)
            putInt(K_AUTO_MASSAGE_DELAY_MIN, c.autoMassageDelayMin)
            putInt(K_AUTO_MASSAGE_SEATS, c.autoMassageSeats)
            putInt(K_AUTO_MASSAGE_LEVEL, c.autoMassageLevel)
            putBoolean(K_DETER_ALARM, c.tier4Deter.enabled)
            putBoolean(K_DETER_ALERT, c.tier3Deter.enabled)
            putBoolean(K_DETER_VOICE, c.tier4Deter.voice != "none")
            putBoolean(K_DETER_CHIME, c.tier4Deter.sound != "none")
            putBoolean(K_DETER_LIGHTS, c.tier4Deter.hasAnyLight)
            putString(K_VOICE_LANG, c.voiceLang)
            putBoolean(K_T3_CFG, true)
            putBoolean(K_T3_ENABLED, c.tier3Deter.enabled)
            putString(K_T3_SOUND, c.tier3Deter.sound)
            putString(K_T3_VOICE, c.tier3Deter.voice)
            putString(K_T3_CLOUD_LIGHTS, c.tier3Deter.cloudLights)
            putBoolean(K_T3_POSITION, c.tier3Deter.positionLights)
            putBoolean(K_T3_HAZARD, c.tier3Deter.hazard)
            putBoolean(K_T3_REAR_FOG, c.tier3Deter.rearFog)
            putBoolean(K_T3_HIGH_BEAM, c.tier3Deter.highBeam)
            putString(K_T3_CUSTOM_LABEL, c.tier3CustomAudioLabel)
            putBoolean(K_T4_CFG, true)
            putBoolean(K_T4_ENABLED, c.tier4Deter.enabled)
            putString(K_T4_SOUND, c.tier4Deter.sound)
            putString(K_T4_VOICE, c.tier4Deter.voice)
            putString(K_T4_CLOUD_LIGHTS, c.tier4Deter.cloudLights)
            putBoolean(K_T4_POSITION, c.tier4Deter.positionLights)
            putBoolean(K_T4_HAZARD, c.tier4Deter.hazard)
            putBoolean(K_T4_REAR_FOG, c.tier4Deter.rearFog)
            putBoolean(K_T4_HIGH_BEAM, c.tier4Deter.highBeam)
            putString(K_T4_CUSTOM_LABEL, c.tier4CustomAudioLabel)
            putInt(K_VALET_MAX_SPEED, c.valetMaxSpeedKmh)
            putInt(K_VALET_IDLE_MIN, c.valetAutoLockIdleMin)
            putBoolean(K_VALET_COMFORT, c.valetEnforceComfort)
            putBoolean(K_VALET_CABIN_WARN, c.valetCabinWarnings)
            putInt(K_VALET_GEOFENCE_M, c.valetGeofenceRadiusM)
        }.apply()
    }

    companion object {
        const val DEFAULT_VALET_MAX_SPEED_KMH = 30
        const val DEFAULT_VALET_IDLE_LOCK_MIN = 5
        const val DEFAULT_VALET_GEOFENCE_M = 300
        const val DEFAULT_VOICE_LANG = "es"
        const val SEAT_DRIVER = 1
        const val SEAT_PASSENGER = 2
        const val SEAT_REAR = 4
        const val DEFAULT_SEAT_VENT_MIN_C = 25
        const val DEFAULT_SEAT_VENT_SEATS = SEAT_DRIVER or SEAT_PASSENGER
        const val DEFAULT_SEAT_VENT_LEVEL = 0
        const val DEFAULT_SEAT_HEAT_MAX_C = 14
        const val DEFAULT_SEAT_HEAT_SEATS = SEAT_DRIVER or SEAT_PASSENGER or SEAT_REAR
        const val DEFAULT_SEAT_HEAT_LEVEL = 0
        const val DEFAULT_STEER_HEAT_LEVEL = 0
        const val DEFAULT_MASSAGE_DELAY_MIN = 20
        const val DEFAULT_MASSAGE_SEATS = SEAT_DRIVER
        const val DEFAULT_MASSAGE_LEVEL = 2
        val VALET_SPEED_PRESETS_KMH = listOf(20, 30, 40, 50)
        val VALET_IDLE_PRESETS_MIN = listOf(3, 5, 10, 15)
        /** `0` = Off; otherwise meters from Valet handover anchor. */
        val VALET_GEOFENCE_PRESETS_M = listOf(0, 150, 300, 500, 1000)
        val SEAT_VENT_PRESETS_C = listOf(22, 24, 25, 27, 30)
        val SEAT_HEAT_PRESETS_C = listOf(8, 12, 14, 16, 18)
        val SEAT_LEVEL_PRESETS_AUTO = listOf(0, 1, 2, 3)
        val MASSAGE_LEVEL_PRESETS = listOf(1, 2, 3)
        val MASSAGE_DELAY_PRESETS_MIN = listOf(0, 15, 20, 30)

        const val SEC_SUNSHADE = "sunshade"
        const val SEC_RTD = "rtd"
        const val SEC_DETER = "deter"
        const val SEC_VALET = "valet"
        const val SEC_AUTOSENTRY = "autosentry"

        private const val PREFS_NAME = "oz_car_bridge"
        private const val K_LOCAL_VER = "local_cfg_ver"
        private const val K_SYNCED_VER = "synced_cfg_ver"
        private const val K_LAST_SYNCED_MS = "last_synced_ms"
        private const val K_LAST_ATTEMPT_MS = "last_attempt_ms"
        private const val K_LAST_ERR = "last_sync_err"
        private const val K_SYNCED_HASH = "synced_overall_hash"
        private const val K_SYNCED_SUN_HASH = "synced_sun_hash"
        private const val K_SYNCED_RTD_HASH = "synced_rtd_hash"
        private const val K_SYNCED_DETER_HASH = "synced_deter_hash"
        private const val K_SYNCED_VALET_HASH = "synced_valet_hash"
        private const val K_SYNCED_AUTOSENTRY_HASH = "synced_autosentry_hash"
        private const val K_CUR_HASH = "current_overall_hash"
        private const val K_OUTDATED_SINCE_MS = "outdated_since_ms"
        private const val K_SYNC_REQUESTED = "sync_requested"
        private const val K_VALET_SYNC_PENDING = "valet_sync_pending"
        private const val K_LAST_LIVE_JSON = "last_live_status_json"
        private const val K_LAST_LIVE_AT_MS = "last_live_status_at_ms"
        private const val K_LAST_LIVE_TRANSPORT = "last_live_status_transport"
        private const val K_OFFLINE_SENTRY_HINT = "offline_sentry_hint"
        private const val K_OFFLINE_SENTRY_HINT_MS = "offline_sentry_hint_ms"
        const val HINT_SENTRY_STANDBY = "standby"
        const val HINT_SENTRY_MANUAL_OFF = "manual_off"
        const val HINT_SENTRY_TRUSTED_SKIP = "trusted_skip"
        const val OFFLINE_SENTRY_HINT_MAX_AGE_MS = 15 * 60_000L
        private const val K_COMFORT_DEFAULT = "rtd_comfort_default"
        private const val K_DEFAULT_DRIVE_MODE = "rtd_default_drive_mode"
        private const val K_DRIVE_PROFILES_JSON = "rtd_drive_profiles_json"
        private const val K_CLIMATE_HANDOFF = "rtd_climate_handoff"
        private const val K_KEEP_RECIRC_AC_OFF = "rtd_keep_recirc_ac_off"
        private const val K_AUTO_SEAT_VENT = "rtd_auto_seat_vent"
        private const val K_AUTO_SEAT_VENT_MIN_C = "rtd_auto_seat_vent_min_c"
        private const val K_AUTO_SEAT_VENT_SEATS = "rtd_auto_seat_vent_seats"
        private const val K_AUTO_SEAT_VENT_LEVEL = "rtd_auto_seat_vent_level"
        private const val K_AUTO_SEAT_HEAT = "rtd_auto_seat_heat"
        private const val K_AUTO_SEAT_HEAT_MAX_C = "rtd_auto_seat_heat_max_c"
        private const val K_AUTO_SEAT_HEAT_SEATS = "rtd_auto_seat_heat_seats"
        private const val K_AUTO_SEAT_HEAT_LEVEL = "rtd_auto_seat_heat_level"
        private const val K_AUTO_STEER_HEAT = "rtd_auto_steer_heat"
        private const val K_AUTO_STEER_HEAT_LEVEL = "rtd_auto_steer_heat_level"
        private const val K_AUTO_DRIVER_MASSAGE = "rtd_auto_driver_massage"
        private const val K_AUTO_MASSAGE_DELAY_MIN = "rtd_auto_massage_delay_min"
        private const val K_AUTO_MASSAGE_SEATS = "rtd_auto_massage_seats"
        private const val K_AUTO_MASSAGE_LEVEL = "rtd_auto_massage_level"
        private const val K_DETER_ALARM = "deter_alarm"
        private const val K_DETER_ALERT = "deter_alert"
        private const val K_DETER_VOICE = "deter_voice"
        private const val K_DETER_CHIME = "deter_chime"
        private const val K_DETER_LIGHTS = "deter_lights"
        private const val K_VOICE_LANG = "voice_lang"
        private const val K_T3_CFG = "deter_t3_cfg"
        private const val K_T3_ENABLED = "deter_t3_enabled"
        private const val K_T3_SOUND = "deter_t3_sound"
        private const val K_T3_VOICE = "deter_t3_voice"
        private const val K_T3_CLOUD_LIGHTS = "deter_t3_cloud_lights"
        private const val K_T3_POSITION = "deter_t3_position"
        private const val K_T3_HAZARD = "deter_t3_hazard"
        private const val K_T3_REAR_FOG = "deter_t3_rear_fog"
        private const val K_T3_HIGH_BEAM = "deter_t3_high_beam"
        private const val K_T3_CUSTOM_LABEL = "deter_t3_custom_label"
        private const val K_T4_CFG = "deter_t4_cfg"
        private const val K_T4_ENABLED = "deter_t4_enabled"
        private const val K_T4_SOUND = "deter_t4_sound"
        private const val K_T4_VOICE = "deter_t4_voice"
        private const val K_T4_CLOUD_LIGHTS = "deter_t4_cloud_lights"
        private const val K_T4_POSITION = "deter_t4_position"
        private const val K_T4_HAZARD = "deter_t4_hazard"
        private const val K_T4_REAR_FOG = "deter_t4_rear_fog"
        private const val K_T4_HIGH_BEAM = "deter_t4_high_beam"
        private const val K_T4_CUSTOM_LABEL = "deter_t4_custom_label"
        private const val K_VALET_MAX_SPEED = "valet_max_speed_kmh"
        private const val K_VALET_IDLE_MIN = "valet_idle_lock_min"
        private const val K_VALET_COMFORT = "valet_enforce_comfort"
        private const val K_VALET_CABIN_WARN = "valet_cabin_warnings"
        private const val K_VALET_GEOFENCE_M = "valet_geofence_m"

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        @Volatile
        private var instance: CarBridgeStore? = null

        fun get(context: Context): CarBridgeStore {
            val appCtx = context.applicationContext
            instance?.let { return it }
            return synchronized(this) {
                instance ?: CarBridgeStore(
                    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                ).also { created ->
                    created.ensureUpgradeBaseline(appCtx)
                    instance = created
                }
            }
        }

        fun sanitizeGeofenceM(raw: Int): Int = if (raw <= 0) 0 else raw.coerceIn(100, 5000)

        fun sanitizeDeterSound(raw: String): String = when (raw.trim().lowercase()) {
            "chime" -> "chime"
            "chirp" -> "chirp"
            "siren" -> "siren"
            "custom" -> "custom"
            else -> "none"
        }

        fun sanitizeDeterVoice(raw: String): String = when (raw.trim().lowercase()) {
            "sentry", "recording" -> "sentry"
            "step_back", "stepback" -> "step_back"
            "owner_watching", "watching" -> "owner_watching"
            else -> "none"
        }

        fun sanitizeCloudLights(raw: String): String = when (raw.trim().lowercase()) {
            "flash" -> "flash"
            "flash_horn", "flashhorn", "horn" -> "flash_horn"
            else -> "none"
        }

        fun sanitizeTierProfile(p: DeterTierProfile): DeterTierProfile = p.copy(
            sound = sanitizeDeterSound(p.sound),
            voice = sanitizeDeterVoice(p.voice),
            cloudLights = sanitizeCloudLights(p.cloudLights),
        )

        fun sanitizeSeatMask(raw: Int, allowedBits: Int, fallback: Int): Int {
            val masked = raw and allowedBits
            return if (masked != 0) masked else fallback
        }

        /** Toggles [bit] inside [currentMask], refusing to clear the last remaining selected seat. */
        fun toggleSeatBit(currentMask: Int, bit: Int, allowedBits: Int): Int {
            val next = (currentMask xor bit) and allowedBits
            return if (next != 0) next else (currentMask and allowedBits)
        }

        fun sanitizeDriveMode(raw: String?): String = when (raw?.trim()?.lowercase(java.util.Locale.ROOT)) {
            "comfort" -> "comfort"
            "standard" -> "standard"
            "sport" -> "sport"
            else -> "off"
        }

        fun sanitize(c: CarBridgeConfig): CarBridgeConfig {
            val t3 = sanitizeTierProfile(c.tier3Deter)
            val t4 = sanitizeTierProfile(c.tier4Deter)
            val cleanDriveMode = sanitizeDriveMode(
                if (c.defaultDriveMode.isNotBlank()) c.defaultDriveMode
                else if (c.defaultComfortOnConnect) "comfort" else "off",
            )
            return c.copy(
                localCfgVersion = c.localCfgVersion.coerceAtLeast(0L),
                syncedCfgVersion = c.syncedCfgVersion.coerceAtLeast(0L),
                defaultDriveMode = cleanDriveMode,
                defaultComfortOnConnect = cleanDriveMode == "comfort",
                driveProfiles = c.driveProfiles.sanitized(),
                autoSeatVentMinC = c.autoSeatVentMinC.coerceIn(18, 35),
                autoSeatVentSeats = sanitizeSeatMask(c.autoSeatVentSeats, SEAT_DRIVER or SEAT_PASSENGER, DEFAULT_SEAT_VENT_SEATS),
                autoSeatVentLevel = c.autoSeatVentLevel.coerceIn(0, 3),
                autoSeatHeatMaxC = c.autoSeatHeatMaxC.coerceIn(0, 22),
                autoSeatHeatSeats = sanitizeSeatMask(c.autoSeatHeatSeats, SEAT_DRIVER or SEAT_PASSENGER or SEAT_REAR, DEFAULT_SEAT_HEAT_SEATS),
                autoSeatHeatLevel = c.autoSeatHeatLevel.coerceIn(0, 3),
                autoSteerHeatLevel = c.autoSteerHeatLevel.coerceIn(0, 3),
                autoMassageDelayMin = c.autoMassageDelayMin.coerceIn(0, 60),
                autoMassageSeats = sanitizeSeatMask(c.autoMassageSeats, SEAT_DRIVER or SEAT_PASSENGER, DEFAULT_MASSAGE_SEATS),
                autoMassageLevel = c.autoMassageLevel.coerceIn(1, 3),
                voiceLang = if (c.voiceLang.equals("en", ignoreCase = true)) "en" else "es",
                tier3Deter = t3,
                tier4Deter = t4,
                autoDeterOnAlert = t3.enabled,
                autoDeterOnAlarm = t4.enabled,
                deterChimeEnabled = t4.sound != "none",
                deterVoiceEnabled = t4.voice != "none",
                deterLightsEnabled = t4.hasAnyLight,
                tier3CustomAudioLabel = c.tier3CustomAudioLabel.trim().take(48),
                tier4CustomAudioLabel = c.tier4CustomAudioLabel.trim().take(48),
                valetMaxSpeedKmh = c.valetMaxSpeedKmh.coerceIn(15, 120),
                valetAutoLockIdleMin = c.valetAutoLockIdleMin.coerceIn(2, 30),
                valetGeofenceRadiusM = sanitizeGeofenceM(c.valetGeofenceRadiusM),
            )
        }

        /** Pure deterministic SHA-256 fingerprint of all non-transient synced settings. */
        fun computeConfigFingerprint(
            sunshadeEnabled: Boolean,
            sunriseOffsetMin: Int = 0,
            sunsetOffsetMin: Int = 0,
            bridge: CarBridgeConfig,
            autoSentryEnabled: Boolean = false,
            trustedZones: List<com.openzeekr.app.config.GeoZone> = emptyList(),
            sunshadeSkipCoveredZones: Boolean = false,
            coveredZoneNames: Set<String> = emptySet(),
            amCloseElevDeg: Int = com.openzeekr.app.autosunshade.SolarCalculator.DEFAULT_AM_CLOSE_ELEV_DEG,
            pmOpenElevDeg: Int = com.openzeekr.app.autosunshade.SolarCalculator.DEFAULT_PM_OPEN_ELEV_DEG,
        ): ConfigFingerprint {
            val s = sanitize(bridge)
            val amDeg = amCloseElevDeg.coerceIn(
                com.openzeekr.app.autosunshade.SolarCalculator.MIN_ELEV_DEG,
                com.openzeekr.app.autosunshade.SolarCalculator.MAX_ELEV_DEG,
            )
            val pmDeg = pmOpenElevDeg.coerceIn(
                com.openzeekr.app.autosunshade.SolarCalculator.MIN_ELEV_DEG,
                com.openzeekr.app.autosunshade.SolarCalculator.MAX_ELEV_DEG,
            )
            val sunRaw = "sun:$sunshadeEnabled:${sunriseOffsetMin.coerceIn(-120, 120)}:${sunsetOffsetMin.coerceIn(-120, 120)}:$amDeg:$pmDeg:$sunshadeSkipCoveredZones"
            val rtdRaw = "rtd:${s.defaultDriveMode}:${s.driveProfiles.canonicalKey()}:${s.preserveSmartClimateHandoff}" +
                ":${s.keepRecircOnAcOff}" +
                ":${s.autoSeatVentEnabled}:${s.autoSeatVentMinC}:${s.autoSeatVentSeats}:${s.autoSeatVentLevel}" +
                ":${s.autoSeatHeatEnabled}:${s.autoSeatHeatMaxC}:${s.autoSeatHeatSeats}:${s.autoSeatHeatLevel}" +
                ":${s.autoSteerHeatEnabled}:${s.autoSteerHeatLevel}" +
                ":${s.autoDriverMassageEnabled}:${s.autoMassageDelayMin}:${s.autoMassageSeats}:${s.autoMassageLevel}"
            val t3 = s.tier3Deter
            val t4 = s.tier4Deter
            val detRaw = "det:${s.voiceLang}" +
                "|t3:${t3.enabled}:${t3.sound}:${t3.voice}:${t3.positionLights}:${t3.hazard}:${t3.rearFog}:${t3.highBeam}" +
                "|t4:${t4.enabled}:${t4.sound}:${t4.voice}:${t4.positionLights}:${t4.hazard}:${t4.rearFog}:${t4.highBeam}"
            val valRaw = "val:${s.valetMaxSpeedKmh}:${s.valetAutoLockIdleMin}:${s.valetEnforceComfort}:${s.valetCabinWarnings}:${s.valetGeofenceRadiusM}"
            val zonesCanonical = trustedZones
                .take(20)
                .map { z ->
                    val cov = AutoSunshadeStore.isZoneCovered(z.name, coveredZoneNames)
                    String.format(
                        java.util.Locale.US,
                        "%s@%.5f,%.5f:%d:%b",
                        z.name.trim(),
                        z.lat,
                        z.lng,
                        z.radiusMeters.toInt().coerceIn(50, 5000),
                        cov,
                    )
                }
                .sorted()
                .joinToString(";")
            val asRaw = "as:$autoSentryEnabled:$zonesCanonical"
            val sunH = sha256Short(sunRaw)
            val rtdH = sha256Short(rtdRaw)
            val detH = sha256Short(detRaw)
            val valH = sha256Short(valRaw)
            val asH = sha256Short(asRaw)
            val allH = sha256Short("$sunH|$rtdH|$detH|$valH|$asH")
            return ConfigFingerprint(
                overall = allH,
                sunshade = sunH,
                readyToDrive = rtdH,
                deterrence = detH,
                valet = valH,
                autoSentry = asH,
            )
        }

        /** Pure state transition when comparing current settings fingerprint against last confirmed sync. */
        fun applyFingerprintDiff(
            prev: CarBridgeConfig,
            currentFp: ConfigFingerprint,
            nowMs: Long,
        ): CarBridgeConfig {
            if (prev.syncedOverallHash.isEmpty()) {
                if (prev.lastSyncedAtMs > 0L && prev.localCfgVersion > 0L && prev.syncedCfgVersion >= prev.localCfgVersion) {
                    return prev.copy(
                        syncedOverallHash = currentFp.overall,
                        syncedSunshadeHash = currentFp.sunshade,
                        syncedRtdHash = currentFp.readyToDrive,
                        syncedDeterHash = currentFp.deterrence,
                        syncedValetHash = currentFp.valet,
                        syncedAutoSentryHash = currentFp.autoSentry,
                        currentOverallHash = currentFp.overall,
                        outdatedSinceMs = 0L,
                    )
                }
                return prev.copy(
                    currentOverallHash = currentFp.overall,
                    outdatedSinceMs = if (prev.pendingSync && prev.outdatedSinceMs == 0L) nowMs else prev.outdatedSinceMs,
                )
            }
            return if (currentFp.overall == prev.syncedOverallHash) {
                // If user moved a setting away from baseline and reverted it right back -> clear pending warning cleanly.
                // If settings were ALREADY equal (e.g. user tapped Sync now while car was asleep and then reopened tab),
                // preserve syncRequested + lastSyncError so the amber warning stays visible until the car confirms!
                val wasDrifted = prev.currentOverallHash.isNotEmpty() && prev.currentOverallHash != prev.syncedOverallHash
                if (wasDrifted && !prev.valetSyncPending) {
                    prev.copy(
                        currentOverallHash = currentFp.overall,
                        outdatedSinceMs = 0L,
                        syncRequested = false,
                        lastSyncError = "",
                        syncedCfgVersion = maxOf(prev.syncedCfgVersion, prev.localCfgVersion),
                    )
                } else {
                    prev.copy(
                        currentOverallHash = currentFp.overall,
                        outdatedSinceMs = if (prev.valetSyncPending) prev.outdatedSinceMs else 0L,
                        syncedCfgVersion = if (prev.valetSyncPending || prev.syncRequested) prev.syncedCfgVersion else maxOf(prev.syncedCfgVersion, prev.localCfgVersion),
                    )
                }
            } else {
                prev.copy(
                    currentOverallHash = currentFp.overall,
                    outdatedSinceMs = if (prev.outdatedSinceMs > 0L) prev.outdatedSinceMs else nowMs,
                )
            }
        }

        private fun sha256Short(input: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return bytes.take(12).joinToString("") { "%02x".format(it) }
        }

        /** Pure payload serializer (shared by runtime worker and unit tests). */
        fun buildCarConfigPayloadJson(
            reqId: String,
            cfgVersion: Long,
            nowSec: Long,
            sunriseOffsetMin: Int = 0,
            sunsetOffsetMin: Int = 0,
            bridge: CarBridgeConfig,
            valetActive: Boolean,
            valetExpiresAtSec: Long,
            sunshadeEnabled: Boolean? = null,
            sunshadeLat: Double? = null,
            sunshadeLon: Double? = null,
            valetAnchorLat: Double? = null,
            valetAnchorLon: Double? = null,
            autoSentryEnabled: Boolean? = null,
            trustedZones: List<com.openzeekr.app.config.GeoZone> = emptyList(),
            sunshadeSkipCoveredZones: Boolean = false,
            coveredZoneNames: Set<String> = emptySet(),
            amCloseElevDeg: Int = com.openzeekr.app.autosunshade.SolarCalculator.DEFAULT_AM_CLOSE_ELEV_DEG,
            pmOpenElevDeg: Int = com.openzeekr.app.autosunshade.SolarCalculator.DEFAULT_PM_OPEN_ELEV_DEG,
        ): String {
            val s = sanitize(bridge)
            return buildJsonObject {
            put("cmd", "car_cfg")
            put("reqId", reqId)
            put("cfgVersion", cfgVersion.coerceAtLeast(1L))
            put("ts", nowSec)
            putJsonObject("sunshade") {
                if (sunshadeEnabled != null) put("enabled", sunshadeEnabled)
                put("riseOffsetMin", sunriseOffsetMin.coerceIn(-120, 120))
                put("setOffsetMin", sunsetOffsetMin.coerceIn(-120, 120))
                put(
                    "amCloseElevDeg",
                    amCloseElevDeg.coerceIn(
                        com.openzeekr.app.autosunshade.SolarCalculator.MIN_ELEV_DEG,
                        com.openzeekr.app.autosunshade.SolarCalculator.MAX_ELEV_DEG,
                    ),
                )
                put(
                    "pmOpenElevDeg",
                    pmOpenElevDeg.coerceIn(
                        com.openzeekr.app.autosunshade.SolarCalculator.MIN_ELEV_DEG,
                        com.openzeekr.app.autosunshade.SolarCalculator.MAX_ELEV_DEG,
                    ),
                )
                put("skipCoveredZones", sunshadeSkipCoveredZones)
                if (sunshadeLat != null && sunshadeLon != null &&
                    sunshadeLat.isFinite() && sunshadeLon.isFinite() &&
                    sunshadeLat in -90.0..90.0 && sunshadeLon in -180.0..180.0
                ) {
                    put("lat", sunshadeLat)
                    put("lon", sunshadeLon)
                }
            }
            putJsonObject("readyToDrive") {
                put("defaultComfortOnConnect", s.defaultDriveMode == "comfort")
                put("defaultDriveMode", s.defaultDriveMode)
                put("driveProfilesJson", s.driveProfiles.toJson())
                put("preserveSmartClimateHandoff", s.preserveSmartClimateHandoff)
                put("keepRecircOnAcOff", s.keepRecircOnAcOff)
                put("autoSeatVentEnabled", s.autoSeatVentEnabled)
                put("autoSeatVentMinC", s.autoSeatVentMinC)
                put("autoSeatVentSeats", s.autoSeatVentSeats)
                put("autoSeatVentLevel", s.autoSeatVentLevel)
                put("autoSeatHeatEnabled", s.autoSeatHeatEnabled)
                put("autoSeatHeatMaxC", s.autoSeatHeatMaxC)
                put("autoSeatHeatSeats", s.autoSeatHeatSeats)
                put("autoSeatHeatLevel", s.autoSeatHeatLevel)
                put("autoSteerHeatEnabled", s.autoSteerHeatEnabled)
                put("autoSteerHeatLevel", s.autoSteerHeatLevel)
                put("autoDriverMassageEnabled", s.autoDriverMassageEnabled)
                put("autoMassageDelayMin", s.autoMassageDelayMin)
                put("autoMassageSeats", s.autoMassageSeats)
                put("autoMassageLevel", s.autoMassageLevel)
            }
            putJsonObject("deterrence") {
                val t3 = s.tier3Deter
                val t4 = s.tier4Deter
                put("autoDeterOnAlarm", t4.enabled)
                put("autoDeterOnAlert", t3.enabled)
                put("voiceEnabled", t4.voice != "none")
                put("chimeEnabled", t4.sound != "none")
                put("lightsEnabled", t4.hasAnyLight)
                put("lang", s.voiceLang)
                putJsonObject("tier3") {
                    put("enabled", t3.enabled)
                    put("sound", t3.sound)
                    put("voice", t3.voice)
                    put("positionLights", t3.positionLights)
                    put("hazard", t3.hazard)
                    put("rearFog", t3.rearFog)
                    put("highBeam", t3.highBeam)
                }
                putJsonObject("tier4") {
                    put("enabled", t4.enabled)
                    put("sound", t4.sound)
                    put("voice", t4.voice)
                    put("positionLights", t4.positionLights)
                    put("hazard", t4.hazard)
                    put("rearFog", t4.rearFog)
                    put("highBeam", t4.highBeam)
                }
            }
            putJsonObject("valet") {
                put("active", valetActive)
                put("expiresAtSec", if (valetActive) valetExpiresAtSec.coerceAtLeast(0L) else 0L)
                put("maxSpeedKmh", bridge.valetMaxSpeedKmh.coerceIn(15, 120))
                put("autoLockIdleMin", bridge.valetAutoLockIdleMin.coerceIn(2, 30))
                put("enforceComfort", bridge.valetEnforceComfort)
                put("cabinWarnings", bridge.valetCabinWarnings)
                put("geofenceRadiusM", sanitizeGeofenceM(bridge.valetGeofenceRadiusM))
                if (valetActive && valetAnchorLat != null && valetAnchorLon != null &&
                    valetAnchorLat.isFinite() && valetAnchorLon.isFinite() &&
                    valetAnchorLat in -90.0..90.0 && valetAnchorLon in -180.0..180.0 &&
                    (valetAnchorLat != 0.0 || valetAnchorLon != 0.0)
                ) {
                    put("anchorLat", valetAnchorLat)
                    put("anchorLon", valetAnchorLon)
                }
            }
            if (autoSentryEnabled != null) {
                putJsonObject("autoSentry") {
                    put("enabled", autoSentryEnabled)
                    put(
                        "trustedZones",
                        kotlinx.serialization.json.buildJsonArray {
                            trustedZones.take(20).forEach { z ->
                                if (z.lat.isFinite() && z.lng.isFinite() &&
                                    z.lat in -90.0..90.0 && z.lng in -180.0..180.0 &&
                                    (z.lat != 0.0 || z.lng != 0.0)
                                ) {
                                    add(
                                        buildJsonObject {
                                            put("name", z.name.trim())
                                            put("lat", z.lat)
                                            put("lon", z.lng)
                                            put("radiusM", z.radiusMeters.toInt().coerceIn(50, 5000))
                                            if (AutoSunshadeStore.isZoneCovered(z.name, coveredZoneNames)) {
                                                put("covered", true)
                                            }
                                        },
                                    )
                                }
                            }
                        },
                    )
                }
            }
            }.toString()
        }

        /** Pure parser for `zeekr-shortcut-car`'s `car,status` JSON body. */
        fun parseLiveStatusJson(rawJson: String, receivedAtMs: Long = System.currentTimeMillis()): CarLiveStatus? {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
            val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
            val ts = obj.longOf("ts") ?: (receivedAtMs / 1000L)
            return CarLiveStatus(
                carTsSec = ts,
                receivedAtMs = receivedAtMs,
                cfgVersion = obj.longOf("cfgVersion") ?: 0L,
                valetActive = obj.boolOf("valet") ?: false,
                cabinC = obj.doubleOf("cabinC"),
                outC = obj.doubleOf("outC"),
                soc = obj.intOf("soc"),
                rangeKm = obj.intOf("rangeKm"),
                battC = obj.doubleOf("battC"),
                odoKm = obj.intOf("odoKm"),
                speedKmh = obj.intOf("speedKmh"),
                gear = obj.strOf("gear"),
                sentry = obj.intOf("sentry"),
                driveMode = obj.intOf("driveMode"),
                doorsMask = obj.intOf("doorsMask") ?: 0,
                chargePortOpen = obj.boolOf("chargePortOpen"),
                shadeStep = obj.intOf("shadeStep"),
                shadePct = obj.intOf("shadePct"),
                locked = obj.boolOf("locked"),
                ign = obj.strOf("ign"),
                pwrFlow = obj.intOf("pwrFlow"),
                seatsMask = obj.intOf("seatsMask"),
                drvBelt = obj.boolOf("drvBelt"),
                lightsMask = obj.intOf("lightsMask"),
                winFL = obj.intOf("winFL"),
                winFR = obj.intOf("winFR"),
                winRL = obj.intOf("winRL"),
                winRR = obj.intOf("winRR"),
                hvacOn = obj.boolOf("hvacOn"),
                hvacDrvC = obj.doubleOf("hvacDrvC"),
                hvacPasC = obj.doubleOf("hvacPasC"),
                screenOn = obj.boolOf("screenOn"),
                recording = obj.boolOf("recording"),
                usbFreeGb = obj.doubleOf("usbFreeGb"),
                usbTotalGb = obj.doubleOf("usbTotalGb"),
                lat = obj.doubleOf("lat"),
                lon = obj.doubleOf("lon"),
                appVer = obj.strOf("appVer"),
                mirrorFold = obj.intOf("mirrorFold"),
                circ = obj.intOf("circ"),
                btBridge = obj.strOf("btBridge"),
                autoSentryManualOff = obj.boolOf("autoSentryManualOff") ?: false,
                rainOpenedToday = obj.boolOf("rainOpenedToday") ?: false,
            )
        }

        /** Pure evaluator: true when the car recently confirmed Sentry Standby/Armed locally and was not manually turned OFF. */
        fun isOfflineSentryPreArmed(
            hint: String?,
            hintAtMs: Long,
            liveStatus: CarLiveStatus?,
            nowMs: Long,
            maxAgeMs: Long = OFFLINE_SENTRY_HINT_MAX_AGE_MS,
        ): Boolean {
            if (isManualSentryOffRecent(hint, hintAtMs, liveStatus, nowMs, maxAgeMs)) return false
            val hintFresh = hintAtMs > 0L && (nowMs - hintAtMs) in 0L..maxAgeMs
            if (hintFresh && hint == HINT_SENTRY_TRUSTED_SKIP) return false
            if (hintFresh && hint == HINT_SENTRY_STANDBY) return true
            if (liveStatus != null) {
                val snapAt = effectiveTimestampMs(liveStatus)
                val snapFresh = snapAt > 0L && (nowMs - snapAt) in 0L..maxAgeMs
                if (snapFresh && (liveStatus.sentry ?: 0) >= 1) return true
            }
            return false
        }

        /** Pure evaluator: true when the driver explicitly turned Sentry OFF while in P within [maxAgeMs]. */
        fun isManualSentryOffRecent(
            hint: String?,
            hintAtMs: Long,
            liveStatus: CarLiveStatus?,
            nowMs: Long,
            maxAgeMs: Long = OFFLINE_SENTRY_HINT_MAX_AGE_MS,
        ): Boolean {
            val hintFresh = hintAtMs > 0L && (nowMs - hintAtMs) in 0L..maxAgeMs
            if (hintFresh && hint == HINT_SENTRY_MANUAL_OFF) return true
            if (liveStatus != null && liveStatus.autoSentryManualOff) {
                val snapAt = effectiveTimestampMs(liveStatus)
                if (snapAt > 0L && (nowMs - snapAt) in 0L..maxAgeMs) return true
            }
            return false
        }

        /**
         * Pure helper reconciling Cloud Sentry ON/OFF with the persisted Telemetry snapshot.
         * When Sentry is OFF while parked & dark (`screenOn == false` and speed < 1), also clears
         * stale `recording = true` so Dashcam never stays stuck on "Recording" after remote disarm.
         */
        internal fun applyCloudSentryToLiveStatus(cur: CarLiveStatus, armed: Boolean): CarLiveStatus? {
            val nextSentry = when {
                !armed -> 0
                cur.sentry == null || cur.sentry == 0 -> 2
                else -> cur.sentry
            }
            val parkedDark = cur.screenOn == false && (cur.speedKmh ?: 0) < 1
            val nextRecording = if (!armed && parkedDark && cur.recording == true) {
                false
            } else {
                cur.recording
            }
            if (nextSentry == cur.sentry && nextRecording == cur.recording) return null
            return cur.copy(sentry = nextSentry, recording = nextRecording)
        }

        /** Best capture timestamp in ms for ordering snapshots (`carTsSec` when set, else `receivedAtMs`). */
        fun effectiveTimestampMs(status: CarLiveStatus): Long =
            if (status.carTsSec > 0L) status.carTsSec * 1000L else status.receivedAtMs

        /**
         * Returns true when [candidate] should replace [existing] during passive/background ingestion:
         * always true when [existing] is null, otherwise only when [candidate] is strictly newer.
         */
        fun isNewerLiveStatus(candidate: CarLiveStatus, existing: CarLiveStatus?): Boolean {
            if (existing == null) return true
            return effectiveTimestampMs(candidate) > effectiveTimestampMs(existing)
        }

        private fun JsonObject.strOf(key: String): String? =
            (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

        private fun JsonObject.intOf(key: String): Int? =
            (this[key] as? JsonPrimitive)?.intOrNull

        private fun JsonObject.longOf(key: String): Long? =
            (this[key] as? JsonPrimitive)?.longOrNull

        private fun JsonObject.doubleOf(key: String): Double? =
            (this[key] as? JsonPrimitive)?.doubleOrNull

        private fun JsonObject.boolOf(key: String): Boolean? =
            (this[key] as? JsonPrimitive)?.booleanOrNull
    }
}
