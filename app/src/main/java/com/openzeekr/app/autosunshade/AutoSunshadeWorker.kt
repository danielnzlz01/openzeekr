package com.openzeekr.app.autosunshade

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.openzeekr.app.DepsHolder
import com.openzeekr.app.R
import com.openzeekr.app.btautosentry.BtAutoSentryLocation
import com.openzeekr.app.net.model.VehicleStatusBean
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.resilience.AutomationStatusNotifier
import com.openzeekr.app.resilience.CloudRetryPolicy
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.CarNotifier
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.delay
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Executes Sunrise (close) and Sunset (open) sunshade automation via cloud TSP (`Command.SUNSHADE_*`).
 *
 * Designed specifically for Zeekr 7X behavior where locking the vehicle automatically closes the
 * sunshade:
 *  - Scheduled `SOLAR_ALARM` fires at Sunset (open) and Sunrise (close), then re-arms the next event.
 *  - `BT_CONNECT` after sunset re-opens the sunshade on every night drive (short 5 s settle delay,
 *    3-minute chatter debounce cleared on disconnect).
 *  - `BT_CONNECT` / `BT_DISCONNECT` during daylight only closes if today's `SUNRISE` close hasn't
 *    already completed, avoiding redundant daytime calls.
 */
class AutoSunshadeWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        CarNotifier.ensureChannels(applicationContext)
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.SECURITY.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(applicationContext.getString(R.string.auto_sunshade_notif_running_title))
            .setContentText(applicationContext.getString(R.string.auto_sunshade_notif_running_body))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setSilent(true)
            .setOngoing(true)
            .build()
        return ForegroundInfo(NOTIF_ID_PROGRESS, notif)
    }

    override suspend fun doWork(): Result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runWork()
    }

    private suspend fun runWork(): Result {
        val deps = (applicationContext as? DepsHolder)?.deps ?: return Result.failure()
        val store = AutoSunshadeStore.get(applicationContext)
        val trigger = runCatching {
            TriggerSource.valueOf(inputData.getString(KEY_TRIGGER) ?: TriggerSource.SOLAR_ALARM.name)
        }.getOrDefault(TriggerSource.SOLAR_ALARM)
        val expectedPeriod = inputData.getString(KEY_EXPECTED_PERIOD).orEmpty()
        val deviceLabel = inputData.getString(KEY_DEVICE_NAME).orEmpty().ifBlank { "Bluetooth" }
        val retryAttempt = inputData.getInt(KEY_RETRY_ATTEMPT, 0)

        try {
            val cfg = store.current()
            if (!cfg.enabled) {
                Logx.d("sunshade", "worker aborted ($trigger): feature disabled")
                return Result.success()
            }
            if (trigger == TriggerSource.DRIVING_CLOUDY_WATCH) {
                return runDrivingCloudyWatch(deps, store)
            }
            val secrets = deps.config.current()
            if (secrets.vin.isBlank() || !secrets.cloudReady) {
                Logx.w("sunshade", "worker aborted ($trigger): account/VIN not ready for cloud")
                return Result.success()
            }

            if (trigger == TriggerSource.CLOUDY_PARKED_WATCH) {
                return runCloudyParkedWatch(deps, store)
            }

            val preNow = ZonedDateTime.now()
            val preCoords = resolveFastCoords(store, deps.vehicleState.state.value)
            val preState = SolarCalculator.evaluateByElevation(
                now = preNow,
                latDeg = preCoords?.first ?: Double.NaN,
                lonDeg = preCoords?.second ?: Double.NaN,
                amCloseElevDeg = cfg.amCloseElevDeg,
                pmOpenElevDeg = cfg.pmOpenElevDeg,
            )

            // Zero delay on BT_CONNECT so cloud Park-gated commands fire at t = 0 ms before shifting to Drive!
            if (retryAttempt == 0 && trigger == TriggerSource.SOLAR_ALARM) {
                val waitMs = preState.nextEvent.triggerAt.toInstant().toEpochMilli() -
                    preNow.toInstant().toEpochMilli()
                if (expectedPeriod == preState.nextEvent.periodKey && waitMs in 1L..EARLY_ALARM_TOLERANCE_MS) {
                    delay(waitMs + 1_000L)
                }
            }

            // Re-check enabled flag after any delay.
            val liveCfg = store.current()
            if (!liveCfg.enabled) return Result.success()

            val carBtConnected = store.isCarBtCurrentlyConnected(applicationContext)

            // Fast pre-cloud short-circuits for SOLAR_ALARM (prevents 2x daily Sunrise cloud wakeups
            // when managedInCarByShortcut=true with 0 night trips, driving, or duplicate +2m backup!).
            if (trigger == TriggerSource.SOLAR_ALARM && preCoords != null) {
                val postWaitNow = ZonedDateTime.now()
                val postWaitSolar = SolarCalculator.evaluateByElevation(
                    now = postWaitNow,
                    latDeg = preCoords.first,
                    lonDeg = preCoords.second,
                    amCloseElevDeg = liveCfg.amCloseElevDeg,
                    pmOpenElevDeg = liveCfg.pmOpenElevDeg,
                )
                val skipTime = postWaitNow.format(TIME_FMT)
                if (postWaitSolar.currentPeriodKey == liveCfg.lastCompletedPeriodKey ||
                    postWaitSolar.currentPeriodKey == liveCfg.parkedSkippedSunriseKey
                ) {
                    Logx.d("sunshade", "SOLAR_ALARM skipped before cloud: period=${postWaitSolar.currentPeriodKey} already handled")
                    return Result.success()
                }
                if (postWaitSolar.desiredAction == SolarCalculator.SunshadeAction.OPEN) {
                    cancelDrivingCloudyWatch(applicationContext)
                } else if (carBtConnected && liveCfg.cloudyDayOpenEnabled) {
                    enqueueDrivingCloudyWatch(applicationContext, delayMin = DRIVING_WATCH_INTERVAL_MIN)
                }
                if (postWaitSolar.desiredAction == SolarCalculator.SunshadeAction.OPEN && !carBtConnected) {
                    val msg = applicationContext.getString(R.string.auto_sunshade_status_skipped_sunset_parked, skipTime)
                    store.recordOutcome(summary = msg, completedPeriodKey = postWaitSolar.currentPeriodKey)
                    Logx.d("sunshade", "sunset SOLAR_ALARM skipped (car parked / BT disconnected) -> 0 cloud calls")
                    return Result.success()
                }
                if (liveCfg.managedInCarByShortcut) {
                    if (postWaitSolar.desiredAction == SolarCalculator.SunshadeAction.OPEN) {
                        if (carBtConnected) store.markNightTripOpened(postWaitSolar.currentPeriodKey)
                        val msg = applicationContext.getString(R.string.auto_sunshade_status_handled_in_car, skipTime)
                        store.recordOutcome(summary = msg, completedPeriodKey = postWaitSolar.currentPeriodKey)
                        Logx.d("sunshade", "sunset SOLAR_ALARM delegated to Zeekr Shortcut offline in-car -> 0 cloud calls")
                        return Result.success()
                    }
                    val preEndingNightKey = AutoSunshadeStore.endingNightOpenPeriodKey(postWaitSolar.currentPeriodKey)
                    val preOpenedByNightTrip = preEndingNightKey != null && liveCfg.nightTripOpenedKey == preEndingNightKey
                    if (!preOpenedByNightTrip) {
                        val msg = applicationContext.getString(R.string.auto_sunshade_status_skipped_sunrise_no_night_trip, skipTime)
                        store.recordOutcome(summary = msg, completedPeriodKey = postWaitSolar.currentPeriodKey)
                        Logx.d("sunshade", "sunrise SOLAR_ALARM skipped before cloud (no night trip opened shade) -> 0 cloud calls")
                        return Result.success()
                    }
                    if (carBtConnected) {
                        val msg = applicationContext.getString(R.string.auto_sunshade_status_handled_in_car, skipTime)
                        store.recordOutcome(summary = msg, completedPeriodKey = postWaitSolar.currentPeriodKey)
                        Logx.d("sunshade", "driving sunrise SOLAR_ALARM delegated to Zeekr Shortcut offline in-car -> 0 cloud calls")
                        return Result.success()
                    }
                }
            }

            // Skip slow upfront cloud status() on ALL BT_CONNECT triggers (both nighttime fast-open
            // and daytime weather-first cloudy check -> 0 Zeekr cloud calls on sunny days!).
            val skipUpfrontCloudStatus = trigger == TriggerSource.BT_CONNECT && preCoords != null
            var status: VehicleStatusBean? = if (skipUpfrontCloudStatus) {
                deps.vehicleState.state.value
            } else {
                when (val st = deps.control.status()) {
                    is CallResult.Ok -> st.value
                    is CallResult.Err -> {
                        Logx.w("sunshade", "status fetch failed ($trigger): ${st.message} (using cached status/coords)")
                        deps.vehicleState.state.value
                    }
                }
            }

            // Refresh coordinates: live car GPS -> cached car/store GPS -> native Android LocationManager.
            val coords = resolveAndCacheCoords(store, status, preferFreshPhone = trigger == TriggerSource.BT_CONNECT)
            val now = ZonedDateTime.now()
            val solar = SolarCalculator.evaluateByElevation(
                now = now,
                latDeg = coords?.first ?: Double.NaN,
                lonDeg = coords?.second ?: Double.NaN,
                amCloseElevDeg = liveCfg.amCloseElevDeg,
                pmOpenElevDeg = liveCfg.pmOpenElevDeg,
            )

            val timeStr = now.format(TIME_FMT)
            var effectiveAction = solar.desiredAction
            var reasonOverride: String? = null
            var nextOpenedCloudsKey: String? = null
            val endingNightKey = AutoSunshadeStore.endingNightOpenPeriodKey(solar.currentPeriodKey)
            val openedByNightTrip = endingNightKey != null && liveCfg.nightTripOpenedKey == endingNightKey

            if (trigger == TriggerSource.BT_CONNECT && solar.desiredAction == SolarCalculator.SunshadeAction.CLOSE) {
                // Weather-FIRST: check Open-Meteo / MET Norway before ever touching Zeekr Cloud!
                val sky = if (liveCfg.cloudyDayOpenEnabled && coords != null) {
                    CloudySkyClient.fetchCurrentSky(coords.first, coords.second)
                } else {
                    null
                }
                val skyQualifies = CloudySkyClient.isSkyCloudyForOpen(sky, liveCfg.cloudyMinCoverPct)
                val alreadyOpenedClouds = liveCfg.openedForCloudsPeriodKey == solar.currentPeriodKey

                // Only fetch live cabin temperature if sky actually qualifies as cloudy/rainy (and not already open).
                var interiorTempC = status?.additionalVehicleStatus?.climateStatus?.interiorTemp
                    ?.trim()?.toDoubleOrNull()
                if (liveCfg.cloudyDayOpenEnabled && liveCfg.cloudySkipHotCabin && skyQualifies && !alreadyOpenedClouds) {
                    val statusAgeMs = status?.updateTime?.let { System.currentTimeMillis() - it } ?: Long.MAX_VALUE
                    if (interiorTempC == null || statusAgeMs > 10 * 60_000L) {
                        val fresh = (deps.control.status() as? CallResult.Ok)?.value
                        if (fresh != null) {
                            status = fresh
                            interiorTempC = fresh.additionalVehicleStatus?.climateStatus?.interiorTemp
                                ?.trim()?.toDoubleOrNull()
                        }
                    }
                }
                when (
                    val dec = AutoSunshadeStore.resolveDaytimeBtConnect(
                        cfg = liveCfg,
                        currentPeriodKey = solar.currentPeriodKey,
                        interiorTempC = interiorTempC,
                        sky = sky,
                    )
                ) {
                    DaytimeBtDecision.NoActionNeeded -> {
                        Logx.d("sunshade", "daytime BT_CONNECT: sunny & sunrise already handled -> no action")
                        return Result.success()
                    }
                    is DaytimeBtDecision.SkipHotCabin -> {
                        val hotMsg = applicationContext.getString(
                            R.string.auto_sunshade_status_skipped_hot_cabin,
                            dec.cabinTempC,
                            dec.maxCabinTempC,
                            timeStr,
                        )
                        Logx.d("sunshade", "daytime BT_CONNECT: $hotMsg")
                        if (!dec.closeMissedSunrise) {
                            store.recordOutcome(summary = hotMsg)
                            return Result.success()
                        }
                        effectiveAction = SolarCalculator.SunshadeAction.CLOSE
                        nextOpenedCloudsKey = ""
                    }
                    is DaytimeBtDecision.OpenForCloudySky -> {
                        effectiveAction = SolarCalculator.SunshadeAction.OPEN
                        reasonOverride = applicationContext.getString(
                            R.string.auto_sunshade_reason_bt_cloudy,
                            deviceLabel,
                            CloudySkyClient.describeSky(dec.sky),
                        )
                        nextOpenedCloudsKey = solar.currentPeriodKey
                    }
                    DaytimeBtDecision.CloseSunnyAfterCloudyOpen -> {
                        effectiveAction = SolarCalculator.SunshadeAction.CLOSE
                        reasonOverride = applicationContext.getString(
                            R.string.auto_sunshade_reason_bt_sunny_clear,
                            deviceLabel,
                        )
                        nextOpenedCloudsKey = ""
                    }
                    DaytimeBtDecision.CloseMissedSunrise -> {
                        if (liveCfg.managedInCarByShortcut && !openedByNightTrip) {
                            Logx.d("sunshade", "daytime BT_CONNECT CloseMissedSunrise skipped (managed in-car, no night trip)")
                            store.update { it.copy(lastCompletedPeriodKey = solar.currentPeriodKey) }
                            return Result.success()
                        }
                        effectiveAction = SolarCalculator.SunshadeAction.CLOSE
                        nextOpenedCloudsKey = ""
                    }
                }
            } else {
                if (!AutoSunshadeStore.shouldDispatch(
                        trigger = trigger,
                        desiredAction = solar.desiredAction,
                        currentPeriodKey = solar.currentPeriodKey,
                        lastCompletedPeriodKey = liveCfg.lastCompletedPeriodKey,
                        isCarBtConnected = carBtConnected,
                    )
                ) {
                    if (trigger == TriggerSource.REMOTE_PARK_CATCHUP &&
                        solar.desiredAction == SolarCalculator.SunshadeAction.OPEN
                    ) {
                        // A remote driver drove the car at night without the owner's phone:
                        // stamp nightTripOpenedKey so tomorrow morning's Sunrise closes it via Cloud!
                        store.markNightTripOpened(solar.currentPeriodKey)
                        Logx.d("sunshade", "remote night park stamped nightTripOpenedKey=${solar.currentPeriodKey}")
                        return Result.success()
                    }
                    if (trigger == TriggerSource.SOLAR_ALARM &&
                        solar.desiredAction == SolarCalculator.SunshadeAction.OPEN &&
                        !carBtConnected &&
                        solar.currentPeriodKey != liveCfg.lastCompletedPeriodKey
                    ) {
                        val msg = applicationContext.getString(
                            R.string.auto_sunshade_status_skipped_sunset_parked,
                            timeStr,
                        )
                        store.recordOutcome(summary = msg, completedPeriodKey = solar.currentPeriodKey)
                    }
                    Logx.d("sunshade", "worker skipped ($trigger): period=${solar.currentPeriodKey}, bt=$carBtConnected")
                    return Result.success()
                }
                if (effectiveAction == SolarCalculator.SunshadeAction.CLOSE) {
                    nextOpenedCloudsKey = ""
                }
            }

            // Track whenever a trip happens between sunset and sunrise (even if managed in-car by
            // Zeekr Shortcut) so Sunrise knows whether the shade was opened overnight!
            if (solar.desiredAction == SolarCalculator.SunshadeAction.OPEN && carBtConnected) {
                store.markNightTripOpened(solar.currentPeriodKey)
            }

            // When Zeekr Shortcut manages BT sunset/sunrise offline on the head unit:
            //  - Night opens (BT_CONNECT or driving across sunset) are handled 100% offline in-car.
            //  - Sunrise while driving (BT connected) is closed locally in-car.
            //  - Sunrise while parked: close via cloud ONLY if a night trip opened the shade!
            //  - REMOTE_PARK_CATCHUP bypasses this guard because the car app may be offline while
            //    someone else drove without the owner's phone!
            if (liveCfg.managedInCarByShortcut && trigger != TriggerSource.REMOTE_PARK_CATCHUP) {
                if (effectiveAction == SolarCalculator.SunshadeAction.OPEN &&
                    solar.desiredAction == SolarCalculator.SunshadeAction.OPEN
                ) {
                    val msg = applicationContext.getString(R.string.auto_sunshade_status_handled_in_car, timeStr)
                    Logx.d("sunshade", "night open delegated to Zeekr Shortcut offline in-car ($trigger)")
                    store.recordOutcome(summary = msg, completedPeriodKey = solar.currentPeriodKey)
                    return Result.success()
                }
                if (trigger == TriggerSource.SOLAR_ALARM && effectiveAction == SolarCalculator.SunshadeAction.CLOSE) {
                    if (!openedByNightTrip) {
                        val msg = applicationContext.getString(R.string.auto_sunshade_status_skipped_sunrise_no_night_trip, timeStr)
                        Logx.d("sunshade", "sunrise skipped (no night trip opened the shade) -> 0 cloud calls")
                        store.recordOutcome(summary = msg, completedPeriodKey = solar.currentPeriodKey)
                        return Result.success()
                    }
                    if (carBtConnected) {
                        val msg = applicationContext.getString(R.string.auto_sunshade_status_handled_in_car, timeStr)
                        Logx.d("sunshade", "driving sunrise close delegated to Zeekr Shortcut offline in-car")
                        store.recordOutcome(summary = msg, completedPeriodKey = solar.currentPeriodKey)
                        return Result.success()
                    }
                }
            }

            // Skip waking the car at Sunrise if parked & locked AND no night trip opened the shade.
            // If a night trip opened it (e.g., key-fob lock keeps sunshade state as-is), close it!
            val lockStatus = status?.additionalVehicleStatus?.drivingSafetyStatus?.centralLockingStatus
            if (AutoSunshadeStore.shouldSkipParkedLockedSunrise(
                    trigger = trigger,
                    effectiveAction = effectiveAction,
                    isCarBtConnected = carBtConnected,
                    centralLockingStatus = lockStatus,
                    openedByNightTrip = openedByNightTrip,
                )
            ) {
                val msg = applicationContext.getString(R.string.auto_sunshade_status_skipped_sunrise_locked, timeStr)
                Logx.d("sunshade", "sunrise SOLAR_ALARM skipped (car parked & locked, no night trip) -> 0 motor cycles")
                store.recordOutcome(summary = msg, completedPeriodKey = solar.currentPeriodKey)
                return Result.success()
            }

            // Optional Covered Trusted Areas guard:
            //  - SOLAR_ALARM (parked sunrise): skip and record parkedSkippedSunriseKey (leaving
            //    daytime drive catch-up armed).
            //  - REMOTE_PARK_CATCHUP: evaluate strictly by car Cloud GPS (never the owner's phone at Home!).
            //  - BT_CONNECT (daytime CLOSE inside garage): defer until GPS exits covered zone.
            val checkCoveredZone = liveCfg.skipTrustedAreas &&
                secrets.sentryExclusionZones.isNotEmpty() &&
                effectiveAction == SolarCalculator.SunshadeAction.CLOSE &&
                (trigger == TriggerSource.SOLAR_ALARM || trigger == TriggerSource.BT_CONNECT || trigger == TriggerSource.REMOTE_PARK_CATCHUP)
            if (checkCoveredZone) {
                val hadRemoteDrive = com.openzeekr.app.parkgate.CloudRemoteParkObserver.hadRemoteDriveSinceLocalBt(applicationContext)
                val allowPhone = trigger == TriggerSource.BT_CONNECT ||
                    (trigger == TriggerSource.SOLAR_ALARM && !hadRemoteDrive)
                val allowUntrustedParked = trigger != TriggerSource.BT_CONNECT
                when (
                    val zone = BtAutoSentryLocation.evaluateCoveredCloseZones(
                        context = applicationContext,
                        status = status,
                        zones = secrets.sentryExclusionZones,
                        allowPhoneFallback = allowPhone,
                        allowUntrustedParkedCarCoords = allowUntrustedParked,
                    )
                ) {
                    is BtAutoSentryLocation.ZoneVerdict.InsideZone -> {
                        if (AutoSunshadeStore.isZoneCovered(zone.zoneName, liveCfg.coveredZoneNames)) {
                            val msg = applicationContext.getString(R.string.auto_sunshade_status_skipped_zone, zone.zoneName)
                            if (trigger == TriggerSource.SOLAR_ALARM) {
                                Logx.d("sunshade", "scheduled $effectiveAction skipped inside covered trusted area '${zone.zoneName}' via ${zone.source} (daytime exit catch-up kept armed)")
                                store.recordOutcome(summary = msg, parkedSkippedSunriseKey = solar.currentPeriodKey)
                            } else {
                                Logx.d("sunshade", "$trigger $effectiveAction skipped inside covered trusted area '${zone.zoneName}' via ${zone.source}")
                                store.recordOutcome(summary = msg)
                            }
                            return Result.success()
                        } else {
                            Logx.d("sunshade", "zone '${zone.zoneName}' (${zone.source}) is uncovered -> proceeding with $effectiveAction")
                        }
                    }
                    is BtAutoSentryLocation.ZoneVerdict.OutsideZones -> {
                        Logx.d("sunshade", "$trigger $effectiveAction outside trusted areas (${zone.source}) -> proceeding")
                    }
                    BtAutoSentryLocation.ZoneVerdict.LocationUnavailable -> {
                        Logx.w("sunshade", "$trigger $effectiveAction covered-zone check had LocationUnavailable (allowPhone=$allowPhone, hadRemoteDrive=$hadRemoteDrive)")
                    }
                }
            }

            // Low-battery safety guard (never wake/actuate a nearly empty HV pack).
            val ev = status?.additionalVehicleStatus?.electricVehicleStatus
            val soc = ev?.chargeLevel?.trim()?.toIntOrNull()
                ?: ev?.stateOfCharge?.trim()?.toIntOrNull()
            if (soc != null && soc < AutoSunshadeStore.MIN_SOC_PERCENT) {
                val msg = applicationContext.getString(R.string.auto_sunshade_status_skipped_soc, soc)
                Logx.w("sunshade", "skipped $effectiveAction: low HV SoC=$soc%")
                store.recordOutcome(summary = msg)
                return Result.success()
            }

            val cmd = if (effectiveAction == SolarCalculator.SunshadeAction.OPEN) {
                Command.SUNSHADE_OPEN
            } else {
                Command.SUNSHADE_CLOSE
            }
            val actionWire = if (effectiveAction == SolarCalculator.SunshadeAction.OPEN) "open" else "close"
            val baseReason = reasonOverride ?: triggerLabel(trigger, deviceLabel)
            Logx.d("sunshade", "sending $cmd (trigger=$trigger, period=${solar.currentPeriodKey}, bt=$carBtConnected, soc=${soc ?: "?"}%)")

            // Local in-car bridge via Zeekr Shortcut (`<topic>-cmd`):
            //  - When BT connected (driving/in-car): BT RFCOMM -> ntfy (bypasses T-Box Park-only gate).
            //  - When parked & closing (Sunrise / Manual): try ntfy first (5 s ack) in case the head
            //    unit is awake in Sentry (either confirming Tier 1 already closed it or closing locally
            //    with 0 Zeekr Cloud calls); if asleep/rejected, seamlessly fall back to Zeekr Cloud TSP.
            val ntfyCfg = SentryNtfyStore.get(applicationContext).current()
            val canBridgeInCar = carBtConnected && ntfyCfg.isConfigured
            val tryParkedNtfy = shouldTryParkedNtfyBridge(
                carBtConnected = carBtConnected,
                ntfyConfigured = ntfyCfg.isConfigured,
                effectiveAction = effectiveAction,
            )
            var localReqId: String? = null
            var localBridgeSent = false

            if (canBridgeInCar) {
                val reqId = SentryNtfyClient.newRequestId()
                val liveShadeBefore = com.openzeekr.app.carbridge.CarBridgeStore.get(applicationContext)
                    .currentLiveStatus()?.shadeStep
                val alreadyAtTargetBefore = (effectiveAction == SolarCalculator.SunshadeAction.OPEN &&
                    liveShadeBefore != null && liveShadeBefore >= 22) ||
                    (effectiveAction == SolarCalculator.SunshadeAction.CLOSE &&
                        liveShadeBefore != null && liveShadeBefore <= 3)
                val btReply = com.openzeekr.app.carbridge.CarBtBridgeClient.sendSunshade(
                    context = applicationContext,
                    topic = ntfyCfg.topic,
                    action = actionWire,
                    reqId = reqId,
                    auto = alreadyAtTargetBefore,
                )
                if (btReply != null && btReply.ok) {
                    val replyNoChange = alreadyAtTargetBefore ||
                        btReply.message.contains("NO_CHANGE", ignoreCase = true) ||
                        btReply.message.contains("already", ignoreCase = true)
                    if (replyNoChange) {
                        Logx.d("sunshade", "$cmd already at target (step=$liveShadeBefore, reply=${btReply.message}) -> synced silently without notification")
                        val syncSummary = if (effectiveAction == SolarCalculator.SunshadeAction.OPEN) {
                            applicationContext.getString(R.string.auto_sunshade_status_opened, baseReason, timeStr)
                        } else {
                            applicationContext.getString(R.string.auto_sunshade_status_closed, baseReason, timeStr)
                        }
                        store.recordOutcome(
                            summary = syncSummary,
                            completedPeriodKey = solar.currentPeriodKey,
                            openedForCloudsPeriodKey = nextOpenedCloudsKey,
                            parkedSkippedSunriseKey = if (store.current().parkedSkippedSunriseKey == solar.currentPeriodKey) "" else null,
                        )
                        return Result.success()
                    }
                    Logx.d("sunshade", "$cmd confirmed locally via BT RFCOMM (reqId=$reqId)")
                    recordConfirmedSuccess(
                        store = store,
                        effectiveAction = effectiveAction,
                        reason = applicationContext.getString(R.string.auto_sunshade_via_shortcut, baseReason),
                        timeStr = timeStr,
                        periodKey = solar.currentPeriodKey,
                        nextOpenedCloudsKey = nextOpenedCloudsKey,
                        retryAttempt = retryAttempt,
                    )
                    return Result.success()
                }
                val pub = SentryNtfyClient.publishSunshadeCommand(
                    serverUrl = ntfyCfg.serverUrl,
                    topic = ntfyCfg.topic,
                    action = actionWire,
                    reqId = reqId,
                )
                if (pub.isSuccess) {
                    localReqId = reqId
                    localBridgeSent = true
                    Logx.d("sunshade", "published local sunshade '$actionWire' to <topic>-cmd (reqId=$reqId)")
                    val ack = SentryNtfyClient.awaitSunshadeAck(
                        serverUrl = ntfyCfg.serverUrl,
                        topic = ntfyCfg.topic,
                        reqId = reqId,
                        maxWaitMs = 5_000L,
                    )
                    if (ack == true) {
                        recordConfirmedSuccess(
                            store = store,
                            effectiveAction = effectiveAction,
                            reason = applicationContext.getString(R.string.auto_sunshade_via_shortcut, baseReason),
                            timeStr = timeStr,
                            periodKey = solar.currentPeriodKey,
                            nextOpenedCloudsKey = nextOpenedCloudsKey,
                            retryAttempt = retryAttempt,
                        )
                        return Result.success()
                    }
                    // When managed in-car by Zeekr Shortcut while ACTUALLY driving, avoid firing a doomed
                    // cloud TSP command that the car's T-Box rejects in Drive — leave queued on ntfy.
                    // If the car is stationary/parked (e.g. car app didn't start), fall through to Cloud TSP!
                    val isDrivingNow = status?.basicVehicleStatus?.let { b ->
                        com.openzeekr.app.overheat.CabinOverheatWorker.isVehicleActive(
                            speed = b.speed,
                            engineStatus = b.engineStatus,
                            usageMode = b.usageMode,
                        )
                    } ?: carBtConnected
                    if (ack == null && liveCfg.managedInCarByShortcut && isDrivingNow) {
                        val queuedMsg = applicationContext.getString(
                            R.string.auto_sunshade_status_queued_car,
                            baseReason,
                            timeStr,
                        )
                        Logx.d("sunshade", "$cmd queued on <topic>-cmd for head-unit wake catch-up (skipping cloud TSP in Drive)")
                        store.recordOutcome(
                            summary = queuedMsg,
                            completedPeriodKey = solar.currentPeriodKey,
                            openedForCloudsPeriodKey = nextOpenedCloudsKey,
                        )
                        return Result.success()
                    }
                } else {
                    Logx.w("sunshade", "local <topic>-cmd sunshade publish failed: ${pub.exceptionOrNull()?.message}")
                }
            } else if (tryParkedNtfy) {
                val reqId = SentryNtfyClient.newRequestId()
                val pub = SentryNtfyClient.publishSunshadeCommand(
                    serverUrl = ntfyCfg.serverUrl,
                    topic = ntfyCfg.topic,
                    action = actionWire,
                    reqId = reqId,
                )
                if (pub.isSuccess) {
                    Logx.d("sunshade", "parked $cmd trying ntfy before cloud (reqId=$reqId)")
                    val ack = SentryNtfyClient.awaitSunshadeAck(
                        serverUrl = ntfyCfg.serverUrl,
                        topic = ntfyCfg.topic,
                        reqId = reqId,
                        maxWaitMs = PARKED_NTFY_ACK_WAIT_MS,
                    )
                    if (ack == true) {
                        Logx.d("sunshade", "parked $cmd confirmed via Zeekr Shortcut ntfy -> 0 Zeekr Cloud calls")
                        recordConfirmedSuccess(
                            store = store,
                            effectiveAction = effectiveAction,
                            reason = applicationContext.getString(R.string.auto_sunshade_via_shortcut, baseReason),
                            timeStr = timeStr,
                            periodKey = solar.currentPeriodKey,
                            nextOpenedCloudsKey = nextOpenedCloudsKey,
                            retryAttempt = retryAttempt,
                        )
                        return Result.success()
                    }
                    Logx.d("sunshade", "parked $cmd ntfy ack=$ack (car asleep or refused) -> falling back to Zeekr Cloud")
                } else {
                    Logx.w("sunshade", "parked ntfy publish failed: ${pub.exceptionOrNull()?.message} -> falling back to Zeekr Cloud")
                }
            }

            when (
                val outcome = deps.commandTracker.sendAndAwaitConfirmation(
                    cmd = cmd,
                    trigger = trigger.name,
                )
            ) {
                is com.openzeekr.app.remote.CommandExecutionTracker.ExecutionOutcome.Confirmed -> {
                    Logx.d("sunshade", "$cmd CONFIRMED by car (${outcome.latencyMs}ms via ${outcome.source})")
                    recordConfirmedSuccess(
                        store = store,
                        effectiveAction = effectiveAction,
                        reason = baseReason,
                        timeStr = timeStr,
                        periodKey = solar.currentPeriodKey,
                        nextOpenedCloudsKey = nextOpenedCloudsKey,
                        retryAttempt = retryAttempt,
                    )
                }
                is com.openzeekr.app.remote.CommandExecutionTracker.ExecutionOutcome.Failed -> {
                    // If cloud rejected/timed out because the driver already shifted into Drive, check if
                    // Zeekr Shortcut's local ECARX bridge already actuated it (or queued it for 90s wake catch-up)!
                    if (localBridgeSent && localReqId != null) {
                        val ack = SentryNtfyClient.awaitSunshadeAck(
                            serverUrl = ntfyCfg.serverUrl,
                            topic = ntfyCfg.topic,
                            reqId = localReqId,
                            maxWaitMs = 3_500L,
                        )
                        if (ack == true) {
                            Logx.d("sunshade", "$cmd confirmed locally via Zeekr Shortcut after cloud failure")
                            recordConfirmedSuccess(
                                store = store,
                                effectiveAction = effectiveAction,
                                reason = applicationContext.getString(R.string.auto_sunshade_via_shortcut, baseReason),
                                timeStr = timeStr,
                                periodKey = solar.currentPeriodKey,
                                nextOpenedCloudsKey = nextOpenedCloudsKey,
                                retryAttempt = retryAttempt,
                            )
                            return Result.success()
                        }
                        if (ack == null && carBtConnected) {
                            val queuedMsg = applicationContext.getString(
                                R.string.auto_sunshade_status_queued_car,
                                baseReason,
                                timeStr,
                            )
                            Logx.d("sunshade", "$cmd cloud missed Park window; queued on <topic>-cmd for head-unit wake catch-up")
                            store.recordOutcome(
                                summary = queuedMsg,
                                completedPeriodKey = solar.currentPeriodKey,
                                openedForCloudsPeriodKey = nextOpenedCloudsKey,
                            )
                            return Result.success()
                        }
                    }

                    val friendly = if (outcome.timedOutWaitingForCar) {
                        outcome.reason
                    } else {
                        CloudRetryPolicy.friendlyReason(applicationContext, outcome.reason)
                    }
                    val canRetry = outcome.isTransient && CloudRetryPolicy.isTransient(outcome.reason)
                    val nextDelaySec = if (canRetry) {
                        CloudRetryPolicy.nextDelaySeconds(retryAttempt, CloudRetryPolicy.SUNSHADE_BACKOFF_SEC)
                    } else {
                        null
                    }
                    if (nextDelaySec != null) {
                        val nextAttemptNum = retryAttempt + 1
                        val maxRetries = CloudRetryPolicy.SUNSHADE_BACKOFF_SEC.size
                        val retryBody = applicationContext.getString(
                            R.string.sunshade_retry_body,
                            friendly,
                            nextDelaySec,
                        )
                        Logx.w("sunshade", "$cmd unconfirmed/transient ($friendly) -> retry $nextAttemptNum/$maxRetries in ${nextDelaySec}s")
                        store.recordOutcome(summary = retryBody)
                        val cancelPi = PendingIntent.getBroadcast(
                            applicationContext,
                            REQ_CANCEL_RETRY,
                            Intent(applicationContext, AutoSunshadeInternalReceiver::class.java).apply {
                                action = AutoSunshadeReceiver.ACTION_CANCEL_RETRY
                            },
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        )
                        AutomationStatusNotifier.postRetrying(
                            context = applicationContext,
                            notificationId = NOTIF_ID_RESULT,
                            category = CarNotificationCategory.SECURITY,
                            title = applicationContext.getString(
                                R.string.sunshade_retry_title,
                                nextAttemptNum,
                                maxRetries,
                            ),
                            body = retryBody,
                            attemptNumber = nextAttemptNum,
                            maxRetries = maxRetries,
                            cancelActionLabel = applicationContext.getString(R.string.resilience_action_cancel),
                            cancelPendingIntent = cancelPi,
                        )
                        scheduleRetry(
                            trigger = trigger,
                            expectedPeriodKey = expectedPeriod,
                            deviceName = deviceLabel,
                            nextAttempt = nextAttemptNum,
                            delaySec = nextDelaySec,
                        )
                    } else {
                        val summary = applicationContext.getString(
                            R.string.auto_sunshade_status_failed,
                            timeStr,
                            friendly,
                        )
                        Logx.w("sunshade", "$cmd terminal failure ($trigger): ${outcome.reason}")
                        store.recordOutcome(summary = summary)
                        val retryPi = PendingIntent.getBroadcast(
                            applicationContext,
                            REQ_RETRY_NOW,
                            Intent(applicationContext, AutoSunshadeInternalReceiver::class.java).apply {
                                action = AutoSunshadeReceiver.ACTION_RETRY_NOW
                                putExtra(AutoSunshadeReceiver.EXTRA_TRIGGER, trigger.name)
                                putExtra(AutoSunshadeReceiver.EXTRA_DEVICE_NAME, deviceLabel)
                                putExtra(AutoSunshadeScheduler.EXTRA_PERIOD_KEY, expectedPeriod)
                            },
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        )
                        AutomationStatusNotifier.postFailure(
                            context = applicationContext,
                            notificationId = NOTIF_ID_RESULT,
                            category = CarNotificationCategory.SECURITY,
                            title = applicationContext.getString(R.string.sunshade_fail_title),
                            body = applicationContext.getString(R.string.sunshade_fail_body_diag, friendly),
                            alertUser = outcome.timedOutWaitingForCar,
                            retryActionLabel = applicationContext.getString(R.string.resilience_action_retry),
                            retryPendingIntent = retryPi,
                        )
                    }
                }
            }
            return Result.success()
        } finally {
            // Re-arm the next Sunrise/Sunset transition ONLY on SOLAR_ALARM (with +2s so we advance
            // past the just-fired transition) — never pass +2s from BT_CONNECT or CLOUDY_PARKED_WATCH,
            // which could accidentally skip an imminent Sunrise/Sunset alarm!
            if (store.current().enabled && trigger == TriggerSource.SOLAR_ALARM) {
                AutoSunshadeScheduler.syncSchedule(applicationContext, ZonedDateTime.now().plusSeconds(2))
            }
        }
    }

    private fun recordConfirmedSuccess(
        store: AutoSunshadeStore,
        effectiveAction: SolarCalculator.SunshadeAction,
        reason: String,
        timeStr: String,
        periodKey: String,
        nextOpenedCloudsKey: String?,
        retryAttempt: Int,
        silent: Boolean = store.isCarBtCurrentlyConnected(applicationContext),
    ) {
        val summary = if (effectiveAction == SolarCalculator.SunshadeAction.OPEN) {
            applicationContext.getString(R.string.auto_sunshade_status_opened, reason, timeStr)
        } else {
            applicationContext.getString(R.string.auto_sunshade_status_closed, reason, timeStr)
        }
        val curSkipped = store.current().parkedSkippedSunriseKey
        store.recordOutcome(
            summary = summary,
            completedPeriodKey = periodKey,
            openedForCloudsPeriodKey = nextOpenedCloudsKey,
            parkedSkippedSunriseKey = if (curSkipped == periodKey) "" else null,
        )
        AutomationStatusNotifier.postCompleted(
            context = applicationContext,
            notificationId = NOTIF_ID_RESULT,
            category = CarNotificationCategory.SECURITY,
            title = applicationContext.getString(
                if (effectiveAction == SolarCalculator.SunshadeAction.OPEN) {
                    R.string.auto_sunshade_notif_opened_title
                } else {
                    R.string.auto_sunshade_notif_closed_title
                },
            ),
            body = summary,
            recoveredAfterAttempt = retryAttempt,
            silent = silent,
        )
    }

    private fun scheduleRetry(
        trigger: TriggerSource,
        expectedPeriodKey: String,
        deviceName: String,
        nextAttempt: Int,
        delaySec: Int,
    ) {
        // Primary: Doze-piercing AlarmManager wakeup -> enqueues an expedited worker on time.
        AutoSunshadeScheduler.scheduleRetryAlarm(
            context = applicationContext,
            trigger = trigger,
            expectedPeriodKey = expectedPeriodKey,
            deviceName = deviceName,
            nextAttempt = nextAttempt,
            delaySec = delaySec,
        )
        // Safety net (+20s grace): WorkManager backup in case OEM drops the alarm.
        val workName = if (trigger == TriggerSource.SOLAR_ALARM) WORK_SOLAR_NOW else WORK_BT_EVENT
        val req = OneTimeWorkRequestBuilder<AutoSunshadeWorker>()
            .setInitialDelay((delaySec + RETRY_BACKUP_GRACE_SEC).toLong(), TimeUnit.SECONDS)
            .setConstraints(NET_CONSTRAINTS)
            .setInputData(
                workDataOf(
                    KEY_TRIGGER to trigger.name,
                    KEY_EXPECTED_PERIOD to expectedPeriodKey,
                    KEY_DEVICE_NAME to deviceName,
                    KEY_RETRY_ATTEMPT to nextAttempt,
                ),
            )
            .build()
        WorkManager.getInstance(applicationContext).enqueueUniqueWork(
            workName,
            ExistingWorkPolicy.REPLACE,
            req,
        )
    }

    private fun resolveFastCoords(
        store: AutoSunshadeStore,
        cachedStatus: VehicleStatusBean?,
    ): Pair<Double, Double>? {
        BtAutoSentryLocation.extractTrustedCarCoords(cachedStatus?.basicVehicleStatus?.position)?.let { return it }
        val c = store.current()
        if (c.cachedLat != null && c.cachedLon != null) return c.cachedLat to c.cachedLon
        return null
    }

    private suspend fun resolveAndCacheCoords(
        store: AutoSunshadeStore,
        status: VehicleStatusBean?,
        preferFreshPhone: Boolean = false,
    ): Pair<Double, Double>? {
        val statusAgeMs = status?.updateTime?.let { (System.currentTimeMillis() - it).coerceAtLeast(0L) } ?: Long.MAX_VALUE
        if (!preferFreshPhone || statusAgeMs <= 10 * 60_000L) {
            BtAutoSentryLocation.extractTrustedCarCoords(status?.basicVehicleStatus?.position)?.let { (lat, lon) ->
                store.cacheLocation(lat, lon)
                return lat to lon
            }
        }
        if (preferFreshPhone) {
            BtAutoSentryLocation.phoneLocation(applicationContext)?.let { loc ->
                val ageMs = (System.currentTimeMillis() - loc.time).coerceAtLeast(0L)
                if (ageMs <= 3 * 60_000L && SolarCalculator.isValidCoordinate(loc.latitude, loc.longitude)) {
                    store.cacheLocation(loc.latitude, loc.longitude)
                    return loc.latitude to loc.longitude
                }
            }
        }
        val cur = store.current()
        if (cur.cachedLat != null && cur.cachedLon != null) {
            return cur.cachedLat to cur.cachedLon
        }
        BtAutoSentryLocation.phoneLocation(applicationContext)?.let { loc ->
            if (SolarCalculator.isValidCoordinate(loc.latitude, loc.longitude)) {
                store.cacheLocation(loc.latitude, loc.longitude)
                return loc.latitude to loc.longitude
            }
        }
        return null
    }

    /**
     * Zero-car-wakeup Parked Cloudy-to-Sunny Watch:
     * runs every ~25 min while parked outdoors with the shade still open from a cloudy drive.
     * Only wakes Zeekr Cloud to send `SUNSHADE_CLOSE` if the sun actually breaks out (trying
     * `ntfy` first if the head unit is awake in Sentry).
     */
    private suspend fun runCloudyParkedWatch(
        deps: com.openzeekr.app.Deps,
        store: AutoSunshadeStore,
    ): Result {
        val cfg = store.current()
        val retryAttempt = inputData.getInt(KEY_RETRY_ATTEMPT, 0).coerceAtLeast(0)
        if (!cfg.enabled || !cfg.cloudyDayOpenEnabled || cfg.openedForCloudsPeriodKey.isEmpty()) {
            Logx.d("sunshade", "cloudy parked watch stopped: no longer applicable")
            return Result.success()
        }
        if (store.isCarBtCurrentlyConnected(applicationContext)) {
            Logx.d("sunshade", "cloudy parked watch stopped: phone reconnected to car BT")
            return Result.success()
        }
        if (com.openzeekr.app.parkgate.ValetModeStore.get(applicationContext).current().isValetActive) {
            Logx.d("sunshade", "cloudy parked watch paused: Valet Mode active")
            return Result.success()
        }

        val cachedStatus = deps.vehicleState.state.value
        val coords = resolveAndCacheCoords(store, cachedStatus)
        val now = ZonedDateTime.now()
        val timeStr = now.format(TIME_FMT)
        val solar = SolarCalculator.evaluateByElevation(
            now = now,
            latDeg = coords?.first ?: Double.NaN,
            lonDeg = coords?.second ?: Double.NaN,
            amCloseElevDeg = cfg.amCloseElevDeg,
            pmOpenElevDeg = cfg.pmOpenElevDeg,
        )

        // Sunset arrived while still parked with shade open from all-day clouds -> keep open for
        // evening & stamp nightTripOpenedKey so tomorrow morning's Sunrise closes it if still parked!
        if (solar.desiredAction == SolarCalculator.SunshadeAction.OPEN) {
            store.markNightTripOpened(solar.currentPeriodKey)
            store.update { it.copy(openedForCloudsPeriodKey = "") }
            Logx.d("sunshade", "cloudy parked watch ended at sunset -> stamped nightTripOpenedKey=${solar.currentPeriodKey}")
            return Result.success()
        }

        // Guard against stale openedForCloudsPeriodKey from a prior day!
        if (cfg.openedForCloudsPeriodKey != solar.currentPeriodKey) {
            Logx.d("sunshade", "cloudy parked watch stopped: stale key ${cfg.openedForCloudsPeriodKey} != ${solar.currentPeriodKey}")
            store.update { it.copy(openedForCloudsPeriodKey = "") }
            return Result.success()
        }

        // Skip if parked inside a Covered Trusted Area (e.g. indoor Home garage).
        val secrets = deps.config.current()
        if (cfg.skipTrustedAreas && secrets.sentryExclusionZones.isNotEmpty()) {
            val zone = BtAutoSentryLocation.evaluateZones(applicationContext, cachedStatus, secrets.sentryExclusionZones)
            if (zone is BtAutoSentryLocation.ZoneVerdict.InsideZone &&
                AutoSunshadeStore.isZoneCovered(zone.zoneName, cfg.coveredZoneNames)
            ) {
                Logx.d("sunshade", "cloudy parked watch stopped: parked in covered zone '${zone.zoneName}'")
                return Result.success()
            }
        }

        if (coords == null) {
            enqueueCloudyParkedWatch(applicationContext, delayMin = CLOUDY_WATCH_INTERVAL_MIN, append = true)
            return Result.success()
        }

        val sky = CloudySkyClient.fetchCurrentSky(coords.first, coords.second)
        if (sky == null) {
            Logx.w("sunshade", "cloudy parked watch: weather check failed -> re-checking in ${CLOUDY_WATCH_INTERVAL_MIN}m")
            enqueueCloudyParkedWatch(applicationContext, delayMin = CLOUDY_WATCH_INTERVAL_MIN, append = true)
            return Result.success()
        }

        if (CloudySkyClient.isSkyCloudyForOpen(sky, cfg.cloudyMinCoverPct)) {
            Logx.d("sunshade", "cloudy parked watch: still cloudy (${CloudySkyClient.describeSky(sky)}) -> keeping open (0 car calls)")
            enqueueCloudyParkedWatch(applicationContext, delayMin = CLOUDY_WATCH_INTERVAL_MIN, append = true)
            return Result.success()
        }

        // Low-SoC safety floor before waking the car to close the sunshade.
        val cachedSoc = cachedStatus?.additionalVehicleStatus?.electricVehicleStatus?.let { ev ->
            ev.stateOfCharge?.trim()?.toIntOrNull() ?: ev.chargeLevel?.trim()?.toIntOrNull()
        }
        if (cachedSoc != null && cachedSoc < AutoSunshadeStore.MIN_SOC_PERCENT) {
            Logx.d("sunshade", "cloudy parked watch skipped close: low battery $cachedSoc%")
            store.recordOutcome(
                summary = applicationContext.getString(R.string.auto_sunshade_status_skipped_soc, cachedSoc),
                openedForCloudsPeriodKey = "",
            )
            return Result.success()
        }

        // Sun broke out while parked outdoors! Try Zeekr Shortcut over ntfy first (if awake in Sentry),
        // then fall back to Zeekr Cloud TSP if asleep.
        Logx.d("sunshade", "cloudy parked watch: sun came out (${CloudySkyClient.describeSky(sky)}) -> closing sunshade")
        val reason = applicationContext.getString(R.string.auto_sunshade_reason_parked_sunny_breakout)
        val ntfyCfg = SentryNtfyStore.get(applicationContext).current()
        if (ntfyCfg.isConfigured) {
            val reqId = SentryNtfyClient.newRequestId()
            val pub = SentryNtfyClient.publishSunshadeCommand(
                serverUrl = ntfyCfg.serverUrl,
                topic = ntfyCfg.topic,
                action = "close",
                reqId = reqId,
            )
            if (pub.isSuccess) {
                val ack = SentryNtfyClient.awaitSunshadeAck(
                    serverUrl = ntfyCfg.serverUrl,
                    topic = ntfyCfg.topic,
                    reqId = reqId,
                    maxWaitMs = PARKED_NTFY_ACK_WAIT_MS,
                )
                if (ack == true) {
                    Logx.d("sunshade", "cloudy parked watch close confirmed via Zeekr Shortcut ntfy -> 0 Zeekr Cloud calls")
                    recordConfirmedSuccess(
                        store = store,
                        effectiveAction = SolarCalculator.SunshadeAction.CLOSE,
                        reason = applicationContext.getString(R.string.auto_sunshade_via_shortcut, reason),
                        timeStr = timeStr,
                        periodKey = solar.currentPeriodKey,
                        nextOpenedCloudsKey = "",
                        retryAttempt = retryAttempt,
                    )
                    return Result.success()
                }
            }
        }
        return when (
            val outcome = deps.commandTracker.sendAndAwaitConfirmation(
                cmd = Command.SUNSHADE_CLOSE,
                trigger = TriggerSource.CLOUDY_PARKED_WATCH.name,
            )
        ) {
            is com.openzeekr.app.remote.CommandExecutionTracker.ExecutionOutcome.Confirmed -> {
                recordConfirmedSuccess(
                    store = store,
                    effectiveAction = SolarCalculator.SunshadeAction.CLOSE,
                    reason = reason,
                    timeStr = timeStr,
                    periodKey = solar.currentPeriodKey,
                    nextOpenedCloudsKey = "",
                    retryAttempt = retryAttempt,
                )
                Result.success()
            }
            is com.openzeekr.app.remote.CommandExecutionTracker.ExecutionOutcome.Failed -> {
                val canRetry = outcome.isTransient &&
                    CloudRetryPolicy.isTransient(outcome.reason) &&
                    retryAttempt < MAX_CLOUDY_WATCH_CLOSE_RETRIES
                if (canRetry) {
                    val nextAttempt = retryAttempt + 1
                    Logx.w("sunshade", "cloudy parked watch close failed (${outcome.reason}) -> retry $nextAttempt/$MAX_CLOUDY_WATCH_CLOSE_RETRIES in 10m")
                    enqueueCloudyParkedWatch(
                        applicationContext,
                        delayMin = 10L,
                        retryAttempt = nextAttempt,
                        append = true,
                    )
                } else {
                    Logx.w("sunshade", "cloudy parked watch close stopped after ${retryAttempt + 1} attempt(s): ${outcome.reason}")
                }
                Result.success()
            }
        }
    }

    /**
     * Two-way 10-minute Mid-Drive Cloudy/Sunny Watch (0 Zeekr Cloud calls):
     *  - Runs ONLY while actively Bluetooth-connected to the car during daytime.
     *  - Piggybacks a lightweight BT RFCOMM `status` refresh so live `driveMode`, `hvacOn`,
     *    `hvacDrvC`, `cabinC`, `outC`, and `shadeStep` stay fresh mid-drive for Waze predictions
     *    and hot-cabin checks.
     *  - Opens mid-drive if overcast/fog/rain arrives, and closes mid-drive if strong sun clearly
     *    breaks back out (20% cloud hysteresis or > 300 W/m² direct sun + 20-min cooldown).
     *  - Sends `"auto": true` so Zeekr Shortcut skips and replies `skipped_manual` if the driver
     *    manually adjusted the sunshade during this drive.
     */
    private suspend fun runDrivingCloudyWatch(
        deps: com.openzeekr.app.Deps,
        store: AutoSunshadeStore,
    ): Result {
        val cfg = store.current()
        if (!cfg.enabled || !cfg.cloudyDayOpenEnabled) {
            Logx.d("sunshade", "driving cloudy watch stopped: disabled")
            return Result.success()
        }
        if (!store.isCarBtCurrentlyConnected(applicationContext)) {
            Logx.d("sunshade", "driving cloudy watch stopped: car BT disconnected")
            store.resetMidDriveSession()
            return Result.success()
        }
        if (com.openzeekr.app.parkgate.ValetModeStore.get(applicationContext).current().isValetActive) {
            Logx.d("sunshade", "driving cloudy watch paused: Valet Mode active")
            return Result.success()
        }

        // Piggyback a lightweight local BT status refresh (0 Zeekr Cloud calls) so live driveMode,
        // HVAC on/off, target temp, cabinC, and shadeStep stay fresh mid-drive.
        val ntfyCfg = SentryNtfyStore.get(applicationContext).current()
        val liveBt = if (ntfyCfg.isConfigured) {
            com.openzeekr.app.carbridge.CarBtBridgeClient.requestLiveStatusWithRaw(
                applicationContext,
                ntfyCfg.topic,
            )?.also { rep ->
                com.openzeekr.app.carbridge.CarBridgeStore.get(applicationContext)
                    .updateLiveStatus(rep.status, rep.rawJson)
            }?.status
        } else {
            null
        }

        val cachedStatus = deps.vehicleState.state.value
        val coords = liveBt?.lat?.let { lat ->
            liveBt.lon?.takeIf { SolarCalculator.isValidCoordinate(lat, it) }?.let { lon ->
                store.cacheLocation(lat, lon)
                lat to lon
            }
        } ?: resolveAndCacheCoords(store, cachedStatus, preferFreshPhone = true)

        val now = ZonedDateTime.now()
        val timeStr = now.format(TIME_FMT)
        val solar = SolarCalculator.evaluateByElevation(
            now = now,
            latDeg = coords?.first ?: Double.NaN,
            lonDeg = coords?.second ?: Double.NaN,
            amCloseElevDeg = cfg.amCloseElevDeg,
            pmOpenElevDeg = cfg.pmOpenElevDeg,
        )

        // Sunset arrived mid-drive -> stamp night trip & stop daytime driving watch.
        if (solar.desiredAction == SolarCalculator.SunshadeAction.OPEN) {
            store.markNightTripOpened(solar.currentPeriodKey)
            Logx.d("sunshade", "driving cloudy watch ended at sunset")
            return Result.success()
        }

        if (store.isMidDriveManualOverride()) {
            Logx.d("sunshade", "driving cloudy watch: manual override active -> refreshed BT status only")
            enqueueDrivingCloudyWatch(applicationContext, delayMin = DRIVING_WATCH_INTERVAL_MIN, append = true)
            return Result.success()
        }

        if (coords == null) {
            enqueueDrivingCloudyWatch(applicationContext, delayMin = DRIVING_WATCH_INTERVAL_MIN, append = true)
            return Result.success()
        }

        val sky = CloudySkyClient.fetchCurrentSky(coords.first, coords.second)
        if (sky == null) {
            Logx.w("sunshade", "driving cloudy watch: weather fetch failed -> retrying in ${DRIVING_WATCH_INTERVAL_MIN}m")
            enqueueDrivingCloudyWatch(applicationContext, delayMin = DRIVING_WATCH_INTERVAL_MIN, append = true)
            return Result.success()
        }

        val triggeredByDeparture = inputData.getBoolean(KEY_DEPARTURE_TRIGGER, false)
        val interiorTempC = liveBt?.cabinC
            ?: cachedStatus?.additionalVehicleStatus?.climateStatus?.interiorTemp?.trim()?.toDoubleOrNull()
        val liveShadeStep = liveBt?.shadeStep
        val liveShadeOpen = liveShadeStep != null && liveShadeStep >= 20
        val rainOpenedToday = liveBt?.rainOpenedToday == true
        val nowMs = System.currentTimeMillis()
        val decision = AutoSunshadeStore.resolveMidDriveWeatherCheck(
            cfg = cfg,
            currentPeriodKey = solar.currentPeriodKey,
            interiorTempC = interiorTempC,
            sky = sky,
            nowMs = nowMs,
            lastMidDriveActMs = store.lastMidDriveActuationAtMs(),
            manualOverride = false,
            rainOpenedToday = rainOpenedToday,
            liveShadeOpen = liveShadeOpen,
        )

        when (decision) {
            MidDriveWeatherDecision.NoChange -> {
                Logx.d("sunshade", "driving cloudy watch: no change (${CloudySkyClient.describeSky(sky)})")
            }
            is MidDriveWeatherDecision.OpenForClouds -> {
                if (liveShadeStep != null && liveShadeStep >= 22) {
                    Logx.d("sunshade", "driving cloudy watch: shade already open (step=$liveShadeStep) -> syncing cloudy state with car")
                    // Notify car (auto=true; car skips motor when already open) so car's offline
                    // covered-zone exit check knows today is cloudy and keeps the shade open!
                    if (ntfyCfg.isConfigured) {
                        com.openzeekr.app.carbridge.CarBtBridgeClient.sendSunshade(
                            context = applicationContext,
                            topic = ntfyCfg.topic,
                            action = "open",
                            reqId = SentryNtfyClient.newRequestId(),
                            auto = true,
                        )
                    }
                    store.update { cur ->
                        cur.copy(
                            lastCompletedPeriodKey = solar.currentPeriodKey,
                            openedForCloudsPeriodKey = solar.currentPeriodKey,
                            parkedSkippedSunriseKey = if (cur.parkedSkippedSunriseKey == solar.currentPeriodKey) {
                                ""
                            } else {
                                cur.parkedSkippedSunriseKey
                            },
                        )
                    }
                } else if (ntfyCfg.isConfigured) {
                    val reason = applicationContext.getString(
                        R.string.auto_sunshade_reason_mid_drive_cloudy,
                        CloudySkyClient.describeSky(decision.sky),
                    )
                    dispatchMidDriveAutoSunshade(
                        store = store,
                        ntfyCfg = ntfyCfg,
                        effectiveAction = SolarCalculator.SunshadeAction.OPEN,
                        reason = reason,
                        timeStr = timeStr,
                        periodKey = solar.currentPeriodKey,
                        nextOpenedCloudsKey = solar.currentPeriodKey,
                        nowMs = nowMs,
                    )
                }
            }
            is MidDriveWeatherDecision.CloseForSun -> {
                val secrets = deps.config.current()
                val coveredZoneName = if (cfg.skipTrustedAreas && secrets.sentryExclusionZones.isNotEmpty()) {
                    val zone = BtAutoSentryLocation.classifyPoint(
                        lat = coords.first,
                        lng = coords.second,
                        zones = secrets.sentryExclusionZones,
                        source = if (liveBt?.lat != null && liveBt.lon != null) "vehicle-local-gps" else "driving-coords",
                    )
                    if (zone is BtAutoSentryLocation.ZoneVerdict.InsideZone &&
                        AutoSunshadeStore.isZoneCovered(zone.zoneName, cfg.coveredZoneNames)
                    ) {
                        zone.zoneName
                    } else {
                        null
                    }
                } else {
                    null
                }
                if (AutoSunshadeStore.shouldDeferMidDriveCloseInCoveredZone(
                        skipTrustedAreas = cfg.skipTrustedAreas,
                        insideCoveredZone = coveredZoneName != null,
                        liveSpeedKmh = liveBt?.speedKmh,
                        liveGear = liveBt?.gear,
                        triggeredByDeparture = triggeredByDeparture,
                    )
                ) {
                    Logx.d(
                        "sunshade",
                        "driving cloudy watch: deferred CloseForSun inside covered zone '$coveredZoneName' " +
                            "(gear=${liveBt?.gear ?: "?"}, speed=${liveBt?.speedKmh ?: 0} km/h)",
                    )
                } else if (liveShadeStep != null && liveShadeStep <= 4) {
                    Logx.d("sunshade", "driving cloudy watch: shade already closed (step=$liveShadeStep) -> syncing closed state")
                    if (ntfyCfg.isConfigured) {
                        com.openzeekr.app.carbridge.CarBtBridgeClient.sendSunshade(
                            context = applicationContext,
                            topic = ntfyCfg.topic,
                            action = "close",
                            reqId = SentryNtfyClient.newRequestId(),
                            auto = true,
                        )
                    }
                    store.update { cur ->
                        cur.copy(
                            lastCompletedPeriodKey = solar.currentPeriodKey,
                            openedForCloudsPeriodKey = "",
                            parkedSkippedSunriseKey = if (cur.parkedSkippedSunriseKey == solar.currentPeriodKey) {
                                ""
                            } else {
                                cur.parkedSkippedSunriseKey
                            },
                        )
                    }
                } else if (ntfyCfg.isConfigured) {
                    val reason = applicationContext.getString(
                        R.string.auto_sunshade_reason_mid_drive_sunny,
                        CloudySkyClient.describeSky(decision.sky),
                    )
                    dispatchMidDriveAutoSunshade(
                        store = store,
                        ntfyCfg = ntfyCfg,
                        effectiveAction = SolarCalculator.SunshadeAction.CLOSE,
                        reason = reason,
                        timeStr = timeStr,
                        periodKey = solar.currentPeriodKey,
                        nextOpenedCloudsKey = "",
                        nowMs = nowMs,
                    )
                }
            }
        }

        if (store.isCarBtCurrentlyConnected(applicationContext)) {
            enqueueDrivingCloudyWatch(applicationContext, delayMin = DRIVING_WATCH_INTERVAL_MIN, append = true)
        }
        return Result.success()
    }

    private suspend fun dispatchMidDriveAutoSunshade(
        store: AutoSunshadeStore,
        ntfyCfg: com.openzeekr.app.sentryntfy.SentryNtfyConfig,
        effectiveAction: SolarCalculator.SunshadeAction,
        reason: String,
        timeStr: String,
        periodKey: String,
        nextOpenedCloudsKey: String,
        nowMs: Long,
    ) {
        val actionWire = if (effectiveAction == SolarCalculator.SunshadeAction.OPEN) "open" else "close"
        val reqId = SentryNtfyClient.newRequestId()
        val btReply = com.openzeekr.app.carbridge.CarBtBridgeClient.sendSunshade(
            context = applicationContext,
            topic = ntfyCfg.topic,
            action = actionWire,
            reqId = reqId,
            auto = true,
        )
        if (btReply != null) {
            if (btReply.isSkippedManual) {
                store.setMidDriveManualOverride(true)
                val pausedMsg = applicationContext.getString(R.string.auto_sunshade_status_paused_manual, timeStr)
                store.recordOutcome(summary = pausedMsg, nowMs = nowMs)
                Logx.d("sunshade", "mid-drive auto $actionWire paused: driver manually adjusted shade (BT)")
                return
            }
            if (btReply.ok) {
                store.markMidDriveActuated(nowMs)
                recordConfirmedSuccess(
                    store = store,
                    effectiveAction = effectiveAction,
                    reason = applicationContext.getString(R.string.auto_sunshade_via_shortcut, reason),
                    timeStr = timeStr,
                    periodKey = periodKey,
                    nextOpenedCloudsKey = nextOpenedCloudsKey,
                    retryAttempt = 0,
                )
                return
            }
        }

        // Local BT RFCOMM unavailable -> fall back to Zeekr Shortcut over ntfy (never Zeekr Cloud TSP in Drive).
        val pub = SentryNtfyClient.publishSunshadeCommand(
            serverUrl = ntfyCfg.serverUrl,
            topic = ntfyCfg.topic,
            action = actionWire,
            reqId = reqId,
            auto = true,
        )
        if (!pub.isSuccess) {
            Logx.w("sunshade", "mid-drive auto $actionWire ntfy publish failed: ${pub.exceptionOrNull()?.message}")
            return
        }
        when (
            SentryNtfyClient.awaitSunshadeAckDetailed(
                serverUrl = ntfyCfg.serverUrl,
                topic = ntfyCfg.topic,
                reqId = reqId,
                maxWaitMs = 5_000L,
            )
        ) {
            SentryNtfyClient.SunshadeAckStatus.SKIPPED_MANUAL -> {
                store.setMidDriveManualOverride(true)
                val pausedMsg = applicationContext.getString(R.string.auto_sunshade_status_paused_manual, timeStr)
                store.recordOutcome(summary = pausedMsg, nowMs = nowMs)
                Logx.d("sunshade", "mid-drive auto $actionWire paused: driver manually adjusted shade (ntfy)")
            }
            SentryNtfyClient.SunshadeAckStatus.CONFIRMED -> {
                store.markMidDriveActuated(nowMs)
                recordConfirmedSuccess(
                    store = store,
                    effectiveAction = effectiveAction,
                    reason = applicationContext.getString(R.string.auto_sunshade_via_shortcut, reason),
                    timeStr = timeStr,
                    periodKey = periodKey,
                    nextOpenedCloudsKey = nextOpenedCloudsKey,
                    retryAttempt = 0,
                )
            }
            else -> {
                Logx.d("sunshade", "mid-drive auto $actionWire unconfirmed over ntfy")
            }
        }
    }

    private fun triggerLabel(trigger: TriggerSource, deviceLabel: String): String = when (trigger) {
        TriggerSource.SOLAR_ALARM -> applicationContext.getString(R.string.auto_sunshade_reason_solar)
        TriggerSource.BT_CONNECT -> applicationContext.getString(R.string.auto_sunshade_reason_bt_connect, deviceLabel)
        TriggerSource.CLOUDY_PARKED_WATCH -> applicationContext.getString(R.string.auto_sunshade_reason_parked_sunny_breakout)
        TriggerSource.DRIVING_CLOUDY_WATCH -> applicationContext.getString(R.string.auto_sunshade_reason_bt_connect, deviceLabel)
        TriggerSource.REMOTE_PARK_CATCHUP -> applicationContext.getString(R.string.auto_sunshade_reason_remote_park)
        TriggerSource.MANUAL -> applicationContext.getString(R.string.auto_sunshade_reason_manual)
    }

    companion object {
        const val KEY_TRIGGER = "trigger"
        const val KEY_EXPECTED_PERIOD = "expected_period"
        const val KEY_DEVICE_NAME = "device_name"
        const val KEY_RETRY_ATTEMPT = "retry_attempt"
        const val KEY_DEPARTURE_TRIGGER = "departure_trigger"
        const val CLOUDY_WATCH_INTERVAL_MIN = 25L
        const val DRIVING_WATCH_INTERVAL_MIN = 10L
        private const val MAX_CLOUDY_WATCH_CLOSE_RETRIES = 3
        private const val PARKED_NTFY_ACK_WAIT_MS = 5_000L
        private const val RETRY_BACKUP_GRACE_SEC = 20

        private const val WORK_SOLAR_NOW = "auto_sunshade_solar_now"
        private const val WORK_BT_EVENT = "auto_sunshade_bt_event"
        private const val WORK_CLOUDY_WATCH = "auto_sunshade_cloudy_parked_watch"
        private const val WORK_DRIVING_CLOUDY_WATCH = "auto_sunshade_driving_cloudy_watch"
        private const val WORK_REMOTE_PARK_CATCHUP = "auto_sunshade_remote_park_catchup"
        private const val NOTIF_ID_PROGRESS = 42_610
        private const val NOTIF_ID_RESULT = 42_612
        private const val REQ_RETRY_NOW = 42_613
        private const val REQ_CANCEL_RETRY = 42_614
        private const val EARLY_ALARM_TOLERANCE_MS = 90_000L
        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
        private val NET_CONSTRAINTS = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        /**
         * Pure Tier-2 routing helper: when parked (`!carBtConnected`) and closing the sunshade with
         * `ntfy` configured, try `ntfy` first so an awake Sentry head unit can confirm Tier 1 or
         * close locally without hitting Zeekr Cloud.
         */
        internal fun shouldTryParkedNtfyBridge(
            carBtConnected: Boolean,
            ntfyConfigured: Boolean,
            effectiveAction: SolarCalculator.SunshadeAction,
        ): Boolean = !carBtConnected && ntfyConfigured && effectiveAction == SolarCalculator.SunshadeAction.CLOSE

        fun enqueueSolarAlarm(context: Context, expectedPeriodKey: String) {
            val req = OneTimeWorkRequestBuilder<AutoSunshadeWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(
                    workDataOf(
                        KEY_TRIGGER to TriggerSource.SOLAR_ALARM.name,
                        KEY_EXPECTED_PERIOD to expectedPeriodKey,
                        KEY_RETRY_ATTEMPT to 0,
                    ),
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_SOLAR_NOW,
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        /**
         * Enqueues a dedicated parked catch-up check after a remote driver parks so Auto-Sunshade
         * closes via Zeekr Cloud during daytime (even if Sunrise skipped at Home or car app was
         * offline) and stamps night trips so next morning's Sunrise knows to close it.
         */
        fun enqueueParkedRemoteCatchup(context: Context) {
            val req = OneTimeWorkRequestBuilder<AutoSunshadeWorker>()
                .setInitialDelay(15L, TimeUnit.SECONDS)
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(
                    workDataOf(
                        KEY_TRIGGER to TriggerSource.REMOTE_PARK_CATCHUP.name,
                        KEY_EXPECTED_PERIOD to "",
                        KEY_RETRY_ATTEMPT to 0,
                    ),
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_REMOTE_PARK_CATCHUP,
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        fun enqueueRetryNow(
            context: Context,
            trigger: TriggerSource,
            expectedPeriodKey: String,
            deviceName: String,
            retryAttempt: Int,
        ) {
            val workName = if (trigger == TriggerSource.SOLAR_ALARM) WORK_SOLAR_NOW else WORK_BT_EVENT
            val req = OneTimeWorkRequestBuilder<AutoSunshadeWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(
                    workDataOf(
                        KEY_TRIGGER to trigger.name,
                        KEY_EXPECTED_PERIOD to expectedPeriodKey,
                        KEY_DEVICE_NAME to deviceName,
                        KEY_RETRY_ATTEMPT to retryAttempt,
                    ),
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                workName,
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        fun enqueueBtEvent(context: Context, trigger: TriggerSource, deviceName: String) {
            val req = OneTimeWorkRequestBuilder<AutoSunshadeWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(
                    workDataOf(
                        KEY_TRIGGER to trigger.name,
                        KEY_DEVICE_NAME to deviceName,
                        KEY_RETRY_ATTEMPT to 0,
                    ),
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_BT_EVENT,
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        fun enqueueCloudyParkedWatch(
            context: Context,
            delayMin: Long = CLOUDY_WATCH_INTERVAL_MIN,
            retryAttempt: Int = 0,
            append: Boolean = false,
        ) {
            val req = OneTimeWorkRequestBuilder<AutoSunshadeWorker>()
                .setInitialDelay(delayMin.coerceAtLeast(1L), TimeUnit.MINUTES)
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(
                    workDataOf(
                        KEY_TRIGGER to TriggerSource.CLOUDY_PARKED_WATCH.name,
                        KEY_RETRY_ATTEMPT to retryAttempt,
                    ),
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_CLOUDY_WATCH,
                if (append) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        fun cancelCloudyParkedWatch(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_CLOUDY_WATCH)
        }

        /**
         * Immediate (0-delay) daytime sky/sunshade evaluation triggered by the car's
         * `drive_departed` BT push event (sustained `D` + `>= 15 km/h` for 10 s), so leaving a
         * covered home garage closes promptly on sunny mornings or syncs cloudy state before the
         * car's offline covered-zone boundary fires.
         */
        fun enqueueDrivingDepartureCheck(context: Context) {
            val appCtx = context.applicationContext
            val cfg = AutoSunshadeStore.get(appCtx).current()
            if (!cfg.enabled || !cfg.cloudyDayOpenEnabled) return
            val req = OneTimeWorkRequestBuilder<AutoSunshadeWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(
                    workDataOf(
                        KEY_TRIGGER to TriggerSource.DRIVING_CLOUDY_WATCH.name,
                        KEY_RETRY_ATTEMPT to 0,
                        KEY_DEPARTURE_TRIGGER to true,
                    ),
                )
                .build()
            WorkManager.getInstance(appCtx).enqueueUniqueWork(
                WORK_DRIVING_CLOUDY_WATCH,
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        fun enqueueDrivingCloudyWatch(
            context: Context,
            delayMin: Long = DRIVING_WATCH_INTERVAL_MIN,
            append: Boolean = false,
        ) {
            val req = OneTimeWorkRequestBuilder<AutoSunshadeWorker>()
                .setInitialDelay(delayMin.coerceAtLeast(1L), TimeUnit.MINUTES)
                .setInputData(
                    workDataOf(
                        KEY_TRIGGER to TriggerSource.DRIVING_CLOUDY_WATCH.name,
                        KEY_RETRY_ATTEMPT to 0,
                        KEY_DEPARTURE_TRIGGER to false,
                    ),
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_DRIVING_CLOUDY_WATCH,
                if (append) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        fun cancelDrivingCloudyWatch(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_DRIVING_CLOUDY_WATCH)
        }

        fun cancelBtWork(context: Context) {
            val wm = WorkManager.getInstance(context.applicationContext)
            wm.cancelUniqueWork(WORK_BT_EVENT)
            wm.cancelUniqueWork(WORK_DRIVING_CLOUDY_WATCH)
            AutomationStatusNotifier.dismiss(context, NOTIF_ID_RESULT)
        }

        fun cancelAllRetries(context: Context) {
            val appCtx = context.applicationContext
            AutoSunshadeScheduler.cancelRetryAlarm(appCtx)
            val wm = WorkManager.getInstance(appCtx)
            wm.cancelUniqueWork(WORK_BT_EVENT)
            wm.cancelUniqueWork(WORK_SOLAR_NOW)
            wm.cancelUniqueWork(WORK_CLOUDY_WATCH)
            wm.cancelUniqueWork(WORK_DRIVING_CLOUDY_WATCH)
            AutomationStatusNotifier.dismiss(appCtx, NOTIF_ID_RESULT)
        }
    }
}
