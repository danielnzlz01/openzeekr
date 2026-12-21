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
            pruneIfDue(appCtx)
        }
        return saved
    }

    /**
     * Runs [pruneOlderThanDays] at most once per 24 hours according to
     * [SentryNtfyConfig.autoPruneGalleryDays] (default 30 days; 0 = disabled).
     */
    fun pruneIfDue(context: Context, nowMs: Long = System.currentTimeMillis()): Int {
        val appCtx = context.applicationContext
        val days = SentryNtfyStore.get(appCtx).current().autoPruneGalleryDays
        if (days <= 0) return 0
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastMs = prefs.getLong(K_LAST_PRUNE_MS, 0L)
        if (lastMs > 0L && (nowMs - lastMs) in 0 until PRUNE_INTERVAL_MS) return 0
        prefs.edit().putLong(K_LAST_PRUNE_MS, nowMs).apply()
        return pruneOlderThanDays(appCtx, days, nowMs)
    }

    /**
     * Deletes expired Sentry photos exported by OpenZeekr inside `DCIM/Sentry` older than [maxAgeDays].
     * On Android 10+, MediaStore automatically scopes deletes to items created by our own package,
     * so no extra storage permissions are required.
     */
    @Synchronized
    fun pruneOlderThanDays(
        context: Context,
        maxAgeDays: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Int = pruneDcimFolderOlderThanDays(context, "Sentry", maxAgeDays, nowMs)

    /**
     * Runs [pruneParkingOlderThanDays] at most once per 24 hours according to the unified
     * [SentryNtfyConfig.autoPruneGalleryDays] setting (default 30 days; 0 = disabled).
     */
    fun pruneParkingIfDue(context: Context, nowMs: Long = System.currentTimeMillis()): Int {
        val appCtx = context.applicationContext
        val days = SentryNtfyStore.get(appCtx).current().autoPruneGalleryDays
        if (days <= 0) return 0
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastMs = prefs.getLong(K_LAST_PARK_PRUNE_MS, 0L)
        if (lastMs > 0L && (nowMs - lastMs) in 0 until PRUNE_INTERVAL_MS) return 0
        prefs.edit().putLong(K_LAST_PARK_PRUNE_MS, nowMs).apply()
        return pruneParkingOlderThanDays(appCtx, days, nowMs)
    }

    /** Deletes expired parking spot photos inside `DCIM/ZeekrParking` older than [maxAgeDays]. */
    @Synchronized
    fun pruneParkingOlderThanDays(
        context: Context,
        maxAgeDays: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Int = pruneDcimFolderOlderThanDays(context, "ZeekrParking", maxAgeDays, nowMs)

    private fun pruneDcimFolderOlderThanDays(
        context: Context,
        dcimSubfolder: String,
        maxAgeDays: Int,
        nowMs: Long,
    ): Int {
        if (maxAgeDays <= 0) return 0
        val cutoffMs = computePruneCutoffMs(nowMs, maxAgeDays)
        val cutoffSec = cutoffMs / 1000L
        val appCtx = context.applicationContext
        var deleted = 0
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = appCtx.contentResolver
                val projection = arrayOf(
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DATE_ADDED,
                    MediaStore.Images.Media.DATE_TAKEN,
                )
                val selection = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
                val args = arrayOf("${Environment.DIRECTORY_DCIM}/$dcimSubfolder%")
                val toDelete = mutableListOf<Long>()
                resolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    args,
                    null,
                )?.use { c ->
                    val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                    val addedCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                    val takenCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                    while (c.moveToNext()) {
                        val id = c.getLong(idCol)
                        val addedSec = c.getLong(addedCol)
                        val takenMs = c.getLong(takenCol)
                        val expired = if (takenMs > 0L) {
                            takenMs < cutoffMs
                        } else {
                            addedSec in 1 until cutoffSec
                        }
                        if (expired) toDelete.add(id)
                    }
                }
                for (id in toDelete) {
                    val uri = android.content.ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        id,
                    )
                    val rows = runCatching { resolver.delete(uri, null, null) }.getOrDefault(0)
                    deleted += rows
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), dcimSubfolder)
                if (dir.isDirectory) {
                    dir.listFiles()?.forEach { f ->
                        if (f.isFile && f.lastModified() in 1 until cutoffMs && runCatching { f.delete() }.getOrDefault(false)) {
                            deleted++
                        }
                    }
                }
            }
            if (deleted > 0) {
                Logx.d("sentryntfy", "pruned $deleted expired DCIM/$dcimSubfolder photo(s) older than ${maxAgeDays}d")
            }
        }.onFailure { err ->
            Logx.w("sentryntfy", "DCIM/$dcimSubfolder auto-prune failed: ${err.message}")
        }
        return deleted
    }

    internal fun computePruneCutoffMs(nowMs: Long, maxAgeDays: Int): Long =
        nowMs - maxAgeDays.coerceAtLeast(1) * 24L * 3600L * 1000L

    private const val K_LAST_PRUNE_MS = "last_prune_ms"
    private const val K_LAST_PARK_PRUNE_MS = "last_park_prune_ms"
    private const val PRUNE_INTERVAL_MS = 24L * 3600L * 1000L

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

    /** Pure filename builder for parking spot photos exported to `DCIM/ZeekrParking` (unit-tested). */
    internal fun buildParkingPhotoDisplayName(savedAtMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val effectiveMs = if (savedAtMs > 0L) savedAtMs else System.currentTimeMillis()
        val ts = FILE_TS_FMT.format(Instant.ofEpochMilli(effectiveMs).atZone(zone))
        return "ZeekrPark_${ts}.jpg"
    }

    /**
     * Auto-saves a received parking spot photo into `DCIM/ZeekrParking` if [SentryNtfyConfig.saveToGallery]
     * is enabled (deduplicated by [dedupKey]) and triggers periodic pruning using the same
     * [SentryNtfyConfig.autoPruneGalleryDays] setting (default 30 days).
     */
    @Synchronized
    fun exportParkingPhotoIfEnabled(
        context: Context,
        sourceFile: File,
        savedAtMs: Long,
        dedupKey: String,
    ): Boolean {
        val appCtx = context.applicationContext
        if (!SentryNtfyStore.get(appCtx).current().saveToGallery) return false
        if (!sourceFile.exists() || sourceFile.length() <= 0L) return false

        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val orderedRaw = prefs.getString(K_EXPORTED_ORDERED, null)
        val existingOrdered = if (orderedRaw != null) {
            orderedRaw.lineSequence().filter { it.isNotBlank() }.toMutableList()
        } else {
            prefs.getStringSet(K_EXPORTED_KEYS, emptySet()).orEmpty().toMutableList()
        }
        val cleanKey = "park:$dedupKey"
        if (cleanKey in existingOrdered) {
            pruneParkingIfDue(appCtx)
            return false
        }

        val saved = exportParkingPhoto(appCtx, sourceFile, savedAtMs)
        if (saved) {
            existingOrdered.add(cleanKey)
            val trimmed = if (existingOrdered.size > MAX_TRACKED_KEYS) {
                existingOrdered.takeLast(MAX_TRACKED_KEYS)
            } else {
                existingOrdered
            }
            prefs.edit()
                .putString(K_EXPORTED_ORDERED, trimmed.joinToString("\n"))
                .remove(K_EXPORTED_KEYS)
                .apply()
            Logx.d("sentryntfy", "auto-exported park photo to DCIM/ZeekrParking")
            pruneParkingIfDue(appCtx)
        }
        return saved
    }

    /**
     * Saves a parking spot photo into `DCIM/ZeekrParking` (creating the directory if needed).
     */
    @Synchronized
    fun exportParkingPhoto(context: Context, sourceFile: File, savedAtMs: Long): Boolean {
        val appCtx = context.applicationContext
        if (!sourceFile.exists() || sourceFile.length() <= 0L) return false
        val displayName = buildParkingPhotoDisplayName(savedAtMs)
        val timeSec = if (savedAtMs > 0L) savedAtMs / 1000L else System.currentTimeMillis() / 1000L
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveViaMediaStore(appCtx, sourceFile, displayName, timeSec, dcimSubfolder = "ZeekrParking")
            } else {
                saveLegacyDcim(appCtx, sourceFile, displayName, dcimSubfolder = "ZeekrParking")
            }
        }.onFailure { err ->
            Logx.w("sentryntfy", "DCIM/ZeekrParking export failed for $displayName: ${err.message}")
        }.getOrDefault(false)
    }

    /** Copies [sourceFile] into `cacheDir/exports/` and opens the Android share sheet via FileProvider. */
    fun sharePhotoFile(
        context: Context,
        sourceFile: File,
        chooserTitle: String,
        shareName: String,
    ): Boolean {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) return false
        return runCatching {
            val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
            val safeName = shareName.filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }
                .ifBlank { "ZeekrPark.jpg" }
            val shareFile = File(exportDir, safeName)
            sourceFile.copyTo(shareFile, overwrite = true)
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                shareFile,
            )
            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = android.content.Intent.createChooser(intent, chooserTitle).apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            true
        }.onFailure { err ->
            Logx.w("sentryntfy", "Share photo failed: ${err.message}")
        }.getOrDefault(false)
    }

    private fun saveViaMediaStore(
        context: Context,
        sourceFile: File,
        displayName: String,
        eventTimeSec: Long,
        dcimSubfolder: String = "Sentry",
    ): Boolean {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + dcimSubfolder)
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
    private fun saveLegacyDcim(
        context: Context,
        sourceFile: File,
        displayName: String,
        dcimSubfolder: String = "Sentry",
    ): Boolean {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), dcimSubfolder)
        if (!dir.exists() && !dir.mkdirs()) return false
        val dest = File(dir, displayName)
        sourceFile.copyTo(dest, overwrite = true)
        MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf("image/jpeg"), null)
        return true
    }

    /** Saves a downloaded car USB MP4 video into `Movies/OpenZeekr` and returns its playable content [android.net.Uri]. */
    @Synchronized
    fun exportVideo(context: Context, sourceFile: File, rawName: String, timeSec: Long): android.net.Uri? {
        val appCtx = context.applicationContext
        if (!sourceFile.exists() || sourceFile.length() <= 0L) return null
        val cleanBase = rawName.substringAfterLast('/').substringAfterLast('\\')
            .filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }
            .ifBlank { "CarUSB_${timeSec}.mp4" }
        val displayName = if (cleanBase.endsWith(".mp4", ignoreCase = true)) cleanBase else "$cleanBase.mp4"
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = appCtx.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/OpenZeekr")
                    if (timeSec > 0L) {
                        put(MediaStore.Video.Media.DATE_TAKEN, timeSec * 1000L)
                    }
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return@runCatching null
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        sourceFile.inputStream().use { input -> input.copyTo(out) }
                    } ?: run {
                        resolver.delete(uri, null, null)
                        return@runCatching null
                    }
                    val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    resolver.update(uri, done, null, null)
                    uri
                } catch (t: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw t
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "OpenZeekr")
                if (!dir.exists() && !dir.mkdirs()) return@runCatching null
                val dest = File(dir, displayName)
                sourceFile.copyTo(dest, overwrite = true)
                MediaScannerConnection.scanFile(appCtx, arrayOf(dest.absolutePath), arrayOf("video/mp4"), null)
                android.net.Uri.fromFile(dest)
            }
        }.onFailure { err ->
            Logx.w("sentryntfy", "Movies/OpenZeekr export failed for $displayName: ${err.message}")
        }.getOrNull()
    }
}
