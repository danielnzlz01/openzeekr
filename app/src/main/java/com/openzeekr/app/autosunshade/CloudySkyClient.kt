package com.openzeekr.app.autosunshade

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.hypot

/**
 * Keyless Open-Meteo sky condition check for opening the panoramic sunshade on daytime Bluetooth
 * connect when the sky is overcast, foggy, or rainy (soft diffused light without solar heat).
 */
object CloudySkyClient {

    data class SkySnapshot(
        val cloudCoverPct: Int,
        val weatherCode: Int,
        val directRadiationWm2: Double? = null,
    )

    private data class CachedSky(
        val lat: Double,
        val lon: Double,
        val fetchedAtMs: Long,
        val snapshot: SkySnapshot,
    )

    /** Above 200 W/m² direct beam radiation, high thin clouds still let strong solar heat through. */
    const val MAX_DIRECT_SUN_WM2 = 200.0
    private const val CACHE_MAX_AGE_MS = 20 * 60_000L // 20 minutes
    private const val CACHE_MAX_DIST_METERS = 5_000.0 // 5 km

    @Volatile
    private var lastCachedSky: CachedSky? = null

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    fun fetchCurrentSky(lat: Double, lon: Double): SkySnapshot? {
        if (!SolarCalculator.isValidCoordinate(lat, lon)) return null
        val nowMs = System.currentTimeMillis()
        val live = runCatching {
            val url = "https://api.open-meteo.com/v1/forecast".toHttpUrlOrNull()!!
                .newBuilder()
                .addQueryParameter("latitude", String.format(Locale.US, "%.4f", lat))
                .addQueryParameter("longitude", String.format(Locale.US, "%.4f", lon))
                .addQueryParameter("current", "cloud_cover,weather_code,direct_radiation")
                .build()
            http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                parseSkySnapshot(resp.body?.string().orEmpty())
            }
        }.getOrNull()

        if (live != null) {
            lastCachedSky = CachedSky(lat = lat, lon = lon, fetchedAtMs = nowMs, snapshot = live)
            return live
        }

        val cached = lastCachedSky
        return if (cached != null && isCacheUsable(cached.lat, cached.lon, cached.fetchedAtMs, lat, lon, nowMs)) {
            cached.snapshot
        } else {
            null
        }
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
        )
    }

    /**
     * Returns `true` when daytime sky conditions have low solar heating and diffused light:
     *  - Rejects thin high clouds if direct beam radiation exceeds [MAX_DIRECT_SUN_WM2].
     *  - Accepts overcast skies with `cloudCoverPct >= minCloudCoverPct` (default `85%`).
     *  - Accepts foggy / rainy / snowy / stormy skies (`weatherCode >= 45`) with substantial
     *    cloud cover (`>= minCloudCoverPct - 15`, min `60%`) so rain on the glass roof is visible.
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
        return snapshot.weatherCode >= 45 && snapshot.cloudCoverPct >= precipCloudFloor
    }

    internal fun describeSky(snapshot: SkySnapshot): String = when {
        snapshot.weatherCode in 95..99 -> "storm · ${snapshot.cloudCoverPct}%"
        snapshot.weatherCode in 71..86 -> "snow · ${snapshot.cloudCoverPct}%"
        snapshot.weatherCode in 51..67 || snapshot.weatherCode in 80..82 -> "rain · ${snapshot.cloudCoverPct}%"
        snapshot.weatherCode in 45..48 -> "fog · ${snapshot.cloudCoverPct}%"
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
