package com.openzeekr.app.carlogs

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class TripLogEntry(
    val id: Long,
    val startSec: Long,
    val endSec: Long,
    val distKm: Double,
    val startSoc: Int,
    val endSoc: Int,
    val startRangeKm: Int,
    val endRangeKm: Int,
    val avgSpeedKmh: Double,
    val maxSpeedKmh: Int,
    val regenPct: Int,
    val avgOutC: Double? = null,
    val startZone: String = "",
    val endZone: String = "",
    // Rich energy-model telemetry (populated by zeekr-shortcut-car v4.25.5.27+, null/empty on older trips)
    val startSocF: Float? = null,
    val endSocF: Float? = null,
    val startLat: Double? = null,
    val startLon: Double? = null,
    val endLat: Double? = null,
    val endLon: Double? = null,
    val elevGainM: Int? = null,
    val elevLossM: Int? = null,
    val sumDistV2: Double? = null,
    val cityDistKm: Double? = null,
    val arterialDistKm: Double? = null,
    val highwayDistKm: Double? = null,
    val idleSec: Int? = null,
    val driveMode: String = "",
    val sportPct: Int? = null,
    val standardPct: Int? = null,
    val avgThrottlePct: Double? = null,
    val frictionBrakePct: Int? = null,
    val avgInC: Double? = null,
    val startInC: Double? = null,
    val avgBattC: Double? = null,
    val startBattC: Double? = null,
    val hvacOnPct: Int? = null,
    val avgHvacSetC: Double? = null,
    val avgShadeOpenPct: Int? = null,
    val nightPct: Int? = null,
    val routePts: String = "",
    // Fused phone-sensor telemetry (Z Fold barometer elevation + linear accel driving style)
    val phoneBaroGainM: Int? = null,
    val phoneBaroLossM: Int? = null,
    val phoneAccelRms: Double? = null,
    val phoneHardAccelCount: Int? = null,
    // Cloud Journey fallback efficiency (Wh/km) when car-side trip logger did not run (id < 0)
    val cloudWhPerKm: Int? = null,
    // True when driven without owner's OpenZeekr BT and not within 50 m of owner's phone GPS
    val isGuestDrive: Boolean = false,
) {
    val durationMin: Int get() = (((endSec - startSec).coerceAtLeast(0L) + 30L) / 60L).toInt()
    val socUsedPct: Int get() = if (startSoc in 0..100 && endSoc in 0..100) (startSoc - endSoc).coerceAtLeast(0) else 0
    val socUsedPrecisePct: Double
        get() = when {
            startSocF != null && endSocF != null && startSocF in 0f..100f && endSocF in 0f..100f ->
                (startSocF - endSocF).toDouble().coerceAtLeast(0.0)
            else -> socUsedPct.toDouble()
        }

    fun estimatedKwh(batteryCapacityKwh: Double): Double =
        (socUsedPrecisePct / 100.0) * batteryCapacityKwh.coerceIn(40.0, 150.0)

    fun whPerKm(batteryCapacityKwh: Double): Int? {
        if (distKm >= 0.5 && socUsedPrecisePct > 0.05) {
            val wh = estimatedKwh(batteryCapacityKwh) * 1000.0
            val v = (wh / distKm).toInt()
            return v.takeIf { it in 50..600 }
        }
        return cloudWhPerKm?.takeIf { it in 50..600 }
    }
}

data class ChargeLogEntry(
    val id: Long,
    val startSec: Long,
    val endSec: Long,
    val startSoc: Int,
    val endSoc: Int,
    val startRangeKm: Int,
    val endRangeKm: Int,
    val startBattC: Double? = null,
    val peakBattC: Double? = null,
    val zoneName: String = "",
    // User-editable receipt overrides (preserved across re-syncs)
    val paidCost: Double? = null,
    val exactKwh: Double? = null,
    val chargerName: String = "",
    val note: String = "",
) {
    val durationMin: Int get() = (((endSec - startSec).coerceAtLeast(0L) + 30L) / 60L).toInt()
    val socGainPct: Int get() = if (startSoc in 0..100 && endSoc in 0..100) (endSoc - startSoc).coerceAtLeast(0) else 0

    fun isHomeCharge(homeZoneHint: String): Boolean {
        val z = zoneName.trim()
        if (z.isEmpty()) return false
        val hint = homeZoneHint.trim()
        if (hint.isNotEmpty() && z.equals(hint, ignoreCase = true)) return true
        return z.equals("Home", ignoreCase = true) || z.equals("Casa", ignoreCase = true)
    }

    fun effectiveKwh(batteryCapacityKwh: Double): Double {
        exactKwh?.takeIf { it > 0.0 }?.let { return it }
        return (socGainPct / 100.0) * batteryCapacityKwh.coerceIn(40.0, 150.0)
    }

    fun effectiveCost(tariffs: TariffConfig): Double {
        paidCost?.takeIf { it >= 0.0 }?.let { return it }
        val kwh = effectiveKwh(tariffs.batteryCapacityKwh)
        val rate = if (isHomeCharge(tariffs.homeZoneName)) tariffs.homeRatePerKwh else tariffs.publicRatePerKwh
        return kwh * rate.coerceAtLeast(0.0)
    }

    val isReceiptEdited: Boolean get() = paidCost != null || exactKwh != null || chargerName.isNotBlank()

    fun avgPowerKw(batteryCapacityKwh: Double): Double? {
        val durHours = (endSec - startSec).coerceAtLeast(0L) / 3600.0
        if (durHours < (2.0 / 60.0)) return null
        val kw = effectiveKwh(batteryCapacityKwh) / durHours
        return kw.takeIf { it in 0.5..500.0 }
    }
}

data class TariffConfig(
    val currency: String = "MXN",
    val batteryCapacityKwh: Double = 100.0,
    val homeRatePerKwh: Double = 3.50,
    val publicRatePerKwh: Double = 8.50,
    val homeZoneName: String = "Home",
) {
    fun symbol(): String = when (currency.uppercase(Locale.ROOT)) {
        "EUR" -> "€"
        "USD" -> "US$"
        else -> "$"
    }

    fun formatMoney(amount: Double): String =
        String.format(Locale.US, "%s%.2f", symbol(), amount.coerceAtLeast(0.0))
}

data class YearMonthKey(
    val year: Int,
    /** 0-based Calendar month (`Calendar.JANUARY` = 0 .. `Calendar.DECEMBER` = 11). */
    val monthZeroBased: Int,
) : Comparable<YearMonthKey> {
    override fun compareTo(other: YearMonthKey): Int {
        val y = year.compareTo(other.year)
        return if (y != 0) y else monthZeroBased.compareTo(other.monthZeroBased)
    }

    fun formatLabel(locale: Locale = Locale.getDefault()): String {
        val cal = Calendar.getInstance().apply {
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, monthZeroBased)
        }
        return SimpleDateFormat("MMM yyyy", locale).format(cal.time)
    }

    companion object {
        fun fromEpochMillis(ms: Long): YearMonthKey {
            val cal = Calendar.getInstance().apply { timeInMillis = ms }
            return YearMonthKey(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH))
        }
    }
}

data class MonthlyLogsSummary(
    val totalChargedKwh: Double,
    val totalChargeCost: Double,
    val homeSessions: Int,
    val publicSessions: Int,
    val homeKwh: Double = 0.0,
    val homeCost: Double = 0.0,
    val publicKwh: Double = 0.0,
    val publicCost: Double = 0.0,
    val totalTripKm: Double,
    val tripCount: Int,
    val avgWhPerKm: Int?,
    val avgRegenPct: Int?,
    val costPerKm: Double? = null,
    val costPer100Km: Double? = null,
    val blendedRatePerKwh: Double = 0.0,
)

data class CarLogsState(
    val trips: List<TripLogEntry> = emptyList(),
    val charges: List<ChargeLogEntry> = emptyList(),
    val lastTripId: Long = 0L,
    val lastChargeId: Long = 0L,
    val lastSyncedAtMs: Long = 0L,
    val lastTransport: String = "",
    val tariffs: TariffConfig = TariffConfig(),
    val deletedTripIds: Set<Long> = emptySet(),
    val deletedChargeIds: Set<Long> = emptySet(),
) {
    fun availableMonths(nowMs: Long = System.currentTimeMillis()): List<YearMonthKey> {
        val set = LinkedHashSet<YearMonthKey>()
        set.add(YearMonthKey.fromEpochMillis(nowMs))
        charges.forEach { if (it.startSec > 0L) set.add(YearMonthKey.fromEpochMillis(it.startSec * 1000L)) }
        trips.forEach { if (it.startSec > 0L) set.add(YearMonthKey.fromEpochMillis(it.startSec * 1000L)) }
        return set.sortedDescending()
    }

    fun chargesForMonth(ym: YearMonthKey): List<ChargeLogEntry> =
        charges.filter { it.startSec > 0L && YearMonthKey.fromEpochMillis(it.startSec * 1000L) == ym }

    fun tripsForMonth(ym: YearMonthKey): List<TripLogEntry> =
        trips.filter { it.startSec > 0L && YearMonthKey.fromEpochMillis(it.startSec * 1000L) == ym }

    fun monthlySummary(nowMs: Long = System.currentTimeMillis()): MonthlyLogsSummary =
        monthlySummary(YearMonthKey.fromEpochMillis(nowMs))

    fun monthlySummary(ym: YearMonthKey): MonthlyLogsSummary {
        val monthCharges = chargesForMonth(ym)
        var homeKwh = 0.0
        var homeCost = 0.0
        var pubKwh = 0.0
        var pubCost = 0.0
        var homeCount = 0
        var pubCount = 0
        for (c in monthCharges) {
            val kwh = c.effectiveKwh(tariffs.batteryCapacityKwh)
            val cost = c.effectiveCost(tariffs)
            if (c.isHomeCharge(tariffs.homeZoneName)) {
                homeCount++
                homeKwh += kwh
                homeCost += cost
            } else {
                pubCount++
                pubKwh += kwh
                pubCost += cost
            }
        }
        val totalKwh = homeKwh + pubKwh
        val totalCost = homeCost + pubCost

        val monthTrips = tripsForMonth(ym)
        val totalKm = monthTrips.sumOf { it.distKm }
        val effList = monthTrips.mapNotNull { it.whPerKm(tariffs.batteryCapacityKwh) }
        val avgWh = if (effList.isNotEmpty()) effList.average().toInt() else null
        val regenList = monthTrips.filter { it.distKm >= 0.5 }.map { it.regenPct }
        val avgRegen = if (regenList.isNotEmpty()) regenList.average().toInt() else null

        val blendedRate = if (totalKwh > 0.1) {
            totalCost / totalKwh
        } else {
            tariffs.publicRatePerKwh
        }
        val costPerKm = when {
            totalKm >= 1.0 && totalCost > 0.0 -> totalCost / totalKm
            avgWh != null && blendedRate > 0.0 -> (avgWh / 1000.0) * blendedRate
            else -> null
        }

        return MonthlyLogsSummary(
            totalChargedKwh = totalKwh,
            totalChargeCost = totalCost,
            homeSessions = homeCount,
            publicSessions = pubCount,
            homeKwh = homeKwh,
            homeCost = homeCost,
            publicKwh = pubKwh,
            publicCost = pubCost,
            totalTripKm = totalKm,
            tripCount = monthTrips.size,
            avgWhPerKm = avgWh,
            avgRegenPct = avgRegen,
            costPerKm = costPerKm,
            costPer100Km = costPerKm?.let { it * 100.0 },
            blendedRatePerKwh = blendedRate,
        )
    }
}

data class ParsedLogsDelta(
    val trips: List<TripLogEntry>,
    val charges: List<ChargeLogEntry>,
    val latestTripId: Long,
    val latestChargeId: Long,
)

/**
 * Isolated store for synced offline Trip & Charging Logs + configurable Home/Public tariffs
 * and per-session receipt overrides.
 */
class CarLogsStore private constructor(
    private val prefs: SharedPreferences,
    private val filesDir: java.io.File? = null,
    private val appContext: Context? = null,
) {

    private val lock = Any()
    private val _state = MutableStateFlow(read())
    val state: StateFlow<CarLogsState> = _state.asStateFlow()

    fun current(): CarLogsState = _state.value

    fun reload() = synchronized(lock) {
        _state.value = read()
    }

    fun updateTariffs(transform: (TariffConfig) -> TariffConfig): CarLogsState = synchronized(lock) {
        val prev = _state.value
        val t = sanitizeTariffs(transform(prev.tariffs))
        val next = prev.copy(tariffs = t)
        write(next)
        _state.value = next
        next
    }

    fun updateChargeReceipt(
        chargeId: Long,
        paidCost: Double?,
        exactKwh: Double?,
        chargerName: String,
        note: String,
    ): CarLogsState = synchronized(lock) {
        val prev = _state.value
        val updated = prev.charges.map { c ->
            if (c.id == chargeId) {
                c.copy(
                    paidCost = paidCost?.takeIf { it.isFinite() && it >= 0.0 },
                    exactKwh = exactKwh?.takeIf { it.isFinite() && it > 0.0 },
                    chargerName = chargerName.trim().take(48),
                    note = note.trim().take(120),
                )
            } else {
                c
            }
        }
        val next = prev.copy(charges = updated)
        write(next)
        _state.value = next
        next
    }

    /** Removes a single trip while preserving sync cursors & tombstone so it won't re-import. */
    fun deleteTrip(tripId: Long): CarLogsState = synchronized(lock) {
        val prev = _state.value
        val next = prev.copy(
            trips = prev.trips.filterNot { it.id == tripId },
            lastTripId = maxOf(prev.lastTripId, tripId),
            deletedTripIds = (prev.deletedTripIds + tripId).toList().takeLast(MAX_STORED).toSet(),
        )
        write(next)
        _state.value = next
        next
    }

    /** Removes a single charge session while preserving sync cursors & tombstone so it won't re-import. */
    fun deleteCharge(chargeId: Long): CarLogsState = synchronized(lock) {
        val prev = _state.value
        val next = prev.copy(
            charges = prev.charges.filterNot { it.id == chargeId },
            lastChargeId = maxOf(prev.lastChargeId, chargeId),
            deletedChargeIds = (prev.deletedChargeIds + chargeId).toList().takeLast(MAX_STORED).toSet(),
        )
        write(next)
        _state.value = next
        next
    }

    fun mergeSyncDelta(
        delta: ParsedLogsDelta,
        transport: String,
        nowMs: Long = System.currentTimeMillis(),
        preserveNewerTimestamp: Boolean = false,
    ): Pair<Int, Int> = synchronized(lock) {
        val prev = _state.value
        val rawIncomingTrips = delta.trips.filterNot { it.id in prev.deletedTripIds }
        val phoneWindows = appContext?.let {
            runCatching { com.openzeekr.app.energy.PhoneDriveSensorTracker.loadWindows(it) }.getOrDefault(emptyList())
        }.orEmpty()
        val fusedTrips = com.openzeekr.app.energy.PhoneDriveSensorTracker.fuseIntoTrips(rawIncomingTrips, phoneWindows)
        val incomingTrips = appContext?.let { ctx ->
            fusedTrips.map { t ->
                if (t.isGuestDrive && com.openzeekr.app.parkgate.CloudRemoteParkObserver.wasOwnerNearbyDuring(ctx, t.startSec, t.endSec)) {
                    t.copy(isGuestDrive = false)
                } else {
                    t
                }
            }
        } ?: fusedTrips
        val incomingCharges = delta.charges.filterNot { it.id in prev.deletedChargeIds }
        val (mergedTrips, addedTrips) = mergeTrips(prev.trips, incomingTrips)
        val (mergedCharges, addedCharges) = mergeCharges(prev.charges, incomingCharges)
        val nextTripId = maxOf(prev.lastTripId, delta.latestTripId, mergedTrips.maxOfOrNull { it.id } ?: 0L)
        val nextChargeId = maxOf(prev.lastChargeId, delta.latestChargeId, mergedCharges.maxOfOrNull { it.id } ?: 0L)
        val (nextSyncedAtMs, nextTransport) = resolveSyncMetadata(
            prevSyncedAtMs = prev.lastSyncedAtMs,
            prevTransport = prev.lastTransport,
            incomingSyncedAtMs = nowMs,
            incomingTransport = transport,
            preserveNewerTimestamp = preserveNewerTimestamp,
        )
        val next = prev.copy(
            trips = mergedTrips,
            charges = mergedCharges,
            lastTripId = nextTripId,
            lastChargeId = nextChargeId,
            lastSyncedAtMs = nextSyncedAtMs,
            lastTransport = nextTransport,
        )
        write(next)
        _state.value = next
        addedTrips to addedCharges
    }

    /**
     * Merges trips backfilled from Zeekr Cloud Journey API (assigned negative IDs so the car-side
     * `lastTripId` incremental cursor is never disturbed). Skips deleted IDs and any trip already
     * covered by a richer car-side or prior Cloud trip.
     */
    fun mergeCloudJourneyTrips(
        journeyTrips: List<com.openzeekr.app.net.model.JourneyTrip>,
        zones: List<com.openzeekr.app.config.GeoZone> = emptyList(),
        nowMs: Long = System.currentTimeMillis(),
    ): Int = synchronized(lock) {
        val prev = _state.value
        val converted = journeyTrips
            .mapNotNull { fromCloudJourneyTrip(it, zones) }
            .filterNot { it.id in prev.deletedTripIds }
        val (mergedTrips, added) = mergeCloudTrips(prev.trips, converted)
        if (added > 0) {
            val next = prev.copy(
                trips = mergedTrips,
                lastSyncedAtMs = nowMs,
                lastTransport = "cloud",
            )
            write(next)
            _state.value = next
        }
        added
    }

    /** Merges restored backup data into the store without losing newer local sessions. */
    fun restoreFromBackup(
        tariffs: TariffConfig?,
        trips: List<TripLogEntry>,
        charges: List<ChargeLogEntry>,
    ): CarLogsState = synchronized(lock) {
        val prev = _state.value
        val (mergedTrips, _) = mergeTrips(prev.trips, trips)
        val (mergedCharges, _) = mergeCharges(prev.charges, charges)
        val next = prev.copy(
            tariffs = tariffs?.let(::sanitizeTariffs) ?: prev.tariffs,
            trips = mergedTrips,
            charges = mergedCharges,
            lastTripId = maxOf(prev.lastTripId, mergedTrips.maxOfOrNull { it.id } ?: 0L),
            lastChargeId = maxOf(prev.lastChargeId, mergedCharges.maxOfOrNull { it.id } ?: 0L),
        )
        write(next)
        _state.value = next
        next
    }

    fun exportCsv(): String = buildCsv(_state.value)

    private fun tripsFile(): java.io.File? = filesDir?.let { java.io.File(it, FILE_TRIPS) }
    private fun chargesFile(): java.io.File? = filesDir?.let { java.io.File(it, FILE_CHARGES) }

    private fun readJsonBlob(file: java.io.File?, prefKey: String): String {
        if (file != null && file.exists()) {
            val fromFile = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
            if (!fromFile.isNullOrBlank()) return fromFile
        }
        return prefs.getString(prefKey, "").orEmpty()
    }

    private fun writeJsonBlob(file: java.io.File?, prefKey: String, payload: String, ed: SharedPreferences.Editor) {
        if (file != null) {
            val ok = runCatching {
                file.parentFile?.mkdirs()
                val tmp = java.io.File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(payload, Charsets.UTF_8)
                if (!tmp.renameTo(file)) file.writeText(payload, Charsets.UTF_8)
                true
            }.getOrDefault(false)
            if (ok) {
                // Keep SharedPreferences lean once file persistence succeeds
                ed.remove(prefKey)
                return
            }
        }
        ed.putString(prefKey, payload)
    }

    private fun read(): CarLogsState {
        var trips = parseTripsArray(readJsonBlob(tripsFile(), K_TRIPS_JSON))
        if (!prefs.getBoolean(K_MIGRATED_SAME_ZONE_V1, false)) {
            val cleaned = sanitizeStaleSameZoneTrips(trips)
            val ed = prefs.edit().putBoolean(K_MIGRATED_SAME_ZONE_V1, true)
            writeJsonBlob(tripsFile(), K_TRIPS_JSON, serializeTrips(cleaned), ed)
            ed.apply()
            trips = cleaned
        }
        val charges = parseChargesArray(readJsonBlob(chargesFile(), K_CHARGES_JSON))
        val deletedTrips = parseIdSet(prefs.getString(K_DELETED_TRIP_IDS, "").orEmpty())
        val deletedCharges = parseIdSet(prefs.getString(K_DELETED_CHARGE_IDS, "").orEmpty())
        val tariffs = sanitizeTariffs(
            TariffConfig(
                currency = prefs.getString(K_CURRENCY, "MXN").orEmpty(),
                batteryCapacityKwh = prefs.getFloat(K_BATT_KWH, 100.0f).toDouble(),
                homeRatePerKwh = prefs.getFloat(K_HOME_RATE, 3.50f).toDouble(),
                publicRatePerKwh = prefs.getFloat(K_PUBLIC_RATE, 8.50f).toDouble(),
                homeZoneName = prefs.getString(K_HOME_ZONE, "Home").orEmpty(),
            ),
        )
        return CarLogsState(
            trips = trips,
            charges = charges,
            lastTripId = prefs.getLong(K_LAST_TRIP_ID, trips.maxOfOrNull { it.id } ?: 0L),
            lastChargeId = prefs.getLong(K_LAST_CHARGE_ID, charges.maxOfOrNull { it.id } ?: 0L),
            lastSyncedAtMs = prefs.getLong(K_LAST_SYNCED_MS, 0L),
            lastTransport = prefs.getString(K_LAST_TRANSPORT, "").orEmpty(),
            tariffs = tariffs,
            deletedTripIds = deletedTrips,
            deletedChargeIds = deletedCharges,
        )
    }

    private fun write(s: CarLogsState) {
        val ed = prefs.edit()
            .putLong(K_LAST_TRIP_ID, s.lastTripId)
            .putLong(K_LAST_CHARGE_ID, s.lastChargeId)
            .putLong(K_LAST_SYNCED_MS, s.lastSyncedAtMs)
            .putString(K_LAST_TRANSPORT, s.lastTransport)
            .putString(K_CURRENCY, s.tariffs.currency)
            .putFloat(K_BATT_KWH, s.tariffs.batteryCapacityKwh.toFloat())
            .putFloat(K_HOME_RATE, s.tariffs.homeRatePerKwh.toFloat())
            .putFloat(K_PUBLIC_RATE, s.tariffs.publicRatePerKwh.toFloat())
            .putString(K_HOME_ZONE, s.tariffs.homeZoneName)
            .putString(K_DELETED_TRIP_IDS, s.deletedTripIds.joinToString(","))
            .putString(K_DELETED_CHARGE_IDS, s.deletedChargeIds.joinToString(","))
        writeJsonBlob(tripsFile(), K_TRIPS_JSON, serializeTrips(s.trips), ed)
        writeJsonBlob(chargesFile(), K_CHARGES_JSON, serializeCharges(s.charges), ed)
        ed.apply()
    }

    companion object {
        const val MAX_STORED = 1000
        val CURRENCIES = listOf("MXN", "USD", "EUR")

        private const val PREFS_NAME = "oz_car_logs"
        private const val FILE_TRIPS = "oz_trips_v2.json"
        private const val FILE_CHARGES = "oz_charges_v2.json"
        private const val K_TRIPS_JSON = "trips_json"
        private const val K_CHARGES_JSON = "charges_json"
        private const val K_LAST_TRIP_ID = "last_trip_id"
        private const val K_LAST_CHARGE_ID = "last_charge_id"
        private const val K_LAST_SYNCED_MS = "last_synced_ms"
        private const val K_LAST_TRANSPORT = "last_transport"
        private const val K_CURRENCY = "tariff_currency"
        private const val K_BATT_KWH = "tariff_batt_kwh"
        private const val K_HOME_RATE = "tariff_home_rate"
        private const val K_PUBLIC_RATE = "tariff_public_rate"
        private const val K_HOME_ZONE = "tariff_home_zone"
        private const val K_MIGRATED_SAME_ZONE_V1 = "migrated_same_zone_v1"
        private const val K_DELETED_TRIP_IDS = "deleted_trip_ids"
        private const val K_DELETED_CHARGE_IDS = "deleted_charge_ids"

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        @Volatile
        private var instance: CarLogsStore? = null

        fun get(context: Context): CarLogsStore {
            instance?.let { return it }
            return synchronized(this) {
                val appCtx = context.applicationContext
                instance ?: CarLogsStore(
                    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                    appCtx.filesDir,
                    appCtx,
                ).also { instance = it }
            }
        }

        private fun parseIdSet(raw: String): Set<Long> =
            raw.split(',').mapNotNull { it.trim().toLongOrNull() }.toSet()

        /**
         * Resolves the next `(lastSyncedAtMs, lastTransport)` pair. When [preserveNewerTimestamp]
         * is true (passive `ntfy` cache ingestion), an older cached `park_snap` never overwrites a
         * fresher BT/ntfy/park_snap timestamp.
         */
        internal fun resolveSyncMetadata(
            prevSyncedAtMs: Long,
            prevTransport: String,
            incomingSyncedAtMs: Long,
            incomingTransport: String,
            preserveNewerTimestamp: Boolean,
        ): Pair<Long, String> {
            if (!preserveNewerTimestamp || prevSyncedAtMs <= 0L) {
                return incomingSyncedAtMs to incomingTransport
            }
            if (incomingSyncedAtMs > prevSyncedAtMs) {
                return incomingSyncedAtMs to incomingTransport
            }
            if (incomingSyncedAtMs == prevSyncedAtMs && prevTransport.isBlank()) {
                return incomingSyncedAtMs to incomingTransport
            }
            return prevSyncedAtMs to prevTransport
        }

        /**
         * One-time cleanup for historical trips affected by the sticky-zone bug where `startZone`
         * and `endZone` were stamped identically (e.g. `Casa Suiza -> Casa Suiza`) on non-round trips.
         */
        fun sanitizeStaleSameZoneTrips(trips: List<TripLogEntry>): List<TripLogEntry> =
            trips.map { t ->
                if (t.startZone.isNotBlank() && t.startZone.equals(t.endZone, ignoreCase = true)) {
                    t.copy(startZone = "", endZone = "")
                } else {
                    t
                }
            }

        fun sanitizeTariffs(t: TariffConfig): TariffConfig = t.copy(
            currency = t.currency.trim().uppercase(Locale.ROOT).takeIf { it in CURRENCIES } ?: "MXN",
            batteryCapacityKwh = t.batteryCapacityKwh.takeIf { it.isFinite() }?.coerceIn(40.0, 150.0) ?: 100.0,
            homeRatePerKwh = t.homeRatePerKwh.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: 3.50,
            publicRatePerKwh = t.publicRatePerKwh.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: 8.50,
            homeZoneName = t.homeZoneName.trim().ifBlank { "Home" }.take(32),
        )

        /** Pure parser for `cmd: "sync_logs"` JSON returned by `zeekr-shortcut-car`. */
        fun parseSyncPayloadJson(rawJson: String): ParsedLogsDelta? {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
            val root = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
            val trips = (root["trips"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(::tripFromJson) }.orEmpty()
            val charges = (root["charges"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(::chargeFromJson) }.orEmpty()
            val latestTrip = root.longOf("latestTripId") ?: (trips.maxOfOrNull { it.id } ?: 0L)
            val latestCharge = root.longOf("latestChargeId") ?: (charges.maxOfOrNull { it.id } ?: 0L)
            return ParsedLogsDelta(trips = trips, charges = charges, latestTripId = latestTrip, latestChargeId = latestCharge)
        }

        private const val CLOUD_TRIP_OVERLAP_SEC = 180L

        internal fun tripsOverlap(a: TripLogEntry, b: TripLogEntry): Boolean {
            if (a.startSec <= 0L || b.startSec <= 0L) return false
            if (kotlin.math.abs(a.startSec - b.startSec) <= CLOUD_TRIP_OVERLAP_SEC) return true
            val aEnd = maxOf(a.startSec, a.endSec)
            val bEnd = maxOf(b.startSec, b.endSec)
            return a.startSec <= bEnd + CLOUD_TRIP_OVERLAP_SEC && b.startSec <= aEnd + CLOUD_TRIP_OVERLAP_SEC
        }

        /**
         * Converts a Zeekr Cloud [com.openzeekr.app.net.model.JourneyTrip] into a negative-ID
         * [TripLogEntry] placeholder so trips driven while `zeekr-shortcut-car` was offline still
         * appear in Trip Logs without disturbing `lastTripId` or polluting PersonalEnergyModel.
         */
        fun fromCloudJourneyTrip(
            jt: com.openzeekr.app.net.model.JourneyTrip,
            zones: List<com.openzeekr.app.config.GeoZone> = emptyList(),
        ): TripLogEntry? {
            val distKm = jt.distanceKm?.toDouble() ?: return null
            if (distKm <= 0.0) return null
            val rawStart = jt.startTime ?: return null
            val rawEnd = jt.endTime ?: rawStart
            if (rawStart <= 0L || rawEnd < rawStart) return null
            val startSec = if (rawStart >= 100_000_000_000L) rawStart / 1000L else rawStart
            val endSec = if (rawEnd >= 100_000_000_000L) rawEnd / 1000L else rawEnd
            val negId = -(jt.tripId?.toLong()?.takeIf { it > 0L } ?: startSec)
            val cloudWh = jt.electricConsumption
                ?.takeIf { it.isFinite() && it in 5.0..60.0 }
                ?.let { (it * 10.0).toInt().takeIf { w -> w in 50..600 } }
            val startZone = if (jt.startLat != null && jt.startLon != null && zones.isNotEmpty()) {
                com.openzeekr.app.btautosentry.BtAutoSentryLocation.findEnclosingZone(
                    jt.startLat!!,
                    jt.startLon!!,
                    zones,
                )?.name.orEmpty()
            } else {
                ""
            }
            val endZone = if (jt.endLat != null && jt.endLon != null && zones.isNotEmpty()) {
                com.openzeekr.app.btautosentry.BtAutoSentryLocation.findEnclosingZone(
                    jt.endLat!!,
                    jt.endLon!!,
                    zones,
                )?.name.orEmpty()
            } else {
                ""
            }
            return TripLogEntry(
                id = negId,
                startSec = startSec,
                endSec = endSec,
                distKm = distKm,
                startSoc = -1,
                endSoc = -1,
                startRangeKm = -1,
                endRangeKm = -1,
                avgSpeedKmh = jt.avgSpeedKmh?.toDouble()?.coerceAtLeast(0.0) ?: 0.0,
                maxSpeedKmh = 0,
                regenPct = 0,
                startZone = startZone,
                endZone = endZone,
                startLat = jt.startLat,
                startLon = jt.startLon,
                endLat = jt.endLat,
                endLon = jt.endLon,
                cloudWhPerKm = cloudWh,
            )
        }

        /**
         * Pure merge of negative-ID Cloud-backfilled trips: skips any Cloud trip that matches an
         * existing ID or overlaps an existing car-side/Cloud trip within ±180 s.
         */
        fun mergeCloudTrips(
            existing: List<TripLogEntry>,
            cloudIncoming: List<TripLogEntry>,
        ): Pair<List<TripLogEntry>, Int> {
            val map = LinkedHashMap<Long, TripLogEntry>()
            existing.forEach { map[it.id] = it }
            var added = 0
            for (c in cloudIncoming) {
                if (map.containsKey(c.id)) continue
                if (map.values.any { tripsOverlap(it, c) }) continue
                map[c.id] = c
                added++
            }
            val sorted = map.values.sortedByDescending { it.startSec }.take(MAX_STORED)
            return sorted to added
        }

        /**
         * Pure merge preserving newest-first order and deduplicating by ID.
         * When a richer car-side trip (`id > 0`) arrives, any overlapping negative-ID Cloud
         * placeholder is upgraded/replaced automatically.
         */
        fun mergeTrips(existing: List<TripLogEntry>, incoming: List<TripLogEntry>): Pair<List<TripLogEntry>, Int> {
            val map = LinkedHashMap<Long, TripLogEntry>()
            existing.forEach { map[it.id] = it }
            var added = 0
            incoming.forEach { t ->
                if (t.id > 0L) {
                    val staleCloudIds = map.values
                        .filter { it.id < 0L && tripsOverlap(it, t) }
                        .map { it.id }
                    staleCloudIds.forEach { map.remove(it) }
                }
                if (!map.containsKey(t.id)) added++
                map[t.id] = t
            }
            val sorted = map.values.sortedByDescending { it.startSec }.take(MAX_STORED)
            return sorted to added
        }

        /** Pure merge preserving user receipt overrides on existing charge IDs. */
        fun mergeCharges(existing: List<ChargeLogEntry>, incoming: List<ChargeLogEntry>): Pair<List<ChargeLogEntry>, Int> {
            val map = LinkedHashMap<Long, ChargeLogEntry>()
            existing.forEach { map[it.id] = it }
            var added = 0
            incoming.forEach { c ->
                val prev = map[c.id]
                if (prev == null) {
                    added++
                    map[c.id] = c
                } else {
                    map[c.id] = c.copy(
                        paidCost = prev.paidCost,
                        exactKwh = prev.exactKwh,
                        chargerName = prev.chargerName,
                        note = prev.note,
                    )
                }
            }
            val sorted = map.values.sortedByDescending { it.startSec }.take(MAX_STORED)
            return sorted to added
        }

        fun buildCsv(state: CarLogsState): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            val sb = StringBuilder()
            sb.appendLine("# CHARGING SESSIONS (${state.tariffs.currency})")
            sb.appendLine("id,start,end,duration_min,start_soc,end_soc,gain_pct,kwh,cost,zone,charger,note")
            state.charges.forEach { c ->
                val kwh = String.format(Locale.US, "%.2f", c.effectiveKwh(state.tariffs.batteryCapacityKwh))
                val cost = String.format(Locale.US, "%.2f", c.effectiveCost(state.tariffs))
                sb.appendLine(
                    listOf(
                        c.id,
                        fmt.format(Date(c.startSec * 1000L)),
                        fmt.format(Date(c.endSec * 1000L)),
                        c.durationMin,
                        c.startSoc,
                        c.endSoc,
                        c.socGainPct,
                        kwh,
                        cost,
                        csvEsc(c.zoneName),
                        csvEsc(c.chargerName),
                        csvEsc(c.note),
                    ).joinToString(","),
                )
            }
            sb.appendLine()
            sb.appendLine("# TRIPS")
            sb.appendLine("id,start,end,duration_min,dist_km,start_soc,end_soc,wh_per_km,avg_kmh,max_kmh,regen_pct,elev_gain_m,elev_loss_m,drive_mode,hvac_pct,from_zone,to_zone")
            state.trips.forEach { t ->
                val wh = t.whPerKm(state.tariffs.batteryCapacityKwh)?.toString() ?: ""
                sb.appendLine(
                    listOf(
                        t.id,
                        fmt.format(Date(t.startSec * 1000L)),
                        fmt.format(Date(t.endSec * 1000L)),
                        t.durationMin,
                        String.format(Locale.US, "%.1f", t.distKm),
                        t.startSoc,
                        t.endSoc,
                        wh,
                        String.format(Locale.US, "%.1f", t.avgSpeedKmh),
                        t.maxSpeedKmh,
                        t.regenPct,
                        t.elevGainM?.toString() ?: "",
                        t.elevLossM?.toString() ?: "",
                        csvEsc(t.driveMode),
                        t.hvacOnPct?.toString() ?: "",
                        csvEsc(t.startZone),
                        csvEsc(t.endZone),
                    ).joinToString(","),
                )
            }
            return sb.toString()
        }

        private fun csvEsc(raw: String): String {
            val clean = raw.replace("\"", "\"\"")
            return if (',' in clean || '"' in clean || '\n' in clean) "\"$clean\"" else clean
        }

        private fun serializeTrips(list: List<TripLogEntry>): String = buildJsonArray {
            list.forEach { t ->
                add(
                    buildJsonObject {
                        put("id", t.id)
                        put("startSec", t.startSec)
                        put("endSec", t.endSec)
                        put("distKm", t.distKm)
                        put("startSoc", t.startSoc)
                        put("endSoc", t.endSoc)
                        put("startRangeKm", t.startRangeKm)
                        put("endRangeKm", t.endRangeKm)
                        put("avgSpeedKmh", t.avgSpeedKmh)
                        put("maxSpeedKmh", t.maxSpeedKmh)
                        put("regenPct", t.regenPct)
                        t.avgOutC?.let { put("avgOutC", it) }
                        if (t.startZone.isNotEmpty()) put("startZone", t.startZone)
                        if (t.endZone.isNotEmpty()) put("endZone", t.endZone)
                        // Rich energy-model fields
                        t.startSocF?.let { put("startSocF", it) }
                        t.endSocF?.let { put("endSocF", it) }
                        t.startLat?.let { put("startLat", it) }
                        t.startLon?.let { put("startLon", it) }
                        t.endLat?.let { put("endLat", it) }
                        t.endLon?.let { put("endLon", it) }
                        t.elevGainM?.let { put("elevGainM", it) }
                        t.elevLossM?.let { put("elevLossM", it) }
                        t.sumDistV2?.let { put("sumDistV2", it) }
                        t.cityDistKm?.let { put("cityDistKm", it) }
                        t.arterialDistKm?.let { put("arterialDistKm", it) }
                        t.highwayDistKm?.let { put("highwayDistKm", it) }
                        t.idleSec?.let { put("idleSec", it) }
                        if (t.driveMode.isNotEmpty()) put("driveMode", t.driveMode)
                        t.sportPct?.let { put("sportPct", it) }
                        t.standardPct?.let { put("standardPct", it) }
                        t.avgThrottlePct?.let { put("avgThrottlePct", it) }
                        t.frictionBrakePct?.let { put("frictionBrakePct", it) }
                        t.avgInC?.let { put("avgInC", it) }
                        t.startInC?.let { put("startInC", it) }
                        t.avgBattC?.let { put("avgBattC", it) }
                        t.startBattC?.let { put("startBattC", it) }
                        t.hvacOnPct?.let { put("hvacOnPct", it) }
                        t.avgHvacSetC?.let { put("avgHvacSetC", it) }
                        t.avgShadeOpenPct?.let { put("avgShadeOpenPct", it) }
                        t.nightPct?.let { put("nightPct", it) }
                        if (t.routePts.isNotEmpty()) put("routePts", t.routePts)
                        t.phoneBaroGainM?.let { put("phoneBaroGainM", it) }
                        t.phoneBaroLossM?.let { put("phoneBaroLossM", it) }
                        t.phoneAccelRms?.let { put("phoneAccelRms", it) }
                        t.phoneHardAccelCount?.let { put("phoneHardAccelCount", it) }
                        t.cloudWhPerKm?.let { put("cloudWhPerKm", it) }
                        if (t.isGuestDrive) put("guest", true)
                    },
                )
            }
        }.toString()

        private fun serializeCharges(list: List<ChargeLogEntry>): String = buildJsonArray {
            list.forEach { c ->
                add(
                    buildJsonObject {
                        put("id", c.id)
                        put("startSec", c.startSec)
                        put("endSec", c.endSec)
                        put("startSoc", c.startSoc)
                        put("endSoc", c.endSoc)
                        put("startRangeKm", c.startRangeKm)
                        put("endRangeKm", c.endRangeKm)
                        c.startBattC?.let { put("startBattC", it) }
                        c.peakBattC?.let { put("peakBattC", it) }
                        if (c.zoneName.isNotEmpty()) put("zoneName", c.zoneName)
                        c.paidCost?.let { put("paidCost", it) }
                        c.exactKwh?.let { put("exactKwh", it) }
                        if (c.chargerName.isNotEmpty()) put("chargerName", c.chargerName)
                        if (c.note.isNotEmpty()) put("note", c.note)
                    },
                )
            }
        }.toString()

        private fun parseTripsArray(raw: String): List<TripLogEntry> {
            if (raw.isBlank()) return emptyList()
            val arr = runCatching { json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return emptyList()
            return arr.mapNotNull { (it as? JsonObject)?.let(::tripFromJson) }
        }

        private fun parseChargesArray(raw: String): List<ChargeLogEntry> {
            if (raw.isBlank()) return emptyList()
            val arr = runCatching { json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return emptyList()
            return arr.mapNotNull { (it as? JsonObject)?.let(::chargeFromJson) }
        }

        private fun tripFromJson(o: JsonObject): TripLogEntry? {
            val id = o.longOf("id") ?: return null
            val isGuest = (o["guest"] as? JsonPrimitive)?.contentOrNull?.equals("true", ignoreCase = true) == true
            return TripLogEntry(
                id = id,
                startSec = o.longOf("startSec") ?: 0L,
                endSec = o.longOf("endSec") ?: 0L,
                distKm = o.doubleOf("distKm") ?: 0.0,
                startSoc = o.intOf("startSoc") ?: -1,
                endSoc = o.intOf("endSoc") ?: -1,
                startRangeKm = o.intOf("startRangeKm") ?: -1,
                endRangeKm = o.intOf("endRangeKm") ?: -1,
                avgSpeedKmh = o.doubleOf("avgSpeedKmh") ?: 0.0,
                maxSpeedKmh = o.intOf("maxSpeedKmh") ?: 0,
                regenPct = o.intOf("regenPct") ?: 0,
                avgOutC = o.doubleOf("avgOutC"),
                startZone = o.strOf("startZone").orEmpty(),
                endZone = o.strOf("endZone").orEmpty(),
                startSocF = o.doubleOf("startSocF")?.toFloat(),
                endSocF = o.doubleOf("endSocF")?.toFloat(),
                startLat = o.doubleOf("startLat"),
                startLon = o.doubleOf("startLon"),
                endLat = o.doubleOf("endLat"),
                endLon = o.doubleOf("endLon"),
                elevGainM = o.intOf("elevGainM"),
                elevLossM = o.intOf("elevLossM"),
                sumDistV2 = o.doubleOf("sumDistV2"),
                cityDistKm = o.doubleOf("cityDistKm"),
                arterialDistKm = o.doubleOf("arterialDistKm"),
                highwayDistKm = o.doubleOf("highwayDistKm"),
                idleSec = o.intOf("idleSec"),
                driveMode = o.strOf("driveMode").orEmpty(),
                sportPct = o.intOf("sportPct"),
                standardPct = o.intOf("standardPct"),
                avgThrottlePct = o.doubleOf("avgThrottlePct"),
                frictionBrakePct = o.intOf("frictionBrakePct"),
                avgInC = o.doubleOf("avgInC"),
                startInC = o.doubleOf("startInC"),
                avgBattC = o.doubleOf("avgBattC"),
                startBattC = o.doubleOf("startBattC"),
                hvacOnPct = o.intOf("hvacOnPct"),
                avgHvacSetC = o.doubleOf("avgHvacSetC"),
                avgShadeOpenPct = o.intOf("avgShadeOpenPct"),
                nightPct = o.intOf("nightPct"),
                routePts = o.strOf("routePts").orEmpty(),
                phoneBaroGainM = o.intOf("phoneBaroGainM"),
                phoneBaroLossM = o.intOf("phoneBaroLossM"),
                phoneAccelRms = o.doubleOf("phoneAccelRms"),
                phoneHardAccelCount = o.intOf("phoneHardAccelCount"),
                cloudWhPerKm = o.intOf("cloudWhPerKm"),
                isGuestDrive = isGuest,
            )
        }

        private fun chargeFromJson(o: JsonObject): ChargeLogEntry? {
            val id = o.longOf("id") ?: return null
            return ChargeLogEntry(
                id = id,
                startSec = o.longOf("startSec") ?: 0L,
                endSec = o.longOf("endSec") ?: 0L,
                startSoc = o.intOf("startSoc") ?: -1,
                endSoc = o.intOf("endSoc") ?: -1,
                startRangeKm = o.intOf("startRangeKm") ?: -1,
                endRangeKm = o.intOf("endRangeKm") ?: -1,
                startBattC = o.doubleOf("startBattC"),
                peakBattC = o.doubleOf("peakBattC"),
                zoneName = o.strOf("zoneName").orEmpty(),
                paidCost = o.doubleOf("paidCost"),
                exactKwh = o.doubleOf("exactKwh"),
                chargerName = o.strOf("chargerName").orEmpty(),
                note = o.strOf("note").orEmpty(),
            )
        }

        private fun JsonObject.strOf(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
        private fun JsonObject.intOf(k: String): Int? = (this[k] as? JsonPrimitive)?.intOrNull
        private fun JsonObject.longOf(k: String): Long? = (this[k] as? JsonPrimitive)?.longOrNull
        private fun JsonObject.doubleOf(k: String): Double? = (this[k] as? JsonPrimitive)?.doubleOrNull
    }
}
