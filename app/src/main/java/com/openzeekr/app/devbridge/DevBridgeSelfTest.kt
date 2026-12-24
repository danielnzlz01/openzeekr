package com.openzeekr.app.devbridge

import android.content.Context
import com.openzeekr.app.Deps
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Reusable non-destructive on-device verification suite for active dev/release features.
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
        val results = ArrayList<CheckResult>(4)

        results += checkGuestDriveGpsGuard()
        results += checkRadxaHudAndDriveMode(appCtx)
        results += checkCarBtBridge(appCtx)
        results += checkUsbFactorySentryScan(appCtx)

        val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
        val suite = SuiteResult(checks = results, durationMs = elapsed)
        lastRun = System.currentTimeMillis() to suite

        Logx.d("devbridge", "[SELFTEST] SUMMARY pass=${suite.passedCount} fail=${suite.failedCount} warn=${suite.warnedCount} skip=${suite.skippedCount} ms=$elapsed")
        for (c in results) {
            Logx.d("devbridge", "[SELFTEST] ${c.status} ${c.id}: ${c.detail}")
        }
        suite
    }

    private fun checkGuestDriveGpsGuard(): CheckResult = runCatching {
        val near = com.openzeekr.app.parkgate.CloudRemoteParkObserver.evaluateGuestDriveGpsGuard(
            phoneLat = 19.43260,
            phoneLon = -99.13320,
            carLat = 19.43275, // ~17 m away
            carLon = -99.13320,
        )
        val far = com.openzeekr.app.parkgate.CloudRemoteParkObserver.evaluateGuestDriveGpsGuard(
            phoneLat = 19.43260,
            phoneLon = -99.13320,
            carLat = 19.43360, // ~111 m away
            carLon = -99.13320,
        )
        val revertHit = com.openzeekr.app.parkgate.CloudRemoteParkObserver.matchesOwnerNearbyWindow(
            ownerNearbyStampsMs = listOf(1_760_000_200_000L),
            lastLocalBtMs = 0L,
            tripStartSec = 1_760_000_000L,
            tripEndSec = 1_760_000_600L,
        )
        val ok = near == com.openzeekr.app.parkgate.CloudRemoteParkObserver.GuestGpsVerdict.OWNER_NEARBY &&
            far == com.openzeekr.app.parkgate.CloudRemoteParkObserver.GuestGpsVerdict.GUEST_CONFIRMED &&
            revertHit
        if (ok) {
            CheckResult("GUEST_DRIVE_GPS_GUARD", Status.PASS, "<=50m=$near, >50m=$far, lateRevert=true")
        } else {
            CheckResult("GUEST_DRIVE_GPS_GUARD", Status.FAIL, "near=$near far=$far revert=$revertHit")
        }
    }.getOrElse { CheckResult("GUEST_DRIVE_GPS_GUARD", Status.FAIL, it.message ?: it.javaClass.simpleName) }

    private fun checkRadxaHudAndDriveMode(appCtx: Context): CheckResult = runCatching {
        val topic = SentryNtfyStore.get(appCtx).current().topic
        val hasTopic = SentryNtfyStore.isValidTopic(topic)
        val codec = com.openzeekr.app.hud.WindshieldHudConfig.getRadxaCodec(appCtx)
        val kbps = com.openzeekr.app.hud.WindshieldHudConfig.getRadxaBitrateKbps(appCtx)
        val hudJson = com.openzeekr.app.hud.WindshieldHudConfig.toConfigJsonForProfile(
            appCtx,
            com.openzeekr.app.hud.WindshieldHudConfig.PROFILE_BT_HUD,
        )
        val hudSanitized = hudJson.contains("\"radxaCodec\":\"$codec\"") &&
            hudJson.contains("\"radxaBitrateKbps\":$kbps") &&
            com.openzeekr.app.hud.WindshieldHudConfig.snapRadxaBitrateKbps(999) ==
            com.openzeekr.app.hud.WindshieldHudConfig.RADXA_BITRATE_MAX_KBPS
        val mode = com.openzeekr.app.carbridge.CarBridgeStore.get(appCtx).current().defaultDriveMode
        val modeSanitized = com.openzeekr.app.carbridge.CarBridgeStore.sanitizeDriveMode("sport") == "sport" &&
            com.openzeekr.app.carbridge.CarBridgeStore.sanitizeDriveMode("comfort") == "comfort"
        when {
            !modeSanitized || !hudSanitized -> CheckResult(
                "RADXA_HUD_DIAGNOSTICS",
                Status.FAIL,
                "hudSanitized=$hudSanitized, driveModeSanitized=$modeSanitized",
            )
            !hasTopic -> CheckResult(
                "RADXA_HUD_DIAGNOSTICS",
                Status.WARN,
                "ntfy=unpaired, radxa=$codec/${kbps}k, driveMode=$mode",
            )
            else -> CheckResult(
                "RADXA_HUD_DIAGNOSTICS",
                Status.PASS,
                "ntfy=ok, radxa=$codec/${kbps}k, driveMode=$mode",
            )
        }
    }.getOrElse { CheckResult("RADXA_HUD_DIAGNOSTICS", Status.FAIL, it.message ?: it.javaClass.simpleName) }

    private suspend fun checkCarBtBridge(appCtx: Context): CheckResult = runCatching {
        val ntfyCfg = SentryNtfyStore.get(appCtx).current()
        if (!SentryNtfyStore.isValidTopic(ntfyCfg.topic)) {
            return CheckResult("CAR_BT_BRIDGE", Status.SKIP, "ntfy topic not configured")
        }
        if (!CarBtBridgeClient.isCarBtLinkActive(appCtx)) {
            return CheckResult("CAR_BT_BRIDGE", Status.SKIP, "car BT not connected — run inside car")
        }
        CarBtBridgeClient.resetFailureCooldown()
        val t0 = System.currentTimeMillis()
        val stateJson = CarBtBridgeClient.requestDiagState(appCtx, ntfyCfg.topic)
        val ms = System.currentTimeMillis() - t0
        if (stateJson.isNullOrBlank()) {
            val err = CarBtBridgeClient.lastErrorDetail().ifBlank { "no reply" }
            return CheckResult("CAR_BT_BRIDGE", Status.FAIL, "diag_state failed ($err)")
        }
        val stateObj = runCatching { strictJson.parseToJsonElement(stateJson).jsonObject }.getOrNull()
        val carVer = (stateObj?.get("app_version") as? JsonPrimitive)?.contentOrNull ?: "?"
        CheckResult("CAR_BT_BRIDGE", Status.PASS, "car=$carVer, rtt=${ms}ms")
    }.getOrElse { CheckResult("CAR_BT_BRIDGE", Status.FAIL, it.message ?: it.javaClass.simpleName) }

    private suspend fun checkUsbFactorySentryScan(appCtx: Context): CheckResult = runCatching {
        val ntfyCfg = SentryNtfyStore.get(appCtx).current()
        if (!SentryNtfyStore.isValidTopic(ntfyCfg.topic)) {
            return CheckResult("USB_FACTORY_SENTRY_SCAN", Status.SKIP, "ntfy topic not configured")
        }
        if (!CarBtBridgeClient.isCarBtLinkActive(appCtx)) {
            return CheckResult("USB_FACTORY_SENTRY_SCAN", Status.SKIP, "car BT not connected — run inside car")
        }
        val t0 = System.currentTimeMillis()
        val match = CarBtBridgeClient.findUsbEventVideo(
            context = appCtx,
            topic = ntfyCfg.topic,
            eventTsSec = 0L,
            includeScan = true,
        )
        val ms = System.currentTimeMillis() - t0
        if (match == null) {
            val err = CarBtBridgeClient.lastErrorDetail().ifBlank { "no reply" }
            return CheckResult("USB_FACTORY_SENTRY_SCAN", Status.FAIL, "usb_video_find failed ($err)")
        }
        if (!match.usbMounted) {
            return CheckResult("USB_FACTORY_SENTRY_SCAN", Status.WARN, "USB not mounted (${ms}ms)")
        }
        val scanPreview = match.scanSummaryJson.take(480).ifBlank { "{}" }
        CheckResult("USB_FACTORY_SENTRY_SCAN", Status.PASS, "${ms}ms scan=$scanPreview")
    }.getOrElse { CheckResult("USB_FACTORY_SENTRY_SCAN", Status.FAIL, it.message ?: it.javaClass.simpleName) }
}
