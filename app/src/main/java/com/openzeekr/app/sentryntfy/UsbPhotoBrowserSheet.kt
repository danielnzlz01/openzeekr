package com.openzeekr.app.sentryntfy

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.openzeekr.app.R
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.ui.GhostButton
import com.openzeekr.app.ui.StudioButton
import com.openzeekr.app.ui.StudioButtonStyle
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Fast local-first Car USB Photo Browser (`cmd: "usb_list"` & `cmd: "usb_photo"`).
 * Uses Classic BT RFCOMM first for instant high-speed USB transfers, falling back seamlessly to
 * `ntfy` when away from the car while the head unit is awake.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UsbPhotoBrowserSheet(
    serverUrl: String,
    topic: String,
    onDismiss: () -> Unit,
    snackbar: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var loadingList by remember { mutableStateOf(false) }
    var entries by remember { mutableStateOf<List<SentryNtfyClient.UsbPhotoEntry>>(emptyList()) }
    var listTransport by remember { mutableStateOf("") }
    var fetchingFile by remember { mutableStateOf<String?>(null) }
    var previewEntry by remember { mutableStateOf<SentryNtfyClient.UsbPhotoEntry?>(null) }
    var previewBytes by remember { mutableStateOf<ByteArray?>(null) }
    var previewBitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var errorLine by remember { mutableStateOf<String?>(null) }

    fun loadList() {
        if (loadingList) return
        loadingList = true
        errorLine = null
        scope.launch {
            val (found, via) = withContext(Dispatchers.IO) {
                val bt = CarBtBridgeClient.requestUsbPhotoList(ctx, topic, limit = 24)
                if (bt != null) {
                    bt to "BT"
                } else {
                    val ntfy = SentryNtfyClient.requestUsbPhotoList(serverUrl, topic, limit = 24)
                    if (ntfy != null) CarBtBridgeClient.noteTransport("ntfy")
                    ntfy to "ntfy"
                }
            }
            loadingList = false
            if (found != null) {
                entries = found
                listTransport = via
            } else {
                entries = emptyList()
                errorLine = ctx.getString(R.string.usb_browser_empty)
            }
        }
    }

    fun openEntry(entry: SentryNtfyClient.UsbPhotoEntry) {
        if (fetchingFile != null) return
        fetchingFile = entry.name
        errorLine = null
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                CarBtBridgeClient.fetchUsbPhotoBytes(ctx, topic, entry.name, SnapshotQuality.STANDARD)
                    ?: SentryNtfyClient.fetchUsbPhotoBytes(serverUrl, topic, entry.name, SnapshotQuality.STANDARD)
            }
            val bmp = withContext(Dispatchers.Default) {
                bytes?.let { b ->
                    runCatching { BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap() }.getOrNull()
                }
            }
            fetchingFile = null
            if (bytes != null && bmp != null) {
                previewEntry = entry
                previewBytes = bytes
                previewBitmap = bmp
            } else {
                errorLine = ctx.getString(R.string.usb_browser_fetch_failed)
            }
        }
    }

    LaunchedEffect(Unit) {
        loadList()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Brand.surface,
        contentColor = Brand.text,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp)
                .padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.usb_browser_title),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = Brand.text,
                    )
                    Text(
                        text = if (entries.isNotEmpty() && listTransport.isNotBlank()) {
                            stringResource(R.string.usb_browser_count_fmt, entries.size, listTransport)
                        } else {
                            stringResource(R.string.usb_browser_sub)
                        },
                        fontSize = 12.sp,
                        color = Brand.muted,
                    )
                }
                if (Brand.isStudio) {
                    StudioButton(
                        text = stringResource(R.string.usb_browser_refresh),
                        style = StudioButtonStyle.Tonal,
                        busy = loadingList,
                        onClick = ::loadList,
                    )
                } else {
                    GhostButton(
                        text = stringResource(R.string.usb_browser_refresh),
                        enabled = !loadingList,
                        onClick = ::loadList,
                    )
                }
            }

            if (loadingList && entries.isEmpty()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Brand.accent)
                    Spacer(Modifier.size(10.dp))
                    Text(stringResource(R.string.usb_browser_loading), fontSize = 13.sp, color = Brand.muted)
                }
            }

            errorLine?.let { msg ->
                Text(
                    text = msg,
                    fontSize = 12.sp,
                    color = Brand.energy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Brand.energy.copy(alpha = 0.12f))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }

            if (!loadingList && entries.isEmpty() && errorLine == null) {
                Text(
                    text = stringResource(R.string.usb_browser_empty),
                    fontSize = 12.5.sp,
                    color = Brand.muted,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
            }

            val fmt = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }
            entries.chunked(2).forEach { pair ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    pair.forEach { entry ->
                        val busy = fetchingFile == entry.name
                        val shape = RoundedCornerShape(12.dp)
                        val kb = (entry.bytes / 1024L).coerceAtLeast(1L)
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(shape)
                                .background(Brand.surface2)
                                .border(0.8.dp, Brand.cardBorder, shape)
                                .clickable(enabled = fetchingFile == null) { openEntry(entry) }
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = if (entry.tsSec > 0L) fmt.format(Date(entry.tsSec * 1000L)) else entry.name,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Brand.text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (busy) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(13.dp),
                                        strokeWidth = 2.dp,
                                        color = Brand.accent,
                                    )
                                }
                            }
                            Text(
                                text = entry.name,
                                fontSize = 10.5.sp,
                                color = Brand.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (busy) stringResource(R.string.usb_browser_fetching) else "$kb KB",
                                fontSize = 10.5.sp,
                                color = if (busy) Brand.accent else Brand.faint,
                            )
                        }
                    }
                    if (pair.size == 1) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
        }
    }

    val activeEntry = previewEntry
    val activeBmp = previewBitmap
    val activeBytes = previewBytes
    if (activeEntry != null && activeBmp != null && activeBytes != null) {
        Dialog(
            onDismissRequest = {
                previewEntry = null
                previewBitmap = null
                previewBytes = null
            },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Brand.surface)
                    .border(1.dp, Brand.cardBorder, RoundedCornerShape(18.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = activeEntry.name,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Brand.surface2),
                ) {
                    Image(
                        bitmap = activeBmp,
                        contentDescription = activeEntry.name,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val onSave: () -> Unit = {
                        scope.launch {
                            val saved = withContext(Dispatchers.IO) {
                                val tmp = File(ctx.cacheDir, "usb_preview_${System.currentTimeMillis()}.jpg")
                                try {
                                    tmp.writeBytes(activeBytes)
                                    SentryGalleryExporter.exportManualPhoto(ctx, tmp, activeEntry.name, activeEntry.tsSec)
                                } finally {
                                    runCatching { tmp.delete() }
                                }
                            }
                            snackbar(
                                ctx.getString(
                                    if (saved) R.string.usb_browser_saved_toast else R.string.usb_browser_save_failed_toast,
                                ),
                            )
                        }
                    }
                    if (Brand.isStudio) {
                        StudioButton(
                            text = stringResource(R.string.usb_browser_save_gallery),
                            modifier = Modifier.weight(1f),
                            style = StudioButtonStyle.Primary,
                            onClick = onSave,
                        )
                        StudioButton(
                            text = stringResource(R.string.usb_browser_close),
                            modifier = Modifier.weight(1f),
                            style = StudioButtonStyle.Tonal,
                            onClick = {
                                previewEntry = null
                                previewBitmap = null
                                previewBytes = null
                            },
                        )
                    } else {
                        GhostButton(
                            text = stringResource(R.string.usb_browser_save_gallery),
                            modifier = Modifier.weight(1f),
                            tint = Brand.accent,
                            onClick = onSave,
                        )
                        GhostButton(
                            text = stringResource(R.string.usb_browser_close),
                            modifier = Modifier.weight(1f),
                            onClick = {
                                previewEntry = null
                                previewBitmap = null
                                previewBytes = null
                            },
                        )
                    }
                }
            }
        }
    }
}
