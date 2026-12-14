package io.aawireless.wirelessaamanipulator.receivers;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.ParcelUuid;
import android.util.Log;

import androidx.annotation.RequiresPermission;

import io.aawireless.wirelessaamanipulator.services.MainTaskService;
import io.aawireless.wirelessaamanipulator.status.AaDiagLog;
import io.aawireless.wirelessaamanipulator.storage.SelectionStore;

/**
 * The ONLY entry points that control the Android Auto projection: a real classic-Bluetooth ACL
 * CONNECT (start) and ACL DISCONNECT (stop). Nothing else - no ACTION_UUID, no SDP fetch, no A2DP
 * signal, no manual start. ACTION_UUID is deliberately NOT handled or even registered: another app
 * querying the car's SDP fires a cached-UUID broadcast that used to start AA far from the car. On
 * ACL_CONNECTED we start when the device is the pinned car (SPECIFIC mode), or - in ANY mode - when it
 * ALREADY has the Android Auto BT profile cached (no SDP fetch). A live ACL means we are at the car.
 */
public class BluetoothReceiver extends BroadcastReceiver {
    public static final String EXTRA_DEVICE_ADDRESS = "extra_device_address";
    public static final String EXTRA_DEVICE_NAME = "extra_device_name";

    private static final String TAG = "BTReceiver";

    // Android Auto / OpenAuto / AAWireless commonly-used AA BT UUID
    private static final ParcelUuid AA_BT_UUID =
            ParcelUuid.fromString("4de17a00-52cb-11e6-bdf4-0800200c9a66");
    public static BluetoothDevice ourDevice = null;

    /**
     * Addresses whose classic Bluetooth ACL is currently up. Set on ACTION_ACL_CONNECTED,
     * cleared on ACTION_ACL_DISCONNECTED. The projection auto-reconnect in MainTaskService
     * only fires while the car's ACL is still here: the owner's rule is "if we are still
     * connected to the car's Bluetooth". A projection drop normally leaves the ACL up (no
     * ACTION_ACL_DISCONNECTED), so this stays set and the reconnect is allowed; a real BT
     * drop clears it and the reconnect is refused (let a genuine fresh connect restart us).
     */
    private static final java.util.Set<String> ACL_CONNECTED_ADDRS =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** @return true if the given device address currently has its classic BT ACL up. */
    public static boolean isAclConnected(String address) {
        return address != null && ACL_CONNECTED_ADDRS.contains(address);
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    @Override
    public void onReceive(Context context, Intent intent) {
        // The wireless-AA bootstrap, the connectedDevice foreground service, and the typed
        // getParcelableExtra(..., Class) call below all require Android 13+ (TIRAMISU).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;

        // Master on/off gate: the Android Auto Enhancement feature is opt-in (default off).
        if (!context.getSharedPreferences("AA_SETTINGS", Context.MODE_PRIVATE)
                .getBoolean("aa_enabled", false)) {
            return;
        }

        String action = intent.getAction();
        if (action == null) return;

        BluetoothDevice device = intent.getParcelableExtra(
                BluetoothDevice.EXTRA_DEVICE,
                BluetoothDevice.class
        );
        if (device == null) return;

        // Ignore unbonded or BLE-only devices (e.g. rotating-MAC Zeekr363 BLE Digital Key
        // advertisements) — Wireless AA RFCOMM only runs over bonded Classic/Dual Bluetooth.
        if (device.getBondState() != BluetoothDevice.BOND_BONDED
                || device.getType() == BluetoothDevice.DEVICE_TYPE_LE) {
            return;
        }

        if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
            // THE ONLY start path. A live classic ACL means we are physically at the car.
            ACL_CONNECTED_ADDRS.add(device.getAddress());
            Log.d(TAG, "ACL_CONNECTED: " + device.getName() + " / " + device.getAddress());
            AaDiagLog.log("BT", "ACL_CONNECTED: " + device.getName());
            maybeStart(context, device);
            return;
        }

        // DELIBERATELY no ACTION_UUID handling. The ONLY triggers are ACL_CONNECTED (start) and
        // ACL_DISCONNECTED (stop) - nothing else, ever.
        if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
            Log.d(TAG, "ACL_DISCONNECTED: " + device.getName() + " / " + device.getAddress());
            AaDiagLog.log("BT", "ACL_DISCONNECTED: " + device.getName());
            ACL_CONNECTED_ADDRS.remove(device.getAddress());
            if (ourDevice != null && device.getAddress().equals(ourDevice.getAddress())) {
                Log.d(TAG, "It was our device, stopping service");
                Intent stop = new Intent(context, MainTaskService.class);
                stop.setAction("io.aawireless.ACTION_STOP");
                context.stopService(stop);
            }
        }
    }

    /**
     * Start MainTaskService on a real ACL connect. ACL-ONLY: we NEVER fetch SDP or wait for ACTION_UUID
     * (that path is what woke AA far from the car). In SPECIFIC mode the pinned car is the identity, so a
     * live ACL to it is enough to start. In ANY mode we require the Android Auto profile to be ALREADY
     * cached (no fetch) so we don't start AA for arbitrary BT devices.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private void maybeStart(Context context, BluetoothDevice device) {
        boolean specificMode = !SelectionStore.isAnyMode(context);
        if (specificMode) {
            if (!SelectionStore.matches(context, device.getAddress())) {
                Log.d(TAG, "Ignoring " + device.getAddress()
                        + " (specific mode, selected=" + SelectionStore.getSelectedAddress(context) + ")");
                return;
            }
            Log.d(TAG, "Pinned car ACL-connected: " + device.getName() + " / " + device.getAddress());
            confirmAudioThenStart(context, device);
            return;
        }
        // ANY mode: only start for a device that ALREADY advertises the AA profile (cached UUIDs; no SDP).
        if (hasAndroidAutoProfile(device)) {
            Log.d(TAG, "AA device ACL-connected: " + device.getName() + " / " + device.getAddress());
            confirmAudioThenStart(context, device);
            return;
        }
        Log.d(TAG, "ANY mode, no cached AA UUID for " + device.getAddress() + " - not starting (ACL-only, no SDP fetch)");
    }

    /**
     * Final gate before we start AA: a classic AUDIO profile (A2DP or HFP/HEADSET) must actually be up.
     * Prevents BLE/Digital-Key links or opening the official Zeekr app from waking AA away from the car.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private void confirmAudioThenStart(Context context, BluetoothDevice device) {
        if (hasClassicAudioLink(context)) {
            startAndRemember(context, device);
            return;
        }
        final PendingResult pending = goAsync();
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                for (int i = 0; i < AUDIO_WAIT_STEPS; i++) {
                    try { Thread.sleep(AUDIO_WAIT_STEP_MS); } catch (InterruptedException ignored) {}
                    if (hasClassicAudioLink(app)) {
                        Log.d(TAG, "classic audio came up after ACL -> starting: " + device.getAddress());
                        startAndRemember(app, device);
                        return;
                    }
                }
                Log.d(TAG, "ACL to " + device.getAddress() + " but no classic audio (A2DP/HFP) within "
                        + (AUDIO_WAIT_STEPS * AUDIO_WAIT_STEP_MS) + "ms - not an in-car connect, NOT starting");
                AaDiagLog.log("BT", "Skipped " + device.getName() + " (no A2DP/HFP classic audio)");
            } finally {
                pending.finish();
            }
        }, "aa-audio-confirm").start();
    }

    @SuppressLint("MissingPermission")
    private void startAndRemember(Context context, BluetoothDevice device) {
        Log.d(TAG, "in-car audio confirmed -> starting MainTaskService: " + device.getName() + " / " + device.getAddress());
        AaDiagLog.log("BT", "In-car audio confirmed -> starting MainTaskService (" + device.getName() + ")");
        startMainService(context, device);
        ourDevice = device;
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private static boolean hasClassicAudioLink(Context context) {
        BluetoothManager mgr = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = mgr != null ? mgr.getAdapter() : null;
        if (adapter == null) return false;
        return isUp(adapter.getProfileConnectionState(BluetoothProfile.A2DP))
                || isUp(adapter.getProfileConnectionState(BluetoothProfile.HEADSET));
    }

    private static boolean isUp(int state) {
        return state == BluetoothProfile.STATE_CONNECTED || state == BluetoothProfile.STATE_CONNECTING;
    }

    private static final int AUDIO_WAIT_STEPS = 8;
    private static final long AUDIO_WAIT_STEP_MS = 500L;

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private static boolean hasAndroidAutoProfile(BluetoothDevice device) {
        ParcelUuid[] uuids = device.getUuids();
        if (uuids == null) return false;

        for (ParcelUuid u : uuids) {
            if (AA_BT_UUID.equals(u)) return true;
        }
        return false;
    }

    @SuppressLint("MissingPermission")
    private static void startMainService(Context context, BluetoothDevice device) {
        Intent serviceIntent = new Intent(context, MainTaskService.class);
        serviceIntent.putExtra(EXTRA_DEVICE_ADDRESS, device.getAddress());
        serviceIntent.putExtra(EXTRA_DEVICE_NAME, device.getName());
        // Start as a connectedDevice Foreground Service so Android 16 permits WifiNetworkSpecifier
        // even when the phone is locked in a pocket.
        try {
            androidx.core.content.ContextCompat.startForegroundService(context, serviceIntent);
        } catch (Throwable t) {
            Log.w(TAG, "startForegroundService failed -> falling back to startService: " + t.getMessage());
            try {
                context.startService(serviceIntent);
            } catch (Throwable ignored) {}
        }
        Log.d(TAG, "MainTaskService started (FGS) for AA device: " + device.getName() + " / " + device.getAddress());
    }
}
