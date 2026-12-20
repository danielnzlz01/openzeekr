package com.openzeekr.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.LocalParking
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import com.openzeekr.app.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import com.openzeekr.app.Deps
import com.openzeekr.app.ble.rpa.RpaController
import com.openzeekr.app.ble.rpa.RpaReq
import com.openzeekr.app.btautosentry.BtAutoSentryLocation
import com.openzeekr.app.carbridge.CarBtBridgeClient
import com.openzeekr.app.carlogs.CarLogsStore
import com.openzeekr.app.config.GeoZone
import com.openzeekr.app.energy.FrequentPlacesEngine
import com.openzeekr.app.net.model.VehicleInfo
import com.openzeekr.app.parkgate.ParkGateWorker
import com.openzeekr.app.parkgate.ValetModeStore
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * What the remote-parking controls can ask of the car. Built once from the controller and handed to whichever
 * look is drawn, so a button in Classic and the same button in Studio always run the same [RpaController] call.
 */
internal class RpaActions(rpa: RpaController) {
    val connect: () -> Unit = { rpa.begin() }
    val stop: () -> Unit = { rpa.stop() }
    val blindProbe: () -> Unit = { rpa.blindProbe() }
    val searchSlot: () -> Unit = { rpa.searchSlot() }
    val parkIn: () -> Unit = { rpa.startParkIn() }
    val continueParking: () -> Unit = { rpa.continueParking() }
    val pause: () -> Unit = { rpa.pause() }
    val undo: () -> Unit = { rpa.undo() }
    /** Takes one of the [RpaReq] `*_OUT` directions. */
    val parkOut: (Byte) -> Unit = { rpa.startParkOut(it) }
    /** Press: true = forward, false = backward. Must be followed by [releaseMove] when the finger lifts. */
    val holdMove: (Boolean) -> Unit = { rpa.holdMove(it) }
    val releaseMove: () -> Unit = { rpa.releaseMove() }
}

/** The link is being opened: Connect shows its busy state. */
internal val RpaController.UiState.connecting: Boolean get() = phase == RpaController.Phase.CONNECTING
/** No session is open (never started, failed or finished), so Connect is offered. */
internal val RpaController.UiState.canConnect: Boolean
    get() = phase == RpaController.Phase.IDLE || phase == RpaController.Phase.ERROR || phase == RpaController.Phase.DONE
/** A session is open or opening, so Stop is offered. */
internal val RpaController.UiState.active: Boolean
    get() = phase != RpaController.Phase.IDLE && phase != RpaController.Phase.ERROR && phase != RpaController.Phase.DONE

/** The word and the colour for a remote-parking phase. */
@Composable
internal fun rpaPhaseStyle(phase: RpaController.Phase): Pair<String, Color> = when (phase) {
    RpaController.Phase.READY -> stringResource(R.string.parking_phase_ready) to Brand.good
    RpaController.Phase.MOVING, RpaController.Phase.PARKING_IN, RpaController.Phase.PARKING_OUT -> stringResource(R.string.parking_phase_active) to Brand.accent
    RpaController.Phase.PAUSED -> stringResource(R.string.parking_phase_paused) to Brand.energy
    RpaController.Phase.DONE -> stringResource(R.string.parking_phase_done) to Brand.good
    RpaController.Phase.ERROR -> stringResource(R.string.parking_phase_error) to Brand.crit
    RpaController.Phase.CONNECTING -> stringResource(R.string.parking_phase_connecting) to Brand.accent
    else -> stringResource(R.string.parking_phase_idle) to Brand.faint
}

/** How the car leaves a space: out of a parallel space, or out of a perpendicular one nose first or tail first. */
internal enum class ParkOutKind { PARALLEL, HEAD_PERPENDICULAR, TAIL_PERPENDICULAR }

/** One park-out choice: its label, the side the car leaves to, and the direction code sent to the car. */
internal class ParkOutOption(val labelRes: Int, val kind: ParkOutKind, val toRight: Boolean, val direction: Byte)

/** Every park-out choice, in the order the Classic look lists them. */
internal val ParkOutOptions = listOf(
    ParkOutOption(R.string.parking_parallel_r, ParkOutKind.PARALLEL, true, RpaReq.PARALLEL_RIGHT_OUT),
    ParkOutOption(R.string.parking_parallel_l, ParkOutKind.PARALLEL, false, RpaReq.PARALLEL_LEFT_OUT),
    ParkOutOption(R.string.parking_head_perp_r, ParkOutKind.HEAD_PERPENDICULAR, true, RpaReq.HEAD_PERPENDICULAR_RIGHT_OUT),
    ParkOutOption(R.string.parking_head_perp_l, ParkOutKind.HEAD_PERPENDICULAR, false, RpaReq.HEAD_PERPENDICULAR_LEFT_OUT),
    ParkOutOption(R.string.parking_tail_perp_r, ParkOutKind.TAIL_PERPENDICULAR, true, RpaReq.TAIL_PERPENDICULAR_RIGHT_OUT),
    ParkOutOption(R.string.parking_tail_perp_l, ParkOutKind.TAIL_PERPENDICULAR, false, RpaReq.TAIL_PERPENDICULAR_LEFT_OUT),
)

/** Resolved location state + actions shared identically by Studio ([StudioLocationPage]) and Classic ([CarLocationSection]). */
internal class ResolvedLocationContext(
    val lat: Double?,
    val lng: Double?,
    val headingDeg: Int?,
    val carMarkerBitmap: ImageBitmap?,
    val phonePos: Pair<Double, Double>?,
    val address: String?,
    val updated: String?,
    val refreshing: Boolean,
    val drivingStatus: String?,
    val drivingStatusActive: Boolean,
    val driveOriginLabel: String?,
    val drivingSinceLabel: String?,
    val hasDriveOrigin: Boolean,
    val parkedSinceLabel: String?,
    val zoneLabel: String?,
    val zoneIsTrusted: Boolean,
    val weatherLabel: String?,
    val weatherIsRainy: Boolean,
    val locked: Boolean?,
    val sentryArmed: Boolean,
    val valetActive: Boolean,
    val distanceFromYou: String?,
    val zoneOverlay: CarMapZoneOverlay?,
    val trailPoints: List<Pair<Double, Double>>,
    val fitTrailToken: Int,
    val showingLastDrive: Boolean,
    val loadingLastDrive: Boolean,
    val spotMemo: ParkingSpotMemo,
    val fetching4CamPhoto: Boolean,
    val recentStops: List<RecentStopItem>,
    val previewStop: RecentStopItem?,
    val canSaveAsTrustedArea: Boolean,
    val findingCar: Boolean,
    val onRefresh: () -> Unit,
    val onNavigate: () -> Unit,
    val onOpenInMaps: () -> Unit,
    val onOpenDriveOriginInMaps: () -> Unit,
    val onFindCar: () -> Unit,
    val onToggleWatchSpot: () -> Unit,
    val onShareLocation: () -> Unit,
    val onCopyCoords: () -> Unit,
    val onRequestSaveZone: () -> Unit,
    val onToggleLastDrive: () -> Unit,
    val onSaveMemoNote: (String) -> Unit,
    val onFetch4CamPhoto: () -> Unit,
    val onTakePhonePhoto: () -> Unit,
    val onClearMemo: () -> Unit,
    val onSelectPreviewStop: (RecentStopItem) -> Unit,
    val onClearPreviewStop: () -> Unit,
    val onOpenStopInMaps: (RecentStopItem) -> Unit,
    val onOpenRangeEstimator: (() -> Unit)?,
    val SaveZoneDialogIfOpen: @Composable () -> Unit,
)

@Composable
internal fun rememberResolvedLocationContext(
    deps: Deps,
    snackbar: (String) -> Unit,
    onOpenRangeEstimator: (() -> Unit)?,
): ResolvedLocationContext {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cfg by deps.config.config.collectAsState()
    val logsState by remember(ctx) { CarLogsStore.get(ctx).state }.collectAsState()
    val valetState by remember(ctx) { ValetModeStore.get(ctx).state }.collectAsState()
    val memoStore = remember(ctx) { ParkingSpotMemoStore.get(ctx) }
    val spotMemo by memoStore.state.collectAsState()
    val trailStore = remember(ctx) { LiveDriveTrailStore.get(ctx) }
    val trailState by trailStore.state.collectAsState()
    val showingLastDrive by trailStore.showingLastDrive.collectAsState()
    val lastDriveTrack by trailStore.lastDriveTrack.collectAsState()
    val loc = rememberCarLocation(deps)
    val pos = loc.pos
    val merged = loc.merged
    val address = rememberCarAddress(pos)

    var refreshing by remember { mutableStateOf(false) }
    var findingCar by remember { mutableStateOf(false) }
    var distanceRefreshToken by remember { mutableIntStateOf(0) }
    var showSaveZoneDialog by remember { mutableStateOf(false) }
    var fetching4Cam by remember { mutableStateOf(false) }
    var previewStop by remember { mutableStateOf<RecentStopItem?>(null) }

    // Driving vs Parked status
    val speedKmh = merged?.speedKmh?.value
    val gear = merged?.gear?.value?.uppercase()
    val isDriving = (speedKmh != null && speedKmh > 0) ||
        gear in setOf("D", "R", "N") ||
        merged?.cloudDrivingCarAppOffline == true
    val locked = merged?.locked?.value
    val parkedSinceMs = merged?.parkedSinceMs?.value?.takeIf { it > 0L }

    // Persist live driving breadcrumbs, origin, last movement bearing, and last parked location across tab switches
    LaunchedEffect(pos?.first, pos?.second, isDriving, locked, parkedSinceMs) {
        trailStore.onVehicleSnapshot(
            lat = pos?.first,
            lng = pos?.second,
            isDriving = isDriving,
            locked = locked,
            parkedSinceMs = parkedSinceMs,
        )
    }

    // Effective car compass heading: prefer real GPS movement bearing while driving (Zeekr Cloud direction
    // is often 0 or stale), falling back to non-zero cloud direction or last recorded movement bearing.
    val effectiveHeadingDeg = remember(isDriving, trailState.lastBearingDeg, loc.headingDeg) {
        val cloudNonZero = loc.headingDeg?.takeIf { it in 1..359 }
        when {
            isDriving && trailState.lastBearingDeg != null -> trailState.lastBearingDeg
            cloudNonZero != null -> cloudNonZero
            trailState.lastBearingDeg != null -> trailState.lastBearingDeg
            else -> loc.headingDeg
        }
    }

    // 3D Car sprite matching live heading & car paint color (full wheels + glass, West-mirror fallback)
    var vehicleInfo by remember { mutableStateOf<VehicleInfo?>(null) }
    LaunchedEffect(cfg.vin) {
        when (val r = deps.control.vehicleInfo()) {
            is CallResult.Ok -> vehicleInfo = r.value
            is CallResult.Err -> Unit
        }
    }
    val carModel = remember(vehicleInfo) { CarCatalog.forModel(vehicleInfo?.model) }
    val carPaint = remember(vehicleInfo, carModel) { CarCatalog.colorFor(carModel, vehicleInfo?.colorName) }
    var carMarkerBitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(carModel.key, carPaint.color, effectiveHeadingDeg) {
        carMarkerBitmap = if (Hero3dAssets.available(ctx, carModel.key)) {
            Hero3dAssets.loadMarkerSprite(ctx, carModel.key, carPaint.color, effectiveHeadingDeg)
        } else {
            null
        }
    }

    // Phone "You are here" coordinates + straight-line distance & walking bearing (< 350 m)
    val phonePos = rememberPhoneLocation(distanceRefreshToken)
    val distanceText = remember(phonePos, pos) {
        if (phonePos == null || pos == null) {
            null
        } else {
            val d = FrequentPlacesEngine.distanceMeters(phonePos.first, phonePos.second, pos.first, pos.second)
            val base = formatDistanceFromYou(ctx, d)
            if (base.isBlank()) null
            else if (d <= 350.0) {
                val bearing = formatCompassBearing(initialBearingDeg(phonePos.first, phonePos.second, pos.first, pos.second))
                "$bearing · $base"
            } else {
                base
            }
        }
    }

    // Weather at car's GPS (cached 10 min via Open-Meteo)
    var carWeather by remember { mutableStateOf<CarWeatherInfo?>(null) }
    LaunchedEffect(pos?.first, pos?.second, distanceRefreshToken) {
        if (pos == null) {
            carWeather = null
            return@LaunchedEffect
        }
        carWeather = withContext(Dispatchers.IO) { CarWeatherClient.fetchAt(pos.first, pos.second) }
    }
    val weatherLabel = carWeather?.let { w ->
        stringResource(R.string.location_weather_pill_fmt, w.tempC.roundToInt(), stringResource(w.conditionRes))
    }

    // Match Trusted Areas first, then discovered Frequent Spots
    val enclosingTrustedZone = remember(pos, cfg.sentryExclusionZones) {
        if (pos == null) null
        else BtAutoSentryLocation.findEnclosingZone(pos.first, pos.second, cfg.sentryExclusionZones)
    }
    val customLabels = remember(ctx, logsState.trips.size) { FrequentPlacesEngine.loadCustomLabels(ctx) }
    val spotOverrides = remember(ctx, logsState.trips.size) { FrequentPlacesEngine.loadSpotOverrides(ctx) }
    val hiddenSpots = remember(ctx, logsState.trips.size) { FrequentPlacesEngine.loadHiddenSpots(ctx) }
    val discoveredPlaces = remember(logsState.trips, cfg.sentryExclusionZones, logsState.tariffs.batteryCapacityKwh, customLabels, spotOverrides, hiddenSpots) {
        FrequentPlacesEngine.analyze(
            trips = logsState.trips,
            trustedZones = cfg.sentryExclusionZones,
            batteryCapacityKwh = logsState.tariffs.batteryCapacityKwh,
            customLabels = customLabels,
            spotOverrides = spotOverrides,
            hiddenSpots = hiddenSpots,
        ).first
    }
    val enclosingSpot = remember(pos, discoveredPlaces, enclosingTrustedZone) {
        if (pos == null || enclosingTrustedZone != null) null
        else FrequentPlacesEngine.findPlaceContaining(discoveredPlaces, pos.first, pos.second)
    }

    val zoneLabel = when {
        enclosingTrustedZone != null ->
            stringResource(R.string.location_zone_at_fmt, enclosingTrustedZone.name.ifBlank { "Trusted Area" })
        enclosingSpot != null ->
            stringResource(R.string.location_zone_at_fmt, enclosingSpot.label)
        else -> null
    }
    val zoneIsTrusted = enclosingTrustedZone != null

    val effectiveParkedSinceMs = parkedSinceMs ?: trailState.lastParkedAtMs.takeIf { !isDriving && it > 0L }
    val parkedDurStr = remember(effectiveParkedSinceMs, isDriving) {
        if (!isDriving && effectiveParkedSinceMs != null && effectiveParkedSinceMs > 0L) {
            formatCompactParkedDuration((System.currentTimeMillis() - effectiveParkedSinceMs).coerceAtLeast(0L))
        } else {
            null
        }
    }
    val drivingStatus = when {
        isDriving && speedKmh != null && speedKmh > 0 ->
            stringResource(R.string.location_status_driving_speed_fmt, speedKmh)
        isDriving -> stringResource(R.string.location_status_driving)
        parkedDurStr != null -> stringResource(R.string.location_status_parked_dur_fmt, parkedDurStr)
        pos != null -> stringResource(R.string.location_status_parked)
        else -> null
    }

    // Drive origin ("Started drive from X · Driving since ...") and Parked since summary ("Parked & locked since ...")
    val driveOriginPos = if (isDriving) trailState.originPos else null
    val driveOriginAddress = rememberCarAddress(driveOriginPos)
    val driveOriginLabel = remember(driveOriginPos, driveOriginAddress, cfg.sentryExclusionZones, discoveredPlaces) {
        if (driveOriginPos == null) {
            null
        } else {
            val tz = BtAutoSentryLocation.findEnclosingZone(driveOriginPos.first, driveOriginPos.second, cfg.sentryExclusionZones)
            val fp = if (tz == null) FrequentPlacesEngine.findPlaceContaining(discoveredPlaces, driveOriginPos.first, driveOriginPos.second) else null
            tz?.name?.takeIf { it.isNotBlank() }
                ?: fp?.label?.takeIf { it.isNotBlank() }
                ?: driveOriginAddress?.takeIf { it.isNotBlank() }
                ?: String.format(Locale.US, "%.4f, %.4f", driveOriginPos.first, driveOriginPos.second)
        }
    }
    val drivingSinceLabel = remember(isDriving, trailState.driveStartedAtMs) {
        val startedAt = trailState.driveStartedAtMs
        if (!isDriving || startedAt <= 0L) {
            null
        } else {
            val timeText = formatLocationTime(ctx, startedAt)
            val elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
            if (elapsedMs >= 60_000L) {
                ctx.getString(R.string.location_driving_since_dur_fmt, timeText, formatCompactParkedDuration(elapsedMs))
            } else {
                ctx.getString(R.string.location_driving_since_fmt, timeText)
            }
        }
    }
    val parkedSinceLabel = remember(isDriving, effectiveParkedSinceMs, locked) {
        if (isDriving || effectiveParkedSinceMs == null || effectiveParkedSinceMs <= 0L) {
            null
        } else {
            val timeText = formatLocationTime(ctx, effectiveParkedSinceMs)
            when (locked) {
                true -> ctx.getString(R.string.location_parked_locked_since_fmt, timeText)
                false -> ctx.getString(R.string.location_parked_unlocked_since_fmt, timeText)
                null -> ctx.getString(R.string.location_parked_since_fmt, timeText)
            }
        }
    }

    // Auto-clear parking spot memo once the car starts driving away or moves > 150 m
    LaunchedEffect(pos?.first, pos?.second, isDriving) {
        memoStore.clearIfCarMoved(pos?.first, pos?.second, isDriving)
    }

    var loadingLastDrive by remember { mutableStateOf(false) }
    val fitTrailToken by trailStore.fitTrailToken.collectAsState()
    val currentParkKey = remember(effectiveParkedSinceMs, pos?.first, pos?.second) {
        if (pos == null) null
        else String.format(Locale.US, "%d_%.4f_%.4f", effectiveParkedSinceMs ?: 0L, pos.first, pos.second)
    }

    suspend fun fetchLatestTripTrackPoints(): List<Pair<Double, Double>> = withContext(Dispatchers.IO) {
        val page = (deps.journey.trips(page = 1, pageSize = 1, days = 14, attempts = 3) as? CallResult.Ok)?.value
        val latest = page?.trips?.firstOrNull()
        val rt = latest?.reportTime
        val tid = latest?.tripId
        if (rt != null && tid != null) {
            val tp = (deps.journey.trackpoints(rt, tid) as? CallResult.Ok)?.value.orEmpty()
            tp.mapNotNull { p ->
                val la = p.latitude
                val lo = p.longitude
                if (la != null && lo != null && FrequentPlacesEngine.isValidCoord(la, lo)) la to lo else null
            }
        } else {
            emptyList()
        }
    }

    // Default when parked & locked: automatically show the last drive and fit the map to the full A -> B route.
    // Auto-switch off when the car begins driving again so the live driving breadcrumb takes over.
    LaunchedEffect(isDriving, locked, currentParkKey) {
        if (isDriving) {
            if (showingLastDrive) {
                trailStore.setShowingLastDrive(false)
            }
            return@LaunchedEffect
        }
        val parkKey = currentParkKey ?: return@LaunchedEffect
        if (locked != true || trailStore.isLastDriveDismissedFor(parkKey)) return@LaunchedEffect
        if (trailStore.isLastDriveLoadedFor(parkKey)) {
            if (!showingLastDrive) {
                trailStore.setShowingLastDrive(true, parkKey = parkKey, userInitiated = false)
            }
            return@LaunchedEffect
        }
        if (loadingLastDrive) return@LaunchedEffect
        loadingLastDrive = true
        val points = fetchLatestTripTrackPoints()
        loadingLastDrive = false
        if (points.size >= 2) {
            trailStore.setLastDriveTrack(points, parkKey = parkKey)
            if (!trailStore.isLastDriveDismissedFor(parkKey)) {
                trailStore.setShowingLastDrive(true, parkKey = parkKey, userInitiated = false)
            }
        }
    }

    val onToggleLastDrive: () -> Unit = {
        if (showingLastDrive) {
            trailStore.setShowingLastDrive(false, parkKey = currentParkKey, userInitiated = true)
        } else if (lastDriveTrack.size >= 2) {
            trailStore.setShowingLastDrive(true, parkKey = currentParkKey, userInitiated = true)
        } else if (!loadingLastDrive) {
            loadingLastDrive = true
            scope.launch {
                val points = fetchLatestTripTrackPoints()
                loadingLastDrive = false
                if (points.size >= 2) {
                    trailStore.setLastDriveTrack(points, parkKey = currentParkKey)
                    trailStore.setShowingLastDrive(true, parkKey = currentParkKey, userInitiated = true)
                } else {
                    snackbar(ctx.getString(R.string.location_map_last_drive_empty))
                }
            }
        }
    }
    val activeTrailPoints = when {
        showingLastDrive && lastDriveTrack.size >= 2 -> lastDriveTrack
        trailState.points.size >= 2 -> trailState.points
        else -> emptyList()
    }

    // Recent stops ("Where the car has been") from synced trips
    val recentStops = remember(logsState.trips, discoveredPlaces, cfg.sentryExclusionZones) {
        val fmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
        logsState.trips
            .sortedByDescending { it.endSec }
            .mapNotNull { t ->
                val eLat = t.endLat ?: return@mapNotNull null
                val eLon = t.endLon ?: return@mapNotNull null
                if (!FrequentPlacesEngine.isValidCoord(eLat, eLon)) return@mapNotNull null
                val zoneMatch = BtAutoSentryLocation.findEnclosingZone(eLat, eLon, cfg.sentryExclusionZones)?.name
                val spotMatch = FrequentPlacesEngine.findPlaceContaining(discoveredPlaces, eLat, eLon)?.label
                val label = zoneMatch?.takeIf(String::isNotBlank)
                    ?: spotMatch?.takeIf(String::isNotBlank)
                    ?: t.endZone.takeIf(String::isNotBlank)
                    ?: String.format(Locale.US, "%.4f, %.4f", eLat, eLon)
                val tsMs = if (t.endSec > 0L) t.endSec * 1000L else t.startSec * 1000L
                val timeStr = if (tsMs > 0L) fmt.format(Date(tsMs)) else "—"
                val distStr = String.format(Locale.US, "%.1f km", t.distKm)
                RecentStopItem(
                    id = t.id,
                    label = label,
                    timeLabel = timeStr,
                    distSummary = distStr,
                    lat = eLat,
                    lng = eLon,
                )
            }
            .take(5)
    }

    // Phone camera launcher (zero storage permissions needed) for manual pillar/level photo
    val phoneCameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicturePreview(),
    ) { bmp: Bitmap? ->
        if (bmp != null) {
            scope.launch(Dispatchers.IO) {
                val baos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 85, baos)
                val ok = memoStore.savePhotoBytes(baos.toByteArray(), "phone_camera", pos?.first, pos?.second)
                if (ok) {
                    withContext(Dispatchers.Main) {
                        snackbar(ctx.getString(R.string.location_memo_saved_toast))
                    }
                }
            }
        }
    }

    // Valet Guard geofence circle takes precedence over Trusted Area circle when armed
    val valetSession = valetState.activeSession
    val zoneOverlay = remember(valetSession, enclosingTrustedZone) {
        when {
            valetSession?.anchorLat != null && valetSession.anchorLon != null &&
                FrequentPlacesEngine.isValidCoord(valetSession.anchorLat, valetSession.anchorLon) ->
                CarMapZoneOverlay(
                    lat = valetSession.anchorLat,
                    lng = valetSession.anchorLon,
                    radiusMeters = 300.0,
                    isValet = true,
                )
            enclosingTrustedZone != null && FrequentPlacesEngine.isValidCoord(enclosingTrustedZone.lat, enclosingTrustedZone.lng) ->
                CarMapZoneOverlay(
                    lat = enclosingTrustedZone.lat,
                    lng = enclosingTrustedZone.lng,
                    radiusMeters = enclosingTrustedZone.radiusMeters.coerceAtLeast(100.0),
                    isValet = false,
                )
            else -> null
        }
    }

    val onRefresh: () -> Unit = {
        if (!refreshing) {
            refreshing = true
            distanceRefreshToken++
            scope.launch {
                val ok = runCatching { deps.vehicleState.refresh() }.isSuccess
                refreshing = false
                snackbar(ctx.getString(if (ok) R.string.location_refreshed_toast else R.string.location_refresh_failed_toast))
            }
        }
    }

    val onFindCar: () -> Unit = {
        if (!findingCar) {
            findingCar = true
            scope.launch {
                val res = deps.vehicleControl.send(Command.FLASH_HORN)
                findingCar = false
                when (res) {
                    is CallResult.Ok -> snackbar(ctx.getString(R.string.location_find_car_sent))
                    is CallResult.Err -> snackbar(res.message)
                }
            }
        }
    }

    val onToggleWatchSpot: () -> Unit = {
        if (valetSession != null) {
            ParkGateWorker.stopValetFromUser(ctx)
            snackbar(ctx.getString(R.string.location_watch_stopped_toast))
        } else {
            ParkGateWorker.startValetFromUser(ctx)
            snackbar(ctx.getString(R.string.location_watch_started_toast))
        }
    }

    val onFetch4CamPhoto: () -> Unit = {
        if (!fetching4Cam) {
            val ntfyCfg = SentryNtfyStore.get(ctx).current()
            if (!ntfyCfg.isConfigured) {
                snackbar(ctx.getString(R.string.location_memo_4cam_err))
            } else {
                fetching4Cam = true
                snackbar(ctx.getString(R.string.location_memo_4cam_loading))
                scope.launch {
                    val (res, source) = withContext(Dispatchers.IO) {
                        val btActive = CarBtBridgeClient.isCarBtLinkActive(ctx)
                        val btRes = if (btActive) {
                            CarBtBridgeClient.resetFailureCooldown()
                            CarBtBridgeClient.requestParkSpotPhoto(ctx, ntfyCfg.topic, force = false)
                        } else null
                        if (btRes != null) {
                            btRes to "car_4cam_bt"
                        } else {
                            val ntfyRes = com.openzeekr.app.sentryntfy.SentryNtfyClient.requestParkSpotPhoto(
                                serverUrl = ntfyCfg.serverUrl,
                                topic = ntfyCfg.topic,
                                force = false,
                            )
                            ntfyRes to "car_4cam_ntfy"
                        }
                    }
                    fetching4Cam = false
                    if (res != null) {
                        val saved = withContext(Dispatchers.IO) {
                            memoStore.savePhotoBytes(
                                jpegBytes = res.jpegBytes,
                                source = source,
                                lat = res.lat ?: pos?.first,
                                lng = res.lon ?: pos?.second,
                                capturedAtMs = if (res.capturedAtSec > 0L) res.capturedAtSec * 1000L else System.currentTimeMillis(),
                            )
                        }
                        snackbar(
                            ctx.getString(
                                when {
                                    !saved -> R.string.location_memo_4cam_err
                                    source == "car_4cam_bt" -> R.string.location_memo_4cam_ok_bt
                                    else -> R.string.location_memo_4cam_ok_ntfy
                                },
                            ),
                        )
                    } else {
                        snackbar(ctx.getString(R.string.location_memo_4cam_err))
                    }
                }
            }
        }
    }

    return ResolvedLocationContext(
        lat = pos?.first,
        lng = pos?.second,
        headingDeg = effectiveHeadingDeg,
        carMarkerBitmap = carMarkerBitmap,
        phonePos = phonePos,
        address = address,
        updated = if (pos != null) loc.updatedAt?.takeIf { it > 0L }?.let { formatLocationTime(ctx, it) } else null,
        refreshing = refreshing,
        drivingStatus = drivingStatus,
        drivingStatusActive = isDriving,
        driveOriginLabel = driveOriginLabel,
        drivingSinceLabel = drivingSinceLabel,
        hasDriveOrigin = driveOriginPos != null,
        parkedSinceLabel = parkedSinceLabel,
        zoneLabel = zoneLabel,
        zoneIsTrusted = zoneIsTrusted,
        weatherLabel = weatherLabel,
        weatherIsRainy = carWeather?.isRainy == true,
        locked = locked,
        sentryArmed = merged?.sentry?.value == 1,
        valetActive = valetSession != null,
        distanceFromYou = distanceText,
        zoneOverlay = zoneOverlay,
        trailPoints = activeTrailPoints,
        fitTrailToken = fitTrailToken,
        showingLastDrive = showingLastDrive,
        loadingLastDrive = loadingLastDrive,
        spotMemo = spotMemo,
        fetching4CamPhoto = fetching4Cam,
        recentStops = recentStops,
        previewStop = previewStop,
        canSaveAsTrustedArea = pos != null && enclosingTrustedZone == null,
        findingCar = findingCar,
        onRefresh = onRefresh,
        onNavigate = { if (pos != null) navigateToCar(ctx, pos.first, pos.second) },
        onOpenInMaps = { if (pos != null) openCarInGoogleMaps(ctx, pos.first, pos.second) },
        onOpenDriveOriginInMaps = {
            if (driveOriginPos != null) openCarInGoogleMaps(ctx, driveOriginPos.first, driveOriginPos.second, driveOriginLabel.orEmpty())
        },
        onFindCar = onFindCar,
        onToggleWatchSpot = onToggleWatchSpot,
        onShareLocation = { if (pos != null) shareCarLocation(ctx, pos.first, pos.second, address) },
        onCopyCoords = {
            if (pos != null) {
                copyCarCoordinates(ctx, pos.first, pos.second)
                snackbar(ctx.getString(R.string.location_coords_copied))
            }
        },
        onRequestSaveZone = { if (pos != null) showSaveZoneDialog = true },
        onToggleLastDrive = onToggleLastDrive,
        onSaveMemoNote = { note ->
            memoStore.saveNote(note, pos?.first, pos?.second)
            snackbar(ctx.getString(R.string.location_memo_saved_toast))
        },
        onFetch4CamPhoto = onFetch4CamPhoto,
        onTakePhonePhoto = { runCatching { phoneCameraLauncher.launch(null) } },
        onClearMemo = { memoStore.clear() },
        onSelectPreviewStop = { stop ->
            previewStop = if (previewStop?.id == stop.id) null else stop
        },
        onClearPreviewStop = { previewStop = null },
        onOpenStopInMaps = { stop -> openCarInGoogleMaps(ctx, stop.lat, stop.lng, stop.label) },
        onOpenRangeEstimator = onOpenRangeEstimator,
        SaveZoneDialogIfOpen = {
            if (showSaveZoneDialog && pos != null) {
                SaveTrustedAreaHereDialog(
                    initialName = address?.substringBefore(",")?.trim()?.take(30).orEmpty().ifBlank { "Home" },
                    onDismiss = { showSaveZoneDialog = false },
                    onSave = { name, radiusM ->
                        deps.config.addSentryExclusionZone(
                            GeoZone(
                                name = name,
                                lat = pos.first,
                                lng = pos.second,
                                radiusMeters = radiusM,
                            ),
                        )
                        showSaveZoneDialog = false
                        snackbar(ctx.getString(R.string.location_save_zone_saved_fmt, name))
                    },
                )
            }
        },
    )
}

@Composable
private fun SaveTrustedAreaHereDialog(
    initialName: String,
    onDismiss: () -> Unit,
    onSave: (name: String, radiusMeters: Double) -> Unit,
) {
    var nameText by remember { mutableStateOf(initialName) }
    var radiusM by remember { mutableStateOf(150f) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.location_save_zone_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.location_save_zone_hint),
                    fontSize = 12.sp,
                    color = Brand.muted,
                )
                OutlinedTextField(
                    value = nameText,
                    onValueChange = { nameText = it.take(36) },
                    label = { Text(stringResource(R.string.location_save_zone_name_lbl)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.location_save_zone_radius_fmt, radiusM.roundToInt()),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.text,
                )
                Slider(
                    value = radiusM,
                    onValueChange = { raw -> radiusM = ((raw / 50f).roundToInt() * 50f).coerceIn(100f, 500f) },
                    valueRange = 100f..500f,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = nameText.trim().isNotEmpty(),
                onClick = { onSave(nameText.trim(), radiusM.toDouble()) },
            ) {
                Text(stringResource(R.string.car_logs_save_btn))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.usb_browser_cancel))
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ParkingScreen(
    deps: Deps,
    modifier: Modifier = Modifier,
    snackbar: (String) -> Unit = {},
    onOpenRangeEstimator: (() -> Unit)? = null,
) {
    val state by deps.rpa.state.collectAsState()
    val cfg by deps.config.config.collectAsState()
    val rpa = remember(deps.rpa) { RpaActions(deps.rpa) }
    if (Brand.isStudio) {
        val loc = rememberResolvedLocationContext(deps, snackbar, onOpenRangeEstimator)
        StudioLocationPage(
            StudioLocationState(
                lat = loc.lat,
                lng = loc.lng,
                headingDeg = loc.headingDeg,
                carMarkerBitmap = loc.carMarkerBitmap,
                phonePos = loc.phonePos,
                address = loc.address,
                updated = loc.updated,
                refreshing = loc.refreshing,
                drivingStatus = loc.drivingStatus,
                drivingStatusActive = loc.drivingStatusActive,
                driveOriginLabel = loc.driveOriginLabel,
                drivingSinceLabel = loc.drivingSinceLabel,
                hasDriveOrigin = loc.hasDriveOrigin,
                parkedSinceLabel = loc.parkedSinceLabel,
                zoneLabel = loc.zoneLabel,
                zoneIsTrusted = loc.zoneIsTrusted,
                weatherLabel = loc.weatherLabel,
                weatherIsRainy = loc.weatherIsRainy,
                locked = loc.locked,
                sentryArmed = loc.sentryArmed,
                valetActive = loc.valetActive,
                distanceFromYou = loc.distanceFromYou,
                zoneOverlay = loc.zoneOverlay,
                trailPoints = loc.trailPoints,
                fitTrailToken = loc.fitTrailToken,
                showingLastDrive = loc.showingLastDrive,
                loadingLastDrive = loc.loadingLastDrive,
                spotMemo = loc.spotMemo,
                fetching4CamPhoto = loc.fetching4CamPhoto,
                recentStops = loc.recentStops,
                previewStop = loc.previewStop,
                canSaveAsTrustedArea = loc.canSaveAsTrustedArea,
                findingCar = loc.findingCar,
                devMode = cfg.devMode,
                rpa = state,
            ),
            onRefresh = loc.onRefresh,
            onNavigate = loc.onNavigate,
            onOpenInMaps = loc.onOpenInMaps,
            onOpenDriveOriginInMaps = loc.onOpenDriveOriginInMaps,
            onFindCar = loc.onFindCar,
            onToggleWatchSpot = loc.onToggleWatchSpot,
            onShareLocation = loc.onShareLocation,
            onCopyCoords = loc.onCopyCoords,
            onSaveTrustedArea = loc.onRequestSaveZone,
            onToggleLastDrive = loc.onToggleLastDrive,
            onSaveMemoNote = loc.onSaveMemoNote,
            onFetch4CamPhoto = loc.onFetch4CamPhoto,
            onTakePhonePhoto = loc.onTakePhonePhoto,
            onClearMemo = loc.onClearMemo,
            onSelectPreviewStop = loc.onSelectPreviewStop,
            onClearPreviewStop = loc.onClearPreviewStop,
            onOpenStopInMaps = loc.onOpenStopInMaps,
            onOpenRangeEstimator = loc.onOpenRangeEstimator,
            rpa = rpa,
            modifier = modifier,
        )
        loc.SaveZoneDialogIfOpen()
        return
    }
    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Where's my car — MapLibre location + live status + quick actions. Always shown.
        CarLocationSection(deps, snackbar = snackbar, onOpenRangeEstimator = onOpenRangeEstimator)

        // Remote Parking is an IN-DEVELOPMENT tool, gated behind developer mode (Settings -> tap the
        // version 10x). Normal users only see "where's my car" above. (Proximity calibration + car-side
        // passive-entry toggles now live in the Key tab's Passive-entry section, not here.)
        if (cfg.devMode) {
            // Remote parking — the car engages RPA over the ordinary BLE DK session (REQ_MODE ACKed
            // 0x1000, streams 0x117 SYNC, issues 0x115 challenges); NOT DK-3.0/SE tier-walled. To
            // actually maneuver, Remote Parking must be ARMED on the car's centre screen first.
            RemoteParkingControls(rpa, state)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemoteParkingControls(rpa: RpaActions, state: RpaController.UiState) {
    val phase = state.phase
    val connecting = state.connecting
    val canConnect = state.canConnect
    val active = state.active

    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Box(Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)).background(Brand.accent.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.LocalParking, null, tint = Brand.accent, modifier = Modifier.size(21.dp))
            }
            Text(stringResource(R.string.parking_title), fontWeight = FontWeight.Bold, fontSize = 18.sp, modifier = Modifier.weight(1f))
            PhasePill(phase, connecting)
        }
        state.message?.let {
            Text(it, color = if (phase == RpaController.Phase.ERROR) Brand.crit else Brand.muted, fontSize = 12.5.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PrimaryButton(if (connecting) stringResource(R.string.parking_connecting) else stringResource(R.string.parking_connect), Modifier.weight(1f), enabled = canConnect) { rpa.connect() }
            GhostButton(stringResource(R.string.parking_stop), Modifier.weight(1f), enabled = active, tint = Brand.crit) { rpa.stop() }
        }

        // DEBUG: fire every maneuver opcode once (skips the REQ_MODE→SYNC gate) to learn if
        // any command downstream gets a non-0x100a response. RPA is absent from stock Android
        // (iOS/DK3.0/UWB-gated), so this is exploratory. ⚠️ Keep clear space around the car.
        GhostButton(stringResource(R.string.parking_blind_probe), Modifier.fillMaxWidth(), tint = Brand.energy) { rpa.blindProbe() }
        Text(stringResource(R.string.parking_blind_probe_hint),
            color = Brand.faint, fontSize = 11.sp)

        SectionHeader(stringResource(R.string.parking_section_park_in))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Tile(stringResource(R.string.parking_search), Modifier.weight(1f)) { rpa.searchSlot() }
            Tile(stringResource(R.string.parking_park_in), Modifier.weight(1f)) { rpa.parkIn() }
            Tile(stringResource(R.string.parking_continue), Modifier.weight(1f)) { rpa.continueParking() }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Tile(stringResource(R.string.parking_pause), Modifier.weight(1f)) { rpa.pause() }
            Tile(stringResource(R.string.parking_undo), Modifier.weight(1f)) { rpa.undo() }
            Spacer(Modifier.weight(1f))
        }

        SectionHeader(stringResource(R.string.parking_section_park_out))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ParkOutOptions.forEach { o -> Chip(stringResource(o.labelRes)) { rpa.parkOut(o.direction) } }
        }

        SectionHeader(stringResource(R.string.parking_section_hold_to_move))
        Text(stringResource(R.string.parking_hold_hint),
            color = Brand.muted, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HoldPad(stringResource(R.string.parking_forward), Icons.Filled.ArrowUpward, Modifier.weight(1f), onHold = { rpa.holdMove(true) }, onRelease = { rpa.releaseMove() })
            HoldPad(stringResource(R.string.parking_backward), Icons.Filled.ArrowDownward, Modifier.weight(1f), onHold = { rpa.holdMove(false) }, onRelease = { rpa.releaseMove() })
        }
    }
}

@Composable
private fun PhasePill(phase: RpaController.Phase, connecting: Boolean) {
    val (label, color) = rpaPhaseStyle(phase)
    Row(
        Modifier.clip(CircleShape).background(color.copy(alpha = 0.16f)).padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (connecting) CircularProgressIndicator(Modifier.size(11.dp), color = color, strokeWidth = 1.5.dp)
        else Box(Modifier.size(7.dp).clip(CircleShape).background(color))
        Text(label, color = color, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun Tile(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.clip(RoundedCornerShape(12.dp)).background(Brand.surface2).clickable(onClick = onClick).padding(vertical = 13.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
}

@Composable
private fun Chip(label: String, onClick: () -> Unit) {
    Box(
        Modifier.clip(CircleShape).background(Brand.surface2).clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = Brand.accent, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold) }
}

@Composable
private fun HoldPad(label: String, icon: ImageVector, modifier: Modifier, onHold: () -> Unit, onRelease: () -> Unit) {
    Column(
        modifier.height(100.dp).clip(RoundedCornerShape(16.dp)).background(Brand.accent.copy(alpha = 0.14f))
            .pointerInput(Unit) { detectTapGestures(onPress = { onHold(); tryAwaitRelease(); onRelease() }) },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(Brand.accent.copy(alpha = 0.22f)), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = Brand.accent)
        }
        Text(label, color = Brand.accent, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp))
    }
}
