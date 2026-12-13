package io.aawireless.wirelessaamanipulator.helpers;

import android.content.Context;
import android.content.Intent;
import android.net.Network;
import android.util.Log;

public class AAStarter {

    private static final String TAG = "AAStarter";
    public static final String GEARHEAD_PKG = "com.google.android.projection.gearhead";
    public static final String ACTION_LEGACY_START =
            "com.google.android.apps.auto.wireless.setup.receiver.wirelessstartup.START";
    public static final String CLS_LEGACY_RECEIVER =
            "com.google.android.apps.auto.wireless.setup.receiver.WirelessStartupReceiver";

    public static void startself(Context context) {
        Intent i = buildLegacyWirelessStartupIntent("127.0.0.1", GearheadSettings.LEGACY_PROJECTION_PORT, null);
        Log.d(TAG, "Sending broadcast to AA with start intent");
        context.sendBroadcast(i);
    }

    /** Builds the legacy WirelessStartupReceiver broadcast targeting host:port (works on AA <=17.3). */
    public static Intent buildLegacyWirelessStartupIntent(String host, int port, Network carWifi) {
        Intent i = new Intent(ACTION_LEGACY_START);
        i.setClassName(GEARHEAD_PKG, CLS_LEGACY_RECEIVER);
        i.putExtra("ip_address", host);
        i.putExtra("projection_port", port);
        if (carWifi != null) {
            i.putExtra("PARAM_SERVICE_WIFI_NETWORK", carWifi);
            i.putExtra("wifi_info", carWifi);
        }
        i.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        return i;
    }
}
