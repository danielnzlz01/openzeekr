package com.openzeekr.app.sentryntfy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Clean-room HTTPS client for `ntfy` NDJSON polling and bounded snapshot downloads.
 *
 * Security & data invariants:
 *  - HTTPS-only (`SentryNtfyStore.normalizeServer`).
 *  - Never logs topic names or attachment URLs.
 *  - Hard caps snapshot downloads at [MAX_SNAPSHOT_BYTES] (512 KB; `zeekr-shortcut-car` budgets
 *    100 KB per composite 4-camera frame) and verifies the JPEG SOI header (`FF D8`).
 */
object SentryNtfyClient {

    /** Hard cap per snapshot download (512 KB; car-side `PictureBudget.ALERT_BYTES` is 100 KB). */
    const val MAX_SNAPSHOT_BYTES = 512L * 1024L

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    data class RawNtfyMessage(
        val id: String,
        val timeSec: Long,
        val title: String,
        val message: String,
        val attachmentUrl: String?,
        val attachmentBytes: Long?,
    )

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
            val att = obj["attachment"] as? JsonObject
            val attUrl = att?.str("url")?.takeIf { it.startsWith("https://", ignoreCase = true) }
            val attSize = att?.longOf("size")
            out += RawNtfyMessage(
                id = id,
                timeSec = timeSec,
                title = title,
                message = msg,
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
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Snapshot HTTP ${resp.code}")
            val contentLen = resp.body?.contentLength() ?: -1L
            if (contentLen > MAX_SNAPSHOT_BYTES) {
                error("Snapshot exceeds ${MAX_SNAPSHOT_BYTES / 1024} KB budget")
            }
            val stream = resp.body?.byteStream() ?: error("Empty snapshot body")
            val tmp = File(destFile.parentFile?.apply { mkdirs() }, "${destFile.name}.part")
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

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.longOf(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull
}
