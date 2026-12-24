package com.openzeekr.app.carbridge

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.openzeekr.app.R
import com.openzeekr.app.carlogs.CarLogsSyncWorker
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.util.Logx
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, silent `connectedDevice` Foreground Service active ONLY while connected to the
 * car's Classic Bluetooth ACL link. Connects to `zeekr-shortcut-car`'s dedicated
 * [CarBtBridgeClient.EVENT_STREAM_UUID] RFCOMM push channel so the car can notify OpenZeekr the
 * instant a `HIGH`-quality 4-cam parking spot photo is captured on `D -> P` — working 100% offline
 * in underground garages even when Android Auto / HUD is not running.
 *
 * Automatically stops immediately on `ACTION_ACL_DISCONNECTED` (or when the car ACL link is no
 * longer active), costing zero idle battery outside the car.
 */
class CarBtEventService : Service() {

    private val running = AtomicBoolean(false)
    @Volatile
    private var latestStartId: Int = 0
    @Volatile
    private var activeSocket: BluetoothSocket? = null
    @Volatile
    private var workerThread: Thread? = null
    @Volatile
    private var lastDriveDepartedHandledMs: Long = 0L
    private val connectWatchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "CarBtEventWatchdog").apply { isDaemon = true }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (intent?.action == ACTION_STOP) {
            running.set(false)
            runCatching { activeSocket?.close() }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val startedFg = runCatching {
            val notif = buildSilentNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        }.getOrDefault(false)
        if (!startedFg) {
            Logx.d("carbridge", "CarBtEventService: startForeground blocked by OS -> stopping")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (running.compareAndSet(false, true)) {
            val t = Thread({ runEventLoop() }, "CarBtEventLoop").apply { isDaemon = true }
            workerThread = t
            t.start()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        runCatching { activeSocket?.close() }
        activeSocket = null
        workerThread?.interrupt()
        workerThread = null
        runCatching { connectWatchdog.shutdownNow() }
        super.onDestroy()
    }

    @SuppressLint("MissingPermission")
    private fun runEventLoop() {
        var backoffMs = 4_000L
        var consecutiveConnectFailures = 0
        while (running.get() && !Thread.currentThread().isInterrupted) {
            val ntfy = SentryNtfyStore.get(applicationContext).current()
            val auth = if (ntfy.isConfigured) CarBtBridgeClient.computeAuthToken(ntfy.topic) else ""
            val device = CarBtBridgeClient.findConnectedCarDevice(applicationContext)
            if (auth.isEmpty() || device == null) {
                Logx.d("carbridge", "CarBtEventService: car BT disconnected or unconfigured -> stopping")
                break
            }

            var socket: BluetoothSocket? = null
            var connected = false
            try {
                val s = device.createRfcommSocketToServiceRecord(CarBtBridgeClient.EVENT_STREAM_UUID)
                socket = s
                activeSocket = s
                val guard = connectWatchdog.schedule(
                    { runCatching { s.close() } },
                    CONNECT_TIMEOUT_MS,
                    java.util.concurrent.TimeUnit.MILLISECONDS,
                )
                try {
                    s.connect()
                } finally {
                    guard.cancel(false)
                }
                connected = true
                consecutiveConnectFailures = 0

                val handshake = buildJsonObject {
                    put("cmd", "event_stream")
                    put("auth", auth)
                    put("ts", System.currentTimeMillis() / 1000L)
                }.toString()
                CarBtBridgeClient.writeFrame(s.outputStream, handshake)

                backoffMs = 4_000L
                val reader = BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8))
                while (running.get() && !Thread.currentThread().isInterrupted) {
                    val line = reader.readLine() ?: break
                    val event = parseEventLine(line) ?: continue
                    when (event.name) {
                        "park_photo_ready" -> {
                            Logx.d("carbridge", "CarBtEventService: received park_photo_ready (ts=${event.tsSec}) -> pulling HIGH photo over BT")
                            CarLogsSyncWorker.enqueueBtParkPhotoPull(applicationContext)
                        }
                        "drive_departed" -> {
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastDriveDepartedHandledMs >= DRIVE_DEPARTED_DEBOUNCE_MS) {
                                lastDriveDepartedHandledMs = nowMs
                                Logx.d("carbridge", "CarBtEventService: received drive_departed (ts=${event.tsSec}) -> running immediate sunshade sky check")
                                com.openzeekr.app.autosunshade.AutoSunshadeWorker.enqueueDrivingDepartureCheck(applicationContext)
                            }
                        }
                        "voice_trigger" -> {
                            Logx.d("carbridge", "CarBtEventService: received voice_trigger (ts=${event.tsSec}) -> launching Jarvis")
                            com.openzeekr.app.voice.VoiceTriggerActivity.launch(applicationContext)
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!running.get() || Thread.currentThread().isInterrupted) break
                if (!connected) {
                    consecutiveConnectFailures++
                    if (consecutiveConnectFailures >= MAX_CONSECUTIVE_CONNECT_FAILURES) {
                        Logx.d("carbridge", "CarBtEventService: car event channel unreachable after $consecutiveConnectFailures attempts -> stopping")
                        break
                    }
                }
                Logx.d("carbridge", "CarBtEventService stream closed (${t.javaClass.simpleName}) -> retry in ${backoffMs}ms")
            } finally {
                if (activeSocket === socket) activeSocket = null
                runCatching { socket?.close() }
            }

            if (!running.get() || !CarBtBridgeClient.isCarBtLinkActive(applicationContext)) {
                break
            }
            try {
                Thread.sleep(backoffMs)
            } catch (_: InterruptedException) {
                break
            }
            backoffMs = (backoffMs * 2L).coerceAtMost(30_000L)
        }
        running.set(false)
        stopSelf(latestStartId)
    }

    private fun buildSilentNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.car_bt_event_channel_name),
                    NotificationManager.IMPORTANCE_MIN,
                ).apply {
                    description = getString(R.string.car_bt_event_channel_desc)
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(getString(R.string.car_bt_event_notif_title))
            .setContentText(getString(R.string.car_bt_event_notif_body))
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }

    internal data class CarBtEvent(
        val name: String,
        val tsSec: Long,
    )

    companion object {
        private const val ACTION_START = "com.openzeekr.app.carbridge.EVENT_START"
        private const val ACTION_STOP = "com.openzeekr.app.carbridge.EVENT_STOP"
        private const val CHANNEL_ID = "oz_car_bt_bridge_v1"
        private const val NOTIF_ID = 43_218
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val MAX_CONSECUTIVE_CONNECT_FAILURES = 6
        private const val DRIVE_DEPARTED_DEBOUNCE_MS = 60_000L
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        internal fun parseEventLine(line: String): CarBtEvent? {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
            val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
            val name = (obj["event"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (name.isEmpty()) return null
            val tsSec = (obj["tsSec"] as? JsonPrimitive)?.longOrNull ?: 0L
            return CarBtEvent(name = name, tsSec = tsSec)
        }

        fun startIfConfigured(context: Context) {
            val appCtx = context.applicationContext
            if (!SentryNtfyStore.get(appCtx).current().isConfigured) return
            val intent = Intent(appCtx, CarBtEventService::class.java).setAction(ACTION_START)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
            }.onFailure { err ->
                // Android 12+ background FGS restriction fallback: AA/HUD push + BT exit + ntfy still cover park photos.
                Logx.d("carbridge", "CarBtEventService start skipped (${err.javaClass.simpleName})")
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                appCtx.stopService(Intent(appCtx, CarBtEventService::class.java).setAction(ACTION_STOP))
            }
        }
    }
}
