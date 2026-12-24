package com.openzeekr.app.sentryntfy

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private enum class UsbMediaTab { PHOTOS, VIDEOS }

/**
 * Unified Car USB Media Browser:
 *  - **Photos** (`DCIM/EVCam_Photo`): Bluetooth RFCOMM first with seamless `ntfy` fallback, plus
 *    camera quadrant (`All / Front / Rear / Left / Right`) and quality (`Standard / High`) selector.
 *  - **Videos (BT only)** (`DCIM/EVCam_Video` & Factory Sentry `DVR/APARK`): Strictly Bluetooth
 *    RFCOMM — instant keyframe scrubber with colored Sentry Event marker, fast lossless
 *    `±10s / ±20s / ±30s` clip trim export, and full chunked MP4 download.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun UsbPhotoBrowserSheet(
    serverUrl: String,
    topic: String,
    initialVideoMatch: CarBtBridgeClient.UsbEventVideoMatch? = null,
    onDismiss: () -> Unit,
    snackbar: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var activeTab by remember {
        mutableStateOf(if (initialVideoMatch != null) UsbMediaTab.VIDEOS else UsbMediaTab.PHOTOS)
    }
    var btAvailable by remember { mutableStateOf(CarBtBridgeClient.isCarBtLinkActive(ctx)) }
    var activeVideoSource by remember { mutableStateOf(initialVideoMatch?.source.orEmpty()) }
    var activeVideoSiblings by remember { mutableStateOf(initialVideoMatch?.siblings.orEmpty()) }
    var activeVideoEventSec by remember { mutableStateOf<Float?>(null) }

    // Photos state
    var loadingPhotos by remember { mutableStateOf(false) }
    var photoEntries by remember { mutableStateOf<List<SentryNtfyClient.UsbPhotoEntry>>(emptyList()) }
    var photoTransport by remember { mutableStateOf("") }
    var photoUsbMounted by remember { mutableStateOf(true) }
    var photoError by remember { mutableStateOf<String?>(null) }
    var photoLoadedOnce by remember { mutableStateOf(false) }

    var fetchingPhotoName by remember { mutableStateOf<String?>(null) }
    var photoFetchJob by remember { mutableStateOf<Job?>(null) }
    var previewPhoto by remember { mutableStateOf<SentryNtfyClient.UsbPhotoEntry?>(null) }
    var previewPhotoView by remember { mutableStateOf(SnapshotView.ALL) }
    var previewPhotoQuality by remember { mutableStateOf(SnapshotQuality.STANDARD) }
    var previewPhotoBytes by remember { mutableStateOf<ByteArray?>(null) }
    var previewPhotoBmp by remember { mutableStateOf<ImageBitmap?>(null) }
    var reloadingPreview by remember { mutableStateOf(false) }

    // Videos (BT-only) state
    var loadingVideos by remember { mutableStateOf(false) }
    var videoEntries by remember { mutableStateOf<List<SentryNtfyClient.UsbVideoEntry>>(emptyList()) }
    var videoUsbMounted by remember { mutableStateOf(true) }
    var videoError by remember { mutableStateOf<String?>(null) }
    var videoLoadedOnce by remember { mutableStateOf(false) }
    var lockedOnly by remember { mutableStateOf(false) }

    var activeVideo by remember { mutableStateOf<SentryNtfyClient.UsbVideoEntry?>(null) }
    var videoScrubSec by remember { mutableFloatStateOf(0f) }
    var videoView by remember { mutableStateOf(SnapshotView.ALL) }
    var videoThumbBytes by remember { mutableStateOf<ByteArray?>(null) }
    var videoThumbBmp by remember { mutableStateOf<ImageBitmap?>(null) }
    var loadingThumb by remember { mutableStateOf(false) }
    /** Symmetric half-window (`±10s`, `±20s`, `±30s` -> 20s / 40s / 60s total around scrubber/event). */
    var trimHalfSec by remember { mutableIntStateOf(20) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }
    var downloadLabel by remember { mutableStateOf<String?>(null) }
    var downloadedBytes by remember { mutableLongStateOf(0L) }
    var downloadTotalBytes by remember { mutableLongStateOf(0L) }
    var savedVideoUri by remember { mutableStateOf<Uri?>(null) }

    fun loadPhotos() {
        if (loadingPhotos) return
        loadingPhotos = true
        photoError = null
        scope.launch {
            val (res, via) = withContext(Dispatchers.IO) {
                if (CarBtBridgeClient.isCarBtLinkActive(ctx)) {
                    CarBtBridgeClient.resetFailureCooldown()
                }
                val bt = CarBtBridgeClient.requestUsbPhotoListDetailed(ctx, topic, limit = 24)
                if (bt != null) {
                    bt to "BT"
                } else {
                    val ntfy = SentryNtfyClient.requestUsbPhotoListDetailed(serverUrl, topic, limit = 24)
                    if (ntfy != null) CarBtBridgeClient.noteTransport("ntfy")
                    ntfy to "ntfy"
                }
            }
            btAvailable = via == "BT" || CarBtBridgeClient.isCarBtLinkActive(ctx)
            loadingPhotos = false
            photoLoadedOnce = true
            if (res != null) {
                photoEntries = res.files
                photoUsbMounted = res.usbMounted
                photoTransport = via
                photoError = if (!res.usbMounted) ctx.getString(R.string.usb_browser_no_usb) else null
            } else {
                photoEntries = emptyList()
                photoTransport = ""
                photoError = ctx.getString(R.string.usb_browser_car_offline)
            }
        }
    }

    fun loadVideos() {
        if (loadingVideos) return
        loadingVideos = true
        videoError = null
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                if (CarBtBridgeClient.isCarBtLinkActive(ctx)) {
                    CarBtBridgeClient.resetFailureCooldown()
                }
                CarBtBridgeClient.requestUsbVideoList(ctx, topic, limit = 30)
            }
            loadingVideos = false
            videoLoadedOnce = true
            if (res != null) {
                btAvailable = true
                videoEntries = res.files
                videoUsbMounted = res.usbMounted
                videoError = if (!res.usbMounted) ctx.getString(R.string.usb_browser_no_usb) else null
            } else {
                btAvailable = CarBtBridgeClient.isCarBtLinkActive(ctx)
                videoEntries = emptyList()
                videoError = ctx.getString(R.string.usb_browser_videos_bt_only)
            }
        }
    }

    fun fetchPhoto(
        entry: SentryNtfyClient.UsbPhotoEntry,
        view: SnapshotView,
        quality: SnapshotQuality,
        isReload: Boolean = false,
    ) {
        if (fetchingPhotoName != null || reloadingPreview) return
        if (isReload) reloadingPreview = true else fetchingPhotoName = entry.name
        photoError = null
        photoFetchJob = scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    if (CarBtBridgeClient.isCarBtLinkActive(ctx)) {
                        CarBtBridgeClient.resetFailureCooldown()
                    }
                    CarBtBridgeClient.fetchUsbPhotoBytes(ctx, topic, entry.name, quality, view)
                        ?: SentryNtfyClient.fetchUsbPhotoBytes(serverUrl, topic, entry.name, quality, view)
                }
                val bmp = withContext(Dispatchers.Default) {
                    bytes?.let { b ->
                        runCatching { BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap() }.getOrNull()
                    }
                }
                if (bytes != null && bmp != null) {
                    previewPhoto = entry
                    previewPhotoView = view
                    previewPhotoQuality = quality
                    previewPhotoBytes = bytes
                    previewPhotoBmp = bmp
                } else {
                    val detail = CarBtBridgeClient.lastErrorDetail().takeIf { it.isNotBlank() }
                    photoError = if (detail != null) {
                        "${ctx.getString(R.string.usb_browser_fetch_failed)} ($detail)"
                    } else {
                        ctx.getString(R.string.usb_browser_fetch_failed)
                    }
                }
            } finally {
                fetchingPhotoName = null
                reloadingPreview = false
                photoFetchJob = null
            }
        }
    }

    fun fetchVideoFrame(entry: SentryNtfyClient.UsbVideoEntry, sec: Float, view: SnapshotView) {
        loadingThumb = true
        scope.launch {
            val posMs = (sec * 1000f).toLong().coerceAtLeast(0L)
            val bytes = withContext(Dispatchers.IO) {
                CarBtBridgeClient.fetchUsbVideoThumb(ctx, topic, entry.name, posMs, view, SnapshotQuality.STANDARD)
            }
            val bmp = withContext(Dispatchers.Default) {
                bytes?.let { b ->
                    runCatching { BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap() }.getOrNull()
                }
            }
            loadingThumb = false
            if (bytes != null && bmp != null) {
                videoThumbBytes = bytes
                videoThumbBmp = bmp
            }
        }
    }

    fun openVideo(
        entry: SentryNtfyClient.UsbVideoEntry,
        initialSec: Float = 0f,
        eventSec: Float? = null,
        source: String = "",
        siblings: List<CarBtBridgeClient.UsbEventVideoSibling> = emptyList(),
    ) {
        val maxSecF = entry.durationSec.coerceAtLeast(1).toFloat()
        val clampedSec = initialSec.coerceIn(0f, maxSecF)
        activeVideo = entry
        activeVideoSource = source
        activeVideoSiblings = siblings
        activeVideoEventSec = eventSec?.coerceIn(0f, maxSecF)
        videoScrubSec = clampedSec
        videoView = SnapshotView.ALL
        videoThumbBytes = null
        videoThumbBmp = null
        savedVideoUri = null
        downloadLabel = null
        downloadedBytes = 0L
        downloadTotalBytes = 0L
        fetchVideoFrame(entry, clampedSec, SnapshotView.ALL)
    }

    fun startVideoDownload(entry: SentryNtfyClient.UsbVideoEntry, fullVideo: Boolean) {
        if (downloadJob?.isActive == true) return
        savedVideoUri = null
        downloadedBytes = 0L
        downloadTotalBytes = if (fullVideo) entry.bytes else 0L
        downloadLabel = ctx.getString(
            if (fullVideo) R.string.usb_browser_video_downloading else R.string.usb_browser_video_trimming,
        )
        downloadJob = scope.launch {
            val tmpFile = File(ctx.cacheDir, "usb_vid_${System.currentTimeMillis()}.mp4")
            try {
                val ok = withContext(Dispatchers.IO) {
                    if (fullVideo) {
                        CarBtBridgeClient.downloadUsbVideoToFile(
                            context = ctx,
                            topic = topic,
                            destFile = tmpFile,
                            fileName = entry.name,
                            expectedTotalBytes = entry.bytes,
                        ) { done, total ->
                            downloadedBytes = done
                            downloadTotalBytes = total
                        }
                    } else {
                        val (startMs, clipDurMs) = computeSymmetricClipRangeMs(
                            centerSec = videoScrubSec,
                            halfWindowSec = trimHalfSec,
                            durationSec = entry.durationSec,
                        )
                        val meta = CarBtBridgeClient.requestUsbVideoClip(
                            context = ctx,
                            topic = topic,
                            fileName = entry.name,
                            startMs = startMs,
                            durationMs = clipDurMs,
                        ) ?: return@withContext false
                        downloadLabel = ctx.getString(R.string.usb_browser_video_downloading)
                        downloadTotalBytes = meta.totalBytes
                        CarBtBridgeClient.downloadUsbVideoToFile(
                            context = ctx,
                            topic = topic,
                            destFile = tmpFile,
                            clipId = meta.clipId,
                            expectedTotalBytes = meta.totalBytes,
                            chunkBytes = meta.chunkBytes,
                        ) { done, total ->
                            downloadedBytes = done
                            downloadTotalBytes = total
                        }
                    }
                }
                if (ok && tmpFile.exists() && tmpFile.length() > 0L) {
                    val baseName = entry.name.removePrefix("usb:").substringAfterLast('/')
                    val suffix = if (fullVideo) "" else "_pm${trimHalfSec}s_${videoScrubSec.roundToInt()}s"
                    val outName = baseName.removeSuffix(".mp4").removeSuffix(".ts") + suffix + ".mp4"
                    val uri = withContext(Dispatchers.IO) {
                        SentryGalleryExporter.exportVideo(ctx, tmpFile, outName, entry.tsSec)
                    }
                    savedVideoUri = uri
                    snackbar(
                        ctx.getString(
                            if (uri != null) R.string.usb_browser_video_saved_toast
                            else R.string.usb_browser_video_failed_toast,
                        ),
                    )
                } else {
                    snackbar(ctx.getString(R.string.usb_browser_video_failed_toast))
                }
            } catch (_: CancellationException) {
                snackbar(ctx.getString(R.string.usb_browser_video_cancelled))
            } finally {
                runCatching { tmpFile.delete() }
                downloadLabel = null
                downloadJob = null
            }
        }
    }

    LaunchedEffect(Unit) {
        if (initialVideoMatch != null) {
            loadVideos()
            if (initialVideoMatch.found) {
                val entry = SentryNtfyClient.UsbVideoEntry(
                    name = initialVideoMatch.name,
                    tsSec = initialVideoMatch.tsSec,
                    bytes = initialVideoMatch.bytes,
                    durationSec = initialVideoMatch.durationSec.coerceAtLeast(1),
                    locked = initialVideoMatch.locked,
                )
                val eventMs = initialVideoMatch.eventPosMs ?: initialVideoMatch.suggestedPosMs.takeIf { it > 0L }
                val startSec = (eventMs ?: initialVideoMatch.suggestedPosMs) / 1000f
                openVideo(
                    entry = entry,
                    initialSec = startSec,
                    eventSec = eventMs?.let { it / 1000f },
                    source = initialVideoMatch.source,
                    siblings = initialVideoMatch.siblings,
                )
            }
        } else {
            loadPhotos()
        }
    }

    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            photoFetchJob?.cancel()
            downloadJob?.cancel()
        }
    }

    ModalBottomSheet(
        onDismissRequest = {
            photoFetchJob?.cancel()
            downloadJob?.cancel()
            onDismiss()
        },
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
                    val subtitle = when (activeTab) {
                        UsbMediaTab.PHOTOS -> if (photoTransport.isNotBlank()) {
                            stringResource(R.string.usb_browser_count_fmt, photoEntries.size, photoTransport)
                        } else {
                            stringResource(R.string.usb_browser_sub)
                        }
                        UsbMediaTab.VIDEOS -> if (videoLoadedOnce && videoError == null) {
                            stringResource(R.string.usb_browser_videos_count_fmt, videoEntries.size)
                        } else {
                            stringResource(R.string.usb_browser_videos_sub)
                        }
                    }
                    Text(text = subtitle, fontSize = 12.sp, color = Brand.muted)
                }
                val isBusy = if (activeTab == UsbMediaTab.PHOTOS) loadingPhotos else loadingVideos
                val onRefresh = {
                    if (activeTab == UsbMediaTab.PHOTOS) loadPhotos() else loadVideos()
                }
                if (Brand.isStudio) {
                    StudioButton(
                        text = stringResource(R.string.usb_browser_refresh),
                        style = StudioButtonStyle.Tonal,
                        busy = isBusy,
                        onClick = onRefresh,
                    )
                } else {
                    GhostButton(
                        text = stringResource(R.string.usb_browser_refresh),
                        enabled = !isBusy,
                        onClick = onRefresh,
                    )
                }
            }

            // Segmented Media Tab: Photos (BT + ntfy) | Videos (BT only)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                UsbSegmentChip(
                    label = stringResource(R.string.usb_browser_tab_photos),
                    selected = activeTab == UsbMediaTab.PHOTOS,
                    modifier = Modifier.weight(1f),
                    onClick = { activeTab = UsbMediaTab.PHOTOS },
                )
                UsbSegmentChip(
                    label = stringResource(R.string.usb_browser_tab_videos_bt),
                    selected = activeTab == UsbMediaTab.VIDEOS,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        activeTab = UsbMediaTab.VIDEOS
                        if (!videoLoadedOnce && !loadingVideos) loadVideos()
                    },
                )
            }

            val fmt = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }

            if (activeTab == UsbMediaTab.PHOTOS) {
                if (loadingPhotos && photoEntries.isEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Brand.accent)
                        Spacer(Modifier.size(10.dp))
                        Text(stringResource(R.string.usb_browser_loading), fontSize = 13.sp, color = Brand.muted)
                    }
                }

                photoError?.let { msg ->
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

                if (!loadingPhotos && photoLoadedOnce && photoEntries.isEmpty() && photoError == null) {
                    Text(
                        text = stringResource(R.string.usb_browser_no_photos_connected, photoTransport.ifBlank { "USB" }),
                        fontSize = 12.5.sp,
                        color = Brand.muted,
                        modifier = Modifier.padding(vertical = 10.dp),
                    )
                }

                photoEntries.chunked(2).forEach { pair ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { entry ->
                            val busy = fetchingPhotoName == entry.name
                            val shape = RoundedCornerShape(12.dp)
                            val kb = (entry.bytes / 1024L).coerceAtLeast(1L)
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(shape)
                                    .background(Brand.surface2)
                                    .border(0.8.dp, Brand.cardBorder, shape)
                                    .clickable(enabled = fetchingPhotoName == null) {
                                        fetchPhoto(entry, SnapshotView.ALL, SnapshotQuality.STANDARD)
                                    }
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
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            } else {
                // Videos Tab (Bluetooth RFCOMM only)
                if (!btAvailable && !loadingVideos && videoEntries.isEmpty()) {
                    Text(
                        text = stringResource(R.string.usb_browser_videos_bt_only),
                        fontSize = 12.sp,
                        color = Brand.energy,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Brand.energy.copy(alpha = 0.12f))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                } else {
                    if (videoEntries.any { it.locked }) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            UsbSmallChip(
                                label = stringResource(R.string.usb_browser_filter_all, videoEntries.size),
                                selected = !lockedOnly,
                                onClick = { lockedOnly = false },
                            )
                            UsbSmallChip(
                                label = stringResource(R.string.usb_browser_filter_locked, videoEntries.count { it.locked }),
                                selected = lockedOnly,
                                onClick = { lockedOnly = true },
                            )
                        }
                    }

                    if (loadingVideos && videoEntries.isEmpty()) {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 24.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Brand.accent)
                            Spacer(Modifier.size(10.dp))
                            Text(stringResource(R.string.usb_browser_loading_videos), fontSize = 13.sp, color = Brand.muted)
                        }
                    }

                    videoError?.let { msg ->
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

                    val shownVideos = if (lockedOnly) videoEntries.filter { it.locked } else videoEntries
                    if (!loadingVideos && videoLoadedOnce && shownVideos.isEmpty() && videoError == null) {
                        Text(
                            text = stringResource(R.string.usb_browser_no_videos),
                            fontSize = 12.5.sp,
                            color = Brand.muted,
                            modifier = Modifier.padding(vertical = 10.dp),
                        )
                    }

                    shownVideos.forEach { entry ->
                        val shape = RoundedCornerShape(12.dp)
                        val mb = entry.bytes / (1024.0 * 1024.0)
                        val durLabel = formatDuration(entry.durationSec)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(Brand.surface2)
                                .border(
                                    0.8.dp,
                                    if (entry.locked) Brand.energy.copy(alpha = 0.6f) else Brand.cardBorder,
                                    shape,
                                )
                                .clickable { openVideo(entry) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = if (entry.tsSec > 0L) fmt.format(Date(entry.tsSec * 1000L)) else entry.name,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Brand.text,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (entry.locked) {
                                        Text(
                                            text = stringResource(R.string.usb_browser_locked_badge),
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Brand.energy,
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
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(
                                    text = durLabel,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Brand.accent,
                                )
                                Text(
                                    text = String.format(Locale.US, "%.1f MB", mb),
                                    fontSize = 10.5.sp,
                                    color = Brand.faint,
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
        }
    }

    // Photo Preview Dialog (with View + Quality selector)
    val activeEntry = previewPhoto
    val activeBmp = previewPhotoBmp
    val activeBytes = previewPhotoBytes
    if (activeEntry != null && activeBmp != null && activeBytes != null) {
        Dialog(
            onDismissRequest = {
                previewPhoto = null
                previewPhotoBmp = null
                previewPhotoBytes = null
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
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = activeEntry.name,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Brand.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (reloadingPreview) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Brand.accent)
                    }
                }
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
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(
                        SnapshotView.ALL to "All",
                        SnapshotView.FRONT to "Front",
                        SnapshotView.REAR to "Rear",
                        SnapshotView.LEFT to "Left",
                        SnapshotView.RIGHT to "Right",
                    ).forEach { (view, lbl) ->
                        UsbSmallChip(
                            label = lbl,
                            selected = previewPhotoView == view,
                            onClick = {
                                if (!reloadingPreview && previewPhotoView != view) {
                                    fetchPhoto(activeEntry, view, previewPhotoQuality, isReload = true)
                                }
                            },
                        )
                    }
                    UsbSmallChip(
                        label = if (previewPhotoQuality == SnapshotQuality.HIGH) "HD" else "Std",
                        selected = previewPhotoQuality == SnapshotQuality.HIGH,
                        onClick = {
                            if (!reloadingPreview) {
                                val nextQ = if (previewPhotoQuality == SnapshotQuality.HIGH) {
                                    SnapshotQuality.STANDARD
                                } else {
                                    SnapshotQuality.HIGH
                                }
                                fetchPhoto(activeEntry, previewPhotoView, nextQ, isReload = true)
                            }
                        },
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                                previewPhoto = null
                                previewPhotoBmp = null
                                previewPhotoBytes = null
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
                                previewPhoto = null
                                previewPhotoBmp = null
                                previewPhotoBytes = null
                            },
                        )
                    }
                }
            }
        }
    }

    // Video Preview, Keyframe Scrubber & BT Clip/Full Download Dialog
    val vid = activeVideo
    if (vid != null) {
        val maxSec = vid.durationSec.coerceAtLeast(1).toFloat()
        Dialog(
            onDismissRequest = {
                downloadJob?.cancel()
                activeVideo = null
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
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        val displayTitle = vid.name.removePrefix("usb:").substringAfterLast('/')
                        Text(
                            text = displayTitle,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Brand.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val sourceLabel = when (activeVideoSource) {
                            "factory_sentry" -> stringResource(R.string.sentry_event_video_source_factory)
                            "evcam" -> stringResource(R.string.sentry_event_video_source_evcam)
                            else -> null
                        }
                        val metaLine = buildList {
                            sourceLabel?.let { add(it) }
                            add(formatDuration(vid.durationSec))
                            add(String.format(Locale.US, "%.1f MB", vid.bytes / (1024.0 * 1024.0)))
                        }.joinToString(" · ")
                        Text(
                            text = metaLine,
                            fontSize = 11.sp,
                            color = if (activeVideoSource == "factory_sentry") Brand.good else Brand.muted,
                        )
                    }
                    if (loadingThumb) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Brand.accent)
                    }
                }

                if (activeVideoSiblings.isNotEmpty()) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val allClips = remember(vid.name, activeVideoSiblings) {
                            val currentDisp = vid.name.removePrefix("usb:").substringAfterLast('/')
                            val current = CarBtBridgeClient.UsbEventVideoSibling(vid.name, currentDisp, vid.bytes)
                            (listOf(current) + activeVideoSiblings).distinctBy { it.name }
                        }
                        allClips.forEach { sib ->
                            val selected = sib.name == vid.name
                            val chipShape = RoundedCornerShape(8.dp)
                            Box(
                                modifier = Modifier
                                    .clip(chipShape)
                                    .background(if (selected) Brand.tint(Brand.accent) else Brand.surface2)
                                    .border(
                                        width = if (selected) 1.dp else 0.7.dp,
                                        color = if (selected) Brand.accent else Brand.cardBorder,
                                        shape = chipShape,
                                    )
                                    .clickable {
                                        if (!selected) {
                                            openVideo(
                                                entry = vid.copy(name = sib.name, bytes = sib.bytes),
                                                initialSec = videoScrubSec,
                                                eventSec = activeVideoEventSec,
                                                source = activeVideoSource,
                                                siblings = allClips.filterNot { it.name == sib.name },
                                            )
                                        }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = sib.displayName.removeSuffix(".mp4").takeLast(18),
                                    fontSize = 10.5.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (selected) Brand.accent else Brand.muted,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Brand.surface2),
                    contentAlignment = Alignment.Center,
                ) {
                    val bmp = videoThumbBmp
                    if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = vid.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Text(
                            text = if (loadingThumb) stringResource(R.string.usb_browser_fetching_frame)
                            else stringResource(R.string.usb_browser_frame_unavailable),
                            fontSize = 12.sp,
                            color = Brand.muted,
                        )
                    }
                }

                // Scrubber bar with shaded ±clip range preview & colored Sentry Event marker
                val (clipStartMs, clipDurMs) = computeSymmetricClipRangeMs(
                    centerSec = videoScrubSec,
                    halfWindowSec = trimHalfSec,
                    durationSec = vid.durationSec,
                )
                val clipStartSec = (clipStartMs / 1000L).toInt()
                val clipEndSec = ((clipStartMs + clipDurMs) / 1000L).toInt()
                val clipTotalSec = (clipDurMs / 1000L).toInt().coerceAtLeast(1)
                val eventSecMark = activeVideoEventSec
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = formatTimecode(videoScrubSec.roundToInt()),
                                fontSize = 11.5.sp,
                                color = Brand.accent,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "${formatTimecode(clipStartSec)}–${formatTimecode(clipEndSec)}",
                                fontSize = 10.5.sp,
                                color = Brand.muted,
                            )
                        }
                        if (eventSecMark != null) {
                            val evChipShape = RoundedCornerShape(10.dp)
                            Row(
                                modifier = Modifier
                                    .clip(evChipShape)
                                    .background(Brand.crit.copy(alpha = 0.16f))
                                    .border(0.8.dp, Brand.crit.copy(alpha = 0.7f), evChipShape)
                                    .clickable {
                                        videoScrubSec = eventSecMark
                                        fetchVideoFrame(vid, eventSecMark, videoView)
                                    }
                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(Brand.crit),
                                )
                                Text(
                                    text = stringResource(
                                        R.string.usb_browser_event_marker_fmt,
                                        formatTimecode(eventSecMark.roundToInt()),
                                    ),
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Brand.crit,
                                )
                            }
                        }
                        Text(
                            text = formatDuration(vid.durationSec),
                            fontSize = 11.sp,
                            color = Brand.muted,
                        )
                    }
                    val rangeColor = Brand.accent.copy(alpha = 0.30f)
                    val eventColor = Brand.crit
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Slider(
                            value = videoScrubSec.coerceIn(0f, maxSec),
                            onValueChange = { videoScrubSec = it },
                            onValueChangeFinished = { fetchVideoFrame(vid, videoScrubSec, videoView) },
                            valueRange = 0f..maxSec,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Canvas(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(32.dp)
                                .padding(horizontal = 10.dp),
                        ) {
                            val trackW = size.width
                            val cy = size.height / 2f
                            if (trackW > 0f && maxSec > 0f) {
                                // Shaded ±clip range preview around the scrubber
                                val startFrac = (clipStartMs / 1000f / maxSec).coerceIn(0f, 1f)
                                val endFrac = ((clipStartMs + clipDurMs) / 1000f / maxSec).coerceIn(startFrac, 1f)
                                val rx = startFrac * trackW
                                val rw = ((endFrac - startFrac) * trackW).coerceAtLeast(3.dp.toPx())
                                val barH = 12.dp.toPx()
                                drawRoundRect(
                                    color = rangeColor,
                                    topLeft = Offset(rx, cy - barH / 2f),
                                    size = Size(rw, barH),
                                    cornerRadius = CornerRadius(barH / 2f, barH / 2f),
                                )
                                // Colored vertical Event marker + top dot at exact Sentry trigger time
                                if (eventSecMark != null) {
                                    val evFrac = (eventSecMark / maxSec).coerceIn(0f, 1f)
                                    val ex = evFrac * trackW
                                    val tickW = 3.dp.toPx()
                                    val tickH = 22.dp.toPx()
                                    drawRoundRect(
                                        color = eventColor,
                                        topLeft = Offset(ex - tickW / 2f, cy - tickH / 2f),
                                        size = Size(tickW, tickH),
                                        cornerRadius = CornerRadius(tickW / 2f, tickW / 2f),
                                    )
                                    drawCircle(
                                        color = eventColor,
                                        radius = 3.5.dp.toPx(),
                                        center = Offset(ex, cy - tickH / 2f),
                                    )
                                }
                            }
                        }
                    }
                }

                // Camera view + symmetric ±clip trim window selectors (±10s / ±20s / ±30s)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(
                        SnapshotView.ALL to "All",
                        SnapshotView.FRONT to "Front",
                        SnapshotView.REAR to "Rear",
                        SnapshotView.LEFT to "Left",
                        SnapshotView.RIGHT to "Right",
                    ).forEach { (view, lbl) ->
                        UsbSmallChip(
                            label = lbl,
                            selected = videoView == view,
                            onClick = {
                                videoView = view
                                fetchVideoFrame(vid, videoScrubSec, view)
                            },
                        )
                    }
                    listOf(10, 20, 30).forEach { halfSec ->
                        UsbSmallChip(
                            label = "±${halfSec}s",
                            selected = trimHalfSec == halfSec,
                            onClick = { trimHalfSec = halfSec },
                        )
                    }
                }

                // Active chunked BT transfer progress
                downloadLabel?.let { statusText ->
                    val frac = if (downloadTotalBytes > 0L) {
                        (downloadedBytes.toFloat() / downloadTotalBytes.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(statusText, fontSize = 11.5.sp, color = Brand.accent, fontWeight = FontWeight.Medium)
                            if (downloadTotalBytes > 0L) {
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "%.1f / %.1f MB (%d%%)",
                                        downloadedBytes / (1024.0 * 1024.0),
                                        downloadTotalBytes / (1024.0 * 1024.0),
                                        (frac * 100f).roundToInt(),
                                    ),
                                    fontSize = 11.sp,
                                    color = Brand.muted,
                                )
                            }
                        }
                        if (downloadTotalBytes > 0L) {
                            LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth(), color = Brand.accent)
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Brand.accent)
                        }
                    }
                }

                // Saved video Play button
                savedVideoUri?.let { uri ->
                    StudioButton(
                        text = stringResource(R.string.usb_browser_play_video),
                        modifier = Modifier.fillMaxWidth(),
                        style = StudioButtonStyle.Primary,
                        onClick = {
                            val play = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, "video/mp4")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            runCatching { ctx.startActivity(play) }
                        },
                    )
                }

                // Action buttons
                val busyDl = downloadJob?.isActive == true
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StudioButton(
                        text = stringResource(R.string.usb_browser_download_clip_pm_fmt, trimHalfSec, clipTotalSec),
                        modifier = Modifier.weight(1f),
                        style = StudioButtonStyle.Primary,
                        enabled = !busyDl,
                        onClick = { startVideoDownload(vid, fullVideo = false) },
                    )
                    StudioButton(
                        text = stringResource(R.string.usb_browser_download_full),
                        modifier = Modifier.weight(1f),
                        style = StudioButtonStyle.Tonal,
                        enabled = !busyDl,
                        onClick = { startVideoDownload(vid, fullVideo = true) },
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StudioButton(
                        text = stringResource(R.string.usb_browser_save_frame),
                        modifier = Modifier.weight(1f),
                        style = StudioButtonStyle.Tonal,
                        enabled = videoThumbBytes != null,
                        onClick = {
                            val fb = videoThumbBytes ?: return@StudioButton
                            scope.launch {
                                val saved = withContext(Dispatchers.IO) {
                                    val tmp = File(ctx.cacheDir, "usb_vframe_${System.currentTimeMillis()}.jpg")
                                    try {
                                        tmp.writeBytes(fb)
                                        val frameName = vid.name.removeSuffix(".mp4") + "_${videoScrubSec.roundToInt()}s.jpg"
                                        SentryGalleryExporter.exportManualPhoto(ctx, tmp, frameName, vid.tsSec)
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
                        },
                    )
                    StudioButton(
                        text = if (busyDl) stringResource(R.string.usb_browser_cancel) else stringResource(R.string.usb_browser_close),
                        modifier = Modifier.weight(1f),
                        style = if (busyDl) StudioButtonStyle.Danger else StudioButtonStyle.Tonal,
                        onClick = {
                            if (busyDl) {
                                downloadJob?.cancel()
                            } else {
                                activeVideo = null
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun UsbSegmentChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(if (selected) Brand.accent.copy(alpha = 0.18f) else Brand.surface2)
            .border(if (selected) 1.dp else 0.7.dp, if (selected) Brand.accent else Brand.cardBorder, shape)
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) Brand.accent else Brand.muted,
        )
    }
}

@Composable
private fun UsbSmallChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(if (selected) Brand.accent.copy(alpha = 0.18f) else Brand.surface2)
            .border(if (selected) 1.dp else 0.7.dp, if (selected) Brand.accent else Brand.cardBorder, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) Brand.accent else Brand.muted,
        )
    }
}

/**
 * Pure symmetric clip range calculator: returns `(startMs, durationMs)` covering
 * `[centerSec - halfWindowSec, centerSec + halfWindowSec]` clamped to `[0, durationSec]`.
 */
internal fun computeSymmetricClipRangeMs(
    centerSec: Float,
    halfWindowSec: Int,
    durationSec: Int,
): Pair<Long, Long> {
    val durMs = durationSec.coerceAtLeast(1) * 1000L
    val halfMs = halfWindowSec.coerceAtLeast(5) * 1000L
    val centerMs = (centerSec * 1000f).toLong().coerceIn(0L, durMs)
    val startMs = (centerMs - halfMs).coerceAtLeast(0L)
    val endMs = (centerMs + halfMs).coerceAtMost(durMs)
    val clipDurMs = (endMs - startMs).coerceAtLeast(1_000L)
    return startMs to clipDurMs
}

private fun formatTimecode(totalSec: Int): String {
    val clamped = totalSec.coerceAtLeast(0)
    val m = clamped / 60
    val s = clamped % 60
    return String.format(Locale.US, "%d:%02d", m, s)
}

private fun formatDuration(totalSec: Int): String {
    if (totalSec <= 0) return "—"
    val m = totalSec / 60
    val s = totalSec % 60
    return String.format(Locale.US, "%d:%02d", m, s)
}
