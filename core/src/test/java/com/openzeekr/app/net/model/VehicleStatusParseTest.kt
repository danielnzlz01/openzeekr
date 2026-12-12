package com.openzeekr.app.net.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleStatusParseTest {

    private fun parse(json: String): VehicleStatusBean =
        VehicleStatus.parse(Json.parseToJsonElement(json).jsonObject)

    @Test
    fun parsesNewSafetyClimateElectricMaintenanceAndPollutionFields() {
        val raw = """
            {
              "updateTime": "1765000000",
              "parkTime": { "status": "1764990000" },
              "basicVehicleStatus": {
                "usageMode": "1",
                "engineStatus": "engine-off",
                "speed": "0"
              },
              "additionalVehicleStatus": {
                "drivingSafetyStatus": {
                  "centralLockingStatus": "1",
                  "doorOpenStatusDriver": "0",
                  "doorLockStatusDriver": "1",
                  "doorOpenStatusPassenger": "0",
                  "doorLockStatusPassenger": "0",
                  "trunkOpenStatus": "0",
                  "trunkLockStatus": "1",
                  "electricParkBrakeStatus": "1",
                  "seatBeltStatusDriver": "true",
                  "seatBeltStatusPassenger": "false",
                  "seatBeltStatusDriverRear": "true",
                  "seatBeltStatusMidRear": "false",
                  "seatBeltStatusPassengerRear": "true",
                  "vehicleAlarm": { "alrmSt": "1" },
                  "srsCrashStatus": "0"
                },
                "climateStatus": {
                  "interiorTemp": "23.5",
                  "exteriorTemp": "19.0",
                  "defrost": "1",
                  "steerWhlHeatingSts": "1",
                  "drvHeatSts": "2",
                  "passVentDetail": "3",
                  "airBlowerActive": true,
                  "climateOverHeatProActive": true
                },
                "pollutionStatus": {
                  "interiorPM25": "18",
                  "interiorPM25Level": "1",
                  "relHumSts": "46"
                },
                "electricVehicleStatus": {
                  "stateOfCharge": "74",
                  "distanceToEmptyOnBatteryOnly": "380",
                  "distanceToEmptyOnBattery100Soc": "515",
                  "averPowerConsumption": "16.8",
                  "chargerState": "2",
                  "bookChargeSts": "0",
                  "chargeUAct": "400.0",
                  "chargeIAct": "16.0",
                  "acSettingCurrent": "16",
                  "timeToFullyCharged": "95",
                  "statusOfChargerConnection": "1",
                  "hvBatteryPreHeatingActive": true
                },
                "maintenanceStatus": {
                  "odometer": "15420",
                  "tyreStatusDriver": "252.0",
                  "tyreTempDriver": "29.0",
                  "tyrePreWarningDriver": "0",
                  "tyreTempWarningDriver": "0",
                  "tyreStatusPassenger": "205.0",
                  "tyreTempPassenger": "31.0",
                  "tyrePreWarningPassenger": "1",
                  "tyreTempWarningPassenger": "0",
                  "mainBatteryStatus": { "voltage": "12.64", "chargeLevel": "92" },
                  "distanceToService": "14200",
                  "daysToService": "275",
                  "brakeFluidLevelStatus": "0",
                  "washerFluidLevelStatus": "1"
                },
                "runningStatus": {
                  "loBeam": "1",
                  "tripMeter1": "528.5",
                  "tripMeter2": "18.8",
                  "avgSpeed": "12"
                }
              }
            }
        """.trimIndent()

        val status = parse(raw)
        assertEquals(1_764_990_000_000L, status.parkTimeMs)
        val add = status.additionalVehicleStatus!!

        val safety = add.drivingSafetyStatus!!
        assertEquals("1", safety.doorLockStatusDriver)
        assertEquals("0", safety.doorLockStatusPassenger)
        assertEquals("1", safety.trunkLockStatus)
        assertEquals(true, safety.seatBeltStatusDriver)
        assertEquals(false, safety.seatBeltStatusPassenger)
        assertEquals(true, safety.seatBeltStatusDriverRear)
        assertEquals(false, safety.seatBeltStatusMidRear)
        assertEquals(true, safety.seatBeltStatusPassengerRear)
        assertEquals("1", safety.alarmStatus)

        val climate = add.climateStatus!!
        assertTrue(climate.defrostOn)
        assertEquals("1", climate.steerWhlHeatingSts)
        assertEquals(true, climate.airBlowerActive)
        assertEquals(true, climate.climateOverHeatProActive)

        val poll = add.pollutionStatus!!
        assertEquals(18, poll.interiorPM25)
        assertEquals(1, poll.interiorPM25Level)
        assertEquals(46, poll.relHumSts)

        val elec = add.electricVehicleStatus!!
        assertEquals("515", elec.distanceToEmptyOnBattery100Soc)
        assertEquals("1h 35m", elec.timeToFullLabel)
        assertFalse(elec.isDcCharging)
        assertEquals(true, elec.hvBatteryPreHeatingActive)

        val maint = add.maintenanceStatus!!
        assertEquals("252.0", maint.tyreStatusDriver)
        assertEquals(29.0, maint.tyreTempDriver!!, 0.01)
        assertEquals(false, maint.tyrePreWarningDriver)
        assertEquals(true, maint.tyrePreWarningPassenger)
        assertEquals(12.64, maint.lowVoltageBattery!!, 0.01)
        assertEquals(92.0, maint.lowVoltageBatteryPct!!, 0.01)
        assertEquals(14200, maint.distanceToService)
        assertEquals(275, maint.daysToService)
        assertEquals("0", maint.brakeFluidLevelStatus)
        assertEquals("1", maint.washerFluidLevelStatus)

        val running = add.runningStatus!!
        assertEquals(true, running.loBeam)
        assertEquals(528.5, running.tripMeter1!!, 0.01)
        assertEquals(18.8, running.tripMeter2!!, 0.01)
        assertEquals(12, running.avgSpeed)
    }

    @Test
    fun timeToFull2047SentinelReturnsNull() {
        val raw = """
            {"additionalVehicleStatus":{"electricVehicleStatus":{"chargerState":"2","timeToFullyCharged":"2047"}}}
        """.trimIndent()
        val elec = parse(raw).additionalVehicleStatus!!.electricVehicleStatus!!
        assertNull(elec.timeToFullLabel)
    }

    @Test
    fun dcPileFlagsIsDcChargingTrue() {
        val raw = """
            {"additionalVehicleStatus":{"electricVehicleStatus":{
              "chargerState":"2","dcChargePileIAct":"210.0","dcChargePileUAct":"450.0","timeToFullyCharged":"22"
            }}}
        """.trimIndent()
        val elec = parse(raw).additionalVehicleStatus!!.electricVehicleStatus!!
        assertTrue(elec.isDcCharging)
        assertNotNull(elec.chargePowerW)
        assertEquals("22m", elec.timeToFullLabel)
    }

    @Test
    fun rawFieldDiagCapturesEnumCodesAndExcludesPii() {
        val raw = """
            {
              "vin": "L6T799999SECRET123",
              "basicVehicleStatus": {
                "usageMode": "0",
                "engineStatus": "engine_off",
                "position": {"latitude": "19.3681", "longitude": "-99.1400"}
              },
              "additionalVehicleStatus": {
                "drivingSafetyStatus": {
                  "centralLockingStatus": "1",
                  "seatBeltStatusDriver": "2",
                  "seatBeltStatusPassenger": "3"
                },
                "maintenanceStatus": {
                  "brakeFluidLevelStatus": "3",
                  "washerFluidLevelStatus": "1",
                  "mainBatteryStatus": {"voltage": "13.4", "chargeLevel": "88"}
                },
                "pollutionStatus": {"interiorPM25": "14", "relHumSts": "42"}
              }
            }
        """.trimIndent()
        val obj = Json.parseToJsonElement(raw).jsonObject
        val diag = VehicleStatus.rawFieldDiag(obj)
        assertTrue(diag.contains("seatBeltStatusDriver=2"))
        assertTrue(diag.contains("seatBeltStatusPassenger=3"))
        assertTrue(diag.contains("brakeFluidLevelStatus=3"))
        assertTrue(diag.contains("washerFluidLevelStatus=1"))
        assertTrue(diag.contains("interiorPM25=14"))
        assertFalse("VIN must never appear in rawFieldDiag", diag.contains("SECRET123"))
        assertFalse("GPS lat must never appear in rawFieldDiag", diag.contains("19.3681"))
        assertFalse("GPS lon must never appear in rawFieldDiag", diag.contains("-99.1400"))
    }
}
