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
        AaNavHudStore.setLowArrivalListener { arrivalSocPct, remainingMeters, etaDisplay ->
            postLowArrivalNotification(appCtx, arrivalSocPct, remainingMeters, etaDisplay)
        }
        io.aawireless.wirelessaamanipulator.services.MainTaskService.setProjectionEndedListener { btAclStillConnected ->
            if (btAclStillConnected) {
                com.openzeekr.app.carlogs.CarLogsSyncWorker.enqueueBtExitSync(appCtx)
            }
        }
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

    /** Syncs battery capacity, recent average Wh/km, and latest BT/Cloud SoC into `:aa`. */
    fun syncCarParams(context: Context, cloudSocPct: Int? = null, cloudRangeKm: Int? = null) {
        val appCtx = context.applicationContext
        val logsState = CarLogsStore.get(appCtx).current()
        val battKwh = logsState.tariffs.batteryCapacityKwh
        val avgWh = logsState.monthlySummary().avgWhPerKm ?: AaHacksConfig.DEFAULT_WH_PER_KM

        val liveBt = CarBridgeStore.get(appCtx).currentLiveStatus()
        val freshBt = liveBt != null && liveBt.isFresh(maxAgeMs = 300_000L)
        val soc = if (freshBt && liveBt?.soc != null) liveBt.soc else cloudSocPct
        val range = if (freshBt && liveBt?.rangeKm != null) liveBt.rangeKm else cloudRangeKm

        AaNavHudStore.updateVehicleTelemetry(soc, range, battKwh, avgWh)
        appCtx.getSharedPreferences(AaHacksConfig.PREFS, Context.MODE_PRIVATE).edit()
            .putFloat(AaHacksConfig.KEY_BATTERY_KWH, battKwh.toFloat())
            .putInt(AaHacksConfig.KEY_WH_PER_KM, avgWh)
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
