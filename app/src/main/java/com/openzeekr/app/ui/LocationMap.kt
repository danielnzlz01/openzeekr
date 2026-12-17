package com.openzeekr.app.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.location.Geocoder
import android.net.Uri
import android.text.format.DateUtils
import android.view.MotionEvent
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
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
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Free, key-less map (MapLibre GL + OpenFreeMap vector tiles). Two uses:
 *  - [CarMap]: centred on the car by default; supports optional interactive pan/zoom, style switching,
 *    recentering, and live projected Trusted Area / Valet geofence circles.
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

@SuppressLint("ClickableViewAccessibility")
@Composable
fun CarMap(
    lat: Double?,
    lng: Double?,
    modifier: Modifier = Modifier,
    interactive: Boolean = false,
    style: CarMapStyle = CarMapStyle.LIBERTY,
    recenterToken: Int = 0,
    zoneOverlay: CarMapZoneOverlay? = null,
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

    var pinScreenPx by remember { mutableStateOf<Offset?>(null) }
    var overlayCenterPx by remember { mutableStateOf<Offset?>(null) }
    var overlayRadiusPx by remember { mutableStateOf(0f) }

    val latestLat = remember { mutableStateOf(lat) }
    val latestLng = remember { mutableStateOf(lng) }
    val latestOverlay = remember { mutableStateOf(zoneOverlay) }
    latestLat.value = lat
    latestLng.value = lng
    latestOverlay.value = zoneOverlay

    fun updateProjection(map: MapLibreMap) {
        val la = latestLat.value
        val lo = latestLng.value
        if (la != null && lo != null) {
            val pt = runCatching { map.projection.toScreenLocation(LatLng(la, lo)) }.getOrNull()
            pinScreenPx = pt?.let { Offset(it.x, it.y) }
        } else {
            pinScreenPx = null
        }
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

    LaunchedEffect(lat, lng, interactive, recenterToken, zoneOverlay, mapRef) {
        val map = mapRef ?: return@LaunchedEffect
        val pos = if (lat != null && lng != null) lat to lng else null
        val forceRecenter = recenterToken != lastRecenterToken
        if (forceRecenter) lastRecenterToken = recenterToken
        if (pos != null && (!interactive || lastCenteredPos == null || forceRecenter)) {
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
                    if (lat != null && lng != null) {
                        map.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(lat, lng), 15.6))
                        lastCenteredPos = lat to lng
                    }
                    updateProjection(map)
                }
            }
        }

        // Trusted Area or Valet Guard geofence radius circle projected onto real coordinates
        val ovCenter = overlayCenterPx
        val ovRad = overlayRadiusPx
        if (zoneOverlay != null && ovCenter != null && ovRad > 4f) {
            val circleColor = if (zoneOverlay.isValet) Brand.energy else Brand.good
            Canvas(Modifier.matchParentSize()) {
                drawCircle(color = circleColor.copy(alpha = 0.14f), radius = ovRad, center = ovCenter)
                drawCircle(color = circleColor.copy(alpha = 0.72f), radius = ovRad, center = ovCenter, style = Stroke(width = 2.dp.toPx()))
            }
        }

        if (lat != null && lng != null) {
            val pinSize = 38.dp
            val pinPx = with(density) { pinSize.toPx() }
            val projected = pinScreenPx
            if (projected != null) {
                Icon(
                    Icons.Filled.LocationOn,
                    contentDescription = stringResource(R.string.map_cd_car_location),
                    tint = Brand.accent,
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                x = (projected.x - pinPx / 2f).roundToInt(),
                                y = (projected.y - pinPx).roundToInt(),
                            )
                        }
                        .size(pinSize),
                )
            } else {
                // Fallback centered pin before the first projection callback fires
                Icon(
                    Icons.Filled.LocationOn,
                    contentDescription = stringResource(R.string.map_cd_car_location),
                    tint = Brand.accent,
                    modifier = Modifier.align(Alignment.Center).size(pinSize).offset(y = (-19).dp),
                )
            }
        }
    }
}

/**
 * Floating map controls overlaid in the top-right corner of [CarMap]:
 * Lock/Pan-Zoom toggle, Recenter on car, and OpenFreeMap style switcher.
 */
@Composable
internal fun CarMapOverlayControls(
    interactive: Boolean,
    style: CarMapStyle,
    hasPosition: Boolean,
    onToggleInteractive: () -> Unit,
    onRecenter: () -> Unit,
    onCycleStyle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(10.dp),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MapControlCircleButton(
            icon = if (interactive) Icons.Filled.LockOpen else Icons.Filled.Lock,
            contentDescription = stringResource(
                if (interactive) R.string.location_map_lock_cd else R.string.location_map_unlock_cd,
            ),
            tint = if (interactive) Brand.accent else Brand.text,
            highlighted = interactive,
            onClick = onToggleInteractive,
        )
        if (hasPosition) {
            MapControlCircleButton(
                icon = Icons.Filled.MyLocation,
                contentDescription = stringResource(R.string.location_map_recenter_cd),
                tint = Brand.text,
                onClick = onRecenter,
            )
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

/** Where the car last reported itself plus its merged telemetry context. */
internal class CarLocation(
    val pos: Pair<Double, Double>?,
    val updatedAt: Long?,
    val merged: MergedTelemetry? = null,
)

/**
 * The car's position from live merged telemetry (Car Live GPS + Zeekr Cloud GPS), for both looks.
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
    return CarLocation(pos = pos, updatedAt = updatedAt, merged = merged)
}

/**
 * Straight-line distance in metres from the phone's location to [carPos], or `null` if location
 * permission has not been granted or no recent phone fix is available (never triggers a permission prompt).
 */
@Composable
internal fun rememberPhoneDistanceMeters(carPos: Pair<Double, Double>?, refreshToken: Int): Double? {
    val ctx = LocalContext.current
    var distMeters by remember { mutableStateOf<Double?>(null) }
    LaunchedEffect(carPos?.first, carPos?.second, refreshToken) {
        if (carPos == null) {
            distMeters = null
            return@LaunchedEffect
        }
        val d = withContext(Dispatchers.IO) {
            runCatching {
                val phoneLoc = BtAutoSentryLocation.phoneLocation(ctx) ?: return@runCatching null
                FrequentPlacesEngine.distanceMeters(
                    phoneLoc.latitude,
                    phoneLoc.longitude,
                    carPos.first,
                    carPos.second,
                )
            }.getOrNull()
        }
        distMeters = d
    }
    return distMeters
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
    var interactive by remember { mutableStateOf(false) }
    var mapStyle by remember { mutableStateOf(loadSavedCarMapStyle(ctx)) }
    var recenterToken by remember { mutableIntStateOf(0) }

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

        // Live status chips (Driving/Parked, Zone, Lock, Sentry, Distance)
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
                LocationMiniChip(it, Brand.text)
            }
        }

        Box(Modifier.fillMaxWidth().height(230.dp).clip(RoundedCornerShape(14.dp))) {
            CarMap(
                lat = locState.lat,
                lng = locState.lng,
                modifier = Modifier.matchParentSize(),
                interactive = interactive,
                style = mapStyle,
                recenterToken = recenterToken,
                zoneOverlay = locState.zoneOverlay,
            )
            CarMapOverlayControls(
                interactive = interactive,
                style = mapStyle,
                hasPosition = locState.lat != null && locState.lng != null,
                onToggleInteractive = { interactive = !interactive },
                onRecenter = { recenterToken++ },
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
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryButton(stringResource(R.string.location_btn_navigate_short), Modifier.weight(1f), tint = Brand.good, onClick = locState.onNavigate)
                GhostButton(stringResource(R.string.location_btn_gmaps_short), Modifier.weight(1f), tint = Brand.accent, onClick = locState.onOpenInMaps)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GhostButton(stringResource(R.string.location_btn_find_car), Modifier.weight(1f), enabled = !locState.findingCar, tint = Brand.energy, onClick = locState.onFindCar)
                GhostButton(stringResource(R.string.location_btn_share), Modifier.weight(1f), onClick = locState.onShareLocation)
                if (locState.canSaveAsTrustedArea) {
                    GhostButton(stringResource(R.string.location_btn_save_zone), Modifier.weight(1f), tint = Brand.good, onClick = locState.onRequestSaveZone)
                }
            }
            if (onOpenRangeEstimator != null) {
                GhostButton(stringResource(R.string.location_btn_estimate_range), Modifier.fillMaxWidth(), tint = Brand.accent, onClick = onOpenRangeEstimator)
            }
        } else {
            GhostButton(stringResource(R.string.map_location_unavailable), Modifier.fillMaxWidth(), enabled = false, tint = Brand.muted) {}
        }
    }

    locState.SaveZoneDialogIfOpen()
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
