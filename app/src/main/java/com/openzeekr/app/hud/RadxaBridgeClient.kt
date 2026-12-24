package com.openzeekr.app.hud

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.net.Inet4Address
import java.util.concurrent.TimeUnit

/**
 * Direct 5 GHz Wi-Fi HTTP client for `radxa-bt-hud` v3 running on the Radxa Zero 3W AP
 * (`http://10.0.0.1:8765`).
 *
 * Explicitly binds sockets to the `TRANSPORT_WIFI` [Network] (preferring the interface on
 * `10.0.0.0/24`) so Android does not route `10.0.0.1` over 5G mobile data while `aa-proxy`
 * has no internet uplink.
 */
object RadxaBridgeClient {

    private const val TAG = "radxa_bridge"
    const val DEFAULT_BASE_URL = "http://10.0.0.1:8765"
    const val DEFAULT_AUTH_KEY = "oz-radxa-hud-v3"
    const val DEFAULT_LOG_MAX_BYTES = 200_000

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val mediaOctetStream = "application/octet-stream".toMediaType()

    data class RadxaStatus(
        val version: String,
        val gitSha: String,
        val binarySha256: String,
        val uptimeSec: Long,
        val cpuTempC: Double?,
        val btConnected: Boolean,
        val streamActive: Boolean,
        val mode: String,
        val bitrateKbps: Int,
        val fps: Double,
        val kbps: Int,
        val drops: Int,
        val jpegQuality: Int,
        val lastOtaStatus: String,
    ) {
        val shortBinarySha: String
            get() = if (binarySha256.length >= 8) binarySha256.take(8) else binarySha256
    }

    data class OtaPushResult(
        val ok: Boolean,
        val status: String,
        val newSha256: String,
        val error: String = "",
    )

    internal fun parseStatusJson(raw: String): RadxaStatus {
        val obj = json.parseToJsonElement(raw).jsonObject
        val ok = obj["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        require(ok) { obj["error"]?.jsonPrimitive?.contentOrNull ?: "Radxa status returned ok=false" }
        return RadxaStatus(
            version = obj["version"]?.jsonPrimitive?.contentOrNull ?: "?",
            gitSha = obj["git_sha"]?.jsonPrimitive?.contentOrNull ?: "?",
            binarySha256 = obj["binary_sha256"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty(),
            uptimeSec = obj["uptime_sec"]?.jsonPrimitive?.longOrNull ?: 0L,
            cpuTempC = obj["cpu_temp_c"]?.jsonPrimitive?.doubleOrNull,
            btConnected = obj["bt_connected"]?.jsonPrimitive?.booleanOrNull ?: false,
            streamActive = obj["stream_active"]?.jsonPrimitive?.booleanOrNull ?: false,
            mode = obj["mode"]?.jsonPrimitive?.contentOrNull ?: "jpeg",
            bitrateKbps = obj["bitrate_kbps"]?.jsonPrimitive?.intOrNull ?: 350,
            fps = obj["fps"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
            kbps = obj["kbps"]?.jsonPrimitive?.intOrNull ?: 0,
            drops = obj["drops"]?.jsonPrimitive?.intOrNull ?: 0,
            jpegQuality = obj["jpeg_quality"]?.jsonPrimitive?.intOrNull ?: 0,
            lastOtaStatus = obj["last_ota_status"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }

    internal fun parseOtaResponseJson(raw: String): OtaPushResult {
        val obj = json.parseToJsonElement(raw).jsonObject
        val ok = obj["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        return OtaPushResult(
            ok = ok,
            status = obj["status"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            newSha256 = obj["new_sha256"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty(),
            error = obj["error"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }

    @Suppress("DEPRECATION")
    private fun findRadxaWifiNetwork(context: Context): Network? {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val networks = runCatching { cm.allNetworks }.getOrNull() ?: return null
        var anyWifi: Network? = null
        for (net in networks) {
            val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            if (anyWifi == null) anyWifi = net
            val lp = runCatching { cm.getLinkProperties(net) }.getOrNull() ?: continue
            val isRadxaSubnet = lp.linkAddresses.any { la ->
                val addr = la.address
                addr is Inet4Address && addr.hostAddress?.startsWith("10.0.0.") == true
            }
            if (isRadxaSubnet) {
                return net
            }
        }
        return anyWifi
    }

    private fun buildClient(
        context: Context,
        connectTimeoutMs: Long,
        readTimeoutMs: Long,
        writeTimeoutMs: Long,
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(writeTimeoutMs, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
        findRadxaWifiNetwork(context)?.let { net ->
            builder.socketFactory(net.socketFactory)
        }
        return builder.build()
    }

    suspend fun fetchStatus(
        context: Context,
        baseUrl: String = DEFAULT_BASE_URL,
        authKey: String = DEFAULT_AUTH_KEY,
        timeoutMs: Long = 2_500L,
    ): Result<RadxaStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val client = buildClient(context, timeoutMs, timeoutMs, timeoutMs)
            val req = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/status")
                .header("X-Radxa-Key", authKey)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    error("HTTP ${resp.code}: ${body.take(160)}")
                }
                parseStatusJson(body)
            }
        }
    }

    suspend fun fetchLogs(
        context: Context,
        maxBytes: Int = DEFAULT_LOG_MAX_BYTES,
        baseUrl: String = DEFAULT_BASE_URL,
        authKey: String = DEFAULT_AUTH_KEY,
        timeoutMs: Long = 3_000L,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val client = buildClient(context, timeoutMs, timeoutMs, timeoutMs)
            val req = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/logs?max_bytes=${maxBytes.coerceIn(1024, 512 * 1024)}")
                .header("X-Radxa-Key", authKey)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    error("HTTP ${resp.code}: ${body.take(160)}")
                }
                body
            }
        }
    }

    suspend fun pushOta(
        context: Context,
        binaryFile: File,
        expectedSha256: String,
        baseUrl: String = DEFAULT_BASE_URL,
        authKey: String = DEFAULT_AUTH_KEY,
    ): Result<OtaPushResult> = withContext(Dispatchers.IO) {
        runCatching {
            require(binaryFile.isFile && binaryFile.length() > 0L) { "OTA binary file missing" }
            val client = buildClient(
                context = context,
                connectTimeoutMs = 4_000L,
                readTimeoutMs = 45_000L,
                writeTimeoutMs = 45_000L,
            )
            val req = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/ota")
                .header("X-Radxa-Key", authKey)
                .header("X-Sha256", expectedSha256.lowercase())
                .post(binaryFile.asRequestBody(mediaOctetStream))
                .build()
            Logx.d(TAG, "Pushing Radxa OTA (${binaryFile.length()} B, sha=${expectedSha256.take(12)})")
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val parsedErr = runCatching { parseOtaResponseJson(body).error }.getOrNull()
                    error("Radxa OTA HTTP ${resp.code}${if (!parsedErr.isNullOrBlank()) ": $parsedErr" else ""}")
                }
                val parsed = parseOtaResponseJson(body)
                if (!parsed.ok) {
                    error(parsed.error.ifBlank { "Radxa rejected OTA" })
                }
                parsed
            }
        }
    }
}
