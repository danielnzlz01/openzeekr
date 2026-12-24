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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * Direct 5 GHz Wi-Fi HTTP client for `radxa-bt-hud` v3 running on the Radxa Zero 3W AP
 * (`http://10.0.0.1:8765`).
 *
 * Uses dual Wi-Fi binding so `10.0.0.1` is reachable both over manual `aa-proxy` Wi-Fi and
 * over Wireless Android Auto's `10.0.0.x` Wi-Fi interface while 4G/5G remains active:
 *  1. Prefers the `TRANSPORT_WIFI` [Network] on `10.0.0.0/24` via [ConnectivityManager].
 *  2. Falls back to binding local socket source IP to any live `10.0.0.x` [NetworkInterface]
 *     (for Android versions that hide local-only AA Wi-Fi networks from `allNetworks`).
 *  3. Falls back to any active `TRANSPORT_WIFI` network or default socket factory.
 */
object RadxaBridgeClient {

    private const val TAG = "radxa_bridge"
    const val DEFAULT_BASE_URL = "http://10.0.0.1:8765"
    const val DEFAULT_AUTH_KEY = "oz-radxa-hud-v3"
    const val DEFAULT_LOG_MAX_BYTES = 200_000

    private const val SAVED_LOGS_DIR = "radxa_ota"
    private const val SAVED_LOGS_FILE = "radxa_saved_logs.json"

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

    data class SavedRadxaLogs(
        val capturedAtMs: Long,
        val status: RadxaStatus,
        val rawLogs: String,
    ) {
        val lineCount: Int
            get() = rawLogs.lineSequence().count { it.isNotBlank() }
    }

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

    private fun statusToJson(s: RadxaStatus) = buildJsonObject {
        put("ok", true)
        put("version", s.version)
        put("git_sha", s.gitSha)
        put("binary_sha256", s.binarySha256)
        put("uptime_sec", s.uptimeSec)
        if (s.cpuTempC != null && s.cpuTempC.isFinite()) put("cpu_temp_c", s.cpuTempC)
        put("bt_connected", s.btConnected)
        put("stream_active", s.streamActive)
        put("mode", s.mode)
        put("bitrate_kbps", s.bitrateKbps)
        put("fps", s.fps)
        put("kbps", s.kbps)
        put("drops", s.drops)
        put("jpeg_quality", s.jpegQuality)
        put("last_ota_status", s.lastOtaStatus)
    }

    private class LocalAddressSocketFactory(private val localAddr: InetAddress) : SocketFactory() {
        override fun createSocket(): Socket = Socket().apply {
            bind(InetSocketAddress(localAddr, 0))
        }

        override fun createSocket(host: String?, port: Int): Socket =
            Socket(host, port, localAddr, 0)

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            Socket(host, port, localHost ?: localAddr, localPort)

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            Socket(host, port, localAddr, 0)

        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            Socket(address, port, localAddress ?: localAddr, localPort)
    }

    @Suppress("DEPRECATION")
    private fun findRadxaWifiNetwork(context: Context): Pair<Network?, String> {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null to "no-cm"
        val networks = runCatching { cm.allNetworks }.getOrNull() ?: return null to "no-nets"
        var anyWifi: Network? = null
        val wifiIps = mutableListOf<String>()
        for (net in networks) {
            val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            if (anyWifi == null) anyWifi = net
            val lp = runCatching { cm.getLinkProperties(net) }.getOrNull() ?: continue
            for (la in lp.linkAddresses) {
                val addr = la.address
                if (addr is Inet4Address) {
                    val ip = addr.hostAddress.orEmpty()
                    wifiIps += ip
                    if (ip.startsWith("10.0.0.")) {
                        return net to "wifi-net:$ip"
                    }
                }
            }
        }
        return anyWifi to if (wifiIps.isEmpty()) "no-wifi-ip" else "wifi:${wifiIps.joinToString(",")}"
    }

    private fun findLocalRadxaInterfaceAddress(): InetAddress? {
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && a.hostAddress?.startsWith("10.0.0.") == true) {
                        return a
                    }
                }
            }
            null
        }.getOrNull()
    }

    private fun buildClient(
        context: Context,
        connectTimeoutMs: Long,
        readTimeoutMs: Long,
        writeTimeoutMs: Long,
    ): Pair<OkHttpClient, String> {
        val builder = OkHttpClient.Builder()
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(writeTimeoutMs, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)

        val (wifiNet, wifiDesc) = findRadxaWifiNetwork(context)
        if (wifiNet != null && wifiDesc.startsWith("wifi-net:10.0.0.")) {
            builder.socketFactory(wifiNet.socketFactory)
            return builder.build() to wifiDesc
        }
        val local10 = findLocalRadxaInterfaceAddress()
        if (local10 != null) {
            builder.socketFactory(LocalAddressSocketFactory(local10))
            return builder.build() to "iface:${local10.hostAddress}"
        }
        if (wifiNet != null) {
            builder.socketFactory(wifiNet.socketFactory)
            return builder.build() to wifiDesc
        }
        return builder.build() to "default($wifiDesc)"
    }

    suspend fun fetchStatus(
        context: Context,
        baseUrl: String = DEFAULT_BASE_URL,
        authKey: String = DEFAULT_AUTH_KEY,
        timeoutMs: Long = 2_500L,
    ): Result<RadxaStatus> = withContext(Dispatchers.IO) {
        val (client, route) = buildClient(context, timeoutMs, timeoutMs, timeoutMs)
        runCatching {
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
        }.onFailure { err ->
            Logx.w(TAG, "fetchStatus failed [$route]: ${err.javaClass.simpleName}: ${err.message}")
        }
    }

    suspend fun fetchLogs(
        context: Context,
        maxBytes: Int = DEFAULT_LOG_MAX_BYTES,
        baseUrl: String = DEFAULT_BASE_URL,
        authKey: String = DEFAULT_AUTH_KEY,
        timeoutMs: Long = 3_000L,
    ): Result<String> = withContext(Dispatchers.IO) {
        val (client, route) = buildClient(context, timeoutMs, timeoutMs, timeoutMs)
        runCatching {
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
        }.onFailure { err ->
            Logx.w(TAG, "fetchLogs failed [$route]: ${err.javaClass.simpleName}: ${err.message}")
        }
    }

    suspend fun pushOta(
        context: Context,
        binaryFile: File,
        expectedSha256: String,
        baseUrl: String = DEFAULT_BASE_URL,
        authKey: String = DEFAULT_AUTH_KEY,
    ): Result<OtaPushResult> = withContext(Dispatchers.IO) {
        val (client, route) = buildClient(
            context = context,
            connectTimeoutMs = 4_000L,
            readTimeoutMs = 45_000L,
            writeTimeoutMs = 45_000L,
        )
        runCatching {
            require(binaryFile.isFile && binaryFile.length() > 0L) { "OTA binary file missing" }
            val req = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/ota")
                .header("X-Radxa-Key", authKey)
                .header("X-Sha256", expectedSha256.lowercase())
                .post(binaryFile.asRequestBody(mediaOctetStream))
                .build()
            Logx.d(TAG, "Pushing Radxa OTA [$route] (${binaryFile.length()} B, sha=${expectedSha256.take(12)})")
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
        }.onFailure { err ->
            Logx.w(TAG, "pushOta failed [$route]: ${err.javaClass.simpleName}: ${err.message}")
        }
    }

    private fun savedLogsFile(context: Context): File =
        File(File(context.applicationContext.filesDir, SAVED_LOGS_DIR).apply { mkdirs() }, SAVED_LOGS_FILE)

    /**
     * Pulls live Radxa `/status` + `/logs` over `10.0.0.1:8765` and saves them persistently on the
     * phone so the next Debug Bundle upload automatically attaches them even if Radxa Wi-Fi is off.
     */
    suspend fun pullAndSaveLogsToPhone(
        context: Context,
        baseUrl: String = DEFAULT_BASE_URL,
        authKey: String = DEFAULT_AUTH_KEY,
    ): Result<SavedRadxaLogs> = withContext(Dispatchers.IO) {
        runCatching {
            val status = fetchStatus(context, baseUrl, authKey, timeoutMs = 3_000L).getOrThrow()
            val logs = fetchLogs(context, DEFAULT_LOG_MAX_BYTES, baseUrl, authKey, timeoutMs = 4_000L).getOrDefault("")
            val nowMs = System.currentTimeMillis()
            val snap = SavedRadxaLogs(capturedAtMs = nowMs, status = status, rawLogs = logs)
            saveLogsSnapshotToFile(savedLogsFile(context), snap)
            Logx.d(TAG, "Saved Radxa logs to phone (v${status.version}, ${snap.lineCount} lines)")
            snap
        }
    }

    internal fun saveLogsSnapshotToFile(file: File, snap: SavedRadxaLogs) {
        file.parentFile?.mkdirs()
        val obj = buildJsonObject {
            put("captured_at_ms", snap.capturedAtMs)
            put("status", statusToJson(snap.status))
            put("raw_logs", snap.rawLogs)
        }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(obj.toString(), Charsets.UTF_8)
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    fun loadSavedLogsSnapshot(context: Context): SavedRadxaLogs? =
        loadLogsSnapshotFromFile(savedLogsFile(context))

    internal fun loadLogsSnapshotFromFile(file: File): SavedRadxaLogs? {
        if (!file.isFile || file.length() == 0L) return null
        return runCatching {
            val obj = json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
            val capturedAt = obj["captured_at_ms"]?.jsonPrimitive?.longOrNull ?: file.lastModified()
            val statusObj = obj["status"]?.jsonObject ?: return null
            val status = parseStatusJson(statusObj.toString())
            val rawLogs = obj["raw_logs"]?.jsonPrimitive?.contentOrNull.orEmpty()
            SavedRadxaLogs(capturedAtMs = capturedAt, status = status, rawLogs = rawLogs)
        }.getOrNull()
    }

    fun deleteSavedLogsSnapshot(context: Context): Boolean =
        savedLogsFile(context).let { !it.exists() || it.delete() }
}
