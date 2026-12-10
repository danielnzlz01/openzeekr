package com.openzeekr.app.energy

import android.content.Context
import com.openzeekr.app.carlogs.TripLogEntry
import com.openzeekr.app.config.GeoZone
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
 * Automatically discovers recurring origins/destinations from logged trip GPS coordinates (starting
 * with user-configured Trusted Areas) and computes directional `A -> B` energy & settings baselines.
 */
object FrequentPlacesEngine {

    private const val CLUSTER_RADIUS_M = 220.0
    private const val PREFS_LABELS = "oz_frequent_place_labels_v1"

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

    /**
     * Discovers all places (Trusted Areas + auto-clustered GPS endpoints with >= 2 visits) and
     * directional frequent `A -> B` routes.
     */
    fun analyze(
        trips: List<TripLogEntry>,
        trustedZones: List<GeoZone>,
        batteryCapacityKwh: Double,
        customLabels: Map<String, String> = emptyMap(),
    ): Pair<List<DiscoveredPlace>, List<FrequentRouteSummary>> {
        val places = ArrayList<MutableCluster>()

        // Seed clusters with configured Trusted Areas first
        for (z in trustedZones) {
            if (!isValidCoord(z.lat, z.lng)) continue
            val name = z.name.trim().ifBlank { "Trusted Area" }
            places.add(
                MutableCluster(
                    id = "zone:${name.lowercase()}",
                    label = name,
                    latSum = z.lat,
                    lonSum = z.lng,
                    count = 0,
                    isTrustedArea = true,
                    radiusM = z.radiusMeters.coerceAtLeast(CLUSTER_RADIUS_M),
                ),
            )
        }

        fun assignEndpoint(lat: Double?, lon: Double?, zoneHint: String): MutableCluster? {
            if (lat != null && lon != null && isValidCoord(lat, lon)) {
                val matched = places.firstOrNull { c ->
                    distanceMeters(c.lat(), c.lon(), lat, lon) <= c.radiusM
                }
                if (matched != null) {
                    if (!matched.isTrustedArea) {
                        matched.latSum += lat
                        matched.lonSum += lon
                    }
                    matched.count++
                    return matched
                }
                val id = String.format(java.util.Locale.US, "gps:%.3f,%.3f", lat, lon)
                val label = customLabels[id] ?: zoneHint.trim().ifBlank { "" }
                val created = MutableCluster(
                    id = id,
                    label = label,
                    latSum = lat,
                    lonSum = lon,
                    count = 1,
                    isTrustedArea = false,
                    radiusM = CLUSTER_RADIUS_M,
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
                val synthetic = MutableCluster(
                    id = "zone:${cleanHint.lowercase()}",
                    label = cleanHint,
                    latSum = 0.0,
                    lonSum = 0.0,
                    count = 1,
                    isTrustedArea = true,
                    radiusM = CLUSTER_RADIUS_M,
                )
                places.add(synthetic)
                return synthetic
            }
            return null
        }

        val tripEndpoints = ArrayList<Triple<TripLogEntry, MutableCluster, MutableCluster>>()
        for (t in trips) {
            if (t.distKm < 0.5) continue
            val origin = assignEndpoint(t.startLat, t.startLon, t.startZone)
            val dest = assignEndpoint(t.endLat, t.endLon, t.endZone)
            if (origin != null && dest != null && origin.id != dest.id) {
                tripEndpoints.add(Triple(t, origin, dest))
            }
        }

        // Assign friendly labels to unnamed frequent auto-clusters (visitCount >= 2)
        var unnamedIdx = 1
        val discovered = places
            .filter { it.isTrustedArea || it.count >= 2 }
            .sortedByDescending { it.count }
            .map { c ->
                val resolvedLabel = when {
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
                if (drop > 0.0) drop to ((drop / 100.0) * batteryCapacityKwh) else null
            }
            val avgSoc = if (validEnergy.isNotEmpty()) validEnergy.map { it.first }.average() else null
            val avgKwh = if (validEnergy.isNotEmpty()) validEnergy.map { it.second }.average() else null

            val modeCounts = tList.mapNotNull { it.driveMode.takeIf(String::isNotBlank) }
                .groupingBy { it.lowercase() }.eachCount()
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
     * Finds a matching historical `A -> B` route for live Waze/Maps navigation given current GPS
     * origin and Waze destination text (e.g. "Casa Suiza" or street matching a saved place).
     */
    fun matchActiveNavRoute(
        routes: List<FrequentRouteSummary>,
        places: List<DiscoveredPlace>,
        originLat: Double?,
        originLon: Double?,
        wazeDestinationText: String,
    ): FrequentRouteSummary? {
        val destQuery = wazeDestinationText.trim().lowercase()
        if (destQuery.isEmpty() || routes.isEmpty()) return null
        val originPlace = if (originLat != null && originLon != null && isValidCoord(originLat, originLon)) {
            places.firstOrNull { isValidCoord(it.lat, it.lon) && distanceMeters(it.lat, it.lon, originLat, originLon) <= 350.0 }
        } else {
            null
        }
        val matchingDestRoutes = routes.filter { r ->
            val d = r.destLabel.lowercase()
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
        val radiusM: Double,
    ) {
        fun lat(): Double = if (isTrustedArea || count <= 0) latSum else latSum / count
        fun lon(): Double = if (isTrustedArea || count <= 0) lonSum else lonSum / count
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
