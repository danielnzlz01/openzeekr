package com.openzeekr.app.backup

import android.content.Context
import android.content.SharedPreferences
import com.openzeekr.app.autosunshade.AutoSunshadeStore
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.carbridge.CarBridgeStore
import com.openzeekr.app.carlogs.CarLogsStore
import com.openzeekr.app.foldable.FoldableUiStore
import com.openzeekr.app.overheat.CabinOverheatStore
import com.openzeekr.app.parkeddrain.ParkedDrainStore
import com.openzeekr.app.parkgate.ValetModeStore
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.smartclimate.SmartClimateStore
import com.openzeekr.app.ui.UiCollapseStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File

data class BackupRestoreResult(
    val ok: Boolean,
    val restoredSections: Int = 0,
    val restoredKeys: Int = 0,
    val error: String = "",
)

/**
 * R8-safe manual DOM JSON serializer/deserializer for OpenZeekr user settings, automations,
 * Trusted Areas, trackers (Parked Drain, Trips, Charging + receipts), AA enhancements, and
 * `ntfy` bridge config.
 *
 * Security boundary: NEVER exports Zeekr account passwords, Zeekr cloud tokens, or Digital Key
 * private keys, and only restores into explicitly allowlisted SharedPreferences & JSON data files.
 */
object BackupSerializer {

    const val FORMAT_VERSION = 1
    const val DEFAULT_FILE_NAME = "OpenZeekr_Backup.json"
    const val MAX_BACKUP_BYTES = 4 * 1024 * 1024 // 4 MB safety cap

    /** Allowlisted non-credential SharedPreferences files owned by fork features + AA prefs. */
    val BACKUP_PREF_NAMES: List<String> = listOf(
        "bt_auto_sentry_prefs",
        "openzeekr_auto_sunshade.prefs",
        "smart_climate_prefs",
        "openzeekr_cabin_overheat.prefs",
        "oz_car_bridge",
        "openzeekr_valet_parkgate.prefs",
        "openzeekr_parked_drain.prefs",
        "oz_car_logs",
        "foldable_ui_prefs",
        "openzeekr_app_language.prefs",
        "openzeekr_ui_collapse_v1",
        "oz_car_map_style_v1",
        "oz_frequent_place_labels_v1",
        "oz_frequent_place_overrides_v1",
        "oz_frequent_place_hidden_v1",
        "AA_SETTINGS",
    )

    /** Allowlisted JSON data files in `filesDir` (large trip & charging histories). */
    val BACKUP_FILE_NAMES: List<String> = listOf(
        "oz_trips_v2.json",
        "oz_charges_v2.json",
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Pure encoder for unit tests & live export. */
    internal fun encodePayload(
        prefMaps: Map<String, Map<String, Any?>>,
        ntfySection: JsonObject?,
        exportedAtMs: Long = System.currentTimeMillis(),
        dataFiles: Map<String, String> = emptyMap(),
    ): String = buildJsonObject {
        put("formatVersion", FORMAT_VERSION)
        put("exportedAtMs", exportedAtMs)
        put(
            "prefs",
            buildJsonObject {
                for ((prefName, entries) in prefMaps) {
                    if (prefName !in BACKUP_PREF_NAMES) continue
                    put(
                        prefName,
                        buildJsonObject {
                            for ((k, v) in entries) {
                                encodeEntry(v)?.let { put(k, it) }
                            }
                        },
                    )
                }
            },
        )
        if (dataFiles.isNotEmpty()) {
            put(
                "files",
                buildJsonObject {
                    for ((fileName, content) in dataFiles) {
                        if (fileName !in BACKUP_FILE_NAMES) continue
                        if (content.isNotBlank()) put(fileName, content)
                    }
                },
            )
        }
        if (ntfySection != null) {
            put("sentryNtfy", ntfySection)
        }
    }.toString()

    internal fun encodeEntry(value: Any?): JsonObject? = when (value) {
        is String -> buildJsonObject { put("t", "s"); put("v", value) }
        is Boolean -> buildJsonObject { put("t", "b"); put("v", value) }
        is Int -> buildJsonObject { put("t", "i"); put("v", value) }
        is Long -> buildJsonObject { put("t", "l"); put("v", value) }
        is Float -> if (value.isFinite()) buildJsonObject { put("t", "f"); put("v", value) } else null
        is Set<*> -> buildJsonObject {
            put("t", "ss")
            put("v", buildJsonArray { value.filterIsInstance<String>().forEach { add(JsonPrimitive(it)) } })
        }
        else -> null
    }

    internal data class DecodedBackup(
        val formatVersion: Int,
        val prefs: Map<String, Map<String, Any>>,
        val sentryNtfy: JsonObject?,
        val files: Map<String, String> = emptyMap(),
    )

    /** Pure decoder/validator for unit tests & live restore. */
    internal fun decodePayload(rawJson: String): DecodedBackup? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_BACKUP_BYTES || !trimmed.startsWith("{")) return null
        val root = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
        val ver = (root["formatVersion"] as? JsonPrimitive)?.intOrNull ?: return null
        if (ver !in 1..FORMAT_VERSION) return null

        val prefsObj = root["prefs"] as? JsonObject ?: return null
        val decodedPrefs = LinkedHashMap<String, Map<String, Any>>()
        for ((prefName, el) in prefsObj) {
            if (prefName !in BACKUP_PREF_NAMES) continue
            val mapObj = el as? JsonObject ?: continue
            val entries = LinkedHashMap<String, Any>()
            for ((k, entryEl) in mapObj) {
                val entryObj = entryEl as? JsonObject ?: continue
                val type = (entryObj["t"] as? JsonPrimitive)?.contentOrNull ?: continue
                val vEl = entryObj["v"] ?: continue
                val parsed: Any? = when (type) {
                    "s" -> (vEl as? JsonPrimitive)?.contentOrNull
                    "b" -> (vEl as? JsonPrimitive)?.booleanOrNull
                    "i" -> (vEl as? JsonPrimitive)?.intOrNull
                    "l" -> (vEl as? JsonPrimitive)?.longOrNull
                    "f" -> (vEl as? JsonPrimitive)?.floatOrNull?.takeIf { it.isFinite() }
                    "ss" -> (vEl as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet()
                    else -> null
                }
                if (parsed != null) entries[k] = parsed
            }
            decodedPrefs[prefName] = entries
        }
        val decodedFiles = LinkedHashMap<String, String>()
        val filesObj = root["files"] as? JsonObject
        if (filesObj != null) {
            for ((fileName, el) in filesObj) {
                if (fileName !in BACKUP_FILE_NAMES) continue
                val content = (el as? JsonPrimitive)?.contentOrNull
                if (!content.isNullOrBlank()) {
                    decodedFiles[fileName] = content
                }
            }
        }
        val ntfyObj = root["sentryNtfy"] as? JsonObject
        return DecodedBackup(formatVersion = ver, prefs = decodedPrefs, sentryNtfy = ntfyObj, files = decodedFiles)
    }

    /** Exports all allowlisted OpenZeekr preferences, histories, and `ntfy` settings as JSON. */
    fun exportAll(context: Context): String {
        val appCtx = context.applicationContext
        val prefMaps = LinkedHashMap<String, Map<String, Any?>>()
        for (name in BACKUP_PREF_NAMES) {
            val sp = appCtx.getSharedPreferences(name, Context.MODE_PRIVATE)
            val all = sp.all
            if (all.isNotEmpty()) {
                prefMaps[name] = all
            }
        }
        val dataFiles = LinkedHashMap<String, String>()
        for (fileName in BACKUP_FILE_NAMES) {
            val f = File(appCtx.filesDir, fileName)
            if (f.exists() && f.isFile) {
                val raw = runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
                if (!raw.isNullOrBlank()) dataFiles[fileName] = raw
            }
        }
        val ntfyCfg = SentryNtfyStore.get(appCtx).current()
        val ntfySection = buildJsonObject {
            put("enabled", ntfyCfg.enabled)
            put("serverUrl", ntfyCfg.serverUrl)
            put("topic", ntfyCfg.topic)
            put("burstCooldownMin", ntfyCfg.burstCooldownMin)
            put("dailyCapMb", ntfyCfg.dailyCapMb)
            put("saveToGallery", ntfyCfg.saveToGallery)
            put("autoPruneGalleryDays", ntfyCfg.autoPruneGalleryDays)
        }
        return encodePayload(prefMaps, ntfySection, dataFiles = dataFiles)
    }

    /** Restores a previously exported backup JSON into allowlisted stores + `SentryNtfyStore` and reloads live state. */
    fun importAll(context: Context, rawJson: String): BackupRestoreResult {
        val decoded = decodePayload(rawJson)
            ?: return BackupRestoreResult(ok = false, error = "Invalid or unsupported OpenZeekr backup file")
        val appCtx = context.applicationContext
        var sections = 0
        var keys = 0

        for ((prefName, entries) in decoded.prefs) {
            if (entries.isEmpty()) continue
            val sp = appCtx.getSharedPreferences(prefName, Context.MODE_PRIVATE)
            val ed: SharedPreferences.Editor = sp.edit()
            for ((k, v) in entries) {
                when (v) {
                    is String -> ed.putString(k, v)
                    is Boolean -> ed.putBoolean(k, v)
                    is Int -> ed.putInt(k, v)
                    is Long -> ed.putLong(k, v)
                    is Float -> ed.putFloat(k, v)
                    is Set<*> -> ed.putStringSet(k, v.filterIsInstance<String>().toSet())
                }
                keys++
            }
            ed.commit()
            sections++
        }

        for ((fileName, content) in decoded.files) {
            if (fileName !in BACKUP_FILE_NAMES) continue
            val target = File(appCtx.filesDir, fileName)
            val tmp = File(appCtx.filesDir, "$fileName.${System.nanoTime()}.tmp")
            val ok = runCatching {
                tmp.writeText(content, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(content, Charsets.UTF_8)
                    tmp.delete()
                }
                true
            }.getOrDefault(false)
            if (ok) {
                sections++
                keys++
            } else {
                runCatching { tmp.delete() }
            }
        }

        decoded.sentryNtfy?.let { n ->
            SentryNtfyStore.get(appCtx).update { cur ->
                cur.copy(
                    enabled = (n["enabled"] as? JsonPrimitive)?.booleanOrNull ?: cur.enabled,
                    serverUrl = (n["serverUrl"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: cur.serverUrl,
                    topic = (n["topic"] as? JsonPrimitive)?.contentOrNull ?: cur.topic,
                    burstCooldownMin = (n["burstCooldownMin"] as? JsonPrimitive)?.intOrNull ?: cur.burstCooldownMin,
                    dailyCapMb = (n["dailyCapMb"] as? JsonPrimitive)?.intOrNull ?: cur.dailyCapMb,
                    saveToGallery = (n["saveToGallery"] as? JsonPrimitive)?.booleanOrNull ?: cur.saveToGallery,
                    autoPruneGalleryDays = (n["autoPruneGalleryDays"] as? JsonPrimitive)?.intOrNull ?: cur.autoPruneGalleryDays,
                )
            }
            sections++
            keys += 7
        }

        // Refresh in-memory StateFlow caches so restored settings & logs take effect immediately.
        reloadSingletonStores(appCtx)

        return BackupRestoreResult(ok = true, restoredSections = sections, restoredKeys = keys)
    }

    private fun reloadSingletonStores(appCtx: Context) {
        runCatching { BtAutoSentryStore.get(appCtx).reload() }
        runCatching { AutoSunshadeStore.get(appCtx).reload() }
        runCatching { SmartClimateStore.get(appCtx).reload() }
        runCatching { CabinOverheatStore.get(appCtx).reload() }
        runCatching { CarBridgeStore.get(appCtx).reload() }
        runCatching { ValetModeStore.get(appCtx).reload() }
        runCatching { ParkedDrainStore.get(appCtx).reload() }
        runCatching { CarLogsStore.get(appCtx).reload() }
        runCatching { FoldableUiStore.get(appCtx).reload() }
        runCatching { UiCollapseStore.get(appCtx).reload() }
    }
}
