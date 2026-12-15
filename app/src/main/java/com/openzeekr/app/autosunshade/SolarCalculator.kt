package com.openzeekr.app.autosunshade

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.tan

/**
 * Pure offline NOAA astronomical sunrise / sunset calculator (zero network or Play Services
 * dependency). Computes local sunrise (close sunshade) and sunset (open sunshade) times for any
 * WGS-84 coordinate and date, accurately handling western-hemisphere timezones and DST shifts.
 */
object SolarCalculator {

    enum class SunshadeAction {
        /** Sunset -> Sunrise: open the panoramic sunshade. */
        OPEN,
        /** Sunrise -> Sunset: close the panoramic sunshade. */
        CLOSE,
    }

    data class SolarWindow(
        val date: LocalDate,
        val sunrise: ZonedDateTime,
        val sunset: ZonedDateTime,
        val fallbackUsed: Boolean = false,
    )

    data class NextSolarEvent(
        val action: SunshadeAction,
        val triggerAt: ZonedDateTime,
        val periodKey: String,
    )

    data class SolarState(
        val today: SolarWindow,
        val desiredAction: SunshadeAction,
        val currentPeriodKey: String,
        val nextEvent: NextSolarEvent,
    )

    data class SunPosition(
        val elevationDeg: Double,
        val isMorning: Boolean,
        val fallbackUsed: Boolean = false,
    )

    const val MIN_ELEV_DEG = 0
    const val MAX_ELEV_DEG = 35
    const val DEFAULT_AM_CLOSE_ELEV_DEG = 12
    const val DEFAULT_PM_OPEN_ELEV_DEG = 22

    /**
     * Evaluate today's sunrise/sunset window, the currently desired sunshade state (`OPEN` at
     * night, `CLOSE` during daylight), the active period key, and the next scheduled transition.
     */
    fun evaluate(
        now: ZonedDateTime,
        latDeg: Double,
        lonDeg: Double,
        sunriseOffsetMin: Int = 0,
        sunsetOffsetMin: Int = 0,
    ): SolarState {
        val zone = now.zone
        val todayDate = now.toLocalDate()
        val today = computeDay(todayDate, zone, latDeg, lonDeg, sunriseOffsetMin, sunsetOffsetMin)
        val tomorrowDate = todayDate.plusDays(1)
        val tomorrow = computeDay(tomorrowDate, zone, latDeg, lonDeg, sunriseOffsetMin, sunsetOffsetMin)
        return buildState(now, todayDate, today, tomorrowDate, tomorrow)
    }

    /**
     * Evaluate today's morning-close and afternoon-open window directly from solar elevation angles
     * (`0..35°` above horizon) at any GPS location on Earth.
     */
    fun evaluateByElevation(
        now: ZonedDateTime,
        latDeg: Double,
        lonDeg: Double,
        amCloseElevDeg: Int = DEFAULT_AM_CLOSE_ELEV_DEG,
        pmOpenElevDeg: Int = DEFAULT_PM_OPEN_ELEV_DEG,
    ): SolarState {
        val zone = now.zone
        val todayDate = now.toLocalDate()
        val today = computeDayByElevation(todayDate, zone, latDeg, lonDeg, amCloseElevDeg, pmOpenElevDeg)
        val tomorrowDate = todayDate.plusDays(1)
        val tomorrow = computeDayByElevation(tomorrowDate, zone, latDeg, lonDeg, amCloseElevDeg, pmOpenElevDeg)
        return buildState(now, todayDate, today, tomorrowDate, tomorrow)
    }

    private fun buildState(
        now: ZonedDateTime,
        todayDate: LocalDate,
        today: SolarWindow,
        tomorrowDate: LocalDate,
        tomorrow: SolarWindow,
    ): SolarState = when {
        now.isBefore(today.sunrise) -> {
            val yesterday = todayDate.minusDays(1)
            SolarState(
                today = today,
                desiredAction = SunshadeAction.OPEN,
                currentPeriodKey = periodKey(yesterday, SunshadeAction.OPEN),
                nextEvent = NextSolarEvent(
                    action = SunshadeAction.CLOSE,
                    triggerAt = today.sunrise,
                    periodKey = periodKey(todayDate, SunshadeAction.CLOSE),
                ),
            )
        }
        now.isBefore(today.sunset) -> {
            SolarState(
                today = today,
                desiredAction = SunshadeAction.CLOSE,
                currentPeriodKey = periodKey(todayDate, SunshadeAction.CLOSE),
                nextEvent = NextSolarEvent(
                    action = SunshadeAction.OPEN,
                    triggerAt = today.sunset,
                    periodKey = periodKey(todayDate, SunshadeAction.OPEN),
                ),
            )
        }
        else -> {
            SolarState(
                today = today,
                desiredAction = SunshadeAction.OPEN,
                currentPeriodKey = periodKey(todayDate, SunshadeAction.OPEN),
                nextEvent = NextSolarEvent(
                    action = SunshadeAction.CLOSE,
                    triggerAt = tomorrow.sunrise,
                    periodKey = periodKey(tomorrowDate, SunshadeAction.CLOSE),
                ),
            )
        }
    }

    /** Compute instantaneous NOAA solar elevation angle and rising/descending phase at [now]. */
    fun currentSunPosition(
        now: ZonedDateTime,
        latDeg: Double,
        lonDeg: Double,
    ): SunPosition {
        if (!isValidCoordinate(latDeg, lonDeg)) {
            return SunPosition(elevationDeg = Double.NaN, isMorning = now.hour < 12, fallbackUsed = true)
        }
        val jd = now.toEpochSecond() / 86_400.0 + 2_440_587.5
        val ephem = computeNoaaEphemeris(jd)
        val tzHours = now.offset.totalSeconds / 3_600.0
        val localMin = now.hour * 60.0 + now.minute + now.second / 60.0
        val tstRaw = localMin + ephem.eqTimeMin + 4.0 * lonDeg - 60.0 * tzHours
        val tst = ((tstRaw % 1440.0) + 1440.0) % 1440.0
        val haDeg = tst / 4.0 - 180.0
        val latRad = latDeg.toRad()
        val sinElev = sin(latRad) * sin(ephem.declRad) +
            cos(latRad) * cos(ephem.declRad) * cos(haDeg.toRad())
        val elevDeg = asin(sinElev.coerceIn(-1.0, 1.0)).toDeg()
        return SunPosition(elevationDeg = elevDeg, isMorning = haDeg < 0.0, fallbackUsed = false)
    }

    /** Compute local sunrise and sunset for [date] using NOAA's Julian-century equations. */
    fun computeDay(
        date: LocalDate,
        zone: ZoneId,
        latDeg: Double,
        lonDeg: Double,
        sunriseOffsetMin: Int = 0,
        sunsetOffsetMin: Int = 0,
    ): SolarWindow {
        if (!isValidCoordinate(latDeg, lonDeg)) {
            return fallbackDay(date, zone, sunriseOffsetMin, sunsetOffsetMin)
        }

        val localNoon = ZonedDateTime.of(date, LocalTime.NOON, zone)
        val jd = localNoon.toEpochSecond() / 86_400.0 + 2_440_587.5
        val ephem = computeNoaaEphemeris(jd)

        val latRad = latDeg.toRad()
        val cosHa = (cos(ZENITH_DEG.toRad()) / (cos(latRad) * cos(ephem.declRad))) - tan(latRad) * tan(ephem.declRad)
        if (cosHa.isNaN() || cosHa > 1.0 || cosHa < -1.0) {
            return fallbackDay(date, zone, sunriseOffsetMin, sunsetOffsetMin)
        }
        val haDeg = acos(cosHa).toDeg()

        val tzHours = localNoon.offset.totalSeconds / 3_600.0
        val solarNoonMin = 720.0 - 4.0 * lonDeg - ephem.eqTimeMin + 60.0 * tzHours
        val sunriseMin = solarNoonMin - 4.0 * haDeg + sunriseOffsetMin
        val sunsetMin = solarNoonMin + 4.0 * haDeg + sunsetOffsetMin

        // Anchor to localNoon (same offset used in tzHours) so DST spring-forward/fall-back days stay exact.
        var sunrise = localNoon.plusSeconds(((sunriseMin - 720.0) * 60.0).roundToLong())
        var sunset = localNoon.plusSeconds(((sunsetMin - 720.0) * 60.0).roundToLong())
        // Guard against extreme negative/positive offsets inverting sunrise and sunset.
        if (!sunset.isAfter(sunrise)) {
            val dayStart = date.atStartOfDay(zone)
            sunrise = dayStart.plusHours(7)
            sunset = dayStart.plusHours(19)
            return SolarWindow(date = date, sunrise = sunrise, sunset = sunset, fallbackUsed = true)
        }
        return SolarWindow(date = date, sunrise = sunrise, sunset = sunset, fallbackUsed = false)
    }

    /**
     * Computes exact local morning-close and afternoon-open timestamps for the given solar
     * elevation angles (`0..35°` above horizon) at any GPS coordinate worldwide.
     */
    fun computeDayByElevation(
        date: LocalDate,
        zone: ZoneId,
        latDeg: Double,
        lonDeg: Double,
        amCloseElevDeg: Int = DEFAULT_AM_CLOSE_ELEV_DEG,
        pmOpenElevDeg: Int = DEFAULT_PM_OPEN_ELEV_DEG,
    ): SolarWindow {
        val amElev = amCloseElevDeg.coerceIn(MIN_ELEV_DEG, MAX_ELEV_DEG)
        val pmElev = pmOpenElevDeg.coerceIn(MIN_ELEV_DEG, MAX_ELEV_DEG)
        if (!isValidCoordinate(latDeg, lonDeg)) {
            return fallbackDay(date, zone, amElev * 4, -pmElev * 4)
        }

        val localNoon = ZonedDateTime.of(date, LocalTime.NOON, zone)
        val jd = localNoon.toEpochSecond() / 86_400.0 + 2_440_587.5
        val ephem = computeNoaaEphemeris(jd)
        val tzHours = localNoon.offset.totalSeconds / 3_600.0
        val solarNoonMin = 720.0 - 4.0 * lonDeg - ephem.eqTimeMin + 60.0 * tzHours
        val latRad = latDeg.toRad()

        val amMin = solveElevationMinute(solarNoonMin, latRad, ephem.declRad, amElev, isMorning = true)
        val pmMin = solveElevationMinute(solarNoonMin, latRad, ephem.declRad, pmElev, isMorning = false)

        val rise = localNoon.plusSeconds(((amMin - 720.0) * 60.0).roundToLong())
        val set = localNoon.plusSeconds(((pmMin - 720.0) * 60.0).roundToLong())
        if (set.isBefore(rise)) {
            val mid = localNoon.plusSeconds((((amMin + pmMin) / 2.0 - 720.0) * 60.0).roundToLong())
            return SolarWindow(date = date, sunrise = mid, sunset = mid, fallbackUsed = false)
        }
        return SolarWindow(date = date, sunrise = rise, sunset = set, fallbackUsed = false)
    }

    private fun solveElevationMinute(
        solarNoonMin: Double,
        latRad: Double,
        declRad: Double,
        elevDeg: Int,
        isMorning: Boolean,
    ): Double {
        val zenithDeg = if (elevDeg <= 0) ZENITH_DEG else (90.0 - elevDeg)
        val cosHa = (cos(zenithDeg.toRad()) / (cos(latRad) * cos(declRad))) - tan(latRad) * tan(declRad)
        if (cosHa.isNaN() || cosHa > 1.0) {
            // High-latitude winter: sun never rises to elevDeg -> zero daytime closed window
            return solarNoonMin
        }
        if (cosHa < -1.0) {
            // High-latitude summer midnight sun: stays above elevDeg all 24h
            return if (isMorning) solarNoonMin - 720.0 else solarNoonMin + 720.0
        }
        val haDeg = acos(cosHa).toDeg()
        return if (isMorning) solarNoonMin - 4.0 * haDeg else solarNoonMin + 4.0 * haDeg
    }

    private data class NoaaEphemeris(val declRad: Double, val eqTimeMin: Double)

    private fun computeNoaaEphemeris(jd: Double): NoaaEphemeris {
        val jc = (jd - 2_451_545.0) / 36_525.0
        val geomMeanLongDeg = normalize360(280.46646 + jc * (36_000.76983 + 0.0003032 * jc))
        val geomMeanAnomDeg = 357.52911 + jc * (35_999.05029 - 0.0001537 * jc)
        val eccent = 0.016708634 - jc * (0.000042037 + 0.0000001267 * jc)

        val anomRad = geomMeanAnomDeg.toRad()
        val sunEqCenter = sin(anomRad) * (1.914602 - jc * (0.004817 + 0.000014 * jc)) +
            sin(2.0 * anomRad) * (0.019993 - 0.000101 * jc) +
            sin(3.0 * anomRad) * 0.000289

        val sunTrueLongDeg = geomMeanLongDeg + sunEqCenter
        val omegaRad = (125.04 - 1_934.136 * jc).toRad()
        val sunAppLongDeg = sunTrueLongDeg - 0.00569 - 0.00478 * sin(omegaRad)

        val meanObliqDeg = 23.0 + (26.0 + (21.448 - jc * (46.815 + jc * (0.00059 - jc * 0.001813))) / 60.0) / 60.0
        val obliqCorrDeg = meanObliqDeg + 0.00256 * cos(omegaRad)

        val sinDecl = sin(obliqCorrDeg.toRad()) * sin(sunAppLongDeg.toRad())
        val declRad = asin(sinDecl.coerceIn(-1.0, 1.0))

        val tanHalfObliq = tan((obliqCorrDeg / 2.0).toRad())
        val y = tanHalfObliq * tanHalfObliq
        val l0Rad = geomMeanLongDeg.toRad()
        val eqTimeMin = 4.0 * (
            y * sin(2.0 * l0Rad) -
                2.0 * eccent * sin(anomRad) +
                4.0 * eccent * y * sin(anomRad) * cos(2.0 * l0Rad) -
                0.5 * y * y * sin(4.0 * l0Rad) -
                1.25 * eccent * eccent * sin(2.0 * anomRad)
            ).toDeg()
        return NoaaEphemeris(declRad = declRad, eqTimeMin = eqTimeMin)
    }

    fun periodKey(date: LocalDate, action: SunshadeAction): String =
        "${date}:${if (action == SunshadeAction.CLOSE) "SUNRISE" else "SUNSET"}"

    internal fun isValidCoordinate(lat: Double, lon: Double): Boolean =
        !lat.isNaN() && !lon.isNaN() &&
            !lat.isInfinite() && !lon.isInfinite() &&
            lat in -89.9..89.9 && lon in -180.0..180.0 &&
            (lat != 0.0 || lon != 0.0)

    private fun fallbackDay(
        date: LocalDate,
        zone: ZoneId,
        sunriseOffsetMin: Int,
        sunsetOffsetMin: Int,
    ): SolarWindow {
        val base = date.atStartOfDay(zone)
        val rise = base.plusHours(7).plusMinutes(sunriseOffsetMin.toLong())
        val set = base.plusHours(19).plusMinutes(sunsetOffsetMin.toLong())
        return SolarWindow(date = date, sunrise = rise, sunset = if (set.isBefore(rise)) rise else set, fallbackUsed = true)
    }

    private fun normalize360(deg: Double): Double {
        val m = deg % 360.0
        return if (m < 0.0) m + 360.0 else m
    }

    private fun Double.toRad(): Double = this * PI / 180.0
    private fun Double.toDeg(): Double = this * 180.0 / PI

    /** Official sunrise/sunset zenith (90 deg 50 min: solar radius + atmospheric refraction). */
    private const val ZENITH_DEG = 90.833
}
