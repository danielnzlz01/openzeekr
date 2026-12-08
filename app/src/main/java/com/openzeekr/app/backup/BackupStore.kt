package com.openzeekr.app.backup

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class BackupState(
    val uriString: String = "",
    val displayName: String = "",
    val autoDailyEnabled: Boolean = true,
    val lastBackupAtMs: Long = 0L,
    val lastBackupOk: Boolean = false,
    val lastBackupBytes: Int = 0,
    val lastStatusText: String = "",
) {
    val hasTarget: Boolean get() = uriString.isNotBlank()
}

/**
 * Isolated store tracking the user's chosen Android SAF backup document URI
 * (typically `OpenZeekr_Backup.json` inside Google Drive) and daily sync status.
 */
class BackupStore private constructor(private val prefs: SharedPreferences) {

    private val lock = Any()
    private val _state = MutableStateFlow(read())
    val state: StateFlow<BackupState> = _state.asStateFlow()

    fun current(): BackupState = _state.value

    fun update(transform: (BackupState) -> BackupState): BackupState = synchronized(lock) {
        val next = transform(_state.value)
        write(next)
        _state.value = next
        next
    }

    private fun read(): BackupState = BackupState(
        uriString = prefs.getString(K_URI, "").orEmpty(),
        displayName = prefs.getString(K_NAME, "").orEmpty(),
        autoDailyEnabled = prefs.getBoolean(K_AUTO_DAILY, true),
        lastBackupAtMs = prefs.getLong(K_LAST_MS, 0L),
        lastBackupOk = prefs.getBoolean(K_LAST_OK, false),
        lastBackupBytes = prefs.getInt(K_LAST_BYTES, 0),
        lastStatusText = prefs.getString(K_LAST_STATUS, "").orEmpty(),
    )

    private fun write(s: BackupState) {
        prefs.edit()
            .putString(K_URI, s.uriString)
            .putString(K_NAME, s.displayName)
            .putBoolean(K_AUTO_DAILY, s.autoDailyEnabled)
            .putLong(K_LAST_MS, s.lastBackupAtMs)
            .putBoolean(K_LAST_OK, s.lastBackupOk)
            .putInt(K_LAST_BYTES, s.lastBackupBytes)
            .putString(K_LAST_STATUS, s.lastStatusText)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "openzeekr_drive_backup.prefs"
        private const val K_URI = "backup_uri"
        private const val K_NAME = "backup_display_name"
        private const val K_AUTO_DAILY = "auto_daily_enabled"
        private const val K_LAST_MS = "last_backup_ms"
        private const val K_LAST_OK = "last_backup_ok"
        private const val K_LAST_BYTES = "last_backup_bytes"
        private const val K_LAST_STATUS = "last_backup_status"

        @Volatile
        private var instance: BackupStore? = null

        fun get(context: Context): BackupStore =
            instance ?: synchronized(this) {
                instance ?: BackupStore(
                    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                ).also { instance = it }
            }
    }
}
