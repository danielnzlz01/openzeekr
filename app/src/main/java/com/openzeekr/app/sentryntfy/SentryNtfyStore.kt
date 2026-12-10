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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.net.URI
import java.time.LocalDate
import java.util.Locale

enum class PhotoDownloadMode {
    /** Always auto-download every alert photo up to the configurable daily MB cap (Plan v3 default). */
    ALWAYS_WITHIN_CAP,
    /** Legacy compatibility alias mapped to [ALWAYS_WITHIN_CAP]. */
    FIRST_IN_BURST,
    /** Never auto-download photos; show a "Load snapshot" button in notification and gallery. */
    ON_DEMAND_ONLY,
    /** Auto-download on unmetered Wi-Fi (within daily cap); switch to on-demand on cellular data. */
    WIFI_ONLY,
}

enum class SnapshotView(val wire: String) {
    ALL("all"),
    FRONT("front"),
    REAR("rear"),
    LEFT("left"),
    RIGHT("right"),
    ;

    companion object {
        fun fromWire(raw: String?): SnapshotView =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: ALL
    }
}

enum class SnapshotQuality(val wire: String) {
    QUICK("quick"),
    STANDARD("standard"),
    HIGH("high"),
    ;

    companion object {
        fun fromWire(raw: String?): SnapshotQuality =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: STANDARD
    }
}

data class SentryNtfyEvent(
    val id: String,
    val timeSec: Long,
    val title: String,
    val message: String,
    val attachmentUrl: String? = null,
    val attachmentBytes: Long? = null,
    val localFileName: String? = null,
    val isAlarm: Boolean = false,
    val isManualSnapshot: Boolean = false,
    val viewWire: String = "all",
    val qualityWire: String = "standard",
    val isNoPhoto: Boolean = false,
) {
    val hasRemotePhoto: Boolean get() = !attachmentUrl.isNullOrBlank()
    val hasLocalPhoto: Boolean get() = !localFileName.isNullOrBlank()
}

sealed interface ManualSnapshotStatus {
    data object Idle : ManualSnapshotStatus
    data class Waiting(
        val reqId: String,
        val cmd: String,
        val view: SnapshotView,
        val quality: SnapshotQuality,
        val startedAtMs: Long,
    ) : ManualSnapshotStatus
    data class Ready(val eventId: String, val atMs: Long) : ManualSnapshotStatus
    data class TimeoutHeadUnitAsleep(
        val view: SnapshotView,
        val quality: SnapshotQuality,
    ) : ManualSnapshotStatus
    data class Error(val message: String) : ManualSnapshotStatus
}

data class BurstEvaluation(
    val isBurstFollowUp: Boolean,
    val countInBurst: Int,
    val spanMinutes: Int,
    val countInLast30Min: Int,
    val showMuteActions: Boolean,
    val isMuted: Boolean,
    val shouldAlertLoudly: Boolean,
)

data class SentryNtfyConfig(
    val enabled: Boolean = false,
    val serverUrl: String = SentryNtfyStore.DEFAULT_SERVER,
    val topic: String = "",
    val photoMode: PhotoDownloadMode = PhotoDownloadMode.ALWAYS_WITHIN_CAP,
    /** Quiet-period threshold in minutes (default 10 min): follow-ups within this window update silently. */
    val burstCooldownMin: Int = SentryNtfyStore.DEFAULT_BURST_COOLDOWN_MIN,
    /** Configurable daily auto-download cap in MB: 5 / 10 / 25 (default) / 50 / 100 / 0 (= Unlimited). */
    val dailyCapMb: Int = SentryNtfyStore.DEFAULT_DAILY_CAP_MB,
    val usageDayKey: String = "",
    val todayDownloadedBytes: Long = 0L,
    /** Notification mute state (bypassed by ALARM break-in/tamper events). */
    val mutedUntilSec: Long = 0L,
    val mutedUntilBack: Boolean = false,
    /** Preferred on-demand snapshot selectors. */
    val selectedView: SnapshotView = SnapshotView.ALL,
    val selectedQuality: SnapshotQuality = SnapshotQuality.STANDARD,
    /** Timestamp (epoch sec) of most recent car-side capture available for 15-min Enhance. */
    val lastCarCaptureAtSec: Long = 0L,
    val lastCursorId: String = "",
    val events: List<SentryNtfyEvent> = emptyList(),
    val lastSyncSummary: String = "",
    /** Auto-export downloaded Sentry alerts & snapshots into public DCIM/Sentry gallery folder. */
    val saveToGallery: Boolean = true,
    /** Auto-prune public DCIM/Sentry exports older than N days (0 = Off, default 30). */
    val autoPruneGalleryDays: Int = SentryNtfyStore.DEFAULT_AUTO_PRUNE_GALLERY_DAYS,
) {
    val isConfigured: Boolean
        get() = SentryNtfyStore.normalizeServer(serverUrl).isNotEmpty() &&
            SentryNtfyStore.isValidTopic(topic)

    fun canEnhanceNow(nowSec: Long = System.currentTimeMillis() / 1000L): Boolean =
        lastCarCaptureAtSec > 0L && (nowSec - lastCarCaptureAtSec) in 0..SentryNtfyStore.ENHANCE_WINDOW_SEC

    fun isMutedAt(nowSec: Long = System.currentTimeMillis() / 1000L): Boolean =
        mutedUntilBack || (mutedUntilSec > nowSec)

    fun effectiveTodayBytes(todayKey: String = LocalDate.now().toString()): Long =
        if (usageDayKey == todayKey) todayDownloadedBytes.coerceAtLeast(0L) else 0L
}

/**
 * Encrypted, isolated store for the `zeekr-shortcut-car` -> `ntfy` Sentry photo & snapshot bridge.
 * Secrets (`serverUrl`, `topic`) stay in [EncryptedSharedPreferences], while non-secret event
 * history uses R8-safe manual DOM JSON in its own plain SharedPreferences file so snapshots survive
 * APK upgrades and Keystore fallbacks cleanly. Never logs the secret topic name or full URL.
 */
class SentryNtfyStore private constructor(
    private val prefs: SharedPreferences,
    private val eventsPrefs: SharedPreferences,
    private val photoDir: File,
) {
    private val _state = MutableStateFlow(read())
    val state: StateFlow<SentryNtfyConfig> = _state.asStateFlow()

    private val _manualStatus = MutableStateFlow<ManualSnapshotStatus>(ManualSnapshotStatus.Idle)
    val manualStatus: StateFlow<ManualSnapshotStatus> = _manualStatus.asStateFlow()

    private val _downloadingEventIds = MutableStateFlow<Set<String>>(emptySet())
    val downloadingEventIds: StateFlow<Set<String>> = _downloadingEventIds.asStateFlow()

    private val _eventDownloadStatus = MutableStateFlow<Map<String, String>>(emptyMap())
    val eventDownloadStatus: StateFlow<Map<String, String>> = _eventDownloadStatus.asStateFlow()

    private val _eventDownloadErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val eventDownloadErrors: StateFlow<Map<String, String>> = _eventDownloadErrors.asStateFlow()

    fun current(): SentryNtfyConfig = _state.value

    fun setManualStatus(status: ManualSnapshotStatus) {
        _manualStatus.value = status
    }

    @Synchronized
    fun markEventDownloadStarted(eventId: String, statusLabel: String = "") {
        if (eventId.isBlank()) return
        _downloadingEventIds.value = _downloadingEventIds.value + eventId
        _eventDownloadErrors.value = _eventDownloadErrors.value - eventId
        if (statusLabel.isNotBlank()) {
            _eventDownloadStatus.value = _eventDownloadStatus.value + (eventId to statusLabel)
        }
    }

    @Synchronized
    fun updateEventDownloadStatus(eventId: String, statusLabel: String) {
        if (eventId.isBlank()) return
        if (eventId in _downloadingEventIds.value) {
            _eventDownloadStatus.value = _eventDownloadStatus.value + (eventId to statusLabel)
        }
    }

    @Synchronized
    fun markEventDownloadFinished(eventId: String, errorMessage: String? = null) {
        if (eventId.isBlank()) return
        _downloadingEventIds.value = _downloadingEventIds.value - eventId
        _eventDownloadStatus.value = _eventDownloadStatus.value - eventId
        _eventDownloadErrors.value = if (errorMessage.isNullOrBlank()) {
            _eventDownloadErrors.value - eventId
        } else {
            _eventDownloadErrors.value + (eventId to errorMessage)
        }
    }

    fun photoFile(fileName: String): File = File(photoDir.apply { mkdirs() }, File(fileName).name)

    @Synchronized
    fun update(transform: (SentryNtfyConfig) -> SentryNtfyConfig): SentryNtfyConfig {
        val next = sanitize(transform(_state.value))
        if (next.events.isNotEmpty()) {
            pruneOrphanPhotos(next.events)
        }
        write(next)
        _state.value = next
        return next
    }

    @Synchronized
    fun recordDownloadedBytes(bytes: Long, todayKey: String = LocalDate.now().toString()) {
        if (bytes <= 0L) return
        update { cur ->
            val base = cur.effectiveTodayBytes(todayKey)
            cur.copy(usageDayKey = todayKey, todayDownloadedBytes = base + bytes)
        }
    }

    @Synchronized
    fun clearMuteOnBtReconnect() {
        val cur = _state.value
        if (cur.mutedUntilBack || cur.mutedUntilSec > 0L) {
            update { it.copy(mutedUntilBack = false, mutedUntilSec = 0L) }
        }
    }

    @Synchronized
    fun recordManualSnapshot(
        event: SentryNtfyEvent,
        downloadedBytes: Long,
        capturedAtSec: Long,
        todayKey: String = LocalDate.now().toString(),
    ): SentryNtfyConfig = update { cur ->
        val base = cur.effectiveTodayBytes(todayKey)
        cur.copy(
            usageDayKey = todayKey,
            todayDownloadedBytes = base + downloadedBytes.coerceAtLeast(0L),
            lastCarCaptureAtSec = maxOf(cur.lastCarCaptureAtSec, capturedAtSec),
            events = listOf(event) + cur.events.filterNot { it.id == event.id },
        )
    }

    @Synchronized
    fun markPhotoDownloaded(
        eventId: String,
        fileName: String,
        downloadedBytes: Long = 0L,
        capturedAtSec: Long? = null,
        todayKey: String = LocalDate.now().toString(),
    ): SentryNtfyEvent? {
        var updatedEvent: SentryNtfyEvent? = null
        update { cur ->
            val mapped = cur.events.map { ev ->
                if (ev.id == eventId) {
                    ev.copy(
                        localFileName = fileName,
                        attachmentBytes = if (downloadedBytes > 0L) downloadedBytes else ev.attachmentBytes,
                    ).also { updatedEvent = it }
                } else {
                    ev
                }
            }
            val base = cur.effectiveTodayBytes(todayKey)
            cur.copy(
                usageDayKey = if (downloadedBytes > 0L) todayKey else cur.usageDayKey,
                todayDownloadedBytes = if (downloadedBytes > 0L) base + downloadedBytes else cur.todayDownloadedBytes,
                lastCarCaptureAtSec = if (capturedAtSec != null) maxOf(cur.lastCarCaptureAtSec, capturedAtSec) else cur.lastCarCaptureAtSec,
                events = mapped,
            )
        }
        markEventDownloadFinished(eventId, errorMessage = null)
        return updatedEvent
    }

    @Synchronized
    fun clearEvents() {
        photoDir.listFiles()?.forEach { runCatching { it.delete() } }
        _downloadingEventIds.value = emptySet()
        _eventDownloadStatus.value = emptyMap()
        _eventDownloadErrors.value = emptyMap()
        update { it.copy(events = emptyList(), lastSyncSummary = "") }
    }

    private fun pruneOrphanPhotos(keepEvents: List<SentryNtfyEvent>) {
        pruneOrphanPhotosIn(photoDir, keepEvents, System.currentTimeMillis())
    }

    private fun read(): SentryNtfyConfig {
        // Plan v3 retired legacy download mode selectors (ON_DEMAND_ONLY, WIFI_ONLY, FIRST_IN_BURST)
        // in favour of configurable daily MB caps -> migrate all legacy modes so nobody is trapped!
        val effectiveMode = PhotoDownloadMode.ALWAYS_WITHIN_CAP
        val v2Raw = eventsPrefs.getString(K_EVENTS_JSON_V2, null)
        val parsedEvents = if (v2Raw != null) {
            decodeEventsDom(v2Raw)
        } else {
            // One-time migration from legacy EncryptedSharedPreferences key (using R8-safe DOM parser).
            val legacyRaw = prefs.getString(K_EVENTS_JSON, null).orEmpty()
            val migrated = decodeEventsDom(legacyRaw)
            if (migrated.isNotEmpty()) {
                eventsPrefs.edit().putString(K_EVENTS_JSON_V2, encodeEventsDom(migrated)).apply()
            }
            migrated
        }
        return sanitize(
            SentryNtfyConfig(
                enabled = prefs.getBoolean(K_ENABLED, false),
                serverUrl = prefs.getString(K_SERVER, DEFAULT_SERVER).orEmpty().ifBlank { DEFAULT_SERVER },
                topic = prefs.getString(K_TOPIC, "").orEmpty(),
                photoMode = effectiveMode,
                burstCooldownMin = prefs.getInt(K_BURST_MIN, DEFAULT_BURST_COOLDOWN_MIN),
                dailyCapMb = prefs.getInt(K_DAILY_CAP_MB, DEFAULT_DAILY_CAP_MB),
                usageDayKey = prefs.getString(K_USAGE_DAY, "").orEmpty(),
                todayDownloadedBytes = prefs.getLong(K_TODAY_BYTES, 0L),
                mutedUntilSec = prefs.getLong(K_MUTED_UNTIL_SEC, 0L),
                mutedUntilBack = prefs.getBoolean(K_MUTED_UNTIL_BACK, false),
                selectedView = SnapshotView.fromWire(prefs.getString(K_SEL_VIEW, "all")),
                selectedQuality = SnapshotQuality.fromWire(prefs.getString(K_SEL_QUALITY, "standard")),
                lastCarCaptureAtSec = prefs.getLong(K_LAST_CAPTURE_SEC, 0L),
                lastCursorId = prefs.getString(K_LAST_CURSOR, "").orEmpty(),
                events = parsedEvents,
                lastSyncSummary = prefs.getString(K_LAST_SUMMARY, "").orEmpty(),
                saveToGallery = prefs.getBoolean(K_SAVE_TO_GALLERY, true),
                autoPruneGalleryDays = prefs.getInt(K_AUTO_PRUNE_DAYS, DEFAULT_AUTO_PRUNE_GALLERY_DAYS),
            ),
        )
    }

    private fun write(c: SentryNtfyConfig) {
        val encodedEvents = encodeEventsDom(c.events)
        eventsPrefs.edit().putString(K_EVENTS_JSON_V2, encodedEvents).apply()
        prefs.edit()
            .putBoolean(K_ENABLED, c.enabled)
            .putString(K_SERVER, c.serverUrl)
            .putString(K_TOPIC, c.topic)
            .putString(K_PHOTO_MODE, c.photoMode.name)
            .putInt(K_BURST_MIN, c.burstCooldownMin)
            .putInt(K_DAILY_CAP_MB, c.dailyCapMb)
            .putString(K_USAGE_DAY, c.usageDayKey)
            .putLong(K_TODAY_BYTES, c.todayDownloadedBytes)
            .putLong(K_MUTED_UNTIL_SEC, c.mutedUntilSec)
            .putBoolean(K_MUTED_UNTIL_BACK, c.mutedUntilBack)
            .putString(K_SEL_VIEW, c.selectedView.wire)
            .putString(K_SEL_QUALITY, c.selectedQuality.wire)
            .putLong(K_LAST_CAPTURE_SEC, c.lastCarCaptureAtSec)
            .putString(K_LAST_CURSOR, c.lastCursorId)
            .putString(K_LAST_SUMMARY, c.lastSyncSummary)
            .putBoolean(K_SAVE_TO_GALLERY, c.saveToGallery)
            .putInt(K_AUTO_PRUNE_DAYS, c.autoPruneGalleryDays)
            .apply()
    }

    companion object {
        const val DEFAULT_SERVER = "https://ntfy.sh"
        const val MIN_BURST_COOLDOWN_MIN = 1
        const val MAX_BURST_COOLDOWN_MIN = 30
        const val DEFAULT_BURST_COOLDOWN_MIN = 10
        const val DEFAULT_DAILY_CAP_MB = 25
        val DAILY_CAP_OPTIONS_MB = listOf(5, 10, 25, 50, 100, 0) // 0 = Unlimited
        const val DEFAULT_AUTO_PRUNE_GALLERY_DAYS = 30
        val AUTO_PRUNE_OPTIONS_DAYS = listOf(0, 14, 30, 60) // 0 = Off
        const val MAX_EVENTS = 30
        const val ENHANCE_WINDOW_SEC = 15 * 60L
        const val BURST_ACTION_WINDOW_SEC = 30 * 60L
        const val BURST_ACTION_MIN_COUNT = 4
        const val ORPHAN_PRUNE_GRACE_MS = 60_000L

        internal fun pruneOrphanPhotosIn(
            photoDir: File,
            keepEvents: List<SentryNtfyEvent>,
            nowMs: Long = System.currentTimeMillis(),
        ) {
            val keepNames = keepEvents.mapNotNull { it.localFileName }.toSet()
            photoDir.listFiles()?.forEach { f ->
                if (f.name in keepNames) return@forEach
                val ageMs = nowMs - f.lastModified()
                if (ageMs in 0 until ORPHAN_PRUNE_GRACE_MS) return@forEach
                runCatching { f.delete() }
            }
        }

        internal fun encodeEventsDom(events: List<SentryNtfyEvent>): String = buildJsonArray {
            for (ev in events) {
                add(
                    buildJsonObject {
                        put("id", ev.id)
                        put("timeSec", ev.timeSec)
                        put("title", ev.title)
                        put("message", ev.message)
                        ev.attachmentUrl?.let { put("attachmentUrl", it) }
                        ev.attachmentBytes?.let { put("attachmentBytes", it) }
                        ev.localFileName?.let { put("localFileName", it) }
                        put("isAlarm", ev.isAlarm)
                        put("isManualSnapshot", ev.isManualSnapshot)
                        put("viewWire", ev.viewWire)
                        put("qualityWire", ev.qualityWire)
                        put("isNoPhoto", ev.isNoPhoto)
                    },
                )
            }
        }.toString()

        internal fun decodeEventsDom(raw: String): List<SentryNtfyEvent> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed == "[]") return emptyList()
            return runCatching {
                val arr = Json.parseToJsonElement(trimmed) as? JsonArray ?: return emptyList()
                arr.mapNotNull { el ->
                    val o = el as? JsonObject ?: return@mapNotNull null
                    val id = o["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                        ?: return@mapNotNull null
                    SentryNtfyEvent(
                        id = id,
                        timeSec = o["timeSec"]?.jsonPrimitive?.longOrNull ?: 0L,
                        title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        message = o["message"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        attachmentUrl = o["attachmentUrl"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                        attachmentBytes = o["attachmentBytes"]?.jsonPrimitive?.longOrNull,
                        localFileName = o["localFileName"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                        isAlarm = o["isAlarm"]?.jsonPrimitive?.booleanOrNull ?: false,
                        isManualSnapshot = o["isManualSnapshot"]?.jsonPrimitive?.booleanOrNull ?: false,
                        viewWire = o["viewWire"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "all",
                        qualityWire = o["qualityWire"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "standard",
                        isNoPhoto = o["isNoPhoto"]?.jsonPrimitive?.booleanOrNull ?: false,
                    )
                }
            }.getOrDefault(emptyList())
        }

        private const val PREFS_NAME = "openzeekr_sentry_ntfy.enc"
        private const val FALLBACK_PREFS_NAME = "openzeekr_sentry_ntfy.fallback"
        private const val EVENTS_PREFS_NAME = "openzeekr_sentry_events.prefs"
        private const val PHOTO_DIR_NAME = "sentry_ntfy_photos"

        private const val K_ENABLED = "enabled"
        private const val K_SERVER = "server_url"
        private const val K_TOPIC = "topic"
        private const val K_PHOTO_MODE = "photo_mode"
        private const val K_BURST_MIN = "burst_cooldown_min"
        private const val K_DAILY_CAP_MB = "daily_cap_mb"
        private const val K_USAGE_DAY = "usage_day_key"
        private const val K_TODAY_BYTES = "today_downloaded_bytes"
        private const val K_MUTED_UNTIL_SEC = "muted_until_sec"
        private const val K_MUTED_UNTIL_BACK = "muted_until_back"
        private const val K_SEL_VIEW = "selected_view"
        private const val K_SEL_QUALITY = "selected_quality"
        private const val K_LAST_CAPTURE_SEC = "last_car_capture_sec"
        private const val K_LAST_CURSOR = "last_cursor_id"
        private const val K_EVENTS_JSON = "events_json"
        private const val K_EVENTS_JSON_V2 = "events_json_v2"
        private const val K_LAST_SUMMARY = "last_sync_summary"
        private const val K_SAVE_TO_GALLERY = "save_to_gallery"
        private const val K_AUTO_PRUNE_DAYS = "auto_prune_gallery_days"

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
                    val eventsPrefs = appCtx.getSharedPreferences(EVENTS_PREFS_NAME, Context.MODE_PRIVATE)
                    SentryNtfyStore(prefs, eventsPrefs, File(appCtx.filesDir, PHOTO_DIR_NAME)).also { INSTANCE = it }
                }
            }

        internal fun sanitize(c: SentryNtfyConfig): SentryNtfyConfig {
            val normServer = normalizeServer(c.serverUrl).ifEmpty { DEFAULT_SERVER }
            val validCap = if (c.dailyCapMb in DAILY_CAP_OPTIONS_MB) c.dailyCapMb else DEFAULT_DAILY_CAP_MB
            val validPrune = if (c.autoPruneGalleryDays in AUTO_PRUNE_OPTIONS_DAYS) c.autoPruneGalleryDays else DEFAULT_AUTO_PRUNE_GALLERY_DAYS
            val today = LocalDate.now().toString()
            val normBytes = if (c.usageDayKey == today) c.todayDownloadedBytes.coerceAtLeast(0L) else 0L
            return c.copy(
                serverUrl = normServer,
                topic = c.topic.trim(),
                burstCooldownMin = c.burstCooldownMin.coerceIn(MIN_BURST_COOLDOWN_MIN, MAX_BURST_COOLDOWN_MIN),
                dailyCapMb = validCap,
                autoPruneGalleryDays = validPrune,
                usageDayKey = today,
                todayDownloadedBytes = normBytes,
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
         * Plan v3 Part B: always auto-download every alert photo into the gallery while within the
         * user's configurable daily MB cap (unless mode is explicitly ON_DEMAND_ONLY or cellular under WIFI_ONLY).
         */
        fun shouldAutoDownloadPhoto(
            mode: PhotoDownloadMode,
            hasAttachment: Boolean,
            attachmentBytes: Long?,
            todayDownloadedBytes: Long,
            dailyCapMb: Int,
            isUnmeteredWifi: Boolean,
        ): Boolean {
            if (!hasAttachment) return false
            if (mode == PhotoDownloadMode.ON_DEMAND_ONLY) return false
            if (mode == PhotoDownloadMode.WIFI_ONLY && !isUnmeteredWifi) return false
            if (dailyCapMb <= 0) return true // 0 = Unlimited
            val capBytes = dailyCapMb * 1024L * 1024L
            val estBytes = (attachmentBytes ?: 95_000L).coerceAtLeast(1L)
            return (todayDownloadedBytes + estBytes) <= capBytes
        }

        /**
         * Evaluates burst grouping, silent notification updates, 30-min mute action visibility,
         * and ALARM override (break-in / tamper ALWAYS alerts loudly, bypassing any mute!).
         */
        fun evaluateAlertBurst(
            eventTimeSec: Long,
            isAlarm: Boolean,
            priorAlertTimesDesc: List<Long>,
            quietWindowMin: Int = DEFAULT_BURST_COOLDOWN_MIN,
            mutedUntilSec: Long = 0L,
            mutedUntilBack: Boolean = false,
            nowSec: Long = eventTimeSec,
        ): BurstEvaluation {
            val quietSec = quietWindowMin.coerceIn(MIN_BURST_COOLDOWN_MIN, MAX_BURST_COOLDOWN_MIN) * 60L
            val sortedAsc = (priorAlertTimesDesc + eventTimeSec).sorted()

            // Walk backward from the latest event while consecutive alerts are <= quietSec apart
            var burstStartIdx = sortedAsc.lastIndex
            while (burstStartIdx > 0 && (sortedAsc[burstStartIdx] - sortedAsc[burstStartIdx - 1]) <= quietSec) {
                burstStartIdx--
            }
            val countInBurst = sortedAsc.size - burstStartIdx
            val spanSec = (sortedAsc.last() - sortedAsc[burstStartIdx]).coerceAtLeast(0L)
            val spanMin = ((spanSec + 59L) / 60L).toInt().coerceAtLeast(1)

            val cutoff30m = eventTimeSec - BURST_ACTION_WINDOW_SEC
            val count30m = sortedAsc.count { it in cutoff30m..eventTimeSec }

            val currentlyMuted = mutedUntilBack || (mutedUntilSec > nowSec)
            val isFollowUp = countInBurst > 1
            val loud = when {
                isAlarm -> true // ALARM always loud, bypasses mute & burst silence!
                currentlyMuted -> false
                isFollowUp -> false // Burst follow-ups update silently in-place
                else -> true // First alert after quiet period -> loud
            }

            return BurstEvaluation(
                isBurstFollowUp = isFollowUp,
                countInBurst = countInBurst,
                spanMinutes = spanMin,
                countInLast30Min = count30m,
                showMuteActions = !isAlarm && count30m >= BURST_ACTION_MIN_COUNT,
                isMuted = currentlyMuted,
                shouldAlertLoudly = loud,
            )
        }

        fun formatUsageMb(bytes: Long): String {
            val mb = bytes.coerceAtLeast(0L) / (1024.0 * 1024.0)
            return String.format(Locale.US, "%.1f MB", mb)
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
