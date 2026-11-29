package com.openzeekr.app.sentryntfy

import android.content.ClipboardManager
import android.content.Context
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

/**
 * Zero-permission QR code scanner + clipboard helper for importing the 48-character
 * `ntfy://ntfy.sh/zeekrsc_...` topic QR displayed by `zeekr-shortcut-car`
 * (`Settings -> Recording -> Sentry alerts -> ntfy topic`).
 */
object SentryNtfyQrScanner {

    fun scanQrCode(
        context: Context,
        onScanned: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .enableAutoZoom()
            .build()
        val scanner = runCatching { GmsBarcodeScanning.getClient(context, options) }
            .getOrElse { e ->
                onError(e.message ?: "QR scanner unavailable")
                return
            }
        scanner.startScan()
            .addOnSuccessListener { barcode ->
                val raw = barcode.rawValue?.trim().orEmpty()
                if (raw.isNotEmpty()) {
                    onScanned(raw)
                }
            }
            .addOnFailureListener { e ->
                onError(e.message ?: "QR scan failed")
            }
    }

    fun readClipboardText(context: Context): String? {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val item = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return null
        return item.coerceToText(context)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    }
}
