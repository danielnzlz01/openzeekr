package com.openzeekr.app.voice

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class VoiceAssistantConfig(
    val geminiApiKey: String = "",
    val modelName: String = DEFAULT_MODEL,
    val confirmTrunkWhenParked: Boolean = true,
    val speakReplies: Boolean = true,
    val jarvisLauncherEnabled: Boolean = false,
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
 * Stores the user's Google AI Studio API key privately (auto-scrubbed in Debug Bundles)
 * and controls the optional fallback `"Jarvis"` launcher `<activity-alias>` (kept OFF when the
 * standalone `com.openzeekr.jarvis` companion APK is installed).
 */
class VoiceAssistantStore private constructor(private val appCtx: Context) {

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
        val companionInstalled = isCompanionLauncherInstalled(appCtx)
        var aliasEnabled = prefs.getBoolean(KEY_JARVIS_LAUNCHER, false)
        if (companionInstalled && aliasEnabled) {
            aliasEnabled = false
            prefs.edit().putBoolean(KEY_JARVIS_LAUNCHER, false).apply()
        }
        syncLauncherAlias(appCtx, aliasEnabled)
        return VoiceAssistantConfig(
            geminiApiKey = prefs.getString(KEY_API_KEY, "")?.trim().orEmpty(),
            modelName = normalizedModel,
            confirmTrunkWhenParked = prefs.getBoolean(KEY_CONFIRM_TRUNK_PARKED, true),
            speakReplies = prefs.getBoolean(KEY_SPEAK_REPLIES, true),
            jarvisLauncherEnabled = aliasEnabled,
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

    fun setConfirmTrunkWhenParked(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CONFIRM_TRUNK_PARKED, enabled).apply()
        _state.value = _state.value.copy(confirmTrunkWhenParked = enabled)
    }

    fun setSpeakReplies(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SPEAK_REPLIES, enabled).apply()
        _state.value = _state.value.copy(speakReplies = enabled)
    }

    fun setJarvisLauncherEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_JARVIS_LAUNCHER, enabled).apply()
        _state.value = _state.value.copy(jarvisLauncherEnabled = enabled)
        syncLauncherAlias(appCtx, enabled)
    }

    companion object {
        private const val PREFS_NAME = "voice_assistant_prefs"
        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_MODEL = "gemini_model"
        private const val KEY_CONFIRM_TRUNK_PARKED = "confirm_trunk_when_parked"
        private const val KEY_SPEAK_REPLIES = "speak_replies"
        private const val KEY_JARVIS_LAUNCHER = "jarvis_launcher_enabled"
        const val JARVIS_ALIAS_CLASS = "com.openzeekr.app.voice.JarvisLauncherAlias"
        const val JARVIS_COMPANION_PKG = "com.openzeekr.jarvis"

        fun isCompanionLauncherInstalled(context: Context): Boolean =
            runCatching {
                context.applicationContext.packageManager.getPackageInfo(JARVIS_COMPANION_PKG, 0)
                true
            }.getOrDefault(false)

        @Volatile
        private var instance: VoiceAssistantStore? = null

        fun get(context: Context): VoiceAssistantStore =
            instance ?: synchronized(this) {
                instance ?: VoiceAssistantStore(context.applicationContext).also { instance = it }
            }

        fun syncLauncherAlias(context: Context, enabled: Boolean) {
            runCatching {
                val appCtx = context.applicationContext
                val cn = ComponentName(appCtx, JARVIS_ALIAS_CLASS)
                val newState = if (enabled) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                } else {
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                }
                appCtx.packageManager.setComponentEnabledSetting(
                    cn,
                    newState,
                    PackageManager.DONT_KILL_APP,
                )
            }
        }
    }
}
