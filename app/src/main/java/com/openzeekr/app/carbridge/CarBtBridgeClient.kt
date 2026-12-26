package com.openzeekr.app.carbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.sentryntfy.SnapshotQuality
import com.openzeekr.app.sentryntfy.SnapshotView
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional local-first Classic Bluetooth RFCOMM/SPP client paired with `zeekr-shortcut-car`'s
 * `CarBtBridgeServer`.
 *
 * - Attempts direct encrypted RFCOMM only when the car's paired Classic BT ACL is actively
 *   connected (so remote/parked requests never pay a BT connect delay).
 * - Serializes RFCOMM exchanges via a [Mutex] so concurrent callers never collide on the same
 *   Classic BT `(MAC, UUID)` channel.
 * - Uses an active socket-closing watchdog on both `connect()` and `readFrame()` so blocking
 *   `BluetoothSocket` syscalls can never hang indefinitely.
 * - Uses a short connect-failure cooldown (`10 s`) only when RFCOMM connect fails (never locking
 *   out subsequent BT calls after a single mid-transfer read error).
 */
object CarBtBridgeClient {

    val BRIDGE_UUID: UUID = UUID.fromString("9f4c2a10-7b3e-4d5a-9c81-3e2f1a0b5c7d")
    val EVENT_STREAM_UUID: UUID = UUID.fromString("9f4c2a10-7b3e-4d5a-9c81-3e2f1a0b5c7e")

    const val MAX_JSON_BYTES = 64 * 1024
    const val MAX_REQ_BIN_BYTES = 512 * 1024
    const val MAX_RESP_BIN_BYTES = 4 * 1024 * 1024
    const val PACED_CHUNK_BYTES = 4 * 1024
    const val PACED_ACK_BYTE = 0x06

    private const val WRITE_CHUNK_BYTES = 16 * 1024
    private const val AUTH_SALT = "oz-bt-v1:"
    private const val AUTH_HEX_LEN = 32
    private const val CONNECT_TIMEOUT_MS = 4_000L
    private const val MUTEX_ACQUIRE_TIMEOUT_MS = 10_000L
    internal const val CONNECT_FAILURE_COOLDOWN_MS = 10_000L

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val rfcommMutex = Mutex()
    private val socketWatchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "CarBtBridgeClientWatchdog").apply { isDaemon = true }
    }

    @Volatile
    private var lastConnectFailureAtMs: Long = 0L

    @Volatile
    private var lastUsedTransport: String = ""

    @Volatile
    private var lastErrorSummary: String = ""

    data class Frame(
        val json: String,
        val binary: ByteArray = ByteArray(0),
    )

    data class BtReply(
        val ok: Boolean,
        val reqId: String,
        val tags: String,
        val title: String,
        val message: String,
        val cfgVersion: Long?,
        val binary: ByteArray = ByteArray(0),
    ) {
        val isSkippedManual: Boolean
            get() = tags.split(',').any { it.trim().equals("skipped_manual", ignoreCase = true) }
    }

    /** Clears connect-failure cooldown when a fresh BT ACL connects or the user explicitly retries. */
    fun resetFailureCooldown() {
        lastConnectFailureAtMs = 0L
    }

    /** Last successful transport observed (`"bt"`, `"ntfy"`, or `""`). */
    fun lastTransport(): String = lastUsedTransport

    /** Human-readable detail of the most recent BT RFCOMM failure (or `""` if last call succeeded). */
    fun lastErrorDetail(): String = lastErrorSummary

    internal fun noteTransport(transport: String) {
        lastUsedTransport = transport
    }

    /** Derives the same 32-hex-char (128-bit) auth token as `CarBtBridgeServer.computeAuthToken`. */
    fun computeAuthToken(topic: String): String {
        val trimmed = topic.trim()
        if (!SentryNtfyStore.isValidTopic(trimmed)) return ""
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((AUTH_SALT + trimmed).toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(AUTH_HEX_LEN)
        for (b in digest) {
            if (sb.length >= AUTH_HEX_LEN) break
            val v = b.toInt() and 0xFF
            sb.append(Character.forDigit((v ushr 4) and 0xF, 16))
            sb.append(Character.forDigit(v and 0xF, 16))
        }
        return sb.toString()
    }

    /** Injects `"auth"` (and optional `"paced": true` + `"pacedChunkBytes"`) into a command JSON object string. */
    internal fun injectAuth(commandJson: String, authToken: String, paced: Boolean = false): String? {
        if (authToken.length != AUTH_HEX_LEN) return null
        val obj = runCatching { json.parseToJsonElement(commandJson).jsonObject }.getOrNull() ?: return null
        val merged = buildJsonObject {
            for ((k, v) in obj) {
                put(k, v)
            }
            put("auth", authToken)
            if (paced) {
                put("paced", true)
                put("pacedChunkBytes", PACED_CHUNK_BYTES)
            }
        }
        return merged.toString()
    }

    internal fun writeFrame(out: OutputStream, jsonStr: String, binary: ByteArray = ByteArray(0)) {
        val jsonBytes = jsonStr.toByteArray(Charsets.UTF_8)
        require(jsonBytes.isNotEmpty() && jsonBytes.size <= MAX_JSON_BYTES) {
            "JSON frame size out of bounds: ${jsonBytes.size}"
        }
        require(binary.size <= MAX_REQ_BIN_BYTES) {
            "Binary request frame size out of bounds: ${binary.size}"
        }
        val dos = DataOutputStream(BufferedOutputStream(out, WRITE_CHUNK_BYTES))
        dos.writeInt(jsonBytes.size)
        dos.write(jsonBytes)
        dos.writeInt(binary.size)
        dos.flush()
        if (binary.isNotEmpty()) {
            var offset = 0
            while (offset < binary.size) {
                val step = minOf(WRITE_CHUNK_BYTES, binary.size - offset)
                dos.write(binary, offset, step)
                dos.flush()
                offset += step
            }
        }
    }

    internal fun readFrame(input: InputStream, maxBinaryBytes: Int = MAX_RESP_BIN_BYTES): Frame {
        val dis = DataInputStream(BufferedInputStream(input, WRITE_CHUNK_BYTES))
        val jsonLen = try {
            dis.readInt()
        } catch (e: IOException) {
            throw IOException("at jsonLen: ${e.message ?: e.javaClass.simpleName}", e)
        }
        if (jsonLen <= 0 || jsonLen > MAX_JSON_BYTES) {
            throw IOException("Invalid JSON reply length: $jsonLen")
        }
        val jsonBytes = ByteArray(jsonLen)
        readExact(dis, jsonBytes, "jsonBody")
        val binLen = try {
            dis.readInt()
        } catch (e: IOException) {
            throw IOException("at binLen (json=$jsonLen): ${e.message ?: e.javaClass.simpleName}", e)
        }
        if (binLen < 0 || binLen > maxBinaryBytes) {
            throw IOException("Invalid binary reply length: $binLen")
        }
        val binBytes = ByteArray(binLen)
        if (binLen > 0) {
            readExact(dis, binBytes, "binBody")
        }
        return Frame(String(jsonBytes, Charsets.UTF_8), binBytes)
    }

    /**
     * In-socket paced binary frame reader paired with `CarBtBridgeServer.writeFramePaced`:
     * reads the binary body in 8 KB slices and writes a 1-byte `0x06` ACK after each slice when
     * `binLen > PACED_CHUNK_BYTES` so SA8295 RFCOMM buffers never stall while staying on 1 socket.
     */
    internal fun readFramePaced(
        input: InputStream,
        output: OutputStream,
        maxBinaryBytes: Int = MAX_RESP_BIN_BYTES,
    ): Frame {
        val dis = DataInputStream(BufferedInputStream(input, PACED_CHUNK_BYTES))
        val jsonLen = try {
            dis.readInt()
        } catch (e: IOException) {
            throw IOException("at jsonLen: ${e.message ?: e.javaClass.simpleName}", e)
        }
        if (jsonLen <= 0 || jsonLen > MAX_JSON_BYTES) {
            throw IOException("Invalid JSON reply length: $jsonLen")
        }
        val jsonBytes = ByteArray(jsonLen)
        readExact(dis, jsonBytes, "jsonBody")
        val binLen = try {
            dis.readInt()
        } catch (e: IOException) {
            throw IOException("at binLen (json=$jsonLen): ${e.message ?: e.javaClass.simpleName}", e)
        }
        if (binLen < 0 || binLen > maxBinaryBytes) {
            throw IOException("Invalid binary reply length: $binLen")
        }
        val binBytes = ByteArray(binLen)
        if (binLen > 0) {
            if (binLen <= PACED_CHUNK_BYTES) {
                readExact(dis, binBytes, "binBody")
            } else {
                var pos = 0
                while (pos < binLen) {
                    val step = minOf(PACED_CHUNK_BYTES, binLen - pos)
                    readExactRange(dis, binBytes, pos, step, "pacedBin")
                    pos += step
                    output.write(PACED_ACK_BYTE)
                    output.flush()
                }
            }
        }
        return Frame(String(jsonBytes, Charsets.UTF_8), binBytes)
    }

    private fun readExact(input: InputStream, dest: ByteArray, stage: String) {
        readExactRange(input, dest, 0, dest.size, stage)
    }

    private fun readExactRange(input: InputStream, dest: ByteArray, off: Int, len: Int, stage: String) {
        var got = 0
        while (got < len) {
            val n = try {
                input.read(dest, off + got, len - got)
            } catch (e: IOException) {
                throw IOException("at $stage ${off + got}/${dest.size}: ${e.message ?: e.javaClass.simpleName}", e)
            }
            if (n < 0) {
                throw IOException("at $stage ${off + got}/${dest.size}: EOF")
            }
            got += n
        }
    }

    /**
     * Runs a blocking socket operation with an active timer and coroutine-cancellation hook that
     * invokes [closeTarget] immediately on timeout or cancellation. Standard `withTimeoutOrNull`
     * cannot interrupt blocking `BluetoothSocket.connect()` or `InputStream.read()` calls.
     */
    internal suspend fun <T> runWithActiveCloseTimeout(
        timeoutMs: Long,
        closeTarget: () -> Unit,
        block: () -> T,
    ): T? {
        val timedOut = AtomicBoolean(false)
        val guard = socketWatchdog.schedule(
            {
                timedOut.set(true)
                runCatching { closeTarget() }
            },
            timeoutMs.coerceAtLeast(1L),
            TimeUnit.MILLISECONDS,
        )
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
            runCatching { closeTarget() }
        }
        return try {
            block()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            if (timedOut.get()) null else throw t
        } finally {
            guard.cancel(false)
            cancelHandle?.dispose()
        }
    }

    internal fun parseReply(frame: Frame): BtReply? {
        val obj = runCatching { json.parseToJsonElement(frame.json).jsonObject }.getOrNull() ?: return null
        val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull ?: false
        val reqId = (obj["reqId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val tags = (obj["tags"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val title = (obj["title"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val message = (obj["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val cfgVer = (obj["cfgVersion"] as? JsonPrimitive)?.longOrNull
        return BtReply(
            ok = ok,
            reqId = reqId,
            tags = tags,
            title = title,
            message = message,
            cfgVersion = cfgVer,
            binary = frame.binary,
        )
    }

    internal fun isValidJpegOrPng(bytes: ByteArray): Boolean {
        if (bytes.size < 4 || bytes.size > MAX_RESP_BIN_BYTES) return false
        val jpeg = bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
        val png = bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte()
        return jpeg || png
    }

    /** True when the phone currently has an active Classic Bluetooth ACL link to the car. */
    fun isCarBtLinkActive(context: Context): Boolean = findConnectedCarDevice(context) != null

    @SuppressLint("MissingPermission")
    internal fun findConnectedCarDevice(context: Context): BluetoothDevice? {
        if (!BtAutoSentryStore.hasBluetoothConnectPermission(context)) return null
        val btStore = BtAutoSentryStore.get(context)
        val btCfg = btStore.current()
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return null
        val adapter = mgr.adapter ?: return null
        if (!adapter.isEnabled) return null
        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        if (bonded.isEmpty()) return null

        val target = bonded.firstOrNull { dev ->
            val addr = runCatching { dev.address }.getOrNull()
            val name = runCatching { dev.name }.getOrNull()
            BtAutoSentryStore.matchesTargetDevice(btCfg.deviceMac, addr, name, isBonded = true)
        } ?: return null

        val addr = runCatching { target.address }.getOrNull() ?: return null
        val connectedByStore = btStore.isAclConnected(addr)
        val connectedByReflection = runCatching {
            val m = target.javaClass.getMethod("isConnected")
            (m.invoke(target) as? Boolean) == true
        }.getOrDefault(false)
        return if (connectedByStore || connectedByReflection) target else null
    }

    /**
     * Attempts a single serialized, framed RFCOMM exchange with `zeekr-shortcut-car`.
     * Returns `null` immediately if BT isn't actively connected, permission is missing, connect
     * cooldown is active, or the car's RFCOMM server is unreachable — allowing callers to fall back
     * to `ntfy` without ever wedging the BT socket or blocking concurrent callers.
     */
    @SuppressLint("MissingPermission")
    suspend fun sendCommand(
        context: Context,
        topic: String,
        commandJson: String,
        binaryPayload: ByteArray = ByteArray(0),
        readTimeoutMs: Long = 12_000L,
        paced: Boolean = false,
    ): BtReply? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (lastConnectFailureAtMs > 0L && (now - lastConnectFailureAtMs) < CONNECT_FAILURE_COOLDOWN_MS) {
            lastErrorSummary = "BT connect cooldown"
            return@withContext null
        }
        val auth = computeAuthToken(topic)
        if (auth.isEmpty()) {
            lastErrorSummary = "Invalid ntfy topic"
            return@withContext null
        }
        val signedJson = injectAuth(commandJson, auth, paced = paced) ?: return@withContext null
        val device = findConnectedCarDevice(context)
        if (device == null) {
            lastErrorSummary = "Car Bluetooth not connected"
            return@withContext null
        }

        val acquired = withTimeoutOrNull(MUTEX_ACQUIRE_TIMEOUT_MS) {
            rfcommMutex.lock()
            true
        } ?: false
        if (!acquired) {
            lastErrorSummary = "BT channel busy"
            Logx.d("carbridge", "BT RFCOMM busy (> ${MUTEX_ACQUIRE_TIMEOUT_MS}ms) -> falling back")
            return@withContext null
        }

        var socket: BluetoothSocket? = null
        var connectPhase = true
        try {
            val s = device.createRfcommSocketToServiceRecord(BRIDGE_UUID)
            socket = s
            val connected = runWithActiveCloseTimeout(
                timeoutMs = CONNECT_TIMEOUT_MS,
                closeTarget = { runCatching { s.close() } },
            ) {
                s.connect()
                true
            } ?: false
            if (!connected) {
                runCatching { s.close() }
                lastConnectFailureAtMs = System.currentTimeMillis()
                lastErrorSummary = "BT connect timed out"
                Logx.d("carbridge", "BT RFCOMM connect timed out -> falling back")
                return@withContext null
            }

            connectPhase = false
            lastConnectFailureAtMs = 0L
            CarBtEventService.ensureRunningIfConnected(context)

            val replyFrame = runWithActiveCloseTimeout(
                timeoutMs = readTimeoutMs,
                closeTarget = { runCatching { s.close() } },
            ) {
                writeFrame(s.outputStream, signedJson, binaryPayload)
                if (paced) {
                    readFramePaced(s.inputStream, s.outputStream, MAX_RESP_BIN_BYTES)
                } else {
                    readFrame(s.inputStream, MAX_RESP_BIN_BYTES)
                }
            }
            if (replyFrame == null) {
                runCatching { s.close() }
                lastErrorSummary = "Car reply timed out (${readTimeoutMs / 1000L}s)"
                Logx.d("carbridge", "BT RFCOMM reply timed out (${readTimeoutMs}ms)")
                return@withContext null
            }
            val parsed = parseReply(replyFrame)
            if (parsed != null) {
                lastConnectFailureAtMs = 0L
                lastErrorSummary = if (parsed.ok) "" else parsed.message.ifBlank { parsed.title }
                noteTransport("bt")
            } else {
                lastErrorSummary = "Malformed car reply"
            }
            parsed
        } catch (ce: CancellationException) {
            runCatching { socket?.close() }
            throw ce
        } catch (t: Throwable) {
            val msg = t.message?.take(120)?.trim().orEmpty()
            if (connectPhase) {
                lastConnectFailureAtMs = System.currentTimeMillis()
                lastErrorSummary = if (msg.isNotEmpty()) {
                    "BT connect failed (${t.javaClass.simpleName}: $msg)"
                } else {
                    "BT connect failed (${t.javaClass.simpleName})"
                }
            } else {
                // Do NOT trip the global connect cooldown on a mid-transfer read/EOF error
                lastErrorSummary = if (msg.isNotEmpty()) {
                    "BT transfer interrupted ($msg)"
                } else {
                    "BT transfer interrupted (${t.javaClass.simpleName})"
                }
            }
            Logx.d("carbridge", "BT RFCOMM error [$lastErrorSummary]")
            null
        } finally {
            runCatching { socket?.close() }
            rfcommMutex.unlock()
        }
    }

    /** Local-first `cmd: "status"` live telemetry over Bluetooth RFCOMM. */
    suspend fun requestLiveStatusWithRaw(
        context: Context,
        topic: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): SentryNtfyClient.LiveStatusReply? {
        val reqId = SentryNtfyClient.newRequestId(nowSec)
        val payload = buildJsonObject {
            put("cmd", "status")
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        val reply = sendCommand(context, topic, payload, readTimeoutMs = 8_000L) ?: return null
        if (!reply.ok || reply.message.isBlank()) return null
        val parsed = CarBridgeStore.parseLiveStatusJson(
            rawJson = reply.message,
            receivedAtMs = System.currentTimeMillis(),
        ) ?: return null
        return SentryNtfyClient.LiveStatusReply(parsed, reply.message)
    }

    /** Local-first `cmd: "diag_state"` compact internal state probe over Bluetooth RFCOMM. */
    suspend fun requestDiagState(
        context: Context,
        topic: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): String? {
        val reqId = SentryNtfyClient.newRequestId(nowSec)
        val payload = buildJsonObject {
            put("cmd", "diag_state")
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        val reply = sendCommand(context, topic, payload, readTimeoutMs = 10_000L) ?: return null
        return reply.message.takeIf { reply.ok && it.isNotBlank() }
    }

    /** Local-first `snap` / `enhance` / `event` over Bluetooth RFCOMM (JPEG returned directly in `binary`). */
    suspend fun requestSnapshot(
        context: Context,
        topic: String,
        cmd: String,
        reqId: String,
        view: SnapshotView,
        quality: SnapshotQuality,
        eventTimeSec: Long? = null,
        eventId: String? = null,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): BtReply? {
        val payload = buildJsonObject {
            put("cmd", cmd)
            put("reqId", reqId)
            put("view", view.wire)
            put("quality", quality.wire)
            put("ts", nowSec)
            if (eventTimeSec != null && eventTimeSec > 0L) put("eventTimeSec", eventTimeSec)
            if (!eventId.isNullOrBlank()) put("eventId", eventId)
        }.toString()
        return sendCommand(context, topic, payload, readTimeoutMs = 28_000L, paced = true)
    }

    /** Local-first `cmd: "sunshade"` over Bluetooth RFCOMM. */
    suspend fun sendSunshade(
        context: Context,
        topic: String,
        action: String,
        reqId: String,
        auto: Boolean = false,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): BtReply? {
        val act = action.trim().lowercase()
        if (act != "open" && act != "close") return null
        val payload = buildJsonObject {
            put("cmd", "sunshade")
            put("action", act)
            if (auto) put("auto", true)
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        return sendCommand(context, topic, payload, readTimeoutMs = 8_000L)
    }

    /** Local-first `cmd: "secure_all"` over Bluetooth RFCOMM. */
    suspend fun sendSecureAll(
        context: Context,
        topic: String,
        armSentry: Boolean,
        reqId: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): BtReply? {
        val payload = buildJsonObject {
            put("cmd", "secure_all")
            put("armSentry", armSentry)
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        return sendCommand(context, topic, payload, readTimeoutMs = 20_000L)
    }

    /** Local-first `cmd: "warn"` preset over Bluetooth RFCOMM. */
    suspend fun sendWarnPreset(
        context: Context,
        topic: String,
        preset: String,
        lang: String,
        chime: Boolean,
        lights: Boolean,
        target: String = "exterior",
        reqId: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): BtReply? {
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
        return sendCommand(context, topic, payload, readTimeoutMs = 12_000L)
    }

    /** Local-first `cmd: "warn_audio"` with direct WAV bytes over Bluetooth RFCOMM (zero ntfy upload). */
    suspend fun sendWarnCustomAudio(
        context: Context,
        topic: String,
        wavBytes: ByteArray,
        chime: Boolean,
        lights: Boolean,
        target: String = "exterior",
        reqId: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): BtReply? {
        if (wavBytes.size !in 45..MAX_REQ_BIN_BYTES) return null
        val payload = buildJsonObject {
            put("cmd", "warn_audio")
            put("reqId", reqId)
            put("chime", chime)
            put("lights", lights)
            put("target", target)
            put("ts", nowSec)
        }.toString()
        return sendCommand(context, topic, payload, binaryPayload = wavBytes, readTimeoutMs = 14_000L)
    }

    /** Local-first `cmd: "save_deter_audio"` with direct WAV bytes (or clear) over Bluetooth RFCOMM. */
    suspend fun sendSaveDeterAudio(
        context: Context,
        topic: String,
        slot: String,
        label: String,
        wavBytes: ByteArray?,
        clear: Boolean = false,
        reqId: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): BtReply? {
        val cleanSlot = slot.trim().lowercase()
        if (cleanSlot != "tier3" && cleanSlot != "tier4") return null
        if (!clear && (wavBytes == null || wavBytes.size !in 45..MAX_REQ_BIN_BYTES)) return null
        val payload = buildJsonObject {
            put("cmd", "save_deter_audio")
            put("reqId", reqId)
            put("slot", cleanSlot)
            put("label", label.trim().take(48))
            put("clear", clear)
            put("ts", nowSec)
        }.toString()
        return sendCommand(
            context = context,
            topic = topic,
            commandJson = payload,
            binaryPayload = if (clear) ByteArray(0) else (wavBytes ?: ByteArray(0)),
            readTimeoutMs = 16_000L,
        )
    }

    /** Local-first `cmd: "test_deter"` over Bluetooth RFCOMM. */
    suspend fun sendTestDeter(
        context: Context,
        topic: String,
        tier: String,
        profile: DeterTierProfile,
        lang: String,
        reqId: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): BtReply? {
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
        return sendCommand(context, topic, payload, readTimeoutMs = 20_000L)
    }

    internal fun buildClimateHandoffJson(
        tempC: Double,
        mode: String,
        validUntilSec: Long,
        reqId: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        rapid: Boolean? = null,
    ): String = buildJsonObject {
        put("cmd", "climate_handoff")
        put("reqId", reqId)
        put("tempC", tempC)
        put("mode", mode)
        if (rapid != null) put("rapid", rapid)
        put("validUntilSec", validUntilSec.coerceAtLeast(0L))
        put("ts", nowSec)
    }.toString()

    /** Local-first `cmd: "climate_handoff"` over Bluetooth RFCOMM (zero LTE needed underground). */
    suspend fun sendClimateHandoff(
        context: Context,
        topic: String,
        tempC: Double,
        mode: String,
        validUntilSec: Long,
        reqId: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        rapid: Boolean? = null,
    ): BtReply? {
        val payload = buildClimateHandoffJson(tempC, mode, validUntilSec, reqId, nowSec, rapid)
        return sendCommand(context, topic, payload, readTimeoutMs = 8_000L)
    }

    internal fun buildCarActionJson(
        action: String,
        reqId: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): String = buildJsonObject {
        put("cmd", "car_action")
        put("action", action.trim().lowercase())
        put("reqId", reqId)
        put("ts", nowSec)
    }.toString()

    /** Local-first `cmd: "car_action"` over Bluetooth RFCOMM. */
    suspend fun sendCarAction(
        context: Context,
        topic: String,
        action: String,
        reqId: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): BtReply? {
        val payload = buildCarActionJson(action, reqId, nowSec)
        return sendCommand(context, topic, payload, readTimeoutMs = 15_000L)
    }

    /** Local-first `cmd: "usb_list"` over Bluetooth RFCOMM with explicit `usbMounted` status. */
    suspend fun requestUsbPhotoListDetailed(
        context: Context,
        topic: String,
        limit: Int = 24,
        reqId: String = SentryNtfyClient.newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): SentryNtfyClient.UsbPhotoListResult? {
        val payload = buildJsonObject {
            put("cmd", "usb_list")
            put("limit", limit.coerceIn(1, 48))
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        val reply = sendCommand(context, topic, payload, readTimeoutMs = 10_000L) ?: return null
        if (!reply.ok) return null
        return SentryNtfyClient.parseUsbPhotoListDetailed(reply.message)
    }

    /** Local-first `cmd: "usb_list"` over Bluetooth RFCOMM. */
    suspend fun requestUsbPhotoList(
        context: Context,
        topic: String,
        limit: Int = 24,
        reqId: String = SentryNtfyClient.newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): List<SentryNtfyClient.UsbPhotoEntry>? =
        requestUsbPhotoListDetailed(context, topic, limit, reqId, nowSec)?.files

    /** Local-first `cmd: "usb_photo"` binary JPEG fetch over Bluetooth RFCOMM (with 1 fast retry). */
    suspend fun fetchUsbPhotoBytes(
        context: Context,
        topic: String,
        fileName: String,
        quality: SnapshotQuality = SnapshotQuality.STANDARD,
        view: SnapshotView = SnapshotView.ALL,
        reqId: String = SentryNtfyClient.newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): ByteArray? {
        for (attempt in 0..1) {
            val attemptReqId = if (attempt == 0) reqId else SentryNtfyClient.newRequestId()
            val payload = buildJsonObject {
                put("cmd", "usb_photo")
                put("file", fileName.trim())
                put("view", view.wire)
                put("quality", quality.wire)
                put("reqId", attemptReqId)
                put("ts", if (attempt == 0) nowSec else System.currentTimeMillis() / 1000L)
            }.toString()
            val timeoutMs = if (attempt == 0) 14_000L else 12_000L
            val reply = sendCommand(context, topic, payload, readTimeoutMs = timeoutMs, paced = true)
            if (reply != null && reply.ok && isValidJpegOrPng(reply.binary)) {
                return reply.binary
            }
            // Only retry if the car BT ACL is still connected and we didn't fail at RFCOMM connect
            if (attempt == 0 && lastConnectFailureAtMs == 0L && isCarBtLinkActive(context)) {
                Logx.d("carbridge", "BT usb_photo attempt #1 interrupted ($lastErrorSummary) -> fast retry (car RAM cache)")
                kotlinx.coroutines.delay(250L)
                continue
            }
            return null
        }
        return null
    }

    /** Bluetooth-only `cmd: "usb_video_list"` listing recent MP4 clips from `DCIM/EVCam_Video`. */
    suspend fun requestUsbVideoList(
        context: Context,
        topic: String,
        limit: Int = 30,
        reqId: String = SentryNtfyClient.newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): SentryNtfyClient.UsbVideoListResult? {
        val payload = buildJsonObject {
            put("cmd", "usb_video_list")
            put("limit", limit.coerceIn(1, 48))
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        val reply = sendCommand(context, topic, payload, readTimeoutMs = 26_000L) ?: return null
        if (!reply.ok) return null
        return SentryNtfyClient.parseUsbVideoListJson(reply.message)
    }

    data class UsbEventVideoSibling(
        val name: String,
        val displayName: String,
        val bytes: Long,
    )

    data class UsbEventVideoMatch(
        val usbMounted: Boolean,
        val found: Boolean,
        /** `"factory_sentry"` when matched from Zeekr OS's factory Sentry folder, or `"evcam"` fallback. */
        val source: String,
        val name: String,
        val displayName: String,
        val tsSec: Long,
        val bytes: Long,
        val durationSec: Int,
        val locked: Boolean,
        val suggestedPosMs: Long,
        /** Exact offset (ms) of the triggering Sentry event inside this clip, if known. */
        val eventPosMs: Long? = null,
        val siblings: List<UsbEventVideoSibling>,
        val scanSummaryJson: String,
    )

    fun parseUsbEventVideoJson(raw: String?): UsbEventVideoMatch? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            val usbMounted = (obj["usbMounted"] as? JsonPrimitive)?.booleanOrNull ?: true
            val found = (obj["found"] as? JsonPrimitive)?.booleanOrNull ?: false
            val source = (obj["source"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val name = (obj["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val displayName = (obj["displayName"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { name }
            val tsSec = (obj["tsSec"] as? JsonPrimitive)?.longOrNull ?: 0L
            val bytes = (obj["bytes"] as? JsonPrimitive)?.longOrNull ?: 0L
            val durationSec = (obj["durationSec"] as? JsonPrimitive)?.longOrNull?.toInt() ?: 0
            val locked = (obj["locked"] as? JsonPrimitive)?.booleanOrNull ?: false
            val suggestedPosMs = (obj["suggestedPosMs"] as? JsonPrimitive)?.longOrNull ?: 0L
            val eventPosMs = (obj["eventPosMs"] as? JsonPrimitive)?.longOrNull?.coerceAtLeast(0L)
            val siblings = (obj["siblings"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { el ->
                val so = el as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                val sName = (so["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val sDisp = (so["displayName"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { sName }
                val sBytes = (so["bytes"] as? JsonPrimitive)?.longOrNull ?: 0L
                UsbEventVideoSibling(name = sName, displayName = sDisp, bytes = sBytes)
            }.orEmpty()
            val scanStr = obj["scan"]?.toString().orEmpty()
            UsbEventVideoMatch(
                usbMounted = usbMounted,
                found = found && name.isNotBlank(),
                source = source,
                name = name,
                displayName = displayName,
                tsSec = tsSec,
                bytes = bytes,
                durationSec = durationSec,
                locked = locked,
                suggestedPosMs = suggestedPosMs.coerceAtLeast(0L),
                eventPosMs = eventPosMs,
                siblings = siblings,
                scanSummaryJson = scanStr,
            )
        }.getOrNull()
    }

    /**
     * Bluetooth-only `cmd: "usb_video_find"` matching the Sentry event timestamp against Zeekr OS's
     * Factory Sentry USB folder first, falling back to `DCIM/EVCam_Video` only if no factory clip matches.
     */
    suspend fun findUsbEventVideo(
        context: Context,
        topic: String,
        eventTsSec: Long,
        windowSec: Int = 180,
        includeScan: Boolean = false,
        reqId: String = SentryNtfyClient.newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): UsbEventVideoMatch? {
        val payload = buildJsonObject {
            put("cmd", "usb_video_find")
            put("eventTsSec", eventTsSec.coerceAtLeast(0L))
            put("windowSec", windowSec.coerceIn(30, 900))
            if (includeScan) put("includeScan", true)
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        val reply = sendCommand(context, topic, payload, readTimeoutMs = 26_000L) ?: return null
        if (!reply.ok) return null
        return parseUsbEventVideoJson(reply.message)
    }

    /** Bluetooth-only `cmd: "usb_video_thumb"` extracting a JPEG keyframe at [posMs] from a car USB video. */
    suspend fun fetchUsbVideoThumb(
        context: Context,
        topic: String,
        fileName: String,
        posMs: Long,
        view: SnapshotView = SnapshotView.ALL,
        quality: SnapshotQuality = SnapshotQuality.STANDARD,
        reqId: String = SentryNtfyClient.newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): ByteArray? {
        val payload = buildJsonObject {
            put("cmd", "usb_video_thumb")
            put("file", fileName.trim())
            put("posMs", posMs.coerceAtLeast(0L))
            put("view", view.wire)
            put("quality", quality.wire)
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        val reply = sendCommand(context, topic, payload, readTimeoutMs = 26_000L, paced = true) ?: return null
        if (!reply.ok || !isValidJpegOrPng(reply.binary)) return null
        return reply.binary
    }

    /** Bluetooth-only `cmd: "usb_video_clip"` losslessly trims a sub-clip on the car for fast BT download. */
    suspend fun requestUsbVideoClip(
        context: Context,
        topic: String,
        fileName: String,
        startMs: Long,
        durationMs: Long = 30_000L,
        reqId: String = SentryNtfyClient.newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): SentryNtfyClient.UsbVideoClipMeta? {
        val payload = buildJsonObject {
            put("cmd", "usb_video_clip")
            put("file", fileName.trim())
            put("startMs", startMs.coerceAtLeast(0L))
            put("durationMs", durationMs.coerceIn(5_000L, 90_000L))
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        val reply = sendCommand(context, topic, payload, readTimeoutMs = 28_000L) ?: return null
        if (!reply.ok) return null
        return SentryNtfyClient.parseUsbVideoClipJson(reply.message)
    }

    /**
     * Bluetooth-only chunked download (`cmd: "usb_video_chunk"`) streaming either a trimmed [clipId]
     * or a raw [fileName] directly into [destFile] in 512 KB slices with progress reporting.
     */
    suspend fun downloadUsbVideoToFile(
        context: Context,
        topic: String,
        destFile: java.io.File,
        fileName: String? = null,
        clipId: String? = null,
        expectedTotalBytes: Long = 0L,
        chunkBytes: Int = 512 * 1024,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Boolean = withContext(Dispatchers.IO) {
        if (fileName.isNullOrBlank() && clipId.isNullOrBlank()) return@withContext false
        val safeChunk = chunkBytes.coerceIn(64 * 1024, 512 * 1024)
        var offset = 0L
        var total = expectedTotalBytes
        try {
            java.io.FileOutputStream(destFile).use { fos ->
                while (true) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val payload = buildJsonObject {
                        put("cmd", "usb_video_chunk")
                        if (!clipId.isNullOrBlank()) put("clipId", clipId.trim())
                        else put("file", fileName!!.trim())
                        put("offset", offset)
                        put("length", safeChunk)
                        put("reqId", SentryNtfyClient.newRequestId())
                        put("ts", System.currentTimeMillis() / 1000L)
                    }.toString()
                    val reply = sendCommand(context, topic, payload, readTimeoutMs = 24_000L, paced = true) ?: return@withContext false
                    if (!reply.ok || reply.binary.isEmpty()) return@withContext false
                    val meta = SentryNtfyClient.parseUsbVideoChunkJson(reply.message) ?: return@withContext false
                    if (meta.offset != offset) return@withContext false
                    fos.write(reply.binary)
                    offset += reply.binary.size.toLong()
                    if (meta.totalBytes > 0L) total = meta.totalBytes
                    onProgress(offset, total.coerceAtLeast(offset))
                    if (meta.eof || (total > 0L && offset >= total)) {
                        fos.flush()
                        return@withContext offset > 0L
                    }
                }
            }
            false
        } catch (t: Throwable) {
            runCatching { destFile.delete() }
            if (t is kotlinx.coroutines.CancellationException) throw t
            false
        }
    }

    /** Local-first `cmd: "sync_logs"` incremental trip & charge log sync over Bluetooth RFCOMM. */
    suspend fun requestSyncLogs(
        context: Context,
        topic: String,
        sinceTripId: Long,
        sinceChargeId: Long,
        limit: Int = 25,
        reqId: String = SentryNtfyClient.newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): String? {
        val payload = buildJsonObject {
            put("cmd", "sync_logs")
            put("sinceTripId", sinceTripId.coerceAtLeast(0L))
            put("sinceChargeId", sinceChargeId.coerceAtLeast(0L))
            put("limit", limit.coerceIn(1, 40))
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        val reply = sendCommand(context, topic, payload, readTimeoutMs = 10_000L) ?: return null
        if (!reply.ok || reply.message.isBlank()) return null
        return reply.message
    }

    /** Builds a `cmd: "hud_cfg"` payload carrying a serialized `WindshieldHudConfig` JSON object. */
    internal fun buildHudConfigJson(
        hudConfigJson: String,
        reqId: String = SentryNtfyClient.newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): String {
        val parsedCfg = runCatching { json.parseToJsonElement(hudConfigJson).jsonObject }.getOrNull()
        return buildJsonObject {
            put("cmd", "hud_cfg")
            put("reqId", reqId)
            put("ts", nowSec)
            if (parsedCfg != null) {
                put("config", parsedCfg)
            } else {
                put("configJson", hudConfigJson)
            }
        }.toString()
    }

    /**
     * Injects full-screen Display 0 mirror capture bounds (`100% × 100%`) into a serialized
     * `WindshieldHudConfig` JSON object. Regular slider syncs omit these keys so the car's
     * on-screen drag-and-pinch capture box is preserved until explicitly reset.
     */
    internal fun withFullScreenMirrorCanvas(hudConfigJson: String): String {
        val parsedCfg = runCatching { json.parseToJsonElement(hudConfigJson).jsonObject }.getOrNull()
            ?: return hudConfigJson
        return buildJsonObject {
            for ((k, v) in parsedCfg) {
                put(k, v)
            }
            put("mirrorCanvasXPct", 50)
            put("mirrorCanvasYPct", 50)
            put("mirrorCanvasWidthPct", 100)
            put("mirrorCanvasHeightPct", 100)
        }.toString()
    }

    /**
     * Injects `"useSavedMirrorCanvas": true` into a serialized `WindshieldHudConfig` JSON object
     * so `zeekr-shortcut-car` immediately restores the driver's permanently saved custom Display 0
     * drag-and-pinch crop (e.g. split-screen Waze) without having to re-drag it on the car screen.
     */
    internal fun withSavedMirrorCanvas(hudConfigJson: String): String {
        val parsedCfg = runCatching { json.parseToJsonElement(hudConfigJson).jsonObject }.getOrNull()
            ?: return hudConfigJson
        return buildJsonObject {
            for ((k, v) in parsedCfg) {
                put(k, v)
            }
            put("useSavedMirrorCanvas", true)
        }.toString()
    }

    /**
     * Pushes live Windshield AR-HUD settings over local Bluetooth RFCOMM (`cmd: "hud_cfg"`).
     * Enables live slider updates for the car's Experimental HUD Screen Mirror even when AA TCP 19783 is idle.
     */
    suspend fun sendHudConfig(
        context: Context,
        topic: String,
        hudConfigJson: String,
        reqId: String = SentryNtfyClient.newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Boolean {
        val payload = buildHudConfigJson(hudConfigJson, reqId, nowSec)
        val reply = sendCommand(context, topic, payload, readTimeoutMs = 5_000L) ?: return false
        return reply.ok
    }

    /** Full English diagnostics JSON fetched from `zeekr-shortcut-car` directly over Classic BT RFCOMM. */
    data class CarDiagnosticsResult(
        val fileName: String,
        val jsonBytes: ByteArray,
    )

    private const val DIAG_CHUNK_BYTES = 8 * 1024

    internal fun buildDiagJsonCommand(
        reqId: String = SentryNtfyClient.newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
        offset: Int? = null,
        chunkBytes: Int? = null,
        reuseStaged: Boolean = false,
    ): String = buildJsonObject {
        put("cmd", "diag_json")
        put("reqId", reqId)
        put("gzip", true)
        if (offset != null && offset >= 0) put("offset", offset)
        if (chunkBytes != null && chunkBytes > 0) put("chunkBytes", chunkBytes)
        if (reuseStaged) put("reuseStaged", true)
        put("ts", nowSec)
    }.toString()

    internal data class DiagChunkMeta(
        val fileName: String,
        val totalBytes: Int,
        val offset: Int,
        val chunkLen: Int,
        val gzip: Boolean,
    )

    internal fun parseDiagChunkMeta(reply: BtReply): DiagChunkMeta? {
        if (!reply.ok || !reply.tags.split(',').any { it.trim().equals("chunk", ignoreCase = true) }) {
            return null
        }
        val obj = runCatching { json.parseToJsonElement(reply.message).jsonObject }.getOrNull() ?: return null
        val totalBytes = (obj["totalBytes"] as? JsonPrimitive)?.longOrNull?.toInt() ?: return null
        val offset = (obj["offset"] as? JsonPrimitive)?.longOrNull?.toInt() ?: return null
        val chunkLen = (obj["chunkLen"] as? JsonPrimitive)?.longOrNull?.toInt() ?: reply.binary.size
        val fileName = (obj["fileName"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { reply.title }
        val gzip = (obj["gzip"] as? JsonPrimitive)?.booleanOrNull ?: false
        if (totalBytes <= 0 || totalBytes > MAX_RESP_BIN_BYTES || offset < 0 || chunkLen < 0) return null
        return DiagChunkMeta(
            fileName = fileName,
            totalBytes = totalBytes,
            offset = offset,
            chunkLen = chunkLen,
            gzip = gzip,
        )
    }

    internal fun gunzipIfNeeded(
        bytes: ByteArray,
        maxDecompressedBytes: Int = 8 * 1024 * 1024,
    ): ByteArray? {
        if (bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()) {
            return runCatching {
                val out = java.io.ByteArrayOutputStream(minOf(maxDecompressedBytes, bytes.size * 6))
                java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(bytes)).use { gis ->
                    val buf = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = gis.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > maxDecompressedBytes) return null
                        out.write(buf, 0, n)
                    }
                }
                out.toByteArray()
            }.getOrNull()
        }
        return bytes
    }

    internal fun sanitizeDiagFileName(raw: String, fallbackStamp: String): String {
        val base = raw.trim().substringAfterLast('/').substringAfterLast('\\')
            .filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }
        return if (base.isNotEmpty() && base.endsWith(".json", ignoreCase = true) && !base.startsWith('.')) {
            base
        } else {
            "zeekr_diagnostics_$fallbackStamp.json"
        }
    }

    internal fun parseDiagJsonReply(
        reply: BtReply,
        fallbackStamp: String = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .format(java.util.Date()),
    ): CarDiagnosticsResult? {
        if (!reply.ok || reply.binary.isEmpty() || reply.binary.size > MAX_RESP_BIN_BYTES) return null
        val decodedBytes = gunzipIfNeeded(reply.binary) ?: return null
        if (decodedBytes.isEmpty()) return null
        val preview = String(decodedBytes, 0, minOf(decodedBytes.size, 64), Charsets.UTF_8).trimStart()
        if (!preview.startsWith("{")) return null
        val candidateName = when {
            reply.title.trim().endsWith(".json", ignoreCase = true) -> reply.title
            reply.message.trim().endsWith(".json", ignoreCase = true) -> reply.message
            else -> reply.title.ifBlank { reply.message }
        }
        val name = sanitizeDiagFileName(candidateName, fallbackStamp)
        return CarDiagnosticsResult(fileName = name, jsonBytes = decodedBytes)
    }

    /**
     * Fetches the full English diagnostics `.json` from `zeekr-shortcut-car` over encrypted Classic
     * Bluetooth RFCOMM only (never uploaded to `ntfy`), using single-socket 4 KB paced streaming
     * with 1 automatic fast retry reusing the car's staged gzipped buffer.
     */
    suspend fun requestDiagnosticsJson(
        context: Context,
        topic: String,
        reqId: String = SentryNtfyClient.newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): CarDiagnosticsResult? {
        var firstReply: BtReply? = null
        for (attempt in 0..1) {
            val payload = buildDiagJsonCommand(
                reqId = if (attempt == 0) "${reqId}_p0" else "${reqId}_p1",
                nowSec = if (attempt == 0) nowSec else System.currentTimeMillis() / 1000L,
                reuseStaged = attempt > 0,
            )
            val reply = sendCommand(context, topic, payload, readTimeoutMs = 30_000L, paced = true)
            if (reply != null && reply.ok && reply.binary.isNotEmpty()) {
                firstReply = reply
                break
            }
            if (attempt == 0 && lastConnectFailureAtMs == 0L && isCarBtLinkActive(context)) {
                Logx.d("carbridge", "BT diag_json attempt #1 interrupted ($lastErrorSummary) -> fast retry (reusing staged gzip)")
                kotlinx.coroutines.delay(250L)
                continue
            }
            return null
        }
        val reply = firstReply ?: return null
        val firstMeta = parseDiagChunkMeta(reply)
        if (firstMeta == null) {
            val parsed = parseDiagJsonReply(reply)
            if (parsed == null && reply.ok && lastErrorSummary.isBlank()) {
                lastErrorSummary = "Invalid/corrupt diagnostics payload (${reply.binary.size} B)"
            }
            return parsed
        }

        // Legacy chunked fallback path if car returned chunked metadata
        val totalBytes = firstMeta.totalBytes
        val out = java.io.ByteArrayOutputStream(totalBytes)
        if (reply.binary.isNotEmpty()) {
            out.write(reply.binary)
        }
        var offset = out.size()
        var chunkIdx = 1
        while (offset < totalBytes && chunkIdx <= 512) {
            currentCoroutineContext().ensureActive()
            var chunkReply: BtReply? = null
            for (attempt in 0..1) {
                val cmd = buildDiagJsonCommand(
                    reqId = "${reqId}_c${chunkIdx}_a$attempt",
                    nowSec = System.currentTimeMillis() / 1000L,
                    offset = offset,
                    chunkBytes = DIAG_CHUNK_BYTES,
                )
                val r = sendCommand(context, topic, cmd, readTimeoutMs = 15_000L, paced = true)
                if (r != null && r.ok && r.binary.isNotEmpty()) {
                    chunkReply = r
                    break
                }
            }
            val got = chunkReply ?: return null
            out.write(got.binary)
            offset = out.size()
            chunkIdx++
        }

        val assembled = out.toByteArray()
        if (assembled.size < totalBytes) {
            lastErrorSummary = "Incomplete diagnostics transfer (${assembled.size}/$totalBytes B)"
            return null
        }
        val syntheticReply = reply.copy(
            title = firstMeta.fileName,
            message = firstMeta.fileName,
            binary = assembled,
        )
        val parsed = parseDiagJsonReply(syntheticReply)
        if (parsed == null && lastErrorSummary.isBlank()) {
            lastErrorSummary = "Failed to decode assembled diagnostics (${assembled.size} B)"
        }
        return parsed
    }

    data class ParkSpotPhotoResult(
        val jpegBytes: ByteArray,
        val capturedAtSec: Long,
        val lat: Double?,
        val lon: Double?,
        val cached: Boolean,
    )

    internal fun buildParkPhotoCommand(
        reqId: String = SentryNtfyClient.newRequestId(),
        force: Boolean = false,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): String = buildJsonObject {
        put("cmd", "park_photo")
        put("reqId", reqId)
        if (force) put("force", true)
        put("ts", nowSec)
    }.toString()

    internal fun parseParkPhotoReply(reply: BtReply): ParkSpotPhotoResult? {
        if (!reply.ok || reply.binary.isEmpty() || reply.binary.size > MAX_RESP_BIN_BYTES) return null
        if (!com.openzeekr.app.ui.ParkingSpotMemoStore.isValidImageMagic(reply.binary)) return null
        val meta = runCatching { json.parseToJsonElement(reply.message).jsonObject }.getOrNull()
        val tsSec = (meta?.get("tsSec") as? JsonPrimitive)?.longOrNull ?: (System.currentTimeMillis() / 1000L)
        val lat = (meta?.get("lat") as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
        val lon = (meta?.get("lon") as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
        val cached = (meta?.get("cached") as? JsonPrimitive)?.booleanOrNull ?: false
        return ParkSpotPhotoResult(
            jpegBytes = reply.binary,
            capturedAtSec = tsSec,
            lat = lat,
            lon = lon,
            cached = cached,
        )
    }

    /**
     * Fetches the car's 4-camera 2x2 surround parking-spot snapshot over encrypted Classic Bluetooth
     * RFCOMM (zero cell signal needed — works in underground garages right before stepping away).
     */
    suspend fun requestParkSpotPhoto(
        context: Context,
        topic: String,
        force: Boolean = false,
        reqId: String = SentryNtfyClient.newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): ParkSpotPhotoResult? {
        val payload = buildParkPhotoCommand(reqId, force, nowSec)
        val reply = sendCommand(context, topic, payload, readTimeoutMs = 30_000L, paced = true) ?: return null
        return parseParkPhotoReply(reply)
    }

    data class VoiceClipFetch(
        val wavBytes: ByteArray,
        val isConfirm: Boolean,
    )

    /** Pulls a staged 16 kHz mono WAV voice clip captured by the car's ceiling mic over Classic BT RFCOMM. */
    suspend fun fetchVoiceAudioClip(
        context: Context,
        topic: String,
        clipId: Long,
        reqId: String = SentryNtfyClient.newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): VoiceClipFetch? {
        val payload = buildJsonObject {
            put("cmd", "voice_audio_fetch")
            put("clipId", clipId)
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        val reply = sendCommand(context, topic, payload, readTimeoutMs = 14_000L, paced = true) ?: return null
        if (!reply.ok || reply.binary.size < 45) return null
        return VoiceClipFetch(
            wavBytes = reply.binary,
            isConfirm = reply.title.equals("confirm", ignoreCase = true),
        )
    }

    /** Pushes a Jarvis state update (`thinking`, `speaking`, `confirming`, `idle`, `error`) back to the car pill. */
    suspend fun sendVoiceState(
        context: Context,
        topic: String,
        state: String,
        text: String = "",
        expectConfirm: Boolean = false,
        reqId: String = SentryNtfyClient.newRequestId(),
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Boolean {
        val payload = buildJsonObject {
            put("cmd", "voice_state")
            put("state", state.trim().lowercase())
            if (text.isNotBlank()) put("text", text.trim().take(160))
            if (expectConfirm) put("expectConfirm", true)
            put("reqId", reqId)
            put("ts", nowSec)
        }.toString()
        val reply = sendCommand(context, topic, payload, readTimeoutMs = 5_000L)
        return reply?.ok == true
    }
}
