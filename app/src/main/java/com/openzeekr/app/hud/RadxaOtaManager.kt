package com.openzeekr.app.hud

import android.content.Context
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Offline-friendly 2-step Radxa Zero 3W OTA manager:
 *  1. [downloadLatestToPhone] downloads `radxa-bt-hud-arm64` + `.sha256` from GitHub Releases
 *     while online (5G / home Wi-Fi), verifies SHA-256 + AArch64 ELF header, and stores it
 *     persistently in `filesDir/radxa_ota/`.
 *  2. [transferSavedToRadxa] validates the saved binary (and checks it matches the latest
 *     release whenever internet is reachable), pushes it to `http://10.0.0.1:8765/ota` over
 *     5 GHz Wi-Fi, verifies the restarted Radxa reports the new SHA-256, and auto-deletes the
 *     phone copy once installed.
 */
object RadxaOtaManager {

    private const val TAG = "radxa_ota"
    private const val REPO = "danielnzlz01/zeekr-shortcut-car"
    private const val ASSET_NAME = "radxa-bt-hud-arm64"
    private const val SHA_ASSET_NAME = "radxa-bt-hud-arm64.sha256"
    private const val DIR_NAME = "radxa_ota"
    private const val BIN_FILE = "radxa-bt-hud-arm64"
    private const val META_FILE = "radxa-bt-hud-arm64.meta.json"
    private const val MIN_BYTES = 512L * 1024L
    private const val MAX_BYTES = 12L * 1024L * 1024L

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val internetClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .build()
    }

    data class RemoteAsset(
        val releaseTag: String,
        val releaseName: String,
        val downloadUrl: String,
        val sizeBytes: Long,
        val sha256: String?,
    )

    data class SavedUpdate(
        val file: File,
        val sha256: String,
        val releaseTag: String,
        val releaseName: String,
        val sizeBytes: Long,
        val downloadedAtMs: Long,
    ) {
        val shortSha: String get() = sha256.take(8)
        val sizeMbText: String get() = String.format(java.util.Locale.US, "%.2f MB", sizeBytes / (1024.0 * 1024.0))
    }

    data class DownloadResult(
        val alreadyLatest: Boolean,
        val saved: SavedUpdate,
    )

    data class TransferResult(
        val alreadyUpToDate: Boolean,
        val installedSha256: String,
        val deletedLocalCopy: Boolean,
        val message: String,
    )

    private fun otaDir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }

    /** Returns the verified saved update on the phone, or `null` if none / corrupted. */
    fun getSavedUpdate(context: Context): SavedUpdate? {
        val dir = otaDir(context)
        val bin = File(dir, BIN_FILE)
        val meta = File(dir, META_FILE)
        if (!bin.isFile || !meta.isFile || bin.length() < MIN_BYTES) return null
        return runCatching {
            val obj = json.parseToJsonElement(meta.readText(Charsets.UTF_8)).jsonObject
            val sha = obj["sha256"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            if (sha.length != 64) return null
            SavedUpdate(
                file = bin,
                sha256 = sha,
                releaseTag = obj["release_tag"]?.jsonPrimitive?.contentOrNull ?: "dev-latest",
                releaseName = obj["release_name"]?.jsonPrimitive?.contentOrNull ?: "Radxa update",
                sizeBytes = obj["size_bytes"]?.jsonPrimitive?.longOrNull ?: bin.length(),
                downloadedAtMs = obj["downloaded_at_ms"]?.jsonPrimitive?.longOrNull ?: bin.lastModified(),
            )
        }.getOrNull()
    }

    fun deleteSavedUpdate(context: Context): Boolean {
        val dir = otaDir(context)
        val binDeleted = File(dir, BIN_FILE).let { !it.exists() || it.delete() }
        val metaDeleted = File(dir, META_FILE).let { !it.exists() || it.delete() }
        File(dir, "$BIN_FILE.part").delete()
        return binDeleted && metaDeleted
    }

    internal fun parseSha256Sidecar(raw: String): String? {
        val token = raw.trim().split(Regex("\\s+")).firstOrNull()?.lowercase().orEmpty()
        return if (token.length == 64 && token.all { it in '0'..'9' || it in 'a'..'f' }) token else null
    }

    internal fun validateAarch64ElfHeader(header: ByteArray): Boolean {
        if (header.size < 20) return false
        if (header[0] != 0x7F.toByte() || header[1] != 'E'.code.toByte() ||
            header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte()
        ) return false
        if (header[4].toInt() != 2 || header[5].toInt() != 1) return false
        val machine = (header[18].toInt() and 0xFF) or ((header[19].toInt() and 0xFF) shl 8)
        return machine == 183
    }

    internal fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun preferDevChannel(context: Context): Boolean {
        val ver = runCatching {
            context.applicationContext.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        }.getOrDefault("")
        return ver.contains("dev", ignoreCase = true)
    }

    /** Queries GitHub Releases for `radxa-bt-hud-arm64` (+ optional `.sha256` sidecar). */
    suspend fun fetchLatestReleaseAsset(
        context: Context,
        timeoutSec: Long = 10L,
    ): Result<RemoteAsset> = withContext(Dispatchers.IO) {
        runCatching {
            val client = internetClient.newBuilder()
                .connectTimeout(timeoutSec, TimeUnit.SECONDS)
                .readTimeout(timeoutSec, TimeUnit.SECONDS)
                .build()
            val endpoints = if (preferDevChannel(context)) {
                listOf(
                    "https://api.github.com/repos/$REPO/releases/tags/dev-latest",
                    "https://api.github.com/repos/$REPO/releases/latest",
                )
            } else {
                listOf(
                    "https://api.github.com/repos/$REPO/releases/latest",
                    "https://api.github.com/repos/$REPO/releases/tags/dev-latest",
                )
            }
            var lastError: String = "No Radxa binary asset found on GitHub Releases"
            for (url in endpoints) {
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "OpenZeekr-RadxaOTA")
                    .get()
                    .build()
                val res = runCatching {
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            lastError = "GitHub HTTP ${resp.code} ($url)"
                            return@use null
                        }
                        val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                        val tag = obj["tag_name"]?.jsonPrimitive?.contentOrNull ?: "dev-latest"
                        val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: tag
                        val assets = obj["assets"]?.jsonArray ?: return@use null
                        var binUrl: String? = null
                        var binSize = 0L
                        var shaUrl: String? = null
                        for (el in assets) {
                            val a = el.jsonObject
                            val aName = a["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            val dl = a["browser_download_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            if (aName == ASSET_NAME && dl.isNotBlank()) {
                                binUrl = dl
                                binSize = a["size"]?.jsonPrimitive?.longOrNull ?: 0L
                            } else if (aName == SHA_ASSET_NAME && dl.isNotBlank()) {
                                shaUrl = dl
                            }
                        }
                        if (binUrl == null) {
                            lastError = "Release $tag does not include $ASSET_NAME"
                            return@use null
                        }
                        val remoteSha = shaUrl?.let { sUrl ->
                            runCatching {
                                val sReq = Request.Builder().url(sUrl).header("User-Agent", "OpenZeekr-RadxaOTA").get().build()
                                client.newCall(sReq).execute().use { sr ->
                                    if (sr.isSuccessful) parseSha256Sidecar(sr.body?.string().orEmpty()) else null
                                }
                            }.getOrNull()
                        }
                        RemoteAsset(
                            releaseTag = tag,
                            releaseName = name,
                            downloadUrl = binUrl,
                            sizeBytes = binSize,
                            sha256 = remoteSha,
                        )
                    }
                }.onFailure { lastError = it.message ?: it.javaClass.simpleName }.getOrNull()
                if (res != null) return@runCatching res
            }
            error(lastError)
        }
    }

    /**
     * Step 1 (online): downloads the latest `radxa-bt-hud-arm64`, verifies SHA-256 + AArch64 ELF,
     * and persists it on the phone until transferred to the Radxa in the car.
     */
    suspend fun downloadLatestToPhone(
        context: Context,
        onStatus: (String) -> Unit = {},
    ): Result<DownloadResult> = withContext(Dispatchers.IO) {
        runCatching {
            onStatus("Checking latest Radxa build on GitHub...")
            val asset = fetchLatestReleaseAsset(context).getOrThrow()

            val existing = getSavedUpdate(context)
            if (existing != null && asset.sha256 != null && existing.sha256 == asset.sha256) {
                val diskSha = runCatching { computeSha256(existing.file) }.getOrNull()
                if (diskSha == asset.sha256) {
                    return@runCatching DownloadResult(alreadyLatest = true, saved = existing)
                }
            }

            onStatus("Downloading ${asset.releaseName}...")
            val dir = otaDir(context)
            val part = File(dir, "$BIN_FILE.part")
            val dest = File(dir, BIN_FILE)
            val meta = File(dir, META_FILE)
            part.delete()

            val req = Request.Builder()
                .url(asset.downloadUrl)
                .header("User-Agent", "OpenZeekr-RadxaOTA")
                .get()
                .build()

            val md = MessageDigest.getInstance("SHA-256")
            val header = ByteArray(20)
            var headerFilled = 0
            var totalBytes = 0L

            internetClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("Download HTTP ${resp.code}")
                }
                val body = resp.body ?: error("Empty download body")
                body.byteStream().use { input ->
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            if (headerFilled < header.size) {
                                val take = (header.size - headerFilled).coerceAtMost(n)
                                System.arraycopy(buf, 0, header, headerFilled, take)
                                headerFilled += take
                            }
                            md.update(buf, 0, n)
                            out.write(buf, 0, n)
                            totalBytes += n
                            if (totalBytes > MAX_BYTES) {
                                error("Downloaded binary exceeds 12 MB limit")
                            }
                        }
                        out.fd.sync()
                    }
                }
            }

            if (totalBytes < MIN_BYTES) {
                part.delete()
                error("Downloaded binary too small ($totalBytes bytes)")
            }
            if (!validateAarch64ElfHeader(header)) {
                part.delete()
                error("Downloaded file is not a valid ARM64 ELF binary")
            }
            val actualSha = md.digest().joinToString("") { "%02x".format(it) }
            if (asset.sha256 != null && actualSha != asset.sha256) {
                part.delete()
                error("SHA-256 mismatch (expected ${asset.sha256.take(12)}, got ${actualSha.take(12)})")
            }

            if (dest.exists()) dest.delete()
            if (!part.renameTo(dest)) {
                part.copyTo(dest, overwrite = true)
                part.delete()
            }

            val nowMs = System.currentTimeMillis()
            val metaObj = buildJsonObject {
                put("sha256", actualSha)
                put("release_tag", asset.releaseTag)
                put("release_name", asset.releaseName)
                put("size_bytes", totalBytes)
                put("downloaded_at_ms", nowMs)
            }
            meta.writeText(metaObj.toString(), Charsets.UTF_8)

            val saved = SavedUpdate(
                file = dest,
                sha256 = actualSha,
                releaseTag = asset.releaseTag,
                releaseName = asset.releaseName,
                sizeBytes = totalBytes,
                downloadedAtMs = nowMs,
            )
            Logx.d(TAG, "Saved Radxa update to phone: ${saved.releaseName} (${saved.shortSha}, ${saved.sizeMbText})")
            DownloadResult(alreadyLatest = false, saved = saved)
        }
    }

    /**
     * Step 2 (in car on `aa-proxy` Wi-Fi): checks saved update, verifies it matches latest when
     * internet is available, pushes to `10.0.0.1:8765/ota`, verifies Radxa booted the new binary,
     * and auto-deletes the local phone copy.
     */
    suspend fun transferSavedToRadxa(
        context: Context,
        onStatus: (String) -> Unit = {},
    ): Result<TransferResult> = withContext(Dispatchers.IO) {
        runCatching {
            val saved = getSavedUpdate(context)
                ?: error("No Radxa update saved on phone. Tap Download Radxa Update first.")

            val diskSha = computeSha256(saved.file)
            if (diskSha != saved.sha256) {
                deleteSavedUpdate(context)
                error("Saved Radxa binary failed local integrity check and was cleared. Please download again.")
            }

            // If internet is available, verify our saved binary still matches the latest release.
            onStatus("Checking if saved update matches latest release...")
            val remoteCheck = fetchLatestReleaseAsset(context, timeoutSec = 4L).getOrNull()
            if (remoteCheck?.sha256 != null && remoteCheck.sha256 != saved.sha256) {
                error(
                    "Saved update (${saved.shortSha}) is older than latest GitHub build " +
                        "(${remoteCheck.sha256.take(8)}). Tap Download Radxa Update first.",
                )
            }

            onStatus("Checking Radxa at 10.0.0.1...")
            val beforeStatus = RadxaBridgeClient.fetchStatus(context).getOrElse {
                error("Radxa unreachable at 10.0.0.1 (connect to aa-proxy Wi-Fi). Saved update kept on phone.")
            }

            if (beforeStatus.binarySha256.equals(saved.sha256, ignoreCase = true)) {
                val deleted = deleteSavedUpdate(context)
                return@runCatching TransferResult(
                    alreadyUpToDate = true,
                    installedSha256 = saved.sha256,
                    deletedLocalCopy = deleted,
                    message = "Radxa is already running ${saved.shortSha} — cleaned up phone copy.",
                )
            }

            onStatus("Uploading ${saved.sizeMbText} to Radxa over 5 GHz Wi-Fi...")
            RadxaBridgeClient.pushOta(context, saved.file, saved.sha256).getOrThrow()

            onStatus("Radxa restarting & verifying new binary...")
            var confirmed = false
            var rollbackReason = ""
            repeat(12) {
                delay(1_250L)
                val after = RadxaBridgeClient.fetchStatus(context).getOrNull()
                if (after != null) {
                    if (after.binarySha256.equals(saved.sha256, ignoreCase = true)) {
                        confirmed = true
                        return@repeat
                    }
                    if (after.lastOtaStatus.startsWith("rolled_back:")) {
                        rollbackReason = after.lastOtaStatus
                        return@repeat
                    }
                }
            }

            if (rollbackReason.isNotBlank()) {
                error("Radxa rolled back the update automatically ($rollbackReason). Saved copy kept on phone.")
            }
            if (!confirmed) {
                error("Radxa did not confirm ${saved.shortSha} within 15s (check status once reconnected). Saved copy kept on phone.")
            }

            val deleted = deleteSavedUpdate(context)
            val msg = "Updated Radxa to ${saved.shortSha} and deleted phone copy."
            Logx.d(TAG, msg)
            TransferResult(
                alreadyUpToDate = false,
                installedSha256 = saved.sha256,
                deletedLocalCopy = deleted,
                message = msg,
            )
        }
    }
}
