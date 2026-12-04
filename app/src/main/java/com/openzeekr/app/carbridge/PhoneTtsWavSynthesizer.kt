package com.openzeekr.app.carbridge

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID

/**
 * Synthesizes custom Spanish/English spoken warning messages directly on the Android phone using
 * [TextToSpeech.synthesizeToFile], then downsamples to a compact 16 kHz 16-bit mono PCM WAV
 * (~30–80 KB) for fast `ntfy` attachment delivery to `zeekr-shortcut-car`'s exterior speaker.
 */
object PhoneTtsWavSynthesizer {

    const val TARGET_SAMPLE_RATE = 16_000
    const val MAX_TEXT_CHARS = 200
    const val MAX_WAV_BYTES = 450 * 1024

    suspend fun synthesizeToCompactWav(
        context: Context,
        rawText: String,
        lang: String,
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            val text = rawText.trim().take(MAX_TEXT_CHARS)
            require(text.isNotEmpty()) { "Message is empty" }

            val appCtx = context.applicationContext
            val outFile = File(appCtx.cacheDir, "oz_warn_${UUID.randomUUID()}.wav")
            var tts: TextToSpeech? = null
            try {
                val initDone = CompletableDeferred<Int>()
                tts = TextToSpeech(appCtx) { status ->
                    initDone.complete(status)
                }
                val initStatus = withTimeoutOrNull(6_000L) { initDone.await() }
                    ?: error("TTS engine timed out")
                check(initStatus == TextToSpeech.SUCCESS) { "TTS engine unavailable ($initStatus)" }

                val locale = if (lang.equals("en", ignoreCase = true)) {
                    Locale.US
                } else {
                    Locale("es", "MX")
                }
                val langRes = tts.setLanguage(locale)
                if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                    if (!lang.equals("en", ignoreCase = true)) {
                        tts.setLanguage(Locale("es", "ES"))
                    }
                }
                tts.setSpeechRate(0.95f)

                val uttId = "oz_warn_${System.currentTimeMillis()}"
                val synthDone = CompletableDeferred<Boolean>()
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == uttId) synthDone.complete(true)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId == uttId) synthDone.complete(false)
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (utteranceId == uttId) synthDone.complete(false)
                    }
                })

                val qRes = tts.synthesizeToFile(text, null, outFile, uttId)
                check(qRes == TextToSpeech.SUCCESS) { "Could not queue TTS synthesis" }
                val ok = withTimeoutOrNull(12_000L) { synthDone.await() } == true
                check(ok && outFile.exists() && outFile.length() > 44L) { "TTS did not produce audio" }

                val rawBytes = outFile.readBytes()
                val compact = normalizeTo16kMonoWav(rawBytes)
                check(compact.size <= MAX_WAV_BYTES) { "Synthesized audio exceeds 450 KB limit" }
                compact
            } finally {
                runCatching { tts?.stop() }
                runCatching { tts?.shutdown() }
                runCatching { outFile.delete() }
            }
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    /**
     * Pure PCM WAV normalizer (unit-tested): converts any 8–48 kHz 16-bit mono/stereo PCM WAV
     * into a compact 16 kHz 16-bit mono PCM WAV ready for `ntfy` attachment upload.
     */
    fun normalizeTo16kMonoWav(wav: ByteArray): ByteArray {
        require(wav.size >= 44 && tag(wav, 0, "RIFF") && tag(wav, 8, "WAVE")) {
            "Not a valid RIFF/WAVE file"
        }
        var audioFormat = -1
        var channels = 0
        var sampleRate = 0
        var bitsPerSample = 0
        var fmtSeen = false
        var dataOffset = -1
        var dataSize = 0

        var at = 12
        while (at + 8 <= wav.size) {
            val size = minOf(int32(wav, at + 4).toLong() and 0xFFFFFFFFL, (wav.size - at - 8).toLong()).toInt()
            val body = at + 8
            if (tag(wav, at, "fmt ")) {
                require(size >= 16) { "fmt chunk too short" }
                audioFormat = int16(wav, body)
                channels = int16(wav, body + 2)
                sampleRate = int32(wav, body + 4)
                bitsPerSample = int16(wav, body + 14)
                require(audioFormat == 1 && (channels == 1 || channels == 2) && bitsPerSample == 16 && sampleRate in 8_000..48_000) {
                    "Unsupported TTS WAV format (fmt=$audioFormat ch=$channels sr=$sampleRate bits=$bitsPerSample)"
                }
                fmtSeen = true
            } else if (tag(wav, at, "data")) {
                require(fmtSeen) { "data before fmt" }
                dataOffset = body
                dataSize = size
                break
            }
            at = body + size + (size and 1)
        }
        val bytesPerFrame = channels * 2
        val srcFrames = if (dataOffset > 0 && bytesPerFrame > 0) dataSize / bytesPerFrame else 0
        require(dataOffset > 0 && srcFrames > 0) { "WAV has no PCM data" }
        val mono = ShortArray(srcFrames)
        for (i in 0 until srcFrames) {
            val pos = dataOffset + i * bytesPerFrame
            val left = int16(wav, pos).toShort().toInt()
            mono[i] = if (channels == 2) {
                val right = int16(wav, pos + 2).toShort().toInt()
                ((left + right) / 2).toShort()
            } else {
                left.toShort()
            }
        }

        val outSamples = if (sampleRate == TARGET_SAMPLE_RATE) {
            mono
        } else {
            val outLen = maxOf(1, ((srcFrames.toLong() * TARGET_SAMPLE_RATE) / sampleRate).toInt())
            val ratio = sampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
            val maxIdx = srcFrames - 1
            ShortArray(outLen) { i ->
                val pos = i * ratio
                val idx = pos.toInt()
                if (idx >= maxIdx) {
                    mono[maxIdx]
                } else {
                    val frac = pos - idx
                    val v = mono[idx] + frac * (mono[idx + 1] - mono[idx])
                    v.toInt().coerceIn(-32768, 32767).toShort()
                }
            }
        }

        return encode16kMonoWav(outSamples)
    }

    internal fun encode16kMonoWav(samples: ShortArray): ByteArray {
        val dataBytes = samples.size * 2
        val out = ByteArrayOutputStream(44 + dataBytes)
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
        hdr.putInt(36 + dataBytes)
        hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
        hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
        hdr.putInt(16)
        hdr.putShort(1) // PCM
        hdr.putShort(1) // mono
        hdr.putInt(TARGET_SAMPLE_RATE)
        hdr.putInt(TARGET_SAMPLE_RATE * 2)
        hdr.putShort(2)
        hdr.putShort(16)
        hdr.put("data".toByteArray(Charsets.US_ASCII))
        hdr.putInt(dataBytes)
        out.write(hdr.array())

        val pcmBuf = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) pcmBuf.putShort(s)
        out.write(pcmBuf.array())
        return out.toByteArray()
    }

    private fun tag(b: ByteArray, at: Int, name: String): Boolean {
        for (i in name.indices) {
            if (b[at + i] != name[i].code.toByte()) return false
        }
        return true
    }

    private fun int16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun int32(b: ByteArray, at: Int): Int =
        int16(b, at) or (int16(b, at + 2) shl 16)
}
