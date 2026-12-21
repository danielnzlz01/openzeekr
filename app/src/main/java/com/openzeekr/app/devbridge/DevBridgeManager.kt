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
import com.openzeekr.app.parkgate.CloudRemoteParkObserver
import com.openzeekr.app.parkgate.ValetModeStore
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import java.text.SimpleDateFormat
import java.time.ZonedDateTime
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Fast Dev Bridge engine connecting OpenZeekr + Zeekr Shortcut + private GitHub `zeekr-debug-logs`:
 *  - Dry-run Sunrise / Covered Trusted Area evaluator (zero Cloud commands sent).
 *  - Live compact `diag_state` car probe (Bluetooth first, `ntfy` fallback).
 *  - 1-tap PII/token-scrubbed Debug Bundle upload directly to GitHub Contents API.
 */
object DevBridgeManager {

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val mediaJson = "application/json; charset=utf-8".toMediaType()
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    data class DryRunResult(
        val summaryText: String,
        val jsonObject: JsonObject,
    )

    data class CarProbeResult(
        val transport: String,
        val rawJson: String?,
        val summaryText: String,
    )

    data class UploadResult(
        val repoPath: String,
        val htmlUrl: String,
        val sizeKb: Int,
        val includedCarState: Boolean,
        val includedCarDiagJson: Boolean,
        val carDiagBtError: String = "",
    )

    private val SECRET_PATTERNS = listOf(
        Regex("(?i)(bearer\\s+)[A-Za-z0-9._\\-+/=]+"),
        Regex("(?i)(ghp_[A-Za-z0-9]{10,}|github_pat_[A-Za-z0-9_]{10,})"),
        Regex("(?i)(\"?(?:access_?token|refresh_?token|id_?token|password|passwd|secret|authorization|cookie)\"?\\s*[:=]\\s*\"?)[^\"\\s,;\\}]+"),
    )

    /** Redacts bearer tokens, GitHub PATs, and auth fields from log lines before upload. */
    internal fun scrubSensitiveLine(line: String): String {
        var out = line
        out = SECRET_PATTERNS[0].replace(out) { "${it.groupValues[1]}<REDACTED>" }
        out = SECRET_PATTERNS[1].replace(out, "<REDACTED_GH_TOKEN>")
        out = SECRET_PATTERNS[2].replace(out) { "${it.groupValues[1]}<REDACTED>" }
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

        val summary = buildString {
            appendLine("Outcome: $predicted")
            appendLine("Zone: $zoneLabel")
            appendLine("Cloud GPS: present=${anyCar != null}, posCanBeTrusted=${pos?.posCanBeTrusted}")
            appendLine("Flags: bt=$btConnected, remoteDrive=$hadRemoteDrive, nightTrip=$openedByNightTrip, lock=$lockStatus")
            append("Solar: ${solar.desiredAction} (${solar.currentPeriodKey})")
        }
        DryRunResult(summaryText = summary, jsonObject = obj)
    }

    /** Probes `zeekr-shortcut-car` for compact live `diag_state` JSON (BT first, ntfy fallback). */
    suspend fun probeCarDiagState(context: Context): CarProbeResult = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val ntfyCfg = SentryNtfyStore.get(appCtx).current()
        if (!SentryNtfyStore.isValidTopic(ntfyCfg.topic)) {
            return@withContext CarProbeResult("none", null, "Configure ntfy topic in Sentry Alerts first.")
        }

        if (CarBtBridgeClient.isCarBtLinkActive(appCtx)) {
            CarBtBridgeClient.resetFailureCooldown()
            val btJson = CarBtBridgeClient.requestDiagState(appCtx, ntfyCfg.topic)
            if (!btJson.isNullOrBlank()) {
                return@withContext CarProbeResult("bluetooth", btJson, formatDiagStateSummary("Bluetooth", btJson))
            }
        }

        val ntfyJson = SentryNtfyClient.requestDiagState(ntfyCfg.serverUrl, ntfyCfg.topic)
        if (!ntfyJson.isNullOrBlank()) {
            return@withContext CarProbeResult("ntfy", ntfyJson, formatDiagStateSummary("ntfy", ntfyJson))
        }

        val btErr = CarBtBridgeClient.lastErrorDetail().takeIf { it.isNotBlank() }
        val msg = if (btErr != null) {
            "Car unreachable (BT: $btErr; ntfy timed out — car may be asleep)."
        } else {
            "Car unreachable via BT or ntfy (car may be asleep or on older Zeekr Shortcut < v4.25.5.52)."
        }
        CarProbeResult("none", null, msg)
    }

    private fun formatDiagStateSummary(transport: String, rawJson: String): String = runCatching {
        val obj = json.parseToJsonElement(rawJson).jsonObject
        val ver = obj["app_version"]?.jsonPrimitive?.content ?: "?"
        val screen = obj["screen"]?.jsonObject
        val cam = obj["camera"]?.jsonObject
        val mirror = obj["mirror"]?.jsonObject
        val sentry = obj["sentry"]?.jsonObject
        buildString {
            appendLine("Via $transport • Zeekr Shortcut $ver")
            appendLine("Screen: dark=${screen?.get("dark")}, parked=${screen?.get("parked")}, slept=${screen?.get("head_unit_slept")}")
            appendLine("Camera: ${cam?.get("dark_state")?.jsonPrimitive?.content ?: cam?.get("recording")}")
            appendLine("Mirror: running=${mirror?.get("running")}, saved=(${mirror?.get("saved_x")},${mirror?.get("saved_y")}), hasPos=${mirror?.get("has_saved_pos")}")
            append("Sentry: ${sentry?.get("mode_token")?.jsonPrimitive?.content ?: "?"} (raw=${sentry?.get("mode_raw")})")
        }
    }.getOrElse { "Via $transport:\n${rawJson.take(400)}" }

    /**
     * Collects OpenZeekr state + dry-run sunrise verdict + scrubbed logs + live car `diag_state`
     * (plus optional full car Diagnostics JSON via BT) and uploads to `danielnzlz01/zeekr-debug-logs`.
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

            val nowMs = System.currentTimeMillis()
            val dryRun = runDryRunSunriseCheck(appCtx, deps)
            val carProbe = probeCarDiagState(appCtx)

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
                put("schema_version", 1)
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
                        put("pos_lat", status?.basicVehicleStatus?.position?.latitude ?: Double.NaN)
                        put("pos_lng", status?.basicVehicleStatus?.position?.longitude ?: Double.NaN)
                        put("lock_status", status?.additionalVehicleStatus?.drivingSafetyStatus?.centralLockingStatus?.toString() ?: "null")
                        put("odometer", status?.additionalVehicleStatus?.maintenanceStatus?.odometer?.toString() ?: "null")
                        put("soc", status?.additionalVehicleStatus?.electricVehicleStatus?.chargeLevel?.toString() ?: "null")
                    })
                    put("car_bridge_live", buildJsonObject {
                        put("received_at_ms", liveCar?.receivedAtMs ?: 0L)
                        put("lat", liveCar?.lat ?: Double.NaN)
                        put("lon", liveCar?.lon ?: Double.NaN)
                        put("sentry", liveCar?.sentry ?: -1)
                        put("recording", liveCar?.recording == true)
                    })
                })
                put("car_diag_state_transport", carProbe.transport)
                carProbe.rawJson?.let { raw ->
                    val parsed = runCatching { json.parseToJsonElement(raw) }.getOrNull()
                    if (parsed != null) put("car_diag_state", parsed) else put("car_diag_state_raw", raw)
                }
                if (fullCarDiagRaw != null) {
                    val parsed = runCatching { json.parseToJsonElement(fullCarDiagRaw) }.getOrNull()
                    if (parsed != null) put("car_full_diagnostics", parsed) else put("car_full_diagnostics_raw", fullCarDiagRaw)
                }
                val scrubbedAaLogs = scrubSensitiveLines(
                    io.aawireless.wirelessaamanipulator.status.AaDiagLog.snapshot(),
                    maxLines = 40,
                )
                put("aa_diag_logs_tail", JsonArray(scrubbedAaLogs.map { JsonPrimitive(it) }))
                put("openzeekr_logs_tail", JsonArray(scrubbedLogs.map { JsonPrimitive(it) }))
            }

            val bundleBytes = json.encodeToString(JsonObject.serializer(), bundleObj).toByteArray(Charsets.UTF_8)
            val repoPath = buildBundleRepoPath(nowMs)
            val contentB64 = Base64.encodeToString(bundleBytes, Base64.NO_WRAP)
            val commitMsg = "debug: upload $repoPath (${bundleBytes.size / 1024} KB)"
            val apiUrl = "https://api.github.com/repos/${bridgeCfg.targetRepo}/contents/$repoPath"
            val reqBody = buildGithubPutBody(commitMsg, contentB64).toRequestBody(mediaJson)

            val req = Request.Builder()
                .url(apiUrl)
                .put(reqBody)
                .header("Accept", "application/vnd.github+json")
                .header("Authorization", "Bearer ${bridgeCfg.githubToken}")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "OpenZeekr-DevBridge")
                .build()

            val htmlUrl = client.newCall(req).execute().use { resp ->
                val respText = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val errMsg = runCatching {
                        json.parseToJsonElement(respText).jsonObject["message"]?.jsonPrimitive?.content
                    }.getOrNull()
                    error("GitHub HTTP ${resp.code}${if (!errMsg.isNullOrBlank()) ": $errMsg" else ""}")
                }
                runCatching {
                    json.parseToJsonElement(respText).jsonObject["content"]?.jsonObject?.get("html_url")?.jsonPrimitive?.content
                }.getOrNull() ?: "https://github.com/${bridgeCfg.targetRepo}/blob/main/$repoPath"
            }

            val kb = ((bundleBytes.size + 1023) / 1024).coerceAtLeast(1)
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
            )
        }
    }
}
