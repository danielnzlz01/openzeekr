package com.openzeekr.app.updater

import android.content.Context
import android.net.Uri
import com.openzeekr.app.ui.Hero3dAssets
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * Self-contained on-device loader & one-time fetcher for OpenZeekr's animated 3D hero car packs
 * (`assets/cars/hero3d/<model>/` + static renders `assets/cars/car_*.webp`).
 *
 * Upstream `borconi/openzeekr` git-ignores `app/src/main/assets/cars/` and only ships those renders
 * inside its official release APKs. This helper keeps our fork APKs lightweight (~35 MB) while
 * letting the user fetch the `assets/cars/` folder once into `filesDir/cars/` (surviving all
 * future app updates) or import it from a local `.apk`/`.zip`.
 */
object CarAssetPack {
    private const val TAG = "car_asset_pack"
    private const val UPSTREAM_LATEST_URL = "https://api.github.com/repos/borconi/openzeekr/releases/latest"
    private const val PREFS_NAME = "oz_car_assets"
    private const val K_TAG = "installed_tag"
    private const val K_MODELS = "installed_models"
    private const val K_BYTES = "installed_bytes"
    private const val K_FILES = "installed_files"
    private const val ZIP_PREFIX = "assets/cars/"

    data class InstalledInfo(
        val tag: String,
        val models: List<String>,
        val totalBytes: Long,
        val fileCount: Int,
    ) {
        val isInstalled: Boolean get() = fileCount > 0
    }

    data class ExtractSummary(
        val fileCount: Int,
        val totalBytes: Long,
        val models: List<String>,
    )

    sealed interface State {
        data object Idle : State
        data object Resolving : State
        data class Downloading(val tag: String, val downloadedBytes: Long, val totalBytes: Long) : State
        data class Extracting(val tag: String, val extractedFiles: Int) : State
        data class Error(val message: String) : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .build()
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** Increments whenever the on-device `cars/` pack changes so Compose views reload immediately. */
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    @Volatile
    private var activeJob: Job? = null
    @Volatile
    private var activeCall: okhttp3.Call? = null

    /** True if [assetPath] (e.g. `"cars/hero3d/7x/manifest.json"`) exists in APK assets or `filesDir`. */
    fun exists(context: Context, assetPath: String): Boolean {
        val inApk = runCatching { context.assets.open(assetPath).close(); true }.getOrDefault(false)
        if (inApk) return true
        val local = resolveLocalFile(context, assetPath) ?: return false
        return local.isFile
    }

    /** Opens [assetPath] from APK assets first, falling back to `filesDir/<assetPath>`. */
    fun open(context: Context, assetPath: String): InputStream {
        runCatching { return context.assets.open(assetPath) }
        val local = resolveLocalFile(context, assetPath)
        if (local != null && local.isFile) {
            return FileInputStream(local)
        }
        throw FileNotFoundException(assetPath)
    }

    fun installedInfo(context: Context): InstalledInfo {
        val carsDir = File(context.applicationContext.filesDir, "cars")
        if (!carsDir.isDirectory) {
            return InstalledInfo("", emptyList(), 0L, 0)
        }
        val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val count = p.getInt(K_FILES, 0)
        val models = p.getString(K_MODELS, "").orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return InstalledInfo(
            tag = p.getString(K_TAG, "").orEmpty(),
            models = models,
            totalBytes = p.getLong(K_BYTES, 0L),
            fileCount = count,
        )
    }

    /** Downloads upstream `borconi/openzeekr`'s latest release APK into cache, extracts `assets/cars/`, and deletes the APK. */
    fun downloadFromUpstream(context: Context) {
        if (isBusy()) return
        val appCtx = context.applicationContext
        activeJob?.cancel()
        _state.value = State.Resolving

        activeJob = scope.launch {
            val tmpApk = File(appCtx.cacheDir, "car_assets_upstream.apk.part")
            try {
                val (tag, apkUrl, apkSize) = fetchUpstreamApkInfo()
                    ?: throw IllegalStateException("Could not find upstream OpenZeekr release APK on GitHub")

                downloadToFile(tag, apkUrl, apkSize, tmpApk)
                if (!isActive) return@launch

                _state.value = State.Extracting(tag, 0)
                val summary = installFromZipFile(appCtx, tmpApk, tag) { n ->
                    _state.value = State.Extracting(tag, n)
                }
                Logx.d(TAG, "Installed 3D car assets from $tag: ${summary.fileCount} files (${summary.models})")
                _state.value = State.Idle
            } catch (ce: CancellationException) {
                _state.value = State.Idle
                throw ce
            } catch (t: Throwable) {
                Logx.w(TAG, "3D car asset download failed: ${t.message}")
                _state.value = State.Error(t.message ?: "Download failed")
            } finally {
                tmpApk.delete()
            }
        }
    }

    /** Imports `assets/cars/` (or top-level `cars/`) from a user-selected local `.apk` or `.zip` URI. */
    fun importFromUri(context: Context, uri: Uri) {
        if (isBusy()) return
        val appCtx = context.applicationContext
        activeJob?.cancel()
        _state.value = State.Extracting("local", 0)

        activeJob = scope.launch {
            val tmpZip = File(appCtx.cacheDir, "car_assets_import.zip.part")
            try {
                appCtx.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tmpZip).use { output ->
                        input.copyTo(output, bufferSize = 16 * 1024)
                    }
                } ?: throw IllegalStateException("Could not open selected file")

                val summary = installFromZipFile(appCtx, tmpZip, "local") { n ->
                    _state.value = State.Extracting("local", n)
                }
                Logx.d(TAG, "Imported 3D car assets locally: ${summary.fileCount} files (${summary.models})")
                _state.value = State.Idle
            } catch (ce: CancellationException) {
                _state.value = State.Idle
                throw ce
            } catch (t: Throwable) {
                Logx.w(TAG, "3D car asset import failed: ${t.message}")
                _state.value = State.Error(t.message ?: "Import failed")
            } finally {
                tmpZip.delete()
            }
        }
    }

    /** Removes the downloaded `filesDir/cars/` directory to free storage. */
    fun clearPack(context: Context) {
        if (isBusy()) return
        val appCtx = context.applicationContext
        _state.value = State.Idle
        scope.launch {
            File(appCtx.filesDir, "cars").deleteRecursively()
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
            Hero3dAssets.clearCache()
            _revision.value++
        }
    }

    fun cancel() {
        activeCall?.cancel()
        activeCall = null
        activeJob?.cancel()
        activeJob = null
        _state.value = State.Idle
    }

    fun dismissError() {
        if (_state.value is State.Error) _state.value = State.Idle
    }

    private fun isBusy(): Boolean {
        val s = _state.value
        return s is State.Resolving || s is State.Downloading || s is State.Extracting
    }

    private fun fetchUpstreamApkInfo(): Triple<String, String, Long>? {
        val req = Request.Builder()
            .url(UPSTREAM_LATEST_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "openzeekr-app")
            .build()
        val call = client.newCall(req)
        activeCall = call
        return call.execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body?.string() ?: return@use null
            val obj = json.parseToJsonElement(body).jsonObject
            val tag = obj["tag_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val assets = obj["assets"]?.jsonArray ?: return@use null
            val picked = InAppUpdater.selectApkAsset(assets) ?: return@use null
            Triple(tag.ifBlank { "latest" }, picked.downloadUrl, picked.sizeBytes)
        }
    }

    private suspend fun downloadToFile(tag: String, url: String, expectedSize: Long, dest: File) {
        val req = Request.Builder().url(url).header("User-Agent", "openzeekr-app").build()
        val call = client.newCall(req)
        activeCall = call
        call.execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Upstream APK HTTP ${resp.code}")
            val body = resp.body ?: throw IllegalStateException("Empty download response")
            val total = body.contentLength().takeIf { it > 0L } ?: expectedSize
            var downloaded = 0L
            var lastEmit = 0L
            if (kotlinx.coroutines.currentCoroutineContext().isActive) {
                _state.value = State.Downloading(tag, 0L, total)
            }

            body.byteStream().use { input ->
                FileOutputStream(dest).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 120L || (total > 0L && downloaded >= total)) {
                            lastEmit = now
                            if (kotlinx.coroutines.currentCoroutineContext().isActive) {
                                _state.value = State.Downloading(tag, downloaded, total)
                            }
                        }
                    }
                    output.flush()
                }
            }
        }
    }

    private fun installFromZipFile(
        appCtx: Context,
        zipFile: File,
        tag: String,
        onProgress: (Int) -> Unit,
    ): ExtractSummary {
        val staging = File(appCtx.filesDir, "cars_staging").apply { deleteRecursively(); mkdirs() }
        val backup = File(appCtx.filesDir, "cars_old").apply { deleteRecursively() }
        val target = File(appCtx.filesDir, "cars")
        try {
            val summary = extractCarsFromZip(zipFile, staging, onProgress)
            if (summary.fileCount == 0) {
                throw IllegalStateException("No 3D car assets found inside archive")
            }
            val hadExisting = target.exists()
            val backedUp = if (hadExisting) target.renameTo(backup) else false
            if (hadExisting && !backedUp) {
                target.deleteRecursively()
            }
            val swapped = staging.renameTo(target)
            if (!swapped) {
                try {
                    staging.copyRecursively(target, overwrite = true)
                    staging.deleteRecursively()
                } catch (copyErr: Throwable) {
                    target.deleteRecursively()
                    if (backedUp) backup.renameTo(target)
                    throw copyErr
                }
            }
            backup.deleteRecursively()
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(K_TAG, tag)
                .putString(K_MODELS, summary.models.joinToString(","))
                .putLong(K_BYTES, summary.totalBytes)
                .putInt(K_FILES, summary.fileCount)
                .apply()
            Hero3dAssets.clearCache()
            _revision.value++
            return summary
        } catch (t: Throwable) {
            staging.deleteRecursively()
            throw t
        } finally {
            activeCall = null
        }
    }

    private fun resolveLocalFile(context: Context, assetPath: String): File? =
        safeResolveInside(context.applicationContext.filesDir, assetPath)

    // ---- Pure helpers (unit-tested directly) ----

    /** Safely resolves [relativePath] inside [baseDir], rejecting any `..` or absolute escape. */
    internal fun safeResolveInside(baseDir: File, relativePath: String): File? {
        val clean = relativePath.trim().trimStart('/')
        if (clean.isEmpty() || clean.contains('\\')) return null
        val baseCanon = runCatching { baseDir.canonicalFile }.getOrNull() ?: return null
        val candidate = runCatching { File(baseCanon, clean).canonicalFile }.getOrNull() ?: return null
        val basePrefix = baseCanon.path.trimEnd(File.separatorChar) + File.separatorChar
        return if (candidate.path.startsWith(basePrefix)) candidate else null
    }

    // Upstream borconi/openzeekr v0.3.1 ships 3,235 files (~28.4 MB) under assets/cars/ across 5 models;
    // keep generous headroom for future models while still blocking zip bombs.
    private const val MAX_EXTRACT_FILES = 20_000
    private const val MAX_EXTRACT_BYTES = 512L * 1024L * 1024L

    /**
     * Extracts ONLY `assets/cars/...` (or `cars/...`) entries from [zipFile] into [destCarsDir].
     * Ignores all other APK/ZIP entries (DEX, native libs, manifest) and blocks zip-slip & zip-bombs.
     */
    internal fun extractCarsFromZip(
        zipFile: File,
        destCarsDir: File,
        onProgress: (Int) -> Unit = {},
    ): ExtractSummary {
        var count = 0
        var totalBytes = 0L
        val models = linkedSetOf<String>()
        val buf = ByteArray(16 * 1024)

        ZipFile(zipFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name
                val rel = when {
                    name.startsWith(ZIP_PREFIX) -> name.removePrefix(ZIP_PREFIX)
                    name.startsWith("cars/") -> name.removePrefix("cars/")
                    else -> continue
                }
                if (count >= MAX_EXTRACT_FILES) {
                    throw IllegalStateException("Archive exceeds max allowed asset count ($MAX_EXTRACT_FILES)")
                }
                val outFile = safeResolveInside(destCarsDir, rel) ?: continue
                outFile.parentFile?.mkdirs()
                zip.getInputStream(entry).use { input ->
                    FileOutputStream(outFile).use { output ->
                        while (true) {
                            val r = input.read(buf)
                            if (r <= 0) break
                            totalBytes += r
                            if (totalBytes > MAX_EXTRACT_BYTES) {
                                throw IllegalStateException("Archive exceeds max allowed size (${MAX_EXTRACT_BYTES / (1024L * 1024L)} MB)")
                            }
                            output.write(buf, 0, r)
                        }
                    }
                }
                count++
                if (rel.startsWith("hero3d/") && rel.endsWith("/manifest.json")) {
                    val model = rel.removePrefix("hero3d/").substringBefore('/').uppercase(Locale.US)
                    if (model.isNotEmpty()) models.add(model)
                }
                if (count % 15 == 0) onProgress(count)
            }
        }
        onProgress(count)
        return ExtractSummary(fileCount = count, totalBytes = totalBytes, models = models.toList().sorted())
    }
}
