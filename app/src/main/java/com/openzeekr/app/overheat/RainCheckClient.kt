package com.openzeekr.app.overheat

import com.openzeekr.app.autosunshade.SolarCalculator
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
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Keyless weather rain check used before cracking windows in a Trusted Area and for Rain Rescue.
 *
 * Primary source: **Open-Meteo** (`/v1/forecast`, 1 retry).
 * Automatic fallback: **MET Norway** (`api.met.no/weatherapi/locationforecast/2.0/compact`, keyless).
 *
 * Fail-safe: returns [WeatherVerdict.DRY] ONLY when a provider responds 200 OK with zero current
 * precipitation AND a dry weather code/symbol. Any network error returns [WeatherVerdict.UNKNOWN]
 * so windows stay closed on Stage 1.
 */
object RainCheckClient {

    enum class WeatherVerdict {
        DRY,
        WET,
        UNKNOWN,
    }

    private const val USER_AGENT = "OpenZeekr/1.0 (+https://github.com/danielnzlz01/openzeekr)"
    private const val RETRY_DELAY_MS = 1_200L

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    suspend fun checkWeather(lat: Double, lon: Double): WeatherVerdict =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (!SolarCalculator.isValidCoordinate(lat, lon)) return@withContext WeatherVerdict.UNKNOWN

            for (attempt in 1..2) {
                val v = fetchOpenMeteo(lat, lon)
                if (v != WeatherVerdict.UNKNOWN) return@withContext v
                if (attempt == 1) {
                    kotlinx.coroutines.delay(RETRY_DELAY_MS)
                }
            }

            val fallback = fetchMetNorway(lat, lon)
            if (fallback != WeatherVerdict.UNKNOWN) {
                Logx.d("overheat", "rain check fallback succeeded via MET Norway: $fallback")
                return@withContext fallback
            }
            WeatherVerdict.UNKNOWN
        }

    private fun fetchOpenMeteo(lat: Double, lon: Double): WeatherVerdict = runCatching {
        val url = "https://api.open-meteo.com/v1/forecast".toHttpUrlOrNull()!!
            .newBuilder()
            .addQueryParameter("latitude", "%.4f".format(Locale.US, lat))
            .addQueryParameter("longitude", "%.4f".format(Locale.US, lon))
            .addQueryParameter("current", "precipitation,rain,showers,weather_code")
            .build()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use WeatherVerdict.UNKNOWN
            parseWeatherVerdict(resp.body?.string().orEmpty())
        }
    }.getOrDefault(WeatherVerdict.UNKNOWN)

    private fun fetchMetNorway(lat: Double, lon: Double): WeatherVerdict = runCatching {
        val url = "https://api.met.no/weatherapi/locationforecast/2.0/compact".toHttpUrlOrNull()!!
            .newBuilder()
            .addQueryParameter("lat", "%.4f".format(Locale.US, lat))
            .addQueryParameter("lon", "%.4f".format(Locale.US, lon))
            .build()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use WeatherVerdict.UNKNOWN
            parseMetNorwayVerdict(resp.body?.string().orEmpty())
        }
    }.getOrDefault(WeatherVerdict.UNKNOWN)

    internal fun parseWeatherVerdict(rawJson: String): WeatherVerdict {
        if (rawJson.isBlank()) return WeatherVerdict.UNKNOWN
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
            ?: return WeatherVerdict.UNKNOWN
        val cur = root["current"] as? JsonObject ?: return WeatherVerdict.UNKNOWN
        val precip = (cur["precipitation"] as? JsonPrimitive)?.doubleOrNull ?: return WeatherVerdict.UNKNOWN
        val rain = (cur["rain"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
        val showers = (cur["showers"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
        val code = (cur["weather_code"] as? JsonPrimitive)?.intOrNull ?: 99
        val dry = precip <= 0.0 && rain <= 0.0 && showers <= 0.0 && code in 0..50
        return if (dry) WeatherVerdict.DRY else WeatherVerdict.WET
    }

    internal fun parseMetNorwayVerdict(rawJson: String): WeatherVerdict {
        if (rawJson.isBlank()) return WeatherVerdict.UNKNOWN
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
            ?: return WeatherVerdict.UNKNOWN
        val props = root["properties"] as? JsonObject ?: return WeatherVerdict.UNKNOWN
        val series = props["timeseries"] as? JsonArray ?: return WeatherVerdict.UNKNOWN
        val first = series.firstOrNull() as? JsonObject ?: return WeatherVerdict.UNKNOWN
        val data = first["data"] as? JsonObject ?: return WeatherVerdict.UNKNOWN
        val next1h = data["next_1_hours"] as? JsonObject ?: return WeatherVerdict.UNKNOWN
        val details = next1h["details"] as? JsonObject
        val precip = (details?.get("precipitation_amount") as? JsonPrimitive)?.doubleOrNull
        val summary = next1h["summary"] as? JsonObject
        val symbol = (summary?.get("symbol_code") as? JsonPrimitive)?.content.orEmpty().lowercase(Locale.US)
        val wetSymbol = listOf("rain", "sleet", "snow", "thunder", "drizzle", "shower").any { it in symbol }
        if ((precip != null && precip > 0.0) || wetSymbol) return WeatherVerdict.WET
        if (precip != null && precip <= 0.0 && symbol.isNotBlank()) return WeatherVerdict.DRY
        return WeatherVerdict.UNKNOWN
    }

    internal fun parseIsDry(rawJson: String): Boolean =
        parseWeatherVerdict(rawJson) == WeatherVerdict.DRY
}
