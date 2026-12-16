package com.openzeekr.app.carbridge

import com.openzeekr.app.net.model.VehicleStatusBean
import java.util.Locale
import kotlin.math.abs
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

/** Combined open + lock state for side doors and trunk. */
enum class DoorLatchState {
    OPEN,
    CLOSED_UNLOCKED,
    CLOSED_LOCKED,
    CLOSED,
}

/** Rich charge port flap + cable + charging state. */
enum class ChargePortState {
    CHARGING,
    PLUGGED_IN,
    OPEN,
    CLOSED,
}

/** Normalized high-voltage charging state. */
enum class ChargingStatusKind {
    CHARGING,
    SCHEDULED,
    COMPLETE,
    PLUGGED_IN,
    UNPLUGGED,
}

/** Single-corner TPMS reading from Zeekr Cloud. */
data class TireReading(
    val pressureKpa: Double?,
    val tempC: Double?,
    val pressureWarn: Boolean = false,
    val tempWarn: Boolean = false,
) {
    val hasWarning: Boolean get() = pressureWarn || tempWarn
}

/** Single-seat thermal comfort reading (heat level 0..3, vent level 0..3). */
data class SeatComfortReading(
    val heatLevel: Int = 0,
    val ventLevel: Int = 0,
) {
    val isActive: Boolean get() = heatLevel > 0 || ventLevel > 0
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
    val cloudDrivingCarAppOffline: Boolean = false,
    // Security & Access
    val locked: SourcedValue<Boolean>?,
    val sentry: SourcedValue<Int>?,
    val valetActive: SourcedValue<Boolean>?,
    val ign: SourcedValue<String>?,
    val parkBrakeEngaged: SourcedValue<Boolean>? = null,
    val usageMode: SourcedValue<String>? = null,
    val parkedSinceMs: SourcedValue<Long>? = null,
    val alarmTriggered: SourcedValue<Boolean>? = null,
    // Exterior & Doors
    val doorDriverOpen: SourcedValue<Boolean>?,
    val doorPassengerOpen: SourcedValue<Boolean>?,
    val doorRearLeftOpen: SourcedValue<Boolean>?,
    val doorRearRightOpen: SourcedValue<Boolean>?,
    val doorDriverState: SourcedValue<DoorLatchState>? = null,
    val doorPassengerState: SourcedValue<DoorLatchState>? = null,
    val doorRearLeftState: SourcedValue<DoorLatchState>? = null,
    val doorRearRightState: SourcedValue<DoorLatchState>? = null,
    val frunkOpen: SourcedValue<Boolean>?,
    val trunkOpen: SourcedValue<Boolean>?,
    val trunkState: SourcedValue<DoorLatchState>? = null,
    val chargePortOpen: SourcedValue<Boolean>?,
    val chargePortState: SourcedValue<ChargePortState>? = null,
    val mirrorsFolded: SourcedValue<Boolean>?,
    // Windows & Sunshade
    val shadePct: SourcedValue<Int>?,
    val winFL: SourcedValue<Int>?,
    val winFR: SourcedValue<Int>?,
    val winRL: SourcedValue<Int>?,
    val winRR: SourcedValue<Int>?,
    // Climate & Air Quality (no fragrance)
    val cabinC: SourcedValue<Double>?,
    val outC: SourcedValue<Double>?,
    val battC: SourcedValue<Double>?,
    val hvacOn: SourcedValue<Boolean>?,
    val hvacDrvC: SourcedValue<Double>?,
    val hvacPasC: SourcedValue<Double>?,
    val circ: SourcedValue<Int>?,
    val defrostOn: SourcedValue<Boolean>? = null,
    val steerHeatOn: SourcedValue<Boolean>? = null,
    val seatDriverComfort: SourcedValue<SeatComfortReading>? = null,
    val seatPassengerComfort: SourcedValue<SeatComfortReading>? = null,
    val seatRearLeftComfort: SourcedValue<SeatComfortReading>? = null,
    val seatRearRightComfort: SourcedValue<SeatComfortReading>? = null,
    val pm25: SourcedValue<Int>? = null,
    val pm25Level: SourcedValue<Int>? = null,
    val humidityPct: SourcedValue<Int>? = null,
    val overheatProtActive: SourcedValue<Boolean>? = null,
    val airBlowerActive: SourcedValue<Boolean>? = null,
    // Powertrain & Charging
    val soc: SourcedValue<Int>?,
    val rangeKm: SourcedValue<Int>?,
    val range100SocKm: SourcedValue<Int>? = null,
    val odoKm: SourcedValue<Int>?,
    val gear: SourcedValue<String>?,
    val speedKmh: SourcedValue<Int>?,
    val tripMeter1Km: SourcedValue<Double>? = null,
    val tripMeter2Km: SourcedValue<Double>? = null,
    val avgSpeedKmh: SourcedValue<Int>? = null,
    val driveMode: SourcedValue<Int>?,
    val pwrFlow: SourcedValue<Int>? = null,
    val avgConsumption: SourcedValue<Double>? = null,
    val chargingState: SourcedValue<ChargingStatusKind>? = null,
    val chargePowerKw: SourcedValue<Double>? = null,
    val chargePhases: Int? = null,
    val chargeIsDc: Boolean = false,
    val chargeVolts: SourcedValue<Int>? = null,
    val chargeAmps: SourcedValue<Double>? = null,
    val acCurrentLimitA: SourcedValue<Int>? = null,
    val timeToFullLabel: SourcedValue<String>? = null,
    val hvBattPreheat: SourcedValue<Boolean>? = null,
    // Tires & Vehicle Health
    val tireFL: SourcedValue<TireReading>? = null,
    val tireFR: SourcedValue<TireReading>? = null,
    val tireRL: SourcedValue<TireReading>? = null,
    val tireRR: SourcedValue<TireReading>? = null,
    val aux12vVolts: SourcedValue<Double>? = null,
    val aux12vPct: SourcedValue<Int>? = null,
    val serviceKm: SourcedValue<Int>? = null,
    val serviceDays: SourcedValue<Int>? = null,
    val brakeFluidOk: SourcedValue<Boolean>? = null,
    val washerFluidOk: SourcedValue<Boolean>? = null,
    // Cabin & Lights
    val seatsMask: SourcedValue<Int>?,
    val drvBelt: SourcedValue<Boolean>?,
    val pasBelt: SourcedValue<Boolean>? = null,
    val rlBelt: SourcedValue<Boolean>? = null,
    val rcBelt: SourcedValue<Boolean>? = null,
    val rrBelt: SourcedValue<Boolean>? = null,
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
        get() = locked != null || sentry != null || valetActive != null || ign != null ||
            parkBrakeEngaged != null || usageMode != null || parkedSinceMs != null || alarmTriggered != null

    val hasDoorsCard: Boolean
        get() = doorDriverState != null || doorPassengerState != null || doorRearLeftState != null ||
            doorRearRightState != null || doorDriverOpen != null || doorPassengerOpen != null ||
            doorRearLeftOpen != null || doorRearRightOpen != null || frunkOpen != null ||
            trunkState != null || trunkOpen != null || chargePortState != null ||
            chargePortOpen != null || mirrorsFolded != null

    val hasWindowsCard: Boolean
        get() = shadePct != null || winFL != null || winFR != null || winRL != null || winRR != null

    val hasClimateCard: Boolean
        get() = cabinC != null || outC != null || battC != null || hvacOn != null ||
            hvacDrvC != null || hvacPasC != null || circ != null || defrostOn != null ||
            steerHeatOn != null || seatDriverComfort != null || seatPassengerComfort != null ||
            seatRearLeftComfort != null || seatRearRightComfort != null || pm25 != null ||
            humidityPct != null || overheatProtActive != null || airBlowerActive != null

    val hasPowertrainCard: Boolean
        get() = soc != null || rangeKm != null || range100SocKm != null || odoKm != null ||
            gear != null || speedKmh != null || tripMeter1Km != null || tripMeter2Km != null ||
            avgSpeedKmh != null || driveMode != null || pwrFlow != null ||
            avgConsumption != null || chargingState != null || chargePowerKw != null ||
            hvBattPreheat != null

    val hasTiresHealthCard: Boolean
        get() = tireFL != null || tireFR != null || tireRL != null || tireRR != null ||
            aux12vVolts != null || serviceKm != null || serviceDays != null ||
            brakeFluidOk != null || washerFluidOk != null

    val hasCabinLightsCard: Boolean
        get() = seatsMask != null || drvBelt != null || pasBelt != null || rlBelt != null ||
            rcBelt != null || rrBelt != null || lightsMask != null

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
        rightHandDrive: Boolean = false,
        localValetActive: Boolean = false,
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
        val pollution = add?.pollutionStatus

        fun <T> carOnly(value: T?): SourcedValue<T>? =
            value?.let { SourcedValue(it, if (carIsLive) FieldSource.CAR_LIVE else FieldSource.CAR_CACHED, carTsMs) }

        fun <T> cloudOnly(value: T?): SourcedValue<T>? =
            value?.let { SourcedValue(it, FieldSource.CLOUD_LIVE, cloudTsMs) }

        fun <T> hybrid(carVal: T?, cloudVal: T?): SourcedValue<T>? =
            resolveField(carVal, cloudVal, carTsMs, cloudTsMs, carIsLive)

        fun parseCloudLock(raw: String?): Boolean? = raw?.trim()?.takeIf { it.isNotEmpty() }?.let {
            when (it) {
                "1", "2" -> true
                "0" -> false
                else -> null
            }
        }

        fun parseCloudDoorOpen(raw: String?): Boolean? =
            raw?.trim()?.takeIf { it.isNotEmpty() }?.let { it != "0" }

        fun buildLatchState(open: Boolean?, locked: Boolean?): DoorLatchState? {
            if (open == null && locked == null) return null
            return when {
                open == true -> DoorLatchState.OPEN
                locked == true -> DoorLatchState.CLOSED_LOCKED
                locked == false -> DoorLatchState.CLOSED_UNLOCKED
                else -> DoorLatchState.CLOSED
            }
        }

        // Security & Access
        val cloudLocked = parseCloudLock(safety?.centralLockingStatus)
        val cloudSentry = cloudControlState?.get("vstdModeState")?.trim()?.let { raw ->
            when {
                raw == "1" || raw.equals("true", ignoreCase = true) -> 2
                raw == "0" || raw.equals("false", ignoreCase = true) -> 0
                else -> null
            }
        }
        val cloudIgn = basic?.engineStatus?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            when (raw.lowercase(Locale.ROOT)) {
                "engine-off", "engine_off", "off", "0" -> "OFF"
                "acc" -> "ACC"
                "engine-on", "engine_running", "running", "on", "driving", "1" ->
                    if ((basic.speed ?: 0) > 0) "DRIVING" else "ON"
                else -> raw.uppercase(Locale.ROOT)
            }
        }
        val cloudParkBrake = safety?.electricParkBrakeStatus?.trim()?.takeIf { it.isNotEmpty() }?.let {
            when (it) {
                "1" -> true
                "0" -> false
                else -> null
            }
        }
        val cloudUsageMode = basic?.usageMode?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            when (raw.uppercase(Locale.ROOT)) {
                "0" -> "DEEP_SLEEP"
                "1" -> "PARKED"
                "2" -> "CONVENIENCE"
                "3" -> "ACTIVE"
                "4" -> "READY"
                "13", "DRIVING" -> "DRIVING"
                else -> raw
            }
        }
        val isDrivingNow = (carIsLive && ((car?.speedKmh ?: 0) > 0 || car?.gear?.let { it != "P" && it.isNotBlank() } == true)) ||
            (!carIsLive && ((basic?.speed ?: 0) > 0 || cloudUsageMode == "DRIVING"))
        val cloudParkedSince = cloud?.parkTimeMs?.takeIf { it > 0L && it <= nowMs && !isDrivingNow }
        val cloudAlarmTriggered = run {
            val alrm = safety?.alarmStatus?.trim()?.takeIf { it.isNotEmpty() }
            val crash = safety?.srsCrashStatus?.trim()?.takeIf { it.isNotEmpty() }
            when {
                (alrm != null && alrm != "0") || (crash != null && crash != "0") -> true
                else -> null
            }
        }

        // Doors & Trunk (3-state: Open / Closed · Unlocked / Locked)
        val cloudDrvOpen = parseCloudDoorOpen(safety?.doorOpenStatusDriver)
        val cloudPasOpen = parseCloudDoorOpen(safety?.doorOpenStatusPassenger)
        val cloudRlOpen = parseCloudDoorOpen(safety?.doorOpenStatusDriverRear)
        val cloudRrOpen = parseCloudDoorOpen(safety?.doorOpenStatusPassengerRear)
        val cloudFrunkOpen = parseCloudDoorOpen(safety?.engineHoodOpenStatus)
        val cloudTrunkOpen = parseCloudDoorOpen(safety?.trunkOpenStatus)

        val cloudDrvLatch = buildLatchState(cloudDrvOpen, parseCloudLock(safety?.doorLockStatusDriver) ?: cloudLocked)
        val cloudPasLatch = buildLatchState(cloudPasOpen, parseCloudLock(safety?.doorLockStatusPassenger) ?: cloudLocked)
        val cloudRlLatch = buildLatchState(cloudRlOpen, parseCloudLock(safety?.doorLockStatusDriverRear) ?: cloudLocked)
        val cloudRrLatch = buildLatchState(cloudRrOpen, parseCloudLock(safety?.doorLockStatusPassengerRear) ?: cloudLocked)
        val cloudTrunkLatch = buildLatchState(cloudTrunkOpen, parseCloudLock(safety?.trunkLockStatus) ?: cloudLocked)

        val carDrvLatch = car?.let { buildLatchState(it.doorDriverOpen, it.locked) }
        val carPasLatch = car?.let { buildLatchState(it.doorPassengerOpen, it.locked) }
        val carRlLatch = car?.let { buildLatchState(it.doorRearLeftOpen, it.locked) }
        val carRrLatch = car?.let { buildLatchState(it.doorRearRightOpen, it.locked) }
        val carTrunkLatch = car?.let { buildLatchState(it.trunkOpen, it.locked) }

        val cloudChargePortOpen = if (elec != null && (elec.chargeLidAcStatus != null || elec.chargeLidDcAcStatus != null)) {
            elec.chargePortOpen
        } else {
            null
        }
        val cloudChargePortState: ChargePortState? = when {
            elec == null -> null
            elec.chargingActive -> ChargePortState.CHARGING
            elec.pluggedIn -> ChargePortState.PLUGGED_IN
            cloudChargePortOpen == true -> ChargePortState.OPEN
            cloudChargePortOpen == false -> ChargePortState.CLOSED
            else -> null
        }
        val carChargePortState: ChargePortState? = car?.chargePortOpen?.let { isOpen ->
            if (isOpen) ChargePortState.OPEN else ChargePortState.CLOSED
        }

        // Windows & Sunshade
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

        // Climate & Air Quality (no fragrance)
        val cloudCabinC = climate?.interiorTemp?.trim()?.toDoubleOrNull()?.takeIf { it in -50.0..95.0 }
        val cloudOutC = climate?.exteriorTemp?.trim()?.toDoubleOrNull()?.takeIf { it in -50.0..95.0 }
        val cloudHvacOn = climate?.preClimateActive
        val cloudSetTemp = climate?.crSetTemp?.trim()?.toDoubleOrNull()?.takeIf { it in 14.0..35.0 }
        val cloudDefrostOn = climate?.defrost?.trim()?.takeIf { it.isNotEmpty() }?.let {
            it == "1" || it.equals("true", ignoreCase = true)
        }
        val cloudSteerHeatOn = climate?.steerWhlHeatingSts?.trim()?.takeIf { it.isNotEmpty() }?.let {
            when (it.lowercase(Locale.ROOT)) {
                "1", "true" -> true
                "0", "2", "false" -> false
                else -> null
            }
        }
        fun seatComfort(heatRaw: String?, ventRaw: String?): SeatComfortReading? {
            val h = heatRaw?.trim()?.toIntOrNull()?.takeIf { it in 0..3 }
            val v = ventRaw?.trim()?.toIntOrNull()?.takeIf { it in 0..3 }
            if (h == null && v == null) return null
            return SeatComfortReading(heatLevel = h ?: 0, ventLevel = v ?: 0)
        }
        val cloudSeatDrv = seatComfort(climate?.drvHeatSts, climate?.drvVentDetail)
        val cloudSeatPas = seatComfort(climate?.passHeatingSts, climate?.passVentDetail)
        val cloudSeatRl = seatComfort(climate?.rlHeatingSts, climate?.rlVentDetail)
        val cloudSeatRr = seatComfort(climate?.rrHeatingSts, climate?.rrVentDetail)
        val cloudPm25 = pollution?.interiorPM25?.takeIf { it in 0..999 }
        val cloudPm25Level = pollution?.interiorPM25Level?.takeIf { it in 0..4 }
        val cloudHumidity = pollution?.relHumSts?.takeIf { it in 0..100 }

        // Powertrain & Charging
        val cloudSoc = (elec?.stateOfCharge?.takeIf { it.isNotBlank() } ?: elec?.chargeLevel)
            ?.trim()?.toDoubleOrNull()?.roundToInt()?.takeIf { it in 0..100 }
        val cloudRange = (elec?.distanceToEmptyOnBatteryOnly?.takeIf { it.isNotBlank() && it != "0" }
            ?: basic?.distanceToEmpty)
            ?.trim()?.toDoubleOrNull()?.roundToInt()?.takeIf { it > 0 }
        val cloudRange100 = elec?.distanceToEmptyOnBattery100Soc
            ?.trim()?.toDoubleOrNull()?.roundToInt()
            ?.takeIf { r100 -> r100 > 0 && (cloudRange == null || r100 >= cloudRange) }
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
        val cloudChargingState: ChargingStatusKind? = elec?.let { e ->
            val cs = e.chargerState?.trim()?.toIntOrNull()
            when {
                e.chargingActive -> ChargingStatusKind.CHARGING
                cs == 6 || e.bookChargeSts == "1" -> ChargingStatusKind.SCHEDULED
                cs == 4 || cs == 26 -> ChargingStatusKind.COMPLETE
                e.pluggedIn -> ChargingStatusKind.PLUGGED_IN
                e.chargerState != null || e.statusOfChargerConnection != null || e.dcDcConnectStatus != null ->
                    ChargingStatusKind.UNPLUGGED
                else -> null
            }
        }
        val cloudChargePowerKw = elec?.chargePowerW?.takeIf { it > 0.0 }?.let { it / 1000.0 }
        val cloudChargeVolts = elec?.let { e ->
            val rawV = if (e.isDcCharging) e.dcChargePileUAct else e.chargeUAct
            rawV?.trim()?.toDoubleOrNull()?.let { abs(it).roundToInt() }?.takeIf { it > 0 }
        }
        val cloudChargeAmps = elec?.let { e ->
            val rawA = if (e.isDcCharging) e.dcChargePileIAct else e.chargeIAct
            rawA?.trim()?.toDoubleOrNull()?.let { abs(it) }?.takeIf { it > 0.0 }
        }
        val cloudAcLimit = elec?.acSettingCurrent?.trim()?.toDoubleOrNull()?.roundToInt()?.takeIf { it in 1..64 }

        // Tires & Vehicle Health
        fun buildTire(pressRaw: String?, temp: Double?, pWarn: Boolean?, tWarn: Boolean?): TireReading? {
            val kpa = pressRaw?.trim()?.toDoubleOrNull()?.takeIf { it in 50.0..600.0 }
            val tempValid = temp?.takeIf { it in -40.0..120.0 }
            if (kpa == null && tempValid == null) return null
            return TireReading(
                pressureKpa = kpa,
                tempC = tempValid,
                pressureWarn = pWarn == true,
                tempWarn = tWarn == true,
            )
        }
        val tireDriver = buildTire(
            maint?.tyreStatusDriver,
            maint?.tyreTempDriver,
            maint?.tyrePreWarningDriver,
            maint?.tyreTempWarningDriver,
        )
        val tirePassenger = buildTire(
            maint?.tyreStatusPassenger,
            maint?.tyreTempPassenger,
            maint?.tyrePreWarningPassenger,
            maint?.tyreTempWarningPassenger,
        )
        val tireDriverRear = buildTire(
            maint?.tyreStatusDriverRear,
            maint?.tyreTempDriverRear,
            maint?.tyrePreWarningDriverRear,
            maint?.tyreTempWarningDriverRear,
        )
        val tirePassengerRear = buildTire(
            maint?.tyreStatusPassengerRear,
            maint?.tyreTempPassengerRear,
            maint?.tyrePreWarningPassengerRear,
            maint?.tyreTempWarningPassengerRear,
        )
        // Map Driver/Passenger onto Left/Right corners respecting vehicle drive side
        val cloudTireFL = if (rightHandDrive) tirePassenger else tireDriver
        val cloudTireFR = if (rightHandDrive) tireDriver else tirePassenger
        val cloudTireRL = if (rightHandDrive) tirePassengerRear else tireDriverRear
        val cloudTireRR = if (rightHandDrive) tireDriverRear else tirePassengerRear

        val cloudAux12vV = maint?.lowVoltageBattery?.takeIf { it in 5.0..18.0 }
        val cloudAux12vPct = maint?.lowVoltageBatteryPct?.roundToInt()?.takeIf { it in 0..100 }
        val cloudServiceKm = maint?.distanceToService?.takeIf { it >= 0 }
        val cloudServiceDays = maint?.daysToService?.takeIf { it >= 0 }
        val cloudBrakeFluidOk = maint?.brakeFluidLevelStatus?.trim()?.takeIf { it.isNotEmpty() }?.let {
            when (it) {
                "0" -> true
                "1", "2" -> false
                else -> null // "3" = not monitored on SEA EVs
            }
        }
        val cloudWasherFluidOk = maint?.washerFluidLevelStatus?.trim()?.takeIf { it.isNotEmpty() }?.let {
            when (it) {
                "1" -> true
                "0", "2" -> false
                else -> null
            }
        }
        val cloudTrip1Km = running?.tripMeter1?.takeIf { it > 0.0 }
        val cloudTrip2Km = running?.tripMeter2?.takeIf { it > 0.0 }
        val cloudAvgSpeedKmh = running?.avgSpeed?.takeIf { it > 0 }

        // Cabin & Lights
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

        val resolvedSentry = resolveField(car?.sentry, cloudSentry, carTsMs, sentryCloudTsMs, carIsLive)
        val sentryArmed = (resolvedSentry?.value ?: 0) >= 2
        // When car is NOT live (park_snap / cached) and Cloud confirms Deep Sleep (head unit
        // powered down) or parked dark with Sentry explicitly OFF (e.g. covered trusted zone),
        // park-exit snapshots captured right as the screen turned off would otherwise stay stuck
        // showing "Recording" + "Ready". Reconcile them from Cloud instead.
        val headUnitAsleepByCloud = !carIsLive && !sentryArmed && cloud != null && (
            cloudUsageMode == "DEEP_SLEEP" ||
                (carIsParkSnap && car?.screenOn == false && resolvedSentry?.value == 0 &&
                    (cloudIgn == "OFF" || cloudLocked == true))
            )
        val cloudDrivingCarAppOffline = !carIsLive && isDrivingNow && cloud != null
        val resolvedScreenOn = when {
            cloudDrivingCarAppOffline -> null
            headUnitAsleepByCloud -> SourcedValue(false, FieldSource.CLOUD_LIVE, cloudTsMs)
            else -> carOnly(car?.screenOn)
        }
        val resolvedRecording = when {
            cloudDrivingCarAppOffline -> null
            headUnitAsleepByCloud -> SourcedValue(false, FieldSource.CLOUD_LIVE, cloudTsMs)
            else -> carOnly(car?.recording)
        }
        val resolvedBtBridge = when {
            cloudDrivingCarAppOffline -> null
            headUnitAsleepByCloud -> SourcedValue("stopped", FieldSource.CLOUD_LIVE, cloudTsMs)
            else -> carOnly(car?.btBridge)
        }

        val resolvedLocked = hybrid(car?.locked, cloudLocked)
        val resolvedValetActive = when {
            carIsLive -> carOnly(car?.valetActive)
            localValetActive -> SourcedValue(true, FieldSource.CLOUD_LIVE, nowMs)
            else -> carOnly(car?.valetActive)
        }
        val resolvedMirrorsFolded = run {
            // On Zeekr 7X, exterior lock automatically folds side mirrors, but park_snap is
            // captured at screen-off BEFORE walk-away lock finishes (so car.mirrorsFolded is
            // still false/"Open"). Reconcile to Folded whenever parked (!carIsLive) and locked.
            if (car != null && !carIsLive && !cloudDrivingCarAppOffline && resolvedLocked?.value == true && car.mirrorsFolded != true) {
                if (cloudLocked == true && cloud != null) {
                    SourcedValue(true, FieldSource.CLOUD_LIVE, cloudTsMs)
                } else {
                    SourcedValue(true, FieldSource.CAR_CACHED, carTsMs)
                }
            } else if (cloudDrivingCarAppOffline) {
                null
            } else {
                carOnly(car?.mirrorsFolded)
            }
        }

        return MergedTelemetry(
            carStatus = car,
            carTimestampMs = carTsMs,
            carIsLive = carIsLive,
            carIsParkSnap = carIsParkSnap,
            carTransport = car?.transport,
            cloudStatus = cloud,
            cloudTimestampMs = cloudTsMs,
            cloudAvailable = cloud != null,
            cloudDrivingCarAppOffline = cloudDrivingCarAppOffline,
            // Security & Access
            locked = resolvedLocked,
            sentry = resolvedSentry,
            valetActive = resolvedValetActive,
            ign = hybrid(car?.ign, cloudIgn),
            parkBrakeEngaged = cloudOnly(cloudParkBrake),
            usageMode = cloudOnly(cloudUsageMode),
            parkedSinceMs = cloudOnly(cloudParkedSince),
            alarmTriggered = cloudOnly(cloudAlarmTriggered),
            // Exterior & Doors
            doorDriverOpen = hybrid(car?.doorDriverOpen, cloudDrvOpen),
            doorPassengerOpen = hybrid(car?.doorPassengerOpen, cloudPasOpen),
            doorRearLeftOpen = hybrid(car?.doorRearLeftOpen, cloudRlOpen),
            doorRearRightOpen = hybrid(car?.doorRearRightOpen, cloudRrOpen),
            doorDriverState = hybrid(carDrvLatch, cloudDrvLatch),
            doorPassengerState = hybrid(carPasLatch, cloudPasLatch),
            doorRearLeftState = hybrid(carRlLatch, cloudRlLatch),
            doorRearRightState = hybrid(carRrLatch, cloudRrLatch),
            frunkOpen = hybrid(car?.frunkOpen, cloudFrunkOpen),
            trunkOpen = hybrid(car?.trunkOpen, cloudTrunkOpen),
            trunkState = hybrid(carTrunkLatch, cloudTrunkLatch),
            chargePortOpen = hybrid(car?.chargePortOpen, cloudChargePortOpen),
            chargePortState = if (cloudChargePortState == ChargePortState.CHARGING || cloudChargePortState == ChargePortState.PLUGGED_IN) {
                // Cloud carries cable/charging state that ECARX flap-only boolean lacks
                cloudOnly(cloudChargePortState)
            } else {
                hybrid(carChargePortState, cloudChargePortState)
            },
            mirrorsFolded = resolvedMirrorsFolded,
            // Windows & Sunshade
            shadePct = hybrid(car?.shadePct, cloudShadePct),
            winFL = hybrid(car?.winFL, cloudWinFL),
            winFR = hybrid(car?.winFR, cloudWinFR),
            winRL = hybrid(car?.winRL, cloudWinRL),
            winRR = hybrid(car?.winRR, cloudWinRR),
            // Climate & Air Quality
            cabinC = hybrid(car?.cabinC, cloudCabinC),
            outC = hybrid(car?.outC, cloudOutC),
            battC = carOnly(car?.battC),
            hvacOn = hybrid(car?.hvacOn, cloudHvacOn),
            hvacDrvC = hybrid(car?.hvacDrvC, cloudSetTemp),
            hvacPasC = carOnly(car?.hvacPasC),
            circ = carOnly(car?.circ),
            defrostOn = cloudOnly(cloudDefrostOn),
            steerHeatOn = cloudOnly(cloudSteerHeatOn),
            seatDriverComfort = cloudOnly(cloudSeatDrv),
            seatPassengerComfort = cloudOnly(cloudSeatPas),
            seatRearLeftComfort = cloudOnly(cloudSeatRl),
            seatRearRightComfort = cloudOnly(cloudSeatRr),
            pm25 = cloudOnly(cloudPm25),
            pm25Level = cloudOnly(cloudPm25Level),
            humidityPct = cloudOnly(cloudHumidity),
            overheatProtActive = cloudOnly(climate?.climateOverHeatProActive),
            airBlowerActive = cloudOnly(climate?.airBlowerActive),
            // Powertrain & Charging
            soc = hybrid(car?.soc, cloudSoc),
            rangeKm = hybrid(car?.rangeKm?.takeIf { it > 0 }, cloudRange),
            range100SocKm = cloudOnly(cloudRange100),
            odoKm = hybrid(car?.odoKm?.takeIf { it > 0 }, cloudOdo),
            gear = hybrid(car?.gear, cloudGear),
            speedKmh = hybrid(car?.speedKmh, cloudSpeed),
            tripMeter1Km = cloudOnly(cloudTrip1Km),
            tripMeter2Km = cloudOnly(cloudTrip2Km),
            avgSpeedKmh = cloudOnly(cloudAvgSpeedKmh),
            driveMode = carOnly(car?.driveMode),
            pwrFlow = carOnly(car?.pwrFlow),
            avgConsumption = cloudOnly(elec?.avgConsumption),
            chargingState = cloudOnly(cloudChargingState),
            chargePowerKw = cloudOnly(cloudChargePowerKw),
            chargePhases = elec?.chargePhases,
            chargeIsDc = elec?.isDcCharging == true,
            chargeVolts = cloudOnly(cloudChargeVolts),
            chargeAmps = cloudOnly(cloudChargeAmps),
            acCurrentLimitA = cloudOnly(cloudAcLimit),
            timeToFullLabel = cloudOnly(elec?.timeToFullLabel),
            hvBattPreheat = cloudOnly(elec?.hvBatteryPreHeatingActive),
            // Tires & Vehicle Health
            tireFL = cloudOnly(cloudTireFL),
            tireFR = cloudOnly(cloudTireFR),
            tireRL = cloudOnly(cloudTireRL),
            tireRR = cloudOnly(cloudTireRR),
            aux12vVolts = cloudOnly(cloudAux12vV),
            aux12vPct = cloudOnly(cloudAux12vPct),
            serviceKm = cloudOnly(cloudServiceKm),
            serviceDays = cloudOnly(cloudServiceDays),
            brakeFluidOk = cloudOnly(cloudBrakeFluidOk),
            washerFluidOk = cloudOnly(cloudWasherFluidOk),
            // Cabin & Lights
            seatsMask = carOnly(car?.seatsMask),
            drvBelt = run {
                val driverSeatEmpty = car?.seatsMask != null && (car.seatsMask and 1) == 0
                val parkedOff = headUnitAsleepByCloud || cloudIgn == "OFF" || cloudLocked == true || cloudGear == "P"
                if (!carIsLive && car?.drvBelt == true && cloudDrvBelt == null && driverSeatEmpty && parkedOff) {
                    // Zeekr 7X ECARX BELT_DRIVER (0x00201200) intermittently glitches to 1 ("buckled")
                    // during sleep/wake with nobody in the seat; reconcile to unfastened when parked empty.
                    if (cloud != null) SourcedValue(false, FieldSource.CLOUD_LIVE, cloudTsMs)
                    else carOnly(false)
                } else {
                    hybrid(car?.drvBelt, cloudDrvBelt)
                }
            },
            pasBelt = cloudOnly(safety?.seatBeltStatusPassenger),
            rlBelt = cloudOnly(safety?.seatBeltStatusDriverRear),
            rcBelt = cloudOnly(safety?.seatBeltStatusMidRear),
            rrBelt = cloudOnly(safety?.seatBeltStatusPassengerRear),
            lightsMask = hybrid(car?.lightsMask, cloudLightsMask),
            // Head Unit
            screenOn = resolvedScreenOn,
            recording = resolvedRecording,
            btBridge = resolvedBtBridge,
            usbFreeGb = carOnly(car?.usbFreeGb),
            usbTotalGb = carOnly(car?.usbTotalGb),
            gps = hybrid(carGps, cloudGps),
            cfgVersion = carOnly(car?.cfgVersion?.takeIf { it > 0L }),
            appVer = carOnly(car?.appVer),
        )
    }
}
