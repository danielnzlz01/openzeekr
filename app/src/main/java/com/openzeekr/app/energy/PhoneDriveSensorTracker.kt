package com.openzeekr.app.energy

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.openzeekr.app.carlogs.TripLogEntry
import com.openzeekr.app.util.Logx
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Compact phone-sensor telemetry summary captured ONLY while actively connected to the car over
 * Bluetooth / Android Auto (barometer elevation + linear acceleration driving aggressiveness).
 */
data class PhoneDriveSensorWindow(
    val startSec: Long,
    val endSec: Long,
    val baroGainM: Int?,
    val baroLossM: Int?,
    val accelRmsMs2: Double?,
    val hardAccelCount: Int?,
)

/**
 * Ultra-low-power drive-only phone sensor recorder (Samsung Galaxy Z Fold barometer + linear
 * accelerometer) that dramatically improves EV energy model accuracy:
 *  - **Barometer (`TYPE_PRESSURE`)**: ~0.2 m relative altitude resolution vs ±20 m GPS vertical
 *    jitter, giving laser-accurate hill climb & regen descent measurements.
 *  - **Linear Acceleration (`TYPE_LINEAR_ACCELERATION`)**: captures real stop-and-go jerk and
 *    spirited launches (`accelRmsMs2` + `hardAccelCount`) independent of head-unit polling rate.
 *
 * Registered ONLY while car Bluetooth is connected (`BtAutoSentryReceiver`) and unregistered
 * immediately on disconnect/park so idle battery impact is zero.
 */
object PhoneDriveSensorTracker {

    private const val PREFS = "oz_phone_drive_sensors_v1"
    private const val K_WINDOWS = "windows_json"
    private const val MAX_WINDOWS = 40
    private const val MIN_WINDOW_SEC = 45L
    const val BARO_DEADBAND_M = 2.0
    const val HARD_ACCEL_THRESHOLD_MS2 = 2.4

    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private var active = false
    private var sensorManager: SensorManager? = null
    private var appCtx: Context? = null
    private var sessionStartSec = 0L
    private var accumulator = Accumulator()

    /** Pure, unit-testable barometer & linear-acceleration accumulator. */
    class Accumulator {
        private var anchorAltM: Double? = null
        private var baroGainM = 0.0
        private var baroLossM = 0.0
        private var baroSamples = 0

        private var accelSqSum = 0.0
        private var accelSamples = 0
        private var hardAccelCount = 0
        private var lastHardEventMs = 0L

        fun onPressureHpa(pressureHpa: Float) {
            if (!pressureHpa.isFinite() || pressureHpa < 500f || pressureHpa > 1100f) return
            val altM = pressureHpaToAltitudeM(pressureHpa.toDouble())
            baroSamples++
            val prev = anchorAltM
            if (prev == null) {
                anchorAltM = altM
                return
            }
            val diff = altM - prev
            if (diff >= BARO_DEADBAND_M) {
                baroGainM += diff
                anchorAltM = altM
            } else if (diff <= -BARO_DEADBAND_M) {
                baroLossM += -diff
                anchorAltM = altM
            }
        }

        fun onLinearAccel(ax: Float, ay: Float, az: Float, nowMs: Long) {
            if (!ax.isFinite() || !ay.isFinite() || !az.isFinite()) return
            val magSq = (ax * ax + ay * ay + az * az).toDouble()
            // Ignore wild phone handling bumps (> 18 m/s^2 = dropping/grabbing phone)
            if (magSq > 324.0) return
            accelSqSum += magSq
            accelSamples++
            if (magSq >= HARD_ACCEL_THRESHOLD_MS2 * HARD_ACCEL_THRESHOLD_MS2) {
                if (nowMs - lastHardEventMs >= 3_000L) {
                    hardAccelCount++
                    lastHardEventMs = nowMs
                }
            }
        }

        fun buildWindow(startSec: Long, endSec: Long): PhoneDriveSensorWindow? {
            if (endSec - startSec < MIN_WINDOW_SEC) return null
            if (baroSamples < 5 && accelSamples < 10) return null
            val gain = if (baroSamples >= 5) baroGainM.roundToInt() else null
            val loss = if (baroSamples >= 5) baroLossM.roundToInt() else null
            val rms = if (accelSamples >= 10) {
                val r = sqrt(accelSqSum / accelSamples)
                (r * 100.0).roundToInt() / 100.0
            } else {
                null
            }
            val hard = if (accelSamples >= 10) hardAccelCount else null
            return PhoneDriveSensorWindow(
                startSec = startSec,
                endSec = endSec,
                baroGainM = gain,
                baroLossM = loss,
                accelRmsMs2 = rms,
                hardAccelCount = hard,
            )
        }
    }

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            if (event == null) return
            synchronized(lock) {
                if (!active) return
                when (event.sensor.type) {
                    Sensor.TYPE_PRESSURE -> {
                        if (event.values.isNotEmpty()) {
                            accumulator.onPressureHpa(event.values[0])
                        }
                    }
                    Sensor.TYPE_LINEAR_ACCELERATION -> {
                        if (event.values.size >= 3) {
                            accumulator.onLinearAccel(
                                event.values[0],
                                event.values[1],
                                event.values[2],
                                System.currentTimeMillis(),
                            )
                        }
                    }
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    fun startDriveCapture(context: Context) {
        val ctx = context.applicationContext
        synchronized(lock) {
            if (active) return
            val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
            val baro = sm.getDefaultSensor(Sensor.TYPE_PRESSURE)
            val accel = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
            if (baro == null && accel == null) return

            appCtx = ctx
            sensorManager = sm
            sessionStartSec = System.currentTimeMillis() / 1000L
            accumulator = Accumulator()
            active = true

            runCatching {
                baro?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_NORMAL) }
                accel?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_NORMAL) }
            }.onFailure { err ->
                Logx.w("energy", "PhoneDriveSensorTracker register failed: ${err.message}")
                active = false
            }
        }
    }

    fun stopDriveCapture(context: Context? = null) {
        val window: PhoneDriveSensorWindow?
        val ctx: Context?
        synchronized(lock) {
            if (!active) return
            active = false
            ctx = context?.applicationContext ?: appCtx
            runCatching { sensorManager?.unregisterListener(listener) }
            sensorManager = null
            val endSec = System.currentTimeMillis() / 1000L
            window = accumulator.buildWindow(sessionStartSec, endSec)
            accumulator = Accumulator()
        }
        if (ctx != null && window != null) {
            appendWindow(ctx, window)
            Logx.d(
                "energy",
                "Saved phone sensor window (${window.endSec - window.startSec}s): " +
                    "baro +${window.baroGainM}/-${window.baroLossM}m rms=${window.accelRmsMs2}",
            )
        }
    }

    /** Standard barometric hypsometric formula (ISA sea-level ref 1013.25 hPa; relative deltas cancel P0). */
    fun pressureHpaToAltitudeM(pressureHpa: Double): Double =
        44330.0 * (1.0 - (pressureHpa / 1013.25).pow(1.0 / 5.255))

    /**
     * Fuses overlapping phone-sensor windows into synced [TripLogEntry] items (scaling barometric
     * climb/descent proportionally when a single phone BT session spanned multiple car trips).
     */
    fun fuseIntoTrips(
        trips: List<TripLogEntry>,
        windows: List<PhoneDriveSensorWindow>,
    ): List<TripLogEntry> {
        if (trips.isEmpty() || windows.isEmpty()) return trips
        return trips.map { t ->
            if (t.phoneBaroGainM != null && t.phoneAccelRms != null) return@map t
            val tripDur = (t.endSec - t.startSec).coerceAtLeast(30L)
            var bestWin: PhoneDriveSensorWindow? = null
            var bestOverlap = 0L
            for (w in windows) {
                val overlapStart = maxOf(t.startSec - 45L, w.startSec)
                val overlapEnd = minOf(t.endSec + 45L, w.endSec)
                val overlap = (overlapEnd - overlapStart).coerceAtLeast(0L)
                if (overlap > bestOverlap) {
                    bestOverlap = overlap
                    bestWin = w
                }
            }
            val w = bestWin ?: return@map t
            if (bestOverlap < (tripDur * 0.45).toLong()) return@map t
            val winDur = (w.endSec - w.startSec).coerceAtLeast(30L)
            val ratio = (tripDur.toDouble() / winDur.toDouble()).coerceIn(0.15, 1.0)
            t.copy(
                phoneBaroGainM = t.phoneBaroGainM ?: w.baroGainM?.let { (it * ratio).roundToInt() },
                phoneBaroLossM = t.phoneBaroLossM ?: w.baroLossM?.let { (it * ratio).roundToInt() },
                phoneAccelRms = t.phoneAccelRms ?: w.accelRmsMs2,
                phoneHardAccelCount = t.phoneHardAccelCount ?: w.hardAccelCount?.let { (it * ratio).roundToInt() },
            )
        }
    }

    fun loadWindows(context: Context): List<PhoneDriveSensorWindow> {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(K_WINDOWS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = json.parseToJsonElement(raw).jsonArray
            arr.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val s = (o["s"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
                val e = (o["e"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
                PhoneDriveSensorWindow(
                    startSec = s,
                    endSec = e,
                    baroGainM = (o["bg"] as? JsonPrimitive)?.intOrNull,
                    baroLossM = (o["bl"] as? JsonPrimitive)?.intOrNull,
                    accelRmsMs2 = (o["rms"] as? JsonPrimitive)?.doubleOrNull,
                    hardAccelCount = (o["ha"] as? JsonPrimitive)?.intOrNull,
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun appendWindow(context: Context, w: PhoneDriveSensorWindow) {
        val existing = loadWindows(context).toMutableList()
        existing.add(w)
        val trimmed = existing.takeLast(MAX_WINDOWS)
        val encoded = buildJsonArray {
            trimmed.forEach { item ->
                add(
                    buildJsonObject {
                        put("s", item.startSec)
                        put("e", item.endSec)
                        item.baroGainM?.let { put("bg", it) }
                        item.baroLossM?.let { put("bl", it) }
                        item.accelRmsMs2?.let { put("rms", it) }
                        item.hardAccelCount?.let { put("ha", it) }
                    },
                )
            }
        }.toString()
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(K_WINDOWS, encoded)
            .apply()
    }
}
