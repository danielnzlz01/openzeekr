package com.openzeekr.app.aahacks

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.openzeekr.app.R
import com.openzeekr.app.carbridge.CarBridgeStore
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.carlogs.CarLogsStore
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.CarNotifier
import com.openzeekr.app.util.Logx
import io.aawireless.wirelessaamanipulator.hud.AaHacksConfig
import io.aawireless.wirelessaamanipulator.hud.AaNavHudStore
import io.aawireless.wirelessaamanipulator.hud.CarLocationStore
import io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class MarkedCameraEntry(
    val lat: Double,
    val lon: Double,
    val type: String, // "fixed_speed" or "redlight"
    val maxspeed: Int,
    val timestampSec: Long,
    val notes: String = "",
) {
    /** Exact row schema matching `danielnzlz01/mexico-open-streetcameras/data/manual_mx.csv`. */
    fun toManualMxCsvRow(): String {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(timestampSec * 1000L))
        val cleanNote = notes.replace(",", " ").replace("\n", " ").trim()
        val noteVal = if (cleanNote.isBlank()) "Marked in OpenZeekr $date" else cleanNote
        return String.format(
            Locale.US,
            "%.6f,%.6f,%s,%d,,1,openzeekr,%s",
            lat,
            lon,
            type,
            maxspeed,
            noteVal,
        )
    }
}

/**
 * Connects OpenZeekr's live vehicle telemetry (BT ECARX + Zeekr Cloud + CarLogsStore) to the
 * `:aa` module's [AaNavHudStore], raises low-arrival-battery heads-up alerts with a 1-tap Waze
 * EV charger search action, syncs the derived Windshield AR-HUD auth token, and logs spotted
 * cameras in `mexico-open-streetcameras` CSV format.
 */
object AaHacksBridge {

    private const val LOW_ARRIVAL_NOTIF_ID = 43_120
    private const val MANUAL_CSV_FILE = "manual_mx_cameras.csv"
    private const val MANUAL_CSV_HEADER = "lat,lon,type,maxspeed,direction,active,source,notes"

    fun init(context: Context) {
        val appCtx = context.applicationContext
        syncCarParams(appCtx)
        syncWindshieldAuthToken(appCtx)
        AaNavHudStore.setArrivalSocPredictor { curSoc, remMeters, ttaSec, destName, mode, ambientC, battKwh, _, _ ->
            predictLiveWazeArrival(appCtx, curSoc, remMeters, ttaSec, destName, mode, ambientC, battKwh)
        }
        AaNavHudStore.setLowArrivalListener { arrivalSocPct, remainingMeters, etaDisplay ->
            postLowArrivalNotification(appCtx, arrivalSocPct, remainingMeters, etaDisplay)
        }
        io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer.setCarStatusListener { msg ->
            val trimmed = msg.trim()
            when {
                trimmed == "auto_sentry=standby" ->
                    CarBridgeStore.get(appCtx).recordOfflineAutoSentryHint(CarBridgeStore.HINT_SENTRY_STANDBY)
                trimmed == "auto_sentry=manual_off" ->
                    CarBridgeStore.get(appCtx).recordOfflineAutoSentryHint(CarBridgeStore.HINT_SENTRY_MANUAL_OFF)
                trimmed == "auto_sentry=trusted_skip" ->
                    CarBridgeStore.get(appCtx).recordOfflineAutoSentryHint(CarBridgeStore.HINT_SENTRY_TRUSTED_SKIP)
                trimmed.startsWith("park_photo_ready=") ->
                    com.openzeekr.app.carlogs.CarLogsSyncWorker.enqueueBtParkPhotoPull(appCtx)
            }
        }
        io.aawireless.wirelessaamanipulator.services.MainTaskService.setProjectionEndedListener { btAclStillConnected ->
            if (btAclStillConnected) {
                com.openzeekr.app.carlogs.CarLogsSyncWorker.enqueueBtExitSync(appCtx)
            }
        }
    }

    private fun predictLiveWazeArrival(
        context: Context,
        currentSocPct: Int,
        remainingMeters: Int,
        ttaSec: Long,
        destinationName: String,
        driveMode: String,
        ambientTempC: Double,
        batteryCapacityKwh: Double,
    ): AaNavHudStore.Prediction? {
        if (currentSocPct !in 0..100 || remainingMeters <= 0) return null
        val logsState = CarLogsStore.get(context).current()
        val model = com.openzeekr.app.energy.PersonalEnergyModel.fit(logsState)
        val trustedZones = runCatching {
            com.openzeekr.app.config.ConfigStore.get(context).config.value.sentryExclusionZones
        }.getOrDefault(emptyList())
        val customLabels = com.openzeekr.app.energy.FrequentPlacesEngine.loadCustomLabels(context)
        val spotOverrides = com.openzeekr.app.energy.FrequentPlacesEngine.loadSpotOverrides(context)
        val (places, routes) = com.openzeekr.app.energy.FrequentPlacesEngine.analyze(
            logsState.trips, trustedZones, batteryCapacityKwh, customLabels, spotOverrides,
        )
        val originLat = if (CarLocationStore.hasFix()) CarLocationStore.getLatitude() else null
        val originLon = if (CarLocationStore.hasFix()) CarLocationStore.getLongitude() else null
        val matchedRoute = com.openzeekr.app.energy.FrequentPlacesEngine.matchActiveNavRoute(
            routes, places, originLat, originLon, destinationName,
        )
        val remKm = remainingMeters / 1000.0
        // Scale matched route elevation/energy proportionally to remaining fraction of the route
        val routeFrac = if (matchedRoute != null && matchedRoute.avgDistKm > 0.5) {
            (remKm / matchedRoute.avgDistKm).coerceIn(0.1, 1.3)
        } else {
            1.0
        }
        val liveBt = CarBridgeStore.get(context).currentLiveStatus()
        val freshBt = liveBt != null && liveBt.isFresh(maxAgeMs = 15 * 60_000L)
        val liveHvacOn = if (freshBt && liveBt?.hvacOn != null) liveBt.hvacOn else model.usualSettings.hvacOn
        val liveHvacSetC = if (freshBt && liveBt?.hvacDrvC != null && liveBt.hvacDrvC in 14.0..32.0) {
            liveBt.hvacDrvC
        } else {
            model.usualSettings.hvacSetTempC
        }
        val liveModeFallback = if (freshBt) {
            when (liveBt?.driveMode) {
                0x22010101 -> "comfort"
                0x22010102 -> "standard"
                0x22010103 -> "sport"
                0x22010109 -> "snow"
                else -> ""
            }
        } else {
            ""
        }
        val pred = model.predictTrip(
            com.openzeekr.app.energy.TripQuery(
                distKm = remKm,
                durationSec = ttaSec.coerceAtLeast(0L),
                elevGainM = (matchedRoute?.avgElevGainM ?: 0.0) * routeFrac,
                elevLossM = (matchedRoute?.avgElevLossM ?: 0.0) * routeFrac,
                ambientTempC = ambientTempC,
                hvacOn = liveHvacOn,
                hvacSetTempC = liveHvacSetC,
                driveMode = driveMode.ifBlank { liveModeFallback.ifBlank { model.usualSettings.driveMode } },
                batteryCapacityKwh = batteryCapacityKwh,
                currentSocPct = currentSocPct,
                historicalRouteKwh = matchedRoute?.avgKwh?.let { it * routeFrac },
                historicalRouteSamples = matchedRoute?.tripCount ?: 0,
            ),
        )
        val arr = pred.arrivalSocPct ?: return null
        val trafficTag = when (pred.trafficRegime) {
            com.openzeekr.app.energy.TrafficRegime.HEAVY_TRAFFIC -> "Heavy traffic"
            com.openzeekr.app.energy.TrafficRegime.CITY -> "City"
            com.openzeekr.app.energy.TrafficRegime.ARTERIAL -> "Mixed"
            com.openzeekr.app.energy.TrafficRegime.HIGHWAY -> "Highway"
        }
        return AaNavHudStore.Prediction(arr, pred.effectiveWhPerKm, trafficTag, pred.usedRouteMemory)
    }

    /**
     * Derives the non-reversible 128-bit SHA-256 auth token from the paired `ntfy` topic and
     * mirrors ONLY the derived hash into `:aa`'s [WindshieldHudConfig] (never stores raw topic).
     */
    fun syncWindshieldAuthToken(context: Context): Boolean {
        val appCtx = context.applicationContext
        val topic = runCatching { SentryNtfyStore.get(appCtx).current().topic.trim() }.getOrDefault("")
        val token = if (topic.isNotEmpty()) CarBtBridgeClient.computeAuthToken(topic) else ""
        WindshieldHudConfig.setAuthToken(appCtx, token)
        return token.isNotEmpty()
    }

    /** Syncs battery capacity, calibrated personal Wh/km, and latest BT/Cloud SoC & context into `:aa`. */
    fun syncCarParams(context: Context, cloudSocPct: Int? = null, cloudRangeKm: Int? = null) {
        val appCtx = context.applicationContext
        val logsState = CarLogsStore.get(appCtx).current()
        val battKwh = logsState.tariffs.batteryCapacityKwh
        val model = com.openzeekr.app.energy.PersonalEnergyModel.fit(logsState)
        val calibratedWh = model.predictRealisticRange(
            currentSocPct = 50,
            batteryCapacityKwh = battKwh,
        ).mixedWhPerKm.takeIf { it in 100..400 }
            ?: logsState.monthlySummary().avgWhPerKm
            ?: AaHacksConfig.DEFAULT_WH_PER_KM

        val liveBt = CarBridgeStore.get(appCtx).currentLiveStatus()
        val freshBt = liveBt != null && liveBt.isFresh(maxAgeMs = 300_000L)
        val soc = if (freshBt && liveBt?.soc != null) liveBt.soc else cloudSocPct
        val range = if (freshBt && liveBt?.rangeKm != null) liveBt.rangeKm else cloudRangeKm

        AaNavHudStore.updateVehicleTelemetry(soc, range, battKwh, calibratedWh)
        val modeStr = when (liveBt?.driveMode) {
            0x22010101 -> "comfort"
            0x22010102 -> "standard"
            0x22010103 -> "sport"
            0x22010109 -> "snow"
            else -> null
        }
        AaNavHudStore.updateVehicleContext(modeStr, liveBt?.outC)
        appCtx.getSharedPreferences(AaHacksConfig.PREFS, Context.MODE_PRIVATE).edit()
            .putFloat(AaHacksConfig.KEY_BATTERY_KWH, battKwh.toFloat())
            .putInt(AaHacksConfig.KEY_WH_PER_KM, calibratedWh)
            .apply()
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun postLowArrivalNotification(
        context: Context,
        arrivalSocPct: Int,
        remainingMeters: Int,
        etaDisplay: String,
    ) {
        runCatching {
            val km = String.format(Locale.US, "%.1f km", remainingMeters / 1000.0)
            val title = context.getString(R.string.aa_low_arrival_notif_title, arrivalSocPct)
            val body = if (etaDisplay.isNotBlank()) {
                context.getString(R.string.aa_low_arrival_notif_body_eta, km, etaDisplay)
            } else {
                context.getString(R.string.aa_low_arrival_notif_body, km)
            }
            val wazeIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://waze.com/ul?q=EV%20charger")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pi = PendingIntent.getActivity(
                context,
                LOW_ARRIVAL_NOTIF_ID,
                wazeIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            CarNotifier.ensureChannels(context)
            val notif = androidx.core.app.NotificationCompat.Builder(context, CarNotificationCategory.CHARGING.channelId)
                .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            androidx.core.app.NotificationManagerCompat.from(context).notify(LOW_ARRIVAL_NOTIF_ID, notif)
        }.onFailure { err ->
            Logx.w("aahacks", "Low arrival notification failed: ${err.message}")
        }
    }

    /** Appends a new camera mark using the live AA/car GPS fix into `manual_mx_cameras.csv`. */
    fun markCurrentCamera(
        context: Context,
        type: String,
        maxspeed: Int,
    ): MarkedCameraEntry? {
        if (!CarLocationStore.hasFix()) return null
        val entry = MarkedCameraEntry(
            lat = CarLocationStore.getLatitude(),
            lon = CarLocationStore.getLongitude(),
            type = if (type == "redlight") "redlight" else "fixed_speed",
            maxspeed = maxspeed.coerceIn(20, 140),
            timestampSec = System.currentTimeMillis() / 1000L,
        )
        val file = File(context.applicationContext.filesDir, MANUAL_CSV_FILE)
        val needsHeader = !file.exists() || file.length() == 0L
        file.appendText(
            buildString {
                if (needsHeader) appendLine(MANUAL_CSV_HEADER)
                appendLine(entry.toManualMxCsvRow())
            },
        )
        return entry
    }

    fun countMarkedCameras(context: Context): Int {
        val file = File(context.applicationContext.filesDir, MANUAL_CSV_FILE)
        if (!file.exists()) return 0
        return runCatching {
            file.readLines().count { it.isNotBlank() && !it.startsWith("lat,") }
        }.getOrDefault(0)
    }

    fun readMarkedCamerasCsv(context: Context): String {
        val file = File(context.applicationContext.filesDir, MANUAL_CSV_FILE)
        return if (file.exists()) runCatching { file.readText() }.getOrDefault("") else ""
    }

    fun clearMarkedCameras(context: Context) {
        val file = File(context.applicationContext.filesDir, MANUAL_CSV_FILE)
        runCatching { if (file.exists()) file.delete() }
    }
}
