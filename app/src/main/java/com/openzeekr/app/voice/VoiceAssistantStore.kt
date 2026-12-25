package com.openzeekr.app.voice

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class VoiceAssistantConfig(
    val geminiApiKey: String = "",
    val modelName: String = DEFAULT_MODEL,
    val confirmTrunkWhenParked: Boolean = true,
    val speakReplies: Boolean = true,
) {
    val hasApiKey: Boolean get() = geminiApiKey.isNotBlank()

    companion object {
        const val DEFAULT_MODEL = "gemini-3.5-flash-lite"

        private val RETIRED_MODELS = setOf(
            "gemini-2.5-flash",
            "gemini-2.0-flash",
            "gemini-1.5-flash",
        )

        fun normalizeModelName(raw: String?): String {
            val cleaned = raw?.trim().orEmpty().removePrefix("models/")
            if (cleaned.isBlank() || cleaned.lowercase() in RETIRED_MODELS) {
                return DEFAULT_MODEL
            }
            return cleaned
        }
    }
}

/**
 * Isolated preferences store for the Jarvis (Gemini 3.5 Flash-Lite) voice assistant.
 * Stores the user's Google AI Studio API key privately (auto-scrubbed in Debug Bundles).
 * Trunk confirmation in Park and spoken TTS replies are always enabled by design.
 */
class VoiceAssistantStore private constructor(appCtx: Context) {

    private val prefs: SharedPreferences =
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(load())
    val state: StateFlow<VoiceAssistantConfig> = _state.asStateFlow()

    fun current(): VoiceAssistantConfig = _state.value

    private fun load(): VoiceAssistantConfig {
        val rawModel = prefs.getString(KEY_MODEL, VoiceAssistantConfig.DEFAULT_MODEL)
        val normalizedModel = VoiceAssistantConfig.normalizeModelName(rawModel)
        if (rawModel != null && rawModel != normalizedModel) {
            prefs.edit().putString(KEY_MODEL, normalizedModel).apply()
        }
        return VoiceAssistantConfig(
            geminiApiKey = prefs.getString(KEY_API_KEY, "")?.trim().orEmpty(),
            modelName = normalizedModel,
            confirmTrunkWhenParked = true,
            speakReplies = true,
        )
    }

    fun saveApiKey(rawKey: String, model: String = current().modelName) {
        val cleanKey = rawKey.trim()
        val cleanModel = VoiceAssistantConfig.normalizeModelName(model)
        prefs.edit()
            .putString(KEY_API_KEY, cleanKey)
            .putString(KEY_MODEL, cleanModel)
            .apply()
        _state.value = _state.value.copy(geminiApiKey = cleanKey, modelName = cleanModel)
    }

    companion object {
        private const val PREFS_NAME = "voice_assistant_prefs"
        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_MODEL = "gemini_model"

        @Volatile
        private var instance: VoiceAssistantStore? = null

        fun get(context: Context): VoiceAssistantStore =
            instance ?: synchronized(this) {
                instance ?: VoiceAssistantStore(context.applicationContext).also { instance = it }
            }
    }
}
