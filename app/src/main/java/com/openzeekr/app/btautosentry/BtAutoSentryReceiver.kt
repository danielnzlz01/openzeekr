package com.openzeekr.app.btautosentry

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.IntentCompat
import com.openzeekr.app.resilience.AutomationStatusNotifier
import com.openzeekr.app.util.Logx

/**
 * Standalone manifest-registered receiver for classic Bluetooth connect/disconnect events
 * plus 1-tap notification retry/cancel actions.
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
        val store = BtAutoSentryStore.get(appCtx)

        when (action) {
            ACTION_RETRY_ARM -> {
                val cfg = store.current()
                if (!cfg.enabled) return
                val mac = intent.getStringExtra(EXTRA_MAC).orEmpty().trim().ifBlank { cfg.deviceMac }
                val label = intent.getStringExtra(EXTRA_DEVICE_NAME).orEmpty().trim()
                    .ifBlank { cfg.deviceName.ifBlank { mac.ifBlank { "Zeekr" } } }
                Logx.d("btsentry", "manual Retry Arm requested from notification for \"$label\" ($mac)")
                com.openzeekr.app.parkgate.ParkGateWorker.enqueueDisconnectGate(appCtx, mac = mac, deviceName = label, immediate = true)
                return
            }

            ACTION_CANCEL_WAIT -> {
                val mac = intent.getStringExtra(EXTRA_MAC).orEmpty().trim()
                BtAutoSentryWorker.cancelForMac(appCtx, mac)
                com.openzeekr.app.parkgate.ParkGateWorker.cancelAutomaticGate(appCtx)
                AutomationStatusNotifier.dismiss(appCtx, BtAutoSentryWorker.NOTIF_ID_RESULT)
                Logx.d("btsentry", "cancelled Auto-Sentry / ParkGate wait from notification (mac=$mac)")
                return
            }
        }

        if (action != BluetoothDevice.ACTION_ACL_DISCONNECTED && action != BluetoothDevice.ACTION_ACL_CONNECTED) {
            return
        }

        val device = runCatching {
            IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        }.getOrNull() ?: return

        val mac = runCatching { device.address?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return
        val hasPerm = BtAutoSentryStore.hasBluetoothConnectPermission(appCtx)
        val bonded = hasPerm && runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
        val name = if (hasPerm) runCatching { device.name?.trim().orEmpty() }.getOrDefault("") else ""
        val cfg = store.current()

        if (action == BluetoothDevice.ACTION_ACL_CONNECTED) {
            store.onAclConnected(mac)
            BtAutoSentryWorker.cancelForMac(appCtx, mac)
            if (BtAutoSentryStore.matchesTargetDevice(cfg.deviceMac, mac, name, isBonded = bonded)) {
                SentryLockWidget.updateState(appCtx, armed = false)
                AutomationStatusNotifier.dismiss(appCtx, BtAutoSentryWorker.NOTIF_ID_RESULT)
            }
            Logx.d("btsentry", "ACL_CONNECTED ($mac) -> cleared cooldown & cancelled any pending worker")
            return
        }

        // ACTION_ACL_DISCONNECTED -> route through unified ParkGateWorker!
        store.onAclDisconnected(mac)
        if (!hasPerm) {
            Logx.w("btsentry", "ACL_DISCONNECTED ignored: BLUETOOTH_CONNECT permission not granted")
            return
        }

        if (!BtAutoSentryStore.matchesTargetDevice(cfg.deviceMac, mac, name, isBonded = bonded)) {
            Logx.d("btsentry", "ACL_DISCONNECTED ignored: non-matching device name=\"$name\" mac=$mac bonded=$bonded")
            return
        }

        val valetStore = com.openzeekr.app.parkgate.ValetModeStore.get(appCtx)
        val valetActive = valetStore.current().isValetActive
        if (valetActive) {
            valetStore.markBtDisconnected()
        }
        val drainEnabled = com.openzeekr.app.parkeddrain.ParkedDrainStore.get(appCtx).current().enabled
        val overheatEnabled = com.openzeekr.app.overheat.CabinOverheatStore.get(appCtx).current().enabled
        val ntfyEnabled = com.openzeekr.app.sentryntfy.SentryNtfyStore.get(appCtx).current().let { it.enabled && it.isConfigured }
        if (!valetActive && !cfg.enabled && !drainEnabled && !overheatEnabled && !ntfyEnabled) {
            Logx.d("btsentry", "ACL_DISCONNECTED ignored: all ParkGate features are disabled")
            return
        }

        if (!store.tryAcquireDisconnectCooldown(mac)) {
            Logx.d("btsentry", "ACL_DISCONNECTED deduplicated (60s cooldown active) for $mac")
            return
        }

        val label = name.ifBlank { cfg.deviceName.ifBlank { mac } }
        Logx.d("btsentry", "ACL_DISCONNECTED matched \"$label\" ($mac) -> launching unified ParkGateWorker")
        com.openzeekr.app.parkgate.ParkGateWorker.enqueueDisconnectGate(appCtx, mac = mac, deviceName = label)
    }

    companion object {
        const val ACTION_RETRY_ARM = "com.openzeekr.app.btautosentry.ACTION_RETRY_ARM"
        const val ACTION_CANCEL_WAIT = "com.openzeekr.app.btautosentry.ACTION_CANCEL_WAIT"
        const val EXTRA_MAC = "extra_mac"
        const val EXTRA_DEVICE_NAME = "extra_device_name"
    }
}
