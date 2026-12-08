package io.aawireless.wirelessaamanipulator.hud;

import android.content.Context;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import io.aawireless.wirelessaamanipulator.hud.waze.PoliceAlert;
import io.aawireless.wirelessaamanipulator.hud.waze.WazePoller;

/**
 * Merges Waze reports + nearby fixed cameras into the marker set the compass draws,
 * refreshed a few times a second off the render thread. Also detects when a marker
 * first enters the radar (front half-circle, within range) and fires the warning sound.
 */
public final class HudState {

    private static final String TAG = "HudState";
    private static final double RADAR_RANGE_M = 5000;   // matches the compass display range
    private static final double CAMERA_SCAN_M = 8000;   // scan a bit beyond so cameras appear at the rim
    private static final int MAX_CAMERAS = 40;
    private static final long TICK_MS = 2000;

    private final Context ctx;
    private final WazePoller poller;
    private ScheduledExecutorService sched;

    private volatile List<HudMarker> markers = Collections.emptyList();
    private final Set<String> inRadar = new HashSet<>();

    public HudState(Context ctx, WazePoller poller) {
        this.ctx = ctx.getApplicationContext();
        this.poller = poller;
    }

    public List<HudMarker> getMarkers() { return markers; }

    /** Epoch millis of the last successful Waze fetch (0 = none yet). */
    /** Epoch millis of the last successful Waze fetch (0 = waiting; -1 = cameras-only, no Waze key). */
    public long getWazeLastSuccessMs() { return poller != null ? poller.getLastSuccessMs() : -1L; }
    /** True if the most recent Waze poll failed. */
    public boolean isWazeFailing() { return poller != null && poller.isFailing(); }

    public synchronized void start() {
        if (sched != null) return;
        sched = Executors.newSingleThreadScheduledExecutor();
        sched.scheduleWithFixedDelay(this::tick, 1, TICK_MS, TimeUnit.MILLISECONDS);
    }

    public synchronized void stop() {
        if (sched != null) { sched.shutdownNow(); sched = null; }
        markers = Collections.emptyList();
        inRadar.clear();
    }

    private void tick() {
        try {
            List<HudMarker> merged = new ArrayList<>();
            if (poller != null) {
                for (PoliceAlert a : poller.getLatestAlerts()) merged.add(HudMarker.fromWaze(a));
            }

            if (CarLocationStore.hasFix() && CameraStore.isLoaded()) {
                merged.addAll(CameraStore.nearby(CarLocationStore.getLatitude(),
                        CarLocationStore.getLongitude(), CAMERA_SCAN_M, MAX_CAMERAS));
            }
            markers = merged;

            if (CarLocationStore.hasFix()) detectRadarEntries(merged);
            if (AaHacksConfig.isWazeArrivalSocEnabled(ctx)) {
                int thresh = AaHacksConfig.getLowArrivalPct(ctx);
                if (AaNavHudStore.checkAndNotifyLowArrival(thresh, System.currentTimeMillis())) {
                    WarningSound.play(ctx);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "tick failed", e);
        }
    }

    /**
     * Pure decision helper for whether a marker should trigger a chime (unit-tested).
     * When {@code smartCorridor} is enabled, requires the marker to sit within a tight +/-30 deg
     * forward cone and {@code alertDistM} meters (avoiding parallel-street spam in dense cities like CDMX).
     * When {@code overspeedOnly} is enabled, fixed/average speed cameras stay quiet if current vehicle
     * speed is safely below the posted limit, while red-light and police alerts always chime.
     */
    public static boolean shouldChimeForMarker(
            HudMarker m,
            double distM,
            double relBearingDeg,
            double carSpeedKmh,
            boolean smartCorridor,
            int alertDistM,
            boolean overspeedOnly
    ) {
        double maxDist = smartCorridor ? Math.max(150.0, alertDistM) : RADAR_RANGE_M;
        double maxAngle = smartCorridor ? 30.0 : 90.0;
        if (distM > maxDist) return false;
        if (Math.abs(relBearingDeg) > maxAngle) return false;

        boolean isSpeedCam = m.kind == HudMarker.Kind.CAMERA || m.kind == HudMarker.Kind.CAMERA_AVERAGE;
        if (overspeedOnly && isSpeedCam && m.speed > 0 && !Double.isNaN(carSpeedKmh)) {
            return carSpeedKmh >= (m.speed - 2.0);
        }
        return true;
    }

    /** Fire the warning when a marker first enters the active forward alert corridor. */
    private void detectRadarEntries(List<HudMarker> current) {
        double lat = CarLocationStore.getLatitude();
        double lon = CarLocationStore.getLongitude();
        double heading = CarLocationStore.getBearingDeg();
        if (Double.isNaN(heading)) heading = 0;
        double speedKmh = CarLocationStore.getSpeedKmh();

        boolean smartCorridor = AaHacksConfig.isSmartCorridorEnabled(ctx);
        int alertDistM = AaHacksConfig.getAlertDistanceMeters(ctx);
        boolean overspeedOnly = AaHacksConfig.isOverspeedChimeOnly(ctx);

        Set<String> nowInRadar = new HashSet<>();
        boolean newEntry = false;
        for (HudMarker m : current) {
            double dist = Geo.distanceMeters(lat, lon, m.lat, m.lon);
            double rel = Geo.relativeBearing(heading, Geo.bearingDegrees(lat, lon, m.lat, m.lon));
            if (!shouldChimeForMarker(m, dist, rel, speedKmh, smartCorridor, alertDistM, overspeedOnly)) {
                continue;
            }
            nowInRadar.add(m.id);
            if (!inRadar.contains(m.id)) {
                newEntry = true;
                Log.d(TAG, "radar entry: " + m.kind + " " + m.id + " @ " + Math.round(dist) + "m");
            }
        }
        inRadar.clear();
        inRadar.addAll(nowInRadar);
        if (newEntry) WarningSound.play(ctx);
    }
}
