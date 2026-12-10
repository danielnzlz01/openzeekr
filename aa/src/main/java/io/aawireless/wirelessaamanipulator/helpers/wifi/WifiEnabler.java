package io.aawireless.wirelessaamanipulator.helpers.wifi;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import io.aawireless.wirelessaamanipulator.status.AaDiagLog;

/**
 * Checks whether Wi-Fi is ON once the car's RFCOMM handshake has actually delivered AP credentials
 * ({@code WifiInfoResponse}).
 *
 * <p>On Android 10+ normal apps cannot call {@code setWifiEnabled(true)}, and unexpectedly popping
 * {@link Settings.Panel#ACTION_WIFI} over the user's active app on a brief BT connection is jarring.
 * Instead, this posts a single clickable notification per BT session that opens the Wi-Fi panel
 * only when the user taps it, and dismisses the notification automatically once car Wi-Fi joins.</p>
 */
public final class WifiEnabler {

    private static final String TAG = "WifiEnabler";
    private static final String CHANNEL_ID = "aa_wifi_prompt";
    private static final int NOTIF_ID = 42_611;

    private WifiEnabler() {}

    /** @return true if Wi-Fi is currently enabled (or WifiManager is unavailable). */
    public static boolean isWifiEnabled(Context ctx) {
        if (ctx == null) return true;
        WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        return wm == null || wm.isWifiEnabled();
    }

    /**
     * Checks Wi-Fi state and, if OFF, posts a single clickable notification to open the Wi-Fi
     * panel instead of popping {@link Settings.Panel#ACTION_WIFI} unexpectedly over the screen.
     *
     * @return true if Wi-Fi is already on; false if OFF and notification was posted.
     */
    public static boolean ensureEnabled(Context ctx) {
        return promptUserToEnableWifi(ctx);
    }

    public static boolean promptUserToEnableWifi(Context ctx) {
        Context app = ctx.getApplicationContext();
        WifiManager wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
        if (wm == null) {
            Log.w(TAG, "No WifiManager");
            return false;
        }
        if (wm.isWifiEnabled()) {
            dismissPrompt(app);
            return true;
        }

        Log.d(TAG, "Wi-Fi is OFF after car creds -> posting clickable notification");
        AaDiagLog.log("WiFi", "Wi-Fi is OFF after car creds -> prompting via notification");

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            try {
                if (wm.setWifiEnabled(true)) {
                    Log.d(TAG, "setWifiEnabled(true) OK");
                    return true;
                }
            } catch (Exception e) {
                Log.w(TAG, "setWifiEnabled threw", e);
            }
        }

        try {
            NotificationManager nm = app.getSystemService(NotificationManager.class);
            if (nm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    NotificationChannel ch = new NotificationChannel(
                            CHANNEL_ID,
                            "Android Auto Wi-Fi",
                            NotificationManager.IMPORTANCE_HIGH
                    );
                    ch.setDescription("Prompts to enable Wi-Fi when the car starts Android Auto");
                    nm.createNotificationChannel(ch);
                }
                Intent panelIntent = new Intent(Settings.Panel.ACTION_WIFI)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                PendingIntent pi = PendingIntent.getActivity(
                        app,
                        NOTIF_ID,
                        panelIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                );
                NotificationCompat.Builder b = new NotificationCompat.Builder(app, CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                        .setContentTitle("Turn on Wi-Fi for Android Auto")
                        .setContentText("Your car is ready for Wireless Android Auto. Tap to turn on Wi-Fi.")
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setCategory(NotificationCompat.CATEGORY_STATUS)
                        .setAutoCancel(true)
                        .setContentIntent(pi);
                nm.notify(NOTIF_ID, b.build());
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not post Wi-Fi enable notification", t);
        }
        return false;
    }

    /** Dismisses any active Wi-Fi enable prompt once Wi-Fi is ON or connected to the car AP. */
    public static void dismissPrompt(Context ctx) {
        if (ctx == null) return;
        try {
            NotificationManager nm = ctx.getApplicationContext().getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.cancel(NOTIF_ID);
            }
        } catch (Throwable ignored) {
        }
    }
}
