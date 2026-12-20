package com.openzeekr.app.btautosentry

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.openzeekr.app.config.GeoZone
import com.openzeekr.app.net.model.PositionVo
import com.openzeekr.app.net.model.VehicleStatusBean
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Trusted-Areas (exclusion zone) evaluator with ZERO Google Play Services dependency:
 *  1. Checks the vehicle's own cloud-reported GPS ([VehicleStatusBean.basicVehicleStatus.position])
 *     first when trusted and non-zero.
 *  2. Falls back to Android's native [LocationManager] (freshest recent last-known fix, then an
 *     active single fix via [LocationManagerCompat]).
 *  3. Fail-closed: if neither source produces a valid coordinate, returns [ZoneVerdict.LocationUnavailable]
 *     so Auto-Sentry aborts without arming rather than risking a false trigger at a trusted spot.
 */
object BtAutoSentryLocation {

    sealed interface ZoneVerdict {
        data class OutsideZones(val source: String) : ZoneVerdict
        data class InsideZone(val zoneName: String, val source: String) : ZoneVerdict
        data object LocationUnavailable : ZoneVerdict
    }

    suspend fun evaluateZones(
        context: Context,
        status: VehicleStatusBean?,
        zones: List<GeoZone>,
        allowPhoneFallback: Boolean = true,
    ): ZoneVerdict {
        if (zones.isEmpty()) return ZoneVerdict.OutsideZones(source = "no-zones-configured")
        val carFix = extractTrustedCarCoords(status?.basicVehicleStatus?.position)
        if (carFix != null) {
            return classifyPoint(carFix.first, carFix.second, zones, source = "vehicle-cloud-gps")
        }

        if (allowPhoneFallback) {
            val phoneFix = phoneLocation(context)
            if (phoneFix != null && isValidLatLng(phoneFix.latitude, phoneFix.longitude)) {
                return classifyPoint(phoneFix.latitude, phoneFix.longitude, zones, source = "phone-location-manager")
            }
        }

        val liveSnap = runCatching { com.openzeekr.app.carbridge.CarBridgeStore.get(context).currentLiveStatus() }.getOrNull()
        val nowMs = System.currentTimeMillis()
        if (liveSnap != null && liveSnap.lat != null && liveSnap.lon != null &&
            isValidLatLng(liveSnap.lat, liveSnap.lon) &&
            (nowMs - liveSnap.receivedAtMs) in 0L..MAX_CACHED_AGE_MS
        ) {
            return classifyPoint(liveSnap.lat, liveSnap.lon, zones, source = "vehicle-local-gps")
        }

        return ZoneVerdict.LocationUnavailable
    }

    /**
     * Covered-zone evaluator specifically for parked/sunrise Auto-Sunshade CLOSE guards.
     *
     * Unlike Auto-Sentry arming (which stays strict on trusted GPS), a car parked overnight inside
     * a covered home garage routinely reports `posCanBeTrusted == false` and lets local bridge GPS
     * age past 15 min. Precedence:
     *  1. Trusted vehicle cloud GPS (`vehicle-cloud-gps`)
     *  2. Last-known non-zero vehicle cloud GPS even if `posCanBeTrusted == false` (`vehicle-cloud-last-known`)
     *  3. Fresh CarBridge local GPS (`vehicle-local-gps`)
     *  4. Owner's phone GPS when [allowPhoneFallback] is true (`phone-location-manager`)
     *  5. Overnight CarBridge GPS up to 24h old (`vehicle-local-overnight`)
     */
    suspend fun evaluateCoveredCloseZones(
        context: Context,
        status: VehicleStatusBean?,
        zones: List<GeoZone>,
        allowPhoneFallback: Boolean,
        allowUntrustedParkedCarCoords: Boolean = true,
    ): ZoneVerdict {
        if (zones.isEmpty()) return ZoneVerdict.OutsideZones(source = "no-zones-configured")
        val nowMs = System.currentTimeMillis()
        val liveSnap = runCatching { com.openzeekr.app.carbridge.CarBridgeStore.get(context).currentLiveStatus() }.getOrNull()
        val liveAgeMs = liveSnap?.let { nowMs - it.receivedAtMs } ?: Long.MAX_VALUE
        val freshBridgeCoords = if (liveSnap != null && liveSnap.lat != null && liveSnap.lon != null &&
            isValidLatLng(liveSnap.lat, liveSnap.lon) && liveAgeMs in 0L..MAX_CACHED_AGE_MS
        ) {
            liveSnap.lat to liveSnap.lon
        } else {
            null
        }
        val overnightBridgeCoords = if (allowUntrustedParkedCarCoords &&
            liveSnap != null && liveSnap.lat != null && liveSnap.lon != null &&
            isValidLatLng(liveSnap.lat, liveSnap.lon) && liveAgeMs in 0L..OVERNIGHT_CAR_CACHE_MAX_AGE_MS
        ) {
            liveSnap.lat to liveSnap.lon
        } else {
            null
        }
        val phoneCoords = if (allowPhoneFallback) {
            phoneLocation(context)?.takeIf { isValidLatLng(it.latitude, it.longitude) }?.let { it.latitude to it.longitude }
        } else {
            null
        }
        return evaluateCoveredCloseZonePure(
            position = status?.basicVehicleStatus?.position,
            zones = zones,
            freshBridgeCoords = freshBridgeCoords,
            phoneCoords = phoneCoords,
            overnightBridgeCoords = overnightBridgeCoords,
            allowUntrustedParkedCarCoords = allowUntrustedParkedCarCoords,
        )
    }

    /** Pure, JVM-testable core of [evaluateCoveredCloseZones]. */
    internal fun evaluateCoveredCloseZonePure(
        position: PositionVo?,
        zones: List<GeoZone>,
        freshBridgeCoords: Pair<Double, Double>? = null,
        phoneCoords: Pair<Double, Double>? = null,
        overnightBridgeCoords: Pair<Double, Double>? = null,
        allowUntrustedParkedCarCoords: Boolean = true,
    ): ZoneVerdict {
        if (zones.isEmpty()) return ZoneVerdict.OutsideZones(source = "no-zones-configured")
        extractTrustedCarCoords(position)?.let { (lat, lng) ->
            return classifyPoint(lat, lng, zones, source = "vehicle-cloud-gps")
        }
        if (allowUntrustedParkedCarCoords) {
            extractAnyValidCarCoords(position)?.let { (lat, lng) ->
                return classifyPoint(lat, lng, zones, source = "vehicle-cloud-last-known")
            }
        }
        freshBridgeCoords?.takeIf { isValidLatLng(it.first, it.second) }?.let { (lat, lng) ->
            return classifyPoint(lat, lng, zones, source = "vehicle-local-gps")
        }
        phoneCoords?.takeIf { isValidLatLng(it.first, it.second) }?.let { (lat, lng) ->
            return classifyPoint(lat, lng, zones, source = "phone-location-manager")
        }
        if (allowUntrustedParkedCarCoords) {
            overnightBridgeCoords?.takeIf { isValidLatLng(it.first, it.second) }?.let { (lat, lng) ->
                return classifyPoint(lat, lng, zones, source = "vehicle-local-overnight")
            }
        }
        return ZoneVerdict.LocationUnavailable
    }

    /** Extract valid, trusted WGS-84 coordinates from the car's TSP status snapshot, or null. */
    internal fun extractTrustedCarCoords(pos: PositionVo?): Pair<Double, Double>? {
        if (pos == null) return null
        if (pos.posCanBeTrusted == false) return null
        val lat = pos.latitude ?: return null
        val lng = pos.longitude ?: return null
        if (!isValidLatLng(lat, lng)) return null
        return lat to lng
    }

    /** Extract valid non-zero WGS-84 coordinates even when indoor parking sets `posCanBeTrusted == false`. */
    internal fun extractAnyValidCarCoords(pos: PositionVo?): Pair<Double, Double>? {
        if (pos == null) return null
        val lat = pos.latitude ?: return null
        val lng = pos.longitude ?: return null
        if (!isValidLatLng(lat, lng)) return null
        return lat to lng
    }

    internal fun classifyPoint(
        lat: Double,
        lng: Double,
        zones: List<GeoZone>,
        source: String,
    ): ZoneVerdict {
        if (!isValidLatLng(lat, lng)) return ZoneVerdict.LocationUnavailable
        val hit = findEnclosingZone(lat, lng, zones)
        return if (hit != null) {
            ZoneVerdict.InsideZone(zoneName = hit.name.ifBlank { "Trusted area" }, source = source)
        } else {
            ZoneVerdict.OutsideZones(source = source)
        }
    }

    internal fun findEnclosingZone(lat: Double, lng: Double, zones: List<GeoZone>): GeoZone? =
        zones.firstOrNull { z ->
            z.radiusMeters > 0.0 && distanceMeters(lat, lng, z.lat, z.lng) <= z.radiusMeters
        }

    internal fun isValidLatLng(lat: Double, lng: Double): Boolean =
        !lat.isNaN() && !lng.isNaN() &&
            !lat.isInfinite() && !lng.isInfinite() &&
            lat in -90.0..90.0 && lng in -180.0..180.0 &&
            (lat != 0.0 || lng != 0.0)

    /**
     * Pure WGS-84 Haversine distance in metres. Using pure math instead of stubbed
     * `android.location.Location.distanceBetween` ensures identical behavior on device and in
     * offline JVM unit tests (`isReturnDefaultValues = true`).
     */
    internal fun distanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val r = 6_371_008.8
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2) * sin(dLng / 2)
        val c = 2 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
        return r * c
    }

    /** Synchronous lookup of the freshest valid cached phone GPS fix within [maxAgeMs]. */
    @SuppressLint("MissingPermission")
    fun lastKnownPhoneLocation(context: Context, maxAgeMs: Long = MAX_CACHED_AGE_MS): Location? {
        if (!hasLocationPermission(context)) return null
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }.distinct()
        val nowMs = System.currentTimeMillis()
        return providers.mapNotNull { p ->
            runCatching { lm.getLastKnownLocation(p) }.getOrNull()
        }.filter { loc ->
            isValidLatLng(loc.latitude, loc.longitude) &&
                (loc.time > 0L && (nowMs - loc.time) in 0L..maxAgeMs) &&
                (!loc.hasAccuracy() || loc.accuracy <= MAX_ACCEPTABLE_ACCURACY_M)
        }.maxByOrNull { it.time }
    }

    /**
     * Native Android [LocationManager] lookup (no Google Play Services). Tries a fresh cached fix
     * first; if none is recent enough, requests a live fix across enabled providers.
     */
    @SuppressLint("MissingPermission")
    suspend fun phoneLocation(context: Context): Location? {
        if (!hasLocationPermission(context)) {
            Logx.d("btsentry", "phoneLocation: ACCESS_FINE/COARSE_LOCATION not granted")
            return null
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val cached = lastKnownPhoneLocation(context, MAX_CACHED_AGE_MS)
        if (cached != null) return cached

        val activeProviders = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
        }.distinct().filter { p -> runCatching { lm.isProviderEnabled(p) }.getOrDefault(false) }

        for (provider in activeProviders) {
            val fresh = withTimeoutOrNull(PROVIDER_TIMEOUT_MS) {
                awaitProviderFix(context, lm, provider)
            }
            if (fresh != null && isValidLatLng(fresh.latitude, fresh.longitude)) return fresh
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private suspend fun awaitProviderFix(
        context: Context,
        lm: LocationManager,
        provider: String,
    ): Location? = suspendCancellableCoroutine { cont ->
        val signal = CancellationSignal()
        cont.invokeOnCancellation { runCatching { signal.cancel() } }
        runCatching {
            LocationManagerCompat.getCurrentLocation(
                lm,
                provider,
                signal,
                ContextCompat.getMainExecutor(context),
            ) { loc ->
                if (cont.isActive) cont.resume(loc)
            }
        }.onFailure {
            if (cont.isActive) cont.resume(null)
        }
    }

    private fun hasLocationPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private const val MAX_CACHED_AGE_MS = 900_000L // 15 minutes (matches car-side pre-garage cache)
    private const val OVERNIGHT_CAR_CACHE_MAX_AGE_MS = 24 * 3_600_000L // 24 hours for overnight covered garage parking
    private const val MAX_ACCEPTABLE_ACCURACY_M = 300f
    private const val PROVIDER_TIMEOUT_MS = 6_000L
}
