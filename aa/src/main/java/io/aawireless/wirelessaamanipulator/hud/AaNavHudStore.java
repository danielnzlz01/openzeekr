package io.aawireless.wirelessaamanipulator.hud;

/**
 * Lock-free shared store holding live Waze/Google Maps navigation progress intercepted from
 * Android Auto's {@code NavigationStatusService} channel paired with live vehicle SoC & consumption,
 * powering live Waze Arrival Battery % (D1) and rich Cluster HUD overlays (D6).
 */
public final class AaNavHudStore {

    /** Optional hook registered by the phone app to raise a heads-up low-arrival notification. */
    public interface LowArrivalListener {
        void onLowArrival(int arrivalSocPct, int remainingMeters, String etaDisplay);
    }

    /**
     * Pluggable personalized arrival SoC predictor registered by OpenZeekr's on-device
     * PersonalEnergyModel + FrequentPlacesEngine. Combines Waze remaining distance, TTA (traffic),
     * destination name, live drive mode, and ambient/cabin temp!
     */
    public interface ArrivalSocPredictor {
        Prediction predict(
                int currentSocPct,
                int remainingMeters,
                long timeToArrivalSec,
                String destinationName,
                String driveMode,
                double ambientTempC,
                double batteryCapacityKwh,
                int fallbackWhPerKm,
                int carRangeKm
        );
    }

    public static final class Prediction {
        public final int arrivalSocPct;
        public final int effectiveWhPerKm;
        public final String trafficLabel;
        public final boolean usedRouteMemory;

        public Prediction(int arrivalSocPct, int effectiveWhPerKm, String trafficLabel, boolean usedRouteMemory) {
            this.arrivalSocPct = arrivalSocPct;
            this.effectiveWhPerKm = effectiveWhPerKm;
            this.trafficLabel = trafficLabel == null ? "" : trafficLabel;
            this.usedRouteMemory = usedRouteMemory;
        }
    }

    private static volatile boolean navActive = false;
    private static volatile int remainingMeters = -1;
    private static volatile long timeToArrivalSec = -1L;
    private static volatile String etaDisplay = "";
    private static volatile String destinationName = "";
    private static volatile String nextRoad = "";
    private static volatile int nextTurnMeters = -1;
    private static volatile long navUpdatedMs = 0L;

    private static volatile int vehicleSocPct = -1;
    private static volatile int vehicleRangeKm = -1;
    private static volatile double batteryCapacityKwh = AaHacksConfig.DEFAULT_BATTERY_KWH;
    private static volatile int whPerKm = AaHacksConfig.DEFAULT_WH_PER_KM;
    private static volatile String driveMode = "comfort";
    private static volatile double ambientTempC = 21.0;
    private static volatile long socUpdatedMs = 0L;

    private static volatile int lastEffectiveWhPerKm = AaHacksConfig.DEFAULT_WH_PER_KM;
    private static volatile String lastTrafficLabel = "";
    private static volatile boolean lastUsedRouteMemory = false;

    private static volatile long lastLowAlertMs = 0L;
    private static volatile LowArrivalListener lowArrivalListener;
    private static volatile ArrivalSocPredictor arrivalSocPredictor;

    private static final long NAV_STALE_MS = 90_000L;
    private static final long LOW_ALERT_COOLDOWN_MS = 10 * 60_000L;

    private AaNavHudStore() {}

    public static void setLowArrivalListener(LowArrivalListener listener) {
        lowArrivalListener = listener;
    }

    public static void setArrivalSocPredictor(ArrivalSocPredictor predictor) {
        arrivalSocPredictor = predictor;
    }

    public static void resetSession() {
        navActive = false;
        remainingMeters = -1;
        timeToArrivalSec = -1L;
        etaDisplay = "";
        destinationName = "";
        nextRoad = "";
        nextTurnMeters = -1;
        navUpdatedMs = 0L;
        lastLowAlertMs = 0L;
        lastTrafficLabel = "";
        lastUsedRouteMemory = false;
    }

    public static void setNavActive(boolean active) {
        navActive = active;
        navUpdatedMs = System.currentTimeMillis();
        if (!active) {
            remainingMeters = -1;
            timeToArrivalSec = -1L;
            etaDisplay = "";
            destinationName = "";
            nextRoad = "";
            nextTurnMeters = -1;
            lastLowAlertMs = 0L;
            lastTrafficLabel = "";
            lastUsedRouteMemory = false;
        }
    }

    public static void updateDestinationName(String name) {
        if (name != null && !name.trim().isEmpty()) {
            destinationName = name.trim();
            navUpdatedMs = System.currentTimeMillis();
        }
    }

    public static void updateDestinationProgress(int meters, long ttaSec, String etaText) {
        if (meters >= 0) {
            navActive = true;
            remainingMeters = meters;
        }
        if (ttaSec >= 0L) {
            timeToArrivalSec = ttaSec;
        }
        if (etaText != null && !etaText.trim().isEmpty()) {
            etaDisplay = etaText.trim();
        }
        navUpdatedMs = System.currentTimeMillis();
    }

    public static void updateNextTurn(String road, int distMeters) {
        if (road != null && !road.trim().isEmpty()) {
            nextRoad = road.trim();
        }
        if (distMeters >= 0) {
            nextTurnMeters = distMeters;
        }
        navUpdatedMs = System.currentTimeMillis();
    }

    /** Updated directly from AA's live {@code FuelData} sensor stream. */
    public static void updateAaFuel(int socPct, int rangeKm) {
        if (socPct >= 0 && socPct <= 100) {
            vehicleSocPct = socPct;
            socUpdatedMs = System.currentTimeMillis();
        }
        if (rangeKm > 0) {
            vehicleRangeKm = rangeKm;
        }
    }

    /** Updated by OpenZeekr from live BT ECARX telemetry, Zeekr Cloud, or CarLogsStore efficiency. */
    public static void updateVehicleTelemetry(Integer socPct, Integer rangeKm, Double battKwh, Integer recentWhPerKm) {
        if (socPct != null && socPct >= 0 && socPct <= 100) {
            vehicleSocPct = socPct;
            socUpdatedMs = System.currentTimeMillis();
        }
        if (rangeKm != null && rangeKm > 0) {
            vehicleRangeKm = rangeKm;
        }
        if (battKwh != null && battKwh >= 40.0 && battKwh <= 150.0) {
            batteryCapacityKwh = battKwh;
        }
        if (recentWhPerKm != null && recentWhPerKm >= 100 && recentWhPerKm <= 400) {
            whPerKm = recentWhPerKm;
        }
    }

    /** Updates live drive mode (comfort/standard/sport) and ambient temp for dynamic arrival SoC. */
    public static void updateVehicleContext(String mode, Double outTempC) {
        if (mode != null && !mode.trim().isEmpty()) {
            driveMode = mode.trim().toLowerCase(java.util.Locale.US);
        }
        if (outTempC != null && !Double.isNaN(outTempC) && outTempC > -40.0 && outTempC < 70.0) {
            ambientTempC = outTempC;
        }
    }

    public static boolean isNavActiveFresh() {
        return navActive && (System.currentTimeMillis() - navUpdatedMs) <= NAV_STALE_MS;
    }

    public static int getRemainingMeters() { return remainingMeters; }
    public static long getTimeToArrivalSec() { return timeToArrivalSec; }
    public static String getEtaDisplay() { return etaDisplay; }
    public static String getDestinationName() { return destinationName; }
    public static String getNextRoad() { return nextRoad; }
    public static int getNextTurnMeters() { return nextTurnMeters; }
    public static int getVehicleSocPct() { return vehicleSocPct; }
    public static String getDriveMode() { return driveMode; }
    public static double getAmbientTempC() { return ambientTempC; }
    public static int getLastEffectiveWhPerKm() { return lastEffectiveWhPerKm; }
    public static String getLastTrafficLabel() { return lastTrafficLabel; }
    public static boolean isLastUsedRouteMemory() { return lastUsedRouteMemory; }

    /**
     * Pure arrival SoC estimator (unit-tested).
     * Prefers battery capacity + Wh/km consumption, falling back to car range proportionality.
     *
     * @return projected arrival battery % (may be negative if insufficient charge), or {@code null}
     *         when inputs are unavailable.
     */
    public static Integer estimateArrivalSocPct(
            int currentSocPct,
            int remainingMeters,
            double batteryKwh,
            int whPerKmVal,
            int carRangeKm
    ) {
        return estimateArrivalSocPctContext(
                currentSocPct, remainingMeters, -1L, "comfort", batteryKwh, whPerKmVal, carRangeKm);
    }

    /**
     * Context-aware pure arrival SoC estimator used when Waze TTA & live drive mode are available
     * (and as fallback if no personalized predictor callback is registered).
     */
    public static Integer estimateArrivalSocPctContext(
            int currentSocPct,
            int remainingMeters,
            long ttaSec,
            String mode,
            double batteryKwh,
            int whPerKmVal,
            int carRangeKm
    ) {
        if (currentSocPct < 0 || currentSocPct > 100 || remainingMeters <= 0) {
            return null;
        }
        double remKm = remainingMeters / 1000.0;
        double usedPct;
        if (batteryKwh >= 40.0 && whPerKmVal >= 100) {
            double mult = 1.0;
            // Drive mode adjustment
            if (mode != null) {
                String m = mode.toLowerCase(java.util.Locale.US);
                if (m.contains("sport")) mult *= 1.14;
                else if (m.contains("standard")) mult *= 1.04;
            }
            // Waze ETA/distance traffic & highway speed adjustment
            double extraHvacKwh = 0.0;
            if (ttaSec >= 60L) {
                double durH = ttaSec / 3600.0;
                double impliedSpeed = remKm / durH;
                if (impliedSpeed < 22.0) {
                    // Heavy traffic: stop-and-go + extended HVAC/auxiliary duration draw
                    mult *= 1.08;
                    extraHvacKwh = durH * 1.3;
                } else if (impliedSpeed > 90.0) {
                    // Highway aero drag penalty
                    double excess = Math.min(50.0, impliedSpeed - 90.0);
                    mult *= (1.0 + (excess / 50.0) * 0.28);
                }
            }
            double usedKwh = ((remKm * whPerKmVal * mult) / 1000.0) + extraHvacKwh;
            usedPct = (usedKwh / batteryKwh) * 100.0;
        } else if (carRangeKm > 0 && currentSocPct > 0) {
            double kmPerPct = carRangeKm / (double) currentSocPct;
            if (kmPerPct <= 0.1) return null;
            usedPct = remKm / kmPerPct;
        } else {
            return null;
        }
        int arr = (int) Math.round(currentSocPct - usedPct);
        return Math.max(-99, Math.min(100, arr));
    }

    /** Current estimated arrival SoC %, or {@code null} when not navigating or SoC unknown. */
    public static Integer currentArrivalSocPct() {
        if (!isNavActiveFresh()) return null;
        ArrivalSocPredictor predictor = arrivalSocPredictor;
        if (predictor != null && vehicleSocPct >= 0 && remainingMeters > 0) {
            try {
                Prediction p = predictor.predict(
                        vehicleSocPct,
                        remainingMeters,
                        timeToArrivalSec,
                        destinationName,
                        driveMode,
                        ambientTempC,
                        batteryCapacityKwh,
                        whPerKm,
                        vehicleRangeKm
                );
                if (p != null) {
                    lastEffectiveWhPerKm = p.effectiveWhPerKm;
                    lastTrafficLabel = p.trafficLabel;
                    lastUsedRouteMemory = p.usedRouteMemory;
                    return Math.max(-99, Math.min(100, p.arrivalSocPct));
                }
            } catch (Throwable ignored) {
                // Fall back safely to pure estimator
            }
        }
        return estimateArrivalSocPctContext(
                vehicleSocPct, remainingMeters, timeToArrivalSec, driveMode,
                batteryCapacityKwh, whPerKm, vehicleRangeKm);
    }

    /** Evaluates and fires the low-arrival alert listener at most once per cooldown window. */
    public static boolean checkAndNotifyLowArrival(int thresholdPct, long nowMs) {
        Integer arr = currentArrivalSocPct();
        if (arr == null || remainingMeters < 1000) return false;
        if (arr > thresholdPct) return false;
        if (lastLowAlertMs > 0L && (nowMs - lastLowAlertMs) < LOW_ALERT_COOLDOWN_MS) return false;
        lastLowAlertMs = nowMs;
        LowArrivalListener l = lowArrivalListener;
        if (l != null) {
            l.onLowArrival(arr, remainingMeters, etaDisplay);
        }
        return true;
    }

    /**
     * Parses remaining meters from Android Auto's {@code NavigationDistance}, falling back to
     * {@code display_value} + {@code display_units} when Waze omits or zeroes raw {@code meters}.
     * Unit ordinals match {@code NavigationDistance.DistanceUnits}: 1=METERS, 2/3=KM, 4/5=MILES,
     * 6=FEET, 7=YARDS.
     */
    public static int parseDistanceMeters(int rawMeters, String displayValue, int displayUnitsValue) {
        if (rawMeters > 0) return rawMeters;
        if (displayValue == null) return -1;
        String cleaned = displayValue.trim().replace(',', '.');
        if (cleaned.isEmpty()) return -1;
        // Strip any trailing unit text if present (e.g. "6.5 km")
        StringBuilder num = new StringBuilder();
        boolean seenDot = false;
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (c >= '0' && c <= '9') {
                num.append(c);
            } else if (c == '.' && !seenDot) {
                seenDot = true;
                num.append(c);
            } else if (num.length() > 0) {
                break;
            }
        }
        if (num.length() == 0) return -1;
        double val;
        try {
            val = Double.parseDouble(num.toString());
        } catch (NumberFormatException e) {
            return -1;
        }
        if (val <= 0.0) return -1;
        double mult;
        switch (displayUnitsValue) {
            case 2: // KILOMETERS
            case 3: // KILOMETERS_P1
                mult = 1000.0;
                break;
            case 4: // MILES
            case 5: // MILES_P1
                mult = 1609.344;
                break;
            case 6: // FEET
                mult = 0.3048;
                break;
            case 7: // YARDS
                mult = 0.9144;
                break;
            case 1: // METERS
            default:
                mult = 1.0;
                break;
        }
        return (int) Math.round(val * mult);
    }

    /** Formats an HH:mm ETA string from {@code time_to_arrival_seconds} when raw ETA text is empty. */
    public static String formatEtaFromTtaSeconds(long ttaSec, long nowMs) {
        if (ttaSec <= 0L || ttaSec > 7L * 86400L) return "";
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.US);
        return fmt.format(new java.util.Date(nowMs + ttaSec * 1000L));
    }
}
