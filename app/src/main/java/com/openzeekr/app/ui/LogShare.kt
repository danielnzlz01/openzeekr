package com.openzeekr.app.ui

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.openzeekr.app.R
import com.openzeekr.app.util.LogCrypto
import com.openzeekr.app.util.Logx
import java.io.File

private const val MAX_CACHED_EXPORTS = 5

private fun pruneExportsCache(dir: File, keepMax: Int = MAX_CACHED_EXPORTS) {
    val files = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() } ?: return
    if (files.size <= keepMax) return
    files.drop(keepMax).forEach { runCatching { it.delete() } }
}

/**
 * Encrypt the current log and hand it to the system share sheet as a FILE, so a non-technical
 * tester can email/attach it. The file is written under cacheDir/exports/ (the path the app's
 * FileProvider already exposes) and shared read-only via a content:// URI. Unlike a clipboard copy
 * this has no length cap, so long logs stay intact (and therefore decryptable). Returns a short
 * status string for the UI. Shares NOTHING on any crypto/IO failure - never the plaintext log.
 *
 * Used from Settings (LogViewer) and from onboarding's login step, so a tester who can't reach
 * Settings (login fails before the app opens) can still send us a diagnostic log.
 */
fun shareEncryptedLog(ctx: Context): String {
    val blob = LogCrypto.encryptToBase64(Logx.dump())
        ?: return ctx.getString(R.string.logshare_failed_nothing)
    return runCatching {
        val dir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        val file = File(dir, "openzeekr-log-$stamp.txt").apply { writeText(blob) }
        pruneExportsCache(dir)
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, ctx.getString(R.string.logshare_email_subject, stamp))
            putExtra(Intent.EXTRA_TEXT, ctx.getString(R.string.logshare_email_body))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, ctx.getString(R.string.logshare_chooser_title))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)  // launched from a non-Activity context
        ctx.startActivity(chooser)
        ctx.getString(R.string.logshare_ready)
    }.getOrElse { ctx.getString(R.string.logshare_failed_reason, it.message ?: "") }
}

/** Writes car diagnostics JSON into `cacheDir/exports/` off the Main thread and prunes stale exports. */
fun writeCarDiagnosticsJsonFile(ctx: Context, fileName: String, jsonBytes: ByteArray): Result<File> = runCatching {
    require(jsonBytes.isNotEmpty()) { "Empty diagnostics payload" }
    val dir = File(ctx.cacheDir, "exports").apply { mkdirs() }
    val safeName = File(fileName).name.ifBlank {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
        "zeekr_diagnostics_$stamp.json"
    }
    val file = File(dir, safeName).apply { writeBytes(jsonBytes) }
    pruneExportsCache(dir)
    file
}

/** Launches the Android share sheet for a previously written diagnostics JSON file (call on Main). */
fun shareCarDiagnosticsJsonFile(ctx: Context, file: File): String = runCatching {
    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/json"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, file.name)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(send, ctx.getString(R.string.aa_diag_car_diag_bt_share_title))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    ctx.startActivity(chooser)
    val kb = (file.length() / 1024L).coerceAtLeast(1L).toInt()
    ctx.getString(R.string.aa_diag_car_diag_bt_ok_fmt, file.name, kb)
}.getOrElse { ctx.getString(R.string.logshare_failed_reason, it.message ?: "") }
