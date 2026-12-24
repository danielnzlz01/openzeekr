package com.openzeekr.app.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Lightweight 16 kHz mono 16-bit PCM -> WAV recorder with RMS voice-activity detection (VAD).
 *
 * Designed for instant-listen Gemini 2.5 Flash native audio commands:
 *  - Waits up to [noSpeechTimeoutMs] for the user to start speaking.
 *  - Automatically stops [silenceStopMs] after speech ends (or at [maxDurationMs], or on [stopNow]).
 */
class VoiceAudioRecorder {

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val SPEECH_RMS_THRESHOLD = 420.0
        private const val MIN_SPEECH_MS = 220L

        /** Wraps raw 16 kHz mono 16-bit little-endian PCM bytes in a standard RIFF/WAV header. */
        internal fun encodePcm16ToWav(pcmBytes: ByteArray, sampleRate: Int = SAMPLE_RATE_HZ): ByteArray {
            val dataLen = pcmBytes.size
            val totalDataLen = dataLen + 36
            val byteRate = sampleRate * 2 // mono * 16-bit (2 bytes/sample)
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(totalDataLen)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16) // PCM subchunk size
                putShort(1) // PCM format
                putShort(1) // mono
                putInt(sampleRate)
                putInt(byteRate)
                putShort(2) // block align
                putShort(16) // bits per sample
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataLen)
            }.array()
            val out = ByteArray(44 + dataLen)
            System.arraycopy(header, 0, out, 0, 44)
            System.arraycopy(pcmBytes, 0, out, 44, dataLen)
            return out
        }

        internal fun computeRms(samples: ShortArray, count: Int): Double {
            if (count <= 0) return 0.0
            var sumSq = 0.0
            for (i in 0 until count) {
                val s = samples[i].toDouble()
                sumSq += s * s
            }
            return sqrt(sumSq / count)
        }
    }

    data class RecordingResult(
        val wavBytes: ByteArray,
        val durationMs: Long,
        val speechDetected: Boolean,
    )

    private val stopRequested = AtomicBoolean(false)

    fun stopNow() {
        stopRequested.set(true)
    }

    @SuppressLint("MissingPermission")
    suspend fun recordUntilSilence(
        maxDurationMs: Long = 12_000L,
        noSpeechTimeoutMs: Long = 4_800L,
        silenceStopMs: Long = 1_250L,
        onAmplitude: (Float) -> Unit = {},
    ): Result<RecordingResult> = withContext(Dispatchers.IO) {
        stopRequested.set(false)
        runCatching {
            val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE_HZ, CHANNEL_CONFIG, AUDIO_FORMAT)
                .coerceAtLeast(3200)
            val recorder = createRecorder(minBuf * 2)
                ?: error("Microphone unavailable (AudioRecord failed to initialize)")

            val pcmOut = ByteArrayOutputStream(SAMPLE_RATE_HZ * 2 * 4)
            val chunk = ShortArray(1600) // 100 ms per chunk at 16 kHz
            val byteBuf = ByteArray(chunk.size * 2)

            val startedMs = System.currentTimeMillis()
            var speechDetected = false
            var speechAccumMs = 0L
            var lastSpeechAtMs = startedMs

            try {
                recorder.startRecording()
                while (isActive && !stopRequested.get()) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read <= 0) {
                        if (read < 0) break
                        continue
                    }
                    // Convert to little-endian PCM bytes
                    var bi = 0
                    for (i in 0 until read) {
                        val v = chunk[i].toInt()
                        byteBuf[bi++] = (v and 0xFF).toByte()
                        byteBuf[bi++] = ((v ushr 8) and 0xFF).toByte()
                    }
                    pcmOut.write(byteBuf, 0, read * 2)

                    val nowMs = System.currentTimeMillis()
                    val elapsed = nowMs - startedMs
                    val rms = computeRms(chunk, read)
                    val level = (rms / 4500.0).toFloat().coerceIn(0f, 1f)
                    onAmplitude(level)

                    if (rms >= SPEECH_RMS_THRESHOLD) {
                        speechAccumMs += (read * 1000L) / SAMPLE_RATE_HZ
                        lastSpeechAtMs = nowMs
                        if (speechAccumMs >= MIN_SPEECH_MS) {
                            speechDetected = true
                        }
                    }

                    if (elapsed >= maxDurationMs) break
                    if (!speechDetected && elapsed >= noSpeechTimeoutMs) break
                    if (speechDetected && (nowMs - lastSpeechAtMs) >= silenceStopMs) break
                }
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }

            val pcmBytes = pcmOut.toByteArray()
            val durationMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
            RecordingResult(
                wavBytes = encodePcm16ToWav(pcmBytes),
                durationMs = durationMs,
                speechDetected = speechDetected,
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(bufferSize: Int): AudioRecord? {
        for (source in intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)) {
            val rec = runCatching {
                AudioRecord(source, SAMPLE_RATE_HZ, CHANNEL_CONFIG, AUDIO_FORMAT, bufferSize)
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec
            }
            runCatching { rec?.release() }
        }
        return null
    }
}
