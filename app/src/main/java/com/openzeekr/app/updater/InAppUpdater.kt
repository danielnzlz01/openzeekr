package com.openzeekr.app.updater

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.openzeekr.app.net.ReleaseInfo
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Self-contained, fork-isolated in-app APK downloader & installer modeled after
 * zeekr-shortcut-car's `UpdateFlow` + `DownloadIntegrity`.
 *
 * Kept entirely in `com.openzeekr.app.updater` so upstream `borconi/openzeekr` syncs never
 * conflict on `UpdateChecker` or `Deps`. Downloads the release APK straight into app cache
 * (`cacheDir/updates/`), verifies ZIP magic + byte length + optional `.sha256` sidecar, handles
 * Android's one-time `REQUEST_INSTALL_PACKAGES` permission redirect, and launches the system
 * package installer via the existing `FileProvider`.
 */
object InAppUpdater {
    private const val TAG = "in_app_updater"
    private const val REPO = "danielnzlz01/openzeekr"
    private const val CACHE_DIR = "updates"

    data class ApkAsset(
        val name: String,
        val downloadUrl: String,
        val sizeBytes: Long,
        val sha256Url: String?,
    )

    sealed interface State {
        data object Idle : State
        data class Resolving(val rel: ReleaseInfo) : State
        data class Downloading(
            val rel: ReleaseInfo,
            val downloadedBytes: Long,
            val totalBytes: Long,
        ) : State
        data class Verifying(val rel: ReleaseInfo) : State
        data class PermissionRequired(val rel: ReleaseInfo, val apkFile: File) : State
        data class ReadyToInstall(val rel: ReleaseInfo, val apkFile: File) : State
        data class Error(val rel: ReleaseInfo, val message: String) : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    /**
     * Start downloading [rel]'s APK in the background and launch the Android installer once verified.
     * Safe to call from both `AppRoot`'s launch dialog and `SettingsScreen`'s update row.
     */
    fun startDownload(context: Context, rel: ReleaseInfo) {
        val current = _state.value
        if (current is State.Resolving || current is State.Downloading || current is State.Verifying) {
            return
        }
        val appCtx = context.applicationContext
        activeJob?.cancel()
        _state.value = State.Resolving(rel)

        activeJob = scope.launch {
            try {
                val asset = fetchApkAsset(rel)
                    ?: throw IllegalStateException("No installable APK found on release ${rel.tag}")

                val dir = File(appCtx.cacheDir, CACHE_DIR).apply { mkdirs() }
                clearOldApks(dir)

                val safeName = asset.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val partFile = File(dir, "$safeName.part")
                val finalFile = File(dir, safeName)

                downloadFile(rel, asset, partFile)
                if (!isActive) {
                    partFile.delete()
                    return@launch
                }

                _state.value = State.Verifying(rel)
                verifyDownloadedApk(partFile, asset)

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }

                if (appCtx.packageManager.canRequestPackageInstalls()) {
                    _state.value = State.ReadyToInstall(rel, finalFile)
                    launchInstaller(appCtx, finalFile)
                } else {
                    _state.value = State.PermissionRequired(rel, finalFile)
                }
            } catch (ce: CancellationException) {
                Logx.d(TAG, "Update download cancelled for ${rel.tag}")
                _state.value = State.Idle
                throw ce
            } catch (t: Throwable) {
                Logx.w(TAG, "In-app update failed for ${rel.tag}: ${t.message}")
                _state.value = State.Error(rel, t.message ?: "Download failed")
            }
        }
    }

    /** Cancel any in-flight download and dismiss the dialog. */
    fun cancel() {
        activeJob?.cancel()
        activeJob = null
        _state.value = State.Idle
    }

    /** Dismiss the dialog (without canceling an active download — call [cancel] for that). */
    fun dismiss() {
        val s = _state.value
        if (s !is State.Resolving && s !is State.Downloading && s !is State.Verifying) {
            _state.value = State.Idle
        }
    }

    /** Open the Android "Install unknown apps" permission page for OpenZeekr. */
    fun openInstallPermissionSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { Logx.w(TAG, "Could not open unknown app sources settings: ${it.message}") }
    }

    /**
     * Called when the activity resumes after returning from system settings.
     * If we were waiting for install permission and it is now granted, launch the installer right away.
     */
    fun onHostResumed(context: Context) {
        val current = _state.value
        if (current is State.PermissionRequired &&
            current.apkFile.exists() &&
            context.packageManager.canRequestPackageInstalls()
        ) {
            _state.value = State.ReadyToInstall(current.rel, current.apkFile)
            launchInstaller(context.applicationContext, current.apkFile)
        }
    }

    /** Launch (or re-launch) the system APK installer for a downloaded file. */
    fun installDownloaded(context: Context) {
        val current = _state.value
        val file = when (current) {
            is State.ReadyToInstall -> current.apkFile
            is State.PermissionRequired -> current.apkFile
            else -> return
        }
        if (!file.exists()) {
            val rel = when (current) {
                is State.ReadyToInstall -> current.rel
                is State.PermissionRequired -> current.rel
                else -> return
            }
            _state.value = State.Error(rel, "Downloaded APK was cleared by the system; tap Retry.")
            return
        }
        if (!context.packageManager.canRequestPackageInstalls()) {
            val rel = when (current) {
                is State.ReadyToInstall -> current.rel
                is State.PermissionRequired -> current.rel
                else -> return
            }
            _state.value = State.PermissionRequired(rel, file)
            openInstallPermissionSettings(context)
            return
        }
        launchInstaller(context.applicationContext, file)
    }

    /** Fallback: open the release page in the browser if direct download/install fails. */
    fun openInBrowser(context: Context, url: String) {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    private fun launchInstaller(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
            .onFailure {
                Logx.w(TAG, "Failed to launch installer intent: ${it.message}")
                val rel = (_state.value as? State.ReadyToInstall)?.rel ?: return
                _state.value = State.Error(rel, "Could not launch installer: ${it.message}")
            }
    }

    private fun fetchApkAsset(rel: ReleaseInfo): ApkAsset? {
        val urls = listOf(
            "https://api.github.com/repos/$REPO/releases/tags/${Uri.encode(rel.tag)}",
            "https://api.github.com/repos/$REPO/releases/latest",
        )
        for (url in urls) {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "openzeekr-app")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val body = resp.body?.string() ?: return@use
                val obj = json.parseToJsonElement(body).jsonObject
                val assets = obj["assets"]?.jsonArray ?: return@use
                val picked = selectApkAsset(assets)
                if (picked != null) return picked
            }
        }
        return null
    }

    private fun downloadFile(rel: ReleaseInfo, asset: ApkAsset, dest: File) {
        val req = Request.Builder()
            .url(asset.downloadUrl)
            .header("User-Agent", "openzeekr-app")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Download failed (HTTP ${resp.code})")
            }
            val body = resp.body ?: throw IllegalStateException("Empty download body")
            val total = body.contentLength().takeIf { it > 0 } ?: asset.sizeBytes
            var downloaded = 0L
            var lastEmit = 0L
            _state.value = State.Downloading(rel, 0L, total)

            body.byteStream().use { input ->
                FileOutputStream(dest).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 120L || (total > 0 && downloaded >= total)) {
                            lastEmit = now
                            _state.value = State.Downloading(rel, downloaded, total)
                        }
                    }
                    output.flush()
                }
            }
        }
    }

    private fun verifyDownloadedApk(file: File, asset: ApkAsset) {
        if (!file.exists() || file.length() <= 0L) {
            throw IllegalStateException("Downloaded APK is empty")
        }
        if (asset.sizeBytes > 0 && file.length() != asset.sizeBytes) {
            file.delete()
            throw IllegalStateException(
                "Incomplete APK download (${file.length()} / ${asset.sizeBytes} bytes)",
            )
        }
        val header = ByteArray(4)
        val read = FileInputStream(file).use { it.read(header) }
        if (read < 4 || !isValidApkMagic(header)) {
            file.delete()
            throw IllegalStateException("Downloaded file is not a valid APK package")
        }
        val shaUrl = asset.sha256Url ?: return
        val expected = fetchExpectedSha256(shaUrl) ?: return
        val actual = computeSha256(file)
        if (!actual.equals(expected, ignoreCase = true)) {
            file.delete()
            throw IllegalStateException("APK checksum verification failed")
        }
    }

    private fun fetchExpectedSha256(url: String): String? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", "openzeekr-app").build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            parseSha256(resp.body?.string().orEmpty())
        }
    }.getOrNull()

    private fun clearOldApks(dir: File) {
        dir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".apk") || f.name.endsWith(".part")) {
                f.delete()
            }
        }
    }

    // ---- Pure helpers (unit-tested directly) ----

    /** Pick the best phone APK asset from a GitHub Release `assets` JSON array. */
    internal fun selectApkAsset(assets: JsonArray): ApkAsset? {
        data class RawAsset(val name: String, val url: String, val size: Long)
        val items = assets.mapNotNull { el ->
            val o = el.jsonObject
            val name = o["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val url = o["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val size = o["size"]?.jsonPrimitive?.longOrNull ?: 0L
            RawAsset(name, url, size)
        }
        val apks = items.filter { item ->
            val lower = item.name.lowercase(Locale.US)
            lower.endsWith(".apk") && !lower.contains("wear")
        }
        val chosen = apks.firstOrNull { it.name.lowercase(Locale.US).contains("release") }
            ?: apks.firstOrNull()
            ?: return null

        val sha = items.firstOrNull { it.name.equals("${chosen.name}.sha256", ignoreCase = true) }
            ?: items.firstOrNull { it.name.lowercase(Locale.US).endsWith(".sha256") }

        return ApkAsset(
            name = chosen.name,
            downloadUrl = chosen.url,
            sizeBytes = chosen.size,
            sha256Url = sha?.url,
        )
    }

    /** Extract a 64-hex-character SHA-256 hash from a `sha256sum` sidecar file. */
    internal fun parseSha256(text: String): String? {
        val match = Regex("""\b([0-9a-fA-F]{64})\b""").find(text) ?: return null
        return match.groupValues[1].lowercase(Locale.US)
    }

    /** Verify the 4-byte ZIP local-file-header magic (`PK\x03\x04`) required of every APK. */
    internal fun isValidApkMagic(header: ByteArray): Boolean =
        header.size >= 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            header[2] == 0x03.toByte() &&
            header[3] == 0x04.toByte()

    /** Compute lowercase hex SHA-256 of [file]. */
    internal fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
