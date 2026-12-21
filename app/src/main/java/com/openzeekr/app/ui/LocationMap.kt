package com.openzeekr.app.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.location.Geocoder
import android.net.Uri
import android.text.format.DateUtils
import android.view.MotionEvent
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.FitScreen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.openzeekr.app.Deps
import com.openzeekr.app.R
import com.openzeekr.app.btautosentry.BtAutoSentryLocation
import com.openzeekr.app.carbridge.CarBridgeStore
import com.openzeekr.app.carbridge.MergedTelemetry
import com.openzeekr.app.carbridge.TelemetryMerger
import com.openzeekr.app.energy.FrequentPlacesEngine
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Free, key-less map (MapLibre GL + OpenFreeMap vector tiles). Two uses:
 *  - [CarMap]: centred on the car by default; supports optional interactive pan/zoom, style switching,
 *    recentering, Fit-Both (car + phone), 3D turntable car heading marker, live/last-drive trail,
 *    and projected Trusted Area / Valet geofence circles.
 *  - [ZonePickerMap]: an INTERACTIVE picker - the pin is a fixed centre crosshair and you pan the map under
 *    it to choose a spot, with a live radius circle. Used to add a Sentry exclusion zone anywhere.
 */
private const val OPENFREEMAP_STYLE = "https://tiles.openfreemap.org/styles/liberty"
private const val PREFS_MAP_STYLE = "oz_car_map_style_v1"
private const val KEY_MAP_STYLE = "style_key"

enum class CarMapStyle(val key: String, val styleUrl: String, val labelRes: Int) {
    LIBERTY("liberty", "https://tiles.openfreemap.org/styles/liberty", R.string.location_map_style_liberty),
    BRIGHT("bright", "https://tiles.openfreemap.org/styles/bright", R.string.location_map_style_bright),
    POSITRON("positron", "https://tiles.openfreemap.org/styles/positron", R.string.location_map_style_positron),
    ;

    fun next(): CarMapStyle {
        val list = entries
        return list[(ordinal + 1) % list.size]
    }

    companion object {
        fun fromKey(key: String?): CarMapStyle =
            entries.firstOrNull { it.key == key } ?: LIBERTY
    }
}

fun loadSavedCarMapStyle(context: Context): CarMapStyle {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_MAP_STYLE, Context.MODE_PRIVATE)
    return CarMapStyle.fromKey(prefs.getString(KEY_MAP_STYLE, null))
}

fun saveCarMapStyle(context: Context, style: CarMapStyle) {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_MAP_STYLE, Context.MODE_PRIVATE)
    prefs.edit().putString(KEY_MAP_STYLE, style.key).apply()
}

/** Geographic circle overlay drawn on [CarMap] (either active Valet Geofence or enclosing Trusted Area). */
data class CarMapZoneOverlay(
    val lat: Double,
    val lng: Double,
    val radiusMeters: Double,
    val isValet: Boolean = false,
)

/** One historical stop shown in the Recent Stops ("Where the car has been") drawer. */
data class RecentStopItem(
    val id: Long,
    val label: String,
    val timeLabel: String,
    val distSummary: String,
    val lat: Double,
    val lng: Double,
)

@SuppressLint("ClickableViewAccessibility")
@Composable
fun CarMap(
    lat: Double?,
    lng: Double?,
    modifier: Modifier = Modifier,
    interactive: Boolean = true,
    style: CarMapStyle = CarMapStyle.LIBERTY,
    recenterToken: Int = 0,
    fitBothToken: Int = 0,
    fitTrailToken: Int = 0,
    zoneOverlay: CarMapZoneOverlay? = null,
    carHeadingDeg: Int? = null,
    carMarkerBitmap: ImageBitmap? = null,
    phonePos: Pair<Double, Double>? = null,
    trailPoints: List<Pair<Double, Double>> = emptyList(),
    previewStopPos: Pair<Double, Double>? = null,
) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val mapView = remember {
        MapLibre.getInstance(ctx)
        MapView(ctx).apply { onCreate(null) }
    }
    var mapRef by remember { mutableStateOf<MapLibreMap?>(null) }
    var appliedStyleUrl by remember { mutableStateOf<String?>(null) }
    var lastCenteredPos by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var lastRecenterToken by remember { mutableIntStateOf(recenterToken) }
    var lastFitBothToken by remember { mutableIntStateOf(fitBothToken) }
    var lastFitTrailToken by remember { mutableIntStateOf(-1) }
    var lastPreviewPos by remember { mutableStateOf<Pair<Double, Double>?>(null) }

    var pinScreenPx by remember { mutableStateOf<Offset?>(null) }
    var phoneScreenPx by remember { mutableStateOf<Offset?>(null) }
    var previewScreenPx by remember { mutableStateOf<Offset?>(null) }
    var overlayCenterPx by remember { mutableStateOf<Offset?>(null) }
    var overlayRadiusPx by remember { mutableStateOf(0f) }
    var trailScreenPx by remember { mutableStateOf<List<Offset>>(emptyList()) }

    val latestLat = remember { mutableStateOf(lat) }
    val latestLng = remember { mutableStateOf(lng) }
    val latestOverlay = remember { mutableStateOf(zoneOverlay) }
    val latestPhone = remember { mutableStateOf(phonePos) }
    val latestTrail = remember { mutableStateOf(trailPoints) }
    val latestPreview = remember { mutableStateOf(previewStopPos) }
    latestLat.value = lat
    latestLng.value = lng
    latestOverlay.value = zoneOverlay
    latestPhone.value = phonePos
    latestTrail.value = trailPoints
    latestPreview.value = previewStopPos

    fun updateProjection(map: MapLibreMap) {
        val la = latestLat.value
        val lo = latestLng.value
        pinScreenPx = if (la != null && lo != null) {
            runCatching { map.projection.toScreenLocation(LatLng(la, lo)) }.getOrNull()?.let { Offset(it.x, it.y) }
        } else null

        val pp = latestPhone.value
        phoneScreenPx = if (pp != null) {
            runCatching { map.projection.toScreenLocation(LatLng(pp.first, pp.second)) }.getOrNull()?.let { Offset(it.x, it.y) }
        } else null

        val pv = latestPreview.value
        previewScreenPx = if (pv != null) {
            runCatching { map.projection.toScreenLocation(LatLng(pv.first, pv.second)) }.getOrNull()?.let { Offset(it.x, it.y) }
        } else null

        val ov = latestOverlay.value
        if (ov != null && ov.radiusMeters > 0.0) {
            val pt = runCatching { map.projection.toScreenLocation(LatLng(ov.lat, ov.lng)) }.getOrNull()
            val mpp = runCatching { map.projection.getMetersPerPixelAtLatitude(ov.lat) }.getOrDefault(0.0)
            if (pt != null && mpp > 0.0) {
                overlayCenterPx = Offset(pt.x, pt.y)
                overlayRadiusPx = (ov.radiusMeters / mpp).toFloat().coerceIn(0f, 3000f)
            } else {
                overlayCenterPx = null
                overlayRadiusPx = 0f
            }
        } else {
            overlayCenterPx = null
            overlayRadiusPx = 0f
        }

        val tr = latestTrail.value
        trailScreenPx = if (tr.size >= 2) {
            tr.mapNotNull { (tLat, tLon) ->
                runCatching { map.projection.toScreenLocation(LatLng(tLat, tLon)) }.getOrNull()?.let { Offset(it.x, it.y) }
            }
        } else emptyList()
    }

    fun fitTrailBounds(map: MapLibreMap, points: List<Pair<Double, Double>>, carPos: Pair<Double, Double>?, animate: Boolean) {
        val allPts = if (carPos != null) points + carPos else points
        var minLat = Double.POSITIVE_INFINITY
        var maxLat = Double.NEGATIVE_INFINITY
        var minLon = Double.POSITIVE_INFINITY
        var maxLon = Double.NEGATIVE_INFINITY
        val builder = LatLngBounds.Builder()
        for ((pLat, pLon) in allPts) {
            builder.include(LatLng(pLat, pLon))
            if (pLat < minLat) minLat = pLat
            if (pLat > maxLat) maxLat = pLat
            if (pLon < minLon) minLon = pLon
            if (pLon > maxLon) maxLon = pLon
        }
        val spanM = FrequentPlacesEngine.distanceMeters(minLat, minLon, maxLat, maxLon)
        if (spanM < 35.0) {
            val c = carPos ?: points.last()
            val target = CameraUpdateFactory.newLatLngZoom(LatLng(c.first, c.second), 16.0)
            if (animate) map.animateCamera(target, 350) else map.moveCamera(target)
        } else {
            val padPx = with(density) { 52.dp.roundToPx() }
            val padRightPx = with(density) { 86.dp.roundToPx() }
            runCatching {
                val update = CameraUpdateFactory.newLatLngBounds(builder.build(), padPx, padPx, padRightPx, padPx)
                if (animate) map.animateCamera(update, 420) else map.moveCamera(update)
            }
        }
    }

    DisposableEffect(Unit) {
        mapView.onStart(); mapView.onResume()
        onDispose { mapView.onPause(); mapView.onStop(); mapView.onDestroy() }
    }

    LaunchedEffect(interactive) {
        mapView.setOnTouchListener { v, ev ->
            if (interactive) {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> v.parent?.requestDisallowInterceptTouchEvent(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            false
        }
        mapRef?.uiSettings?.setAllGesturesEnabled(interactive)
    }

    LaunchedEffect(style.styleUrl, mapRef) {
        val map = mapRef ?: return@LaunchedEffect
        if (appliedStyleUrl != style.styleUrl) {
            appliedStyleUrl = style.styleUrl
            map.setStyle(style.styleUrl)
        }
    }

    LaunchedEffect(lat, lng, interactive, recenterToken, fitBothToken, fitTrailToken, zoneOverlay, phonePos, trailPoints, previewStopPos, mapRef) {
        val map = mapRef ?: return@LaunchedEffect
        val pos = if (lat != null && lng != null) lat to lng else null
        val forceRecenter = recenterToken != lastRecenterToken
        if (forceRecenter) lastRecenterToken = recenterToken
        val forceFitBoth = fitBothToken != lastFitBothToken
        if (forceFitBoth) lastFitBothToken = fitBothToken
        val forceFitTrail = fitTrailToken > 0 && fitTrailToken != lastFitTrailToken && trailPoints.size >= 2
        if (forceFitTrail) lastFitTrailToken = fitTrailToken

        if (previewStopPos != null && previewStopPos != lastPreviewPos) {
            lastPreviewPos = previewStopPos
            map.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(previewStopPos.first, previewStopPos.second), 15.8), 350)
        } else if (previewStopPos == null && lastPreviewPos != null) {
            lastPreviewPos = null
            if (pos != null) {
                map.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(pos.first, pos.second), 15.6), 350)
            }
        } else if (forceFitBoth && pos != null && phonePos != null) {
            val d = FrequentPlacesEngine.distanceMeters(pos.first, pos.second, phonePos.first, phonePos.second)
            if (d < 35.0) {
                map.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(pos.first, pos.second), 17.0), 350)
            } else {
                val bounds = LatLngBounds.Builder()
                    .include(LatLng(pos.first, pos.second))
                    .include(LatLng(phonePos.first, phonePos.second))
                    .build()
                val padPx = with(density) { 56.dp.roundToPx() }
                runCatching { map.animateCamera(CameraUpdateFactory.newLatLngBounds(bounds, padPx), 400) }
            }
        } else if (forceFitTrail && previewStopPos == null) {
            fitTrailBounds(map, trailPoints, pos, animate = lastCenteredPos != null)
            if (pos != null) lastCenteredPos = pos
        } else if (pos != null && previewStopPos == null && (!interactive || lastCenteredPos == null || forceRecenter)) {
            val target = CameraUpdateFactory.newLatLngZoom(LatLng(pos.first, pos.second), 15.6)
            if (forceRecenter && lastCenteredPos != null) {
                map.animateCamera(target, 350)
            } else {
                map.moveCamera(target)
            }
            lastCenteredPos = pos
        }
        updateProjection(map)
    }

    Box(modifier) {
        AndroidView(factory = { mapView }, modifier = Modifier.matchParentSize()) { mv ->
            mv.getMapAsync { map ->
                if (mapRef !== map) {
                    mapRef = map
                    map.uiSettings.setAllGesturesEnabled(interactive)
                    appliedStyleUrl = style.styleUrl
                    map.setStyle(style.styleUrl)
                    map.addOnCameraMoveListener { updateProjection(map) }
                    map.addOnCameraIdleListener { updateProjection(map) }
                    val curLat = latestLat.value
                    val curLng = latestLng.value
                    val curPos = if (curLat != null && curLng != null) curLat to curLng else null
                    val curTrail = latestTrail.value
                    if (fitTrailToken > 0 && curTrail.size >= 2) {
                        fitTrailBounds(map, curTrail, curPos, animate = false)
                        lastFitTrailToken = fitTrailToken
                        if (curPos != null) lastCenteredPos = curPos
                    } else if (curPos != null) {
                        map.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(curPos.first, curPos.second), 15.6))
                        lastCenteredPos = curPos
                    }
                    updateProjection(map)
                }
            }
        }

        // Overlay canvas: Trusted Area / Valet circle, live/last-drive trail, phone blue dot, directional cone
        val ovCenter = overlayCenterPx
        val ovRad = overlayRadiusPx
        val trailPts = trailScreenPx
        val phonePt = phoneScreenPx
        val carPt = pinScreenPx
        val circleColor = if (zoneOverlay?.isValet == true) Brand.energy else Brand.good
        val trailColor = Brand.accent
        val startDotColor = Brand.good
        val phoneBlue = Color(0xFF2F80ED)

        Canvas(Modifier.matchParentSize()) {
            // 1) Geofence / Trusted Area circle
            if (zoneOverlay != null && ovCenter != null && ovRad > 4f) {
                drawCircle(color = circleColor.copy(alpha = 0.14f), radius = ovRad, center = ovCenter)
                drawCircle(color = circleColor.copy(alpha = 0.72f), radius = ovRad, center = ovCenter, style = Stroke(width = 2.dp.toPx()))
            }

            // 2) Live driving breadcrumb or Last Drive polyline
            if (trailPts.size >= 2) {
                val path = Path().apply {
                    moveTo(trailPts.first().x, trailPts.first().y)
                    for (i in 1 until trailPts.size) {
                        lineTo(trailPts[i].x, trailPts[i].y)
                    }
                }
                drawPath(
                    path = path,
                    color = Color.Black.copy(alpha = 0.25f),
                    style = Stroke(width = 5.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
                drawPath(
                    path = path,
                    color = trailColor,
                    style = Stroke(width = 3.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
                drawCircle(color = Color.White, radius = 6.dp.toPx(), center = trailPts.first())
                drawCircle(color = startDotColor, radius = 4.dp.toPx(), center = trailPts.first())
            }

            // 3) Phone "You are here" blue dot
            if (phonePt != null) {
                drawCircle(color = phoneBlue.copy(alpha = 0.20f), radius = 15.dp.toPx(), center = phonePt)
                drawCircle(color = Color.White, radius = 7.5.dp.toPx(), center = phonePt)
                drawCircle(color = phoneBlue, radius = 5.dp.toPx(), center = phonePt)
            }

            // 4) Car directional heading cone underneath car marker (when heading is known)
            val heading = carHeadingDeg
            if (carPt != null && heading != null && heading in 0..360) {
                rotate(degrees = heading.toFloat(), pivot = carPt) {
                    val cone = Path().apply {
                        moveTo(carPt.x, carPt.y - 34.dp.toPx())
                        lineTo(carPt.x - 13.dp.toPx(), carPt.y - 6.dp.toPx())
                        lineTo(carPt.x + 13.dp.toPx(), carPt.y - 6.dp.toPx())
                        close()
                    }
                    drawPath(cone, color = trailColor.copy(alpha = 0.30f))
                }
            }
        }

        // 5) Car Marker: tinted 3D Zeekr sprite (from Hero3d) OR crisp directional car badge fallback
        if (lat != null && lng != null) {
            val projected = pinScreenPx
            if (carMarkerBitmap != null) {
                val markerW = 68.dp
                val markerH = 44.dp
                val wPx = with(density) { markerW.toPx() }
                val hPx = with(density) { markerH.toPx() }
                val mod = if (projected != null) {
                    Modifier.offset {
                        IntOffset(
                            x = (projected.x - wPx / 2f).roundToInt(),
                            y = (projected.y - hPx / 2f).roundToInt(),
                        )
                    }
                } else {
                    Modifier.align(Alignment.Center)
                }
                Image(
                    bitmap = carMarkerBitmap,
                    contentDescription = stringResource(R.string.map_cd_car_location),
                    contentScale = ContentScale.Fit,
                    modifier = mod.size(markerW, markerH),
                )
            } else {
                val badgeSize = 36.dp
                val badgePx = with(density) { badgeSize.toPx() }
                val mod = if (projected != null) {
                    Modifier.offset {
                        IntOffset(
                            x = (projected.x - badgePx / 2f).roundToInt(),
                            y = (projected.y - badgePx / 2f).roundToInt(),
                        )
                    }
                } else {
                    Modifier.align(Alignment.Center)
                }
                Box(
                    modifier = mod
                        .size(badgeSize)
                        .clip(CircleShape)
                        .background(Brand.accent)
                        .border(2.dp, Color.White, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.DirectionsCar,
                        contentDescription = stringResource(R.string.map_cd_car_location),
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }

        // 6) Previewed Recent Stop pin (amber)
        if (previewStopPos != null) {
            val pvPt = previewScreenPx
            val pinSize = 36.dp
            val pinPx = with(density) { pinSize.toPx() }
            if (pvPt != null) {
                Icon(
                    imageVector = Icons.Filled.LocationOn,
                    contentDescription = null,
                    tint = Brand.energy,
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                x = (pvPt.x - pinPx / 2f).roundToInt(),
                                y = (pvPt.y - pinPx).roundToInt(),
                            )
                        }
                        .size(pinSize),
                )
            }
        }
    }
}

/**
 * Floating map controls overlaid in the top-right corner of [CarMap]:
 * Recenter on car, Fit Both (you + car), Last Drive trail toggle, and style switcher.
 */
@Composable
internal fun CarMapOverlayControls(
    style: CarMapStyle,
    hasPosition: Boolean,
    hasPhonePosition: Boolean = false,
    showingLastDrive: Boolean = false,
    loadingLastDrive: Boolean = false,
    onRecenter: () -> Unit,
    onFitBoth: (() -> Unit)? = null,
    onToggleLastDrive: (() -> Unit)? = null,
    onCycleStyle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(10.dp),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        if (hasPosition) {
            MapControlCircleButton(
                icon = Icons.Filled.MyLocation,
                contentDescription = stringResource(R.string.location_map_recenter_cd),
                tint = Brand.text,
                onClick = onRecenter,
            )
        }
        if (hasPosition && hasPhonePosition && onFitBoth != null) {
            MapControlCircleButton(
                icon = Icons.Filled.FitScreen,
                contentDescription = stringResource(R.string.location_map_fit_both_cd),
                tint = Color(0xFF2F80ED),
                onClick = onFitBoth,
            )
        }
        if (onToggleLastDrive != null) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(18.dp))
                    .background(Brand.surface.copy(alpha = 0.92f))
                    .border(
                        width = if (showingLastDrive) 1.2.dp else 0.8.dp,
                        color = if (showingLastDrive) Brand.accent else Brand.cardBorder,
                        shape = RoundedCornerShape(18.dp),
                    )
                    .clickable(enabled = !loadingLastDrive, onClick = onToggleLastDrive)
                    .padding(horizontal = 9.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (loadingLastDrive) {
                    CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.6.dp, color = Brand.accent)
                } else {
                    Icon(
                        imageVector = Icons.Filled.Timeline,
                        contentDescription = stringResource(R.string.location_map_last_drive_btn),
                        tint = if (showingLastDrive) Brand.accent else Brand.text,
                        modifier = Modifier.size(14.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.location_map_last_drive_btn),
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (showingLastDrive) Brand.accent else Brand.text,
                )
            }
        }
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(18.dp))
                .background(Brand.surface.copy(alpha = 0.90f))
                .border(0.8.dp, Brand.cardBorder, RoundedCornerShape(18.dp))
                .clickable(onClick = onCycleStyle)
                .padding(horizontal = 9.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Layers,
                contentDescription = stringResource(R.string.location_map_style_cd),
                tint = Brand.text,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = stringResource(style.labelRes),
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = Brand.text,
            )
        }
    }
}

@Composable
private fun MapControlCircleButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    tint: Color,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(if (highlighted) Brand.accent.copy(alpha = 0.18f) else Brand.surface.copy(alpha = 0.90f))
            .border(
                width = if (highlighted) 1.dp else 0.8.dp,
                color = if (highlighted) Brand.accent else Brand.cardBorder,
                shape = CircleShape,
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = contentDescription, tint = tint, modifier = Modifier.size(18.dp))
    }
}

/**
 * Interactive zone picker. The crosshair is FIXED at the centre; you pan the map under it to position it.
 * [onCenterChange] reports the LatLng under the crosshair as you move, and a circle shows [radiusMeters]
 * (sized from the map's metres-per-pixel at the current latitude/zoom, so it stays geographically honest).
 */
@Composable
fun ZonePickerMap(
    initialLat: Double?,
    initialLng: Double?,
    radiusMeters: Double,
    onCenterChange: (lat: Double, lng: Double) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val mapView = remember {
        MapLibre.getInstance(ctx)
        MapView(ctx).apply { onCreate(null) }
    }
    val inited = remember { booleanArrayOf(false) }
    var metersPerPixel by remember { mutableStateOf(0.0) }
    DisposableEffect(Unit) {
        mapView.onStart(); mapView.onResume()
        onDispose { mapView.onPause(); mapView.onStop(); mapView.onDestroy() }
    }
    Box(modifier) {
        AndroidView(factory = { mapView }, modifier = Modifier.matchParentSize()) { mv ->
            mv.getMapAsync { map ->
                if (inited[0]) return@getMapAsync
                inited[0] = true
                map.uiSettings.setAllGesturesEnabled(true)
                map.setStyle(OPENFREEMAP_STYLE)
                val hasStart = initialLat != null && initialLng != null
                map.moveCamera(
                    CameraUpdateFactory.newLatLngZoom(
                        LatLng(initialLat ?: 0.0, initialLng ?: 0.0), if (hasStart) 16.0 else 2.0,
                    ),
                )
                map.addOnCameraIdleListener {
                    val c = map.cameraPosition.target ?: return@addOnCameraIdleListener
                    metersPerPixel = runCatching { map.projection.getMetersPerPixelAtLatitude(c.latitude) }.getOrDefault(0.0)
                    onCenterChange(c.latitude, c.longitude)
                }
            }
        }
        // Radius circle around the centre (behind the crosshair).
        val px = if (metersPerPixel > 0.0) (radiusMeters / metersPerPixel).toFloat() else 0f
        if (px > 1f) Canvas(Modifier.matchParentSize()) {
            drawCircle(color = Brand.accent.copy(alpha = 0.12f), radius = px, center = center)
            drawCircle(color = Brand.accent, radius = px, center = center, style = Stroke(width = 2.dp.toPx()))
        }
        // Fixed centre crosshair = the chosen location.
        Icon(
            Icons.Filled.LocationOn, contentDescription = stringResource(R.string.map_cd_zone_centre),
            tint = Brand.accent,
            modifier = Modifier.align(Alignment.Center).size(38.dp).offset(y = (-19).dp),
        )
    }
}

/**
 * Hand off turn-by-turn navigation to the phone's nav app (free): Google Maps
 * navigation intent first, plain geo: fallback otherwise.
 */
fun navigateToCar(context: Context, lat: Double, lng: Double, label: String = context.getString(R.string.map_my_zeekr)) {
    val nav = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$lat,$lng"))
        .setPackage("com.google.android.apps.maps")
    val geo = Intent(Intent.ACTION_VIEW, Uri.parse("geo:$lat,$lng?q=$lat,$lng(${Uri.encode(label)})"))
    runCatching { context.startActivity(nav) }
        .recoverCatching { context.startActivity(geo) }
}

/** Opens the car's pin directly in Google Maps (view/satellite/street view) without forcing navigation. */
fun openCarInGoogleMaps(context: Context, lat: Double, lng: Double, label: String = context.getString(R.string.map_my_zeekr)) {
    val geoUri = Uri.parse("geo:$lat,$lng?q=$lat,$lng(${Uri.encode(label)})")
    val gmaps = Intent(Intent.ACTION_VIEW, geoUri).setPackage("com.google.android.apps.maps")
    val genericGeo = Intent(Intent.ACTION_VIEW, geoUri)
    val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://maps.google.com/?q=$lat,$lng"))
    runCatching { context.startActivity(gmaps) }
        .recoverCatching { context.startActivity(genericGeo) }
        .recoverCatching { context.startActivity(web) }
}

/** Opens the Android Share sheet with the car's address (when resolved) and clickable Google Maps pin URL. */
fun shareCarLocation(context: Context, lat: Double, lng: Double, address: String? = null) {
    val latStr = String.format(Locale.US, "%.5f", lat)
    val lngStr = String.format(Locale.US, "%.5f", lng)
    val label = address?.takeIf { it.isNotBlank() } ?: "$latStr, $lngStr"
    val body = context.getString(R.string.location_share_body_fmt, label, latStr, lngStr)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, body)
    }
    runCatching {
        context.startActivity(Intent.createChooser(send, context.getString(R.string.location_share_chooser)))
    }
}

/** Copies `"lat, lng"` to the system clipboard. */
fun copyCarCoordinates(context: Context, lat: Double, lng: Double) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val text = String.format(Locale.US, "%.5f, %.5f", lat, lng)
    cm.setPrimaryClip(ClipData.newPlainText("Car coordinates", text))
}

/** Formats straight-line distance from phone to car (`180 m away` / `4.3 km away`). */
fun formatDistanceFromYou(context: Context, meters: Double): String {
    if (!meters.isFinite() || meters < 0.0) return ""
    return if (meters < 1000.0) {
        context.getString(R.string.location_distance_m_fmt, meters.roundToInt().coerceAtLeast(1))
    } else {
        context.getString(R.string.location_distance_km_fmt, meters / 1000.0)
    }
}

/** Compact duration string for parked time (`12m`, `2h 14m`, `1d 3h`). */
internal fun formatCompactParkedDuration(durationMs: Long): String? {
    if (durationMs < 60_000L) return null
    val totalMin = durationMs / 60_000L
    val days = totalMin / (24L * 60L)
    val hours = (totalMin % (24L * 60L)) / 60L
    val mins = totalMin % 60L
    return when {
        days > 0L -> if (hours > 0L) "${days}d ${hours}h" else "${days}d"
        hours > 0L -> if (mins > 0L) "${hours}h ${mins}m" else "${hours}h"
        else -> "${mins}m"
    }
}

/** Where the car last reported itself plus its compass heading and merged telemetry context. */
internal class CarLocation(
    val pos: Pair<Double, Double>?,
    val updatedAt: Long?,
    val headingDeg: Int? = null,
    val merged: MergedTelemetry? = null,
)

/**
 * The car's position & heading from live merged telemetry (Car Live GPS + Zeekr Cloud GPS), for both looks.
 * Follows the car as it moves (no tab switch needed) and asks for a fresh status once when opened.
 */
@Composable
internal fun rememberCarLocation(deps: Deps): CarLocation {
    val ctx = LocalContext.current
    val status by deps.vehicleState.state.collectAsState()
    val ctrl by deps.vehicleState.controlState.collectAsState()
    val ctrlTsMs by deps.vehicleState.controlStateUpdatedAtMs.collectAsState()
    val liveCar by remember(ctx) { CarBridgeStore.get(ctx).liveStatus }.collectAsState()
    LaunchedEffect(Unit) { runCatching { deps.vehicleState.refresh() } }   // seed promptly on open

    val merged = remember(status, liveCar, ctrl, ctrlTsMs) {
        TelemetryMerger.merge(
            car = liveCar,
            cloud = status,
            cloudControlState = ctrl,
            cloudControlStateTsMs = ctrlTsMs,
        )
    }
    val mergedGps = merged.gps
    val cloudPos = status?.basicVehicleStatus?.position
    val cLat = cloudPos?.latitude
    val cLon = cloudPos?.longitude
    val pos: Pair<Double, Double>? = when {
        mergedGps != null && FrequentPlacesEngine.isValidCoord(mergedGps.value.first, mergedGps.value.second) ->
            mergedGps.value
        cLat != null && cLon != null && FrequentPlacesEngine.isValidCoord(cLat, cLon) ->
            cLat to cLon
        else -> null
    }
    val updatedAt = when {
        mergedGps != null && mergedGps.timestampMs > 0L -> mergedGps.timestampMs
        else -> status?.updateTime
    }
    val heading = cloudPos?.direction?.takeIf { it in 0..360 }
    return CarLocation(pos = pos, updatedAt = updatedAt, headingDeg = heading, merged = merged)
}

/**
 * Phone's last-known / live WGS-84 coordinates (only when location permission is already granted;
 * never prompts for permission). Used for both "You are here" blue dot and walking bearing/distance.
 */
@Composable
internal fun rememberPhoneLocation(refreshToken: Int): Pair<Double, Double>? {
    val ctx = LocalContext.current
    var phonePos by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    LaunchedEffect(refreshToken) {
        val loc = withContext(Dispatchers.IO) {
            runCatching { BtAutoSentryLocation.phoneLocation(ctx) }.getOrNull()
        }
        phonePos = if (loc != null && FrequentPlacesEngine.isValidCoord(loc.latitude, loc.longitude)) {
            loc.latitude to loc.longitude
        } else null
    }
    return phonePos
}

/** Reverse-geocode cache (rounded lat,lon -> address line), kept for the life of the process. */
private val carAddressCache = ConcurrentHashMap<String, String>()

/**
 * The street address of [pos] from the phone's own geocoder, or null while it resolves, when the phone has no
 * geocoder, or when it finds nothing. Used by the Studio Location page, which falls back to the coordinates.
 */
@Composable
internal fun rememberCarAddress(pos: Pair<Double, Double>?): String? {
    if (pos == null) return null
    val ctx = LocalContext.current
    val key = "%.4f,%.4f".format(Locale.US, pos.first, pos.second)
    var label by remember(key) { mutableStateOf(carAddressCache[key]) }
    LaunchedEffect(key) {
        if (label != null || !Geocoder.isPresent()) return@LaunchedEffect
        val resolved = withContext(Dispatchers.IO) {
            runCatching {
                @Suppress("DEPRECATION")
                Geocoder(ctx, Locale.getDefault()).getFromLocation(pos.first, pos.second, 1)?.firstOrNull()?.let { a ->
                    // The first address line is already written the local way (street and number order, city).
                    // Drop a trailing country: the owner knows which country the car is in.
                    val line = a.getAddressLine(0)?.trim()
                    val country = a.countryName
                    val short = if (line != null && country != null) line.removeSuffix(country).trimEnd(' ', ',') else line
                    short?.takeIf { it.isNotBlank() } ?: a.thoroughfare ?: a.locality
                }
            }.getOrNull()
        }
        if (resolved != null) {
            carAddressCache[key] = resolved
            label = resolved
        }
    }
    return label
}

/** When the car's status was taken, the way the phone writes times: the time alone today, date and time otherwise. */
internal fun formatLocationTime(context: Context, epochMs: Long): String {
    val flags = if (DateUtils.isToday(epochMs)) DateUtils.FORMAT_SHOW_TIME
    else DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH
    return DateUtils.formatDateTime(context, epochMs, flags)
}

/** Shared Parking Spot Memo drawer (level/pillar note + auto 4-camera BT surround photo + phone camera). */
@Composable
internal fun ParkingSpotMemoDrawer(
    memo: ParkingSpotMemo,
    fetching4Cam: Boolean,
    onSaveNote: (String) -> Unit,
    onFetch4CamPhoto: () -> Unit,
    onTakePhonePhoto: () -> Unit,
    onClear: () -> Unit,
) {
    var noteDraft by remember(memo.note) { mutableStateOf(memo.note) }
    var expandPhoto by remember { mutableStateOf(false) }

    var photoBitmap by remember(memo.photoPath, memo.photoVersion) { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(memo.photoPath, memo.photoVersion) {
        photoBitmap = if (memo.hasPhoto) {
            withContext(Dispatchers.Default) {
                decodeDownsampledImageBitmap(memo.photoPath, maxDimPx = 1024)
            }
        } else {
            null
        }
    }

    val summary = when {
        memo.hasNote -> memo.note
        memo.hasPhoto -> stringResource(R.string.location_memo_summary_photo_only)
        else -> stringResource(R.string.location_memo_summary_empty)
    }

    PersistentCollapsibleDrawer(
        storageKey = UiCollapseStore.KEY_LOC_SPOT_MEMO,
        title = stringResource(R.string.location_memo_title),
        summary = summary,
        defaultExpanded = !memo.isEmpty,
        summaryColor = if (!memo.isEmpty) Brand.accent else Brand.muted,
    ) {
        if (memo.hasPhoto) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(170.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Brand.surface2)
                    .clickable { expandPhoto = true },
                contentAlignment = Alignment.Center,
            ) {
                if (photoBitmap != null) {
                    Image(
                        bitmap = photoBitmap!!,
                        contentDescription = stringResource(R.string.location_memo_title),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.matchParentSize(),
                    )
                }
                val srcLabel = when (memo.photoSource) {
                    "car_4cam_bt" -> stringResource(R.string.location_memo_photo_src_bt)
                    "car_4cam_ntfy" -> stringResource(R.string.location_memo_photo_src_ntfy)
                    "phone_camera" -> stringResource(R.string.location_memo_photo_src_phone)
                    else -> stringResource(R.string.location_memo_tap_expand)
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.Black.copy(alpha = 0.65f))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(srcLabel, fontSize = 10.5.sp, color = Color.White, fontWeight = FontWeight.Medium)
                }
            }
        }

        val fetchParkBtnLabel = stringResource(
            if (memo.hasPhoto) R.string.location_memo_btn_4cam_refresh else R.string.location_memo_btn_4cam,
        )

        if (Brand.isStudio) {
            StudioTextField(
                value = noteDraft,
                onValueChange = { noteDraft = it.take(120) },
                label = stringResource(R.string.location_memo_note_hint),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StudioButton(
                    text = stringResource(R.string.car_logs_save_btn),
                    modifier = Modifier.weight(1f),
                    enabled = noteDraft.trim() != memo.note && noteDraft.isNotBlank(),
                    onClick = { onSaveNote(noteDraft) },
                )
                if (!memo.isEmpty) {
                    StudioButton(
                        text = stringResource(R.string.location_memo_btn_clear),
                        modifier = Modifier.weight(1f),
                        style = StudioButtonStyle.Outline,
                        onClick = {
                            noteDraft = ""
                            onClear()
                        },
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StudioButton(
                    text = fetchParkBtnLabel,
                    modifier = Modifier.weight(1f),
                    style = StudioButtonStyle.Tonal,
                    icon = Icons.Filled.PhotoCamera,
                    enabled = !fetching4Cam,
                    busy = fetching4Cam,
                    onClick = onFetch4CamPhoto,
                )
                StudioButton(
                    text = stringResource(R.string.location_memo_btn_phone_cam),
                    modifier = Modifier.weight(1f),
                    style = StudioButtonStyle.Outline,
                    icon = Icons.Filled.CameraAlt,
                    onClick = onTakePhonePhoto,
                )
            }
        } else {
            OutlinedTextField(
                value = noteDraft,
                onValueChange = { noteDraft = it.take(120) },
                label = { Text(stringResource(R.string.location_memo_note_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GhostButton(stringResource(R.string.car_logs_save_btn), Modifier.weight(1f), tint = Brand.accent, enabled = noteDraft.isNotBlank()) {
                    onSaveNote(noteDraft)
                }
                GhostButton(fetchParkBtnLabel, Modifier.weight(1f), enabled = !fetching4Cam) {
                    onFetch4CamPhoto()
                }
                GhostButton(stringResource(R.string.location_memo_btn_phone_cam), Modifier.weight(1f)) {
                    onTakePhonePhoto()
                }
            }
            if (!memo.isEmpty) {
                GhostButton(stringResource(R.string.location_memo_btn_clear), Modifier.fillMaxWidth(), tint = Brand.muted) {
                    noteDraft = ""
                    onClear()
                }
            }
        }
    }

    if (expandPhoto && memo.hasPhoto) {
        ParkSpotPhotoViewerDialog(
            memo = memo,
            refreshing = fetching4Cam,
            onDismiss = { expandPhoto = false },
            onRefresh = onFetch4CamPhoto,
        )
    }
}

/** Shared collapsible "Recent stops" list built from synced trip endpoints. */
@Composable
internal fun RecentStopsDrawer(
    stops: List<RecentStopItem>,
    previewedStopId: Long?,
    onPreviewStop: (RecentStopItem) -> Unit,
    onOpenStopInMaps: (RecentStopItem) -> Unit,
) {
    if (stops.isEmpty()) return
    PersistentCollapsibleDrawer(
        storageKey = UiCollapseStore.KEY_LOC_RECENT_STOPS,
        title = stringResource(R.string.location_recent_stops_title),
        summary = stringResource(R.string.location_recent_stops_summary_fmt, stops.size),
        defaultExpanded = false,
        summaryColor = Brand.muted,
    ) {
        stops.forEach { stop ->
            val selected = previewedStopId == stop.id
            val shape = RoundedCornerShape(10.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(if (selected) Brand.energy.copy(alpha = 0.14f) else Brand.surface2)
                    .border(
                        width = if (selected) 1.dp else 0.7.dp,
                        color = if (selected) Brand.energy else Brand.cardBorder,
                        shape = shape,
                    )
                    .clickable { onPreviewStop(stop) }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.History,
                    contentDescription = null,
                    tint = if (selected) Brand.energy else Brand.muted,
                    modifier = Modifier.size(16.dp),
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stop.label,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Brand.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${stop.timeLabel} · ${stop.distSummary}",
                        fontSize = 11.sp,
                        color = Brand.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(Brand.surface)
                        .clickable { onOpenStopInMaps(stop) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.OpenInNew,
                        contentDescription = stringResource(R.string.map_open_in_google_maps),
                        tint = Brand.accent,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        }
    }
}

/** Classic look "Where's my car" card — shares the same rich location state & actions as Studio. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CarLocationSection(
    deps: Deps,
    modifier: Modifier = Modifier,
    snackbar: (String) -> Unit = {},
    onOpenRangeEstimator: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val locState = rememberResolvedLocationContext(deps, snackbar, onOpenRangeEstimator)
    var mapStyle by remember { mutableStateOf(loadSavedCarMapStyle(ctx)) }
    var recenterToken by remember { mutableIntStateOf(0) }
    var fitBothToken by remember { mutableIntStateOf(0) }

    CockpitCard(modifier) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f)) {
                SectionHeader(stringResource(R.string.map_wheres_my_car))
                locState.updated?.let {
                    Text(stringResource(R.string.location_updated_fmt, it), fontSize = 11.sp, color = Brand.muted)
                }
            }
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(Brand.surface2)
                    .clickable(enabled = !locState.refreshing, onClick = locState.onRefresh),
                contentAlignment = Alignment.Center,
            ) {
                if (locState.refreshing) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 1.8.dp, color = Brand.accent)
                } else {
                    Icon(Icons.Filled.Refresh, stringResource(R.string.location_refresh_cd), tint = Brand.accent, modifier = Modifier.size(18.dp))
                }
            }
        }

        // Live status chips (Driving/Parked, Zone, Weather, Lock, Sentry, Valet, Distance/Bearing)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            locState.drivingStatus?.let {
                LocationMiniChip(it, if (locState.drivingStatusActive) Brand.accent else Brand.muted)
            }
            locState.zoneLabel?.let {
                LocationMiniChip(it, if (locState.zoneIsTrusted) Brand.good else Brand.accent)
            }
            locState.weatherLabel?.let {
                LocationMiniChip(it, if (locState.weatherIsRainy) Brand.energy else Brand.muted)
            }
            locState.locked?.let { isLocked ->
                LocationMiniChip(
                    stringResource(if (isLocked) R.string.location_pill_locked else R.string.location_pill_unlocked),
                    if (isLocked) Brand.good else Brand.energy,
                )
            }
            if (locState.sentryArmed) {
                LocationMiniChip(stringResource(R.string.location_pill_sentry), Brand.accent)
            }
            if (locState.valetActive) {
                LocationMiniChip(stringResource(R.string.location_pill_valet), Brand.energy)
            }
            locState.distanceFromYou?.let {
                LocationMiniChip(it, Color(0xFF2F80ED))
            }
        }

        locState.previewStop?.let { pv ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Brand.energy.copy(alpha = 0.14f))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.location_preview_banner_fmt, pv.label),
                    fontSize = 11.5.sp,
                    color = Brand.energy,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    stringResource(R.string.location_preview_back_btn),
                    fontSize = 11.5.sp,
                    color = Brand.accent,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.clickable {
                        locState.onClearPreviewStop()
                        recenterToken++
                    },
                )
            }
        }

        Box(Modifier.fillMaxWidth().height(235.dp).clip(RoundedCornerShape(14.dp))) {
            CarMap(
                lat = locState.lat,
                lng = locState.lng,
                modifier = Modifier.matchParentSize(),
                interactive = true,
                style = mapStyle,
                recenterToken = recenterToken,
                fitBothToken = fitBothToken,
                fitTrailToken = locState.fitTrailToken,
                zoneOverlay = locState.zoneOverlay,
                carHeadingDeg = locState.headingDeg,
                carMarkerBitmap = locState.carMarkerBitmap,
                phonePos = locState.phonePos,
                trailPoints = locState.trailPoints,
                previewStopPos = locState.previewStop?.let { it.lat to it.lng },
            )
            CarMapOverlayControls(
                style = mapStyle,
                hasPosition = locState.lat != null && locState.lng != null,
                hasPhonePosition = locState.phonePos != null,
                showingLastDrive = locState.showingLastDrive,
                loadingLastDrive = locState.loadingLastDrive,
                onRecenter = {
                    locState.onClearPreviewStop()
                    recenterToken++
                },
                onFitBoth = {
                    locState.onClearPreviewStop()
                    fitBothToken++
                },
                onToggleLastDrive = locState.onToggleLastDrive,
                onCycleStyle = {
                    mapStyle = mapStyle.next()
                    saveCarMapStyle(ctx, mapStyle)
                },
                modifier = Modifier.align(Alignment.TopEnd),
            )
        }

        val known = locState.lat != null && locState.lng != null
        if (known) {
            locState.address?.let { addr ->
                Text(addr, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, color = Brand.text)
            }
            LocationDriveOrParkSummaryRow(
                isDriving = locState.drivingStatusActive,
                driveOriginLabel = locState.driveOriginLabel,
                drivingSinceLabel = locState.drivingSinceLabel,
                hasDriveOrigin = locState.hasDriveOrigin,
                parkedSinceLabel = locState.parkedSinceLabel,
                locked = locState.locked,
                onOpenDriveOriginInMaps = locState.onOpenDriveOriginInMaps,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryButton(stringResource(R.string.location_btn_navigate_short), Modifier.weight(1f), tint = Brand.good, onClick = locState.onNavigate)
                GhostButton(stringResource(R.string.location_btn_gmaps_short), Modifier.weight(1f), tint = Brand.accent, onClick = locState.onOpenInMaps)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GhostButton(stringResource(R.string.location_btn_find_car), Modifier.weight(1f), enabled = !locState.findingCar, tint = Brand.energy, onClick = locState.onFindCar)
                GhostButton(stringResource(R.string.location_btn_share), Modifier.weight(1f), onClick = locState.onShareLocation)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (locState.valetActive) Brand.accent.copy(alpha = 0.12f) else Brand.surface2)
                    .clickable { locState.onToggleWatchSpot() }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        stringResource(R.string.location_btn_watch_spot),
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Brand.text,
                    )
                    Text(
                        stringResource(
                            if (locState.valetActive) R.string.location_valet_sub_on else R.string.location_valet_sub_off,
                        ),
                        fontSize = 11.5.sp,
                        color = if (locState.valetActive) Brand.accent else Brand.muted,
                    )
                }
                androidx.compose.material3.Switch(
                    checked = locState.valetActive,
                    onCheckedChange = { locState.onToggleWatchSpot() },
                    colors = brandSwitchColors(Brand.accent),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (locState.canSaveAsTrustedArea) {
                    GhostButton(stringResource(R.string.location_btn_save_zone), Modifier.weight(1f), tint = Brand.good, onClick = locState.onRequestSaveZone)
                }
                if (onOpenRangeEstimator != null) {
                    GhostButton(stringResource(R.string.location_btn_estimate_range), Modifier.weight(1f), tint = Brand.accent, onClick = onOpenRangeEstimator)
                }
            }
        } else {
            GhostButton(stringResource(R.string.map_location_unavailable), Modifier.fillMaxWidth(), enabled = false, tint = Brand.muted) {}
        }

        ParkingSpotMemoDrawer(
            memo = locState.spotMemo,
            fetching4Cam = locState.fetching4CamPhoto,
            onSaveNote = locState.onSaveMemoNote,
            onFetch4CamPhoto = locState.onFetch4CamPhoto,
            onTakePhonePhoto = locState.onTakePhonePhoto,
            onClear = locState.onClearMemo,
        )
        RecentStopsDrawer(
            stops = locState.recentStops,
            previewedStopId = locState.previewStop?.id,
            onPreviewStop = locState.onSelectPreviewStop,
            onOpenStopInMaps = locState.onOpenStopInMaps,
        )
    }

    locState.SaveZoneDialogIfOpen()
}

/**
 * Compact status banner shown below the car's current address:
 * - When driving: "Started drive from X · Driving since ..." with a one-tap Google Maps button for origin X.
 * - When parked: "Parked & locked since ..." (no redundant location since it's already the car's current spot).
 */
@Composable
internal fun LocationDriveOrParkSummaryRow(
    isDriving: Boolean,
    driveOriginLabel: String?,
    drivingSinceLabel: String?,
    hasDriveOrigin: Boolean,
    parkedSinceLabel: String?,
    locked: Boolean?,
    onOpenDriveOriginInMaps: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (isDriving) {
        if (driveOriginLabel == null && drivingSinceLabel == null) return
        val shape = RoundedCornerShape(12.dp)
        Row(
            modifier = modifier
                .fillMaxWidth()
                .clip(shape)
                .background(Brand.surface2)
                .border(0.7.dp, Brand.cardBorder, shape)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(Brand.good)
                    .border(1.5.dp, Color.White, CircleShape),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                if (driveOriginLabel != null) {
                    Text(
                        text = stringResource(R.string.location_started_drive_from_fmt, driveOriginLabel),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Brand.text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (drivingSinceLabel != null) {
                    Text(
                        text = drivingSinceLabel,
                        fontSize = 11.sp,
                        color = Brand.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (hasDriveOrigin) {
                val pillShape = RoundedCornerShape(10.dp)
                Row(
                    modifier = Modifier
                        .clip(pillShape)
                        .background(Brand.accent.copy(alpha = 0.14f))
                        .border(0.7.dp, Brand.accent.copy(alpha = 0.35f), pillShape)
                        .clickable(onClick = onOpenDriveOriginInMaps)
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.location_origin_maps_btn),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Brand.accent,
                    )
                    Icon(
                        imageVector = Icons.Filled.OpenInNew,
                        contentDescription = stringResource(R.string.location_btn_gmaps_short),
                        tint = Brand.accent,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        }
    } else if (parkedSinceLabel != null) {
        val tint = when (locked) {
            true -> Brand.good
            false -> Brand.energy
            null -> Brand.muted
        }
        val icon = when (locked) {
            true -> Icons.Filled.Lock
            false -> Icons.Filled.LockOpen
            null -> Icons.Filled.DirectionsCar
        }
        val shape = RoundedCornerShape(12.dp)
        Row(
            modifier = modifier
                .fillMaxWidth()
                .clip(shape)
                .background(Brand.surface2)
                .border(0.7.dp, Brand.cardBorder, shape)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = parkedSinceLabel,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                color = Brand.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun LocationMiniChip(label: String, tint: Color) {
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(tint.copy(alpha = 0.14f))
            .border(0.7.dp, tint.copy(alpha = 0.35f), shape)
            .padding(horizontal = 9.dp, vertical = 4.dp),
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = tint,
            maxLines = 1,
        )
    }
}
