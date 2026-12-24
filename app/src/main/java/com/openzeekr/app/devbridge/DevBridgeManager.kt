package com.openzeekr.app.devbridge

import android.content.Context
import android.os.Build
import android.util.Base64
import com.openzeekr.app.Deps
import com.openzeekr.app.autosunshade.AutoSunshadeStore
import com.openzeekr.app.autosunshade.SolarCalculator
import com.openzeekr.app.btautosentry.BtAutoSentryLocation
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.carbridge.CarBridgeStore
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.hud.RadxaBridgeClient
import com.openzeekr.app.parkgate.CloudRemoteParkObserver
import com.openzeekr.app.parkgate.ValetModeStore
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.text.SimpleDateFormat
import java.time.ZonedDateTime
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Fast Dev Bridge engine connecting OpenZeekr + Zeekr Shortcut + Radxa Zero 3W + private GitHub
 * `zeekr-debug-logs`:
 *  - Dry-run Sunrise / Covered Trusted Area evaluator (zero Cloud commands sent).
 *  - Live compact `diag_state` car probe (Bluetooth first, `ntfy` fallback).
 *  - Offline-first Debug Bundle queue: saves bundles locally on the phone before uploading,
 *    flushes any un-uploaded phone bundles first on subsequent taps, and auto-deletes local copies
 *    once confirmed on GitHub.
 */
object DevBridgeManager {

    private const val PENDING_DIR_NAME = "dev_bridge_pending_bundles"

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val mediaJson = "application/json; charset=utf-8".toMediaType()
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /** Returns a JSON number for finite doubles or strict RFC-8259 `JsonNull` for null/NaN/Infinity. */
    internal fun finiteDoubleOrNull(value: Double?) =
        if (value != null && value.isFinite()) JsonPrimitive(value) else JsonNull

    data class DryRunResult(
        val jsonObject: JsonObject,
    )

    data class CarProbeResult(
        val transport: String,
        val rawJson: String?,
    )

    data class UploadResult(
        val repoPath: String,
        val htmlUrl: String,
        val sizeKb: Int,
        val includedCarState: Boolean,
        val includedCarDiagJson: Boolean,
        val carDiagBtError: String = "",
        val includedRadxaStatus: Boolean = false,
        val includedRadxaLogs: Boolean = false,
        val radxaSummary: String = "",
        val flushedPendingQueue: Boolean = false,
        val uploadedCount: Int = 1,
        val alreadyOnGithubCount: Int = 0,
        val savedLocallyOnly: Boolean = false,
        val pendingRemaining: Int = 0,
        val uploadError: String = "",
    )

    private val SECRET_PATTERNS = listOf(
        Regex("(?i)(bearer\\s+)[A-Za-z0-9._\\-+/=]+"),
        Regex("(?i)(ghp_[A-Za-z0-9]{10,}|github_pat_[A-Za-z0-9_]{10,})"),
        Regex("(?i)(\"?(?:access_?token|refresh_?token|id_?token|password|passwd|secret|authorization|cookie|x-radxa-key|radxa_key|x-goog-api-key|gemini_api_key)\"?\\s*[:=]\\s*\"?)[^\"\\s,;\\}]+"),
        Regex("AIza[0-9A-Za-z_\\-]{20,}"),
    )

    /** Redacts bearer tokens, GitHub PATs, Gemini API keys, and auth fields from log lines before upload. */
    internal fun scrubSensitiveLine(line: String): String {
        var out = line
        out = SECRET_PATTERNS[0].replace(out) { "${it.groupValues[1]}<REDACTED>" }
        out = SECRET_PATTERNS[1].replace(out, "<REDACTED_GH_TOKEN>")
        out = SECRET_PATTERNS[2].replace(out) { "${it.groupValues[1]}<REDACTED>" }
        out = SECRET_PATTERNS[3].replace(out, "<REDACTED_GEMINI_KEY>")
        return out
    }

    internal fun scrubSensitiveLines(lines: List<String>, maxLines: Int = 250): List<String> =
        lines.takeLast(maxLines.coerceAtLeast(0)).map(::scrubSensitiveLine)

    internal fun buildBundleRepoPath(nowMs: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return "bundles/${fmt.format(Date(nowMs))}_bundle.json"
    }

    internal fun repoPathForLocalFile(fileName: String): String =
        if (fileName.startsWith("bundles/")) fileName else "bundles/$fileName"

    internal fun pendingBundleDir(context: Context): File =
        File(context.applicationContext.filesDir, PENDING_DIR_NAME).apply { mkdirs() }

    /** Lists locally saved pending bundles sorted oldest-first. */
    fun listPendingBundles(context: Context): List<File> =
        listPendingBundlesInDir(pendingBundleDir(context))

    internal fun listPendingBundlesInDir(dir: File): List<File> =
        dir.listFiles { f -> f.isFile && f.name.endsWith("_bundle.json") && f.length() > 0L }
            ?.sortedBy { it.name }
            ?: emptyList()

    /** Number of debug bundles currently waiting on the phone to be uploaded to GitHub. */
    fun pendingBundleCount(context: Context): Int = listPendingBundles(context).size

    internal fun saveBundleLocallyInDir(dir: File, repoPath: String, bytes: ByteArray): File {
        dir.mkdirs()
        val baseName = repoPath.substringAfterLast('/')
        val tmp = File(dir, "$baseName.tmp")
        val target = File(dir, baseName)
        tmp.writeBytes(bytes)
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        return target
    }

    internal fun buildGithubPutBody(message: String, contentBase64: String): String =
        buildJsonObject {
            put("message", message)
            put("content", contentBase64)
        }.toString()

    /**
     * Evaluates the exact Auto-Sunshade `SOLAR_ALARM` decision path (solar elevation, night-trip flag,
     * lock state, covered Trusted Area check with `hadRemoteDriveSinceLocalBt`) WITHOUT sending any command.
     */
    suspend fun runDryRunSunriseCheck(context: Context, deps: Deps): DryRunResult = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val cfg = AutoSunshadeStore.get(appCtx).current()
        val secrets = deps.config.current()
        val status = deps.vehicleState.state.value
        val pos = status?.basicVehicleStatus?.position
        val btConnected = AutoSunshadeStore.get(appCtx).isCarBtCurrentlyConnected(appCtx)
        val hadRemoteDrive = CloudRemoteParkObserver.hadRemoteDriveSinceLocalBt(appCtx)
        val allowPhone = !hadRemoteDrive

        val trustedCar = BtAutoSentryLocation.extractTrustedCarCoords(pos)
        val anyCar = BtAutoSentryLocation.extractAnyValidCarCoords(pos)
        val coords = trustedCar ?: anyCar ?: cfg.cachedLat?.let { lat -> cfg.cachedLon?.let { lat to it } }

        val now = ZonedDateTime.now()
        val solar = SolarCalculator.evaluateByElevation(
            now = now,
            latDeg = coords?.first ?: Double.NaN,
            lonDeg = coords?.second ?: Double.NaN,
            amCloseElevDeg = cfg.amCloseElevDeg,
            pmOpenElevDeg = cfg.pmOpenElevDeg,
        )
        val endingNightKey = AutoSunshadeStore.endingNightOpenPeriodKey(solar.currentPeriodKey)
        val openedByNightTrip = endingNightKey != null && cfg.nightTripOpenedKey == endingNightKey
        val lockStatus = status?.additionalVehicleStatus?.drivingSafetyStatus?.centralLockingStatus
        val skipLockedNoNight = AutoSunshadeStore.shouldSkipParkedLockedSunrise(
            trigger = com.openzeekr.app.autosunshade.TriggerSource.SOLAR_ALARM,
            effectiveAction = SolarCalculator.SunshadeAction.CLOSE,
            isCarBtConnected = btConnected,
            centralLockingStatus = lockStatus,
            openedByNightTrip = openedByNightTrip,
        )
        val zoneVerdict = BtAutoSentryLocation.evaluateCoveredCloseZones(
            context = appCtx,
            status = status,
            zones = secrets.sentryExclusionZones,
            allowPhoneFallback = allowPhone,
            allowUntrustedParkedCarCoords = true,
        )
        val zoneLabel = when (zoneVerdict) {
            is BtAutoSentryLocation.ZoneVerdict.InsideZone -> {
                val covered = AutoSunshadeStore.isZoneCovered(zoneVerdict.zoneName, cfg.coveredZoneNames)
                "Inside '${zoneVerdict.zoneName}' (covered=$covered) via ${zoneVerdict.source}"
            }
            is BtAutoSentryLocation.ZoneVerdict.OutsideZones -> "Outside zones via ${zoneVerdict.source}"
            BtAutoSentryLocation.ZoneVerdict.LocationUnavailable -> "LocationUnavailable"
        }

        val predicted = when {
            !cfg.enabled -> "SKIP (Auto-Sunshade disabled)"
            cfg.managedInCarByShortcut && !openedByNightTrip -> "SKIP (managed in-car, no night trip opened shade)"
            skipLockedNoNight -> "SKIP (parked & locked, no night trip)"
            cfg.skipTrustedAreas && zoneVerdict is BtAutoSentryLocation.ZoneVerdict.InsideZone &&
                AutoSunshadeStore.isZoneCovered(zoneVerdict.zoneName, cfg.coveredZoneNames) ->
                "SKIP (inside covered Trusted Area '${zoneVerdict.zoneName}' via ${zoneVerdict.source})"
            else -> "WOULD SEND SUNSHADE_CLOSE via Cloud"
        }

        val obj = buildJsonObject {
            put("evaluated_at", now.toString())
            put("predicted_sunrise_outcome", predicted)
            put("solar_desired", solar.desiredAction.name)
            put("current_period_key", solar.currentPeriodKey)
            put("managed_in_car", cfg.managedInCarByShortcut)
            put("night_trip_opened_key", cfg.nightTripOpenedKey)
            put("opened_by_night_trip", openedByNightTrip)
            put("bt_connected", btConnected)
            put("lock_status", lockStatus ?: "null")
            put("had_remote_drive_since_local_bt", hadRemoteDrive)
            put("allow_phone_fallback", allowPhone)
            put("cloud_pos_trusted", pos?.posCanBeTrusted?.toString() ?: "null")
            put("cloud_pos_present", anyCar != null)
            put("covered_zone_verdict", zoneLabel)
            put("covered_zone_names", cfg.coveredZoneNames.joinToString(", "))
        }

        DryRunResult(jsonObject = obj)
    }

    /** Probes `zeekr-shortcut-car` for compact live `diag_state` JSON (BT first, ntfy fallback). */
    suspend fun probeCarDiagState(context: Context): CarProbeResult = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val ntfyCfg = SentryNtfyStore.get(appCtx).current()
        if (!SentryNtfyStore.isValidTopic(ntfyCfg.topic)) {
            return@withContext CarProbeResult("none", null)
        }

        if (CarBtBridgeClient.isCarBtLinkActive(appCtx)) {
            CarBtBridgeClient.resetFailureCooldown()
            val btJson = CarBtBridgeClient.requestDiagState(appCtx, ntfyCfg.topic)
            if (!btJson.isNullOrBlank()) {
                return@withContext CarProbeResult("bluetooth", btJson)
            }
        }

        val ntfyJson = SentryNtfyClient.requestDiagState(ntfyCfg.serverUrl, ntfyCfg.topic)
        if (!ntfyJson.isNullOrBlank()) {
            return@withContext CarProbeResult("ntfy", ntfyJson)
        }

        CarProbeResult("none", null)
    }

    private fun isBundlePresentOnGithub(
        targetRepo: String,
        githubToken: String,
        repoPath: String,
    ): Boolean {
        val req = Request.Builder()
            .url("https://api.github.com/repos/$targetRepo/contents/$repoPath")
            .get()
            .header("Accept", "application/vnd.github+json")
            .header("Authorization", "Bearer $githubToken")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "OpenZeekr-DevBridge")
            .build()
        return client.newCall(req).execute().use { resp ->
            when (resp.code) {
                200 -> true
                404 -> false
                else -> {
                    val body = resp.body?.string().orEmpty()
                    val errMsg = runCatching {
                        json.parseToJsonElement(body).jsonObject["message"]?.jsonPrimitive?.content
                    }.getOrNull()
                    error("GitHub check HTTP ${resp.code}${if (!errMsg.isNullOrBlank()) ": $errMsg" else ""}")
                }
            }
        }
    }

    private fun putBundleToGithub(
        targetRepo: String,
        githubToken: String,
        repoPath: String,
        bundleBytes: ByteArray,
    ): Pair<String, Boolean> {
        val contentB64 = Base64.encodeToString(bundleBytes, Base64.NO_WRAP)
        val commitMsg = "debug: upload $repoPath (${(bundleBytes.size + 1023) / 1024} KB)"
        val apiUrl = "https://api.github.com/repos/$targetRepo/contents/$repoPath"
        val reqBody = buildGithubPutBody(commitMsg, contentB64).toRequestBody(mediaJson)

        val req = Request.Builder()
            .url(apiUrl)
            .put(reqBody)
            .header("Accept", "application/vnd.github+json")
            .header("Authorization", "Bearer $githubToken")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "OpenZeekr-DevBridge")
            .build()

        return client.newCall(req).execute().use { resp ->
            val respText = resp.body?.string().orEmpty()
            val fallbackUrl = "https://github.com/$targetRepo/blob/main/$repoPath"
            if (resp.code == 422 && respText.contains("sha", ignoreCase = true)) {
                return@use fallbackUrl to true
            }
            if (!resp.isSuccessful) {
                val errMsg = runCatching {
                    json.parseToJsonElement(respText).jsonObject["message"]?.jsonPrimitive?.content
                }.getOrNull()
                error("GitHub HTTP ${resp.code}${if (!errMsg.isNullOrBlank()) ": $errMsg" else ""}")
            }
            val htmlUrl = runCatching {
                json.parseToJsonElement(respText).jsonObject["content"]?.jsonObject?.get("html_url")?.jsonPrimitive?.content
            }.getOrNull() ?: fallbackUrl
            htmlUrl to false
        }
    }

    /**
     * Offline-safe Debug Bundle upload flow:
     * 1. If there are saved bundles on the phone waiting to be uploaded, checks each against GitHub,
     *    uploads any missing ones, auto-deletes synced phone files, and completes the operation.
     * 2. If the phone queue is empty, collects a fresh bundle (OpenZeekr state + dry-run sunrise +
     *    car `diag_state` + optional full car diagnostics via BT + Radxa Wi-Fi status & logs),
     *    saves it locally on the phone FIRST, and then uploads it to GitHub (auto-deleting the
     *    local copy on success, or leaving it queued on phone if offline/poor signal).
     */
    suspend fun uploadDebugBundle(
        context: Context,
        deps: Deps,
        includeFullCarDiagBt: Boolean,
    ): Result<UploadResult> = withContext(Dispatchers.IO) {
        runCatching {
            val appCtx = context.applicationContext
            val bridgeStore = DevBridgeStore.get(appCtx)
            val bridgeCfg = bridgeStore.current()
            require(bridgeCfg.hasToken) { "Set your GitHub fine-grained token for ${bridgeCfg.targetRepo} first." }

            val pendingDir = pendingBundleDir(appCtx)
            val pendingFiles = listPendingBundlesInDir(pendingDir)

            // Branch A: Pending bundles saved on phone -> flush any not yet present on GitHub and stop.
            if (pendingFiles.isNotEmpty()) {
                var uploadedCount = 0
                var alreadyCount = 0
                var totalUploadedBytes = 0L
                var lastRepoPath = repoPathForLocalFile(pendingFiles.last().name)
                var lastUrl = "https://github.com/${bridgeCfg.targetRepo}/blob/main/$lastRepoPath"

                for (file in pendingFiles) {
                    val repoPath = repoPathForLocalFile(file.name)
                    val stepResult = runCatching {
                        val exists = isBundlePresentOnGithub(bridgeCfg.targetRepo, bridgeCfg.githubToken, repoPath)
                        if (exists) {
                            file.delete()
                            alreadyCount++
                            lastRepoPath = repoPath
                            lastUrl = "https://github.com/${bridgeCfg.targetRepo}/blob/main/$repoPath"
                        } else {
                            val bytes = file.readBytes()
                            val (url, alreadyExisted) = putBundleToGithub(
                                targetRepo = bridgeCfg.targetRepo,
                                githubToken = bridgeCfg.githubToken,
                                repoPath = repoPath,
                                bundleBytes = bytes,
                            )
                            file.delete()
                            if (alreadyExisted) {
                                alreadyCount++
                            } else {
                                uploadedCount++
                                totalUploadedBytes += bytes.size
                            }
                            lastRepoPath = repoPath
                            lastUrl = url
                        }
                    }
                    if (stepResult.isFailure) {
                        val errMsg = stepResult.exceptionOrNull()?.message ?: "network error"
                        val remaining = listPendingBundlesInDir(pendingDir).size
                        Logx.w(
                            "devbridge",
                            "Pending bundle queue paused ($uploadedCount uploaded, $remaining saved on phone): $errMsg",
                        )
                        val kb = ((totalUploadedBytes + 1023L) / 1024L).toInt().coerceAtLeast(0)
                        return@runCatching UploadResult(
                            repoPath = lastRepoPath,
                            htmlUrl = lastUrl,
                            sizeKb = kb,
                            includedCarState = false,
                            includedCarDiagJson = false,
                            flushedPendingQueue = true,
                            uploadedCount = uploadedCount,
                            alreadyOnGithubCount = alreadyCount,
                            savedLocallyOnly = true,
                            pendingRemaining = remaining,
                            uploadError = errMsg,
                        )
                    }
                }

                val kb = ((totalUploadedBytes + 1023L) / 1024L).toInt().coerceAtLeast(0)
                val summary = if (uploadedCount > 0) {
                    "Uploaded $uploadedCount saved bundle(s) ($kb KB)"
                } else {
                    "Cleared $alreadyCount already-uploaded bundle(s) from phone"
                }
                bridgeStore.recordUpload(lastRepoPath, summary, System.currentTimeMillis())
                Logx.d("devbridge", summary)
                return@runCatching UploadResult(
                    repoPath = lastRepoPath,
                    htmlUrl = lastUrl,
                    sizeKb = kb,
                    includedCarState = false,
                    includedCarDiagJson = false,
                    flushedPendingQueue = true,
                    uploadedCount = uploadedCount,
                    alreadyOnGithubCount = alreadyCount,
                    savedLocallyOnly = false,
                    pendingRemaining = 0,
                )
            }

            // Branch B: No pending bundles on phone -> collect fresh bundle, save locally FIRST, then upload.
            val nowMs = System.currentTimeMillis()
            val dryRun = runDryRunSunriseCheck(appCtx, deps)
            val carProbe = probeCarDiagState(appCtx)

            // Fast non-blocking Radxa Wi-Fi capture over 10.0.0.1:8765 (0 BT airtime used),
            // falling back automatically to any Radxa logs snapshot saved on the phone earlier.
            val liveRadxaStatus = RadxaBridgeClient.fetchStatus(appCtx, timeoutMs = 2_000L).getOrNull()
            val liveRadxaLogs = if (liveRadxaStatus != null) {
                RadxaBridgeClient.fetchLogs(appCtx, timeoutMs = 2_500L).getOrNull()
            } else {
                null
            }
            val savedRadxaSnap = if (liveRadxaStatus == null) {
                RadxaBridgeClient.loadSavedLogsSnapshot(appCtx)
            } else {
                null
            }
            val radxaStatus = liveRadxaStatus ?: savedRadxaSnap?.status
            val radxaLogsRaw = liveRadxaLogs ?: savedRadxaSnap?.rawLogs
            val radxaSource = when {
                liveRadxaStatus != null -> "live_wifi"
                savedRadxaSnap != null -> "saved_on_phone"
                else -> "offline"
            }
            val radxaLogLines = radxaLogsRaw
                ?.lineSequence()
                ?.map { it.trimEnd() }
                ?.filter { it.isNotEmpty() }
                ?.toList()
                ?.let { scrubSensitiveLines(it, maxLines = 400) }
                ?: emptyList()
            val radxaSummary = if (radxaStatus != null) {
                val tempStr = radxaStatus.cpuTempC?.let { String.format(Locale.US, "%.1f°C", it) } ?: "—"
                val srcLabel = if (radxaSource == "saved_on_phone") "saved on phone" else "live Wi-Fi"
                "included via $srcLabel (v${radxaStatus.version}, CPU $tempStr, ${radxaLogLines.size} log lines)"
            } else {
                "offline"
            }

            val ntfyCfg = SentryNtfyStore.get(appCtx).current()
            var fullCarDiagRaw: String? = null
            var carDiagBtError = ""
            if (includeFullCarDiagBt) {
                if (!SentryNtfyStore.isValidTopic(ntfyCfg.topic)) {
                    carDiagBtError = "ntfy topic not configured"
                } else if (!CarBtBridgeClient.isCarBtLinkActive(appCtx)) {
                    carDiagBtError = "Car Bluetooth not connected"
                } else {
                    CarBtBridgeClient.resetFailureCooldown()
                    val res = CarBtBridgeClient.requestDiagnosticsJson(appCtx, ntfyCfg.topic)
                    if (res != null && res.jsonBytes.isNotEmpty()) {
                        fullCarDiagRaw = String(res.jsonBytes, Charsets.UTF_8)
                    } else {
                        carDiagBtError = CarBtBridgeClient.lastErrorDetail().ifBlank { "transfer failed" }
                    }
                }
            }

            val pkgInfo = runCatching { appCtx.packageManager.getPackageInfo(appCtx.packageName, 0) }.getOrNull()
            val sunCfg = AutoSunshadeStore.get(appCtx).current()
            val btCfg = BtAutoSentryStore.get(appCtx).current()
            val valetCfg = ValetModeStore.get(appCtx).current()
            val carBridge = CarBridgeStore.get(appCtx)
            val liveCar = carBridge.currentLiveStatus()
            val secrets = deps.config.current()
            val status = deps.vehicleState.state.value
            val rawLogs = Logx.lines.value.ifEmpty { Logx.opsLinesSnapshot() }
            val scrubbedLogs = scrubSensitiveLines(rawLogs, maxLines = 250)

            val bundleObj = buildJsonObject {
                put("schema_version", 2)
                put("generated_at_ms", nowMs)
                put("meta", buildJsonObject {
                    put("openzeekr_version", pkgInfo?.versionName ?: "?")
                    put("android_release", Build.VERSION.RELEASE ?: "?")
                    put("android_sdk", Build.VERSION.SDK_INT)
                    put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                })
                put("sunrise_dry_run", dryRun.jsonObject)
                put("automations", buildJsonObject {
                    put("auto_sunshade", buildJsonObject {
                        put("enabled", sunCfg.enabled)
                        put("managed_in_car", sunCfg.managedInCarByShortcut)
                        put("skip_trusted_areas", sunCfg.skipTrustedAreas)
                        put("covered_zones", sunCfg.coveredZoneNames.joinToString(", "))
                        put("night_trip_opened_key", sunCfg.nightTripOpenedKey)
                        put("last_completed_period_key", sunCfg.lastCompletedPeriodKey)
                        put("parked_skipped_sunrise_key", sunCfg.parkedSkippedSunriseKey)
                        put("last_action_summary", sunCfg.lastActionSummary)
                        put("last_action_at_ms", sunCfg.lastActionAtMs)
                    })
                    put("bt_auto_sentry", buildJsonObject {
                        put("enabled", btCfg.enabled)
                        put("bt_link_active", CarBtBridgeClient.isCarBtLinkActive(appCtx))
                        put("bt_last_error", CarBtBridgeClient.lastErrorDetail())
                        put("last_local_bt_ms", CloudRemoteParkObserver.lastLocalBtActivityMs(appCtx))
                        put("had_remote_drive_since_local_bt", CloudRemoteParkObserver.hadRemoteDriveSinceLocalBt(appCtx))
                    })
                    put("valet", buildJsonObject {
                        put("active", valetCfg.isValetActive)
                        put("geofence_radius_m", carBridge.current().valetGeofenceRadiusM)
                    })
                    put("trusted_zones", buildJsonArray {
                        secrets.sentryExclusionZones.forEach { z ->
                            add(buildJsonObject {
                                put("name", z.name)
                                put("lat", z.lat)
                                put("lng", z.lng)
                                put("radius_m", z.radiusMeters)
                                put("covered", AutoSunshadeStore.isZoneCovered(z.name, sunCfg.coveredZoneNames))
                            })
                        }
                    })
                    put("cloud_status_summary", buildJsonObject {
                        put("update_time", status?.updateTime ?: 0L)
                        put("park_time_ms", status?.parkTimeMs ?: 0L)
                        put("pos_trusted", status?.basicVehicleStatus?.position?.posCanBeTrusted?.toString() ?: "null")
                        put("pos_lat", finiteDoubleOrNull(status?.basicVehicleStatus?.position?.latitude))
                        put("pos_lng", finiteDoubleOrNull(status?.basicVehicleStatus?.position?.longitude))
                        put("lock_status", status?.additionalVehicleStatus?.drivingSafetyStatus?.centralLockingStatus?.toString() ?: "null")
                        put("odometer", status?.additionalVehicleStatus?.maintenanceStatus?.odometer?.toString() ?: "null")
                        put("soc", status?.additionalVehicleStatus?.electricVehicleStatus?.chargeLevel?.toString() ?: "null")
                    })
                    put("car_bridge_live", buildJsonObject {
                        put("received_at_ms", liveCar?.receivedAtMs ?: 0L)
                        put("lat", finiteDoubleOrNull(liveCar?.lat))
                        put("lon", finiteDoubleOrNull(liveCar?.lon))
                        put("sentry", liveCar?.sentry ?: -1)
                        put("recording", liveCar?.recording == true)
                    })
                })
                put("radxa_source", radxaSource)
                if (savedRadxaSnap != null) {
                    put("radxa_captured_at_ms", savedRadxaSnap.capturedAtMs)
                }
                if (radxaStatus != null) {
                    put("radxa_status", buildJsonObject {
                        put("version", radxaStatus.version)
                        put("git_sha", radxaStatus.gitSha)
                        put("binary_sha256", radxaStatus.binarySha256)
                        put("uptime_sec", radxaStatus.uptimeSec)
                        put("cpu_temp_c", finiteDoubleOrNull(radxaStatus.cpuTempC))
                        put("bt_connected", radxaStatus.btConnected)
                        put("stream_active", radxaStatus.streamActive)
                        put("mode", radxaStatus.mode)
                        put("bitrate_kbps", radxaStatus.bitrateKbps)
                        put("fps", finiteDoubleOrNull(radxaStatus.fps))
                        put("kbps", radxaStatus.kbps)
                        put("drops", radxaStatus.drops)
                        put("jpeg_quality", radxaStatus.jpegQuality)
                        put("last_ota_status", radxaStatus.lastOtaStatus)
                    })
                }
                if (radxaLogLines.isNotEmpty()) {
                    put("radxa_log_tail", JsonArray(radxaLogLines.map { JsonPrimitive(it) }))
                }
                put("car_diag_state_transport", carProbe.transport)
                carProbe.rawJson?.let { raw ->
                    val parsed = runCatching { json.parseToJsonElement(raw) }.getOrNull()
                    if (parsed != null) put("car_diag_state", parsed) else put("car_diag_state_raw", raw)
                }
                if (fullCarDiagRaw != null) {
                    val parsed = runCatching { json.parseToJsonElement(fullCarDiagRaw) }.getOrNull()
                    if (parsed != null) put("car_full_diagnostics", parsed) else put("car_full_diagnostics_raw", fullCarDiagRaw)
                }
                DevBridgeSelfTest.lastResultJson()?.let { put("last_self_test", it) }
                val jarvisMicGranted = androidx.core.content.ContextCompat.checkSelfPermission(
                    appCtx,
                    android.Manifest.permission.RECORD_AUDIO,
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                put(
                    "jarvis_voice",
                    com.openzeekr.app.voice.JarvisDebugTrace.toBundleJson(
                        com.openzeekr.app.voice.VoiceAssistantStore.get(appCtx).current(),
                        jarvisMicGranted,
                    ),
                )
                put("openzeekr_logs_tail", JsonArray(scrubbedLogs.map { JsonPrimitive(it) }))
            }

            val bundleBytes = json.encodeToString(JsonObject.serializer(), bundleObj).toByteArray(Charsets.UTF_8)
            val repoPath = buildBundleRepoPath(nowMs)
            val kb = ((bundleBytes.size + 1023) / 1024).coerceAtLeast(1)

            // Persist to phone FIRST so poor garage cellular signal never loses a collected bundle.
            val localFile = saveBundleLocallyInDir(pendingDir, repoPath, bundleBytes)
            if (savedRadxaSnap != null) {
                RadxaBridgeClient.deleteSavedLogsSnapshot(appCtx)
            }
            Logx.d("devbridge", "Saved debug bundle locally: ${localFile.name} ($kb KB)")

            val uploadAttempt = runCatching {
                putBundleToGithub(
                    targetRepo = bridgeCfg.targetRepo,
                    githubToken = bridgeCfg.githubToken,
                    repoPath = repoPath,
                    bundleBytes = bundleBytes,
                )
            }

            if (uploadAttempt.isFailure) {
                val errMsg = uploadAttempt.exceptionOrNull()?.message ?: "network unreachable"
                val remaining = listPendingBundlesInDir(pendingDir).size
                Logx.w(
                    "devbridge",
                    "Bundle saved to phone (${localFile.name}, $kb KB) but wasn't uploaded ($errMsg) — will upload next time Upload is pressed",
                )
                return@runCatching UploadResult(
                    repoPath = repoPath,
                    htmlUrl = "",
                    sizeKb = kb,
                    includedCarState = carProbe.rawJson != null,
                    includedCarDiagJson = fullCarDiagRaw != null,
                    carDiagBtError = carDiagBtError,
                    includedRadxaStatus = radxaStatus != null,
                    includedRadxaLogs = radxaLogLines.isNotEmpty(),
                    radxaSummary = radxaSummary,
                    flushedPendingQueue = false,
                    uploadedCount = 0,
                    savedLocallyOnly = true,
                    pendingRemaining = remaining,
                    uploadError = errMsg,
                )
            }

            // Confirmed on GitHub -> auto-delete local copy from phone.
            localFile.delete()
            val (htmlUrl, _) = uploadAttempt.getOrThrow()
            val summary = "Uploaded $repoPath ($kb KB)"
            bridgeStore.recordUpload(repoPath, summary, nowMs)
            Logx.d("devbridge", summary)
            UploadResult(
                repoPath = repoPath,
                htmlUrl = htmlUrl,
                sizeKb = kb,
                includedCarState = carProbe.rawJson != null,
                includedCarDiagJson = fullCarDiagRaw != null,
                carDiagBtError = carDiagBtError,
                includedRadxaStatus = radxaStatus != null,
                includedRadxaLogs = radxaLogLines.isNotEmpty(),
                radxaSummary = radxaSummary,
                flushedPendingQueue = false,
                uploadedCount = 1,
                savedLocallyOnly = false,
                pendingRemaining = 0,
            )
        }
    }
}
