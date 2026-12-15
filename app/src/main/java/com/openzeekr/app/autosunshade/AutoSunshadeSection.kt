package com.openzeekr.app.autosunshade

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.Deps
import com.openzeekr.app.R
import com.openzeekr.app.btautosentry.BtAutoSentryLocation
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.config.GeoZone
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.ui.CockpitCard
import com.openzeekr.app.ui.GhostButton
import com.openzeekr.app.ui.SectionHeader
import com.openzeekr.app.ui.StudioButton
import com.openzeekr.app.ui.StudioButtonStyle
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.StudioCardTitle
import com.openzeekr.app.ui.StudioDivider
import com.openzeekr.app.ui.StudioNote
import com.openzeekr.app.ui.StudioPill
import com.openzeekr.app.ui.StudioSlider
import com.openzeekr.app.ui.StudioSwitchRow
import com.openzeekr.app.ui.brandSwitchColors
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

/**
 * Self-contained Schedule-tab UI for **Auto Sunshade (Sunrise / Sunset)**.
 *
 * Renders both the Studio (`Brand.isStudio`) and Classic looks so `ScheduleScreen.kt` and
 * `ScheduleStudio.kt` each require only a single-line hook.
 */
@Composable
fun AutoSunshadeSection(
    deps: Deps,
    snackbar: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(ctx) { AutoSunshadeStore.get(ctx) }
    val cfg by store.state.collectAsState()
    val appCfg by deps.config.config.collectAsState()
    val vehicleStatus by deps.vehicleState.state.collectAsState()
    val cloudCtrl by deps.vehicleState.controlState.collectAsState()
    val cloudCtrlTsMs by deps.vehicleState.controlStateUpdatedAtMs.collectAsState()
    val trackStates by deps.commandTracker.states.collectAsState()
    val sunshadeTrack = trackStates[com.openzeekr.app.remote.CommandExecutionTracker.TargetGroup.SUNSHADE]
    val bridgeStore = remember(ctx) { com.openzeekr.app.carbridge.CarBridgeStore.get(ctx) }
    val bridgeCfg by bridgeStore.state.collectAsState()
    val liveCarStatus by bridgeStore.liveStatus.collectAsState()
    val ntfyCfg by remember(ctx) { com.openzeekr.app.sentryntfy.SentryNtfyStore.get(ctx).state }.collectAsState()

    val mergedShade = remember(liveCarStatus, vehicleStatus, cloudCtrl, cloudCtrlTsMs) {
        com.openzeekr.app.carbridge.TelemetryMerger.merge(
            car = liveCarStatus,
            cloud = vehicleStatus,
            cloudControlState = cloudCtrl,
            cloudControlStateTsMs = cloudCtrlTsMs,
        ).shadePct
    }
    val shadeSourceTag = when (mergedShade?.source) {
        com.openzeekr.app.carbridge.FieldSource.CAR_LIVE -> stringResource(R.string.telemetry_tag_live)
        com.openzeekr.app.carbridge.FieldSource.CLOUD_LIVE -> stringResource(R.string.telemetry_tag_cloud)
        com.openzeekr.app.carbridge.FieldSource.CAR_CACHED -> {
            val clock = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date(mergedShade.timestampMs))
            stringResource(R.string.telemetry_tag_park_fmt, clock)
        }
        null -> ""
    }
    val shadeStateSummary = when {
        mergedShade == null -> stringResource(R.string.sunshade_state_unknown)
        mergedShade.value <= 2 -> stringResource(R.string.sunshade_state_closed_fmt, shadeSourceTag)
        mergedShade.value >= 98 -> stringResource(R.string.sunshade_state_open_fmt, mergedShade.value, shadeSourceTag)
        else -> stringResource(R.string.sunshade_state_partial_fmt, mergedShade.value, shadeSourceTag)
    }
    val shadeStateColor = when {
        mergedShade == null -> Brand.muted
        mergedShade.value >= 98 -> Brand.good
        mergedShade.value > 2 -> Brand.accent
        else -> Brand.muted
    }
    var busyCmd by remember { mutableStateOf<Command?>(null) }
    var checkingSky by remember { mutableStateOf(false) }
    var liveSky by remember { mutableStateOf<CloudySkyClient.SkySnapshot?>(null) }
    var liveSkyError by remember { mutableStateOf<String?>(null) }
    var exactAlarmAllowed by remember(ctx) { mutableStateOf(AutoSunshadeScheduler.canScheduleExactAlarms(ctx)) }
    val collapseStore = remember(ctx) { com.openzeekr.app.ui.UiCollapseStore.get(ctx) }
    val (cloudyExpanded, toggleCloudyExpanded) = com.openzeekr.app.ui.rememberPersistentExpanded(
        com.openzeekr.app.ui.UiCollapseStore.KEY_AUTO_SUNSHADE_CLOUDY,
        false,
    )
    val (offsetsExpanded, toggleOffsetsExpanded) = com.openzeekr.app.ui.rememberPersistentExpanded(
        com.openzeekr.app.ui.UiCollapseStore.KEY_AUTO_SUNSHADE_OFFSETS,
        false,
    )

    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner, ctx) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                val nowAllowed = AutoSunshadeScheduler.canScheduleExactAlarms(ctx)
                val newlyGranted = !exactAlarmAllowed && nowAllowed
                exactAlarmAllowed = nowAllowed
                if (newlyGranted && store.current().enabled) {
                    AutoSunshadeScheduler.syncSchedule(ctx)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    fun openExactAlarmSettings() {
        val pkgUri = android.net.Uri.parse("package:${ctx.packageName}")
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            android.content.Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkgUri)
        } else {
            android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
        }.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(intent) }.onFailure {
            runCatching {
                ctx.startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }

    fun syncOffsetsToCar(@Suppress("UNUSED_PARAMETER") riseMin: Int, @Suppress("UNUSED_PARAMETER") setMin: Int) {
        if (!ntfyCfg.isConfigured) return
        bridgeStore.recomputeDirtyState(ctx)
    }

    // opportunistically cache the car's live GPS (or native phone GPS) so sunrise/sunset preview is exact.
    LaunchedEffect(vehicleStatus?.basicVehicleStatus?.position) {
        val carCoords = BtAutoSentryLocation.extractTrustedCarCoords(vehicleStatus?.basicVehicleStatus?.position)
        if (carCoords != null) {
            store.cacheLocation(carCoords.first, carCoords.second)
            if (store.current().enabled) AutoSunshadeScheduler.syncSchedule(ctx)
        } else if (store.current().cachedLat == null) {
            BtAutoSentryLocation.phoneLocation(ctx)?.let { loc ->
                store.cacheLocation(loc.latitude, loc.longitude)
                if (store.current().enabled) AutoSunshadeScheduler.syncSchedule(ctx)
            }
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        store.update { it.copy(enabled = true) }
        AutoSunshadeScheduler.syncSchedule(ctx)
        if (ntfyCfg.isConfigured) {
            bridgeStore.recomputeDirtyState(ctx)
        }
    }

    fun setEnabled(on: Boolean) {
        if (on) {
            val missing = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    !BtAutoSentryStore.hasBluetoothConnectPermission(ctx)
                ) {
                    add(Manifest.permission.BLUETOOTH_CONNECT)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    !com.openzeekr.app.resilience.AutomationStatusNotifier.canPost(ctx)
                ) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            if (missing.isNotEmpty()) {
                permLauncher.launch(missing.toTypedArray())
                return
            }
        }
        store.update { it.copy(enabled = on) }
        AutoSunshadeScheduler.syncSchedule(ctx)
        if (ntfyCfg.isConfigured) {
            bridgeStore.recomputeDirtyState(ctx)
        }
    }

    fun sendManual(cmd: Command) {
        if (busyCmd != null || sunshadeTrack is com.openzeekr.app.remote.CommandExecutionTracker.TrackState.WaitingForCar) {
            snackbar(ctx.getString(R.string.cmd_track_busy))
            return
        }
        busyCmd = cmd
        val label = ctx.getString(
            if (cmd == Command.SUNSHADE_OPEN) R.string.vehicle_cmd_sunshade_open
            else R.string.vehicle_cmd_sunshade_close,
        )
        scope.launch {
            val bridgeOutcome = tryLocalSunshadeBridge(
                ctx = ctx,
                cmd = cmd,
                onAttempting = { snackbar(ctx.getString(R.string.auto_sunshade_manual_trying_car, label)) },
            )
            when (bridgeOutcome) {
                LocalSunshadeBridgeOutcome.CONFIRMED -> {
                    busyCmd = null
                    snackbar(ctx.getString(R.string.auto_sunshade_manual_car_ok, label))
                    return@launch
                }
                LocalSunshadeBridgeOutcome.QUEUED_IN_CAR -> {
                    busyCmd = null
                    snackbar(ctx.getString(R.string.auto_sunshade_manual_car_queued, label))
                    return@launch
                }
                LocalSunshadeBridgeOutcome.FALLBACK_TO_CLOUD -> Unit
            }

            val res = deps.commandTracker.sendFromUi(
                cmd = cmd,
                trigger = "manual_schedule_tab",
                onWaitingForCar = {
                    snackbar(ctx.getString(R.string.cmd_track_waiting_snackbar, label))
                },
                onSettled = { outcome ->
                    when (outcome) {
                        is com.openzeekr.app.remote.CommandExecutionTracker.ExecutionOutcome.Confirmed -> {
                            snackbar(ctx.getString(R.string.cmd_track_confirmed_snackbar, label))
                        }
                        is com.openzeekr.app.remote.CommandExecutionTracker.ExecutionOutcome.Failed -> {
                            snackbar(ctx.getString(R.string.cmd_track_failed_snackbar, label, outcome.reason))
                        }
                    }
                },
            )
            busyCmd = null
            if (res is CallResult.Err) {
                snackbar(res.message)
            }
        }
    }

    fun checkSkyNow() {
        if (checkingSky) return
        checkingSky = true
        liveSkyError = null
        scope.launch {
            val coords = BtAutoSentryLocation.extractTrustedCarCoords(vehicleStatus?.basicVehicleStatus?.position)
                ?: store.current().let { c ->
                    if (c.cachedLat != null && c.cachedLon != null) c.cachedLat to c.cachedLon else null
                }
                ?: BtAutoSentryLocation.phoneLocation(ctx)?.let { loc ->
                    if (SolarCalculator.isValidCoordinate(loc.latitude, loc.longitude)) {
                        store.cacheLocation(loc.latitude, loc.longitude)
                        loc.latitude to loc.longitude
                    } else {
                        null
                    }
                }
            if (coords == null) {
                checkingSky = false
                liveSkyError = ctx.getString(R.string.auto_sunshade_cloudy_no_gps)
                return@launch
            }
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                CloudySkyClient.fetchCurrentSkyResult(coords.first, coords.second)
            }
            checkingSky = false
            when (result) {
                is CloudySkyClient.SkyFetchResult.Ok -> {
                    liveSky = result.snapshot
                    liveSkyError = null
                }
                is CloudySkyClient.SkyFetchResult.Err -> {
                    liveSkyError = ctx.getString(R.string.auto_sunshade_cloudy_fetch_err_detail, result.reason)
                }
            }
        }
    }

    LaunchedEffect(liveCarStatus?.lat, liveCarStatus?.lon, vehicleStatus?.basicVehicleStatus?.position) {
        val freshLatLon = liveCarStatus?.let { st ->
            if (st.lat != null && st.lon != null && SolarCalculator.isValidCoordinate(st.lat, st.lon)) {
                st.lat to st.lon
            } else {
                null
            }
        } ?: BtAutoSentryLocation.extractTrustedCarCoords(vehicleStatus?.basicVehicleStatus?.position)
            ?: BtAutoSentryLocation.phoneLocation(ctx)?.let { loc ->
                if (SolarCalculator.isValidCoordinate(loc.latitude, loc.longitude)) {
                    loc.latitude to loc.longitude
                } else {
                    null
                }
            }
        if (freshLatLon != null) {
            store.cacheLocation(freshLatLon.first, freshLatLon.second)
        }
    }

    val now = remember(cfg.cachedLat, cfg.cachedLon, cfg.amCloseElevDeg, cfg.pmOpenElevDeg, cfg.enabled) {
        ZonedDateTime.now()
    }
    val activeLat = liveCarStatus?.lat?.takeIf { liveCarStatus?.lon != null && SolarCalculator.isValidCoordinate(it, liveCarStatus!!.lon!!) }
        ?: cfg.cachedLat ?: Double.NaN
    val activeLon = liveCarStatus?.lon?.takeIf { liveCarStatus?.lat != null && SolarCalculator.isValidCoordinate(liveCarStatus!!.lat!!, it) }
        ?: cfg.cachedLon ?: Double.NaN
    val solar = remember(now, activeLat, activeLon, cfg.amCloseElevDeg, cfg.pmOpenElevDeg) {
        SolarCalculator.evaluateByElevation(
            now = now,
            latDeg = activeLat,
            lonDeg = activeLon,
            amCloseElevDeg = cfg.amCloseElevDeg,
            pmOpenElevDeg = cfg.pmOpenElevDeg,
        )
    }
    val sunPos = remember(now, activeLat, activeLon) {
        SolarCalculator.currentSunPosition(now = now, latDeg = activeLat, lonDeg = activeLon)
    }
    val timeFmt = remember { DateTimeFormatter.ofPattern("HH:mm") }
    val riseStr = solar.today.sunrise.format(timeFmt)
    val setStr = solar.today.sunset.format(timeFmt)
    val offsetsSummary = "AM ${formatElevChip(cfg.amCloseElevDeg)} ($riseStr) · PM ${formatElevChip(cfg.pmOpenElevDeg)} ($setStr)"
    val cloudySummary = "≥ ${cfg.cloudyMinCoverPct}%" + if (cfg.cloudySkipHotCabin) " · ≤ ${cfg.cloudyMaxCabinTempC}°C" else ""
    val nextActionStr = stringResource(
        if (solar.nextEvent.action == SolarCalculator.SunshadeAction.OPEN) {
            R.string.auto_sunshade_next_open
        } else {
            R.string.auto_sunshade_next_close
        },
        solar.nextEvent.triggerAt.format(timeFmt),
    )

    if (Brand.isStudio) {
        StudioCard(modifier) {
            StudioCardTitle(
                stringResource(R.string.auto_sunshade_title),
                stringResource(R.string.auto_sunshade_sub),
            ) {
                StudioPill(
                    stringResource(if (cfg.enabled) R.string.vehicle_state_on else R.string.sec_off),
                    if (cfg.enabled) Brand.good else Brand.muted,
                )
            }

            // Today's solar window preview (Sunrise -> Close, Sunset -> Open)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SolarTimeTile(
                    label = stringResource(R.string.auto_sunshade_sunrise_close),
                    time = riseStr,
                    active = cfg.enabled && solar.desiredAction == SolarCalculator.SunshadeAction.CLOSE,
                    modifier = Modifier.weight(1f),
                )
                SolarTimeTile(
                    label = stringResource(R.string.auto_sunshade_sunset_open),
                    time = setStr,
                    active = cfg.enabled && solar.desiredAction == SolarCalculator.SunshadeAction.OPEN,
                    modifier = Modifier.weight(1f),
                )
            }

            StudioSwitchRow(
                title = stringResource(R.string.auto_sunshade_toggle),
                checked = cfg.enabled,
                subtitle = if (cfg.enabled) nextActionStr else null,
                onCheckedChange = ::setEnabled,
            )

            if (cfg.enabled) {
                if (!exactAlarmAllowed) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Brand.energy.copy(alpha = 0.12f))
                            .border(1.dp, Brand.energy.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                stringResource(R.string.auto_sunshade_exact_alarm_title),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Brand.energy,
                            )
                            Text(
                                stringResource(R.string.auto_sunshade_exact_alarm_sub),
                                fontSize = 11.sp,
                                color = Brand.muted,
                                lineHeight = 14.5.sp,
                            )
                        }
                        StudioButton(
                            text = stringResource(R.string.auto_sunshade_exact_alarm_btn),
                            style = StudioButtonStyle.Tonal,
                            onClick = ::openExactAlarmSettings,
                        )
                    }
                }
                StudioDivider()
                StudioSwitchRow(
                    title = stringResource(R.string.auto_sunshade_in_car_title),
                    checked = cfg.managedInCarByShortcut,
                    subtitle = stringResource(R.string.auto_sunshade_in_car_sub),
                    onCheckedChange = { on ->
                        store.update { it.copy(managedInCarByShortcut = on) }
                    },
                )
                if (!cfg.managedInCarByShortcut) {
                    StudioDivider()
                    StudioSwitchRow(
                        title = stringResource(R.string.auto_sunshade_bt_title),
                        checked = cfg.btCatchUpEnabled,
                        subtitle = stringResource(R.string.auto_sunshade_bt_sub),
                        onCheckedChange = { on -> store.update { it.copy(btCatchUpEnabled = on) } },
                    )
                }
                StudioDivider()
                StudioSwitchRow(
                    title = stringResource(R.string.auto_sunshade_cloudy_title),
                    checked = cfg.cloudyDayOpenEnabled,
                    subtitle = stringResource(R.string.auto_sunshade_cloudy_sub),
                    onCheckedChange = { on ->
                        store.update { it.copy(cloudyDayOpenEnabled = on) }
                        if (on) collapseStore.setExpanded(com.openzeekr.app.ui.UiCollapseStore.KEY_AUTO_SUNSHADE_CLOUDY, true)
                    },
                )
                if (cfg.cloudyDayOpenEnabled) {
                    com.openzeekr.app.ui.CollapsibleTuningDrawer(
                        title = stringResource(R.string.sunshade_cloudy_drawer_title),
                        summary = cloudySummary,
                        expanded = cloudyExpanded,
                        onToggle = toggleCloudyExpanded,
                    ) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    stringResource(R.string.auto_sunshade_cloudy_thresh_label, cfg.cloudyMinCoverPct),
                                    fontSize = 12.5.sp,
                                    color = Brand.muted,
                                )
                                Text(
                                    "${cfg.cloudyMinCoverPct}%",
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Brand.accent,
                                )
                            }
                            StudioSlider(
                                value = cfg.cloudyMinCoverPct.toFloat(),
                                onValueChange = { v ->
                                    val snapped = ((v / 5f).roundToInt() * 5)
                                        .coerceIn(AutoSunshadeStore.MIN_CLOUDY_PCT, AutoSunshadeStore.MAX_CLOUDY_PCT)
                                    store.update { it.copy(cloudyMinCoverPct = snapped) }
                                },
                                valueRange = AutoSunshadeStore.MIN_CLOUDY_PCT.toFloat()..AutoSunshadeStore.MAX_CLOUDY_PCT.toFloat(),
                                steps = 5,
                            )
                        }
                        SkyCalibrationBlock(
                            liveSky = liveSky,
                            liveSkyError = liveSkyError,
                            checkingSky = checkingSky,
                            currentThresholdPct = cfg.cloudyMinCoverPct,
                            isStudio = true,
                            onCheckNow = ::checkSkyNow,
                            onSnapThreshold = { pct -> store.update { it.copy(cloudyMinCoverPct = pct) } },
                        )
                        StudioSwitchRow(
                            title = stringResource(R.string.auto_sunshade_cloudy_hot_title, cfg.cloudyMaxCabinTempC),
                            checked = cfg.cloudySkipHotCabin,
                            subtitle = stringResource(R.string.auto_sunshade_cloudy_hot_sub),
                            onCheckedChange = { on -> store.update { it.copy(cloudySkipHotCabin = on) } },
                        )
                    }
                }
                StudioDivider()
                StudioSwitchRow(
                    title = stringResource(R.string.auto_sunshade_trusted_title),
                    checked = cfg.skipTrustedAreas,
                    subtitle = stringResource(R.string.auto_sunshade_trusted_sub),
                    onCheckedChange = { on ->
                        store.update { it.copy(skipTrustedAreas = on) }
                        if (ntfyCfg.isConfigured) bridgeStore.recomputeDirtyState(ctx)
                    },
                )
                StudioDivider()
                com.openzeekr.app.ui.CollapsibleTuningDrawer(
                    title = stringResource(R.string.sunshade_offsets_drawer_title),
                    summary = offsetsSummary,
                    expanded = offsetsExpanded,
                    onToggle = toggleOffsetsExpanded,
                ) {
                    SunAngleTuningContent(
                        amCloseElevDeg = cfg.amCloseElevDeg,
                        pmOpenElevDeg = cfg.pmOpenElevDeg,
                        riseStr = riseStr,
                        setStr = setStr,
                        sunPos = sunPos,
                        useStudioControls = true,
                        onAmChange = { deg ->
                            val next = store.update { it.copy(amCloseElevDeg = deg) }
                            syncOffsetsToCar(next.amCloseElevDeg, next.pmOpenElevDeg)
                        },
                        onPmChange = { deg ->
                            val next = store.update { it.copy(pmOpenElevDeg = deg) }
                            syncOffsetsToCar(next.amCloseElevDeg, next.pmOpenElevDeg)
                        },
                        onCommit = {
                            AutoSunshadeScheduler.syncSchedule(ctx)
                            val cur = store.current()
                            syncOffsetsToCar(cur.amCloseElevDeg, cur.pmOpenElevDeg)
                        },
                        onCalibrateSave = { isMorning, deg ->
                            val next = store.update {
                                if (isMorning) it.copy(amCloseElevDeg = deg) else it.copy(pmOpenElevDeg = deg)
                            }
                            AutoSunshadeScheduler.syncSchedule(ctx)
                            syncOffsetsToCar(next.amCloseElevDeg, next.pmOpenElevDeg)
                            snackbar(
                                ctx.getString(
                                    if (isMorning) R.string.auto_sunshade_calib_saved_am else R.string.auto_sunshade_calib_saved_pm,
                                    deg,
                                ),
                            )
                        },
                    )
                }

                if (ntfyCfg.isConfigured) {
                    val syncColor = when {
                        bridgeCfg.syncingNow -> Brand.accent
                        bridgeCfg.pendingSync -> Brand.energy
                        bridgeCfg.isSynced -> Brand.good
                        else -> Brand.muted
                    }
                    Text(
                        text = com.openzeekr.app.ui.syncDetailLine(bridgeCfg),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = syncColor,
                    )
                }

                if (solar.today.fallbackUsed) {
                    StudioNote(stringResource(R.string.auto_sunshade_fallback_coords_note), icon = Icons.Outlined.WbSunny)
                }
                if (cfg.lastActionSummary.isNotBlank()) {
                    Text(
                        stringResource(R.string.auto_sunshade_last_run, cfg.lastActionSummary),
                        fontSize = 11.5.sp,
                        color = Brand.muted,
                    )
                }
                SunshadeTrackStatusLine(sunshadeTrack)

                val waitingCar = sunshadeTrack is com.openzeekr.app.remote.CommandExecutionTracker.TrackState.WaitingForCar
                com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                    storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_AUTO_SUNSHADE_MANUAL,
                    title = stringResource(R.string.sunshade_manual_drawer_title),
                    summary = shadeStateSummary,
                    defaultExpanded = false,
                    summaryColor = shadeStateColor,
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StudioButton(
                            text = stringResource(R.string.auto_sunshade_test_open),
                            modifier = Modifier.weight(1f),
                            style = StudioButtonStyle.Tonal,
                            enabled = !waitingCar,
                            busy = busyCmd == Command.SUNSHADE_OPEN ||
                                (waitingCar && sunshadeTrack?.command == Command.SUNSHADE_OPEN),
                            onClick = { sendManual(Command.SUNSHADE_OPEN) },
                        )
                        StudioButton(
                            text = stringResource(R.string.auto_sunshade_test_close),
                            modifier = Modifier.weight(1f),
                            style = StudioButtonStyle.Tonal,
                            enabled = !waitingCar,
                            busy = busyCmd == Command.SUNSHADE_CLOSE ||
                                (waitingCar && sunshadeTrack?.command == Command.SUNSHADE_CLOSE),
                            onClick = { sendManual(Command.SUNSHADE_CLOSE) },
                        )
                    }
                }
            }
        }
    } else {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeader(stringResource(R.string.auto_sunshade_title))
            CockpitCard {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.auto_sunshade_toggle), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (cfg.enabled) nextActionStr else stringResource(R.string.auto_sunshade_sub),
                            color = Brand.muted,
                            fontSize = 11.5.sp,
                        )
                    }
                    Switch(checked = cfg.enabled, onCheckedChange = ::setEnabled, colors = brandSwitchColors(Brand.good))
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SolarTimeTile(
                        label = stringResource(R.string.auto_sunshade_sunrise_close),
                        time = riseStr,
                        active = cfg.enabled && solar.desiredAction == SolarCalculator.SunshadeAction.CLOSE,
                        modifier = Modifier.weight(1f),
                    )
                    SolarTimeTile(
                        label = stringResource(R.string.auto_sunshade_sunset_open),
                        time = setStr,
                        active = cfg.enabled && solar.desiredAction == SolarCalculator.SunshadeAction.OPEN,
                        modifier = Modifier.weight(1f),
                    )
                }

                if (cfg.enabled) {
                    if (!exactAlarmAllowed) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Brand.energy.copy(alpha = 0.12f))
                                .border(1.dp, Brand.energy.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    stringResource(R.string.auto_sunshade_exact_alarm_title),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Brand.energy,
                                )
                                Text(
                                    stringResource(R.string.auto_sunshade_exact_alarm_sub),
                                    fontSize = 11.sp,
                                    color = Brand.muted,
                                )
                            }
                            GhostButton(
                                text = stringResource(R.string.auto_sunshade_exact_alarm_btn),
                                onClick = ::openExactAlarmSettings,
                            )
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.auto_sunshade_in_car_title), fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                            Text(stringResource(R.string.auto_sunshade_in_car_sub), color = Brand.muted, fontSize = 11.sp)
                        }
                        Switch(
                            checked = cfg.managedInCarByShortcut,
                            onCheckedChange = { on ->
                                val next = store.update { it.copy(managedInCarByShortcut = on) }
                                if (on) syncOffsetsToCar(next.amCloseElevDeg, next.pmOpenElevDeg)
                            },
                            colors = brandSwitchColors(),
                        )
                    }
                    if (!cfg.managedInCarByShortcut) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.auto_sunshade_bt_title), fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                                Text(stringResource(R.string.auto_sunshade_bt_sub), color = Brand.muted, fontSize = 11.sp)
                            }
                            Switch(
                                checked = cfg.btCatchUpEnabled,
                                onCheckedChange = { on -> store.update { it.copy(btCatchUpEnabled = on) } },
                                colors = brandSwitchColors(),
                            )
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.auto_sunshade_cloudy_title), fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                            Text(stringResource(R.string.auto_sunshade_cloudy_sub), color = Brand.muted, fontSize = 11.sp)
                        }
                        Switch(
                            checked = cfg.cloudyDayOpenEnabled,
                            onCheckedChange = { on ->
                                store.update { it.copy(cloudyDayOpenEnabled = on) }
                                if (on) collapseStore.setExpanded(com.openzeekr.app.ui.UiCollapseStore.KEY_AUTO_SUNSHADE_CLOUDY, true)
                            },
                            colors = brandSwitchColors(),
                        )
                    }
                    if (cfg.cloudyDayOpenEnabled) {
                        com.openzeekr.app.ui.CollapsibleTuningDrawer(
                            title = stringResource(R.string.sunshade_cloudy_drawer_title),
                            summary = cloudySummary,
                            expanded = cloudyExpanded,
                            onToggle = toggleCloudyExpanded,
                        ) {
                            Text(
                                stringResource(R.string.auto_sunshade_cloudy_thresh_label, cfg.cloudyMinCoverPct),
                                fontSize = 12.sp,
                                color = Brand.muted,
                            )
                            Slider(
                                value = cfg.cloudyMinCoverPct.toFloat(),
                                onValueChange = { v ->
                                    val snapped = ((v / 5f).roundToInt() * 5)
                                        .coerceIn(AutoSunshadeStore.MIN_CLOUDY_PCT, AutoSunshadeStore.MAX_CLOUDY_PCT)
                                    store.update { it.copy(cloudyMinCoverPct = snapped) }
                                },
                                valueRange = AutoSunshadeStore.MIN_CLOUDY_PCT.toFloat()..AutoSunshadeStore.MAX_CLOUDY_PCT.toFloat(),
                                steps = 5,
                            )
                            SkyCalibrationBlock(
                                liveSky = liveSky,
                                liveSkyError = liveSkyError,
                                checkingSky = checkingSky,
                                currentThresholdPct = cfg.cloudyMinCoverPct,
                                isStudio = false,
                                onCheckNow = ::checkSkyNow,
                                onSnapThreshold = { pct -> store.update { it.copy(cloudyMinCoverPct = pct) } },
                            )
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        stringResource(R.string.auto_sunshade_cloudy_hot_title, cfg.cloudyMaxCabinTempC),
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(stringResource(R.string.auto_sunshade_cloudy_hot_sub), color = Brand.muted, fontSize = 11.sp)
                                }
                                Switch(
                                    checked = cfg.cloudySkipHotCabin,
                                    onCheckedChange = { on -> store.update { it.copy(cloudySkipHotCabin = on) } },
                                    colors = brandSwitchColors(),
                                )
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.auto_sunshade_trusted_title), fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                            Text(stringResource(R.string.auto_sunshade_trusted_sub), color = Brand.muted, fontSize = 11.sp)
                        }
                        Switch(
                            checked = cfg.skipTrustedAreas,
                            onCheckedChange = { on ->
                                store.update { it.copy(skipTrustedAreas = on) }
                                if (ntfyCfg.isConfigured) bridgeStore.recomputeDirtyState(ctx)
                            },
                            colors = brandSwitchColors(),
                        )
                    }
                    com.openzeekr.app.ui.CollapsibleTuningDrawer(
                        title = stringResource(R.string.sunshade_offsets_drawer_title),
                        summary = offsetsSummary,
                        expanded = offsetsExpanded,
                        onToggle = toggleOffsetsExpanded,
                    ) {
                        SunAngleTuningContent(
                            amCloseElevDeg = cfg.amCloseElevDeg,
                            pmOpenElevDeg = cfg.pmOpenElevDeg,
                            riseStr = riseStr,
                            setStr = setStr,
                            sunPos = sunPos,
                            useStudioControls = false,
                            onAmChange = { deg ->
                                val next = store.update { it.copy(amCloseElevDeg = deg) }
                                syncOffsetsToCar(next.amCloseElevDeg, next.pmOpenElevDeg)
                            },
                            onPmChange = { deg ->
                                val next = store.update { it.copy(pmOpenElevDeg = deg) }
                                syncOffsetsToCar(next.amCloseElevDeg, next.pmOpenElevDeg)
                            },
                            onCommit = {
                                AutoSunshadeScheduler.syncSchedule(ctx)
                                val cur = store.current()
                                syncOffsetsToCar(cur.amCloseElevDeg, cur.pmOpenElevDeg)
                            },
                            onCalibrateSave = { isMorning, deg ->
                                val next = store.update {
                                    if (isMorning) it.copy(amCloseElevDeg = deg) else it.copy(pmOpenElevDeg = deg)
                                }
                                AutoSunshadeScheduler.syncSchedule(ctx)
                                syncOffsetsToCar(next.amCloseElevDeg, next.pmOpenElevDeg)
                                snackbar(
                                    ctx.getString(
                                        if (isMorning) R.string.auto_sunshade_calib_saved_am else R.string.auto_sunshade_calib_saved_pm,
                                        deg,
                                    ),
                                )
                            },
                        )
                    }
                    if (ntfyCfg.isConfigured) {
                        val syncColor = when {
                            bridgeCfg.syncingNow -> Brand.accent
                            bridgeCfg.pendingSync -> Brand.energy
                            bridgeCfg.isSynced -> Brand.good
                            else -> Brand.muted
                        }
                        Text(
                            text = com.openzeekr.app.ui.syncDetailLine(bridgeCfg),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = syncColor,
                        )
                    }
                    if (cfg.lastActionSummary.isNotBlank()) {
                        Text(
                            stringResource(R.string.auto_sunshade_last_run, cfg.lastActionSummary),
                            fontSize = 11.sp,
                            color = Brand.muted,
                        )
                    }
                    SunshadeTrackStatusLine(sunshadeTrack)
                    val classicWaiting = busyCmd != null ||
                        sunshadeTrack is com.openzeekr.app.remote.CommandExecutionTracker.TrackState.WaitingForCar
                    com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                        storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_AUTO_SUNSHADE_MANUAL,
                        title = stringResource(R.string.sunshade_manual_drawer_title),
                        summary = shadeStateSummary,
                        defaultExpanded = false,
                        summaryColor = shadeStateColor,
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GhostButton(
                                stringResource(R.string.auto_sunshade_test_open),
                                Modifier.weight(1f),
                                enabled = !classicWaiting,
                            ) {
                                sendManual(Command.SUNSHADE_OPEN)
                            }
                            GhostButton(
                                stringResource(R.string.auto_sunshade_test_close),
                                Modifier.weight(1f),
                                enabled = !classicWaiting,
                                tint = Brand.good,
                            ) {
                                sendManual(Command.SUNSHADE_CLOSE)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SolarTimeTile(
    label: String,
    time: String,
    active: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (active) Brand.tint(Brand.accent) else Brand.surface2)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(label, fontSize = 11.5.sp, color = Brand.muted, maxLines = 1)
        Text(
            time,
            fontFamily = Brand.display,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            color = if (active) Brand.text else Brand.muted,
        )
    }
}

@Composable
private fun SkyCalibrationBlock(
    liveSky: CloudySkyClient.SkySnapshot?,
    liveSkyError: String?,
    checkingSky: Boolean,
    currentThresholdPct: Int,
    isStudio: Boolean,
    onCheckNow: () -> Unit,
    onSnapThreshold: (Int) -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val suggestedPct = liveSky?.let { snap ->
            val sunBlocked = snap.directRadiationWm2 != null &&
                snap.directRadiationWm2 > CloudySkyClient.MAX_DIRECT_SUN_WM2
            if (sunBlocked) null else CloudySkyClient.suggestedSliderThreshold(snap.cloudCoverPct)
        }?.takeIf { it != currentThresholdPct }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val checkLabel = stringResource(
                if (checkingSky) R.string.auto_sunshade_cloudy_checking
                else R.string.auto_sunshade_cloudy_check_btn,
            )
            if (isStudio) {
                StudioButton(
                    text = checkLabel,
                    modifier = Modifier.weight(1f),
                    style = StudioButtonStyle.Tonal,
                    busy = checkingSky,
                    onClick = onCheckNow,
                )
                if (suggestedPct != null) {
                    StudioButton(
                        text = stringResource(R.string.auto_sunshade_cloudy_snap_btn, suggestedPct),
                        modifier = Modifier.weight(1f),
                        style = StudioButtonStyle.Tonal,
                        onClick = { onSnapThreshold(suggestedPct) },
                    )
                }
            } else {
                GhostButton(checkLabel, Modifier.weight(1f), onClick = onCheckNow)
                if (suggestedPct != null) {
                    GhostButton(
                        stringResource(R.string.auto_sunshade_cloudy_snap_btn, suggestedPct),
                        Modifier.weight(1f),
                        tint = Brand.accent,
                    ) { onSnapThreshold(suggestedPct) }
                }
            }
        }

        if (liveSkyError != null) {
            Text(liveSkyError, fontSize = 11.5.sp, color = Brand.energy)
        } else if (liveSky != null) {
            val wouldOpen = CloudySkyClient.isSkyCloudyForOpen(liveSky, currentThresholdPct)
            val lowFluxOpen = CloudySkyClient.isLowDirectFluxHazeOpen(liveSky) &&
                liveSky.cloudCoverPct < currentThresholdPct
            val sunStr = liveSky.directRadiationWm2?.let { "${it.roundToInt()} W/m²" } ?: "—"
            val condLabel = CloudySkyClient.wmoConditionLabel(liveSky.weatherCode)
            val sunTooStrong = liveSky.directRadiationWm2 != null &&
                liveSky.directRadiationWm2 > CloudySkyClient.MAX_DIRECT_SUN_WM2
            val verdictText = when {
                wouldOpen && lowFluxOpen -> stringResource(
                    R.string.auto_sunshade_cloudy_verdict_open_flux,
                    liveSky.directRadiationWm2!!.roundToInt(),
                )
                wouldOpen -> stringResource(R.string.auto_sunshade_cloudy_verdict_open, currentThresholdPct)
                sunTooStrong -> stringResource(
                    R.string.auto_sunshade_cloudy_verdict_closed_sun,
                    liveSky.directRadiationWm2!!.roundToInt(),
                )
                else -> stringResource(R.string.auto_sunshade_cloudy_verdict_closed_pct, currentThresholdPct)
            }
            Column(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (wouldOpen) Brand.tint(Brand.good) else Brand.surface2)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    stringResource(
                        R.string.auto_sunshade_cloudy_live_metrics,
                        liveSky.cloudCoverPct,
                        condLabel,
                        sunStr,
                    ),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.text,
                )
                Text(
                    verdictText,
                    fontSize = 11.5.sp,
                    color = if (wouldOpen) Brand.good else Brand.muted,
                )
            }
        }
    }
}

@Composable
private fun SunshadeTrackStatusLine(track: com.openzeekr.app.remote.CommandExecutionTracker.TrackState?) {
    when (track) {
        is com.openzeekr.app.remote.CommandExecutionTracker.TrackState.WaitingForCar -> {
            Text(
                stringResource(R.string.cmd_track_waiting_inline, track.command.title),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = Brand.accent,
            )
        }
        is com.openzeekr.app.remote.CommandExecutionTracker.TrackState.Confirmed -> {
            val sec = (track.latencyMs / 1000L).coerceAtLeast(1L)
            Text(
                stringResource(R.string.cmd_track_confirmed_inline, track.command.title, sec),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = Brand.good,
            )
        }
        is com.openzeekr.app.remote.CommandExecutionTracker.TrackState.Failed -> {
            Text(
                stringResource(R.string.cmd_track_failed_inline, track.command.title, track.reason),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = Brand.crit,
            )
        }
        null -> {}
    }
}

@Composable
private fun SunAngleTuningContent(
    amCloseElevDeg: Int,
    pmOpenElevDeg: Int,
    riseStr: String,
    setStr: String,
    sunPos: SolarCalculator.SunPosition,
    useStudioControls: Boolean,
    onAmChange: (Int) -> Unit,
    onPmChange: (Int) -> Unit,
    onCommit: () -> Unit,
    onCalibrateSave: (isMorning: Boolean, deg: Int) -> Unit,
) {
    // Live GPS sun elevation readback + explicit manual 1-tap calibration (never auto-saved!)
    if (!sunPos.fallbackUsed && !sunPos.elevationDeg.isNaN()) {
        val elevRounded = sunPos.elevationDeg.roundToInt()
        val liveLabel = when {
            sunPos.elevationDeg < 0.0 -> stringResource(R.string.auto_sunshade_sun_now_night, sunPos.elevationDeg)
            sunPos.isMorning -> stringResource(R.string.auto_sunshade_sun_now_am, sunPos.elevationDeg)
            else -> stringResource(R.string.auto_sunshade_sun_now_pm, sunPos.elevationDeg)
        }
        val canCalibrateNow = elevRounded in SolarCalculator.MIN_ELEV_DEG..SolarCalculator.MAX_ELEV_DEG
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Brand.surface2)
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(liveLabel, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Brand.text)
            Text(stringResource(R.string.auto_sunshade_calib_hint), fontSize = 11.sp, color = Brand.muted)
            if (canCalibrateNow) {
                val btnLabel = stringResource(
                    if (sunPos.isMorning) R.string.auto_sunshade_calib_save_am else R.string.auto_sunshade_calib_save_pm,
                    elevRounded,
                )
                if (useStudioControls) {
                    StudioButton(
                        text = btnLabel,
                        onClick = { onCalibrateSave(sunPos.isMorning, elevRounded) },
                        style = StudioButtonStyle.Primary,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    GhostButton(
                        text = btnLabel,
                        modifier = Modifier.fillMaxWidth(),
                        tint = Brand.accent,
                        onClick = { onCalibrateSave(sunPos.isMorning, elevRounded) },
                    )
                }
            } else if (elevRounded > SolarCalculator.MAX_ELEV_DEG) {
                Text(
                    stringResource(R.string.auto_sunshade_calib_too_high, elevRounded),
                    fontSize = 11.sp,
                    color = Brand.muted,
                )
            }
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                stringResource(R.string.auto_sunshade_sunrise_offset_label, formatElevLabel(amCloseElevDeg, morning = true)),
                fontSize = 12.sp,
                color = Brand.muted,
            )
            Text(riseStr, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Brand.text)
        }
        if (useStudioControls) {
            StudioSlider(
                value = amCloseElevDeg.toFloat(),
                onValueChange = { v -> onAmChange(v.roundToInt().coerceIn(SolarCalculator.MIN_ELEV_DEG, SolarCalculator.MAX_ELEV_DEG)) },
                onValueChangeFinished = onCommit,
                valueRange = SolarCalculator.MIN_ELEV_DEG.toFloat()..SolarCalculator.MAX_ELEV_DEG.toFloat(),
                steps = SolarCalculator.MAX_ELEV_DEG - SolarCalculator.MIN_ELEV_DEG - 1,
            )
        } else {
            Slider(
                value = amCloseElevDeg.toFloat(),
                onValueChange = { v -> onAmChange(v.roundToInt().coerceIn(SolarCalculator.MIN_ELEV_DEG, SolarCalculator.MAX_ELEV_DEG)) },
                onValueChangeFinished = onCommit,
                valueRange = SolarCalculator.MIN_ELEV_DEG.toFloat()..SolarCalculator.MAX_ELEV_DEG.toFloat(),
                steps = SolarCalculator.MAX_ELEV_DEG - SolarCalculator.MIN_ELEV_DEG - 1,
            )
        }
        ElevPresetChipsRow(
            selectedDeg = amCloseElevDeg,
            onSelect = { deg ->
                onAmChange(deg)
                onCommit()
            },
        )
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                stringResource(R.string.auto_sunshade_sunset_offset_label, formatElevLabel(pmOpenElevDeg, morning = false)),
                fontSize = 12.sp,
                color = Brand.muted,
            )
            Text(setStr, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Brand.text)
        }
        if (useStudioControls) {
            StudioSlider(
                value = pmOpenElevDeg.toFloat(),
                onValueChange = { v -> onPmChange(v.roundToInt().coerceIn(SolarCalculator.MIN_ELEV_DEG, SolarCalculator.MAX_ELEV_DEG)) },
                onValueChangeFinished = onCommit,
                valueRange = SolarCalculator.MIN_ELEV_DEG.toFloat()..SolarCalculator.MAX_ELEV_DEG.toFloat(),
                steps = SolarCalculator.MAX_ELEV_DEG - SolarCalculator.MIN_ELEV_DEG - 1,
            )
        } else {
            Slider(
                value = pmOpenElevDeg.toFloat(),
                onValueChange = { v -> onPmChange(v.roundToInt().coerceIn(SolarCalculator.MIN_ELEV_DEG, SolarCalculator.MAX_ELEV_DEG)) },
                onValueChangeFinished = onCommit,
                valueRange = SolarCalculator.MIN_ELEV_DEG.toFloat()..SolarCalculator.MAX_ELEV_DEG.toFloat(),
                steps = SolarCalculator.MAX_ELEV_DEG - SolarCalculator.MIN_ELEV_DEG - 1,
            )
        }
        ElevPresetChipsRow(
            selectedDeg = pmOpenElevDeg,
            onSelect = { deg ->
                onPmChange(deg)
                onCommit()
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ElevPresetChipsRow(
    selectedDeg: Int,
    onSelect: (Int) -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AutoSunshadeStore.ELEV_PRESETS_DEG.forEach { deg ->
            val selected = selectedDeg == deg
            Text(
                text = formatElevChip(deg),
                fontSize = 11.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) Brand.accent else Brand.muted,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (selected) Brand.tint(Brand.accent) else Brand.surface2)
                    .border(
                        width = 1.dp,
                        color = if (selected) Brand.accent else Brand.line,
                        shape = RoundedCornerShape(10.dp),
                    )
                    .clickable { onSelect(deg) }
                    .padding(horizontal = 9.dp, vertical = 4.dp),
            )
        }
    }
}

private fun formatElevChip(deg: Int): String = "${deg}°"

private fun formatElevLabel(deg: Int, morning: Boolean): String = when {
    deg <= 0 -> if (morning) "0° (Sunrise)" else "0° (Sunset)"
    else -> "${deg}°"
}

internal enum class LocalSunshadeBridgeOutcome {
    CONFIRMED,
    QUEUED_IN_CAR,
    FALLBACK_TO_CLOUD,
}

internal suspend fun tryLocalSunshadeBridge(
    ctx: android.content.Context,
    cmd: Command,
    onAttempting: (() -> Unit)? = null,
): LocalSunshadeBridgeOutcome {
    if (cmd != Command.SUNSHADE_OPEN && cmd != Command.SUNSHADE_CLOSE) {
        return LocalSunshadeBridgeOutcome.FALLBACK_TO_CLOUD
    }
    val store = AutoSunshadeStore.get(ctx)
    store.setMidDriveManualOverride(false)
    val ntfyCfg = com.openzeekr.app.sentryntfy.SentryNtfyStore.get(ctx).current()
    if (!ntfyCfg.isConfigured) {
        return LocalSunshadeBridgeOutcome.FALLBACK_TO_CLOUD
    }
    val btConnected = store.isCarBtCurrentlyConnected(ctx)
    onAttempting?.invoke()
    val actionWire = if (cmd == Command.SUNSHADE_OPEN) "open" else "close"
    val reqId = com.openzeekr.app.sentryntfy.SentryNtfyClient.newRequestId()
    if (btConnected) {
        val btReply = com.openzeekr.app.carbridge.CarBtBridgeClient.sendSunshade(
            context = ctx,
            topic = ntfyCfg.topic,
            action = actionWire,
            reqId = reqId,
        )
        if (btReply != null && btReply.ok) {
            return LocalSunshadeBridgeOutcome.CONFIRMED
        }
    }
    val ack = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val pub = com.openzeekr.app.sentryntfy.SentryNtfyClient.publishSunshadeCommand(
            serverUrl = ntfyCfg.serverUrl,
            topic = ntfyCfg.topic,
            action = actionWire,
            reqId = reqId,
        )
        if (!pub.isSuccess) return@withContext false
        com.openzeekr.app.sentryntfy.SentryNtfyClient.awaitSunshadeAck(
            serverUrl = ntfyCfg.serverUrl,
            topic = ntfyCfg.topic,
            reqId = reqId,
            maxWaitMs = if (btConnected) 6_000L else 5_000L,
        )
    }
    return when {
        ack == true -> LocalSunshadeBridgeOutcome.CONFIRMED
        btConnected && ack == null && store.current().managedInCarByShortcut -> LocalSunshadeBridgeOutcome.QUEUED_IN_CAR
        else -> LocalSunshadeBridgeOutcome.FALLBACK_TO_CLOUD
    }
}


