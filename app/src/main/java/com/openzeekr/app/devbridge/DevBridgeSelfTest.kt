package com.openzeekr.app.devbridge

import android.content.Context
import com.openzeekr.app.Deps
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.hud.RadxaBridgeClient
import com.openzeekr.app.hud.RadxaOtaManager
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.util.Logx
import com.openzeekr.app.voice.VoiceAssistantStore
import com.openzeekr.app.voice.VoiceSafetyPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * Reusable non-destructive on-device verification suite for active dev/release features:
 *  1. `RADXA_WIFI_BRIDGE` — live `10.0.0.1:8765/status` ping + CPU temp / version / saved OTA state.
 *  2. `DEV_BRIDGE_OFFLINE_QUEUE` — offline pending bundle queue + secret scrubbing (`AIza...`, PAT, Radxa key).
 *  3. `JARVIS_VOICE_SAFETY` — non-destructive safety guardrail matrix verification + Gemini key check.
 *  4. `CAR_BT_BRIDGE` — live Car BT RFCOMM `diag_state` RTT check.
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

        results += checkRadxaWifiBridge(appCtx)
        results += checkOfflineQueueAndScrubbing(appCtx)
        results += checkJarvisSafetyAndConfig(appCtx)
        results += checkCarBtBridge(appCtx)

        val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
        val suite = SuiteResult(checks = results, durationMs = elapsed)
        lastRun = System.currentTimeMillis() to suite

        Logx.d("devbridge", "[SELFTEST] SUMMARY pass=${suite.passedCount} fail=${suite.failedCount} warn=${suite.warnedCount} skip=${suite.skippedCount} ms=$elapsed")
        for (c in results) {
            Logx.d("devbridge", "[SELFTEST] ${c.status} ${c.id}: ${c.detail}")
        }
        suite
    }

    private suspend fun checkRadxaWifiBridge(appCtx: Context): CheckResult = runCatching {
        val savedOta = RadxaOtaManager.getSavedUpdate(appCtx)
        val savedLogs = RadxaBridgeClient.loadSavedLogsSnapshot(appCtx)
        val res = RadxaBridgeClient.fetchStatus(appCtx, timeoutMs = 2_000L)
        val st = res.getOrNull()
        if (st == null) {
            CheckResult(
                "RADXA_WIFI_BRIDGE",
                Status.SKIP,
                "offline (savedOta=${savedOta?.shortSha ?: "none"}, savedLogs=${savedLogs?.lineCount ?: 0}L)",
            )
        } else {
            val temp = st.cpuTempC?.let { String.format(Locale.US, "%.1fC", it) } ?: "?"
            CheckResult(
                "RADXA_WIFI_BRIDGE",
                Status.PASS,
                "v${st.version} (${st.gitSha}) cpu=$temp bt=${st.btConnected} ${st.mode}/${st.bitrateKbps}k",
            )
        }
    }.getOrElse { CheckResult("RADXA_WIFI_BRIDGE", Status.FAIL, it.message ?: it.javaClass.simpleName) }

    private fun checkOfflineQueueAndScrubbing(appCtx: Context): CheckResult = runCatching {
        val pending = DevBridgeManager.pendingBundleCount(appCtx)
        val geminiRedacted = !DevBridgeManager.scrubSensitiveLine("key=AIzaSyDummyKey1234567890abcdefXYZ").contains("AIza")
        val radxaRedacted = !DevBridgeManager.scrubSensitiveLine("X-Radxa-Key: oz-radxa-hud-v3").contains("oz-radxa")
        val patRedacted = !DevBridgeManager.scrubSensitiveLine("github_pat_11ABCDEF1234567890_xyz").contains("github_pat_")
        if (geminiRedacted && radxaRedacted && patRedacted) {
            CheckResult("DEV_BRIDGE_OFFLINE_QUEUE", Status.PASS, "pendingBundles=$pending, scrub(gemini/radxa/pat)=ok")
        } else {
            CheckResult("DEV_BRIDGE_OFFLINE_QUEUE", Status.FAIL, "scrub gemini=$geminiRedacted radxa=$radxaRedacted pat=$patRedacted")
        }
    }.getOrElse { CheckResult("DEV_BRIDGE_OFFLINE_QUEUE", Status.FAIL, it.message ?: it.javaClass.simpleName) }

    private fun checkJarvisSafetyAndConfig(appCtx: Context): CheckResult = runCatching {
        val movingBlock = VoiceSafetyPolicy.evaluate(
            VoiceSafetyPolicy.ActionKey.TRUNK_OPEN,
            VoiceSafetyPolicy.VehicleSafetyContext(atCar = true, gear = "D", speedKmh = 25f, confirmTrunkWhenParked = true),
        ).kind == VoiceSafetyPolicy.DecisionKind.BLOCK
        val parkedConfirm = VoiceSafetyPolicy.evaluate(
            VoiceSafetyPolicy.ActionKey.TRUNK_OPEN,
            VoiceSafetyPolicy.VehicleSafetyContext(atCar = true, gear = "P", speedKmh = 0f, confirmTrunkWhenParked = true),
        ).kind == VoiceSafetyPolicy.DecisionKind.CONFIRM
        val awayLockAllow = VoiceSafetyPolicy.evaluate(
            VoiceSafetyPolicy.ActionKey.SAFE_OR_CLOSE,
            VoiceSafetyPolicy.VehicleSafetyContext(atCar = false, gear = "P", speedKmh = 0f, confirmTrunkWhenParked = true),
        ).kind == VoiceSafetyPolicy.DecisionKind.ALLOW
        val awayUnlockConfirm = VoiceSafetyPolicy.evaluate(
            VoiceSafetyPolicy.ActionKey.UNLOCK,
            VoiceSafetyPolicy.VehicleSafetyContext(atCar = false, gear = "P", speedKmh = 0f, confirmTrunkWhenParked = true),
        ).kind == VoiceSafetyPolicy.DecisionKind.CONFIRM
        val parseOk = VoiceSafetyPolicy.parseConfirmationReply("sí claro") == true &&
            VoiceSafetyPolicy.parseConfirmationReply("no cancel") == false

        val cfg = VoiceAssistantStore.get(appCtx).current()
        when {
            !(movingBlock && parkedConfirm && awayLockAllow && awayUnlockConfirm && parseOk) ->
                CheckResult("JARVIS_VOICE_SAFETY", Status.FAIL, "guardrail matrix check failed")
            !cfg.hasApiKey ->
                CheckResult("JARVIS_VOICE_SAFETY", Status.WARN, "guardrails=ok, apiKey=not_set, trunkConfirmParked=${cfg.confirmTrunkWhenParked}")
            else ->
                CheckResult("JARVIS_VOICE_SAFETY", Status.PASS, "guardrails=ok, model=${cfg.modelName}, trunkConfirmParked=${cfg.confirmTrunkWhenParked}")
        }
    }.getOrElse { CheckResult("JARVIS_VOICE_SAFETY", Status.FAIL, it.message ?: it.javaClass.simpleName) }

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
}
