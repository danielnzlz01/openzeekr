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
    val hasPhoto: Boolean get() = photoPath.isNotBlank()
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

    @Synchronized
    fun savePhotoBytes(
        jpegBytes: ByteArray,
        source: String,
        lat: Double?,
        lng: Double?,
        capturedAtMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!isValidImageMagic(jpegBytes)) return false
        return runCatching {
            val tmp = File(appCtx.filesDir, "$PHOTO_FILENAME.${System.nanoTime()}.tmp")
            try {
                tmp.writeBytes(jpegBytes)
                if (photoFile.exists()) photoFile.delete()
                if (!tmp.renameTo(photoFile)) {
                    photoFile.writeBytes(jpegBytes)
                    tmp.delete()
                }
            } finally {
                if (tmp.exists()) runCatching { tmp.delete() }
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
            runCatching {
                com.openzeekr.app.sentryntfy.SentryGalleryExporter.exportParkingPhotoIfEnabled(
                    context = appCtx,
                    sourceFile = photoFile,
                    savedAtMs = capturedAtMs,
                    dedupKey = "${source}:${capturedAtMs}:${jpegBytes.size}",
                )
            }
            true
        }.getOrDefault(false)
    }

    @Synchronized
    fun clear() {
        runCatching { if (photoFile.exists()) photoFile.delete() }
        persist(ParkingSpotMemo())
    }

    /** True if this `ntfy` park-photo message ID was already processed (survives [clear]). */
    fun isNtfyMessageIngested(messageId: String): Boolean {
        val clean = messageId.trim()
        if (clean.isEmpty()) return false
        val seen = prefs.getString(K_INGESTED_NTFY_IDS, "").orEmpty()
        return seen.split(',').any { it == clean }
    }

    /** Records an `ntfy` park-photo message ID as processed (bounded ring of last 12 IDs). */
    fun markNtfyMessageIngested(messageId: String) {
        val clean = messageId.trim().replace(",", "")
        if (clean.isEmpty()) return
        val list = prefs.getString(K_INGESTED_NTFY_IDS, "").orEmpty()
            .split(',')
            .filter { it.isNotBlank() && it != clean }
            .takeLast(11) + clean
        prefs.edit().putString(K_INGESTED_NTFY_IDS, list.joinToString(",")).apply()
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
        private const val K_INGESTED_NTFY_IDS = "ingested_ntfy_ids"

        @Volatile
        private var instance: ParkingSpotMemoStore? = null

        fun get(context: Context): ParkingSpotMemoStore =
            instance ?: synchronized(this) {
                instance ?: ParkingSpotMemoStore(context.applicationContext).also { instance = it }
            }

        /** Verifies JPEG (`FF D8 FF`) or PNG (`89 50 4E 47`) magic header before persisting/rendering. */
        internal fun isValidImageMagic(bytes: ByteArray): Boolean {
            if (bytes.size < 4) return false
            val isJpeg = (bytes[0].toInt() and 0xFF) == 0xFF &&
                (bytes[1].toInt() and 0xFF) == 0xD8 &&
                (bytes[2].toInt() and 0xFF) == 0xFF
            val isPng = (bytes[0].toInt() and 0xFF) == 0x89 &&
                (bytes[1].toInt() and 0xFF) == 0x50 &&
                (bytes[2].toInt() and 0xFF) == 0x4E &&
                (bytes[3].toInt() and 0xFF) == 0x47
            return isJpeg || isPng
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
    private const val MAX_CACHE_ENTRIES = 32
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
        pruneCacheLocked(now)
        cache[key] = now to parsed
        return parsed
    }

    private fun pruneCacheLocked(nowMs: Long) {
        if (cache.size < MAX_CACHE_ENTRIES) return
        val iter = cache.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if ((nowMs - entry.value.first) !in 0L..CACHE_TTL_MS) {
                iter.remove()
            }
        }
        if (cache.size >= MAX_CACHE_ENTRIES) {
            val oldest = cache.entries.minByOrNull { it.value.first }?.key
            if (oldest != null) cache.remove(oldest)
        }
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
 * 360° turntable frame index (`0 until spinCount`).
 *
 * Home frame `0` shows the car's right flank with its nose pointing RIGHT (`90° = East`).
 * Dragging right increases `spinDeg`, which rotates the car counter-clockwise when viewed from above
 * (`90° East -> 0° North -> 270° West -> 180° South`). Therefore `spinDeg = (90 - headingDeg) mod 360`.
 */
internal fun headingToHero3dSpinIndex(headingDeg: Int, spinCount: Int): Int {
    if (spinCount <= 1) return 0
    val spinDeg = (((90 - headingDeg) % 360) + 360) % 360
    return ((spinDeg / 360.0) * spinCount).roundToInt() % spinCount
}

/** True when a right-facing side-profile sprite should be horizontally flipped to face West/left. */
internal fun shouldMirrorSideSpriteWest(headingDeg: Int?): Boolean {
    if (headingDeg == null) return false
    val norm = ((headingDeg % 360) + 360) % 360
    return norm in 181..359
}

/**
 * Persistent live driving breadcrumb + origin + last movement bearing, shared across tab switches
 * and background cloud status polls so switching tabs never erases the current drive's trail.
 */
data class LiveDriveTrailState(
    val active: Boolean = false,
    val driveStartedAtMs: Long = 0L,
    val originLat: Double? = null,
    val originLng: Double? = null,
    val points: List<Pair<Double, Double>> = emptyList(),
    val lastBearingDeg: Int? = null,
    val lastParkedLat: Double? = null,
    val lastParkedLng: Double? = null,
    val lastParkedAtMs: Long = 0L,
    val stationarySinceMs: Long = 0L,
) {
    val originPos: Pair<Double, Double>?
        get() = if (originLat != null && originLng != null && FrequentPlacesEngine.isValidCoord(originLat, originLng)) {
            originLat to originLng
        } else {
            points.firstOrNull()
        }
}

class LiveDriveTrailStore private constructor(private val context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(loadFromPrefs())
    val state: StateFlow<LiveDriveTrailState> = _state.asStateFlow()

    // In-memory UI state for the "Last drive" cloud trackpoints toggle so tab switches preserve it too.
    private val _showingLastDrive = MutableStateFlow(false)
    val showingLastDrive: StateFlow<Boolean> = _showingLastDrive.asStateFlow()

    private val _lastDriveTrack = MutableStateFlow<List<Pair<Double, Double>>>(emptyList())
    val lastDriveTrack: StateFlow<List<Pair<Double, Double>>> = _lastDriveTrack.asStateFlow()

    private val _fitTrailToken = MutableStateFlow(0)
    val fitTrailToken: StateFlow<Int> = _fitTrailToken.asStateFlow()

    @Volatile
    private var lastDriveLoadedParkKey: String? = null

    @Volatile
    private var userDismissedLastDriveParkKey: String? = null

    fun setShowingLastDrive(showing: Boolean, parkKey: String? = null, userInitiated: Boolean = false) {
        _showingLastDrive.value = showing
        if (userInitiated && parkKey != null) {
            userDismissedLastDriveParkKey = if (showing) null else parkKey
        }
        if (showing) {
            _fitTrailToken.value = _fitTrailToken.value + 1
        }
    }

    fun setLastDriveTrack(points: List<Pair<Double, Double>>, parkKey: String? = null) {
        _lastDriveTrack.value = points
        if (parkKey != null) {
            lastDriveLoadedParkKey = parkKey
        }
    }

    fun isLastDriveLoadedFor(parkKey: String): Boolean =
        lastDriveLoadedParkKey == parkKey && _lastDriveTrack.value.size >= 2

    fun isLastDriveDismissedFor(parkKey: String): Boolean =
        userDismissedLastDriveParkKey == parkKey

    @Synchronized
    fun onVehicleSnapshot(
        lat: Double?,
        lng: Double?,
        isDriving: Boolean,
        locked: Boolean?,
        parkedSinceMs: Long?,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val prev = _state.value
        val next = reduceSnapshot(
            prev = prev,
            lat = lat,
            lng = lng,
            isDriving = isDriving,
            locked = locked,
            parkedSinceMs = parkedSinceMs,
            nowMs = nowMs,
        )
        if (next != prev) {
            _state.value = next
            saveToPrefs(next)
        }
    }

    private fun loadFromPrefs(): LiveDriveTrailState {
        val rawPts = prefs.getString(K_POINTS, "").orEmpty()
        val pts = if (rawPts.isBlank()) {
            emptyList()
        } else {
            rawPts.split(';').mapNotNull { entry ->
                val parts = entry.split(',')
                if (parts.size != 2) return@mapNotNull null
                val la = parts[0].toDoubleOrNull() ?: return@mapNotNull null
                val lo = parts[1].toDoubleOrNull() ?: return@mapNotNull null
                if (FrequentPlacesEngine.isValidCoord(la, lo)) la to lo else null
            }
        }
        val oLat = prefs.getString(K_ORIGIN_LAT, null)?.toDoubleOrNull()
        val oLng = prefs.getString(K_ORIGIN_LNG, null)?.toDoubleOrNull()
        val pLat = prefs.getString(K_PARKED_LAT, null)?.toDoubleOrNull()
        val pLng = prefs.getString(K_PARKED_LNG, null)?.toDoubleOrNull()
        val bearing = prefs.getInt(K_BEARING, -1).takeIf { it in 0..359 }
        return LiveDriveTrailState(
            active = prefs.getBoolean(K_ACTIVE, false),
            driveStartedAtMs = prefs.getLong(K_STARTED_AT, 0L),
            originLat = oLat,
            originLng = oLng,
            points = pts,
            lastBearingDeg = bearing,
            lastParkedLat = pLat,
            lastParkedLng = pLng,
            lastParkedAtMs = prefs.getLong(K_PARKED_AT, 0L),
            stationarySinceMs = prefs.getLong(K_STATIONARY_SINCE, 0L),
        )
    }

    private fun saveToPrefs(s: LiveDriveTrailState) {
        val encodedPts = s.points.joinToString(";") { (la, lo) ->
            String.format(Locale.US, "%.6f,%.6f", la, lo)
        }
        prefs.edit().apply {
            putBoolean(K_ACTIVE, s.active)
            putLong(K_STARTED_AT, s.driveStartedAtMs)
            if (s.originLat != null && s.originLng != null) {
                putString(K_ORIGIN_LAT, s.originLat.toString())
                putString(K_ORIGIN_LNG, s.originLng.toString())
            } else {
                remove(K_ORIGIN_LAT)
                remove(K_ORIGIN_LNG)
            }
            putString(K_POINTS, encodedPts)
            putInt(K_BEARING, s.lastBearingDeg ?: -1)
            if (s.lastParkedLat != null && s.lastParkedLng != null) {
                putString(K_PARKED_LAT, s.lastParkedLat.toString())
                putString(K_PARKED_LNG, s.lastParkedLng.toString())
            }
            putLong(K_PARKED_AT, s.lastParkedAtMs)
            putLong(K_STATIONARY_SINCE, s.stationarySinceMs)
        }.apply()
    }

    companion object {
        private const val PREFS_NAME = "oz_live_drive_trail"
        private const val K_ACTIVE = "active"
        private const val K_STARTED_AT = "started_at"
        private const val K_ORIGIN_LAT = "origin_lat"
        private const val K_ORIGIN_LNG = "origin_lng"
        private const val K_POINTS = "points"
        private const val K_BEARING = "bearing"
        private const val K_PARKED_LAT = "parked_lat"
        private const val K_PARKED_LNG = "parked_lng"
        private const val K_PARKED_AT = "parked_at"
        private const val K_STATIONARY_SINCE = "stationary_since"

        internal const val MIN_POINT_STEP_M = 15.0
        internal const val MIN_BEARING_STEP_M = 12.0
        internal const val MAX_TRAIL_POINTS = 150
        internal const val RED_LIGHT_GRACE_MS = 3 * 60_000L

        @Volatile
        private var instance: LiveDriveTrailStore? = null

        fun get(context: Context): LiveDriveTrailStore =
            instance ?: synchronized(this) {
                instance ?: LiveDriveTrailStore(context.applicationContext).also { instance = it }
            }

        /** Pure state reducer for [LiveDriveTrailStore] (unit-testable on JVM). */
        internal fun reduceSnapshot(
            prev: LiveDriveTrailState,
            lat: Double?,
            lng: Double?,
            isDriving: Boolean,
            locked: Boolean?,
            parkedSinceMs: Long?,
            nowMs: Long,
        ): LiveDriveTrailState {
            val validPos = if (lat != null && lng != null && FrequentPlacesEngine.isValidCoord(lat, lng)) {
                lat to lng
            } else {
                null
            }

            if (isDriving) {
                if (!prev.active) {
                    // Starting a fresh drive session: prefer last known parked coordinates as true origin!
                    val parkedOrigin = if (prev.lastParkedLat != null && prev.lastParkedLng != null &&
                        FrequentPlacesEngine.isValidCoord(prev.lastParkedLat, prev.lastParkedLng)
                    ) {
                        prev.lastParkedLat to prev.lastParkedLng
                    } else {
                        null
                    }
                    val origin = parkedOrigin ?: validPos
                    val seedPoints = buildList {
                        if (parkedOrigin != null) add(parkedOrigin)
                        if (validPos != null && (parkedOrigin == null ||
                                FrequentPlacesEngine.distanceMeters(parkedOrigin.first, parkedOrigin.second, validPos.first, validPos.second) >= MIN_POINT_STEP_M)
                        ) {
                            add(validPos)
                        }
                    }
                    val bearing = if (seedPoints.size >= 2) {
                        val a = seedPoints[seedPoints.size - 2]
                        val b = seedPoints.last()
                        if (FrequentPlacesEngine.distanceMeters(a.first, a.second, b.first, b.second) >= MIN_BEARING_STEP_M) {
                            initialBearingDeg(a.first, a.second, b.first, b.second).roundToInt() % 360
                        } else prev.lastBearingDeg
                    } else prev.lastBearingDeg
                    return prev.copy(
                        active = true,
                        driveStartedAtMs = nowMs,
                        originLat = origin?.first,
                        originLng = origin?.second,
                        points = seedPoints,
                        lastBearingDeg = bearing,
                        stationarySinceMs = 0L,
                    )
                }

                // Continuing an active drive: append point & refresh bearing when car moved >= 15 m.
                if (validPos == null) {
                    return if (prev.stationarySinceMs != 0L) prev.copy(stationarySinceMs = 0L) else prev
                }
                val last = prev.points.lastOrNull()
                if (last == null) {
                    return prev.copy(
                        originLat = prev.originLat ?: validPos.first,
                        originLng = prev.originLng ?: validPos.second,
                        points = listOf(validPos),
                        stationarySinceMs = 0L,
                    )
                }
                val stepM = FrequentPlacesEngine.distanceMeters(last.first, last.second, validPos.first, validPos.second)
                if (stepM < MIN_POINT_STEP_M) {
                    return if (prev.stationarySinceMs != 0L) prev.copy(stationarySinceMs = 0L) else prev
                }
                val nextPoints = (prev.points + validPos).takeLast(MAX_TRAIL_POINTS)
                val nextBearing = if (stepM >= MIN_BEARING_STEP_M) {
                    initialBearingDeg(last.first, last.second, validPos.first, validPos.second).roundToInt() % 360
                } else {
                    prev.lastBearingDeg
                }
                return prev.copy(
                    points = nextPoints,
                    lastBearingDeg = nextBearing,
                    stationarySinceMs = 0L,
                )
            }

            // Not currently flagged as driving: distinguish brief red-light stops from genuine parking.
            if (prev.active) {
                val parkedAfterStart = parkedSinceMs != null && parkedSinceMs > 0L &&
                    prev.driveStartedAtMs > 0L && parkedSinceMs >= prev.driveStartedAtMs - 60_000L
                val stationaryStart = if (prev.stationarySinceMs > 0L) prev.stationarySinceMs else nowMs
                val settledStationary = (nowMs - stationaryStart) >= RED_LIGHT_GRACE_MS
                val genuinelyParked = locked == true || parkedAfterStart || settledStationary
                if (!genuinelyParked) {
                    // Brief stop (e.g., red light): keep trail & origin alive!
                    return prev.copy(stationarySinceMs = stationaryStart)
                }
                return prev.copy(
                    active = false,
                    driveStartedAtMs = 0L,
                    originLat = null,
                    originLng = null,
                    points = emptyList(),
                    lastParkedLat = validPos?.first ?: prev.lastParkedLat,
                    lastParkedLng = validPos?.second ?: prev.lastParkedLng,
                    lastParkedAtMs = parkedSinceMs?.takeIf { it > 0L } ?: nowMs,
                    stationarySinceMs = 0L,
                )
            }

            // Already parked: keep lastParkedLat/Lng updated so the next drive knows where it started!
            if (validPos != null) {
                val movedFar = prev.lastParkedLat == null || prev.lastParkedLng == null ||
                    FrequentPlacesEngine.distanceMeters(prev.lastParkedLat, prev.lastParkedLng, validPos.first, validPos.second) >= 25.0
                if (movedFar || (parkedSinceMs != null && parkedSinceMs > 0L && parkedSinceMs != prev.lastParkedAtMs)) {
                    return prev.copy(
                        lastParkedLat = validPos.first,
                        lastParkedLng = validPos.second,
                        lastParkedAtMs = parkedSinceMs?.takeIf { it > 0L } ?: prev.lastParkedAtMs.takeIf { it > 0L } ?: nowMs,
                    )
                }
            }
            return prev
        }
    }
}

