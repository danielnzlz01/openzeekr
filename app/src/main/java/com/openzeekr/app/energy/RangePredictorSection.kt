package com.openzeekr.app.energy

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.Deps
import com.openzeekr.app.R
import com.openzeekr.app.carbridge.CarBridgeStore
import com.openzeekr.app.carbridge.TelemetryMerger
import com.openzeekr.app.carlogs.CarLogsStore
import com.openzeekr.app.ui.CockpitCard
import com.openzeekr.app.ui.GhostButton
import com.openzeekr.app.ui.PersistentCollapsibleDrawer
import com.openzeekr.app.ui.SectionHeader
import com.openzeekr.app.ui.StudioButton
import com.openzeekr.app.ui.StudioButtonStyle
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.StudioCardTitle
import com.openzeekr.app.ui.StudioDivider
import com.openzeekr.app.ui.StudioPill
import com.openzeekr.app.ui.StudioTextField
import com.openzeekr.app.ui.UiCollapseStore
import com.openzeekr.app.ui.theme.Brand
import io.aawireless.wirelessaamanipulator.hud.AaNavHudStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Smart Range & Trip Energy Estimator card (Studio & Classic, EN + ES):
 *  - Shows Realistic Remaining Range (City / Mixed / Highway 110) side-by-side with Car est.
 *  - Surfaces live Waze / Android Auto arrival SoC % adjusted for traffic (ETA vs km), drive mode,
 *    and frequent route history whenever navigation is active.
 *  - Provides quick Current Location -> Frequent Spot estimator, interactive Frequent Routes (A -> B),
 *    and collapsible Any-Destination estimator (OSRM + Open-Meteo elevation & weather, or
 *    Share directly from Google Maps).
 */
@Composable
fun RangePredictorSection(
    deps: Deps,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val logsStore = remember(ctx) { CarLogsStore.get(ctx) }
    val logsState by logsStore.state.collectAsState()
    val appCfg by deps.config.config.collectAsState()
    val cloudStatus by deps.vehicleState.state.collectAsState()
    val cloudCtrl by deps.vehicleState.controlState.collectAsState()
    val cloudCtrlTsMs by deps.vehicleState.controlStateUpdatedAtMs.collectAsState()
    val liveCarStatus by remember(ctx) { CarBridgeStore.get(ctx).liveStatus }.collectAsState()
    val pendingShare by TripEstimateDeepLink.pending.collectAsState()

    val merged = remember(cloudStatus, liveCarStatus, cloudCtrl, cloudCtrlTsMs) {
        TelemetryMerger.merge(
            car = liveCarStatus,
            cloud = cloudStatus,
            cloudControlState = cloudCtrl,
            cloudControlStateTsMs = cloudCtrlTsMs,
        )
    }
    val curSoc = merged.soc?.value ?: liveCarStatus?.soc ?: 50
    val carRangeKm = merged.rangeKm?.value
    val curTempC = merged.outC?.value ?: 21.0
    val battKwh = logsState.tariffs.batteryCapacityKwh

    var spotsRevision by remember { mutableStateOf(0) }
    var editingSpot by remember { mutableStateOf<DiscoveredPlace?>(null) }

    val model = remember(logsState.trips, battKwh) {
        PersonalEnergyModel.fit(logsState.trips, battKwh)
    }
    val customLabels = remember(ctx, logsState.trips.size, spotsRevision) {
        FrequentPlacesEngine.loadCustomLabels(ctx)
    }
    val spotOverrides = remember(ctx, logsState.trips.size, spotsRevision) {
        FrequentPlacesEngine.loadSpotOverrides(ctx)
    }
    val hiddenSpots = remember(ctx, logsState.trips.size, spotsRevision) {
        FrequentPlacesEngine.loadHiddenSpots(ctx)
    }
    val (places, routes) = remember(logsState.trips, appCfg.sentryExclusionZones, battKwh, customLabels, spotOverrides, hiddenSpots) {
        FrequentPlacesEngine.analyze(
            trips = logsState.trips,
            trustedZones = appCfg.sentryExclusionZones,
            batteryCapacityKwh = battKwh,
            customLabels = customLabels,
            spotOverrides = spotOverrides,
            hiddenSpots = hiddenSpots,
        )
    }

    // Periodic tick while composed to refresh live Waze/AA nav status if driving
    var wazeTick by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000L)
            wazeTick++
        }
    }
    val wazeActive = remember(wazeTick) { AaNavHudStore.isNavActiveFresh() }
    val wazeArrSoc = remember(wazeTick) { AaNavHudStore.currentArrivalSocPct() }

    // Interactive what-if controls (default to learned usual settings)
    var simMode by remember(model.usualSettings.driveMode) { mutableStateOf(model.usualSettings.driveMode) }
    var simHvacOn by remember(model.usualSettings.hvacOn) { mutableStateOf(model.usualSettings.hvacOn) }
    var simHeavyTraffic by remember { mutableStateOf(false) }
    var selectedRouteIdx by remember { mutableStateOf(0) }

    // Current location -> Frequent Spot X quick estimator state
    var selectedSpotId by remember { mutableStateOf<String?>(null) }
    var spotRouteLoading by remember { mutableStateOf(false) }
    var spotRouteError by remember { mutableStateOf<String?>(null) }
    var spotRouteProfile by remember { mutableStateOf<RouteEnergyProfile?>(null) }
    val spotRouteCache = remember { mutableMapOf<String, RouteEnergyProfile>() }

    // Any-destination lookup state
    var destQuery by remember { mutableStateOf("") }
    var lookingUp by remember { mutableStateOf(false) }
    var lookupError by remember { mutableStateOf<String?>(null) }
    var customRoute by remember { mutableStateOf<RouteEnergyProfile?>(null) }

    fun resolveLiveCarCoords(): Pair<Double, Double>? {
        val mGps = merged.gps?.value
        if (mGps != null && FrequentPlacesEngine.isValidCoord(mGps.first, mGps.second)) {
            return mGps
        }
        val pos = cloudStatus?.basicVehicleStatus?.position
        val cLat = pos?.latitude
        val cLon = pos?.longitude
        if (cLat != null && cLon != null && FrequentPlacesEngine.isValidCoord(cLat, cLon)) {
            return cLat to cLon
        }
        return null
    }

    fun resolveOriginCoords(): Pair<Double, Double>? {
        resolveLiveCarCoords()?.let { return it }
        val firstZone = appCfg.sentryExclusionZones.firstOrNull { FrequentPlacesEngine.isValidCoord(it.lat, it.lng) }
        if (firstZone != null) return firstZone.lat to firstZone.lng
        val firstPlace = places.firstOrNull { FrequentPlacesEngine.isValidCoord(it.lat, it.lon) }
        if (firstPlace != null) return firstPlace.lat to firstPlace.lon
        return null
    }

    val liveCarCoords = resolveLiveCarCoords()
    val currentPlace = remember(places, liveCarCoords) {
        FrequentPlacesEngine.findPlaceContaining(places, liveCarCoords?.first, liveCarCoords?.second)
    }

    fun runSpotLookup(place: DiscoveredPlace) {
        if (!FrequentPlacesEngine.isValidCoord(place.lat, place.lon)) return
        val origin = resolveOriginCoords()
        if (origin == null) {
            selectedSpotId = place.id
            spotRouteProfile = null
            spotRouteError = ctx.getString(R.string.range_pred_gps_unavailable)
            return
        }
        selectedSpotId = place.id
        spotRouteError = null
        val cacheKey = String.format(Locale.US, "%s@%.3f,%.3f", place.id, origin.first, origin.second)
        spotRouteCache[cacheKey]?.let { cached ->
            spotRouteProfile = cached
            spotRouteLoading = false
            return
        }
        spotRouteLoading = true
        spotRouteProfile = null
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                RouteEnergyClient.fetchRouteToCoordinates(
                    originLat = origin.first,
                    originLon = origin.second,
                    destLat = place.lat,
                    destLon = place.lon,
                    destName = place.label,
                    fallbackTempC = curTempC,
                )
            }
            if (selectedSpotId != place.id) return@launch
            spotRouteLoading = false
            when (res) {
                is RouteLookupResult.Ok -> {
                    spotRouteCache[cacheKey] = res.profile
                    spotRouteProfile = res.profile
                    spotRouteError = null
                }
                is RouteLookupResult.Err -> {
                    spotRouteProfile = null
                    spotRouteError = res.message
                }
            }
        }
    }

    fun runCustomLookup(query: String) {
        val clean = query.trim()
        if (clean.isEmpty() || lookingUp) return
        val origin = resolveOriginCoords()
        if (origin == null) {
            lookupError = ctx.getString(R.string.range_pred_gps_unavailable)
            return
        }
        lookingUp = true
        lookupError = null
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                RouteEnergyClient.fetchRouteProfile(
                    originLat = origin.first,
                    originLon = origin.second,
                    queryOrShareText = clean,
                    fallbackTempC = curTempC,
                    context = ctx,
                )
            }
            lookingUp = false
            when (res) {
                is RouteLookupResult.Ok -> {
                    customRoute = res.profile
                    lookupError = null
                }
                is RouteLookupResult.Err -> {
                    lookupError = res.message
                }
            }
        }
    }

    // Consume shared Google Maps pin/link from Share Sheet
    LaunchedEffect(pendingShare?.token) {
        val req = pendingShare ?: return@LaunchedEffect
        destQuery = RouteEnergyClient.extractSearchQuery(req.queryText).ifBlank { req.queryText }
        UiCollapseStore.get(ctx).setExpanded(UiCollapseStore.KEY_TRACK_RANGE_ESTIMATOR, true)
        TripEstimateDeepLink.consume(req.token)
        runCustomLookup(req.queryText)
    }

    val rangeEst = remember(model, curSoc, curTempC, simMode, simHvacOn, battKwh) {
        model.predictRealisticRange(
            currentSocPct = curSoc,
            ambientTempC = curTempC,
            driveMode = simMode,
            hvacOn = simHvacOn,
            hvacSetTempC = model.usualSettings.hvacSetTempC,
            batteryCapacityKwh = battKwh,
        )
    }

    val pillLabel = when (model.confidence) {
        ModelConfidence.PRIOR -> stringResource(R.string.range_pred_pill_prior)
        ModelConfidence.CALIBRATING -> stringResource(R.string.range_pred_pill_calibrating, model.trainedObservations)
        ModelConfidence.PERSONALIZED -> stringResource(R.string.range_pred_pill_personalized, model.trainedObservations)
    }
    val pillColor = when (model.confidence) {
        ModelConfidence.PRIOR -> Brand.muted
        ModelConfidence.CALIBRATING -> Brand.accent
        ModelConfidence.PERSONALIZED -> Brand.good
    }

    val body: @Composable () -> Unit = {
        // 1) Live Waze / AA Navigation Banner (only shown while navigating in car!)
        if (wazeActive && wazeArrSoc != null) {
            val destLabel = AaNavHudStore.getDestinationName().ifBlank {
                String.format(Locale.US, "%.1f km", AaNavHudStore.getRemainingMeters() / 1000.0)
            }
            val etaStr = AaNavHudStore.getEtaDisplay().ifBlank { "—" }
            val effWh = AaNavHudStore.getLastEffectiveWhPerKm()
            val trafficStr = AaNavHudStore.getLastTrafficLabel().ifBlank { "Live" }
            val bannerColor = if (wazeArrSoc <= 15) Brand.crit else Brand.good
            val bShape = RoundedCornerShape(12.dp)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(bShape)
                    .background(bannerColor.copy(alpha = 0.12f))
                    .border(0.9.dp, bannerColor.copy(alpha = 0.4f), bShape)
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = stringResource(R.string.range_pred_live_waze_title),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = bannerColor,
                )
                Text(
                    text = stringResource(
                        R.string.range_pred_live_waze_fmt,
                        destLabel,
                        etaStr,
                        wazeArrSoc,
                        effWh,
                        trafficStr,
                    ),
                    fontSize = 12.sp,
                    color = Brand.text,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        // 2) Realistic Remaining Range Strip vs Car Guess-O-Meter
        Row(
            Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            RangeKpiTile(
                label = stringResource(R.string.range_pred_car_est),
                value = carRangeKm?.let { "$it km" } ?: "—",
                sub = "$curSoc%",
                tint = Brand.muted,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            RangeKpiTile(
                label = stringResource(R.string.range_pred_real_mixed),
                value = "${rangeEst.mixedKm} km",
                sub = "${rangeEst.mixedWhPerKm} Wh/km",
                tint = Brand.good,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            RangeKpiTile(
                label = stringResource(R.string.range_pred_real_hwy),
                value = "${rangeEst.highwayKm} km",
                sub = "${rangeEst.highwayWhPerKm} Wh/km",
                tint = Brand.accent,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }

        // 3) Interactive What-If Chips (Drive Mode, AC, Traffic)
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf(
                "comfort" to stringResource(R.string.range_pred_mode_comfort),
                "standard" to stringResource(R.string.range_pred_mode_standard),
                "sport" to stringResource(R.string.range_pred_mode_sport),
            ).forEach { (modeKey, label) ->
                FilterPillChip(
                    label = label,
                    selected = simMode == modeKey,
                    activeColor = if (modeKey == "sport") Brand.energy else Brand.accent,
                    onClick = { simMode = modeKey },
                )
            }
            FilterPillChip(
                label = stringResource(if (simHvacOn) R.string.range_pred_ac_on else R.string.range_pred_ac_off),
                selected = simHvacOn,
                activeColor = Brand.good,
                onClick = { simHvacOn = !simHvacOn },
            )
            FilterPillChip(
                label = stringResource(if (simHeavyTraffic) R.string.range_pred_traffic_heavy else R.string.range_pred_traffic_auto),
                selected = simHeavyTraffic,
                activeColor = Brand.energy,
                onClick = { simHeavyTraffic = !simHeavyTraffic },
            )
        }

        // 3b) Current location -> Frequent Spot X quick estimator
        val routablePlaces = remember(places) {
            places.filter { FrequentPlacesEngine.isValidCoord(it.lat, it.lon) }
        }
        if (routablePlaces.isNotEmpty()) {
            if (Brand.isStudio) StudioDivider()
            val originTitle = currentPlace?.let {
                stringResource(R.string.range_pred_from_place_title_fmt, it.label)
            } ?: stringResource(R.string.range_pred_from_current_title)
            Text(
                text = originTitle,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = Brand.text,
            )
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                routablePlaces.take(8).forEach { place ->
                    val isHere = currentPlace?.id == place.id
                    val chipLabel = if (isHere) {
                        stringResource(R.string.range_pred_spot_here_fmt, place.label)
                    } else {
                        place.label
                    }
                    FilterPillChip(
                        label = chipLabel,
                        selected = !isHere && selectedSpotId == place.id,
                        activeColor = Brand.good,
                        enabled = !isHere,
                        onClick = {
                            if (selectedSpotId == place.id && !spotRouteLoading) {
                                selectedSpotId = null
                                spotRouteProfile = null
                                spotRouteError = null
                            } else {
                                runSpotLookup(place)
                            }
                        },
                    )
                }
            }
            if (spotRouteLoading) {
                Text(
                    text = stringResource(R.string.range_pred_custom_loading),
                    fontSize = 11.5.sp,
                    color = Brand.muted,
                )
            }
            spotRouteError?.let { err ->
                Text(err, fontSize = 11.5.sp, color = Brand.crit)
            }
            spotRouteProfile?.let { sp ->
                val activeDestSpot = routablePlaces.firstOrNull { it.id == selectedSpotId }
                val matchingHist = remember(routes, currentPlace?.id, activeDestSpot?.id) {
                    if (currentPlace != null && activeDestSpot != null) {
                        routes.firstOrNull { it.originId == currentPlace.id && it.destId == activeDestSpot.id }
                    } else {
                        null
                    }
                }
                val spotPred = remember(model, sp, matchingHist, curSoc, simMode, simHvacOn, simHeavyTraffic, battKwh) {
                    model.predictTrip(
                        TripQuery(
                            distKm = sp.distKm,
                            durationSec = sp.durationSec,
                            elevGainM = sp.elevGainM,
                            elevLossM = sp.elevLossM,
                            ambientTempC = sp.ambientTempC,
                            hvacOn = simHvacOn,
                            hvacSetTempC = model.usualSettings.hvacSetTempC,
                            driveMode = simMode,
                            batteryCapacityKwh = battKwh,
                            currentSocPct = curSoc,
                            historicalRouteKwh = matchingHist?.avgKwh,
                            historicalRouteSamples = matchingHist?.tripCount ?: 0,
                            trafficOverrideHeavy = simHeavyTraffic,
                        ),
                    )
                }
                val fromLabel = currentPlace?.label ?: stringResource(R.string.range_pred_current_loc_short)
                PredictionResultBox(
                    title = "$fromLabel → ${sp.destName}",
                    meta = stringResource(
                        R.string.range_pred_route_meta_fmt,
                        sp.distKm,
                        (sp.durationSec / 60L).toInt().coerceAtLeast(1),
                        sp.elevGainM.roundToInt(),
                        sp.elevLossM.roundToInt(),
                        sp.ambientTempC,
                    ),
                    pred = spotPred,
                    onOpenInMaps = {
                        com.openzeekr.app.ui.openCarInGoogleMaps(ctx, sp.destLat, sp.destLon, sp.destName)
                    },
                )
            }
        }

        // 4) Frequent A -> B Route Quick Estimator
        if (routes.isNotEmpty()) {
            if (Brand.isStudio) StudioDivider()
            Text(
                text = stringResource(R.string.range_pred_freq_title),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = Brand.text,
            )
            val safeIdx = selectedRouteIdx.coerceIn(0, routes.lastIndex)
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                routes.take(6).forEachIndexed { idx, r ->
                    FilterPillChip(
                        label = "${r.originLabel} → ${r.destLabel} (${r.tripCount})",
                        selected = idx == safeIdx,
                        activeColor = Brand.accent,
                        onClick = { selectedRouteIdx = idx },
                    )
                }
            }
            val activeRoute = routes[safeIdx]
            val routePred = remember(model, activeRoute, curSoc, curTempC, simMode, simHvacOn, simHeavyTraffic, battKwh) {
                model.predictTrip(
                    TripQuery(
                        distKm = activeRoute.avgDistKm,
                        durationSec = activeRoute.avgDurationMin * 60L,
                        elevGainM = activeRoute.avgElevGainM,
                        elevLossM = activeRoute.avgElevLossM,
                        ambientTempC = curTempC,
                        hvacOn = simHvacOn,
                        hvacSetTempC = model.usualSettings.hvacSetTempC,
                        driveMode = simMode,
                        batteryCapacityKwh = battKwh,
                        currentSocPct = curSoc,
                        historicalRouteKwh = activeRoute.avgKwh,
                        historicalRouteSamples = activeRoute.tripCount,
                        trafficOverrideHeavy = simHeavyTraffic,
                    ),
                )
            }
            PredictionResultBox(
                title = "${activeRoute.originLabel} → ${activeRoute.destLabel}",
                meta = stringResource(
                    R.string.range_pred_route_meta_fmt,
                    activeRoute.avgDistKm,
                    activeRoute.avgDurationMin,
                    activeRoute.avgElevGainM.roundToInt(),
                    activeRoute.avgElevLossM.roundToInt(),
                    curTempC,
                ),
                pred = routePred,
            )
        } else {
            Text(
                text = stringResource(R.string.range_pred_freq_empty),
                fontSize = 11.5.sp,
                color = Brand.muted,
                lineHeight = 15.5.sp,
            )
        }

        // 5) Collapsible Any-Destination Estimator (Search or Share from Google Maps)
        PersistentCollapsibleDrawer(
            storageKey = UiCollapseStore.KEY_TRACK_RANGE_ESTIMATOR,
            title = stringResource(R.string.range_pred_custom_drawer_title),
            summary = customRoute?.let { "${it.destName} · ${String.format(Locale.US, "%.1f km", it.distKm)}" }
                ?: stringResource(R.string.range_pred_custom_drawer_summary),
            defaultExpanded = false,
        ) {
            if (Brand.isStudio) {
                StudioTextField(
                    value = destQuery,
                    onValueChange = { destQuery = it },
                    label = stringResource(R.string.range_pred_custom_hint),
                )
                StudioButton(
                    text = if (lookingUp) stringResource(R.string.range_pred_custom_loading) else stringResource(R.string.range_pred_custom_btn),
                    modifier = Modifier.fillMaxWidth(),
                    style = StudioButtonStyle.Primary,
                    enabled = destQuery.isNotBlank() && !lookingUp,
                    busy = lookingUp,
                    onClick = { runCustomLookup(destQuery) },
                )
            } else {
                OutlinedTextField(
                    value = destQuery,
                    onValueChange = { destQuery = it },
                    label = { Text(stringResource(R.string.range_pred_custom_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                GhostButton(
                    text = if (lookingUp) stringResource(R.string.range_pred_custom_loading) else stringResource(R.string.range_pred_custom_btn),
                    modifier = Modifier.fillMaxWidth(),
                    tint = Brand.accent,
                    enabled = destQuery.isNotBlank() && !lookingUp,
                    onClick = { runCustomLookup(destQuery) },
                )
            }
            lookupError?.let { err ->
                Text(err, fontSize = 11.5.sp, color = Brand.crit)
            }
            customRoute?.let { cr ->
                val customPred = remember(model, cr, curSoc, simMode, simHvacOn, simHeavyTraffic, battKwh) {
                    model.predictTrip(
                        TripQuery(
                            distKm = cr.distKm,
                            durationSec = cr.durationSec,
                            elevGainM = cr.elevGainM,
                            elevLossM = cr.elevLossM,
                            ambientTempC = cr.ambientTempC,
                            hvacOn = simHvacOn,
                            hvacSetTempC = model.usualSettings.hvacSetTempC,
                            driveMode = simMode,
                            batteryCapacityKwh = battKwh,
                            currentSocPct = curSoc,
                            trafficOverrideHeavy = simHeavyTraffic,
                        ),
                    )
                }
                PredictionResultBox(
                    title = cr.destName,
                    meta = stringResource(
                        R.string.range_pred_route_meta_fmt,
                        cr.distKm,
                        (cr.durationSec / 60L).toInt().coerceAtLeast(1),
                        cr.elevGainM.roundToInt(),
                        cr.elevLossM.roundToInt(),
                        cr.ambientTempC,
                    ),
                    pred = customPred,
                    onOpenInMaps = {
                        com.openzeekr.app.ui.openCarInGoogleMaps(ctx, cr.destLat, cr.destLon, cr.destName)
                    },
                )
            }
        }

        // 5b) Collapsible Frequent Spots Manager (rename, resize 100m-1500m, or hide without deleting trips)
        if (places.isNotEmpty() || hiddenSpots.isNotEmpty()) {
            PersistentCollapsibleDrawer(
                storageKey = UiCollapseStore.KEY_TRACK_FREQ_SPOTS,
                title = stringResource(R.string.range_pred_spots_drawer_title),
                summary = stringResource(R.string.range_pred_spots_drawer_summary, places.size),
                defaultExpanded = false,
                summaryColor = Brand.muted,
            ) {
                Text(
                    text = stringResource(R.string.range_pred_spots_hint),
                    fontSize = 11.sp,
                    color = Brand.muted,
                    lineHeight = 15.sp,
                )
                places.forEach { place ->
                    val shape = RoundedCornerShape(10.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(Brand.surface2)
                            .border(0.7.dp, Brand.cardBorder, shape)
                            .clickable { editingSpot = place }
                            .padding(start = 10.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = place.label,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Brand.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = stringResource(
                                    R.string.range_pred_spot_meta_fmt,
                                    place.visitCount,
                                    place.radiusMeters.roundToInt(),
                                ),
                                fontSize = 11.sp,
                                color = Brand.muted,
                            )
                        }
                        Text(
                            text = stringResource(R.string.range_pred_spot_edit_btn),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Brand.accent,
                        )
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable {
                                    FrequentPlacesEngine.hideSpot(ctx, place)
                                    if (selectedSpotId == place.id) {
                                        selectedSpotId = null
                                        spotRouteProfile = null
                                        spotRouteError = null
                                    }
                                    spotsRevision++
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = stringResource(R.string.range_pred_spot_hide_cd),
                                tint = Brand.muted,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
                if (hiddenSpots.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.range_pred_spots_hidden_count_fmt, hiddenSpots.size),
                            fontSize = 11.sp,
                            color = Brand.muted,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = stringResource(R.string.range_pred_spots_restore_btn),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Brand.accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    FrequentPlacesEngine.restoreAllHiddenSpots(ctx)
                                    spotsRevision++
                                }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }

        // 6) Collapsible On-Device Model Calibration Details
        val usualAcStr = stringResource(if (model.usualSettings.hvacOn) R.string.range_pred_ac_on else R.string.range_pred_ac_off)
        val modelSummary = stringResource(
            R.string.range_pred_model_summary_fmt,
            model.trainedObservations,
            model.trainedKm,
            model.usualSettings.driveMode.replaceFirstChar { it.uppercase() },
            usualAcStr,
        )
        PersistentCollapsibleDrawer(
            storageKey = UiCollapseStore.KEY_TRACK_RANGE_MODEL,
            title = stringResource(R.string.range_pred_model_drawer_title),
            summary = modelSummary,
            defaultExpanded = false,
            summaryColor = Brand.muted,
        ) {
            Text(
                text = stringResource(
                    R.string.range_pred_model_weights_fmt,
                    (model.weights[PersonalEnergyModel.IDX_BASE] * 1000.0).roundToInt(),
                    (model.weights[PersonalEnergyModel.IDX_AERO] * 1000.0).roundToInt(),
                    model.weights[PersonalEnergyModel.IDX_CLIMB],
                    model.weights[PersonalEnergyModel.IDX_DESCENT],
                    model.weights[PersonalEnergyModel.IDX_HVAC],
                    (model.weights[PersonalEnergyModel.IDX_SPORT] * 1000.0).roundToInt(),
                ),
                fontSize = 11.5.sp,
                color = Brand.muted,
                lineHeight = 16.sp,
            )
            Text(
                text = "${stringResource(R.string.range_pred_real_city)}: ${rangeEst.cityKm} km (${rangeEst.cityWhPerKm} Wh/km)",
                fontSize = 11.5.sp,
                color = Brand.text,
            )
        }
    }

    if (Brand.isStudio) {
        StudioCard(modifier) {
            StudioCardTitle(
                stringResource(R.string.range_pred_title),
                stringResource(R.string.range_pred_sub),
            ) {
                StudioPill(pillLabel, pillColor)
            }
            body()
        }
    } else {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionHeader(stringResource(R.string.range_pred_title))
                Text(pillLabel, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = pillColor)
            }
            CockpitCard {
                body()
            }
        }
    }

    editingSpot?.let { spot ->
        EditFrequentSpotDialog(
            place = spot,
            onDismiss = { editingSpot = null },
            onOpenInMaps = {
                if (FrequentPlacesEngine.isValidCoord(spot.lat, spot.lon)) {
                    com.openzeekr.app.ui.openCarInGoogleMaps(ctx, spot.lat, spot.lon, spot.label)
                }
            },
            onSave = { newLabel, newRadiusM ->
                FrequentPlacesEngine.saveSpotOverride(
                    ctx,
                    FrequentSpotOverride(
                        id = spot.id,
                        label = newLabel.ifBlank { spot.label },
                        lat = spot.lat,
                        lon = spot.lon,
                        radiusMeters = newRadiusM,
                    ),
                )
                spotsRevision++
                editingSpot = null
            },
            onReset = {
                FrequentPlacesEngine.removeSpotOverride(ctx, spot.id)
                spotsRevision++
                editingSpot = null
            },
        )
    }
}

@Composable
private fun RangeKpiTile(
    label: String,
    value: String,
    sub: String,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(tint.copy(alpha = 0.10f))
            .border(0.7.dp, tint.copy(alpha = 0.30f), shape)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            label,
            fontSize = 10.sp,
            lineHeight = 12.sp,
            color = Brand.muted,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Column(
            modifier = Modifier.padding(top = 3.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(value, fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = tint, maxLines = 1, softWrap = false)
            Text(sub, fontSize = 10.sp, color = Brand.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun FilterPillChip(
    label: String,
    selected: Boolean,
    activeColor: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(
                when {
                    !enabled -> Brand.surface2.copy(alpha = 0.55f)
                    selected -> activeColor.copy(alpha = 0.18f)
                    else -> Brand.surface2
                },
            )
            .border(
                width = if (selected && enabled) 1.dp else 0.7.dp,
                color = if (selected && enabled) activeColor else Brand.cardBorder,
                shape = shape,
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = if (selected && enabled) FontWeight.SemiBold else FontWeight.Medium,
            color = when {
                !enabled -> Brand.muted.copy(alpha = 0.65f)
                selected -> activeColor
                else -> Brand.muted
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PredictionResultBox(
    title: String,
    meta: String,
    pred: TripEnergyPrediction,
    onOpenInMaps: (() -> Unit)? = null,
) {
    val shape = RoundedCornerShape(12.dp)
    val arrColor = when {
        (pred.arrivalSocPct ?: 100) <= 10 -> Brand.crit
        (pred.arrivalSocPct ?: 100) <= 20 -> Brand.energy
        else -> Brand.good
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Brand.surface2)
            .border(0.8.dp, Brand.cardBorder, shape)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(title, fontSize = 12.5.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold, color = Brand.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(meta, fontSize = 11.sp, lineHeight = 15.sp, color = Brand.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(
            text = stringResource(R.string.range_pred_result_fmt, pred.socUsedPct, pred.kwhUsed, pred.effectiveWhPerKm),
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = Brand.accent,
        )
        if (pred.arrivalSocPct != null && pred.roundTripArrivalSocPct != null) {
            Text(
                text = stringResource(R.string.range_pred_arrival_fmt, pred.arrivalSocPct, pred.roundTripArrivalSocPct),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                color = arrColor,
            )
        }
        if (onOpenInMaps != null) {
            Text(
                text = stringResource(R.string.map_open_in_google_maps),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = Brand.accent,
                modifier = Modifier
                    .padding(top = 4.dp)
                    .clickable(onClick = onOpenInMaps),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditFrequentSpotDialog(
    place: DiscoveredPlace,
    onDismiss: () -> Unit,
    onOpenInMaps: () -> Unit,
    onSave: (label: String, radiusMeters: Double) -> Unit,
    onReset: () -> Unit,
) {
    var labelText by remember(place.id) { mutableStateOf(place.label) }
    var radiusM by remember(place.id) {
        mutableStateOf(
            FrequentPlacesEngine.sanitizeRadiusMeters(place.radiusMeters).toFloat(),
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.range_pred_spot_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = labelText,
                    onValueChange = { labelText = it.take(36) },
                    label = { Text(stringResource(R.string.range_pred_spot_name_lbl)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.range_pred_spot_radius_fmt, radiusM.roundToInt()),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.text,
                )
                Slider(
                    value = radiusM,
                    onValueChange = { raw ->
                        val snapped = ((raw / 50f).roundToInt() * 50f).coerceIn(
                            FrequentPlacesEngine.MIN_SPOT_RADIUS_M.toFloat(),
                            FrequentPlacesEngine.MAX_SPOT_RADIUS_M.toFloat(),
                        )
                        radiusM = snapped
                    },
                    valueRange = FrequentPlacesEngine.MIN_SPOT_RADIUS_M.toFloat()..FrequentPlacesEngine.MAX_SPOT_RADIUS_M.toFloat(),
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(150, 300, 600, 1000).forEach { preset ->
                        FilterPillChip(
                            label = "${preset} m",
                            selected = radiusM.roundToInt() == preset,
                            activeColor = Brand.accent,
                            onClick = { radiusM = preset.toFloat() },
                        )
                    }
                }
                if (FrequentPlacesEngine.isValidCoord(place.lat, place.lon)) {
                    Text(
                        text = stringResource(R.string.map_open_in_google_maps),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Brand.accent,
                        modifier = Modifier.clickable(onClick = onOpenInMaps),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(labelText.trim(), radiusM.toDouble()) }) {
                Text(stringResource(R.string.car_logs_save_btn))
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (place.isCustomized) {
                    TextButton(onClick = onReset) {
                        Text(stringResource(R.string.range_pred_spot_reset_btn))
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.usb_browser_close))
                }
            }
        },
    )
}
