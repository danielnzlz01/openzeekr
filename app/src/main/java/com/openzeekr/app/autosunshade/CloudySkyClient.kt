package com.openzeekr.app.autosunshade

import com.openzeekr.app.util.Logx
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Keyless sky condition check for opening the panoramic sunshade on daytime Bluetooth connect
 * when the sky is overcast, foggy, or rainy (soft diffused light without solar heat).
 *
 * Primary source: **Open-Meteo** (`/v1/forecast`, keyless, 10 s timeout + 1 retry).
 * Automatic fallback: **MET Norway** (`api.met.no/weatherapi/locationforecast/2.0/compact`, keyless).
 */
object CloudySkyClient {

    data class SkySnapshot(
        val cloudCoverPct: Int,
        val weatherCode: Int,
        val directRadiationWm2: Double? = null,
        val source: String = SOURCE_OPEN_METEO,
    )

    sealed interface SkyFetchResult {
        data class Ok(val snapshot: SkySnapshot) : SkyFetchResult
        data class Err(val reason: String) : SkyFetchResult
    }

    private data class CachedSky(
        val lat: Double,
        val lon: Double,
        val fetchedAtMs: Long,
        val snapshot: SkySnapshot,
    )

    const val SOURCE_OPEN_METEO = "Open-Meteo"
    const val SOURCE_MET_NORWAY = "MET Norway"

    /** Above 200 W/m² direct beam radiation, high thin clouds still let strong solar heat through. */
    const val MAX_DIRECT_SUN_WM2 = 200.0
    /** Below 150 W/m² direct horizontal radiation with light clouds/haze, actual roof heat is low (Option B). */
    const val LOW_DIRECT_SUN_OPEN_WM2 = 150.0
    /** Hysteresis ceiling: keep open while direct horizontal flux remains <= 220 W/m² in haze. */
    const val MID_DRIVE_HAZE_KEEP_OPEN_WM2 = 220.0
    /** Above 300 W/m² direct beam radiation during a cloudy drive, strong sun has clearly broken out. */
    const val MID_DRIVE_SUNNY_DIRECT_WM2 = 300.0
    private const val CACHE_MAX_AGE_MS = 20 * 60_000L // 20 minutes
    private const val CACHE_MAX_DIST_METERS = 5_000.0 // 5 km
    private const val USER_AGENT = "OpenZeekr/1.0 (+https://github.com/danielnzlz01/openzeekr)"
    private const val RETRY_DELAY_MS = 1_200L

    @Volatile
    private var lastCachedSky: CachedSky? = null

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun fetchCurrentSky(lat: Double, lon: Double): SkySnapshot? =
        (fetchCurrentSkyResult(lat, lon) as? SkyFetchResult.Ok)?.snapshot

    fun fetchCurrentSkyResult(lat: Double, lon: Double): SkyFetchResult {
        if (!SolarCalculator.isValidCoordinate(lat, lon)) {
            return SkyFetchResult.Err("Invalid GPS coordinates")
        }
        val nowMs = System.currentTimeMillis()

        var openMeteoErr = ""
        for (attempt in 1..2) {
            when (val r = fetchFromOpenMeteo(lat, lon)) {
                is SkyFetchResult.Ok -> {
                    lastCachedSky = CachedSky(lat = lat, lon = lon, fetchedAtMs = nowMs, snapshot = r.snapshot)
                    return r
                }
                is SkyFetchResult.Err -> {
                    openMeteoErr = r.reason
                    Logx.w("sunshade", "Open-Meteo attempt #$attempt failed: ${r.reason}")
                    if (attempt == 1) {
                        runCatching { Thread.sleep(RETRY_DELAY_MS) }
                    }
                }
            }
        }

        // Automatic keyless fallback: MET Norway Locationforecast 2.0
        var metNoErr = ""
        when (val fallback = fetchFromMetNorway(lat, lon)) {
            is SkyFetchResult.Ok -> {
                Logx.d("sunshade", "sky fallback succeeded via MET Norway (${fallback.snapshot.cloudCoverPct}%)")
                lastCachedSky = CachedSky(lat = lat, lon = lon, fetchedAtMs = nowMs, snapshot = fallback.snapshot)
                return fallback
            }
            is SkyFetchResult.Err -> {
                metNoErr = fallback.reason
                Logx.w("sunshade", "MET Norway fallback failed: ${fallback.reason}")
            }
        }

        val cached = lastCachedSky
        if (cached != null && isCacheUsable(cached.lat, cached.lon, cached.fetchedAtMs, lat, lon, nowMs)) {
            Logx.d("sunshade", "using cached sky snapshot after live fetch error")
            return SkyFetchResult.Ok(cached.snapshot)
        }

        return SkyFetchResult.Err("Open-Meteo: $openMeteoErr · MET Norway: $metNoErr")
    }

    private fun fetchFromOpenMeteo(lat: Double, lon: Double): SkyFetchResult = try {
        val url = "https://api.open-meteo.com/v1/forecast".toHttpUrlOrNull()!!
            .newBuilder()
            .addQueryParameter("latitude", String.format(Locale.US, "%.4f", lat))
            .addQueryParameter("longitude", String.format(Locale.US, "%.4f", lon))
            .addQueryParameter("current", "cloud_cover,weather_code,direct_radiation")
            .build()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                SkyFetchResult.Err("HTTP ${resp.code}")
            } else {
                val parsed = parseSkySnapshot(resp.body?.string().orEmpty())
                if (parsed != null) SkyFetchResult.Ok(parsed) else SkyFetchResult.Err("Invalid JSON")
            }
        }
    } catch (e: Exception) {
        SkyFetchResult.Err(shortError(e))
    }

    private fun fetchFromMetNorway(lat: Double, lon: Double): SkyFetchResult = try {
        val url = "https://api.met.no/weatherapi/locationforecast/2.0/compact".toHttpUrlOrNull()!!
            .newBuilder()
            .addQueryParameter("lat", String.format(Locale.US, "%.4f", lat))
            .addQueryParameter("lon", String.format(Locale.US, "%.4f", lon))
            .build()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                SkyFetchResult.Err("HTTP ${resp.code}")
            } else {
                val parsed = parseMetNorwaySnapshot(resp.body?.string().orEmpty())
                if (parsed != null) SkyFetchResult.Ok(parsed) else SkyFetchResult.Err("Invalid JSON")
            }
        }
    } catch (e: Exception) {
        SkyFetchResult.Err(shortError(e))
    }

    private fun shortError(e: Exception): String = when (e) {
        is SocketTimeoutException -> "timed out"
        is UnknownHostException -> "no DNS / offline"
        is IOException -> e.message?.take(60) ?: "network error"
        else -> e.javaClass.simpleName
    }

    internal fun isCacheUsable(
        cachedLat: Double,
        cachedLon: Double,
        cachedAtMs: Long,
        lat: Double,
        lon: Double,
        nowMs: Long,
    ): Boolean {
        val ageMs = nowMs - cachedAtMs
        if (ageMs < 0L || ageMs > CACHE_MAX_AGE_MS) return false
        val dLatMeters = (lat - cachedLat) * 111_320.0
        val dLonMeters = (lon - cachedLon) * 111_320.0 * cos(Math.toRadians((lat + cachedLat) / 2.0))
        return hypot(dLatMeters, dLonMeters) <= CACHE_MAX_DIST_METERS
    }

    internal fun parseSkySnapshot(rawJson: String): SkySnapshot? {
        if (rawJson.isBlank()) return null
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
        val cur = root["current"] as? JsonObject ?: return null
        val clouds = (cur["cloud_cover"] as? JsonPrimitive)?.intOrNull ?: return null
        val code = (cur["weather_code"] as? JsonPrimitive)?.intOrNull ?: 0
        val directRad = (cur["direct_radiation"] as? JsonPrimitive)?.doubleOrNull
        return SkySnapshot(
            cloudCoverPct = clouds.coerceIn(0, 100),
            weatherCode = code,
            directRadiationWm2 = directRad,
            source = SOURCE_OPEN_METEO,
        )
    }

    /**
     * Parses MET Norway Locationforecast 2.0 `compact` JSON (`cloud_area_fraction` + `symbol_code`).
     */
    internal fun parseMetNorwaySnapshot(rawJson: String): SkySnapshot? {
        if (rawJson.isBlank()) return null
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
        val props = root["properties"] as? JsonObject ?: return null
        val series = props["timeseries"] as? JsonArray ?: return null
        val first = series.firstOrNull() as? JsonObject ?: return null
        val data = first["data"] as? JsonObject ?: return null
        val instant = data["instant"] as? JsonObject ?: return null
        val details = instant["details"] as? JsonObject ?: return null
        val cloudsDouble = (details["cloud_area_fraction"] as? JsonPrimitive)?.doubleOrNull ?: return null
        val clouds = cloudsDouble.roundToInt().coerceIn(0, 100)

        val next1h = data["next_1_hours"] as? JsonObject
        val summary = next1h?.get("summary") as? JsonObject
        val symbol = (summary?.get("symbol_code") as? JsonPrimitive)?.content.orEmpty().lowercase(Locale.US)
        val wmoCode = mapMetNorwaySymbolToWmo(symbol, clouds)
        return SkySnapshot(
            cloudCoverPct = clouds,
            weatherCode = wmoCode,
            directRadiationWm2 = null,
            source = SOURCE_MET_NORWAY,
        )
    }

    internal fun mapMetNorwaySymbolToWmo(symbolCode: String, cloudCoverPct: Int): Int = when {
        "thunder" in symbolCode -> 95
        "snow" in symbolCode || "sleet" in symbolCode -> 71
        "rainshowers" in symbolCode -> 80
        "rain" in symbolCode -> 61
        "fog" in symbolCode -> 45
        cloudCoverPct >= 85 -> 3
        cloudCoverPct >= 40 -> 2
        cloudCoverPct >= 15 -> 1
        else -> 0
    }

    /**
     * Returns `true` when daytime sky conditions have low solar heating and diffused light:
     *  - Rejects thin high clouds if direct beam radiation exceeds [MAX_DIRECT_SUN_WM2].
     *  - Accepts overcast skies with `cloudCoverPct >= minCloudCoverPct` (default `85%`).
     *  - Accepts foggy / rainy / snowy / stormy skies (`weatherCode >= 45`) with substantial
     *    cloud cover (`>= minCloudCoverPct - 15`, min `60%`) so rain on the glass roof is visible.
     *  - **Option B (Low Horizontal Solar Flux):** Accepts hazy / partially cloudy skies
     *    (`cloudCoverPct >= 25%` or `weatherCode >= 2`) when actual measured horizontal direct
     *    radiation on the roof is `<= LOW_DIRECT_SUN_OPEN_WM2` (`150 W/m²`).
     */
    internal fun isSkyCloudyForOpen(
        snapshot: SkySnapshot?,
        minCloudCoverPct: Int = AutoSunshadeStore.DEFAULT_CLOUDY_MIN_PCT,
    ): Boolean {
        if (snapshot == null) return false
        val direct = snapshot.directRadiationWm2
        if (direct != null && direct > MAX_DIRECT_SUN_WM2) return false

        val threshold = minCloudCoverPct.coerceIn(
            AutoSunshadeStore.MIN_CLOUDY_PCT,
            AutoSunshadeStore.MAX_CLOUDY_PCT,
        )
        if (snapshot.cloudCoverPct >= threshold) return true

        val precipCloudFloor = (threshold - 15).coerceAtLeast(60)
        if (snapshot.weatherCode >= 45 && snapshot.cloudCoverPct >= precipCloudFloor) return true

        return isLowDirectFluxHazeOpen(snapshot)
    }

    /** True when actual horizontal direct solar flux on the roof is low (<= 150 W/m²) in haze/clouds. */
    internal fun isLowDirectFluxHazeOpen(snapshot: SkySnapshot?): Boolean {
        if (snapshot == null) return false
        val direct = snapshot.directRadiationWm2 ?: return false
        if (direct.isNaN() || direct > LOW_DIRECT_SUN_OPEN_WM2) return false
        return snapshot.cloudCoverPct >= 25 || snapshot.weatherCode >= 2
    }

    /**
     * Hysteresis-guarded sunny check for two-way mid-drive closing (prevents chatter near the
     * cloudy / low-flux open thresholds):
     *  - Never closes during active fog / drizzle / rain / snow / storms (`weatherCode >= 45`).
     *  - Closes if strong direct sunlight breaks through (`directRadiationWm2 > 300 W/m²`).
     *  - Keeps open while hazy direct horizontal flux stays `< 220 W/m²` (deadband `150..219 W/m²`).
     *  - Otherwise closes if cloud cover drops at least 20 percentage points below [minCloudCoverPct] (floor `40%`).
     */
    internal fun isSkySunnyForMidDriveClose(
        snapshot: SkySnapshot?,
        minCloudCoverPct: Int = AutoSunshadeStore.DEFAULT_CLOUDY_MIN_PCT,
    ): Boolean {
        if (snapshot == null) return false
        if (snapshot.weatherCode >= 45) return false

        val direct = snapshot.directRadiationWm2
        if (direct != null && direct > MID_DRIVE_SUNNY_DIRECT_WM2) return true
        if (direct != null && direct < MID_DRIVE_HAZE_KEEP_OPEN_WM2) return false

        val threshold = minCloudCoverPct.coerceIn(
            AutoSunshadeStore.MIN_CLOUDY_PCT,
            AutoSunshadeStore.MAX_CLOUDY_PCT,
        )
        val closeCeiling = (threshold - 20).coerceAtLeast(40)
        return snapshot.cloudCoverPct <= closeCeiling
    }

    internal fun describeSky(snapshot: SkySnapshot): String = when {
        snapshot.weatherCode in 95..99 -> "storm · ${snapshot.cloudCoverPct}%"
        snapshot.weatherCode in 71..77 || snapshot.weatherCode in 85..86 -> "snow · ${snapshot.cloudCoverPct}%"
        snapshot.weatherCode in 51..67 || snapshot.weatherCode in 80..82 -> "rain · ${snapshot.cloudCoverPct}%"
        snapshot.weatherCode in 45..48 -> "fog · ${snapshot.cloudCoverPct}%"
        isLowDirectFluxHazeOpen(snapshot) && snapshot.cloudCoverPct < 60 ->
            "low sun (${snapshot.directRadiationWm2!!.roundToInt()} W/m²) · ${snapshot.cloudCoverPct}%"
        else -> "${snapshot.cloudCoverPct}% cloudy"
    }

    internal fun wmoConditionLabel(weatherCode: Int): String = when (weatherCode) {
        0 -> "Clear sky"
        1 -> "Mainly clear"
        2 -> "Partly cloudy"
        3 -> "Overcast"
        in 45..48 -> "Fog"
        in 51..57 -> "Drizzle"
        in 61..67 -> "Rain"
        in 71..77 -> "Snow"
        in 80..82 -> "Rain showers"
        in 85..86 -> "Snow showers"
        in 95..99 -> "Thunderstorm"
        else -> "WMO $weatherCode"
    }

    /**
     * Snaps a live [cloudCoverPct] down to the highest 5% slider step in `70..100` that would
     * accept the current sky (`78% -> 75%`, `85% -> 85%`), or `null` when sky is `< 70%`.
     */
    internal fun suggestedSliderThreshold(cloudCoverPct: Int): Int? {
        if (cloudCoverPct < AutoSunshadeStore.MIN_CLOUDY_PCT) return null
        val floored = (cloudCoverPct / 5) * 5
        return floored.coerceIn(AutoSunshadeStore.MIN_CLOUDY_PCT, AutoSunshadeStore.MAX_CLOUDY_PCT)
    }
}
