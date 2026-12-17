package com.openzeekr.app.energy

import android.content.Context
import android.location.Address
import android.location.Geocoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLDecoder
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
 *  1. Extracts direct coordinates from Google Maps URLs (`!3d!4d`, `@lat,lon`, `?q=lat,lon`) or `geo:` URIs.
 *  2. Expands shared Google Maps short links (`maps.app.goo.gl`, `goo.gl/maps`, `maps.google.*`) via
 *     SSRF-safe public-host redirect following.
 *  3. Resolves plain addresses & Google Maps place names (e.g. `"circuito Dalias 5"`) using the
 *     phone's Google-backed Android [Geocoder] bounded around the car's current GPS first, then
 *     falls back to Nominatim (bounded `viewbox`) and Photon (location-biased).
 *  4. Fetches driving distance, duration & geometry via OSRM and elevation/temperature via Open-Meteo.
 */
object RouteEnergyClient {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private const val TIMEOUT_MS = 10_000
    private const val LOCAL_BOX_DEG = 1.5

    private val COORD_PATTERNS = listOf(
        Regex("[!/]3d(-?\\d{1,2}\\.\\d{3,8})[!/]4d(-?\\d{1,3}\\.\\d{3,8})"),
        Regex("@(-?\\d{1,2}\\.\\d{3,8}),(-?\\d{1,3}\\.\\d{3,8})"),
        Regex("(?:ll|sll|q|query|daddr|destination|center|geo:)=(-?\\d{1,2}\\.\\d{3,8}),\\s*(-?\\d{1,3}\\.\\d{3,8})"),
        Regex("geo:(-?\\d{1,2}\\.\\d{3,8}),(-?\\d{1,3}\\.\\d{3,8})"),
        Regex("(-?\\d{1,2}\\.\\d{4,8})\\s*,\\s*(-?\\d{1,3}\\.\\d{4,8})"),
    )

    private val PLACE_PATH_RX = Regex("/maps/place/([^/?@#]+)")
    private val URL_RX = Regex("https?://\\S+", RegexOption.IGNORE_CASE)

    /** Extracts coordinates directly from Google Maps share text / expanded URL or `geo:` URI when present. */
    fun extractCoordinatesFromText(raw: String): Pair<Double, Double>? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        scanCoords(text)?.let { return it }
        val decoded = runCatching { URLDecoder.decode(text, "UTF-8") }.getOrNull()
        if (decoded != null && decoded != text) {
            scanCoords(decoded)?.let { return it }
        }
        return null
    }

    private fun scanCoords(text: String): Pair<Double, Double>? {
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

    /** Extracts a Google Maps URL from shared text when present. */
    fun extractGoogleMapsUrl(raw: String): String? {
        for (m in URL_RX.findAll(raw)) {
            val candidate = m.value.trimEnd('.', ',', ')', ']', ';')
            val lower = candidate.lowercase(Locale.ROOT)
            if ("goo.gl" in lower || "google." in lower || "maps.google" in lower) {
                return candidate
            }
        }
        return null
    }

    /** Extracts a human-readable place name from a Google Maps `/maps/place/<Name>/` URL path. */
    fun extractPlaceNameFromMapsUrl(urlText: String): String? {
        val match = PLACE_PATH_RX.find(urlText) ?: return null
        val rawSeg = match.groupValues[1]
        val decoded = runCatching { URLDecoder.decode(rawSeg.replace('+', ' '), "UTF-8") }.getOrNull()
            ?.trim()
            .orEmpty()
        if (decoded.isBlank() || extractCoordinatesFromText(decoded) != null) return null
        return decoded.take(80)
    }

    /** Strips URLs and boilerplate from a Google Maps share text to get a clean place/address query. */
    fun extractSearchQuery(raw: String): String {
        val lines = raw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("http", ignoreCase = true) }
        val joined = when {
            lines.size >= 2 -> "${lines[0]}, ${lines[1]}"
            lines.size == 1 -> lines[0]
            else -> raw.replace(URL_RX, "").trim()
        }
        return joined.take(100).trim()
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

    /** End-to-end lookup from origin `(originLat, originLon)` to a destination query or Google Maps link. */
    fun fetchRouteProfile(
        originLat: Double,
        originLon: Double,
        queryOrShareText: String,
        fallbackTempC: Double = 21.0,
        context: Context? = null,
    ): RouteLookupResult {
        if (!FrequentPlacesEngine.isValidCoord(originLat, originLon)) {
            return RouteLookupResult.Err("Current vehicle GPS location unavailable")
        }
        val dest = resolveDestination(originLat, originLon, queryOrShareText, context)
            ?: return RouteLookupResult.Err("Could not find destination")
        return fetchRouteToCoordinates(
            originLat = originLat,
            originLon = originLon,
            destLat = dest.lat,
            destLon = dest.lon,
            destName = dest.name,
            fallbackTempC = fallbackTempC,
        )
    }

    /** Direct route + elevation + weather lookup between known WGS-84 coordinates (no geocoding step). */
    fun fetchRouteToCoordinates(
        originLat: Double,
        originLon: Double,
        destLat: Double,
        destLon: Double,
        destName: String,
        fallbackTempC: Double = 21.0,
    ): RouteLookupResult {
        if (!FrequentPlacesEngine.isValidCoord(originLat, originLon)) {
            return RouteLookupResult.Err("Current vehicle GPS location unavailable")
        }
        if (!FrequentPlacesEngine.isValidCoord(destLat, destLon)) {
            return RouteLookupResult.Err("Destination coordinates unavailable")
        }

        val osrm = fetchOsrmRoute(originLat, originLon, destLat, destLon)
            ?: return RouteLookupResult.Err("Routing service unavailable")

        val (gainM, lossM) = fetchOpenMeteoElevation(osrm.sampledPoints)
        val ambientC = fetchOpenMeteoTemp(originLat, originLon) ?: fallbackTempC

        return RouteLookupResult.Ok(
            RouteEnergyProfile(
                originLat = originLat,
                originLon = originLon,
                destName = destName.ifBlank { String.format(Locale.US, "%.4f, %.4f", destLat, destLon) },
                destLat = destLat,
                destLon = destLon,
                distKm = osrm.distKm,
                durationSec = osrm.durationSec,
                elevGainM = gainM,
                elevLossM = lossM,
                ambientTempC = ambientC,
            ),
        )
    }

    private fun resolveDestination(
        biasLat: Double,
        biasLon: Double,
        raw: String,
        context: Context?,
    ): ResolvedDestination? {
        // 1) Direct coordinates in text / Google Maps URL / geo: URI
        extractCoordinatesFromText(raw)?.let { (lat, lon) ->
            val label = extractSearchQuery(raw)
                .ifBlank { extractPlaceNameFromMapsUrl(raw).orEmpty() }
                .ifBlank { String.format(Locale.US, "%.4f, %.4f", lat, lon) }
            return ResolvedDestination(label, lat, lon)
        }

        // 2) Shared Google Maps short/full link -> follow redirects safely & extract pin coords
        var placeNameFromUrl: String? = null
        extractGoogleMapsUrl(raw)?.let { link ->
            val expanded = expandGoogleMapsUrl(link)
            placeNameFromUrl = extractPlaceNameFromMapsUrl(expanded)
            extractCoordinatesFromText(expanded)?.let { (lat, lon) ->
                val label = extractSearchQuery(raw)
                    .ifBlank { placeNameFromUrl.orEmpty() }
                    .ifBlank { String.format(Locale.US, "%.4f, %.4f", lat, lon) }
                return ResolvedDestination(label, lat, lon)
            }
        }

        val query = extractSearchQuery(raw).ifBlank { placeNameFromUrl.orEmpty() }
        if (query.isBlank()) return null

        // 3) Phone's Google-backed Android Geocoder (bounded near car first, then unbounded)
        if (context != null) {
            geocodeViaAndroidGeocoder(context, query, biasLat, biasLon)?.let { return it }
        }

        // 4) Nominatim (OpenStreetMap) bounded viewbox near car, then global
        geocodeViaNominatim(query, biasLat, biasLon, bounded = true)?.let { return it }
        geocodeViaNominatim(query, biasLat, biasLon, bounded = false)?.let { return it }

        // 5) Photon (Komoot OSM) location-biased fallback
        geocodeViaPhoton(query, biasLat, biasLon)?.let { return it }

        return null
    }

    @Suppress("DEPRECATION")
    private fun geocodeViaAndroidGeocoder(
        context: Context,
        query: String,
        biasLat: Double,
        biasLon: Double,
    ): ResolvedDestination? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(context.applicationContext, Locale.getDefault())
        val localMatches = runCatching {
            val minLat = (biasLat - LOCAL_BOX_DEG).coerceAtLeast(-90.0)
            val maxLat = (biasLat + LOCAL_BOX_DEG).coerceAtMost(90.0)
            val minLon = (biasLon - LOCAL_BOX_DEG).coerceAtLeast(-180.0)
            val maxLon = (biasLon + LOCAL_BOX_DEG).coerceAtMost(180.0)
            geocoder.getFromLocationName(query, 5, minLat, minLon, maxLat, maxLon).orEmpty()
        }.getOrDefault(emptyList())

        pickNearestAddress(localMatches, biasLat, biasLon, query)?.let { return it }

        val globalMatches = runCatching {
            geocoder.getFromLocationName(query, 5).orEmpty()
        }.getOrDefault(emptyList())
        return pickNearestAddress(globalMatches, biasLat, biasLon, query)
    }

    private fun pickNearestAddress(
        addresses: List<Address>,
        biasLat: Double,
        biasLon: Double,
        fallbackLabel: String,
    ): ResolvedDestination? {
        val valid = addresses.filter {
            it.hasLatitude() && it.hasLongitude() && FrequentPlacesEngine.isValidCoord(it.latitude, it.longitude)
        }
        val best = valid.minByOrNull { a ->
            FrequentPlacesEngine.distanceMeters(biasLat, biasLon, a.latitude, a.longitude)
        } ?: return null
        val line = best.getAddressLine(0)?.trim()?.takeIf { it.isNotBlank() }
        val country = best.countryName
        val cleanedLine = if (line != null && country != null) {
            line.removeSuffix(country).trimEnd(' ', ',')
        } else {
            line
        }
        val label = cleanedLine?.takeIf { it.isNotBlank() }
            ?: listOfNotNull(best.featureName, best.thoroughfare, best.locality)
                .distinct()
                .joinToString(", ")
                .ifBlank { fallbackLabel }
        return ResolvedDestination(label.take(96), best.latitude, best.longitude)
    }

    private fun geocodeViaNominatim(
        query: String,
        biasLat: Double,
        biasLon: Double,
        bounded: Boolean,
    ): ResolvedDestination? {
        val enc = URLEncoder.encode(query, "UTF-8")
        val minLon = (biasLon - LOCAL_BOX_DEG).coerceAtLeast(-180.0)
        val maxLon = (biasLon + LOCAL_BOX_DEG).coerceAtMost(180.0)
        val minLat = (biasLat - LOCAL_BOX_DEG).coerceAtLeast(-90.0)
        val maxLat = (biasLat + LOCAL_BOX_DEG).coerceAtMost(90.0)
        val url = String.format(
            Locale.US,
            "https://nominatim.openstreetmap.org/search?q=%s&format=jsonv2&limit=5&viewbox=%.4f,%.4f,%.4f,%.4f&bounded=%d",
            enc,
            minLon,
            maxLat,
            maxLon,
            minLat,
            if (bounded) 1 else 0,
        )
        val body = httpGet(url) ?: return null
        return runCatching {
            val arr = json.parseToJsonElement(body).jsonArray
            val candidates = arr.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val lat = (o["lat"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: return@mapNotNull null
                val lon = (o["lon"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: return@mapNotNull null
                if (!FrequentPlacesEngine.isValidCoord(lat, lon)) return@mapNotNull null
                val display = (o["display_name"] as? JsonPrimitive)?.contentOrNull
                    ?.split(',')
                    ?.take(3)
                    ?.joinToString(",")
                    ?.trim()
                    .orEmpty()
                    .ifBlank { query }
                ResolvedDestination(display.take(96), lat, lon)
            }
            candidates.minByOrNull { FrequentPlacesEngine.distanceMeters(biasLat, biasLon, it.lat, it.lon) }
        }.getOrNull()
    }

    private fun geocodeViaPhoton(query: String, biasLat: Double, biasLon: Double): ResolvedDestination? {
        val enc = URLEncoder.encode(query, "UTF-8")
        val photonUrl = String.format(
            Locale.US,
            "https://photon.komoot.io/api/?q=%s&lat=%.4f&lon=%.4f&limit=5",
            enc,
            biasLat,
            biasLon,
        )
        val body = httpGet(photonUrl) ?: return null
        return runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            val feats = root["features"] as? JsonArray ?: return@runCatching null
            val candidates = feats.mapNotNull { el ->
                val feat = el as? JsonObject ?: return@mapNotNull null
                val coords = feat["geometry"]?.jsonObject?.get("coordinates")?.jsonArray ?: return@mapNotNull null
                val lon = (coords.getOrNull(0) as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
                val lat = (coords.getOrNull(1) as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
                if (!FrequentPlacesEngine.isValidCoord(lat, lon)) return@mapNotNull null
                val props = feat["properties"]?.jsonObject
                val name = listOfNotNull(
                    (props?.get("name") as? JsonPrimitive)?.contentOrNull,
                    (props?.get("street") as? JsonPrimitive)?.contentOrNull,
                    (props?.get("housenumber") as? JsonPrimitive)?.contentOrNull,
                    (props?.get("city") as? JsonPrimitive)?.contentOrNull,
                ).distinct().joinToString(", ").ifBlank { query }
                ResolvedDestination(name.take(96), lat, lon)
            }
            candidates.minByOrNull { FrequentPlacesEngine.distanceMeters(biasLat, biasLon, it.lat, it.lon) }
        }.getOrNull()
    }

    /** Follows redirects on a Google Maps link (public hosts only — blocks SSRF) and returns URL chain + body slice. */
    private fun expandGoogleMapsUrl(start: String): String {
        val out = StringBuilder(start).append('\n')
        var url = start
        runCatching {
            var hop = 0
            while (hop < 6) {
                hop++
                if (!isSafePublicHttpUrl(url)) break
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 6_000
                    readTimeout = 6_000
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android)")
                }
                val code = conn.responseCode
                out.append(conn.url).append('\n')
                val loc = conn.getHeaderField("Location")
                if (code in 300..399 && loc != null) {
                    out.append(loc).append('\n')
                    url = if (loc.startsWith("http", ignoreCase = true)) loc else URL(URL(url), loc).toString()
                    conn.disconnect()
                } else {
                    runCatching { conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() } }
                        .getOrNull()?.let { out.append(it.take(40_000)) }
                    conn.disconnect()
                    break
                }
            }
        }
        return out.toString()
    }

    /** Public-host SSRF guard (blocks localhost, RFC1918 private, link-local, metadata IPs). */
    internal fun isSafePublicHttpUrl(raw: String): Boolean = runCatching {
        val u = URL(raw)
        val scheme = u.protocol?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return false
        val host = u.host?.trim('[', ']') ?: return false
        if (host.isBlank() || host.equals("localhost", ignoreCase = true)) return false
        val addrs = InetAddress.getAllByName(host)
        addrs.isNotEmpty() && addrs.all { a ->
            !a.isLoopbackAddress && !a.isSiteLocalAddress && !a.isLinkLocalAddress &&
                !a.isAnyLocalAddress && !a.isMulticastAddress && a.hostAddress != "169.254.169.254"
        }
    }.getOrDefault(false)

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
            setRequestProperty("User-Agent", "OpenZeekr/0.3.2")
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
