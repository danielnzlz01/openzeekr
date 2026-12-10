package com.openzeekr.app.carbridge

import com.openzeekr.app.net.model.VehicleStatusBean
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Provenance classification for every telemetry metric displayed in [TelemetryScreen] and
 * [com.openzeekr.app.foldable.FoldableCarGlancePane].
 */
enum class FieldSource {
    /** Fresh direct ECARX snapshot from `zeekr-shortcut-car` (BT or `ntfy`, within 90 s). */
    CAR_LIVE,
    /** Fresh value sourced from Zeekr Cloud ([VehicleStatusBean]). */
    CLOUD_LIVE,
    /** Older ECARX snapshot (or `park_snap` / Car-only sensor unavailable in Zeekr Cloud). */
    CAR_CACHED,
}

/** Card-level rollup badge state computed from the non-null fields shown inside a card. */
enum class CardSourceState {
    CAR_LIVE,
    CLOUD_LIVE,
    CAR_CACHED,
    MIXED,
    EMPTY,
}

data class SourcedValue<T>(
    val value: T,
    val source: FieldSource,
    val timestampMs: Long,
)

/**
 * Field-by-field merged vehicle telemetry combining local ECARX snapshots ([CarLiveStatus])
 * with Zeekr Cloud telemetry ([VehicleStatusBean]) so the UI can show fresh Cloud updates when
 * the head unit is asleep while unmistakably tagging Car-only cached fields with their age.
 */
data class MergedTelemetry(
    val carStatus: CarLiveStatus?,
    val carTimestampMs: Long,
    val carIsLive: Boolean,
    val carIsParkSnap: Boolean,
    val carTransport: String?,
    val cloudStatus: VehicleStatusBean?,
    val cloudTimestampMs: Long,
    val cloudAvailable: Boolean,
    // Security
    val locked: SourcedValue<Boolean>?,
    val sentry: SourcedValue<Int>?,
    val valetActive: SourcedValue<Boolean>?,
    val ign: SourcedValue<String>?,
    // Exterior & Doors
    val doorDriverOpen: SourcedValue<Boolean>?,
    val doorPassengerOpen: SourcedValue<Boolean>?,
    val doorRearLeftOpen: SourcedValue<Boolean>?,
    val doorRearRightOpen: SourcedValue<Boolean>?,
    val frunkOpen: SourcedValue<Boolean>?,
    val trunkOpen: SourcedValue<Boolean>?,
    val chargePortOpen: SourcedValue<Boolean>?,
    val mirrorsFolded: SourcedValue<Boolean>?,
    // Windows & Sunshade
    val shadePct: SourcedValue<Int>?,
    val winFL: SourcedValue<Int>?,
    val winFR: SourcedValue<Int>?,
    val winRL: SourcedValue<Int>?,
    val winRR: SourcedValue<Int>?,
    // Climate & Temps
    val cabinC: SourcedValue<Double>?,
    val outC: SourcedValue<Double>?,
    val battC: SourcedValue<Double>?,
    val hvacOn: SourcedValue<Boolean>?,
    val hvacDrvC: SourcedValue<Double>?,
    val hvacPasC: SourcedValue<Double>?,
    val circ: SourcedValue<Int>?,
    // Powertrain
    val soc: SourcedValue<Int>?,
    val rangeKm: SourcedValue<Int>?,
    val odoKm: SourcedValue<Int>?,
    val gear: SourcedValue<String>?,
    val speedKmh: SourcedValue<Int>?,
    val driveMode: SourcedValue<Int>?,
    // Cabin & Lights (Car-only)
    val seatsMask: SourcedValue<Int>?,
    val drvBelt: SourcedValue<Boolean>?,
    val lightsMask: SourcedValue<Int>?,
    // Head Unit
    val screenOn: SourcedValue<Boolean>?,
    val recording: SourcedValue<Boolean>?,
    val btBridge: SourcedValue<String>?,
    val usbFreeGb: SourcedValue<Double>?,
    val usbTotalGb: SourcedValue<Double>?,
    val gps: SourcedValue<Pair<Double, Double>>?,
    val cfgVersion: SourcedValue<Long>?,
    val appVer: SourcedValue<String>?,
) {
    val hasAnyData: Boolean
        get() = carStatus != null || cloudStatus != null

    val hasSecurityCard: Boolean
        get() = locked != null || sentry != null || valetActive != null || ign != null

    val hasDoorsCard: Boolean
        get() = doorDriverOpen != null || doorPassengerOpen != null || doorRearLeftOpen != null ||
            doorRearRightOpen != null || frunkOpen != null || trunkOpen != null ||
            chargePortOpen != null || mirrorsFolded != null

    val hasWindowsCard: Boolean
        get() = shadePct != null || winFL != null || winFR != null || winRL != null || winRR != null

    val hasClimateCard: Boolean
        get() = cabinC != null || outC != null || battC != null || hvacOn != null ||
            hvacDrvC != null || hvacPasC != null || circ != null

    val hasPowertrainCard: Boolean
        get() = soc != null || rangeKm != null || odoKm != null || gear != null ||
            speedKmh != null || driveMode != null

    val hasCabinLightsCard: Boolean
        get() = seatsMask != null || drvBelt != null || lightsMask != null

    val hasHeadUnitCard: Boolean
        get() = screenOn != null || recording != null || btBridge != null ||
            (usbFreeGb != null && usbTotalGb != null) || gps != null ||
            cfgVersion != null || appVer != null

    val anyDoorOpen: SourcedValue<Boolean>?
        get() {
            val parts = listOfNotNull(
                doorDriverOpen,
                doorPassengerOpen,
                doorRearLeftOpen,
                doorRearRightOpen,
                frunkOpen,
                trunkOpen,
            )
            if (parts.isEmpty()) return null
            val open = parts.any { it.value }
            val newest = parts.maxBy { it.timestampMs }
            return SourcedValue(open, newest.source, newest.timestampMs)
        }
}

object TelemetryMerger {

    /**
     * Normalizes Zeekr Cloud's `updateTime` (epoch seconds or milliseconds) into epoch milliseconds.
     * Falls back to [fallbackMs] when absent or non-positive.
     */
    fun normalizeCloudTimestampMs(rawUpdateTime: Long?, fallbackMs: Long): Long {
        val raw = rawUpdateTime ?: return fallbackMs
        if (raw <= 0L) return fallbackMs
        return if (raw in 1L..999_999_999_999L) raw * 1000L else raw
    }

    /** Summarizes a list of field sources into a card-level provenance state. */
    fun summarizeCardSources(sources: List<FieldSource>): CardSourceState {
        if (sources.isEmpty()) return CardSourceState.EMPTY
        val distinct = sources.toSet()
        if (distinct.size == 1) {
            return when (distinct.first()) {
                FieldSource.CAR_LIVE -> CardSourceState.CAR_LIVE
                FieldSource.CLOUD_LIVE -> CardSourceState.CLOUD_LIVE
                FieldSource.CAR_CACHED -> CardSourceState.CAR_CACHED
            }
        }
        return CardSourceState.MIXED
    }

    /**
     * Pure field-level resolver:
     *  1. Fresh live Car ECARX (`carIsLive`) always wins for real-time fidelity.
     *  2. Otherwise, when Cloud has a value and either Car has no value or Cloud is at least as
     *     fresh as the cached Car snapshot (`cloudTsMs >= carTsMs`), Cloud wins as [FieldSource.CLOUD_LIVE].
     *  3. Otherwise, Car's cached snapshot (including a brand-new `park_snap` newer than Cloud,
     *     or Car-only sensors) is returned as [FieldSource.CAR_CACHED].
     */
    fun <T> resolveField(
        carVal: T?,
        cloudVal: T?,
        carTsMs: Long,
        cloudTsMs: Long,
        carIsLive: Boolean,
    ): SourcedValue<T>? {
        if (carVal != null && carIsLive) {
            return SourcedValue(carVal, FieldSource.CAR_LIVE, carTsMs)
        }
        if (cloudVal != null && (carVal == null || cloudTsMs >= carTsMs)) {
            return SourcedValue(cloudVal, FieldSource.CLOUD_LIVE, cloudTsMs)
        }
        if (carVal != null) {
            return SourcedValue(carVal, FieldSource.CAR_CACHED, carTsMs)
        }
        return null
    }

    fun merge(
        car: CarLiveStatus?,
        cloud: VehicleStatusBean?,
        nowMs: Long = System.currentTimeMillis(),
        cloudControlState: Map<String, String>? = null,
        cloudControlStateTsMs: Long = 0L,
    ): MergedTelemetry {
        val carTsMs = car?.let { CarBridgeStore.effectiveTimestampMs(it) } ?: 0L
        val carIsLive = car != null && car.isFresh(nowMs) && car.transport != "park_snap"
        val carIsParkSnap = car?.transport == "park_snap"
        val cloudTsMs = if (cloud != null) normalizeCloudTimestampMs(cloud.updateTime, nowMs) else 0L
        val sentryCloudTsMs = when {
            cloudControlStateTsMs > 0L -> cloudControlStateTsMs
            cloudTsMs > 0L -> cloudTsMs
            cloudControlState != null -> nowMs
            else -> 0L
        }

        val basic = cloud?.basicVehicleStatus
        val add = cloud?.additionalVehicleStatus
        val safety = add?.drivingSafetyStatus
        val climate = add?.climateStatus
        val elec = add?.electricVehicleStatus
        val maint = add?.maintenanceStatus
        val running = add?.runningStatus
        val behaviour = add?.drivingBehaviourStatus

        fun <T> carOnly(value: T?): SourcedValue<T>? =
            value?.let { SourcedValue(it, if (carIsLive) FieldSource.CAR_LIVE else FieldSource.CAR_CACHED, carTsMs) }

        fun <T> hybrid(carVal: T?, cloudVal: T?): SourcedValue<T>? =
            resolveField(carVal, cloudVal, carTsMs, cloudTsMs, carIsLive)

        // Cloud field extractors
        val cloudLocked = safety?.centralLockingStatus?.trim()?.takeIf { it.isNotEmpty() }?.let { it == "1" }
        val cloudSentry = cloudControlState?.get("vstdModeState")?.trim()?.let { raw ->
            when {
                raw == "1" || raw.equals("true", ignoreCase = true) -> 2
                raw == "0" || raw.equals("false", ignoreCase = true) -> 0
                else -> null
            }
        }
        val cloudIgn = basic?.engineStatus?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            when (raw.lowercase(Locale.ROOT)) {
                "engine-off", "off", "0" -> "OFF"
                "acc" -> "ACC"
                "engine-on", "running", "on", "driving", "1" -> if ((basic.speed ?: 0) > 0) "DRIVING" else "ON"
                else -> raw.uppercase(Locale.ROOT)
            }
        }
        fun parseCloudDoor(raw: String?): Boolean? =
            raw?.trim()?.takeIf { it.isNotEmpty() }?.let { it != "0" }

        val cloudChargePort = if (elec != null && (elec.chargeLidAcStatus != null || elec.chargeLidDcAcStatus != null)) {
            elec.chargePortOpen
        } else {
            null
        }
        // Zeekr 7X reports electric sunshade via curtainPos (0..100; 101 = not reported) / curtainOpenStatus ("1"=closed, "2"=open)
        val rawCurtainPos = climate?.curtainPos?.trim()
        val cloudShadePct = rawCurtainPos?.toIntOrNull()?.takeIf { it in 0..100 }
            ?: (if (rawCurtainPos != "101") {
                when (climate?.curtainOpenStatus?.trim()) {
                    "1" -> 0
                    "2" -> 100
                    else -> null
                }
            } else {
                null
            })
            ?: climate?.sunroofPos?.trim()?.toIntOrNull()?.takeIf { it in 0..100 }

        val cloudWinFL = climate?.winPosDriver?.trim()?.toIntOrNull()?.takeIf { it in 0..100 }
        val cloudWinFR = climate?.winPosPassenger?.trim()?.toIntOrNull()?.takeIf { it in 0..100 }
        val cloudWinRL = climate?.winPosDriverRear?.trim()?.toIntOrNull()?.takeIf { it in 0..100 }
        val cloudWinRR = climate?.winPosPassengerRear?.trim()?.toIntOrNull()?.takeIf { it in 0..100 }

        val cloudCabinC = climate?.interiorTemp?.trim()?.toDoubleOrNull()?.takeIf { it in -50.0..95.0 }
        val cloudOutC = climate?.exteriorTemp?.trim()?.toDoubleOrNull()?.takeIf { it in -50.0..95.0 }
        val cloudHvacOn = climate?.preClimateActive
        val cloudSetTemp = climate?.crSetTemp?.trim()?.toDoubleOrNull()?.takeIf { it in 14.0..35.0 }

        val cloudSoc = (elec?.stateOfCharge?.takeIf { it.isNotBlank() } ?: elec?.chargeLevel)
            ?.trim()?.toDoubleOrNull()?.roundToInt()?.takeIf { it in 0..100 }
        val cloudRange = (elec?.distanceToEmptyOnBatteryOnly?.takeIf { it.isNotBlank() && it != "0" }
            ?: basic?.distanceToEmpty)
            ?.trim()?.toDoubleOrNull()?.roundToInt()?.takeIf { it > 0 }
        val cloudOdo = maint?.odometer?.takeIf { it > 0 }
        val cloudSpeed = basic?.speed?.takeIf { it >= 0 }
        val cloudGear = behaviour?.gearAutoStatus?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            when (raw.uppercase(Locale.ROOT)) {
                "0", "P" -> "P"
                "1", "R" -> "R"
                "2", "N" -> "N"
                "3", "D" -> "D"
                else -> null
            }
        }
        val cloudDrvBelt = safety?.seatBeltStatusDriver
        val cloudLightsMask = if (running != null &&
            (running.loBeam != null || running.hiBeam != null || running.drl != null || running.reFog != null)
        ) {
            var mask = 0
            if (running.loBeam == true) mask = mask or 1
            if (running.hiBeam == true) mask = mask or 2
            if (running.drl == true) mask = mask or 4
            if (running.reFog == true) mask = mask or 8
            mask
        } else {
            null
        }
        val cloudGps = basic?.position?.let { p ->
            val lat = p.latitude
            val lon = p.longitude
            if (lat != null && lon != null && (lat != 0.0 || lon != 0.0)) lat to lon else null
        }

        val carGps = if (car?.lat != null && car.lon != null) car.lat to car.lon else null

        return MergedTelemetry(
            carStatus = car,
            carTimestampMs = carTsMs,
            carIsLive = carIsLive,
            carIsParkSnap = carIsParkSnap,
            carTransport = car?.transport,
            cloudStatus = cloud,
            cloudTimestampMs = cloudTsMs,
            cloudAvailable = cloud != null,
            // Security
            locked = hybrid(car?.locked, cloudLocked),
            sentry = resolveField(car?.sentry, cloudSentry, carTsMs, sentryCloudTsMs, carIsLive),
            valetActive = carOnly(car?.valetActive),
            ign = hybrid(car?.ign, cloudIgn),
            // Exterior & Doors
            doorDriverOpen = hybrid(car?.doorDriverOpen, parseCloudDoor(safety?.doorOpenStatusDriver)),
            doorPassengerOpen = hybrid(car?.doorPassengerOpen, parseCloudDoor(safety?.doorOpenStatusPassenger)),
            doorRearLeftOpen = hybrid(car?.doorRearLeftOpen, parseCloudDoor(safety?.doorOpenStatusDriverRear)),
            doorRearRightOpen = hybrid(car?.doorRearRightOpen, parseCloudDoor(safety?.doorOpenStatusPassengerRear)),
            frunkOpen = hybrid(car?.frunkOpen, parseCloudDoor(safety?.engineHoodOpenStatus)),
            trunkOpen = hybrid(car?.trunkOpen, parseCloudDoor(safety?.trunkOpenStatus)),
            chargePortOpen = hybrid(car?.chargePortOpen, cloudChargePort),
            mirrorsFolded = carOnly(car?.mirrorsFolded),
            // Windows & Sunshade
            shadePct = hybrid(car?.shadePct, cloudShadePct),
            winFL = hybrid(car?.winFL, cloudWinFL),
            winFR = hybrid(car?.winFR, cloudWinFR),
            winRL = hybrid(car?.winRL, cloudWinRL),
            winRR = hybrid(car?.winRR, cloudWinRR),
            // Climate & Temps
            cabinC = hybrid(car?.cabinC, cloudCabinC),
            outC = hybrid(car?.outC, cloudOutC),
            battC = carOnly(car?.battC),
            hvacOn = hybrid(car?.hvacOn, cloudHvacOn),
            hvacDrvC = hybrid(car?.hvacDrvC, cloudSetTemp),
            hvacPasC = carOnly(car?.hvacPasC),
            circ = carOnly(car?.circ),
            // Powertrain
            soc = hybrid(car?.soc, cloudSoc),
            rangeKm = hybrid(car?.rangeKm?.takeIf { it > 0 }, cloudRange),
            odoKm = hybrid(car?.odoKm?.takeIf { it > 0 }, cloudOdo),
            gear = hybrid(car?.gear, cloudGear),
            speedKmh = hybrid(car?.speedKmh, cloudSpeed),
            driveMode = carOnly(car?.driveMode),
            // Cabin & Lights
            seatsMask = carOnly(car?.seatsMask),
            drvBelt = hybrid(car?.drvBelt, cloudDrvBelt),
            lightsMask = hybrid(car?.lightsMask, cloudLightsMask),
            // Head Unit
            screenOn = carOnly(car?.screenOn),
            recording = carOnly(car?.recording),
            btBridge = carOnly(car?.btBridge),
            usbFreeGb = carOnly(car?.usbFreeGb),
            usbTotalGb = carOnly(car?.usbTotalGb),
            gps = hybrid(carGps, cloudGps),
            cfgVersion = carOnly(car?.cfgVersion?.takeIf { it > 0L }),
            appVer = carOnly(car?.appVer),
        )
    }
}
