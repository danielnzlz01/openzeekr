package com.openzeekr.app.devbridge

import android.content.Context
import android.os.Looper
import com.openzeekr.app.Deps
import com.openzeekr.app.autosunshade.AutoSunshadeStore
import com.openzeekr.app.autosunshade.SolarCalculator
import com.openzeekr.app.backup.BackupSerializer
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.overheat.RainCheckClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.ui.ParkingSpotMemoStore
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.time.ZonedDateTime

/**
 * Non-destructive on-device verification suite for the cross-app audit fixes.
 *
 * Runs entirely off the Main thread, fires ZERO vehicle commands, logs structured `[SELFTEST]`
 * lines into [Logx] (automatically included in Upload Debug Bundle), and returns a concise
 * PASS / WARN / SKIP / FAIL report for display in [DevBridgeSection].
 */
object DevBridgeSelfTest {

    enum class Status { PASS, WARN, SKIP, FAIL }

    data class CheckResult(
        val id: String,
        val status: Status,
        val detail: String,
    )

    data class SuiteResult(
        val checks: List<CheckResult>,
        val durationMs: Long,
    ) {
        val passedCount: Int get() = checks.count { it.status == Status.PASS }
        val failedCount: Int get() = checks.count { it.status == Status.FAIL }
        val skippedCount: Int get() = checks.count { it.status == Status.SKIP }
        val warnedCount: Int get() = checks.count { it.status == Status.WARN }

        fun formatSummary(): String = buildString {
            appendLine("Self-Test: $passedCount PASS, $failedCount FAIL, $warnedCount WARN, $skippedCount SKIP (${durationMs}ms)")
            for (c in checks) {
                appendLine("[${c.status}] ${c.id}: ${c.detail}")
            }
        }.trimEnd()
    }

    private val strictJson = Json { isLenient = false; ignoreUnknownKeys = true }

    /** Counts lines containing CJK Ideographs or full-width Chinese punctuation. */
    internal fun countCjkLines(text: String): Pair<Int, String?> {
        var count = 0
        var firstSample: String? = null
        for (line in text.lineSequence()) {
            if (containsCjk(line)) {
                count++
                if (firstSample == null) firstSample = line.trim().take(80)
            }
        }
        return count to firstSample
    }

    internal fun containsCjk(text: String): Boolean {
        for (ch in text) {
            val code = ch.code
            if (code in 0x4E00..0x9FFF ||
                code in 0x3400..0x4DBF ||
                code in 0x3000..0x303F ||
                code in 0xFF01..0xFF60
            ) {
                return true
            }
        }
        return false
    }

    @Volatile
    private var lastRun: Pair<Long, SuiteResult>? = null

    /** Returns the most recent on-device self-test results as a JSON object for Debug Bundle upload. */
    fun lastResultJson(): JsonObject? {
        val (ranAtMs, suite) = lastRun ?: return null
        return buildJsonObject {
            put("ran_at_ms", ranAtMs)
            put("duration_ms", suite.durationMs)
            put("pass", suite.passedCount)
            put("fail", suite.failedCount)
            put("warn", suite.warnedCount)
            put("skip", suite.skippedCount)
            put(
                "checks",
                kotlinx.serialization.json.buildJsonArray {
                    for (c in suite.checks) {
                        add(
                            buildJsonObject {
                                put("id", c.id)
                                put("status", c.status.name)
                                put("detail", c.detail)
                            },
                        )
                    }
                },
            )
        }
    }

    suspend fun runAll(context: Context, deps: Deps): SuiteResult = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val startedMs = System.currentTimeMillis()
        val results = ArrayList<CheckResult>(6)

        results += checkPatEncrypted(appCtx)
        results += checkBundleJsonStrict(appCtx, deps)
        results += checkBackupRoundTrip(appCtx)
        results += checkOverheatSolarAndWeather(appCtx, deps)
        results += checkParkPhotoValidator(appCtx)
        results += checkCarBtBridgeAndCjk(appCtx)

        val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
        val suite = SuiteResult(checks = results, durationMs = elapsed)
        lastRun = System.currentTimeMillis() to suite

        Logx.d("devbridge", "[SELFTEST] SUMMARY pass=${suite.passedCount} fail=${suite.failedCount} warn=${suite.warnedCount} skip=${suite.skippedCount} ms=$elapsed")
        for (c in results) {
            Logx.d("devbridge", "[SELFTEST] ${c.status} ${c.id}: ${c.detail}")
        }
        suite
    }

    private fun checkPatEncrypted(appCtx: Context): CheckResult = runCatching {
        val store = DevBridgeStore.get(appCtx)
        val encrypted = store.isTokenEncrypted()
        val hasToken = store.current().hasToken
        val legacyHasPlain = appCtx.getSharedPreferences("oz_dev_bridge_v1", Context.MODE_PRIVATE)
            .getString("gh_pat", "")
            .orEmpty()
            .isNotBlank()
        when {
            legacyHasPlain -> CheckResult("PAT_ENCRYPTED", Status.FAIL, "legacy plaintext gh_pat still present")
            encrypted -> CheckResult("PAT_ENCRYPTED", Status.PASS, "Keystore AES256 active (tokenSet=$hasToken)")
            else -> CheckResult("PAT_ENCRYPTED", Status.WARN, "fallback prefs active (Keystore unavailable)")
        }
    }.getOrElse { CheckResult("PAT_ENCRYPTED", Status.FAIL, it.message ?: it.javaClass.simpleName) }

    private suspend fun checkBundleJsonStrict(appCtx: Context, deps: Deps): CheckResult = runCatching {
        val dryRun = DevBridgeManager.runDryRunSunriseCheck(appCtx, deps)
        val probe = buildJsonObject {
            put("nan_val", DevBridgeManager.finiteDoubleOrNull(Double.NaN))
            put("inf_val", DevBridgeManager.finiteDoubleOrNull(Double.POSITIVE_INFINITY))
            put("null_val", DevBridgeManager.finiteDoubleOrNull(null))
            put("ok_val", DevBridgeManager.finiteDoubleOrNull(19.4326))
            put("dry_run", dryRun.jsonObject)
        }
        val encoded = strictJson.encodeToString(JsonObject.serializer(), probe)
        val hasBadToken = encoded.contains("NaN") || encoded.contains("Infinity")
        val reparsed = strictJson.parseToJsonElement(encoded).jsonObject
        val nanIsNull = reparsed["nan_val"] is JsonNull && reparsed["inf_val"] is JsonNull
        if (!hasBadToken && nanIsNull) {
            CheckResult("BUNDLE_JSON_VALID", Status.PASS, "strict RFC-8259 JSON OK (${encoded.length} B)")
        } else {
            CheckResult("BUNDLE_JSON_VALID", Status.FAIL, "non-finite JSON token detected")
        }
    }.getOrElse { CheckResult("BUNDLE_JSON_VALID", Status.FAIL, it.message ?: it.javaClass.simpleName) }

    private fun checkBackupRoundTrip(appCtx: Context): CheckResult = runCatching {
        val exported = BackupSerializer.exportAll(appCtx)
        val decoded = BackupSerializer.decodePayload(exported)
            ?: return CheckResult("BACKUP_ROUNDTRIP", Status.FAIL, "decodePayload returned null")
        val requiredPrefs = listOf(
            "openzeekr_app_language.prefs",
            "openzeekr_ui_collapse_v1",
            "oz_car_map_style_v1",
            "oz_frequent_place_hidden_v1",
        )
        val missingAllowlist = requiredPrefs.filterNot { it in BackupSerializer.BACKUP_PREF_NAMES }
        val hasLogFilesAllowlist = "oz_trips_v2.json" in BackupSerializer.BACKUP_FILE_NAMES &&
            "oz_charges_v2.json" in BackupSerializer.BACKUP_FILE_NAMES
        if (missingAllowlist.isNotEmpty() || !hasLogFilesAllowlist) {
            CheckResult("BACKUP_ROUNDTRIP", Status.FAIL, "missing allowlist entries: $missingAllowlist")
        } else {
            CheckResult(
                "BACKUP_ROUNDTRIP",
                Status.PASS,
                "v${decoded.formatVersion}, ${decoded.prefs.size} prefs + ${decoded.files.size} log files (${exported.length / 1024} KB)",
            )
        }
    }.getOrElse { CheckResult("BACKUP_ROUNDTRIP", Status.FAIL, it.message ?: it.javaClass.simpleName) }

    private suspend fun checkOverheatSolarAndWeather(appCtx: Context, deps: Deps): CheckResult = runCatching {
        val onMain = runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)
        if (onMain) {
            return CheckResult("OVERHEAT_SOLAR_WEATHER", Status.FAIL, "executed on Main thread")
        }
        val sunCfg = AutoSunshadeStore.get(appCtx).current()
        val pos = deps.vehicleState.state.value?.basicVehicleStatus?.position
        val lat = pos?.latitude?.takeIf { it.isFinite() && it != 0.0 } ?: sunCfg.cachedLat
        val lon = pos?.longitude?.takeIf { it.isFinite() && it != 0.0 } ?: sunCfg.cachedLon
        val now = ZonedDateTime.now()
        val solar = SolarCalculator.evaluateByElevation(
            now = now,
            latDeg = lat ?: 19.4326,
            lonDeg = lon ?: -99.1332,
            amCloseElevDeg = sunCfg.amCloseElevDeg,
            pmOpenElevDeg = sunCfg.pmOpenElevDeg,
        )
        val weatherPart = if (lat != null && lon != null) {
            val t0 = System.currentTimeMillis()
            val w = RainCheckClient.checkWeather(lat, lon)
            val dt = System.currentTimeMillis() - t0
            "weather=$w(${dt}ms)"
        } else {
            "weather=no_coords"
        }
        CheckResult(
            "OVERHEAT_SOLAR_WEATHER",
            Status.PASS,
            "bgThread=true, solar=${solar.desiredAction.name}, $weatherPart",
        )
    }.getOrElse { CheckResult("OVERHEAT_SOLAR_WEATHER", Status.FAIL, it.message ?: it.javaClass.simpleName) }

    private fun checkParkPhotoValidator(appCtx: Context): CheckResult = runCatching {
        val validJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val validPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D)
        val garbage = "<html>404</html>".toByteArray()

        val magicOk = ParkingSpotMemoStore.isValidImageMagic(validJpeg) &&
            ParkingSpotMemoStore.isValidImageMagic(validPng) &&
            !ParkingSpotMemoStore.isValidImageMagic(garbage)
        val replyRejected = CarBtBridgeClient.parseParkPhotoReply(
            CarBtBridgeClient.BtReply(
                ok = true,
                reqId = "selftest",
                tags = "park_photo,ok",
                title = "",
                message = "{}",
                cfgVersion = null,
                binary = garbage,
            ),
        ) == null
        val memo = ParkingSpotMemoStore.get(appCtx).current()
        val diskMatches = if (memo.hasPhoto) File(memo.photoPath).exists() else true
        when {
            !magicOk || !replyRejected ->
                CheckResult("PARK_PHOTO_VALIDATOR", Status.FAIL, "magic=$magicOk replyRejected=$replyRejected")
            !diskMatches ->
                CheckResult("PARK_PHOTO_VALIDATOR", Status.WARN, "cached photoPath missing on disk")
            else ->
                CheckResult("PARK_PHOTO_VALIDATOR", Status.PASS, "magic-byte guard OK (hasPhoto=${memo.hasPhoto})")
        }
    }.getOrElse { CheckResult("PARK_PHOTO_VALIDATOR", Status.FAIL, it.message ?: it.javaClass.simpleName) }

    private suspend fun checkCarBtBridgeAndCjk(appCtx: Context): CheckResult = runCatching {
        val ntfyCfg = SentryNtfyStore.get(appCtx).current()
        if (!SentryNtfyStore.isValidTopic(ntfyCfg.topic)) {
            return CheckResult("CAR_BT_BRIDGE_AND_CJK", Status.SKIP, "ntfy topic not configured")
        }
        if (!CarBtBridgeClient.isCarBtLinkActive(appCtx)) {
            return CheckResult("CAR_BT_BRIDGE_AND_CJK", Status.SKIP, "car BT not connected — run inside car")
        }
        CarBtBridgeClient.resetFailureCooldown()
        val t0 = System.currentTimeMillis()
        val stateJson = CarBtBridgeClient.requestDiagState(appCtx, ntfyCfg.topic)
        val stateMs = System.currentTimeMillis() - t0
        if (stateJson.isNullOrBlank()) {
            val err = CarBtBridgeClient.lastErrorDetail().ifBlank { "no reply" }
            return CheckResult("CAR_BT_BRIDGE_AND_CJK", Status.FAIL, "diag_state failed ($err)")
        }
        val stateObj = runCatching { strictJson.parseToJsonElement(stateJson).jsonObject }.getOrNull()
        val carVer = (stateObj?.get("app_version") as? JsonPrimitive)?.contentOrNull ?: "?"

        val t1 = System.currentTimeMillis()
        val diagRes = CarBtBridgeClient.requestDiagnosticsJson(appCtx, ntfyCfg.topic)
        val diagMs = System.currentTimeMillis() - t1
        if (diagRes == null || diagRes.jsonBytes.isEmpty()) {
            val err = CarBtBridgeClient.lastErrorDetail().ifBlank { "transfer failed" }
            return CheckResult("CAR_BT_BRIDGE_AND_CJK", Status.WARN, "diag_state=${stateMs}ms ($carVer), diag_json failed ($err)")
        }
        val diagText = String(diagRes.jsonBytes, Charsets.UTF_8)
        val textReport = runCatching {
            val obj = strictJson.parseToJsonElement(diagText).jsonObject
            (obj["text_report"] as? JsonPrimitive)?.contentOrNull ?: diagText
        }.getOrDefault(diagText)
        val (cjkLines, sample) = countCjkLines(textReport)
        val kb = (diagRes.jsonBytes.size / 1024).coerceAtLeast(1)
        if (cjkLines == 0) {
            CheckResult(
                "CAR_BT_BRIDGE_AND_CJK",
                Status.PASS,
                "car=$carVer, state=${stateMs}ms, diag=${kb}KB/${diagMs}ms, cjkLines=0",
            )
        } else {
            CheckResult(
                "CAR_BT_BRIDGE_AND_CJK",
                Status.FAIL,
                "car=$carVer, state=${stateMs}ms, diag=${kb}KB/${diagMs}ms, cjkLines=$cjkLines sample=\"${sample.orEmpty()}\"",
            )
        }
    }.getOrElse { CheckResult("CAR_BT_BRIDGE_AND_CJK", Status.FAIL, it.message ?: it.javaClass.simpleName) }
}
