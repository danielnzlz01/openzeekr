package com.openzeekr.app.backup

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

data class BackupRunResult(
    val ok: Boolean,
    val bytes: Int = 0,
    val error: String = "",
)

/**
 * Daily background worker that silently writes `OpenZeekr_Backup.json` to the user's persisted
 * Android SAF document URI (e.g. inside Google Drive) once every 24 hours when connected.
 */
class BackupWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val store = BackupStore.get(applicationContext)
        val st = store.current()
        if (!st.hasTarget || !st.autoDailyEnabled) return Result.success()
        val res = runBackupNow(applicationContext)
        return if (res.ok) Result.success() else Result.retry()
    }

    companion object {
        private const val UNIQUE_WORK = "openzeekr_daily_drive_backup"

        fun syncSchedule(context: Context) {
            val appCtx = context.applicationContext
            val st = BackupStore.get(appCtx).current()
            val wm = WorkManager.getInstance(appCtx)
            if (st.hasTarget && st.autoDailyEnabled) {
                val req = PeriodicWorkRequestBuilder<BackupWorker>(24, TimeUnit.HOURS)
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED)
                            .build(),
                    )
                    .build()
                wm.enqueueUniquePeriodicWork(UNIQUE_WORK, ExistingPeriodicWorkPolicy.UPDATE, req)
            } else {
                wm.cancelUniqueWork(UNIQUE_WORK)
            }
        }

        fun resolveDisplayName(context: Context, uri: Uri): String {
            runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val name = c.getString(0)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
            return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { BackupSerializer.DEFAULT_FILE_NAME }
                ?: BackupSerializer.DEFAULT_FILE_NAME
        }

        suspend fun runBackupNow(context: Context): BackupRunResult = withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            val store = BackupStore.get(appCtx)
            val uriStr = store.current().uriString
            if (uriStr.isBlank()) {
                return@withContext BackupRunResult(ok = false, error = "No backup file selected")
            }
            val uri = Uri.parse(uriStr)
            val nowMs = System.currentTimeMillis()
            val res = runCatching {
                val payload = BackupSerializer.exportAll(appCtx)
                val bytes = payload.toByteArray(StandardCharsets.UTF_8)
                val out = appCtx.contentResolver.openOutputStream(uri, "wt")
                    ?: appCtx.contentResolver.openOutputStream(uri, "w")
                    ?: error("Cannot open backup file — re-select it in Google Drive")
                out.use { it.write(bytes); it.flush() }
                BackupRunResult(ok = true, bytes = bytes.size)
            }.getOrElse { err ->
                Logx.w("backup", "SAF backup failed: ${err.message}")
                BackupRunResult(ok = false, error = err.message ?: "Write failed")
            }

            store.update { cur ->
                cur.copy(
                    lastBackupAtMs = nowMs,
                    lastBackupOk = res.ok,
                    lastBackupBytes = if (res.ok) res.bytes else cur.lastBackupBytes,
                    lastStatusText = if (res.ok) "OK" else res.error.take(120),
                )
            }
            res
        }

        suspend fun restoreFromUri(context: Context, uri: Uri): BackupRestoreResult = withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            runCatching {
                val input = appCtx.contentResolver.openInputStream(uri)
                    ?: return@runCatching BackupRestoreResult(ok = false, error = "Cannot open selected file")
                val buf = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                var total = 0
                input.use { stream ->
                    while (true) {
                        val n = stream.read(chunk)
                        if (n <= 0) break
                        total += n
                        if (total > BackupSerializer.MAX_BACKUP_BYTES) {
                            return@runCatching BackupRestoreResult(ok = false, error = "Backup file is too large")
                        }
                        buf.write(chunk, 0, n)
                    }
                }
                val raw = buf.toString(StandardCharsets.UTF_8.name())
                BackupSerializer.importAll(appCtx, raw)
            }.getOrElse { err ->
                Logx.w("backup", "SAF restore failed: ${err.message}")
                BackupRestoreResult(ok = false, error = err.message ?: "Restore failed")
            }
        }
    }
}
