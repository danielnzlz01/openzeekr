package com.openzeekr.app.ui

import android.content.Context
import com.openzeekr.app.R
import com.openzeekr.app.energy.FrequentPlacesEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Current parking spot memo (underground level/pillar text note + 4-camera surround park photo
 * captured over BT on park or phone camera pillar photo). Auto-clears when the car drives away.
 */
data class ParkingSpotMemo(
    val note: String = "",
    val savedAtMs: Long = 0L,
    val lat: Double = Double.NaN,
    val lng: Double = Double.NaN,
    val photoPath: String = "",
    val photoSource: String = "",
    val photoVersion: Int = 0,
) {
    val hasNote: Boolean get() = note.isNotBlank()
    val hasPhoto: Boolean get() = photoPath.isNotBlank() && File(photoPath).exists()
    val isEmpty: Boolean get() = !hasNote && !hasPhoto
}

class ParkingSpotMemoStore private constructor(private val appCtx: Context) {

    private val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val photoFile = File(appCtx.filesDir, PHOTO_FILENAME)
    private val _state = MutableStateFlow(read())
    val state: StateFlow<ParkingSpotMemo> = _state.asStateFlow()

    fun current(): ParkingSpotMemo = _state.value

    fun saveNote(note: String, lat: Double?, lng: Double?) {
        val clean = note.trim().take(120)
        val cur = _state.value
        val next = cur.copy(
            note = clean,
            savedAtMs = System.currentTimeMillis(),
            lat = lat?.takeIf { FrequentPlacesEngine.isValidCoord(it, lng ?: Double.NaN) } ?: cur.lat,
            lng = lng?.takeIf { FrequentPlacesEngine.isValidCoord(lat ?: Double.NaN, it) } ?: cur.lng,
        )
        persist(next)
    }

    fun savePhotoBytes(
        jpegBytes: ByteArray,
        source: String,
        lat: Double?,
        lng: Double?,
        capturedAtMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (jpegBytes.isEmpty()) return false
        return runCatching {
            val tmp = File(appCtx.filesDir, "$PHOTO_FILENAME.tmp")
            tmp.writeBytes(jpegBytes)
            if (photoFile.exists()) photoFile.delete()
            if (!tmp.renameTo(photoFile)) {
                photoFile.writeBytes(jpegBytes)
                tmp.delete()
            }
            val cur = _state.value
            val validCoords = lat != null && lng != null && FrequentPlacesEngine.isValidCoord(lat, lng)
            val next = cur.copy(
                savedAtMs = capturedAtMs,
                lat = if (validCoords) lat!! else cur.lat,
                lng = if (validCoords) lng!! else cur.lng,
                photoPath = photoFile.absolutePath,
                photoSource = source,
                photoVersion = cur.photoVersion + 1,
            )
            persist(next)
            true
        }.getOrDefault(false)
    }

    fun clear() {
        runCatching { if (photoFile.exists()) photoFile.delete() }
        persist(ParkingSpotMemo())
    }

    /**
     * Auto-clears the memo when the car is actively driving away OR has moved > 150 m from where
     * the memo was saved (with a 60 s grace window right after saving to ignore minor GPS jitter).
     */
    fun clearIfCarMoved(carLat: Double?, carLng: Double?, isDriving: Boolean, nowMs: Long = System.currentTimeMillis()) {
        val cur = _state.value
        if (cur.isEmpty) return
        if (shouldAutoClearMemo(cur, carLat, carLng, isDriving, nowMs)) {
            clear()
        }
    }

    private fun read(): ParkingSpotMemo {
        val note = prefs.getString(K_NOTE, "").orEmpty()
        val savedAt = prefs.getLong(K_SAVED_AT, 0L)
        val lat = java.lang.Double.longBitsToDouble(prefs.getLong(K_LAT, java.lang.Double.doubleToRawLongBits(Double.NaN)))
        val lng = java.lang.Double.longBitsToDouble(prefs.getLong(K_LNG, java.lang.Double.doubleToRawLongBits(Double.NaN)))
        val storedPath = prefs.getString(K_PHOTO_PATH, "").orEmpty()
        val path = if (storedPath.isNotBlank() && File(storedPath).exists()) storedPath else ""
        val src = if (path.isNotBlank()) prefs.getString(K_PHOTO_SRC, "").orEmpty() else ""
        val ver = prefs.getInt(K_PHOTO_VER, 0)
        return ParkingSpotMemo(
            note = note,
            savedAtMs = savedAt,
            lat = lat,
            lng = lng,
            photoPath = path,
            photoSource = src,
            photoVersion = ver,
        )
    }

    private fun persist(m: ParkingSpotMemo) {
        prefs.edit()
            .putString(K_NOTE, m.note)
            .putLong(K_SAVED_AT, m.savedAtMs)
            .putLong(K_LAT, java.lang.Double.doubleToRawLongBits(m.lat))
            .putLong(K_LNG, java.lang.Double.doubleToRawLongBits(m.lng))
            .putString(K_PHOTO_PATH, m.photoPath)
            .putString(K_PHOTO_SRC, m.photoSource)
            .putInt(K_PHOTO_VER, m.photoVersion)
            .apply()
        _state.value = m
    }

    companion object {
        private const val PREFS_NAME = "oz_parking_spot_memo_v1"
        private const val PHOTO_FILENAME = "parking_spot_memo.jpg"
        private const val K_NOTE = "note"
        private const val K_SAVED_AT = "saved_at_ms"
        private const val K_LAT = "lat"
        private const val K_LNG = "lng"
        private const val K_PHOTO_PATH = "photo_path"
        private const val K_PHOTO_SRC = "photo_src"
        private const val K_PHOTO_VER = "photo_ver"

        const val AUTO_CLEAR_GRACE_MS = 60_000L
        const val AUTO_CLEAR_DIST_M = 150.0

        @Volatile
        private var instance: ParkingSpotMemoStore? = null

        fun get(context: Context): ParkingSpotMemoStore =
            instance ?: synchronized(this) {
                instance ?: ParkingSpotMemoStore(context.applicationContext).also { instance = it }
            }

        internal fun shouldAutoClearMemo(
            memo: ParkingSpotMemo,
            carLat: Double?,
            carLng: Double?,
            isDriving: Boolean,
            nowMs: Long,
        ): Boolean {
            if (memo.isEmpty) return false
            if (memo.savedAtMs > 0L && (nowMs - memo.savedAtMs) in 0L..AUTO_CLEAR_GRACE_MS) {
                return false
            }
            if (isDriving) return true
            if (carLat != null && carLng != null &&
                FrequentPlacesEngine.isValidCoord(carLat, carLng) &&
                FrequentPlacesEngine.isValidCoord(memo.lat, memo.lng)
            ) {
                val moved = FrequentPlacesEngine.distanceMeters(memo.lat, memo.lng, carLat, carLng)
                if (moved >= AUTO_CLEAR_DIST_M) return true
            }
            return false
        }
    }
}

/** Lightweight weather snapshot at the car's coordinates (zero-key Open-Meteo). */
data class CarWeatherInfo(
    val tempC: Double,
    val weatherCode: Int,
    val isRainy: Boolean,
    val conditionRes: Int,
)

object CarWeatherClient {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private const val CACHE_TTL_MS = 10 * 60_000L
    private const val TIMEOUT_MS = 7_000
    private val cache = ConcurrentHashMap<String, Pair<Long, CarWeatherInfo>>()

    fun fetchAt(lat: Double, lon: Double): CarWeatherInfo? {
        if (!FrequentPlacesEngine.isValidCoord(lat, lon)) return null
        val key = String.format(Locale.US, "%.2f,%.2f", lat, lon)
        val now = System.currentTimeMillis()
        cache[key]?.let { (ts, info) ->
            if ((now - ts) in 0L..CACHE_TTL_MS) return info
        }
        val url = String.format(
            Locale.US,
            "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&current=temperature_2m,weather_code,precipitation",
            lat,
            lon,
        )
        val body = runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "OpenZeekr/1.0")
            }
            try {
                if (conn.responseCode in 200..299) {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } else null
            } finally {
                conn.disconnect()
            }
        }.getOrNull() ?: return null

        val parsed = parseOpenMeteoCurrent(body) ?: return null
        cache[key] = now to parsed
        return parsed
    }

    internal fun parseOpenMeteoCurrent(rawJson: String): CarWeatherInfo? {
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
        val current = root["current"] as? JsonObject ?: return null
        val tempC = (current["temperature_2m"] as? JsonPrimitive)?.doubleOrNull ?: return null
        val code = (current["weather_code"] as? JsonPrimitive)?.intOrNull ?: 0
        val precip = (current["precipitation"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
        val (condRes, rainy) = classifyWmoCode(code, precip)
        return CarWeatherInfo(tempC = tempC, weatherCode = code, isRainy = rainy, conditionRes = condRes)
    }

    internal fun classifyWmoCode(code: Int, precipMm: Double = 0.0): Pair<Int, Boolean> = when {
        code in 95..99 -> R.string.location_weather_storm to true
        code in 71..77 || code in 85..86 -> R.string.location_weather_snow to true
        code in 51..67 || code in 80..82 || precipMm >= 0.2 -> R.string.location_weather_rain to true
        code in 45..48 -> R.string.location_weather_fog to false
        code in 2..3 -> R.string.location_weather_cloudy to false
        else -> R.string.location_weather_clear to false
    }
}

/** Initial forward compass bearing in degrees `[0, 360)` from `(lat1, lon1)` toward `(lat2, lon2)`. */
internal fun initialBearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val phi1 = Math.toRadians(lat1)
    val phi2 = Math.toRadians(lat2)
    val dLon = Math.toRadians(lon2 - lon1)
    val y = sin(dLon) * cos(phi2)
    val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLon)
    return ((Math.toDegrees(atan2(y, x)) % 360.0) + 360.0) % 360.0
}

/** Compact directional arrow + cardinal octant (`↑ N`, `↗ NE`, `→ E`, ...). */
internal fun formatCompassBearing(bearingDeg: Double): String {
    val norm = ((bearingDeg % 360.0) + 360.0) % 360.0
    val labels = arrayOf("↑ N", "↗ NE", "→ E", "↘ SE", "↓ S", "↙ SW", "← W", "↖ NW")
    val idx = ((norm + 22.5) / 45.0).toInt() % 8
    return labels[idx]
}

/**
 * Maps a compass heading (`0° = North, 90° = East, 180° = South, 270° = West`) into a `Hero3d`
 * 360° turntable frame index (`0 until spinCount`). Home frame 0 faces roughly right/front-3/4 (East-ish).
 */
internal fun headingToHero3dSpinIndex(headingDeg: Int, spinCount: Int): Int {
    if (spinCount <= 1) return 0
    // Offset by -90° so 90° (East) aligns with the home hero angle (facing right/east).
    val relDeg = (((headingDeg - 90) % 360) + 360) % 360
    return ((relDeg / 360.0) * spinCount).roundToInt() % spinCount
}
