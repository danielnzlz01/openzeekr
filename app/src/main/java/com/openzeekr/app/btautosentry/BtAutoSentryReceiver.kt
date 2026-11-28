package com.openzeekr.app.btautosentry

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.IntentCompat
import com.openzeekr.app.util.Logx

/**
 * Standalone manifest-registered receiver for classic Bluetooth connect/disconnect events.
 *
 * Works completely independently of Digital Key / BLE [com.openzeekr.app.ble.ProximityService]:
 *  - On [BluetoothDevice.ACTION_ACL_CONNECTED]: records the live ACL state and cancels any
 *    in-flight Auto-Sentry worker for that MAC (e.g. if the driver re-entered the car during the
 *    20-second debounce window or while polling).
 *  - On [BluetoothDevice.ACTION_ACL_DISCONNECTED]: verifies the feature toggle, `BLUETOOTH_CONNECT`
 *    permission on Android 12+, bonded target-device match, and 60-second per-MAC multi-profile
 *    cooldown before enqueuing [BtAutoSentryWorker].
 */
class BtAutoSentryReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val action = intent?.action ?: return
        if (action != BluetoothDevice.ACTION_ACL_DISCONNECTED && action != BluetoothDevice.ACTION_ACL_CONNECTED) {
            return
        }

        val device = runCatching {
            IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        }.getOrNull() ?: return

        val mac = runCatching { device.address?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return
        val store = BtAutoSentryStore.get(appCtx)

        if (action == BluetoothDevice.ACTION_ACL_CONNECTED) {
            store.onAclConnected(mac)
            BtAutoSentryWorker.cancelForMac(appCtx, mac)
            SentryLockWidget.updateState(appCtx, armed = false)
            Logx.d("btsentry", "ACL_CONNECTED ($mac) -> cleared cooldown & cancelled any pending worker")
            return
        }

        // ACTION_ACL_DISCONNECTED
        store.onAclDisconnected(mac)
        val cfg = store.current()
        if (!cfg.enabled) return

        if (!BtAutoSentryStore.hasBluetoothConnectPermission(appCtx)) {
            Logx.w("btsentry", "ACL_DISCONNECTED ignored: BLUETOOTH_CONNECT permission not granted")
            return
        }

        val bonded = runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
        val name = runCatching { device.name?.trim().orEmpty() }.getOrDefault("")
        if (!BtAutoSentryStore.matchesTargetDevice(cfg.deviceMac, mac, name, isBonded = bonded)) {
            Logx.d("btsentry", "ACL_DISCONNECTED ignored: non-matching device name=\"$name\" mac=$mac bonded=$bonded")
            return
        }

        if (!store.tryAcquireDisconnectCooldown(mac)) {
            Logx.d("btsentry", "ACL_DISCONNECTED deduplicated (60s cooldown active) for $mac")
            return
        }

        val label = name.ifBlank { cfg.deviceName.ifBlank { mac } }
        Logx.d("btsentry", "ACL_DISCONNECTED matched \"$label\" ($mac) -> scheduling Auto-Sentry worker (delay=${cfg.initialDelaySec}s)")
        BtAutoSentryWorker.enqueue(appCtx, mac = mac, deviceName = label)
    }
}
