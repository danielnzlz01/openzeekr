package com.openzeekr.app.sentryntfy

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.openzeekr.app.util.Logx
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Exports downloaded Sentry alert & on-demand snapshot JPEGs into the public `DCIM/Sentry`
 * folder so they appear directly in the phone's Gallery / Google Photos album ("Sentry"),
 * while keeping deduplication so re-polls never create duplicate copies.
 */
object SentryGalleryExporter {

    private const val PREFS_NAME = "openzeekr_sentry_gallery_export.prefs"
    private const val K_EXPORTED_KEYS = "exported_keys"
    private const val K_EXPORTED_ORDERED = "exported_keys_ordered"
    private const val MAX_TRACKED_KEYS = 200
    private val FILE_TS_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US)

    /** Pure filename builder (unit-tested). */
    internal fun buildDisplayName(event: SentryNtfyEvent, zone: ZoneId = ZoneId.systemDefault()): String {
        val ts = FILE_TS_FMT.format(Instant.ofEpochSecond(event.timeSec.coerceAtLeast(0L)).atZone(zone))
        val shortId = event.id.filter { it.isLetterOrDigit() }.takeLast(4).ifBlank { "img" }
        return if (event.isManualSnapshot) {
            val view = event.viewWire.filter { it.isLetterOrDigit() }.lowercase(Locale.US).ifBlank { "all" }
            val quality = event.qualityWire.filter { it.isLetterOrDigit() }.lowercase(Locale.US).ifBlank { "std" }
            "Snap_${ts}_${view}_${quality}_${shortId}.jpg"
        } else {
            val kind = if (event.isAlarm) "ALARM" else "alert"
            "Sentry_${ts}_${kind}_${shortId}.jpg"
        }
    }

    /**
     * Copies [sourceFile] into `DCIM/Sentry` if [SentryNtfyConfig.saveToGallery] is enabled and
     * this event/file has not already been exported. Thread-safe.
     */
    @Synchronized
    fun exportIfEnabled(context: Context, sourceFile: File, event: SentryNtfyEvent): Boolean {
        val appCtx = context.applicationContext
        if (!SentryNtfyStore.get(appCtx).current().saveToGallery) return false
        if (!sourceFile.exists() || sourceFile.length() <= 0L) return false

        val dedupKey = "${event.id}:${sourceFile.name}"
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val orderedRaw = prefs.getString(K_EXPORTED_ORDERED, null)
        val existingOrdered = if (orderedRaw != null) {
            orderedRaw.lineSequence().filter { it.isNotBlank() }.toMutableList()
        } else {
            prefs.getStringSet(K_EXPORTED_KEYS, emptySet()).orEmpty().toMutableList()
        }
        if (dedupKey in existingOrdered) return false

        val displayName = buildDisplayName(event)
        val saved = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveViaMediaStore(appCtx, sourceFile, displayName, event.timeSec)
            } else {
                saveLegacyDcim(appCtx, sourceFile, displayName)
            }
        }.onFailure { err ->
            Logx.w("sentryntfy", "DCIM/Sentry export failed for $displayName: ${err.message}")
        }.getOrDefault(false)

        if (saved) {
            existingOrdered.add(dedupKey)
            val trimmed = if (existingOrdered.size > MAX_TRACKED_KEYS) {
                existingOrdered.takeLast(MAX_TRACKED_KEYS)
            } else {
                existingOrdered
            }
            prefs.edit()
                .putString(K_EXPORTED_ORDERED, trimmed.joinToString("\n"))
                .remove(K_EXPORTED_KEYS)
                .apply()
            Logx.d("sentryntfy", "exported snapshot to DCIM/Sentry/$displayName")
        }
        return saved
    }

    /** Explicitly saves a user-selected USB/Sentry JPEG into `DCIM/Sentry` regardless of auto-export toggle. */
    @Synchronized
    fun exportManualPhoto(context: Context, sourceFile: File, rawName: String, timeSec: Long): Boolean {
        val appCtx = context.applicationContext
        if (!sourceFile.exists() || sourceFile.length() <= 0L) return false
        val cleanBase = rawName.substringAfterLast('/').substringAfterLast('\\')
            .filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }
            .ifBlank { "CarUSB_${timeSec}.jpg" }
        val displayName = if (cleanBase.endsWith(".jpg", true) || cleanBase.endsWith(".jpeg", true) || cleanBase.endsWith(".png", true)) {
            cleanBase
        } else {
            "$cleanBase.jpg"
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveViaMediaStore(appCtx, sourceFile, displayName, timeSec)
            } else {
                saveLegacyDcim(appCtx, sourceFile, displayName)
            }
        }.onFailure { err ->
            Logx.w("sentryntfy", "Manual DCIM/Sentry export failed for $displayName: ${err.message}")
        }.getOrDefault(false)
    }

    private fun saveViaMediaStore(
        context: Context,
        sourceFile: File,
        displayName: String,
        eventTimeSec: Long,
    ): Boolean {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Sentry")
            if (eventTimeSec > 0L) {
                put(MediaStore.Images.Media.DATE_TAKEN, eventTimeSec * 1000L)
            }
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out) }
            } ?: run {
                resolver.delete(uri, null, null)
                return false
            }
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            true
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    @Suppress("DEPRECATION")
    private fun saveLegacyDcim(context: Context, sourceFile: File, displayName: String): Boolean {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Sentry")
        if (!dir.exists() && !dir.mkdirs()) return false
        val dest = File(dir, displayName)
        sourceFile.copyTo(dest, overwrite = true)
        MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf("image/jpeg"), null)
        return true
    }
}
