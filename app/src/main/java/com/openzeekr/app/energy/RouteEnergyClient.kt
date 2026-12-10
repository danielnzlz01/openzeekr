package com.openzeekr.app.energy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

data class ResolvedDestination(
    val name: String,
    val lat: Double,
    val lon: Double,
)

data class RouteEnergyProfile(
    val originLat: Double,
    val originLon: Double,
    val destName: String,
    val destLat: Double,
    val destLon: Double,
    val distKm: Double,
    val durationSec: Long,
    val elevGainM: Double,
    val elevLossM: Double,
    val ambientTempC: Double,
)

sealed class RouteLookupResult {
    data class Ok(val profile: RouteEnergyProfile) : RouteLookupResult()
    data class Err(val message: String) : RouteLookupResult()
}

/**
 * Zero-API-key route, elevation, and weather lookup for any-destination trip battery estimation:
 *  - Parses shared Google Maps / Waze URLs, `geo:` URIs, or plain search text (via Photon OSM).
 *  - Fetches driving distance, duration & geometry via free OSRM.
 *  - Fetches route elevation climb/descent & current ambient temperature via Open-Meteo.
 */
object RouteEnergyClient {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private const val TIMEOUT_MS = 10_000

    private val COORD_PATTERNS = listOf(
        Regex("@(-?\\d{1,2}\\.\\d{3,8}),(-?\\d{1,3}\\.\\d{3,8})"),
        Regex("(?:ll|q|query|geo:)=(-?\\d{1,2}\\.\\d{3,8}),\\s*(-?\\d{1,3}\\.\\d{3,8})"),
        Regex("geo:(-?\\d{1,2}\\.\\d{3,8}),(-?\\d{1,3}\\.\\d{3,8})"),
        Regex("(-?\\d{1,2}\\.\\d{4,8})\\s*,\\s*(-?\\d{1,3}\\.\\d{4,8})"),
    )

    /** Extracts coordinates directly from Google Maps / Waze share text or `geo:` URI when present. */
    fun extractCoordinatesFromText(raw: String): Pair<Double, Double>? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        for (rx in COORD_PATTERNS) {
            val m = rx.find(text) ?: continue
            val lat = m.groupValues[1].toDoubleOrNull() ?: continue
            val lon = m.groupValues[2].toDoubleOrNull() ?: continue
            if (FrequentPlacesEngine.isValidCoord(lat, lon)) {
                return lat to lon
            }
        }
        return null
    }

    /** Strips URLs and boilerplate from a Maps/Waze share text to get a clean place search query. */
    fun extractSearchQuery(raw: String): String {
        val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("http", ignoreCase = true) }
        val candidate = lines.firstOrNull() ?: raw.replace(Regex("https?://\\S+"), "").trim()
        return candidate.take(80).trim()
    }

    /** Computes cumulative elevation gain and loss (m) from an ordered elevation profile. */
    fun computeElevationClimbAndDescent(elevationsM: List<Double>, deadbandM: Double = 4.0): Pair<Double, Double> {
        if (elevationsM.size < 2) return 0.0 to 0.0
        var anchor = elevationsM.first()
        var gain = 0.0
        var loss = 0.0
        for (i in 1 until elevationsM.size) {
            val v = elevationsM[i]
            if (!v.isFinite()) continue
            val diff = v - anchor
            if (diff >= deadbandM) {
                gain += diff
                anchor = v
            } else if (diff <= -deadbandM) {
                loss += -diff
                anchor = v
            }
        }
        return gain to loss
    }

    /** End-to-end lookup from origin `(originLat, originLon)` to a destination query or coordinates. */
    fun fetchRouteProfile(
        originLat: Double,
        originLon: Double,
        queryOrShareText: String,
        fallbackTempC: Double = 21.0,
    ): RouteLookupResult {
        if (!FrequentPlacesEngine.isValidCoord(originLat, originLon)) {
            return RouteLookupResult.Err("Current vehicle GPS location unavailable")
        }
        val dest = resolveDestination(originLat, originLon, queryOrShareText)
            ?: return RouteLookupResult.Err("Could not find destination")

        val osrm = fetchOsrmRoute(originLat, originLon, dest.lat, dest.lon)
            ?: return RouteLookupResult.Err("Routing service unavailable")

        val (gainM, lossM) = fetchOpenMeteoElevation(osrm.sampledPoints)
        val ambientC = fetchOpenMeteoTemp(originLat, originLon) ?: fallbackTempC

        return RouteLookupResult.Ok(
            RouteEnergyProfile(
                originLat = originLat,
                originLon = originLon,
                destName = dest.name,
                destLat = dest.lat,
                destLon = dest.lon,
                distKm = osrm.distKm,
                durationSec = osrm.durationSec,
                elevGainM = gainM,
                elevLossM = lossM,
                ambientTempC = ambientC,
            ),
        )
    }

    private fun resolveDestination(biasLat: Double, biasLon: Double, raw: String): ResolvedDestination? {
        extractCoordinatesFromText(raw)?.let { (lat, lon) ->
            val label = extractSearchQuery(raw).ifBlank {
                String.format(Locale.US, "%.4f, %.4f", lat, lon)
            }
            return ResolvedDestination(label, lat, lon)
        }
        val query = extractSearchQuery(raw)
        if (query.isBlank()) return null
        val enc = URLEncoder.encode(query, "UTF-8")
        // 1) Photon (Komoot OSM geocoder — fast, free, location-biased)
        val photonUrl = String.format(
            Locale.US,
            "https://photon.komoot.io/api/?q=%s&lat=%.4f&lon=%.4f&limit=1",
            enc,
            biasLat,
            biasLon,
        )
        httpGet(photonUrl)?.let { body ->
            runCatching {
                val root = json.parseToJsonElement(body).jsonObject
                val feat = (root["features"] as? JsonArray)?.firstOrNull()?.jsonObject ?: return@runCatching null
                val coords = feat["geometry"]?.jsonObject?.get("coordinates")?.jsonArray ?: return@runCatching null
                val lon = (coords.getOrNull(0) as? JsonPrimitive)?.doubleOrNull ?: return@runCatching null
                val lat = (coords.getOrNull(1) as? JsonPrimitive)?.doubleOrNull ?: return@runCatching null
                val props = feat["properties"]?.jsonObject
                val name = listOfNotNull(
                    (props?.get("name") as? JsonPrimitive)?.contentOrNull,
                    (props?.get("city") as? JsonPrimitive)?.contentOrNull,
                ).joinToString(", ").ifBlank { query }
                if (FrequentPlacesEngine.isValidCoord(lat, lon)) ResolvedDestination(name, lat, lon) else null
            }.getOrNull()?.let { return it }
        }
        return null
    }

    private data class OsrmResult(
        val distKm: Double,
        val durationSec: Long,
        val sampledPoints: List<Pair<Double, Double>>,
    )

    private fun fetchOsrmRoute(lat1: Double, lon1: Double, lat2: Double, lon2: Double): OsrmResult? {
        val url = String.format(
            Locale.US,
            "https://router.project-osrm.org/route/v1/driving/%.5f,%.5f;%.5f,%.5f?overview=simplified&geometries=geojson",
            lon1,
            lat1,
            lon2,
            lat2,
        )
        val body = httpGet(url) ?: return null
        return runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            val route = (root["routes"] as? JsonArray)?.firstOrNull()?.jsonObject ?: return@runCatching null
            val distM = (route["distance"] as? JsonPrimitive)?.doubleOrNull ?: return@runCatching null
            val durS = (route["duration"] as? JsonPrimitive)?.doubleOrNull ?: return@runCatching null
            val coordsArr = route["geometry"]?.jsonObject?.get("coordinates")?.jsonArray
            val allPts = coordsArr?.mapNotNull { el ->
                val arr = el as? JsonArray ?: return@mapNotNull null
                val lo = (arr.getOrNull(0) as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
                val la = (arr.getOrNull(1) as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
                la to lo
            }.orEmpty()
            val sampled = samplePoints(allPts.ifEmpty { listOf(lat1 to lon1, lat2 to lon2) }, maxPts = 24)
            OsrmResult(
                distKm = (distM / 1000.0).coerceAtLeast(0.1),
                durationSec = durS.toLong().coerceAtLeast(30L),
                sampledPoints = sampled,
            )
        }.getOrNull()
    }

    private fun fetchOpenMeteoElevation(pts: List<Pair<Double, Double>>): Pair<Double, Double> {
        if (pts.size < 2) return 0.0 to 0.0
        val lats = pts.joinToString(",") { String.format(Locale.US, "%.4f", it.first) }
        val lons = pts.joinToString(",") { String.format(Locale.US, "%.4f", it.second) }
        val url = "https://api.open-meteo.com/v1/elevation?latitude=$lats&longitude=$lons"
        val body = httpGet(url) ?: return 0.0 to 0.0
        return runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            val arr = root["elevation"]?.jsonArray ?: return@runCatching 0.0 to 0.0
            val vals = arr.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull }
            computeElevationClimbAndDescent(vals)
        }.getOrDefault(0.0 to 0.0)
    }

    private fun fetchOpenMeteoTemp(lat: Double, lon: Double): Double? {
        val url = String.format(
            Locale.US,
            "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&current=temperature_2m",
            lat,
            lon,
        )
        val body = httpGet(url) ?: return null
        return runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            (root["current"]?.jsonObject?.get("temperature_2m") as? JsonPrimitive)?.doubleOrNull
        }.getOrNull()
    }

    private fun samplePoints(pts: List<Pair<Double, Double>>, maxPts: Int): List<Pair<Double, Double>> {
        if (pts.size <= maxPts) return pts
        val out = ArrayList<Pair<Double, Double>>(maxPts)
        val step = (pts.size - 1) / (maxPts - 1).toDouble()
        for (i in 0 until maxPts) {
            out.add(pts[(i * step).toInt().coerceIn(0, pts.lastIndex)])
        }
        return out
    }

    private fun httpGet(urlStr: String): String? = runCatching {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("User-Agent", "OpenZeekr/0.3")
            setRequestProperty("Accept", "application/json")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}
