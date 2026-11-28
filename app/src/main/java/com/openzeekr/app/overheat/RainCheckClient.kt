package com.openzeekr.app.overheat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Keyless Open-Meteo rain check used before cracking windows in a Trusted Area.
 *
 * Fail-safe: returns `isDry = true` ONLY when Open-Meteo responds 200 OK with zero current
 * precipitation/rain/showers AND WMO weather code < 51 (clear / partly cloudy / fog). Any network
 * error, drizzle, rain, or thunderstorm returns `false` so windows stay closed.
 */
object RainCheckClient {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    fun isCurrentlyDry(lat: Double, lon: Double): Boolean = runCatching {
        val url = "https://api.open-meteo.com/v1/forecast".toHttpUrlOrNull()!!
            .newBuilder()
            .addQueryParameter("latitude", "%.4f".format(java.util.Locale.US, lat))
            .addQueryParameter("longitude", "%.4f".format(java.util.Locale.US, lon))
            .addQueryParameter("current", "precipitation,rain,showers,weather_code")
            .build()
        http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
            if (!resp.isSuccessful) return@use false
            parseIsDry(resp.body?.string().orEmpty())
        }
    }.getOrDefault(false)

    internal fun parseIsDry(rawJson: String): Boolean {
        if (rawJson.isBlank()) return false
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return false
        val cur = root["current"] as? JsonObject ?: return false
        val precip = (cur["precipitation"] as? JsonPrimitive)?.doubleOrNull ?: return false
        val rain = (cur["rain"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
        val showers = (cur["showers"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
        val code = (cur["weather_code"] as? JsonPrimitive)?.intOrNull ?: 99
        return precip <= 0.0 && rain <= 0.0 && showers <= 0.0 && code in 0..50
    }
}
