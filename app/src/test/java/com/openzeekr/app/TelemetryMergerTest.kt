package com.openzeekr.app

import com.openzeekr.app.carbridge.CarBridgeStore
import com.openzeekr.app.carbridge.CarLiveStatus
import com.openzeekr.app.carbridge.CardSourceState
import com.openzeekr.app.carbridge.ChargePortState
import com.openzeekr.app.carbridge.ChargingStatusKind
import com.openzeekr.app.carbridge.DoorLatchState
import com.openzeekr.app.carbridge.FieldSource
import com.openzeekr.app.carbridge.TelemetryMerger
import com.openzeekr.app.carlogs.CarLogsSyncWorker
import com.openzeekr.app.net.model.AdditionalStatusVo
import com.openzeekr.app.net.model.BasicVehicleStatusVo
import com.openzeekr.app.net.model.ClimateStatusVo
import com.openzeekr.app.net.model.DrivingSafetyStatusVo
import com.openzeekr.app.net.model.ElectricStatusVo
import com.openzeekr.app.net.model.MaintenanceStatusVo
import com.openzeekr.app.net.model.PollutionStatusVo
import com.openzeekr.app.net.model.PositionVo
import com.openzeekr.app.net.model.RunningStatusVo
import com.openzeekr.app.net.model.VehicleStatusBean
import com.openzeekr.app.sentryntfy.SentryNtfyClient
import com.openzeekr.app.sentryntfy.SentryNtfyWorker
import io.aawireless.wirelessaamanipulator.connectors.CarHandshakeClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class TelemetryMergerTest {

    private fun sampleCloud(updateTime: Long): VehicleStatusBean = VehicleStatusBean(
        updateTime = updateTime,
        basicVehicleStatus = BasicVehicleStatusVo(
            engineStatus = "engine-off",
            speed = 0,
            distanceToEmpty = "410",
            position = PositionVo(latitude = 19.4326, longitude = -99.1332),
        ),
        additionalVehicleStatus = AdditionalStatusVo(
            drivingSafetyStatus = DrivingSafetyStatusVo(
                centralLockingStatus = "1",
                doorOpenStatusDriver = "0",
                doorOpenStatusPassenger = "0",
                doorOpenStatusDriverRear = "0",
                doorOpenStatusPassengerRear = "0",
                engineHoodOpenStatus = "0",
                trunkOpenStatus = "1",
            ),
            climateStatus = ClimateStatusVo(
                interiorTemp = "24.5",
                exteriorTemp = "19.0",
                preClimateActive = true,
                crSetTemp = "21.0",
                winPosDriver = "0",
                winPosPassenger = "15",
                winPosDriverRear = "0",
                winPosPassengerRear = "0",
            ),
            electricVehicleStatus = ElectricStatusVo(
                stateOfCharge = "78",
                distanceToEmptyOnBatteryOnly = "412",
                chargeLidAcStatus = "0",
                chargeLidDcAcStatus = "0",
            ),
            maintenanceStatus = MaintenanceStatusVo(odometer = 12345),
        ),
    )

    private fun sampleCar(
        tsSec: Long,
        receivedAtMs: Long,
        transport: String = "bt",
    ): CarLiveStatus = CarLiveStatus(
        carTsSec = tsSec,
        receivedAtMs = receivedAtMs,
        cfgVersion = 42L,
        valetActive = false,
        cabinC = 22.0,
        outC = 18.0,
        soc = 80,
        rangeKm = 420,
        battC = 27.5,
        odoKm = 12340,
        speedKmh = 0,
        gear = "P",
        sentry = 2,
        driveMode = 0x22010101,
        doorsMask = 0,
        chargePortOpen = false,
        shadePct = 100,
        locked = false,
        ign = "OFF",
        winFL = 0,
        winFR = 0,
        winRL = 0,
        winRR = 0,
        hvacOn = false,
        hvacDrvC = 20.5,
        hvacPasC = 21.5,
        screenOn = false,
        recording = false,
        mirrorFold = 0,
        circ = 1,
        transport = transport,
    )

    @Test
    fun freshLiveCarBeatsCloudOnSharedFields() {
        val nowMs = 1_765_000_100_000L
        val car = sampleCar(tsSec = 1_765_000_080L, receivedAtMs = nowMs - 20_000L, transport = "bt")
        val cloud = sampleCloud(updateTime = nowMs - 5_000L)

        val m = TelemetryMerger.merge(car = car, cloud = cloud, nowMs = nowMs)
        assertTrue(m.carIsLive)
        assertEquals(FieldSource.CAR_LIVE, m.locked?.source)
        assertEquals(false, m.locked?.value)
        assertEquals(FieldSource.CAR_LIVE, m.soc?.source)
        assertEquals(80, m.soc?.value)
        assertEquals(FieldSource.CAR_LIVE, m.sentry?.source)
        assertEquals(2, m.sentry?.value)
        assertEquals(
            CardSourceState.CAR_LIVE,
            TelemetryMerger.summarizeCardSources(listOf(m.locked!!.source, m.sentry!!.source)),
        )
    }

    @Test
    fun staleCarWithNewerCloudMergesMixedCardAndTagsCarOnlySensorsCached() {
        val nowMs = 1_765_007_200_000L
        val twoHoursAgoSec = (nowMs - 2 * 3_600_000L) / 1000L
        val car = sampleCar(tsSec = twoHoursAgoSec, receivedAtMs = twoHoursAgoSec * 1000L, transport = "park_snap")
        val cloud = sampleCloud(updateTime = nowMs - 30_000L)

        val m = TelemetryMerger.merge(car = car, cloud = cloud, nowMs = nowMs)
        assertFalse(m.carIsLive)
        assertTrue(m.carIsParkSnap)

        // Cloud wins on Cloud-backed fields (Lock, Trunk, Windows, Climate, SoC, Range, Odo)
        assertEquals(FieldSource.CLOUD_LIVE, m.locked?.source)
        assertEquals(true, m.locked?.value)
        assertEquals(FieldSource.CLOUD_LIVE, m.trunkOpen?.source)
        assertEquals(true, m.trunkOpen?.value)
        assertEquals(FieldSource.CLOUD_LIVE, m.winFR?.source)
        assertEquals(15, m.winFR?.value)
        assertEquals(FieldSource.CLOUD_LIVE, m.cabinC?.source)
        assertEquals(24.5, m.cabinC!!.value, 0.01)
        assertEquals(FieldSource.CLOUD_LIVE, m.soc?.source)
        assertEquals(78, m.soc?.value)
        assertEquals(FieldSource.CLOUD_LIVE, m.odoKm?.source)
        assertEquals(12345, m.odoKm?.value)

        // Car-only fields remain CAR_CACHED with original timestamp
        assertEquals(FieldSource.CAR_CACHED, m.sentry?.source)
        assertEquals(2, m.sentry?.value)
        assertEquals(twoHoursAgoSec * 1000L, m.sentry?.timestampMs)
        assertEquals(FieldSource.CAR_CACHED, m.mirrorsFolded?.source)
        assertEquals(true, m.mirrorsFolded?.value)
        assertEquals(FieldSource.CAR_CACHED, m.shadePct?.source)
        assertEquals(100, m.shadePct?.value)
        assertEquals(FieldSource.CAR_CACHED, m.battC?.source)
        assertEquals(27.5, m.battC!!.value, 0.01)

        // Security card has Cloud (Lock, Ign) + Cached (Sentry, Valet) => MIXED
        assertEquals(
            CardSourceState.MIXED,
            TelemetryMerger.summarizeCardSources(listOf(m.locked!!.source, m.sentry!!.source)),
        )
    }

    @Test
    fun recentParkSnapNewerThanOldCloudSnapshotStillWinsOverOlderCloud() {
        val nowMs = 1_765_001_000_000L
        val parkSec = (nowMs - 120_000L) / 1000L // 2 min ago
        val cloudOldMs = nowMs - 600_000L // 10 min ago
        val car = sampleCar(tsSec = parkSec, receivedAtMs = parkSec * 1000L, transport = "park_snap")
        val cloud = sampleCloud(updateTime = cloudOldMs)

        val m = TelemetryMerger.merge(car = car, cloud = cloud, nowMs = nowMs)
        assertFalse(m.carIsLive)
        assertEquals(FieldSource.CAR_CACHED, m.locked?.source)
        assertEquals(false, m.locked?.value)
        assertEquals(FieldSource.CAR_CACHED, m.soc?.source)
        assertEquals(80, m.soc?.value)
    }

    @Test
    fun cloudOnlyRendersCleanlyWhenCarWasNeverPinged() {
        val nowMs = 1_765_001_000_000L
        val cloud = sampleCloud(updateTime = nowMs / 1000L) // epoch seconds normalized to ms
        val m = TelemetryMerger.merge(car = null, cloud = cloud, nowMs = nowMs)

        assertTrue(m.hasAnyData)
        assertEquals((nowMs / 1000L) * 1000L, m.cloudTimestampMs)
        assertTrue(m.hasSecurityCard)
        assertTrue(m.hasDoorsCard)
        assertTrue(m.hasWindowsCard)
        assertTrue(m.hasClimateCard)
        assertTrue(m.hasPowertrainCard)
        assertFalse(m.hasCabinLightsCard)
        assertTrue(m.hasHeadUnitCard) // GPS from Cloud
        assertEquals(FieldSource.CLOUD_LIVE, m.locked?.source)
        assertNull(m.sentry)
        assertNull(m.mirrorsFolded)
    }

    @Test
    fun passiveNtfyParserPicksNewestParkSnapPreservingCaptureTimeAndOrdering() {
        val nowMs = 1_765_005_000_000L
        val olderMsg = SentryNtfyClient.RawNtfyMessage(
            id = "m1",
            timeSec = 1_765_001_000L,
            title = "Live car status",
            message = "{\"ts\":1765001000,\"soc\":70,\"locked\":false}",
            tags = listOf("car", "status", "req_r1"),
            attachmentUrl = null,
            attachmentBytes = null,
        )
        val parkSnapMsg = SentryNtfyClient.RawNtfyMessage(
            id = "m2",
            timeSec = 1_765_004_900L,
            title = "Park status snapshot",
            message = "{\"ts\":1765004895,\"soc\":68,\"locked\":true,\"screenOn\":false}",
            tags = listOf("car", "status", "park_snap"),
            attachmentUrl = null,
            attachmentBytes = null,
        )
        assertTrue(parkSnapMsg.isStatusReply)
        assertTrue(parkSnapMsg.isParkSnap)
        assertTrue(parkSnapMsg.isSilentControlReply)

        val picked = SentryNtfyWorker.parseNewestPassiveStatus(listOf(olderMsg, parkSnapMsg), nowMs = nowMs)
        assertNotNull(picked)
        val (status, _) = picked!!
        assertEquals("park_snap", status.transport)
        assertEquals(68, status.soc)
        assertEquals(true, status.locked)
        assertEquals(1_765_004_895_000L, status.receivedAtMs)

        // Ordering guard: older snapshot must never overwrite newer snapshot
        val newerExisting = status.copy(carTsSec = 1_765_004_950L, receivedAtMs = 1_765_004_950_000L)
        assertFalse(CarBridgeStore.isNewerLiveStatus(candidate = status, existing = newerExisting))
        assertTrue(CarBridgeStore.isNewerLiveStatus(candidate = newerExisting, existing = status))
        assertTrue(CarBridgeStore.isNewerLiveStatus(candidate = status, existing = null))

        // Post-drive recent park_snap check
        assertTrue(CarLogsSyncWorker.isRecentParkSnap(true, nowMs - 100_000L, nowMs))
        assertFalse(CarLogsSyncWorker.isRecentParkSnap(true, nowMs - 200_000L, nowMs))
        assertFalse(CarLogsSyncWorker.isRecentParkSnap(false, nowMs - 10_000L, nowMs))
    }

    @Test
    fun carHandshakeProjectionWaitGateParksWhileActiveWakesOnDropAndExitsOnStop() {
        val gate = CarHandshakeClient.ProjectionWaitGate()
        gate.markActive()
        assertTrue(gate.isActive)

        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val reconnectResult = AtomicBoolean(false)

        val worker = Thread {
            started.countDown()
            reconnectResult.set(gate.awaitDropOrStop())
            finished.countDown()
        }
        worker.start()
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertFalse("Gate should remain parked while projection is active", finished.await(120, TimeUnit.MILLISECONDS))

        // Mid-drive projection drop -> wakes immediately with true (reconnect RFCOMM)
        gate.onDropped()
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertTrue(reconnectResult.get())
        assertFalse(gate.isActive)

        // Second session active -> permanent stop wakes with false (exit thread)
        gate.markActive()
        val started2 = CountDownLatch(1)
        val finished2 = CountDownLatch(1)
        val reconnectResult2 = AtomicBoolean(true)
        val worker2 = Thread {
            started2.countDown()
            reconnectResult2.set(gate.awaitDropOrStop())
            finished2.countDown()
        }
        worker2.start()
        assertTrue(started2.await(2, TimeUnit.SECONDS))
        gate.requestStop()
        assertTrue(finished2.await(2, TimeUnit.SECONDS))
        assertFalse(reconnectResult2.get())
    }

    @Test
    fun cloudShadeSentryLightsBeltAndGearMergeCorrectlyAndParseFromRawJson() {
        val rawJson = """
            {
              "updateTime": "1765007180000",
              "basicVehicleStatus": { "engineStatus": "engine-off", "speed": "0" },
              "additionalVehicleStatus": {
                "climateStatus": { "interiorTemp": "20.5", "curtainPos": "0", "curtainOpenStatus": "1" },
                "drivingSafetyStatus": { "centralLockingStatus": "1", "seatBeltStatusDriver": "false" },
                "runningStatus": { "loBeam": "0", "hiBeam": "1", "drl": "1", "reFog": "0" },
                "drivingBehaviourStatus": { "gearAutoStatus": "0" }
              }
            }
        """.trimIndent()
        val parsedCloud = com.openzeekr.app.net.model.VehicleStatus.parse(
            kotlinx.serialization.json.Json.parseToJsonElement(rawJson) as kotlinx.serialization.json.JsonObject,
        )

        val nowMs = 1_765_007_200_000L
        val oldCarSec = (nowMs - 3 * 3_600_000L) / 1000L
        val oldCar = sampleCar(tsSec = oldCarSec, receivedAtMs = oldCarSec * 1000L, transport = "park_snap")
            .copy(shadePct = 100, sentry = 0, drvBelt = true, lightsMask = 0, gear = "D")

        val merged = TelemetryMerger.merge(
            car = oldCar,
            cloud = parsedCloud,
            nowMs = nowMs,
            cloudControlState = mapOf("vstdModeState" to "1"),
            cloudControlStateTsMs = nowMs - 5_000L,
        )

        // All 5 newly wired fields resolve to CLOUD_LIVE when Car snapshot is stale
        assertEquals(FieldSource.CLOUD_LIVE, merged.shadePct?.source)
        assertEquals(0, merged.shadePct?.value)
        assertEquals(FieldSource.CLOUD_LIVE, merged.sentry?.source)
        assertEquals(2, merged.sentry?.value)
        assertEquals(FieldSource.CLOUD_LIVE, merged.drvBelt?.source)
        assertEquals(false, merged.drvBelt?.value)
        assertEquals(FieldSource.CLOUD_LIVE, merged.lightsMask?.source)
        assertEquals(2 or 4, merged.lightsMask?.value) // hiBeam (2) + drl (4)
        assertEquals(FieldSource.CLOUD_LIVE, merged.gear?.source)
        assertEquals("P", merged.gear?.value)

        // Placeholder curtainPos = "101" must NOT overwrite Car shadePct!
        val placeholderCloud = parsedCloud.copy(
            additionalVehicleStatus = parsedCloud.additionalVehicleStatus?.copy(
                climateStatus = parsedCloud.additionalVehicleStatus?.climateStatus?.copy(
                    curtainPos = "101",
                    curtainOpenStatus = "1",
                    sunroofPos = "101",
                ),
            ),
        )
        val mergedPlaceholder = TelemetryMerger.merge(car = oldCar, cloud = placeholderCloud, nowMs = nowMs)
        assertEquals(FieldSource.CAR_CACHED, mergedPlaceholder.shadePct?.source)
        assertEquals(100, mergedPlaceholder.shadePct?.value)

        // Fresh live Car ECARX still beats Cloud Sentry (preserving Standby/Alert/Alarm granularity)
        val liveCar = oldCar.copy(carTsSec = (nowMs - 10_000L) / 1000L, receivedAtMs = nowMs - 10_000L, transport = "bt", sentry = 3)
        val mergedLive = TelemetryMerger.merge(
            car = liveCar,
            cloud = parsedCloud,
            nowMs = nowMs,
            cloudControlState = mapOf("vstdModeState" to "1"),
            cloudControlStateTsMs = nowMs - 2_000L,
        )
        assertEquals(FieldSource.CAR_LIVE, mergedLive.sentry?.source)
        assertEquals(3, mergedLive.sentry?.value)
    }

    @Test
    fun doorLatchStatesAndChargePortStatesAndNewTelemetryCardsMergeCorrectly() {
        val nowMs = 1_765_010_000_000L
        val cloud = VehicleStatusBean(
            updateTime = nowMs - 10_000L,
            parkTimeMs = nowMs - 3_600_000L,
            basicVehicleStatus = BasicVehicleStatusVo(
                usageMode = "1",
                engineStatus = "engine-off",
                speed = 0,
            ),
            additionalVehicleStatus = AdditionalStatusVo(
                drivingSafetyStatus = DrivingSafetyStatusVo(
                    centralLockingStatus = "0",
                    doorOpenStatusDriver = "1",
                    doorLockStatusDriver = "0",
                    doorOpenStatusPassenger = "0",
                    doorLockStatusPassenger = "0",
                    doorOpenStatusDriverRear = "0",
                    doorLockStatusDriverRear = "1",
                    doorOpenStatusPassengerRear = "0",
                    doorLockStatusPassengerRear = "2",
                    engineHoodOpenStatus = "0",
                    trunkOpenStatus = "0",
                    trunkLockStatus = "1",
                    electricParkBrakeStatus = "1",
                    seatBeltStatusDriver = true,
                    seatBeltStatusPassenger = true,
                    seatBeltStatusDriverRear = false,
                    seatBeltStatusMidRear = false,
                    seatBeltStatusPassengerRear = true,
                    alarmStatus = "0",
                ),
                climateStatus = ClimateStatusVo(
                    interiorTemp = "23.0",
                    defrost = "1",
                    steerWhlHeatingSts = "1",
                    drvHeatSts = "2",
                    passVentDetail = "3",
                    airBlowerActive = true,
                    climateOverHeatProActive = false,
                ),
                pollutionStatus = PollutionStatusVo(
                    interiorPM25 = 14,
                    interiorPM25Level = 1,
                    relHumSts = 44,
                ),
                electricVehicleStatus = ElectricStatusVo(
                    stateOfCharge = "65",
                    distanceToEmptyOnBatteryOnly = "340",
                    distanceToEmptyOnBattery100Soc = "520",
                    averPowerConsumption = "17.2",
                    chargerState = "2",
                    statusOfChargerConnection = "1",
                    chargeLidAcStatus = "1",
                    chargeUAct = "400.0",
                    chargeIAct = "16.0",
                    acSettingCurrent = "16",
                    timeToFullyCharged = 110,
                    hvBatteryPreHeatingActive = true,
                ),
                maintenanceStatus = MaintenanceStatusVo(
                    odometer = 14000,
                    tyreStatusDriver = "250.0",
                    tyreTempDriver = 28.0,
                    tyrePreWarningDriver = false,
                    tyreStatusPassenger = "200.0",
                    tyreTempPassenger = 30.0,
                    tyrePreWarningPassenger = true,
                    lowVoltageBattery = 11.8,
                    lowVoltageBatteryPct = 62.0,
                    distanceToService = 14500,
                    daysToService = 260,
                    brakeFluidLevelStatus = "3", // Not monitored -> should map to null
                    washerFluidLevelStatus = "1", // 1 = OK
                ),
                runningStatus = RunningStatusVo(
                    tripMeter1 = 528.5,
                    tripMeter2 = 18.8,
                    avgSpeed = 12,
                ),
            ),
        )
        val liveCar = sampleCar(
            tsSec = (nowMs - 120_000L) / 1000L,
            receivedAtMs = nowMs - 120_000L,
            transport = "park_snap",
        ).copy(pwrFlow = 0x24010115) // Regen

        val mLhd = TelemetryMerger.merge(car = liveCar, cloud = cloud, nowMs = nowMs, rightHandDrive = false)

        // 3-state doors + trunk
        assertEquals(DoorLatchState.OPEN, mLhd.doorDriverState?.value)
        assertEquals(DoorLatchState.CLOSED_UNLOCKED, mLhd.doorPassengerState?.value)
        assertEquals(DoorLatchState.CLOSED_LOCKED, mLhd.doorRearLeftState?.value)
        assertEquals(DoorLatchState.CLOSED_LOCKED, mLhd.doorRearRightState?.value)
        assertEquals(DoorLatchState.CLOSED_LOCKED, mLhd.trunkState?.value)

        // 4-state charge port & charging session + trip meters & avg speed
        assertEquals(ChargePortState.CHARGING, mLhd.chargePortState?.value)
        assertEquals(ChargingStatusKind.CHARGING, mLhd.chargingState?.value)
        assertEquals(3, mLhd.chargePhases)
        assertFalse(mLhd.chargeIsDc)
        assertEquals(16, mLhd.acCurrentLimitA?.value)
        assertEquals("1h 50m", mLhd.timeToFullLabel?.value)
        assertEquals(520, mLhd.range100SocKm?.value)
        assertEquals(17.2, mLhd.avgConsumption!!.value, 0.01)
        assertEquals(true, mLhd.hvBattPreheat?.value)
        assertEquals(0x24010115, mLhd.pwrFlow?.value)
        assertEquals(528.5, mLhd.tripMeter1Km!!.value, 0.01)
        assertEquals(18.8, mLhd.tripMeter2Km!!.value, 0.01)
        assertEquals(12, mLhd.avgSpeedKmh?.value)

        // Security extras
        assertEquals(true, mLhd.parkBrakeEngaged?.value)
        assertEquals("PARKED", mLhd.usageMode?.value)
        assertEquals(nowMs - 3_600_000L, mLhd.parkedSinceMs?.value)
        assertNull("normal alarmStatus=0 stays null so no alarm chip is shown", mLhd.alarmTriggered)
        val cloudAlarm = cloud.copy(
            additionalVehicleStatus = cloud.additionalVehicleStatus?.copy(
                drivingSafetyStatus = cloud.additionalVehicleStatus?.drivingSafetyStatus?.copy(alarmStatus = "1"),
            ),
        )
        assertEquals(true, TelemetryMerger.merge(car = liveCar, cloud = cloudAlarm, nowMs = nowMs).alarmTriggered?.value)

        // Climate & Air Quality
        assertEquals(true, mLhd.defrostOn?.value)
        assertEquals(true, mLhd.steerHeatOn?.value)
        assertEquals(2, mLhd.seatDriverComfort?.value?.heatLevel)
        assertEquals(3, mLhd.seatPassengerComfort?.value?.ventLevel)
        assertEquals(14, mLhd.pm25?.value)
        assertEquals(1, mLhd.pm25Level?.value)
        assertEquals(44, mLhd.humidityPct?.value)
        assertEquals(true, mLhd.airBlowerActive?.value)
        assertEquals(false, mLhd.overheatProtActive?.value)

        // Tires & Vehicle Health (LHD vs RHD swap + brake fluid "3" hidden + washer fluid wired)
        assertTrue(mLhd.hasTiresHealthCard)
        assertEquals(250.0, mLhd.tireFL!!.value.pressureKpa!!, 0.01)
        assertEquals(200.0, mLhd.tireFR!!.value.pressureKpa!!, 0.01)
        assertTrue(mLhd.tireFR!!.value.pressureWarn)
        assertEquals(11.8, mLhd.aux12vVolts!!.value, 0.01)
        assertEquals(62, mLhd.aux12vPct?.value)
        assertEquals(14500, mLhd.serviceKm?.value)
        assertEquals(260, mLhd.serviceDays?.value)
        assertNull("brakeFluidLevelStatus=3 must not show a bogus chip", mLhd.brakeFluidOk)
        assertEquals(true, mLhd.washerFluidOk?.value)

        // Washer fluid "0" and "2" map to Low (false); zero trip/avgSpeed stay hidden (null)
        val cloudLowWasher = cloud.copy(
            additionalVehicleStatus = cloud.additionalVehicleStatus?.copy(
                maintenanceStatus = cloud.additionalVehicleStatus?.maintenanceStatus?.copy(washerFluidLevelStatus = "2"),
                runningStatus = RunningStatusVo(tripMeter1 = 0.0, tripMeter2 = 0.0, avgSpeed = 0),
            ),
        )
        val mLow = TelemetryMerger.merge(car = liveCar, cloud = cloudLowWasher, nowMs = nowMs)
        assertEquals(false, mLow.washerFluidOk?.value)
        assertNull(mLow.tripMeter1Km)
        assertNull(mLow.tripMeter2Km)
        assertNull(mLow.avgSpeedKmh)

        val mRhd = TelemetryMerger.merge(car = liveCar, cloud = cloud, nowMs = nowMs, rightHandDrive = true)
        assertEquals(200.0, mRhd.tireFL!!.value.pressureKpa!!, 0.01)
        assertEquals(250.0, mRhd.tireFR!!.value.pressureKpa!!, 0.01)

        // All 5 seatbelts
        assertEquals(true, mLhd.drvBelt?.value)
        assertEquals(true, mLhd.pasBelt?.value)
        assertEquals(false, mLhd.rlBelt?.value)
        assertEquals(false, mLhd.rcBelt?.value)
        assertEquals(true, mLhd.rrBelt?.value)
    }

    @Test
    fun deepSleepAndTrustedZoneParkReconcileHeadUnitStatus() {
        val nowMs = 1_765_000_000_000L
        val parkSnap = sampleCar(
            tsSec = (nowMs - 300_000L) / 1000L,
            receivedAtMs = nowMs - 300_000L,
            transport = "park_snap",
        ).copy(
            screenOn = false,
            recording = true,
            btBridge = "listening",
            sentry = 0,
        )

        // 1) Cloud reports Deep Sleep + Sentry OFF -> Dashcam=Idle (false), BT=stopped, Screen=Dark (Cloud)
        val cloudDeepSleep = VehicleStatusBean(
            updateTime = nowMs - 10_000L,
            basicVehicleStatus = BasicVehicleStatusVo(
                engineStatus = "engine-off",
                usageMode = "0", // DEEP_SLEEP
            ),
            additionalVehicleStatus = AdditionalStatusVo(
                drivingSafetyStatus = DrivingSafetyStatusVo(centralLockingStatus = "1"),
            ),
        )
        val mSleep = TelemetryMerger.merge(
            car = parkSnap,
            cloud = cloudDeepSleep,
            cloudControlState = mapOf("vstdModeState" to "0"),
            cloudControlStateTsMs = nowMs - 10_000L,
            nowMs = nowMs,
        )
        assertEquals(false, mSleep.recording?.value)
        assertEquals(FieldSource.CLOUD_LIVE, mSleep.recording?.source)
        assertEquals("stopped", mSleep.btBridge?.value)
        assertEquals(FieldSource.CLOUD_LIVE, mSleep.btBridge?.source)
        assertEquals(false, mSleep.screenOn?.value)

        // 2) Sentry ARMED (public parking) -> Dashcam stays Recording!
        val mSentryOn = TelemetryMerger.merge(
            car = parkSnap.copy(sentry = 2),
            cloud = cloudDeepSleep.copy(
                basicVehicleStatus = cloudDeepSleep.basicVehicleStatus?.copy(usageMode = "1"),
            ),
            cloudControlState = mapOf("vstdModeState" to "1"),
            cloudControlStateTsMs = nowMs - 10_000L,
            nowMs = nowMs,
        )
        assertEquals(true, mSentryOn.recording?.value)
        assertEquals("listening", mSentryOn.btBridge?.value)
    }

    @Test
    fun parkedEmptyDriverSeatReconcilesGlitchedDriverBeltToUnfastened() {
        val nowMs = 1_750_000_000_000L
        val parkSnap = sampleCar(
            tsSec = (nowMs - 45 * 60_000L) / 1000L,
            receivedAtMs = nowMs - 45 * 60_000L,
            transport = "park_snap",
        ).copy(
            seatsMask = 0, // Driver seat Empty
            drvBelt = true, // ECARX BELT_DRIVER sleep/wake glitch
            locked = true,
            screenOn = false,
            sentry = 0,
        )
        val cloudParked = VehicleStatusBean(
            updateTime = nowMs - 10_000L,
            basicVehicleStatus = BasicVehicleStatusVo(usageMode = "0", engineStatus = "engine_off"),
            additionalVehicleStatus = AdditionalStatusVo(
                drivingSafetyStatus = DrivingSafetyStatusVo(centralLockingStatus = "1"), // seatBeltStatusDriver = null
            ),
        )
        val mergedParked = TelemetryMerger.merge(car = parkSnap, cloud = cloudParked, nowMs = nowMs)
        assertEquals(false, mergedParked.drvBelt?.value)

        // While live & driving with driver seat occupied, drvBelt=true stays Fastened!
        val liveDriving = sampleCar(
            tsSec = (nowMs - 5_000L) / 1000L,
            receivedAtMs = nowMs - 5_000L,
            transport = "bt",
        ).copy(
            seatsMask = 1, // Driver seat Occupied
            drvBelt = true,
            gear = "D",
        )
        val mergedLive = TelemetryMerger.merge(car = liveDriving, cloud = cloudParked, nowMs = nowMs)
        assertEquals(true, mergedLive.drvBelt?.value)
    }

    @Test
    fun parkSnapMirrorsOpenReconcilesToFoldedWhenLocked() {
        val nowMs = 1_750_000_000_000L
        val parkSnap = sampleCar(
            tsSec = (nowMs - 10 * 60_000L) / 1000L,
            receivedAtMs = nowMs - 10 * 60_000L,
            transport = "park_snap",
        ).copy(
            mirrorFold = 1, // 1 = open/unfolded; captured at screen-off before walk-away lock folded mirrors
            locked = false,
            screenOn = false,
        )
        val cloudLocked = VehicleStatusBean(
            updateTime = nowMs - 60_000L,
            basicVehicleStatus = BasicVehicleStatusVo(usageMode = "0", engineStatus = "engine_off"),
            additionalVehicleStatus = AdditionalStatusVo(
                drivingSafetyStatus = DrivingSafetyStatusVo(centralLockingStatus = "1"),
            ),
        )
        val mergedLocked = TelemetryMerger.merge(car = parkSnap, cloud = cloudLocked, nowMs = nowMs)
        assertEquals(true, mergedLocked.locked?.value)
        assertEquals(true, mergedLocked.mirrorsFolded?.value)
        assertEquals(FieldSource.CLOUD_LIVE, mergedLocked.mirrorsFolded?.source)

        // When Cloud confirms unlocked, mirrors stay Open (false)
        val cloudUnlocked = cloudLocked.copy(
            additionalVehicleStatus = AdditionalStatusVo(
                drivingSafetyStatus = DrivingSafetyStatusVo(centralLockingStatus = "0"),
            ),
        )
        val mergedUnlocked = TelemetryMerger.merge(car = parkSnap, cloud = cloudUnlocked, nowMs = nowMs)
        assertEquals(false, mergedUnlocked.locked?.value)
        assertEquals(false, mergedUnlocked.mirrorsFolded?.value)
        assertEquals(FieldSource.CAR_CACHED, mergedUnlocked.mirrorsFolded?.source)

        // When car is live (sitting/driving inside with doors locked), mirrors Open stays Open!
        val liveCar = sampleCar(
            tsSec = (nowMs - 5_000L) / 1000L,
            receivedAtMs = nowMs - 5_000L,
            transport = "bt",
        ).copy(
            mirrorFold = 1,
            locked = true,
            gear = "D",
        )
        val mergedLive = TelemetryMerger.merge(car = liveCar, cloud = cloudLocked, nowMs = nowMs)
        assertTrue(mergedLive.carIsLive)
        assertEquals(false, mergedLive.mirrorsFolded?.value)
        assertEquals(FieldSource.CAR_LIVE, mergedLive.mirrorsFolded?.source)
    }
}
