package com.openzeekr.app.sentryntfy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Clean-room HTTPS client for `ntfy` NDJSON polling, `<topic>-cmd` command publishing, and
 * bounded snapshot downloads (up to 4 MB to accommodate High-quality 2x2 surround grids).
 *
 * Security & data invariants:
 *  - HTTPS-only (`SentryNtfyStore.normalizeServer`).
 *  - Never logs topic names or attachment URLs.
 *  - Verifies JPEG (`FF D8`) / PNG (`89 50`) magic bytes before saving.
 */
object SentryNtfyClient {

    /** Hard cap per snapshot download (4 MB; High-quality 2x2 grid is ~1.5 MB). */
    const val MAX_SNAPSHOT_BYTES = 4L * 1024L * 1024L

    private const val COMMAND_SUFFIX = "-cmd"
    private const val MAX_TOPIC_LEN = 64

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    /** Bounded client for snapshot downloads so weak cellular never stalls subsequent workers. */
    private val downloadHttp: OkHttpClient by lazy {
        http.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(35, TimeUnit.SECONDS)
            .build()
    }

    sealed interface SnapshotReplyOutcome {
        data class Matched(val message: RawNtfyMessage) : SnapshotReplyOutcome
        data class NetworkError(val reason: String, val rateLimited: Boolean = false) : SnapshotReplyOutcome
        data object TimedOutCarNoReply : SnapshotReplyOutcome
    }

    data class RawNtfyMessage(
        val id: String,
        val timeSec: Long,
        val title: String,
        val message: String,
        val tags: List<String> = emptyList(),
        val attachmentUrl: String?,
        val attachmentBytes: Long?,
    ) {
        val isManualReply: Boolean
            get() = tags.any { it.equals("manual", ignoreCase = true) }

        val isErrorReply: Boolean
            get() = tags.any { it.equals("error", ignoreCase = true) }

        val isNoPhotoAlert: Boolean
            get() = tags.any { it.equals("no_photo", ignoreCase = true) || it.equals("dark_rec_off", ignoreCase = true) }

        val isDarkRecOff: Boolean
            get() = tags.any { it.equals("dark_rec_off", ignoreCase = true) }

        val isSunshadeAck: Boolean
            get() = tags.any { it.equals("sunshade", ignoreCase = true) } &&
                tags.any { it.equals("ack", ignoreCase = true) }

        val isCfgAck: Boolean
            get() = tags.any { it.equals("cfg", ignoreCase = true) } &&
                tags.any { it.equals("ack", ignoreCase = true) }

        val isStatusReply: Boolean
            get() = tags.any { it.equals("status", ignoreCase = true) } &&
                tags.any { it.equals("car", ignoreCase = true) }

        val isSecureAck: Boolean
            get() = tags.any { it.equals("secure", ignoreCase = true) } &&
                tags.any { it.equals("ack", ignoreCase = true) }

        val isFindAck: Boolean
            get() = tags.any { it.equals("find", ignoreCase = true) } &&
                tags.any { it.equals("ack", ignoreCase = true) }

        val isWarnAck: Boolean
            get() = tags.any { it.equals("warn", ignoreCase = true) } &&
                tags.any { it.equals("ack", ignoreCase = true) }

        val isValetAlert: Boolean
            get() = tags.any { it.equals("valet", ignoreCase = true) } &&
                tags.any { it.equals("car", ignoreCase = true) }

        val isActionAck: Boolean
            get() = tags.any { it.equals("action", ignoreCase = true) } &&
                tags.any { it.equals("ack", ignoreCase = true) }

        val isUsbListReply: Boolean
            get() = tags.any { it.equals("usb", ignoreCase = true) } &&
                tags.any { it.equals("list", ignoreCase = true) }

        val isUsbPhotoReply: Boolean
            get() = tags.any { it.equals("usb", ignoreCase = true) } &&
                tags.any { it.equals("photo", ignoreCase = true) }

        val isLogsSyncReply: Boolean
            get() = tags.any { it.equals("logs", ignoreCase = true) } &&
                tags.any { it.equals("sync", ignoreCase = true) }

        val isHvacProbeReply: Boolean
            get() = tags.any { it.equals("hvac_probe", ignoreCase = true) } &&
                tags.any { it.equals("car", ignoreCase = true) }

        val isParkPhotoReply: Boolean
            get() = tags.any { it.equals("park_photo", ignoreCase = true) } &&
                tags.any { it.equals("car", ignoreCase = true) }

        val isDiagStateReply: Boolean
            get() = tags.any { it.equals("diag_state", ignoreCase = true) } &&
                tags.any { it.equals("car", ignoreCase = true) }

        val isDiagJsonReply: Boolean
            get() = tags.any { it.equals("diag_json", ignoreCase = true) } &&
                tags.any { it.equals("car", ignoreCase = true) }

        val isUsbVideoReply: Boolean
            get() = tags.any { it.equals("usb", ignoreCase = true) } &&
                tags.any { it.startsWith("video_", ignoreCase = true) }

        val isGenericCarAck: Boolean
            get() = tags.any { it.equals("car", ignoreCase = true) } &&
                tags.any { it.equals("ack", ignoreCase = true) } &&
                !tags.any { it.equals("sentry", ignoreCase = true) || it.equals("alarm", ignoreCase = true) }

        val isParkSnap: Boolean
            get() = tags.any { it.equals("park_snap", ignoreCase = true) }

        /** Control/telemetry/diagnostic replies that should never pollute the Sentry camera alert list. */
        val isSilentControlReply: Boolean
            get() = isSunshadeAck || isCfgAck || isStatusReply || isSecureAck || isFindAck ||
                isWarnAck || isActionAck || isUsbListReply || isUsbPhotoReply || isUsbVideoReply ||
                isLogsSyncReply || isHvacProbeReply || isParkPhotoReply ||
                isDiagStateReply || isDiagJsonReply || isGenericCarAck

        val isAckOk: Boolean
            get() = tags.any { it.equals("ok", ignoreCase = true) }

        val isAlarm: Boolean
            get() = tags.any { it.equals("alarm", ignoreCase = true) } ||
                title.contains("alarm", ignoreCase = true) ||
                message.contains("alarm", ignoreCase = true) ||
                message.contains("报警")

        val requestIdTag: String?
            get() = tags.firstOrNull { it.startsWith("req_") }?.removePrefix("req_")?.takeIf { it.isNotEmpty() }

        val cfgVersionTag: Long?
            get() = tags.firstOrNull { it.startsWith("v_") }?.removePrefix("v_")?.toLongOrNull()

        val targetEventIdTag: String?
            get() = tags.firstOrNull { it.startsWith("ev_") }?.removePrefix("ev_")?.takeIf { it.isNotEmpty() }

        val viewTag: SnapshotView?
            get() = tags.firstOrNull { it.startsWith("view_") }
                ?.removePrefix("view_")
                ?.let { SnapshotView.fromWire(it) }

        val qualityTag: SnapshotQuality?
            get() = tags.firstOrNull { it.startsWith("q_") }
                ?.removePrefix("q_")
                ?.let { SnapshotQuality.fromWire(it) }
    }

    data class CfgAckResult(
        val ok: Boolean,
        val carVersion: Long?,
        val message: String,
    )

    /** Derives `<topic>-cmd` identically to `zeekr-shortcut-car`'s `NtfyRequest.commandTopic`. */
    fun commandTopic(topic: String): String {
        val trimmed = topic.trim()
        if (!SentryNtfyStore.isValidTopic(trimmed)) return ""
        val maxBase = MAX_TOPIC_LEN - COMMAND_SUFFIX.length
        val base = if (trimmed.length <= maxBase) trimmed else trimmed.substring(0, maxBase)
        return base + COMMAND_SUFFIX
    }

    fun newRequestId(nowSec: Long = System.currentTimeMillis() / 1000L): String {
        val rand = UUID.randomUUID().toString().replace("-", "").take(8)
        return "r_${nowSec}_$rand"
    }

    /** Publishes a `snap` / `enhance` / `event` JSON command to `<topic>-cmd`. */
    fun publishSnapshotCommand(
        serverUrl: String,
        topic: String,
        cmd: String,
        reqId: String,
        view: SnapshotView,
        quality: SnapshotQuality,
        eventTimeSec: Long? = null,
        eventId: String? = null,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Result<Unit> = runCatching {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        require(base.isNotEmpty() && cmdTopic.isNotEmpty()) { "Invalid ntfy server or topic" }

        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: error("Malformed command URL")
        val payload = buildJsonObject {
            put("cmd", cmd)
            put("reqId", reqId)
            put("view", view.wire)
            put("quality", quality.wire)
            put("ts", nowSec)
            if (eventTimeSec != null && eventTimeSec > 0L) {
                put("eventTimeSec", eventTimeSec)
            }
            if (!eventId.isNullOrBlank()) {
                put("eventId", eventId)
            }
        }.toString()

        val req = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(jsonMediaType))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Command HTTP ${resp.code}")
        }
    }

    /**
     * Publishes an in-car local ECARX `sunshade` (`open` | `close`) command to `<topic>-cmd`
     * so `zeekr-shortcut-car` actuates the sunroof shade even while driving in `D` (bypassing
     * the cloud T-Box's Park-only restriction).
     */
    fun publishSunshadeCommand(
        serverUrl: String,
        topic: String,
        action: String,
        reqId: String,
        auto: Boolean = false,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Result<Unit> = runCatching {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        val act = action.trim().lowercase()
        require(base.isNotEmpty() && cmdTopic.isNotEmpty()) { "Invalid ntfy server or topic" }
        require(act == "open" || act == "close") { "Invalid sunshade action: $action" }

        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: error("Malformed command URL")
        val payload = buildJsonObject {
            put("cmd", "sunshade")
            put("action", act)
            if (auto) put("auto", true)
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()

        val req = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(jsonMediaType))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Command HTTP ${resp.code}")
        }
    }

    /**
     * Syncs Sunrise/Sunset minute offsets (`-120..+120`) to `zeekr-shortcut-car` via `<topic>-cmd`
     * so the car's offline timer matches OpenZeekr's sliders automatically.
     */
    fun publishSunshadeOffsets(
        serverUrl: String,
        topic: String,
        sunriseOffsetMin: Int,
        sunsetOffsetMin: Int,
        reqId: String = newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Result<Unit> = runCatching {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        require(base.isNotEmpty() && cmdTopic.isNotEmpty()) { "Invalid ntfy server or topic" }
        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: error("Malformed command URL")
        val payload = buildJsonObject {
            put("cmd", "sunshade_cfg")
            put("riseOffsetMin", sunriseOffsetMin.coerceIn(-120, 120))
            put("setOffsetMin", sunsetOffsetMin.coerceIn(-120, 120))
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        val req = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(jsonMediaType))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Offset sync HTTP ${resp.code}")
        }
    }

    enum class SunshadeAckStatus {
        CONFIRMED,
        SKIPPED_MANUAL,
        FAILED,
        TIMED_OUT,
    }

    /**
     * Streams `<topic>` briefly for `zeekr-shortcut-car`'s `car,sunshade,ack` reply matching [reqId]
     * over a single streaming GET, distinguishing driver manual override (`skipped_manual`).
     */
    suspend fun awaitSunshadeAckDetailed(
        serverUrl: String,
        topic: String,
        reqId: String,
        maxWaitMs: Long = 4_500L,
        since: String = "1m",
    ): SunshadeAckStatus {
        val res = awaitReplyStreamingDetailed(serverUrl, topic, maxWaitMs = maxWaitMs, since = since) {
            it.isSunshadeAck && it.requestIdTag == reqId
        }
        val msg = res.message ?: return SunshadeAckStatus.TIMED_OUT
        if (msg.tags.any { it.equals("skipped_manual", ignoreCase = true) }) {
            return SunshadeAckStatus.SKIPPED_MANUAL
        }
        return if (msg.isAckOk) SunshadeAckStatus.CONFIRMED else SunshadeAckStatus.FAILED
    }

    /**
     * Streams `<topic>` briefly for `zeekr-shortcut-car`'s `car,sunshade,ack` reply matching [reqId]
     * over a single streaming GET (1 HTTP call instead of polling every 1.1 s).
     */
    suspend fun awaitSunshadeAck(
        serverUrl: String,
        topic: String,
        reqId: String,
        maxWaitMs: Long = 4_500L,
        since: String = "1m",
    ): Boolean? = when (awaitSunshadeAckDetailed(serverUrl, topic, reqId, maxWaitMs, since)) {
        SunshadeAckStatus.CONFIRMED -> true
        SunshadeAckStatus.SKIPPED_MANUAL, SunshadeAckStatus.FAILED -> false
        SunshadeAckStatus.TIMED_OUT -> null
    }

    /** Publishes a unified `cmd: "car_cfg"` JSON payload to `<topic>-cmd`. */
    fun publishCarConfig(
        serverUrl: String,
        topic: String,
        payloadJson: String,
    ): Result<Unit> = runCatching {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        require(base.isNotEmpty() && cmdTopic.isNotEmpty()) { "Invalid ntfy server or topic" }
        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: error("Malformed command URL")
        val req = Request.Builder()
            .url(url)
            .post(payloadJson.toRequestBody(jsonMediaType))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("car_cfg HTTP ${resp.code}")
        }
    }

    /**
     * Publishes a live `cmd: "hud_cfg"` Windshield AR-HUD configuration to `<topic>-cmd`
     * as an automatic fallback when local Bluetooth RFCOMM is unavailable.
     */
    fun publishHudConfig(
        serverUrl: String,
        topic: String,
        hudConfigJson: String,
        reqId: String = newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Result<Unit> = runCatching {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        require(base.isNotEmpty() && cmdTopic.isNotEmpty()) { "Invalid ntfy server or topic" }
        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: error("Malformed command URL")
        val payload = com.openzeekr.app.carbridge.CarBtBridgeClient.buildHudConfigJson(
            hudConfigJson = hudConfigJson,
            reqId = reqId,
            nowSec = nowSec,
        )
        val req = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(jsonMediaType))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("hud_cfg HTTP ${resp.code}")
        }
    }

    internal data class StreamReplyResult(
        val message: RawNtfyMessage? = null,
        val rateLimited: Boolean = false,
        val networkError: String? = null,
    )

    /** Pure classifier distinguishing a real phone/ntfy network drop from a normal stream wait timeout. */
    internal fun classifyStreamFailure(t: Throwable, elapsedMs: Long, maxWaitMs: Long): String? {
        if (t is java.net.UnknownHostException ||
            t is java.net.ConnectException ||
            t is java.net.NoRouteToHostException ||
            t is javax.net.ssl.SSLException ||
            t is java.net.ProtocolException ||
            t is java.io.EOFException
        ) {
            return t.message?.take(120)?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        }
        // If an IOException/timeout happened well before our full wait window (e.g., dropped cellular TCP),
        // treat it as a phone-side network error rather than "head unit asleep".
        if (t is java.io.IOException && elapsedMs < (maxWaitMs - 3_000L).coerceAtLeast(1_500L)) {
            return t.message?.take(120)?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        }
        return null
    }

    internal fun toSnapshotReplyOutcome(res: StreamReplyResult): SnapshotReplyOutcome = when {
        res.message != null -> SnapshotReplyOutcome.Matched(res.message)
        res.rateLimited -> SnapshotReplyOutcome.NetworkError(reason = "ntfy HTTP 429 rate limited", rateLimited = true)
        !res.networkError.isNullOrBlank() -> SnapshotReplyOutcome.NetworkError(reason = res.networkError)
        else -> SnapshotReplyOutcome.TimedOutCarNoReply
    }

    /**
     * Opens a SINGLE streaming NDJSON GET (`/<topic>/json?since=...`) with a bounded [maxWaitMs]
     * call timeout and returns the first message matching [predicate].
     *
     * Properly cancels the underlying OkHttp [okhttp3.Call] both on coroutine cancellation AND
     * immediately upon match so no `Dispatchers.IO` thread or HTTP connection leaks.
     */
    internal suspend fun awaitReplyStreamingDetailed(
        serverUrl: String,
        topic: String,
        maxWaitMs: Long,
        since: String = "1m",
        predicate: (RawNtfyMessage) -> Boolean,
    ): StreamReplyResult = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val t = topic.trim()
        if (base.isEmpty() || !SentryNtfyStore.isValidTopic(t)) return@withContext StreamReplyResult()
        val url = "$base/$t/json?since=$since".toHttpUrlOrNull() ?: return@withContext StreamReplyResult()
        val streamClient = http.newBuilder()
            .callTimeout(maxWaitMs, TimeUnit.MILLISECONDS)
            .readTimeout(maxWaitMs, TimeUnit.MILLISECONDS)
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/x-ndjson")
            .header("Accept-Encoding", "identity")
            .get()
            .build()
        val call = streamClient.newCall(req)
        val cancelHandle = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
            ?.invokeOnCompletion { call.cancel() }
        var matched: RawNtfyMessage? = null
        var rateLimited = false
        var networkError: String? = null
        val startedAtMs = System.currentTimeMillis()
        try {
            call.execute().use { resp ->
                if (resp.code == 429) {
                    rateLimited = true
                    networkError = "HTTP 429"
                } else if (!resp.isSuccessful) {
                    networkError = "HTTP ${resp.code}"
                } else {
                    val reader = resp.body?.charStream()?.buffered()
                    if (reader != null) {
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isBlank()) continue
                            val msg = parseNdjson(line).firstOrNull() ?: continue
                            if (predicate(msg)) {
                                matched = msg
                                // Abort remaining chunked stream immediately so resp.close() does not stall.
                                call.cancel()
                                break
                            }
                        }
                    }
                }
            }
            StreamReplyResult(message = matched, rateLimited = rateLimited, networkError = networkError)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            call.cancel()
            throw ce
        } catch (err: Throwable) {
            // If we already captured the matching reply before call.cancel() aborted resp.close(), return it!
            if (matched != null) {
                StreamReplyResult(message = matched)
            } else {
                val elapsed = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
                val classifiedErr = if (!call.isCanceled()) {
                    classifyStreamFailure(err, elapsed, maxWaitMs)
                } else {
                    null
                }
                if (err !is java.io.InterruptedIOException && !call.isCanceled()) {
                    runCatching { com.openzeekr.app.util.Logx.w("sentryntfy", "stream wait failed: ${err.javaClass.simpleName}") }
                }
                StreamReplyResult(
                    rateLimited = rateLimited,
                    networkError = networkError ?: classifiedErr,
                )
            }
        } finally {
            runCatching { call.cancel() }
            cancelHandle?.dispose()
        }
    }

    internal suspend fun awaitReplyStreaming(
        serverUrl: String,
        topic: String,
        maxWaitMs: Long,
        since: String = "1m",
        predicate: (RawNtfyMessage) -> Boolean,
    ): RawNtfyMessage? = awaitReplyStreamingDetailed(serverUrl, topic, maxWaitMs, since, predicate).message

    /** Typed streaming wait separating phone network failures from true car-no-reply timeouts. */
    suspend fun awaitSnapshotReplyOutcome(
        serverUrl: String,
        topic: String,
        reqId: String,
        targetEventId: String? = null,
        minTimeSec: Long = 0L,
        maxWaitMs: Long = 55_000L,
        since: String = "1m",
    ): SnapshotReplyOutcome {
        val res = awaitReplyStreamingDetailed(serverUrl, topic, maxWaitMs = maxWaitMs, since = since) {
            it.requestIdTag == reqId ||
                (!targetEventId.isNullOrBlank() && it.targetEventIdTag == targetEventId && !it.isErrorReply && it.timeSec >= minTimeSec)
        }
        return toSnapshotReplyOutcome(res)
    }

    /** Streams `<topic>` for a manual snapshot / USB recovery reply matching [reqId] (1 HTTP GET). */
    suspend fun awaitSnapshotReply(
        serverUrl: String,
        topic: String,
        reqId: String,
        targetEventId: String? = null,
        minTimeSec: Long = 0L,
        maxWaitMs: Long = 55_000L,
        since: String = "1m",
    ): RawNtfyMessage? = when (
        val outcome = awaitSnapshotReplyOutcome(serverUrl, topic, reqId, targetEventId, minTimeSec, maxWaitMs, since)
    ) {
        is SnapshotReplyOutcome.Matched -> outcome.message
        else -> null
    }

    /** Streams `<topic>` for `zeekr-shortcut-car`'s `car,cfg,ack,req_<id>,ok|error` confirmation (1 HTTP GET). */
    suspend fun awaitCfgAck(
        serverUrl: String,
        topic: String,
        reqId: String,
        maxWaitMs: Long = 10_000L,
        since: String = "1m",
    ): CfgAckResult? {
        val res = awaitReplyStreamingDetailed(serverUrl, topic, maxWaitMs = maxWaitMs, since = since) {
            it.isCfgAck && it.requestIdTag == reqId
        }
        if (res.rateLimited) {
            return CfgAckResult(ok = false, carVersion = null, message = "ntfy HTTP 429 rate limited")
        }
        return res.message?.let {
            CfgAckResult(
                ok = it.isAckOk,
                carVersion = it.cfgVersionTag,
                message = it.message,
            )
        }
    }

    /** Publishes a lightweight `cmd: "status"` live telemetry ping to `<topic>-cmd`. */
    fun publishStatusPing(
        serverUrl: String,
        topic: String,
        reqId: String = newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Result<Unit> = runCatching {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        require(base.isNotEmpty() && cmdTopic.isNotEmpty()) { "Invalid ntfy server or topic" }
        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: error("Malformed command URL")
        val payload = buildJsonObject {
            put("cmd", "status")
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        val req = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(jsonMediaType))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("status ping HTTP ${resp.code}")
        }
    }

    data class LiveStatusReply(
        val status: com.openzeekr.app.carbridge.CarLiveStatus,
        val rawJson: String,
    )

    /**
     * Pings `zeekr-shortcut-car` for an immediate local ECARX telemetry snapshot and awaits its
     * `car,status,req_<id>` JSON reply over a single streaming GET. Returns `null` if the car is asleep.
     */
    suspend fun requestLiveStatusWithRaw(
        serverUrl: String,
        topic: String,
        maxWaitMs: Long = 15_000L,
    ): LiveStatusReply? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val reqId = newRequestId()
        if (publishStatusPing(serverUrl, topic, reqId).isFailure) return@withContext null
        val match = awaitReplyStreaming(serverUrl, topic, maxWaitMs = maxWaitMs, since = "1m") {
            it.isStatusReply && it.requestIdTag == reqId
        } ?: return@withContext null
        val parsed = com.openzeekr.app.carbridge.CarBridgeStore.parseLiveStatusJson(
            rawJson = match.message,
            receivedAtMs = System.currentTimeMillis(),
        ) ?: return@withContext null
        LiveStatusReply(parsed, match.message)
    }

    suspend fun requestLiveStatus(
        serverUrl: String,
        topic: String,
        maxWaitMs: Long = 6_000L,
    ): com.openzeekr.app.carbridge.CarLiveStatus? =
        requestLiveStatusWithRaw(serverUrl, topic, maxWaitMs)?.status

    /** Sends `cmd: "diag_state"` over ntfy and awaits the compact JSON state probe reply. */
    suspend fun requestDiagState(
        serverUrl: String,
        topic: String,
        maxWaitMs: Long = 15_000L,
    ): String? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val reqId = newRequestId()
        val nowSec = System.currentTimeMillis() / 1000L
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: return@withContext null
        val payload = buildJsonObject {
            put("cmd", "diag_state")
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        val pubOk = runCatching {
            val req = Request.Builder()
                .url(url)
                .post(payload.toRequestBody(jsonMediaType))
                .header("Title", "Car diag state")
                .header("Tags", "cmd,diag_state,req_$reqId")
                .header("Priority", "3")
                .build()
            http.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
        if (!pubOk) return@withContext null
        val match = awaitReplyStreaming(serverUrl, topic, maxWaitMs = maxWaitMs, since = "1m") {
            it.requestIdTag == reqId && it.tags.any { t -> t.equals("diag_state", ignoreCase = true) }
        } ?: return@withContext null
        match.message.takeIf { it.isNotBlank() }
    }

    data class ActionAckResult(
        val ok: Boolean,
        val message: String,
    )

    /** Arms or clears persistent Smart Heat/Cool in-car HVAC handoff on `zeekr-shortcut-car`. */
    fun publishClimateHandoff(
        serverUrl: String,
        topic: String,
        tempC: Double,
        mode: String,
        validUntilSec: Long,
        reqId: String = newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
        rapid: Boolean? = null,
    ): Result<Unit> = runCatching {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        require(base.isNotEmpty() && cmdTopic.isNotEmpty()) { "Invalid ntfy server or topic" }
        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: error("Malformed command URL")
        val payload = buildJsonObject {
            put("cmd", "climate_handoff")
            put("reqId", reqId)
            put("tempC", tempC)
            put("mode", mode)
            if (rapid != null) put("rapid", rapid)
            put("validUntilSec", validUntilSec.coerceAtLeast(0L))
            put("ts", nowSec)
        }.toString()
        val req = Request.Builder().url(url).post(payload.toRequestBody(jsonMediaType)).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("climate_handoff HTTP ${resp.code}")
        }
    }

    /** Requests a compact live HVAC + ECARX `IHvac SEAT/VENT` probe over `ntfy` (`cmd: "hvac_probe"`). */
    suspend fun requestHvacProbe(
        serverUrl: String,
        topic: String,
        maxWaitMs: Long = 12_000L,
    ): String? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        if (base.isEmpty() || cmdTopic.isEmpty()) return@withContext null
        val reqId = newRequestId()
        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: return@withContext null
        val payload = com.openzeekr.app.carbridge.CarBtBridgeClient.buildHvacProbeJson(
            reqId = reqId,
            nowSec = System.currentTimeMillis() / 1000L,
        )
        val pubOk = runCatching {
            val req = Request.Builder().url(url).post(payload.toRequestBody(jsonMediaType)).build()
            http.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
        if (!pubOk) return@withContext null
        val reply = awaitReplyStreaming(serverUrl, topic, maxWaitMs = maxWaitMs, since = "1m") {
            it.isHvacProbeReply && it.requestIdTag == reqId
        } ?: return@withContext null
        if (!reply.isAckOk || reply.message.isBlank()) return@withContext null
        reply.message
    }

    /** Sends `cmd: "secure_all"` (close all windows, doors & trunk + central lock) to `<topic>-cmd`. */
    fun publishSecureAll(
        serverUrl: String,
        topic: String,
        armSentry: Boolean = false,
        reqId: String = newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Result<Unit> = runCatching {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        require(base.isNotEmpty() && cmdTopic.isNotEmpty()) { "Invalid ntfy server or topic" }
        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: error("Malformed command URL")
        val payload = buildJsonObject {
            put("cmd", "secure_all")
            put("reqId", reqId)
            put("armSentry", armSentry)
            put("ts", nowSec)
        }.toString()
        val req = Request.Builder().url(url).post(payload.toRequestBody(jsonMediaType)).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("secure_all HTTP ${resp.code}")
        }
    }

    suspend fun awaitSecureAck(
        serverUrl: String,
        topic: String,
        reqId: String,
        maxWaitMs: Long = 18_000L,
    ): ActionAckResult? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val match = awaitReplyStreaming(serverUrl, topic, maxWaitMs = maxWaitMs, since = "1m") {
            it.isSecureAck && it.requestIdTag == reqId
        }
        match?.let { ActionAckResult(ok = it.isAckOk, message = it.message) }
    }

    /** Sends `cmd: "find_lights"` (quiet flash hazard + welcome lights, no horn) to `<topic>-cmd`. */
    fun publishFindLights(
        serverUrl: String,
        topic: String,
        reqId: String = newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Result<Unit> = runCatching {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        require(base.isNotEmpty() && cmdTopic.isNotEmpty()) { "Invalid ntfy server or topic" }
        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: error("Malformed command URL")
        val payload = buildJsonObject {
            put("cmd", "find_lights")
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        val req = Request.Builder().url(url).post(payload.toRequestBody(jsonMediaType)).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("find_lights HTTP ${resp.code}")
        }
    }

    suspend fun awaitFindAck(
        serverUrl: String,
        topic: String,
        reqId: String,
        maxWaitMs: Long = 8_000L,
    ): ActionAckResult? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val match = awaitReplyStreaming(serverUrl, topic, maxWaitMs = maxWaitMs, since = "1m") {
            it.isFindAck && it.requestIdTag == reqId
        }
        match?.let { ActionAckResult(ok = it.isAckOk, message = it.message) }
    }

    /** Sends a bundled spoken/chime preset (`cmd: "warn"`) to `<topic>-cmd`. */
    fun publishWarnPreset(
        serverUrl: String,
        topic: String,
        preset: String,
        lang: String,
        chime: Boolean,
        lights: Boolean,
        target: String = "exterior",
        reqId: String = newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Result<Unit> = runCatching {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        require(base.isNotEmpty() && cmdTopic.isNotEmpty()) { "Invalid ntfy server or topic" }
        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: error("Malformed command URL")
        val payload = buildJsonObject {
            put("cmd", "warn")
            put("reqId", reqId)
            put("preset", preset)
            put("lang", if (lang.equals("en", ignoreCase = true)) "en" else "es")
            put("chime", chime)
            put("lights", lights)
            put("target", target)
            put("ts", nowSec)
        }.toString()
        val req = Request.Builder().url(url).post(payload.toRequestBody(jsonMediaType)).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("warn HTTP ${resp.code}")
        }
    }

    /**
     * Uploads a phone-synthesized 16 kHz mono WAV attachment (`cmd: "warn_audio"`) to `<topic>-cmd`
     * via `PUT` so `zeekr-shortcut-car` resamples it to 48 kHz and plays it on the exterior speaker.
     */
    fun publishWarnCustomAudio(
        serverUrl: String,
        topic: String,
        wavBytes: ByteArray,
        chime: Boolean,
        lights: Boolean,
        target: String = "exterior",
        reqId: String = newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Result<Unit> = runCatching {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        require(base.isNotEmpty() && cmdTopic.isNotEmpty()) { "Invalid ntfy server or topic" }
        require(wavBytes.size in 45..com.openzeekr.app.carbridge.PhoneTtsWavSynthesizer.MAX_WAV_BYTES) {
            "Invalid WAV size (${wavBytes.size} bytes)"
        }
        val metaJson = buildJsonObject {
            put("cmd", "warn_audio")
            put("reqId", reqId)
            put("chime", chime)
            put("lights", lights)
            put("target", target)
            put("ts", nowSec)
        }.toString()
        val url = "$base/$cmdTopic".toHttpUrlOrNull()
            ?.newBuilder()
            ?.addQueryParameter("filename", "warn.wav")
            ?.addQueryParameter("message", metaJson)
            ?.build()
            ?: error("Malformed warn_audio URL")
        val req = Request.Builder()
            .url(url)
            .put(wavBytes.toRequestBody("audio/wav".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("warn_audio HTTP ${resp.code}")
        }
    }

    /**
     * Uploads (or clears) a custom preloaded deterrence WAV clip for `slot` (`"tier3"` | `"tier4"`)
     * to `zeekr-shortcut-car` over `<topic>-cmd` for 100%-offline local Sentry deterrence playback.
     */
    fun publishSaveDeterAudio(
        serverUrl: String,
        topic: String,
        slot: String,
        label: String,
        wavBytes: ByteArray?,
        clear: Boolean = false,
        reqId: String = newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Result<Unit> = runCatching {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        val cleanSlot = slot.trim().lowercase()
        require(base.isNotEmpty() && cmdTopic.isNotEmpty()) { "Invalid ntfy server or topic" }
        require(cleanSlot == "tier3" || cleanSlot == "tier4") { "Invalid slot: $slot" }
        val metaJson = buildJsonObject {
            put("cmd", "save_deter_audio")
            put("reqId", reqId)
            put("slot", cleanSlot)
            put("label", label.trim().take(48))
            put("clear", clear)
            put("ts", nowSec)
        }.toString()
        if (clear) {
            val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: error("Malformed save_deter_audio URL")
            val req = Request.Builder().url(url).post(metaJson.toRequestBody(jsonMediaType)).build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("save_deter_audio HTTP ${resp.code}")
            }
            return@runCatching
        }
        val bytes = wavBytes ?: error("Missing WAV audio")
        require(bytes.size in 45..com.openzeekr.app.carbridge.PhoneTtsWavSynthesizer.MAX_WAV_BYTES) {
            "Invalid WAV size (${bytes.size} bytes)"
        }
        val url = "$base/$cmdTopic".toHttpUrlOrNull()
            ?.newBuilder()
            ?.addQueryParameter("filename", "${cleanSlot}.wav")
            ?.addQueryParameter("message", metaJson)
            ?.build()
            ?: error("Malformed save_deter_audio URL")
        val req = Request.Builder()
            .url(url)
            .put(bytes.toRequestBody("audio/wav".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("save_deter_audio HTTP ${resp.code}")
        }
    }

    /** Fires a live on-demand test of a per-tier deterrence profile (`cmd: "test_deter"`). */
    fun publishTestDeter(
        serverUrl: String,
        topic: String,
        tier: String,
        profile: com.openzeekr.app.carbridge.DeterTierProfile,
        lang: String,
        reqId: String = newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Result<Unit> = runCatching {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        require(base.isNotEmpty() && cmdTopic.isNotEmpty()) { "Invalid ntfy server or topic" }
        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: error("Malformed test_deter URL")
        val payload = buildJsonObject {
            put("cmd", "test_deter")
            put("reqId", reqId)
            put("tier", if (tier.equals("tier3", ignoreCase = true)) "tier3" else "tier4")
            put("sound", profile.sound)
            put("voice", profile.voice)
            put("lang", if (lang.equals("en", ignoreCase = true)) "en" else "es")
            put("hazard", profile.hazard)
            put("rearFog", profile.rearFog)
            put("highBeam", profile.highBeam)
            put("positionLights", profile.positionLights)
            put("ts", nowSec)
        }.toString()
        val req = Request.Builder().url(url).post(payload.toRequestBody(jsonMediaType)).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("test_deter HTTP ${resp.code}")
        }
    }

    suspend fun awaitWarnAck(
        serverUrl: String,
        topic: String,
        reqId: String,
        maxWaitMs: Long = 10_000L,
    ): ActionAckResult? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val match = awaitReplyStreaming(serverUrl, topic, maxWaitMs = maxWaitMs, since = "1m") {
            it.isWarnAck && it.requestIdTag == reqId
        }
        match?.let { ActionAckResult(ok = it.isAckOk, message = it.message) }
    }

    data class UsbPhotoEntry(
        val name: String,
        val tsSec: Long,
        val bytes: Long,
    )

    data class UsbPhotoListResult(
        val files: List<UsbPhotoEntry>,
        val usbMounted: Boolean,
    )

    data class UsbVideoEntry(
        val name: String,
        val tsSec: Long,
        val bytes: Long,
        val durationSec: Int,
        val locked: Boolean,
    )

    data class UsbVideoListResult(
        val files: List<UsbVideoEntry>,
        val usbMounted: Boolean,
    )

    data class UsbVideoClipMeta(
        val clipId: String,
        val totalBytes: Long,
        val chunkBytes: Int,
        val durationSec: Int,
    )

    data class UsbVideoChunkMeta(
        val offset: Long,
        val totalBytes: Long,
        val eof: Boolean,
    )

    /** Publishes a `cmd: "car_action"` command to `<topic>-cmd`. */
    fun publishCarAction(
        serverUrl: String,
        topic: String,
        action: String,
        reqId: String = newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Result<Unit> = runCatching {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        require(base.isNotEmpty() && cmdTopic.isNotEmpty()) { "Invalid ntfy server or topic" }
        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: error("Malformed car_action URL")
        val payload = buildJsonObject {
            put("cmd", "car_action")
            put("action", action.trim().lowercase())
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        val req = Request.Builder().url(url).post(payload.toRequestBody(jsonMediaType)).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("car_action HTTP ${resp.code}")
        }
    }

    suspend fun awaitActionAck(
        serverUrl: String,
        topic: String,
        reqId: String,
        maxWaitMs: Long = 12_000L,
    ): ActionAckResult? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val match = awaitReplyStreaming(serverUrl, topic, maxWaitMs = maxWaitMs, since = "1m") {
            it.isActionAck && it.requestIdTag == reqId
        }
        match?.let { ActionAckResult(ok = it.isAckOk, message = it.message) }
    }

    /** Parses `{"usbMounted":true,"files":[...]}` returned by `cmd: "usb_list"`. */
    fun parseUsbPhotoListDetailed(rawJson: String): UsbPhotoListResult {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) {
            return UsbPhotoListResult(emptyList(), usbMounted = true)
        }
        val root = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull()
            ?: return UsbPhotoListResult(emptyList(), usbMounted = true)
        val mounted = (root["usbMounted"] as? JsonPrimitive)?.booleanOrNull ?: true
        val arr = root["files"] as? JsonArray ?: return UsbPhotoListResult(emptyList(), usbMounted = mounted)
        val list = arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val name = o.str("name")?.trim()?.takeIf { it.isNotEmpty() && "/" !in it && "\\" !in it && ".." !in it }
                ?: return@mapNotNull null
            val ts = o.longOf("tsSec") ?: 0L
            val bytes = o.longOf("bytes") ?: 0L
            UsbPhotoEntry(name = name, tsSec = ts, bytes = bytes)
        }
        return UsbPhotoListResult(files = list, usbMounted = mounted)
    }

    /** Parses `{"files":[{"name":"...","tsSec":...,"bytes":...}]}` returned by `cmd: "usb_list"`. */
    fun parseUsbPhotoListJson(rawJson: String): List<UsbPhotoEntry> =
        parseUsbPhotoListDetailed(rawJson).files

    /** Parses `{"usbMounted":true,"files":[{"name":"...","tsSec":...,"bytes":...,"durationSec":...,"locked":...}]}`. */
    fun parseUsbVideoListJson(rawJson: String): UsbVideoListResult {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) {
            return UsbVideoListResult(emptyList(), usbMounted = true)
        }
        val root = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull()
            ?: return UsbVideoListResult(emptyList(), usbMounted = true)
        val mounted = (root["usbMounted"] as? JsonPrimitive)?.booleanOrNull ?: true
        val arr = root["files"] as? JsonArray ?: return UsbVideoListResult(emptyList(), usbMounted = mounted)
        val list = arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val name = o.str("name")?.trim()?.takeIf {
                it.isNotEmpty() && "/" !in it && "\\" !in it && ".." !in it && it.endsWith(".mp4", ignoreCase = true)
            } ?: return@mapNotNull null
            val ts = o.longOf("tsSec") ?: 0L
            val bytes = o.longOf("bytes") ?: 0L
            val dur = (o.longOf("durationSec") ?: 0L).toInt().coerceAtLeast(0)
            val locked = (o["locked"] as? JsonPrimitive)?.booleanOrNull ?: false
            UsbVideoEntry(name = name, tsSec = ts, bytes = bytes, durationSec = dur, locked = locked)
        }
        return UsbVideoListResult(files = list, usbMounted = mounted)
    }

    fun parseUsbVideoClipJson(rawJson: String): UsbVideoClipMeta? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
        val root = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
        val clipId = root.str("clipId")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val total = root.longOf("totalBytes")?.takeIf { it > 0L } ?: return null
        val chunk = (root.longOf("chunkBytes") ?: (512L * 1024L)).toInt().coerceIn(32 * 1024, 512 * 1024)
        val dur = (root.longOf("durationSec") ?: 0L).toInt().coerceAtLeast(0)
        return UsbVideoClipMeta(clipId = clipId, totalBytes = total, chunkBytes = chunk, durationSec = dur)
    }

    fun parseUsbVideoChunkJson(rawJson: String): UsbVideoChunkMeta? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
        val root = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
        val offset = root.longOf("offset") ?: return null
        val total = root.longOf("totalBytes") ?: return null
        val eof = (root["eof"] as? JsonPrimitive)?.booleanOrNull ?: false
        return UsbVideoChunkMeta(offset = offset, totalBytes = total, eof = eof)
    }

    /** Requests the newest USB photo filenames + USB mount status over `ntfy` (`cmd: "usb_list"`). */
    suspend fun requestUsbPhotoListDetailed(
        serverUrl: String,
        topic: String,
        limit: Int = 24,
        maxWaitMs: Long = 12_000L,
    ): UsbPhotoListResult? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        if (base.isEmpty() || cmdTopic.isEmpty()) return@withContext null
        val reqId = newRequestId()
        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: return@withContext null
        val payload = buildJsonObject {
            put("cmd", "usb_list")
            put("limit", limit.coerceIn(1, 48))
            put("reqId", reqId)
            put("ts", System.currentTimeMillis() / 1000L)
        }.toString()
        val pubOk = runCatching {
            val req = Request.Builder().url(url).post(payload.toRequestBody(jsonMediaType)).build()
            http.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
        if (!pubOk) return@withContext null
        val reply = awaitReplyStreaming(serverUrl, topic, maxWaitMs = maxWaitMs, since = "1m") {
            it.isUsbListReply && it.requestIdTag == reqId
        } ?: return@withContext null
        if (!reply.isAckOk) return@withContext null
        parseUsbPhotoListDetailed(reply.message)
    }

    /** Requests the newest USB photo filenames over `ntfy` (`cmd: "usb_list"`). */
    suspend fun requestUsbPhotoList(
        serverUrl: String,
        topic: String,
        limit: Int = 24,
        maxWaitMs: Long = 12_000L,
    ): List<UsbPhotoEntry>? = requestUsbPhotoListDetailed(serverUrl, topic, limit, maxWaitMs)?.files

    /** Requests a specific USB photo JPEG over `ntfy` (`cmd: "usb_photo"`) and downloads its bounded attachment. */
    suspend fun fetchUsbPhotoBytes(
        serverUrl: String,
        topic: String,
        fileName: String,
        quality: SnapshotQuality = SnapshotQuality.STANDARD,
        view: SnapshotView = SnapshotView.ALL,
        maxWaitMs: Long = 20_000L,
    ): ByteArray? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        if (base.isEmpty() || cmdTopic.isEmpty()) return@withContext null
        val reqId = newRequestId()
        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: return@withContext null
        val payload = buildJsonObject {
            put("cmd", "usb_photo")
            put("file", fileName.trim())
            put("view", view.wire)
            put("quality", quality.wire)
            put("reqId", reqId)
            put("ts", System.currentTimeMillis() / 1000L)
        }.toString()
        val pubOk = runCatching {
            val req = Request.Builder().url(url).post(payload.toRequestBody(jsonMediaType)).build()
            http.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
        if (!pubOk) return@withContext null
        val reply = awaitReplyStreaming(serverUrl, topic, maxWaitMs = maxWaitMs, since = "1m") {
            it.isUsbPhotoReply && it.requestIdTag == reqId
        } ?: return@withContext null
        val attUrl = reply.attachmentUrl ?: return@withContext null
        if (!reply.isAckOk) return@withContext null
        downloadSnapshotBytes(attUrl).getOrNull()
    }

    internal data class ParkPhotoMeta(
        val tsSec: Long,
        val lat: Double?,
        val lon: Double?,
        val cached: Boolean,
    )

    internal fun parseParkPhotoMeta(message: String, fallbackSec: Long): ParkPhotoMeta {
        val obj = runCatching { json.parseToJsonElement(message).jsonObject }.getOrNull()
        val tsSec = (obj?.get("tsSec") as? JsonPrimitive)?.longOrNull
            ?.takeIf { it > 0L }
            ?: fallbackSec.takeIf { it > 0L }
            ?: (System.currentTimeMillis() / 1000L)
        val lat = (obj?.get("lat") as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
        val lon = (obj?.get("lon") as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
        val cached = (obj?.get("cached") as? JsonPrimitive)?.booleanOrNull ?: false
        return ParkPhotoMeta(tsSec = tsSec, lat = lat, lon = lon, cached = cached)
    }

    /**
     * Fetches the car's cached (or live when `force = true`) 4-cam parking spot photo over `ntfy`
     * (`cmd: "park_photo"`). Used when BT is off or as a fallback when BT isn't reachable.
     */
    suspend fun requestParkSpotPhoto(
        serverUrl: String,
        topic: String,
        force: Boolean = false,
        maxWaitMs: Long = 25_000L,
    ): com.openzeekr.app.carbridge.CarBtBridgeClient.ParkSpotPhotoResult? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val base = SentryNtfyStore.normalizeServer(serverUrl)
            val cmdTopic = commandTopic(topic)
            if (base.isEmpty() || cmdTopic.isEmpty()) return@withContext null
            val reqId = newRequestId()
            val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: return@withContext null
            val payload = buildJsonObject {
                put("cmd", "park_photo")
                put("reqId", reqId)
                if (force) put("force", true)
                put("ts", System.currentTimeMillis() / 1000L)
            }.toString()
            val pubOk = runCatching {
                val req = Request.Builder().url(url).post(payload.toRequestBody(jsonMediaType)).build()
                http.newCall(req).execute().use { it.isSuccessful }
            }.getOrDefault(false)
            if (!pubOk) return@withContext null
            val reply = awaitReplyStreaming(serverUrl, topic, maxWaitMs = maxWaitMs, since = "1m") {
                it.isParkPhotoReply && it.requestIdTag == reqId
            } ?: return@withContext null
            if (!reply.isAckOk || reply.isErrorReply) return@withContext null
            val attUrl = reply.attachmentUrl ?: return@withContext null
            val bytes = downloadSnapshotBytes(attUrl).getOrNull() ?: return@withContext null
            val meta = parseParkPhotoMeta(reply.message, reply.timeSec)
            com.openzeekr.app.carbridge.CarBtBridgeClient.ParkSpotPhotoResult(
                jpegBytes = bytes,
                capturedAtSec = meta.tsSec,
                lat = meta.lat,
                lon = meta.lon,
                cached = meta.cached,
            )
        }

    /** Downloads a bounded JPEG/PNG attachment directly into memory (verifying size cap & magic bytes). */
    fun downloadSnapshotBytes(attachmentUrl: String): Result<ByteArray> = runCatching {
        require(attachmentUrl.startsWith("https://", ignoreCase = true)) { "Attachment URL must use HTTPS" }
        val req = Request.Builder().url(attachmentUrl).get().build()
        downloadHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Snapshot HTTP ${resp.code}")
            val contentLen = resp.body?.contentLength() ?: -1L
            if (contentLen > MAX_SNAPSHOT_BYTES) error("Snapshot exceeds budget")
            val stream = resp.body?.byteStream() ?: error("Empty body")
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_SNAPSHOT_BYTES) error("Snapshot exceeds budget")
                out.write(buf, 0, n)
            }
            val bytes = out.toByteArray()
            val valid = bytes.size >= 4 && (
                (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) ||
                    (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte())
                )
            check(valid) { "Invalid JPEG/PNG" }
            bytes
        }
    }

    /** Requests incremental Trip & Charging logs over `ntfy` (`cmd: "sync_logs"`) as away-from-car fallback. */
    suspend fun requestSyncLogs(
        serverUrl: String,
        topic: String,
        sinceTripId: Long,
        sinceChargeId: Long,
        limit: Int = 25,
        maxWaitMs: Long = 14_000L,
    ): String? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        val cmdTopic = commandTopic(topic)
        if (base.isEmpty() || cmdTopic.isEmpty()) return@withContext null
        val reqId = newRequestId()
        val url = "$base/$cmdTopic".toHttpUrlOrNull() ?: return@withContext null
        val payload = buildJsonObject {
            put("cmd", "sync_logs")
            put("sinceTripId", sinceTripId.coerceAtLeast(0L))
            put("sinceChargeId", sinceChargeId.coerceAtLeast(0L))
            put("limit", limit.coerceIn(1, 40))
            put("reqId", reqId)
            put("ts", System.currentTimeMillis() / 1000L)
        }.toString()
        val pubOk = runCatching {
            val req = Request.Builder().url(url).post(payload.toRequestBody(jsonMediaType)).build()
            http.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
        if (!pubOk) return@withContext null
        val reply = awaitReplyStreaming(serverUrl, topic, maxWaitMs = maxWaitMs, since = "1m") {
            it.isLogsSyncReply && it.requestIdTag == reqId
        } ?: return@withContext null
        if (!reply.isAckOk || reply.message.isBlank()) return@withContext null
        reply.message
    }

    /** Fetch cached messages since [sinceCursorOrDuration] (`poll=1` closes immediately, 0 idle stream). */
    fun pollMessages(
        serverUrl: String,
        topic: String,
        sinceCursorOrDuration: String,
    ): Result<List<RawNtfyMessage>> = runCatching {
        val base = SentryNtfyStore.normalizeServer(serverUrl)
        require(base.isNotEmpty() && SentryNtfyStore.isValidTopic(topic)) { "Invalid ntfy server or topic" }
        val since = sinceCursorOrDuration.ifBlank { "12h" }
        val url = "$base/${topic.trim()}/json".toHttpUrlOrNull()
            ?.newBuilder()
            ?.addQueryParameter("poll", "1")
            ?.addQueryParameter("since", since)
            ?.build()
            ?: error("Malformed ntfy URL")

        val req = Request.Builder().url(url).get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("ntfy HTTP ${resp.code}")
            val body = resp.body?.string().orEmpty()
            parseNdjson(body)
        }
    }

    /** Parse NDJSON lines returned by `GET /<topic>/json?poll=1`. */
    internal fun parseNdjson(ndjson: String): List<RawNtfyMessage> {
        val out = ArrayList<RawNtfyMessage>()
        for (line in ndjson.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: continue
            if (obj.str("event") != "message") continue
            val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: continue
            val timeSec = obj.longOf("time") ?: (System.currentTimeMillis() / 1000L)
            val title = obj.str("title").orEmpty().ifBlank { "Sentry alert" }
            val msg = obj.str("message").orEmpty()
            val tags = (obj["tags"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
                .orEmpty()
            val att = obj["attachment"] as? JsonObject
            val attUrl = att?.str("url")?.takeIf { it.startsWith("https://", ignoreCase = true) }
            val attSize = att?.longOf("size")
            out += RawNtfyMessage(
                id = id,
                timeSec = timeSec,
                title = title,
                message = msg,
                tags = tags,
                attachmentUrl = attUrl,
                attachmentBytes = attSize,
            )
        }
        return out.sortedBy { it.timeSec }
    }

    /** Download a single JPEG attachment into [destFile], enforcing [MAX_SNAPSHOT_BYTES] and JPEG header. */
    fun downloadSnapshot(attachmentUrl: String, destFile: File): Result<Long> = runCatching {
        require(attachmentUrl.startsWith("https://", ignoreCase = true)) { "Attachment URL must use HTTPS" }
        val req = Request.Builder().url(attachmentUrl).get().build()
        downloadHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Snapshot HTTP ${resp.code}")
            val contentLen = resp.body?.contentLength() ?: -1L
            if (contentLen > MAX_SNAPSHOT_BYTES) {
                error("Snapshot exceeds ${MAX_SNAPSHOT_BYTES / 1024} KB budget")
            }
            val stream = resp.body?.byteStream() ?: error("Empty snapshot body")
            val tmp = File(destFile.parentFile?.apply { mkdirs() }, "${destFile.name}.${java.util.UUID.randomUUID()}.part")
            var total = 0L
            val header = ByteArray(2)
            var headerRead = 0
            try {
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(8 * 1024)
                    while (true) {
                        val n = stream.read(buf)
                        if (n <= 0) break
                        if (headerRead < 2) {
                            val take = minOf(2 - headerRead, n)
                            System.arraycopy(buf, 0, header, headerRead, take)
                            headerRead += take
                        }
                        total += n
                        if (total > MAX_SNAPSHOT_BYTES) {
                            error("Snapshot exceeds ${MAX_SNAPSHOT_BYTES / 1024} KB budget")
                        }
                        out.write(buf, 0, n)
                    }
                }
                val isJpegOrPng = headerRead >= 2 && (
                    (header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte()) ||
                        (header[0] == 0x89.toByte() && header[1] == 0x50.toByte())
                    )
                if (!isJpegOrPng) error("Attachment is not a valid JPEG/PNG image")
                if (destFile.exists()) destFile.delete()
                check(tmp.renameTo(destFile)) { "Could not finalize snapshot file" }
                total
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                throw t
            }
        }
    }

    fun isAttachmentExpiredError(errMessage: String?): Boolean {
        val m = errMessage.orEmpty()
        return "HTTP 404" in m || "HTTP 410" in m
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.longOf(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull
}
