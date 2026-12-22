package com.openzeekr.app.sentryntfy

import android.graphics.BitmapFactory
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.openzeekr.app.R
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

internal object SentryPhotoZoomMath {
    const val MIN_SCALE = 1f
    const val MAX_SCALE = 5f
    const val DOUBLE_TAP_SCALE = 2.75f

    /** Pure pan clamping so zoomed snapshots stay smoothly within viewport bounds. */
    fun clampPan(
        offsetX: Float,
        offsetY: Float,
        scale: Float,
        viewportWidthPx: Float,
        viewportHeightPx: Float,
    ): Pair<Float, Float> {
        val clampedScale = scale.coerceIn(MIN_SCALE, MAX_SCALE)
        if (clampedScale <= 1.001f || viewportWidthPx <= 0f || viewportHeightPx <= 0f) {
            return 0f to 0f
        }
        val maxX = ((viewportWidthPx * (clampedScale - 1f)) / 2f).coerceAtLeast(0f)
        val maxY = ((viewportHeightPx * (clampedScale - 1f)) / 2f).coerceAtLeast(0f)
        return offsetX.coerceIn(-maxX, maxX) to offsetY.coerceIn(-maxY, maxY)
    }

    /** Pure double-tap target scale toggle (`1x <-> 2.75x`). */
    fun nextDoubleTapScale(currentScale: Float): Float =
        if (currentScale > 1.25f) MIN_SCALE else DOUBLE_TAP_SCALE
}

/**
 * Full-screen zoomable Sentry snapshot viewer (pinch-to-zoom `1x..5x`, double-tap zoom, bounded
 * drag-to-pan, and quick actions for Enhance High, Exterior Warn, and Flash + Horn).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SentryPhotoViewerDialog(
    store: SentryNtfyStore,
    event: SentryNtfyEvent,
    canEnhance: Boolean,
    ntfyConfigured: Boolean,
    onDismiss: () -> Unit,
    onLoadPhoto: () -> Unit,
    onEnhance: () -> Unit,
    onOpenWarn: () -> Unit,
    onFlashHorn: () -> Unit,
    onOpenEventVideo: (() -> Unit)? = null,
    findingEventVideo: Boolean = false,
    eventVideoNotice: String? = null,
) {
    var bmp by remember(event.id, event.localFileName) { mutableStateOf<ImageBitmap?>(null) }
    var loadingBitmap by remember(event.id, event.localFileName) { mutableStateOf(event.localFileName != null) }
    val downloadingIds by store.downloadingEventIds.collectAsState()
    val downloadStatuses by store.eventDownloadStatus.collectAsState()
    val downloadErrors by store.eventDownloadErrors.collectAsState()
    val isDownloading = event.id in downloadingIds
    val dlStatus = downloadStatuses[event.id]
    val dlError = downloadErrors[event.id]

    LaunchedEffect(event.id, event.localFileName) {
        val fileName = event.localFileName
        if (fileName == null) {
            bmp = null
            loadingBitmap = false
            return@LaunchedEffect
        }
        loadingBitmap = true
        bmp = withContext(Dispatchers.IO) {
            store.photoFile(fileName)
                .takeIf { it.exists() }
                ?.let { f -> decodeViewerBitmap(f.absolutePath, maxDimPx = 2800) }
        }
        loadingBitmap = false
    }

    var scale by remember(event.id) { mutableFloatStateOf(SentryPhotoZoomMath.MIN_SCALE) }
    var offsetX by remember(event.id) { mutableFloatStateOf(0f) }
    var offsetY by remember(event.id) { mutableFloatStateOf(0f) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }

    fun resetZoom() {
        scale = SentryPhotoZoomMath.MIN_SCALE
        offsetX = 0f
        offsetY = 0f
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
                    .pointerInput(event.id) {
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
                    .pointerInput(event.id) {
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
                    bmp != null -> {
                        Image(
                            bitmap = bmp!!,
                            contentDescription = event.title,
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
                    loadingBitmap || isDownloading -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.padding(24.dp),
                        ) {
                            CircularProgressIndicator(color = Brand.accent)
                            if (!dlStatus.isNullOrBlank()) {
                                Text(
                                    text = dlStatus,
                                    color = Color.White.copy(alpha = 0.85f),
                                    fontSize = 13.sp,
                                )
                            }
                        }
                    }
                    event.isNoPhoto && !event.hasRemotePhoto -> {
                        Text(
                            text = stringResource(R.string.sentry_ntfy_text_only_badge),
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 13.5.sp,
                            modifier = Modifier.padding(24.dp),
                        )
                    }
                    else -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.padding(24.dp),
                        ) {
                            Text(
                                text = dlError ?: stringResource(R.string.sentry_ntfy_viewer_loading_hint),
                                color = if (dlError != null) Brand.energy else Color.White.copy(alpha = 0.8f),
                                fontSize = 13.5.sp,
                            )
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(Brand.accent)
                                    .clickable { onLoadPhoto() }
                                    .padding(horizontal = 18.dp, vertical = 10.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.sentry_ntfy_viewer_fetch_btn),
                                    color = Color.White,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                )
                            }
                        }
                    }
                }
            }

            // Top overlay bar: title + zoom pill + close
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
                        text = event.title,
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
                        color = if (scale > 1.05f) Brand.accent else Color.White.copy(alpha = 0.7f),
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
                        contentDescription = stringResource(R.string.sched_cancel),
                        tint = Color.White,
                    )
                }
            }

            // Bottom overlay bar: message + quick actions
            Column(
                Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .background(Color.Black.copy(alpha = 0.68f))
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (event.message.isNotBlank()) {
                    Text(
                        text = event.message,
                        color = Color.White.copy(alpha = 0.88f),
                        fontSize = 12.5.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!eventVideoNotice.isNullOrBlank()) {
                    Text(
                        text = eventVideoNotice,
                        color = Brand.energy,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (canEnhance) {
                        ViewerActionChip(
                            label = stringResource(R.string.sentry_ntfy_enhance_btn),
                            bg = Brand.accent.copy(alpha = 0.25f),
                            fg = Color.White,
                            onClick = onEnhance,
                        )
                    }
                    if (ntfyConfigured) {
                        ViewerActionChip(
                            label = stringResource(R.string.deter_open_warn_btn),
                            bg = Brand.energy.copy(alpha = 0.25f),
                            fg = Color.White,
                            onClick = onOpenWarn,
                        )
                    }
                    ViewerActionChip(
                        label = stringResource(R.string.sentry_ntfy_action_flash_horn),
                        bg = Brand.crit.copy(alpha = 0.30f),
                        fg = Color.White,
                        onClick = onFlashHorn,
                    )
                    if (onOpenEventVideo != null && ntfyConfigured && !event.isManualSnapshot) {
                        ViewerActionChip(
                            label = stringResource(
                                if (findingEventVideo) R.string.sentry_event_video_finding_btn
                                else R.string.sentry_event_video_btn,
                            ),
                            bg = Brand.good.copy(alpha = 0.28f),
                            fg = Color.White,
                            onClick = { if (!findingEventVideo) onOpenEventVideo() },
                        )
                    }
                    if (scale > 1.05f) {
                        ViewerActionChip(
                            label = stringResource(R.string.sentry_ntfy_viewer_reset_btn),
                            bg = Color.White.copy(alpha = 0.18f),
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
private fun ViewerActionChip(
    label: String,
    bg: Color,
    fg: Color,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .clip(RoundedCornerShape(18.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

private fun decodeViewerBitmap(path: String, maxDimPx: Int): ImageBitmap? = runCatching {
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
