package io.aawireless.wirelessaamanipulator.status;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Thread-safe in-memory diagnostic ring buffer for Android Auto MITM troubleshooting
 * (BT ACL/RFCOMM, Wi-Fi join, TCP projection, Gearhead DHU 5277 / 6288, Car TLS, SDR,
 * and Windshield AR-HUD).
 *
 * <p>Never logs Wi-Fi passwords, ntfy topics, auth tokens, or VINs.</p>
 */
public final class AaDiagLog {

    public interface Listener {
        void onLogUpdated();
    }

    public static final int MAX_LINES = 250;

    private static final Object LOCK = new Object();
    private static final ArrayList<String> LINES = new ArrayList<>(MAX_LINES);
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    private AaDiagLog() {}

    public static void addListener(Listener l) {
        if (l != null) LISTENERS.addIfAbsent(l);
    }

    public static void removeListener(Listener l) {
        if (l != null) LISTENERS.remove(l);
    }

    public static void log(String tag, String msg) {
        if (msg == null) return;
        String t = (tag == null || tag.isEmpty()) ? "AA" : tag;
        String clean = msg.replace('\n', ' ').replace('\r', ' ').trim();
        String stamp = formatTime(System.currentTimeMillis());
        String line = stamp + " [" + t + "] " + clean;
        synchronized (LOCK) {
            if (LINES.size() >= MAX_LINES) {
                LINES.remove(0);
            }
            LINES.add(line);
        }
        try {
            Log.d("AaDiag/" + t, clean);
        } catch (Throwable ignored) {
            // Safe in offline JVM unit tests where android.util.Log is stubbed.
        }
        notifyListeners();
    }

    public static void error(String tag, String msg, Throwable err) {
        String detail = summarizeThrowable(err);
        log(tag, msg + (detail.isEmpty() ? "" : ": " + detail));
    }

    public static String summarizeThrowable(Throwable t) {
        if (t == null) return "";
        String name = t.getClass().getSimpleName();
        String m = t.getMessage();
        String base = (m != null && !m.trim().isEmpty()) ? (name + ": " + m.trim()) : name;
        Throwable cause = t.getCause();
        if (cause != null && cause != t) {
            String cn = cause.getClass().getSimpleName();
            String cm = cause.getMessage();
            base += " <- " + ((cm != null && !cm.trim().isEmpty()) ? (cn + ": " + cm.trim()) : cn);
        }
        return base;
    }

    public static List<String> snapshot() {
        synchronized (LOCK) {
            return new ArrayList<>(LINES);
        }
    }

    public static String dumpText() {
        List<String> snap = snapshot();
        if (snap.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(snap.size() * 64);
        for (int i = 0; i < snap.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(snap.get(i));
        }
        return sb.toString();
    }

    public static void clear() {
        synchronized (LOCK) {
            LINES.clear();
        }
        notifyListeners();
    }

    private static String formatTime(long epochMs) {
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
        return fmt.format(new Date(epochMs));
    }

    private static void notifyListeners() {
        for (Listener l : LISTENERS) {
            try {
                l.onLogUpdated();
            } catch (Throwable ignored) {}
        }
    }
}
