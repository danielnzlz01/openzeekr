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

        return when {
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
                val tomorrowDate = todayDate.plusDays(1)
                val tomorrow = computeDay(tomorrowDate, zone, latDeg, lonDeg, sunriseOffsetMin, sunsetOffsetMin)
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

        val latRad = latDeg.toRad()
        val cosHa = (cos(ZENITH_DEG.toRad()) / (cos(latRad) * cos(declRad))) - tan(latRad) * tan(declRad)
        if (cosHa.isNaN() || cosHa > 1.0 || cosHa < -1.0) {
            return fallbackDay(date, zone, sunriseOffsetMin, sunsetOffsetMin)
        }
        val haDeg = acos(cosHa).toDeg()

        val tzHours = localNoon.offset.totalSeconds / 3_600.0
        val solarNoonMin = 720.0 - 4.0 * lonDeg - eqTimeMin + 60.0 * tzHours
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
        return SolarWindow(date = date, sunrise = rise, sunset = set, fallbackUsed = true)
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
