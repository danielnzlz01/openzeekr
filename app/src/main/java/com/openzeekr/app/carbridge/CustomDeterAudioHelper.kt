package com.openzeekr.app.carbridge

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Isolated helper for custom preloaded Sentry deterrence sounds:
 *  - Decodes user-selected phone audio files (`.wav`, `.mp3`, `.m4a`, `.ogg`, `.aac`) into a
 *    compact 16 kHz 16-bit mono PCM WAV (max 12 s, <= 450 KB) ready to store permanently on
 *    `zeekr-shortcut-car` for 100%-offline exterior speaker playback.
 *  - Plays local phone-speaker previews before uploading to the car.
 */
object CustomDeterAudioHelper {

    const val TARGET_SAMPLE_RATE = PhoneTtsWavSynthesizer.TARGET_SAMPLE_RATE
    const val MAX_DURATION_SEC = 12
    const val MAX_WAV_BYTES = PhoneTtsWavSynthesizer.MAX_WAV_BYTES

    data class DecodedAudio(
        val wavBytes: ByteArray,
        val displayName: String,
        val durationSec: Float,
    )

    private val playerLock = Any()
    private var activePlayer: MediaPlayer? = null
    private var activeTempFile: File? = null

    fun stopPreview() {
        synchronized(playerLock) {
            runCatching { activePlayer?.stop() }
            runCatching { activePlayer?.release() }
            activePlayer = null
            runCatching { activeTempFile?.delete() }
            activeTempFile = null
        }
    }

    /** Plays a WAV clip on the phone speaker so the user can preview it before uploading to the car. */
    fun previewWavOnPhone(context: Context, wavBytes: ByteArray, onComplete: () -> Unit = {}) {
        stopPreview()
        val appCtx = context.applicationContext
        val tmp = File(appCtx.cacheDir, "oz_deter_preview_${System.currentTimeMillis()}.wav")
        runCatching {
            tmp.writeBytes(wavBytes)
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                setDataSource(tmp.absolutePath)
                setOnCompletionListener {
                    stopPreview()
                    onComplete()
                }
                setOnErrorListener { _, _, _ ->
                    stopPreview()
                    onComplete()
                    true
                }
                prepare()
                start()
            }
            synchronized(playerLock) {
                activePlayer = mp
                activeTempFile = tmp
            }
        }.onFailure {
            runCatching { tmp.delete() }
            onComplete()
        }
    }

    /** Decodes any Android-supported audio file URI into a compact 16 kHz mono WAV (capped at 12 s). */
    suspend fun decodeUriToCompactWav(context: Context, uri: Uri): Result<DecodedAudio> =
        withContext(Dispatchers.IO) {
            runCatching {
                val appCtx = context.applicationContext
                val displayName = resolveDisplayName(appCtx, uri)

                // Fast path: check if source is already a standard PCM RIFF/WAVE file
                val header = appCtx.contentResolver.openInputStream(uri)?.use { ins ->
                    val h = ByteArray(12)
                    val read = ins.read(h)
                    if (read == 12) h else null
                }
                if (header != null &&
                    header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() &&
                    header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte() &&
                    header[8] == 'W'.code.toByte() && header[9] == 'A'.code.toByte() &&
                    header[10] == 'V'.code.toByte() && header[11] == 'E'.code.toByte()
                ) {
                    val raw = appCtx.contentResolver.openInputStream(uri)?.use { ins ->
                        readBounded(ins, 6 * 1024 * 1024)
                    } ?: error("Could not read WAV file")
                    val normalized = runCatching { PhoneTtsWavSynthesizer.normalizeTo16kMonoWav(raw) }.getOrNull()
                    if (normalized != null) {
                        val trimmed = trim16kMonoWav(normalized, MAX_DURATION_SEC)
                        check(trimmed.size in 45..MAX_WAV_BYTES) { "Audio exceeds 450 KB limit" }
                        val dur = ((trimmed.size - 44) / 2f) / TARGET_SAMPLE_RATE.toFloat()
                        return@runCatching DecodedAudio(trimmed, displayName, dur)
                    }
                }

                // General path: decode MP3 / M4A / OGG / AAC / FLAC via MediaExtractor + MediaCodec
                val (pcmMonoShorts, sampleRate) = decodeWithMediaCodec(appCtx, uri)
                val wav = trimAndBuild16kMonoWav(pcmMonoShorts, sampleRate, channels = 1, maxSeconds = MAX_DURATION_SEC)
                check(wav.size in 45..MAX_WAV_BYTES) { "Audio exceeds 450 KB limit" }
                val dur = ((wav.size - 44) / 2f) / TARGET_SAMPLE_RATE.toFloat()
                DecodedAudio(wav, displayName, dur)
            }
        }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        val queried = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
        val fallback = uri.lastPathSegment?.substringAfterLast('/') ?: "custom_sound"
        return (queried ?: fallback).trim().take(48).ifBlank { "custom_sound" }
    }

    private fun readBounded(ins: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = ins.read(buf)
            if (n <= 0) break
            total += n
            check(total <= maxBytes) { "Selected audio file is too large" }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun decodeWithMediaCodec(context: Context, uri: Uri): Pair<ShortArray, Int> {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var audioTrack = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    format = f
                    break
                }
            }
            check(audioTrack >= 0 && format != null) { "No audio track found in file" }
            extractor.selectTrack(audioTrack)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: error("Missing audio MIME type")
            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                44_100
            }
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
            } else {
                1
            }

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val pcmOut = ByteArrayOutputStream()
            val maxPcmFrames = sampleRate * (MAX_DURATION_SEC + 1)
            var collectedFrames = 0
            val info = MediaCodec.BufferInfo()
            var inputEos = false
            var outputEos = false

            while (!outputEos && collectedFrames < maxPcmFrames) {
                if (!inputEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val size = extractor.readSampleData(inBuf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEos = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            val chunk = ByteArray(info.size)
                            outBuf.position(info.offset)
                            outBuf.get(chunk)
                            pcmOut.write(chunk)
                            collectedFrames += info.size / (channels * 2)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputEos = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFmt = codec.outputFormat
                        if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                        }
                    }
                }
            }

            val rawPcm = pcmOut.toByteArray()
            val bytesPerFrame = channels * 2
            val frames = rawPcm.size / bytesPerFrame
            check(frames > 0) { "Decoded audio is empty" }
            val bb = ByteBuffer.wrap(rawPcm).order(ByteOrder.LITTLE_ENDIAN)
            val mono = ShortArray(frames)
            for (i in 0 until frames) {
                val left = bb.short.toInt()
                mono[i] = if (channels == 2) {
                    val right = bb.short.toInt()
                    ((left + right) / 2).toShort()
                } else {
                    left.toShort()
                }
            }
            return mono to sampleRate
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** Pure helper (unit-tested): trims/downmixes/resamples PCM shorts to a 16 kHz 16-bit mono WAV. */
    internal fun trimAndBuild16kMonoWav(
        pcmShorts: ShortArray,
        sampleRate: Int,
        channels: Int,
        maxSeconds: Int = MAX_DURATION_SEC,
    ): ByteArray {
        require(sampleRate in 8_000..96_000) { "Unsupported sample rate: $sampleRate" }
        require(channels == 1 || channels == 2) { "Unsupported channels: $channels" }
        val srcFrames = pcmShorts.size / channels
        require(srcFrames > 0) { "Audio has no samples" }

        val mono = if (channels == 1) {
            pcmShorts
        } else {
            ShortArray(srcFrames) { i ->
                val l = pcmShorts[i * 2].toInt()
                val r = pcmShorts[i * 2 + 1].toInt()
                ((l + r) / 2).toShort()
            }
        }

        val maxOutFrames = TARGET_SAMPLE_RATE * maxSeconds.coerceIn(1, 20)
        val resampled = if (sampleRate == TARGET_SAMPLE_RATE) {
            if (mono.size <= maxOutFrames) mono else mono.copyOf(maxOutFrames)
        } else {
            val expected = ((mono.size.toLong() * TARGET_SAMPLE_RATE) / sampleRate).toInt().coerceAtLeast(1)
            val outLen = minOf(maxOutFrames, expected)
            val ratio = sampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
            val maxIdx = mono.size - 1
            ShortArray(outLen) { i ->
                val pos = i * ratio
                val idx = pos.toInt()
                if (idx >= maxIdx) {
                    mono[maxIdx]
                } else {
                    val frac = pos - idx
                    val s0 = mono[idx].toDouble()
                    val s1 = mono[idx + 1].toDouble()
                    (s0 + frac * (s1 - s0)).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
            }
        }
        return encode16kMonoWav(resampled)
    }

    internal fun trim16kMonoWav(wav: ByteArray, maxSeconds: Int = MAX_DURATION_SEC): ByteArray {
        val maxDataBytes = TARGET_SAMPLE_RATE * 2 * maxSeconds.coerceIn(1, 20)
        val dataBytes = (wav.size - 44).coerceAtLeast(0)
        if (dataBytes <= maxDataBytes) return wav
        val trimmedLen = 44 + maxDataBytes
        val out = wav.copyOf(trimmedLen)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(4, 36 + maxDataBytes)
        bb.putInt(40, maxDataBytes)
        return out
    }

    private fun encode16kMonoWav(samples: ShortArray): ByteArray {
        val dataBytes = samples.size * 2
        val out = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray(Charsets.US_ASCII))
        out.putInt(36 + dataBytes)
        out.put("WAVE".toByteArray(Charsets.US_ASCII))
        out.put("fmt ".toByteArray(Charsets.US_ASCII))
        out.putInt(16)
        out.putShort(1)
        out.putShort(1)
        out.putInt(TARGET_SAMPLE_RATE)
        out.putInt(TARGET_SAMPLE_RATE * 2)
        out.putShort(2)
        out.putShort(16)
        out.put("data".toByteArray(Charsets.US_ASCII))
        out.putInt(dataBytes)
        for (s in samples) out.putShort(s)
        return out.array()
    }
}
