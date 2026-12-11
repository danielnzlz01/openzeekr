package io.aawireless.wirelessaamanipulator.helpers;

import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Network;
import android.util.Log;

import java.util.List;

public class AAStarter {

    private static final String TAG = "AAStarter";
    public static final String GEARHEAD_PKG = "com.google.android.projection.gearhead";
    public static final String ACTION_LEGACY_START =
            "com.google.android.apps.auto.wireless.setup.receiver.wirelessstartup.START";
    public static final String CLS_LEGACY_RECEIVER =
            "com.google.android.apps.auto.wireless.setup.receiver.WirelessStartupReceiver";
    public static final String ACTION_START_WIRELESS_PROJECTION =
            "com.google.android.projection.gearhead.START_WIRELESS_PROJECTION";
    public static final String CLS_WIFI_BT_RECEIVER =
            "com.google.android.apps.auto.wireless.bluetooth.WifiBluetoothReceiver";

    public static void startself(Context context) {
        Intent i = buildLegacyWirelessStartupIntent("127.0.0.1", GearheadSettings.LEGACY_PROJECTION_PORT, null);
        Log.d(TAG, "Sending broadcast to AA with start intent");
        context.sendBroadcast(i);
    }

    /** Builds the legacy WirelessStartupReceiver broadcast targeting host:port (works <=17.3 or if pm-enabled). */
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

    /**
     * Builds the AA 17.4+/18.x exported {@code WifiBluetoothReceiver} ({@code START_WIRELESS_PROJECTION})
     * broadcast carrying the actively connected car's Bluetooth MAC/device plus local proxy host:port.
     */
    public static Intent buildWifiBluetoothProjectionIntent(
            String btMac,
            BluetoothDevice btDevice,
            String host,
            int port,
            Network carWifi
    ) {
        Intent i = new Intent(ACTION_START_WIRELESS_PROJECTION);
        i.setClassName(GEARHEAD_PKG, CLS_WIFI_BT_RECEIVER);
        if (btMac != null && !btMac.isEmpty()) {
            i.putExtra("DEVICE_ADDRESS", btMac);
        }
        if (btDevice != null) {
            i.putExtra(BluetoothDevice.EXTRA_DEVICE, btDevice);
        }
        i.putExtra("ip_address", host);
        i.putExtra("projection_port", port);
        i.putExtra("PARAM_HOST_ADDRESS", host);
        i.putExtra("PARAM_SERVICE_PORT", port);
        if (carWifi != null) {
            i.putExtra("PARAM_SERVICE_WIFI_NETWORK", carWifi);
            i.putExtra("wifi_info", carWifi);
        }
        i.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        return i;
    }

    /**
     * Experimental AA >17.3 probe: checks receiver availability via PackageManager and broadcasts both
     * {@code WifiBluetoothReceiver} (with the connected ZEEKR Bluetooth device) and {@code WirelessStartupReceiver}
     * pointing to {@code 127.0.0.1:6288}.
     */
    public static void probeAa18Broadcasts(
            Context context,
            BluetoothDevice carDevice,
            Network carWifi,
            boolean logResolution
    ) {
        if (context == null) return;
        String mac = null;
        try {
            mac = carDevice != null ? carDevice.getAddress() : null;
        } catch (Throwable ignored) {}

        Intent btIntent = buildWifiBluetoothProjectionIntent(
                mac, carDevice, "127.0.0.1", GearheadSettings.LEGACY_PROJECTION_PORT, carWifi);
        Intent legacyIntent = buildLegacyWirelessStartupIntent(
                "127.0.0.1", GearheadSettings.LEGACY_PROJECTION_PORT, carWifi);

        if (logResolution) {
            int btHits = countReceivers(context, btIntent);
            int legacyHits = countReceivers(context, legacyIntent);
            String macTag = mac != null && mac.length() >= 8 ? (".." + mac.substring(mac.length() - 5)) : "none";
            io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("CarSim",
                    "Exp probe -> WifiBtRx=" + btHits + " (mac=" + macTag + ", wifi=" + (carWifi != null)
                            + "), LegacyRx=" + legacyHits);
        }

        try {
            context.sendBroadcast(btIntent);
        } catch (Throwable t) {
            Log.w(TAG, "WifiBluetoothReceiver broadcast failed", t);
        }
        try {
            context.sendBroadcast(legacyIntent);
        } catch (Throwable t) {
            Log.w(TAG, "WirelessStartupReceiver broadcast failed", t);
        }
    }

    private static int countReceivers(Context ctx, Intent intent) {
        try {
            PackageManager pm = ctx.getPackageManager();
            List<ResolveInfo> list = pm.queryBroadcastReceivers(intent, 0);
            return list != null ? list.size() : 0;
        } catch (Throwable ignored) {
            return -1;
        }
    }
}
