package com.openzeekr.app.energy

import android.content.Context
import com.openzeekr.app.carlogs.TripLogEntry
import com.openzeekr.app.config.GeoZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.Locale
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class DiscoveredPlace(
    val id: String,
    val label: String,
    val lat: Double,
    val lon: Double,
    val visitCount: Int,
    val isTrustedArea: Boolean,
    val radiusMeters: Double = FrequentPlacesEngine.DEFAULT_SPOT_RADIUS_M,
    val isCustomized: Boolean = false,
)

/**
 * User-customized Frequent Spot override (custom name and/or radius with pinned center coordinates)
 * seeded before auto-clustering so future parking variations never drift or split the cluster.
 */
data class FrequentSpotOverride(
    val id: String,
    val label: String,
    val lat: Double,
    val lon: Double,
    val radiusMeters: Double,
)

/**
 * Dismissed/hidden Frequent Spot kept in preferences so irrelevant recurring stops stay hidden from
 * Frequent Spots & Routes without deleting any trip log entries or PersonalEnergyModel observations.
 */
data class HiddenFrequentSpot(
    val id: String,
    val label: String,
    val lat: Double,
    val lon: Double,
    val radiusMeters: Double = FrequentPlacesEngine.DEFAULT_SPOT_RADIUS_M,
)

data class FrequentRouteSummary(
    val originId: String,
    val originLabel: String,
    val destId: String,
    val destLabel: String,
    val tripCount: Int,
    val avgDistKm: Double,
    val avgDurationMin: Int,
    val avgElevGainM: Double,
    val avgElevLossM: Double,
    val avgKwh: Double?,
    val avgSocPct: Double?,
    val usualDriveMode: String,
    val usualHvacOn: Boolean,
)

/**
 * Automatically discovers recurring origins/destinations from completed trip start/end GPS
 * coordinates (never mid-drive pass-bys!) and computes directional `A -> B` energy baselines.
 *
 * Seeding order:
 *  1. Configured Trusted Areas (with their own radius, min [MIN_SPOT_RADIUS_M]).
 *  2. User-customized [FrequentSpotOverride] pins (custom name and/or custom radius `100m–1500m`).
 *  3. Auto-clustered endpoints (`>= 2` visits, default [DEFAULT_SPOT_RADIUS_M] = `300 m`).
 *
 * When multiple spots' radiuses overlap, each trip endpoint matches the **nearest** enclosing spot.
 * Dismissed spots ([HiddenFrequentSpot]) are excluded from output places & routes while keeping all
 * underlying [TripLogEntry] records intact.
 */
object FrequentPlacesEngine {

    const val MIN_SPOT_RADIUS_M = 100.0
    const val DEFAULT_SPOT_RADIUS_M = 300.0
    const val MAX_SPOT_RADIUS_M = 1500.0

    private const val PREFS_LABELS = "oz_frequent_place_labels_v1"
    private const val PREFS_OVERRIDES = "oz_frequent_place_overrides_v1"
    private const val KEY_OVERRIDES_JSON = "overrides_json"
    private const val PREFS_HIDDEN = "oz_frequent_place_hidden_v1"
    private const val KEY_HIDDEN_JSON = "hidden_json"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun sanitizeRadiusMeters(radiusMeters: Double): Double =
        if (radiusMeters.isFinite()) radiusMeters.coerceIn(MIN_SPOT_RADIUS_M, MAX_SPOT_RADIUS_M) else DEFAULT_SPOT_RADIUS_M

    fun loadCustomLabels(context: Context): Map<String, String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_LABELS, Context.MODE_PRIVATE)
        return prefs.all.mapNotNull { (k, v) -> (v as? String)?.takeIf(String::isNotBlank)?.let { k to it } }.toMap()
    }

    fun saveCustomLabel(context: Context, placeId: String, label: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_LABELS, Context.MODE_PRIVATE)
        val clean = label.trim().take(36)
        if (clean.isEmpty()) {
            prefs.edit().remove(placeId).apply()
        } else {
            prefs.edit().putString(placeId, clean).apply()
        }
    }

    fun loadSpotOverrides(context: Context): List<FrequentSpotOverride> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_OVERRIDES, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_OVERRIDES_JSON, null).orEmpty()
        return parseOverridesJson(raw)
    }

    fun saveSpotOverride(context: Context, override: FrequentSpotOverride) {
        if (override.id.isBlank() || !isValidCoord(override.lat, override.lon)) return
        val clean = override.copy(
            id = override.id.trim().take(64),
            label = override.label.trim().take(36),
            radiusMeters = sanitizeRadiusMeters(override.radiusMeters),
        )
        val current = loadSpotOverrides(context).filterNot { it.id == clean.id }.toMutableList()
        current.add(clean)
        persistOverrides(context, current)
    }

    fun removeSpotOverride(context: Context, placeId: String) {
        val current = loadSpotOverrides(context).filterNot { it.id == placeId }
        persistOverrides(context, current)
        saveCustomLabel(context, placeId, "")
    }

    private fun persistOverrides(context: Context, list: List<FrequentSpotOverride>) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_OVERRIDES, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_OVERRIDES_JSON, serializeOverridesJson(list)).apply()
    }

    fun loadHiddenSpots(context: Context): List<HiddenFrequentSpot> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_HIDDEN, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_HIDDEN_JSON, null).orEmpty()
        return parseHiddenSpotsJson(raw)
    }

    fun hideSpot(context: Context, place: DiscoveredPlace) {
        if (place.id.isBlank()) return
        val clean = HiddenFrequentSpot(
            id = place.id.trim().take(64),
            label = place.label.trim().take(36),
            lat = place.lat,
            lon = place.lon,
            radiusMeters = sanitizeRadiusMeters(place.radiusMeters),
        )
        val current = loadHiddenSpots(context).filterNot { it.id == clean.id }.toMutableList()
        current.add(clean)
        persistHiddenSpots(context, current)
    }

    fun unhideSpot(context: Context, spotId: String) {
        val current = loadHiddenSpots(context).filterNot { it.id == spotId }
        persistHiddenSpots(context, current)
    }

    fun restoreAllHiddenSpots(context: Context) {
        persistHiddenSpots(context, emptyList())
    }

    private fun persistHiddenSpots(context: Context, list: List<HiddenFrequentSpot>) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_HIDDEN, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_HIDDEN_JSON, serializeHiddenSpotsJson(list)).apply()
    }

    internal fun serializeOverridesJson(list: List<FrequentSpotOverride>): String = buildJsonArray {
        list.forEach { o ->
            add(
                buildJsonObject {
                    put("id", o.id)
                    put("label", o.label)
                    put("lat", o.lat)
                    put("lon", o.lon)
                    put("radiusMeters", sanitizeRadiusMeters(o.radiusMeters))
                },
            )
        }
    }.toString()

    internal fun parseOverridesJson(raw: String): List<FrequentSpotOverride> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("[")) return emptyList()
        val arr = runCatching { json.parseToJsonElement(trimmed).jsonArray }.getOrNull() ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = (o["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val label = (o["label"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val lat = (o["lat"] as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
            val lon = (o["lon"] as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
            val rad = (o["radiusMeters"] as? JsonPrimitive)?.doubleOrNull ?: DEFAULT_SPOT_RADIUS_M
            if (!isValidCoord(lat, lon)) return@mapNotNull null
            FrequentSpotOverride(id = id, label = label, lat = lat, lon = lon, radiusMeters = sanitizeRadiusMeters(rad))
        }
    }

    internal fun serializeHiddenSpotsJson(list: List<HiddenFrequentSpot>): String = buildJsonArray {
        list.forEach { h ->
            add(
                buildJsonObject {
                    put("id", h.id)
                    put("label", h.label)
                    put("lat", h.lat)
                    put("lon", h.lon)
                    put("radiusMeters", sanitizeRadiusMeters(h.radiusMeters))
                },
            )
        }
    }.toString()

    internal fun parseHiddenSpotsJson(raw: String): List<HiddenFrequentSpot> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("[")) return emptyList()
        val arr = runCatching { json.parseToJsonElement(trimmed).jsonArray }.getOrNull() ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = (o["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val label = (o["label"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val lat = (o["lat"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
            val lon = (o["lon"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
            val rad = (o["radiusMeters"] as? JsonPrimitive)?.doubleOrNull ?: DEFAULT_SPOT_RADIUS_M
            HiddenFrequentSpot(id = id, label = label, lat = lat, lon = lon, radiusMeters = sanitizeRadiusMeters(rad))
        }
    }

    /**
     * Returns the nearest [DiscoveredPlace] enclosing `(lat, lon)` within its own match radius,
     * or `null` if coordinates are invalid or outside all spots.
     */
    fun findPlaceContaining(
        places: List<DiscoveredPlace>,
        lat: Double?,
        lon: Double?,
    ): DiscoveredPlace? {
        if (lat == null || lon == null || !isValidCoord(lat, lon)) return null
        return places
            .mapNotNull { p ->
                if (!isValidCoord(p.lat, p.lon)) return@mapNotNull null
                val d = distanceMeters(p.lat, p.lon, lat, lon)
                if (d <= sanitizeRadiusMeters(p.radiusMeters)) p to d else null
            }
            .minByOrNull { it.second }
            ?.first
    }

    /**
     * Discovers all places (Trusted Areas + pinned custom overrides + auto-clustered GPS endpoints
     * with `>= 2` visits) and directional frequent `A -> B` routes.
     *
     * Matches **only** each completed trip's start and park-end coordinates (never mid-drive pass-bys).
     * Spots listed in [hiddenSpots] are silently suppressed without deleting trip data.
     */
    fun analyze(
        trips: List<TripLogEntry>,
        trustedZones: List<GeoZone>,
        batteryCapacityKwh: Double,
        customLabels: Map<String, String> = emptyMap(),
        spotOverrides: List<FrequentSpotOverride> = emptyList(),
        hiddenSpots: List<HiddenFrequentSpot> = emptyList(),
    ): Pair<List<DiscoveredPlace>, List<FrequentRouteSummary>> {
        val places = ArrayList<MutableCluster>()
        val overridesById = spotOverrides.associateBy { it.id }
        val hiddenIds = hiddenSpots.map { it.id }.toHashSet()
        val hiddenGeoSpots = hiddenSpots.filter { isValidCoord(it.lat, it.lon) }

        // 1) Seed configured Trusted Areas first (respecting any custom radius/label override)
        for (z in trustedZones) {
            if (!isValidCoord(z.lat, z.lng)) continue
            val baseName = z.name.trim().ifBlank { "Trusted Area" }
            val id = "zone:${baseName.lowercase(Locale.ROOT)}"
            val ov = overridesById[id]
            val resolvedRadius = ov?.radiusMeters?.let(::sanitizeRadiusMeters)
                ?: z.radiusMeters.coerceAtLeast(DEFAULT_SPOT_RADIUS_M)
            val resolvedLabel = ov?.label?.takeIf(String::isNotBlank) ?: baseName
            places.add(
                MutableCluster(
                    id = id,
                    label = resolvedLabel,
                    latSum = z.lat,
                    lonSum = z.lng,
                    count = 0,
                    isTrustedArea = true,
                    isPinned = true,
                    isCustomized = ov != null,
                    radiusM = resolvedRadius,
                ),
            )
        }

        // 2) Seed user-customized Frequent Spot overrides before auto-clustering so pins stay stable
        val seededIds = places.map { it.id }.toHashSet()
        for (ov in spotOverrides) {
            if (ov.id in seededIds || !isValidCoord(ov.lat, ov.lon)) continue
            seededIds.add(ov.id)
            places.add(
                MutableCluster(
                    id = ov.id,
                    label = ov.label.trim(),
                    latSum = ov.lat,
                    lonSum = ov.lon,
                    count = 0,
                    isTrustedArea = false,
                    isPinned = true,
                    isCustomized = true,
                    radiusM = sanitizeRadiusMeters(ov.radiusMeters),
                ),
            )
        }

        fun matchesHiddenGeo(lat: Double, lon: Double): Boolean =
            hiddenGeoSpots.any { h ->
                distanceMeters(h.lat, h.lon, lat, lon) <= sanitizeRadiusMeters(h.radiusMeters)
            }

        fun assignEndpoint(lat: Double?, lon: Double?, zoneHint: String): MutableCluster? {
            if (lat != null && lon != null && isValidCoord(lat, lon)) {
                // Pick the NEAREST enclosing spot when radiuses overlap
                val matched = places
                    .mapNotNull { c ->
                        if (!isValidCoord(c.lat(), c.lon())) return@mapNotNull null
                        val d = distanceMeters(c.lat(), c.lon(), lat, lon)
                        if (d <= c.radiusM) c to d else null
                    }
                    .minByOrNull { it.second }
                    ?.first
                if (matched != null) {
                    if (!matched.isPinned) {
                        matched.latSum += lat
                        matched.lonSum += lon
                    }
                    matched.count++
                    return matched
                }
                // Suppress dismissed auto-spots so future drives to the same stop never re-create them
                if (matchesHiddenGeo(lat, lon)) return null
                val id = String.format(Locale.US, "gps:%.3f,%.3f", lat, lon)
                if (id in hiddenIds) return null
                val label = customLabels[id] ?: zoneHint.trim().ifBlank { "" }
                val created = MutableCluster(
                    id = id,
                    label = label,
                    latSum = lat,
                    lonSum = lon,
                    count = 1,
                    isTrustedArea = false,
                    isPinned = false,
                    isCustomized = false,
                    radiusM = DEFAULT_SPOT_RADIUS_M,
                )
                places.add(created)
                return created
            }
            val cleanHint = zoneHint.trim()
            if (cleanHint.isNotEmpty()) {
                val byName = places.firstOrNull { it.label.equals(cleanHint, ignoreCase = true) }
                if (byName != null) {
                    byName.count++
                    return byName
                }
                val synthId = "zone:${cleanHint.lowercase(Locale.ROOT)}"
                if (synthId in hiddenIds) return null
                val synthetic = MutableCluster(
                    id = synthId,
                    label = cleanHint,
                    latSum = 0.0,
                    lonSum = 0.0,
                    count = 1,
                    isTrustedArea = true,
                    isPinned = true,
                    isCustomized = false,
                    radiusM = DEFAULT_SPOT_RADIUS_M,
                )
                places.add(synthetic)
                return synthetic
            }
            return null
        }

        // Process chronologically (oldest first) so auto-cluster anchor IDs stay stable as new trips arrive
        val chronological = trips.sortedBy { it.startSec }
        val tripEndpoints = ArrayList<Triple<TripLogEntry, MutableCluster, MutableCluster>>()
        for (t in chronological) {
            if (t.distKm < 0.5) continue
            val origin = assignEndpoint(t.startLat, t.startLon, t.startZone)
            val dest = assignEndpoint(t.endLat, t.endLon, t.endZone)
            if (origin != null && dest != null && origin.id != dest.id) {
                tripEndpoints.add(Triple(t, origin, dest))
            }
        }

        // Assign friendly labels to unnamed frequent auto-clusters (visitCount >= 2 or customized/trusted)
        var unnamedIdx = 1
        val discovered = places
            .filter { it.id !in hiddenIds && (it.isTrustedArea || it.isCustomized || it.count >= 2) }
            .sortedWith(compareByDescending<MutableCluster> { it.count }.thenBy { it.id })
            .map { c ->
                val resolvedLabel = when {
                    c.isCustomized && c.label.isNotBlank() -> c.label
                    customLabels[c.id]?.isNotBlank() == true -> customLabels.getValue(c.id)
                    c.label.isNotBlank() -> c.label
                    else -> "Frequent Spot #${unnamedIdx++}"
                }
                c.label = resolvedLabel
                DiscoveredPlace(
                    id = c.id,
                    label = resolvedLabel,
                    lat = c.lat(),
                    lon = c.lon(),
                    visitCount = c.count,
                    isTrustedArea = c.isTrustedArea,
                    radiusMeters = c.radiusM,
                    isCustomized = c.isCustomized,
                )
            }

        val validPlaceIds = discovered.map { it.id }.toSet()
        val groupedRoutes = tripEndpoints
            .filter { (_, o, d) -> o.id in validPlaceIds && d.id in validPlaceIds }
            .groupBy { (_, o, d) -> o.id to d.id }

        val routes = groupedRoutes.mapNotNull { (_, group) ->
            if (group.isEmpty()) return@mapNotNull null
            val firstO = group.first().second
            val firstD = group.first().third
            val tList = group.map { it.first }
            val avgDist = tList.map { it.distKm }.average()
            val avgDur = tList.map { it.durationMin.coerceAtLeast(1) }.average().toInt()
            val gains = tList.mapNotNull { it.elevGainM?.toDouble() }
            val losses = tList.mapNotNull { it.elevLossM?.toDouble() }

            val validEnergy = tList.mapNotNull { t ->
                val drop = effectiveSocDrop(t)
                when {
                    drop > 0.0 -> drop to ((drop / 100.0) * batteryCapacityKwh)
                    t.cloudWhPerKm != null && t.cloudWhPerKm in 50..600 && t.distKm > 0.0 && batteryCapacityKwh > 0.0 -> {
                        val kwh = (t.cloudWhPerKm * t.distKm) / 1000.0
                        ((kwh / batteryCapacityKwh) * 100.0) to kwh
                    }
                    else -> null
                }
            }
            val avgSoc = if (validEnergy.isNotEmpty()) validEnergy.map { it.first }.average() else null
            val avgKwh = if (validEnergy.isNotEmpty()) validEnergy.map { it.second }.average() else null

            val modeCounts = tList.mapNotNull { it.driveMode.takeIf(String::isNotBlank) }
                .groupingBy { it.lowercase(Locale.ROOT) }.eachCount()
            val usualMode = modeCounts.maxByOrNull { it.value }?.key ?: "comfort"
            val hvacSamples = tList.mapNotNull { it.hvacOnPct }
            val usualHvac = if (hvacSamples.isNotEmpty()) hvacSamples.average() >= 40.0 else true

            FrequentRouteSummary(
                originId = firstO.id,
                originLabel = firstO.label,
                destId = firstD.id,
                destLabel = firstD.label,
                tripCount = tList.size,
                avgDistKm = avgDist,
                avgDurationMin = avgDur,
                avgElevGainM = if (gains.isNotEmpty()) gains.average() else 0.0,
                avgElevLossM = if (losses.isNotEmpty()) losses.average() else 0.0,
                avgKwh = avgKwh,
                avgSocPct = avgSoc,
                usualDriveMode = usualMode,
                usualHvacOn = usualHvac,
            )
        }.sortedWith(compareByDescending<FrequentRouteSummary> { it.tripCount }.thenByDescending { it.avgDistKm })

        return discovered to routes
    }

    /**
     * Finds a matching historical `A -> B` route for live navigation given current GPS
     * origin (matched against each place's own radius) and destination text.
     */
    fun matchActiveNavRoute(
        routes: List<FrequentRouteSummary>,
        places: List<DiscoveredPlace>,
        originLat: Double?,
        originLon: Double?,
        wazeDestinationText: String,
    ): FrequentRouteSummary? {
        val destQuery = wazeDestinationText.trim().lowercase(Locale.ROOT)
        if (destQuery.isEmpty() || routes.isEmpty()) return null
        val originPlace = if (originLat != null && originLon != null && isValidCoord(originLat, originLon)) {
            places
                .mapNotNull { p ->
                    if (!isValidCoord(p.lat, p.lon)) return@mapNotNull null
                    val d = distanceMeters(p.lat, p.lon, originLat, originLon)
                    if (d <= p.radiusMeters.coerceAtLeast(DEFAULT_SPOT_RADIUS_M)) p to d else null
                }
                .minByOrNull { it.second }
                ?.first
        } else {
            null
        }
        val matchingDestRoutes = routes.filter { r ->
            val d = r.destLabel.lowercase(Locale.ROOT)
            d.length >= 3 && (destQuery.contains(d) || d.contains(destQuery))
        }
        if (matchingDestRoutes.isEmpty()) return null
        if (originPlace != null) {
            matchingDestRoutes.firstOrNull { it.originId == originPlace.id }?.let { return it }
        }
        return matchingDestRoutes.firstOrNull()
    }

    private fun effectiveSocDrop(t: TripLogEntry): Double {
        val s = t.startSocF?.toDouble() ?: if (t.startSoc in 0..100) t.startSoc.toDouble() else return 0.0
        val e = t.endSocF?.toDouble() ?: if (t.endSoc in 0..100) t.endSoc.toDouble() else return 0.0
        return (s - e).coerceAtLeast(0.0)
    }

    private class MutableCluster(
        val id: String,
        var label: String,
        var latSum: Double,
        var lonSum: Double,
        var count: Int,
        val isTrustedArea: Boolean,
        val isPinned: Boolean,
        val isCustomized: Boolean,
        val radiusM: Double,
    ) {
        fun lat(): Double = if (isPinned || count <= 0) latSum else latSum / count
        fun lon(): Double = if (isPinned || count <= 0) lonSum else lonSum / count
    }

    fun isValidCoord(lat: Double, lon: Double): Boolean =
        lat.isFinite() && lon.isFinite() &&
            lat in -90.0..90.0 && lon in -180.0..180.0 &&
            !(abs(lat) < 0.0001 && abs(lon) < 0.0001)

    private fun abs(v: Double): Double = if (v < 0.0) -v else v

    fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return 2 * r * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }
}
