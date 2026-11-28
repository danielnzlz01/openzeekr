package com.openzeekr.app.sentryntfy

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.net.URI

enum class PhotoDownloadMode {
    /** Auto-download only the first <=100 KB snapshot in each incident burst; follow-ups stay on-demand. */
    FIRST_IN_BURST,
    /** Never auto-download photos; show a "Load snapshot" button in notification and gallery. */
    ON_DEMAND_ONLY,
    /** Auto-download first-in-burst on unmetered Wi-Fi; switch to on-demand on cellular data. */
    WIFI_ONLY,
}

@Serializable
data class SentryNtfyEvent(
    val id: String,
    val timeSec: Long,
    val title: String,
    val message: String,
    val attachmentUrl: String? = null,
    val attachmentBytes: Long? = null,
    val localFileName: String? = null,
    val suppressedInBurst: Boolean = false,
) {
    val hasRemotePhoto: Boolean get() = !attachmentUrl.isNullOrBlank()
    val hasLocalPhoto: Boolean get() = !localFileName.isNullOrBlank()
}

data class SentryNtfyConfig(
    val enabled: Boolean = false,
    val serverUrl: String = SentryNtfyStore.DEFAULT_SERVER,
    val topic: String = "",
    val photoMode: PhotoDownloadMode = PhotoDownloadMode.FIRST_IN_BURST,
    /** Suppresses auto-downloading follow-up photos within N minutes of the first photo (1..30). */
    val burstCooldownMin: Int = SentryNtfyStore.DEFAULT_BURST_COOLDOWN_MIN,
    val lastCursorId: String = "",
    val lastAutoPhotoAtSec: Long = 0L,
    val events: List<SentryNtfyEvent> = emptyList(),
    val lastSyncSummary: String = "",
) {
    val isConfigured: Boolean
        get() = SentryNtfyStore.normalizeServer(serverUrl).isNotEmpty() &&
            SentryNtfyStore.isValidTopic(topic)
}

/**
 * Encrypted, isolated store for the `zeekr-shortcut-car` -> `ntfy` Sentry photo bridge.
 * Never logs the secret topic name or full subscription URL.
 */
class SentryNtfyStore private constructor(
    private val prefs: SharedPreferences,
    private val photoDir: File,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _state = MutableStateFlow(read())
    val state: StateFlow<SentryNtfyConfig> = _state.asStateFlow()

    fun current(): SentryNtfyConfig = _state.value

    fun photoFile(fileName: String): File = File(photoDir.apply { mkdirs() }, File(fileName).name)

    @Synchronized
    fun update(transform: (SentryNtfyConfig) -> SentryNtfyConfig): SentryNtfyConfig {
        val next = sanitize(transform(_state.value))
        pruneOrphanPhotos(next.events)
        write(next)
        _state.value = next
        return next
    }

    @Synchronized
    fun markPhotoDownloaded(eventId: String, fileName: String): SentryNtfyEvent? {
        var updatedEvent: SentryNtfyEvent? = null
        update { cur ->
            val mapped = cur.events.map { ev ->
                if (ev.id == eventId) {
                    ev.copy(localFileName = fileName).also { updatedEvent = it }
                } else {
                    ev
                }
            }
            cur.copy(events = mapped)
        }
        return updatedEvent
    }

    @Synchronized
    fun clearEvents() {
        photoDir.listFiles()?.forEach { runCatching { it.delete() } }
        update { it.copy(events = emptyList(), lastAutoPhotoAtSec = 0L, lastSyncSummary = "") }
    }

    private fun pruneOrphanPhotos(keepEvents: List<SentryNtfyEvent>) {
        val keepNames = keepEvents.mapNotNull { it.localFileName }.toSet()
        photoDir.listFiles()?.forEach { f ->
            if (f.name !in keepNames) runCatching { f.delete() }
        }
    }

    private fun read(): SentryNtfyConfig {
        val modeName = prefs.getString(K_PHOTO_MODE, PhotoDownloadMode.FIRST_IN_BURST.name).orEmpty()
        val mode = runCatching { PhotoDownloadMode.valueOf(modeName) }.getOrDefault(PhotoDownloadMode.FIRST_IN_BURST)
        val rawEvents = prefs.getString(K_EVENTS_JSON, "[]").orEmpty()
        val parsedEvents = runCatching { json.decodeFromString<List<SentryNtfyEvent>>(rawEvents) }.getOrDefault(emptyList())
        return sanitize(
            SentryNtfyConfig(
                enabled = prefs.getBoolean(K_ENABLED, false),
                serverUrl = prefs.getString(K_SERVER, DEFAULT_SERVER).orEmpty().ifBlank { DEFAULT_SERVER },
                topic = prefs.getString(K_TOPIC, "").orEmpty(),
                photoMode = mode,
                burstCooldownMin = prefs.getInt(K_BURST_MIN, DEFAULT_BURST_COOLDOWN_MIN),
                lastCursorId = prefs.getString(K_LAST_CURSOR, "").orEmpty(),
                lastAutoPhotoAtSec = prefs.getLong(K_LAST_AUTO_PHOTO_SEC, 0L),
                events = parsedEvents,
                lastSyncSummary = prefs.getString(K_LAST_SUMMARY, "").orEmpty(),
            ),
        )
    }

    private fun write(c: SentryNtfyConfig) {
        prefs.edit()
            .putBoolean(K_ENABLED, c.enabled)
            .putString(K_SERVER, c.serverUrl)
            .putString(K_TOPIC, c.topic)
            .putString(K_PHOTO_MODE, c.photoMode.name)
            .putInt(K_BURST_MIN, c.burstCooldownMin)
            .putString(K_LAST_CURSOR, c.lastCursorId)
            .putLong(K_LAST_AUTO_PHOTO_SEC, c.lastAutoPhotoAtSec)
            .putString(K_EVENTS_JSON, runCatching { json.encodeToString(c.events) }.getOrDefault("[]"))
            .putString(K_LAST_SUMMARY, c.lastSyncSummary)
            .apply()
    }

    companion object {
        const val DEFAULT_SERVER = "https://ntfy.sh"
        const val MIN_BURST_COOLDOWN_MIN = 1
        const val MAX_BURST_COOLDOWN_MIN = 30
        const val DEFAULT_BURST_COOLDOWN_MIN = 10
        const val MAX_EVENTS = 20

        private const val PREFS_NAME = "openzeekr_sentry_ntfy.enc"
        private const val FALLBACK_PREFS_NAME = "openzeekr_sentry_ntfy.fallback"
        private const val PHOTO_DIR_NAME = "sentry_ntfy_photos"

        private const val K_ENABLED = "enabled"
        private const val K_SERVER = "server_url"
        private const val K_TOPIC = "topic"
        private const val K_PHOTO_MODE = "photo_mode"
        private const val K_BURST_MIN = "burst_cooldown_min"
        private const val K_LAST_CURSOR = "last_cursor_id"
        private const val K_LAST_AUTO_PHOTO_SEC = "last_auto_photo_sec"
        private const val K_EVENTS_JSON = "events_json"
        private const val K_LAST_SUMMARY = "last_sync_summary"

        private val TOPIC_REGEX = Regex("^[A-Za-z0-9_-]{3,128}$")

        @Volatile private var INSTANCE: SentryNtfyStore? = null

        fun get(context: Context): SentryNtfyStore =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: run {
                    val appCtx = context.applicationContext
                    val prefs = runCatching {
                        val mk = MasterKey.Builder(appCtx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
                        EncryptedSharedPreferences.create(
                            appCtx,
                            PREFS_NAME,
                            mk,
                            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                        )
                    }.getOrElse {
                        appCtx.getSharedPreferences(FALLBACK_PREFS_NAME, Context.MODE_PRIVATE)
                    }
                    SentryNtfyStore(prefs, File(appCtx.filesDir, PHOTO_DIR_NAME)).also { INSTANCE = it }
                }
            }

        internal fun sanitize(c: SentryNtfyConfig): SentryNtfyConfig {
            val normServer = normalizeServer(c.serverUrl).ifEmpty { DEFAULT_SERVER }
            return c.copy(
                serverUrl = normServer,
                topic = c.topic.trim(),
                burstCooldownMin = c.burstCooldownMin.coerceIn(MIN_BURST_COOLDOWN_MIN, MAX_BURST_COOLDOWN_MIN),
                events = c.events.sortedByDescending { it.timeSec }.distinctBy { it.id }.take(MAX_EVENTS),
            )
        }

        /** Accepts `https://host[:port]` or bare `host`; rejects plaintext `http://`. */
        fun normalizeServer(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return DEFAULT_SERVER
            if (trimmed.startsWith("http://", ignoreCase = true)) return ""
            val candidate = if (trimmed.contains("://")) trimmed else "https://$trimmed"
            val uri = runCatching { URI(candidate) }.getOrNull() ?: return ""
            if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) return ""
            val portPart = if (uri.port > 0 && uri.port != 443) ":${uri.port}" else ""
            val pathPart = uri.path?.trimEnd('/').orEmpty()
            return "https://${uri.host}$portPart$pathPart"
        }

        fun isValidTopic(topic: String): Boolean = TOPIC_REGEX.matches(topic.trim())

        /**
         * Parses a pasted `ntfy://host/topic?display=...`, `https://host/topic`, or plain `topic`
         * from `zeekr-shortcut-car`, returning `(normalizedServerUrl, topic)`.
         */
        fun parseTopicOrLink(currentServer: String, rawInput: String): Pair<String, String> {
            val s = rawInput.trim()
            if (s.startsWith("ntfy://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true)) {
                val httpsEquiv = if (s.startsWith("ntfy://", ignoreCase = true)) {
                    "https://" + s.substring("ntfy://".length)
                } else {
                    s
                }
                val uri = runCatching { URI(httpsEquiv) }.getOrNull()
                val segs = uri?.path?.split('/')?.filter { it.isNotBlank() }.orEmpty()
                if (uri != null && !uri.host.isNullOrBlank() && segs.isNotEmpty()) {
                    val topic = segs.last()
                    val prefixPath = segs.dropLast(1).joinToString("/").let { if (it.isEmpty()) "" else "/$it" }
                    val portPart = if (uri.port > 0 && uri.port != 443) ":${uri.port}" else ""
                    val server = normalizeServer("https://${uri.host}$portPart$prefixPath").ifEmpty { currentServer }
                    return server to topic
                }
            }
            return normalizeServer(currentServer).ifEmpty { DEFAULT_SERVER } to s
        }

        /**
         * Pure data-budget policy: decides whether an incoming alert's JPEG attachment should be
         * auto-downloaded right away or kept as a zero-byte on-demand button.
         */
        fun shouldAutoDownloadPhoto(
            mode: PhotoDownloadMode,
            hasAttachment: Boolean,
            eventTimeSec: Long,
            lastAutoPhotoAtSec: Long,
            burstCooldownMin: Int,
            isUnmeteredWifi: Boolean,
        ): Boolean {
            if (!hasAttachment) return false
            return when (mode) {
                PhotoDownloadMode.ON_DEMAND_ONLY -> false
                PhotoDownloadMode.WIFI_ONLY -> {
                    if (!isUnmeteredWifi) false
                    else !isInsideBurstWindow(eventTimeSec, lastAutoPhotoAtSec, burstCooldownMin)
                }
                PhotoDownloadMode.FIRST_IN_BURST -> {
                    !isInsideBurstWindow(eventTimeSec, lastAutoPhotoAtSec, burstCooldownMin)
                }
            }
        }

        fun isInsideBurstWindow(
            eventTimeSec: Long,
            lastAutoPhotoAtSec: Long,
            burstCooldownMin: Int,
        ): Boolean {
            if (lastAutoPhotoAtSec <= 0L) return false
            val cooldownSec = burstCooldownMin.coerceIn(MIN_BURST_COOLDOWN_MIN, MAX_BURST_COOLDOWN_MIN) * 60L
            val delta = eventTimeSec - lastAutoPhotoAtSec
            return delta in 0 until cooldownSec
        }

        fun isUnmeteredWifi(context: Context): Boolean {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }
    }
}
