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

    private static volatile boolean navActive = false;
    private static volatile int remainingMeters = -1;
    private static volatile long timeToArrivalSec = -1L;
    private static volatile String etaDisplay = "";
    private static volatile String nextRoad = "";
    private static volatile int nextTurnMeters = -1;
    private static volatile long navUpdatedMs = 0L;

    private static volatile int vehicleSocPct = -1;
    private static volatile int vehicleRangeKm = -1;
    private static volatile double batteryCapacityKwh = AaHacksConfig.DEFAULT_BATTERY_KWH;
    private static volatile int whPerKm = AaHacksConfig.DEFAULT_WH_PER_KM;
    private static volatile long socUpdatedMs = 0L;

    private static volatile long lastLowAlertMs = 0L;
    private static volatile LowArrivalListener lowArrivalListener;

    private static final long NAV_STALE_MS = 90_000L;
    private static final long LOW_ALERT_COOLDOWN_MS = 10 * 60_000L;

    private AaNavHudStore() {}

    public static void setLowArrivalListener(LowArrivalListener listener) {
        lowArrivalListener = listener;
    }

    public static void resetSession() {
        navActive = false;
        remainingMeters = -1;
        timeToArrivalSec = -1L;
        etaDisplay = "";
        nextRoad = "";
        nextTurnMeters = -1;
        navUpdatedMs = 0L;
        lastLowAlertMs = 0L;
    }

    public static void setNavActive(boolean active) {
        navActive = active;
        navUpdatedMs = System.currentTimeMillis();
        if (!active) {
            remainingMeters = -1;
            timeToArrivalSec = -1L;
            etaDisplay = "";
            nextRoad = "";
            nextTurnMeters = -1;
            lastLowAlertMs = 0L;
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

    public static boolean isNavActiveFresh() {
        return navActive && (System.currentTimeMillis() - navUpdatedMs) <= NAV_STALE_MS;
    }

    public static int getRemainingMeters() { return remainingMeters; }
    public static long getTimeToArrivalSec() { return timeToArrivalSec; }
    public static String getEtaDisplay() { return etaDisplay; }
    public static String getNextRoad() { return nextRoad; }
    public static int getNextTurnMeters() { return nextTurnMeters; }
    public static int getVehicleSocPct() { return vehicleSocPct; }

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
        if (currentSocPct < 0 || currentSocPct > 100 || remainingMeters <= 0) {
            return null;
        }
        double remKm = remainingMeters / 1000.0;
        double usedPct;
        if (batteryKwh >= 40.0 && whPerKmVal >= 100) {
            double usedKwh = (remKm * whPerKmVal) / 1000.0;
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
        return estimateArrivalSocPct(vehicleSocPct, remainingMeters, batteryCapacityKwh, whPerKm, vehicleRangeKm);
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
