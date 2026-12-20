package com.openzeekr.app.ui

import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.openzeekr.app.R
import com.openzeekr.app.sentryntfy.SentryGalleryExporter
import com.openzeekr.app.sentryntfy.SentryPhotoZoomMath
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private data class DecodedParkPhoto(
    val bitmap: ImageBitmap,
    val widthPx: Int,
    val heightPx: Int,
    val fileBytes: Long,
)

/**
 * Full-screen interactive viewer for the locally stored Parking Spot Photo (matching
 * [com.openzeekr.app.sentryntfy.SentryPhotoViewerDialog]: pinch-to-zoom, clamped pan,
 * double-tap zoom toggle, Reset Zoom, Save to `DCIM/ZeekrParking`, Share, and Refresh).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ParkSpotPhotoViewerDialog(
    memo: ParkingSpotMemo,
    refreshing: Boolean,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var decoded by remember(memo.photoPath, memo.photoVersion) { mutableStateOf<DecodedParkPhoto?>(null) }
    var loadingBitmap by remember(memo.photoPath, memo.photoVersion) { mutableStateOf(memo.hasPhoto) }
    var savingGallery by remember { mutableStateOf(false) }
    var savedBanner by remember(memo.photoPath, memo.photoVersion) { mutableStateOf<String?>(null) }

    LaunchedEffect(memo.photoPath, memo.photoVersion) {
        if (!memo.hasPhoto) {
            decoded = null
            loadingBitmap = false
            return@LaunchedEffect
        }
        loadingBitmap = true
        decoded = withContext(Dispatchers.IO) {
            decodeParkPhotoFull(memo.photoPath, maxDimPx = 2800)
        }
        loadingBitmap = false
    }

    var scale by remember(memo.photoVersion) { mutableFloatStateOf(SentryPhotoZoomMath.MIN_SCALE) }
    var offsetX by remember(memo.photoVersion) { mutableFloatStateOf(0f) }
    var offsetY by remember(memo.photoVersion) { mutableFloatStateOf(0f) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }

    fun resetZoom() {
        scale = SentryPhotoZoomMath.MIN_SCALE
        offsetX = 0f
        offsetY = 0f
    }

    val titleText = memo.note.ifBlank { stringResource(R.string.location_memo_title) }
    val sourceLabel = when (memo.photoSource) {
        "car_4cam_bt" -> stringResource(R.string.location_memo_photo_src_bt)
        "car_4cam_ntfy" -> stringResource(R.string.location_memo_photo_src_ntfy)
        "phone_camera" -> stringResource(R.string.location_memo_photo_src_phone)
        else -> ""
    }
    val metaLine = remember(memo.savedAtMs, sourceLabel, decoded) {
        val parts = mutableListOf<String>()
        if (memo.savedAtMs > 0L) {
            val fmt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            parts.add(fmt.format(Date(memo.savedAtMs)))
        }
        if (sourceLabel.isNotBlank()) parts.add(sourceLabel)
        decoded?.let { d ->
            val sizeStr = if (d.fileBytes >= 1024L * 1024L) {
                String.format(Locale.US, "%.1f MB", d.fileBytes / (1024.0 * 1024.0))
            } else {
                String.format(Locale.US, "%d KB", (d.fileBytes / 1024L).coerceAtLeast(1L))
            }
            parts.add("${d.widthPx}×${d.heightPx} · $sizeStr")
        }
        parts.joinToString(" · ")
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            // Interactive zoomable photo stage
            Box(
                Modifier
                    .fillMaxSize()
                    .clipToBounds()
                    .onSizeChanged { viewportSize = it }
                    .pointerInput(memo.photoVersion) {
                        detectTapGestures(
                            onDoubleTap = {
                                val next = SentryPhotoZoomMath.nextDoubleTapScale(scale)
                                scale = next
                                if (next <= 1.001f) {
                                    offsetX = 0f
                                    offsetY = 0f
                                } else {
                                    val (cx, cy) = SentryPhotoZoomMath.clampPan(
                                        offsetX,
                                        offsetY,
                                        next,
                                        viewportSize.width.toFloat(),
                                        viewportSize.height.toFloat(),
                                    )
                                    offsetX = cx
                                    offsetY = cy
                                }
                            },
                        )
                    }
                    .pointerInput(memo.photoVersion) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val nextScale = (scale * zoom).coerceIn(
                                SentryPhotoZoomMath.MIN_SCALE,
                                SentryPhotoZoomMath.MAX_SCALE,
                            )
                            val (cx, cy) = SentryPhotoZoomMath.clampPan(
                                offsetX + pan.x,
                                offsetY + pan.y,
                                nextScale,
                                viewportSize.width.toFloat(),
                                viewportSize.height.toFloat(),
                            )
                            scale = nextScale
                            offsetX = cx
                            offsetY = cy
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                when {
                    decoded != null -> {
                        Image(
                            bitmap = decoded!!.bitmap,
                            contentDescription = titleText,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer(
                                    scaleX = scale,
                                    scaleY = scale,
                                    translationX = offsetX,
                                    translationY = offsetY,
                                ),
                        )
                    }
                    loadingBitmap || refreshing -> {
                        CircularProgressIndicator(color = Brand.accent)
                    }
                }
            }

            // Top overlay bar: title + zoom hint + close
            Row(
                Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .background(Color.Black.copy(alpha = 0.62f))
                    .statusBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = titleText,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val hintText = if (scale > 1.05f) {
                        String.format(Locale.US, "%.1fx · %s", scale, stringResource(R.string.sentry_ntfy_viewer_tap_reset))
                    } else {
                        stringResource(R.string.sentry_ntfy_viewer_zoom_hint)
                    }
                    Text(
                        text = hintText,
                        color = if (scale > 1.05f) Brand.accent else Color.White.copy(alpha = 0.72f),
                        fontSize = 11.5.sp,
                        modifier = if (scale > 1.05f) Modifier.clickable { resetZoom() } else Modifier,
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.14f)),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.usb_browser_close),
                        tint = Color.White,
                    )
                }
            }

            // Bottom overlay bar: metadata + Save to Gallery / Share / Refresh / Reset Zoom
            Column(
                Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .background(Color.Black.copy(alpha = 0.70f))
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (metaLine.isNotBlank()) {
                    Text(
                        text = metaLine,
                        color = Color.White.copy(alpha = 0.86f),
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!savedBanner.isNullOrBlank()) {
                    Text(
                        text = savedBanner!!,
                        color = Brand.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ParkViewerActionChip(
                        label = stringResource(R.string.location_memo_viewer_save_btn),
                        bg = Brand.accent.copy(alpha = 0.28f),
                        fg = Color.White,
                        enabled = !savingGallery && memo.hasPhoto,
                        onClick = {
                            savingGallery = true
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    SentryGalleryExporter.exportParkingPhoto(
                                        ctx,
                                        File(memo.photoPath),
                                        memo.savedAtMs,
                                    )
                                }
                                savingGallery = false
                                val msg = ctx.getString(
                                    if (ok) R.string.location_memo_viewer_saved_ok
                                    else R.string.location_memo_viewer_saved_err,
                                )
                                savedBanner = msg
                                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                    )
                    ParkViewerActionChip(
                        label = stringResource(R.string.location_memo_viewer_share_btn),
                        bg = Color.White.copy(alpha = 0.18f),
                        fg = Color.White,
                        enabled = memo.hasPhoto,
                        onClick = {
                            scope.launch {
                                val shareName = SentryGalleryExporter.buildParkingPhotoDisplayName(memo.savedAtMs)
                                val title = ctx.getString(R.string.location_memo_viewer_share_title)
                                withContext(Dispatchers.IO) {
                                    SentryGalleryExporter.sharePhotoFile(ctx, File(memo.photoPath), title, shareName)
                                }
                            }
                        },
                    )
                    ParkViewerActionChip(
                        label = stringResource(R.string.location_memo_viewer_refresh_btn),
                        bg = Color.White.copy(alpha = 0.16f),
                        fg = Color.White,
                        enabled = !refreshing,
                        onClick = onRefresh,
                    )
                    if (scale > 1.05f) {
                        ParkViewerActionChip(
                            label = stringResource(R.string.sentry_ntfy_viewer_reset_btn),
                            bg = Color.White.copy(alpha = 0.22f),
                            fg = Color.White,
                            onClick = ::resetZoom,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ParkViewerActionChip(
    label: String,
    bg: Color,
    fg: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .clip(RoundedCornerShape(18.dp))
            .background(if (enabled) bg else bg.copy(alpha = 0.45f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(
            text = label,
            color = if (enabled) fg else fg.copy(alpha = 0.55f),
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

internal fun decodeDownsampledImageBitmap(path: String, maxDimPx: Int): ImageBitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / sample > maxDimPx || bounds.outHeight / sample > maxDimPx) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
}.getOrNull()

private fun decodeParkPhotoFull(path: String, maxDimPx: Int): DecodedParkPhoto? = runCatching {
    val file = File(path)
    if (!file.exists() || file.length() <= 0L) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / sample > maxDimPx || bounds.outHeight / sample > maxDimPx) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    val bmp = BitmapFactory.decodeFile(path, opts)?.asImageBitmap() ?: return null
    DecodedParkPhoto(
        bitmap = bmp,
        widthPx = bounds.outWidth,
        heightPx = bounds.outHeight,
        fileBytes = file.length(),
    )
}.getOrNull()
