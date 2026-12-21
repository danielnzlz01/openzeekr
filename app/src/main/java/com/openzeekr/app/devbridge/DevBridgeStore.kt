package com.openzeekr.app.devbridge

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class DevBridgeConfig(
    val githubToken: String = "",
    val targetRepo: String = DevBridgeStore.DEFAULT_REPO,
    val lastUploadPath: String = "",
    val lastUploadAtMs: Long = 0L,
    val lastUploadSummary: String = "",
) {
    val hasToken: Boolean get() = githubToken.isNotBlank()
}

/**
 * Local settings store for the GitHub-backed Dev Bridge (private `zeekr-debug-logs` repo).
 * The GitHub PAT is stored strictly on-device in [EncryptedSharedPreferences] (auto-migrating any
 * legacy plaintext entry on first open) and is NEVER logged or included in uploaded debug bundles.
 */
class DevBridgeStore private constructor(appCtx: Context) {

    private val prefs: SharedPreferences =
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val securePrefs: SharedPreferences? = runCatching {
        val masterKey = MasterKey.Builder(appCtx)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            appCtx,
            SECURE_PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }.getOrNull()

    init {
        migrateLegacyPlaintextTokenIfNeeded()
    }

    private val _state = MutableStateFlow(read())
    val state: StateFlow<DevBridgeConfig> = _state.asStateFlow()

    fun current(): DevBridgeConfig = _state.value

    /** True when Android Keystore encryption is active and no plaintext PAT remains in legacy prefs. */
    fun isTokenEncrypted(): Boolean =
        securePrefs != null && !prefs.contains(K_TOKEN)

    fun saveTokenAndRepo(token: String, repo: String) {
        val cleanToken = token.trim()
        val cleanRepo = repo.trim().ifBlank { DEFAULT_REPO }
        val next = _state.value.copy(githubToken = cleanToken, targetRepo = cleanRepo)
        val sp = securePrefs
        if (sp != null) {
            sp.edit().putString(K_TOKEN, cleanToken).apply()
            prefs.edit()
                .remove(K_TOKEN)
                .putString(K_REPO, cleanRepo)
                .apply()
        } else {
            prefs.edit()
                .putString(K_TOKEN, cleanToken)
                .putString(K_REPO, cleanRepo)
                .apply()
        }
        _state.value = next
    }

    fun recordUpload(path: String, summary: String, nowMs: Long = System.currentTimeMillis()) {
        val next = _state.value.copy(
            lastUploadPath = path,
            lastUploadAtMs = nowMs,
            lastUploadSummary = summary,
        )
        prefs.edit()
            .putString(K_LAST_PATH, path)
            .putLong(K_LAST_AT, nowMs)
            .putString(K_LAST_SUMMARY, summary)
            .apply()
        _state.value = next
    }

    private fun migrateLegacyPlaintextTokenIfNeeded() {
        val sp = securePrefs ?: return
        val legacy = prefs.getString(K_TOKEN, "").orEmpty().trim()
        if (legacy.isNotEmpty()) {
            val existing = sp.getString(K_TOKEN, "").orEmpty().trim()
            if (existing.isEmpty()) {
                sp.edit().putString(K_TOKEN, legacy).commit()
            }
            prefs.edit().remove(K_TOKEN).apply()
        } else if (prefs.contains(K_TOKEN)) {
            prefs.edit().remove(K_TOKEN).apply()
        }
    }

    private fun read(): DevBridgeConfig {
        val token = (securePrefs?.getString(K_TOKEN, null) ?: prefs.getString(K_TOKEN, ""))
            .orEmpty().trim()
        return DevBridgeConfig(
            githubToken = token,
            targetRepo = prefs.getString(K_REPO, DEFAULT_REPO).orEmpty().trim().ifBlank { DEFAULT_REPO },
            lastUploadPath = prefs.getString(K_LAST_PATH, "").orEmpty(),
            lastUploadAtMs = prefs.getLong(K_LAST_AT, 0L),
            lastUploadSummary = prefs.getString(K_LAST_SUMMARY, "").orEmpty(),
        )
    }

    companion object {
        const val DEFAULT_REPO = "danielnzlz01/zeekr-debug-logs"
        private const val PREFS_NAME = "oz_dev_bridge_v1"
        private const val SECURE_PREFS_NAME = "oz_dev_bridge_secure_v1"
        private const val K_TOKEN = "gh_pat"
        private const val K_REPO = "target_repo"
        private const val K_LAST_PATH = "last_upload_path"
        private const val K_LAST_AT = "last_upload_at_ms"
        private const val K_LAST_SUMMARY = "last_upload_summary"

        @Volatile
        private var instance: DevBridgeStore? = null

        fun get(context: Context): DevBridgeStore =
            instance ?: synchronized(this) {
                instance ?: DevBridgeStore(context.applicationContext).also { instance = it }
            }
    }
}
