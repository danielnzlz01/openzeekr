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
 * (`ACTION_ACL_CONNECTED` / `ACTION_ACL_DISCONNECTED`).
 *
 * Works completely independently of Digital Key / BLE [com.openzeekr.app.ble.ProximityService]:
 *  - On [BluetoothDevice.ACTION_ACL_CONNECTED]: records the live ACL state, cancels any in-flight
 *    automatic ParkGate poll, resets the Sentry lock widget, and dismisses stale ParkGate alerts.
 *  - On [BluetoothDevice.ACTION_ACL_DISCONNECTED]: verifies `BLUETOOTH_CONNECT` permission on
 *    Android 12+, bonded target-device match, at least one active ParkGate feature, and 60-second
 *    per-MAC multi-profile cooldown before enqueuing [com.openzeekr.app.parkgate.ParkGateWorker].
 */
class BtAutoSentryReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val action = intent?.action ?: return
        if (action != BluetoothDevice.ACTION_ACL_DISCONNECTED && action != BluetoothDevice.ACTION_ACL_CONNECTED) {
            return
        }

        val store = BtAutoSentryStore.get(appCtx)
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
            if (BtAutoSentryStore.matchesTargetDevice(cfg.deviceMac, mac, name, isBonded = bonded)) {
                com.openzeekr.app.carbridge.CarBridgeStore.get(appCtx).clearOfflineAutoSentryHint()
                com.openzeekr.app.parkgate.CloudRemoteParkObserver.noteLocalBtActivity(appCtx)
                com.openzeekr.app.energy.PhoneDriveSensorTracker.startDriveCapture(appCtx)
                com.openzeekr.app.carbridge.CarBtBridgeClient.resetFailureCooldown()
                com.openzeekr.app.carbridge.CarBtEventService.startIfConfigured(appCtx)
                com.openzeekr.app.carlogs.CarLogsSyncWorker.enqueueBtAutoSync(appCtx)
                com.openzeekr.app.parkgate.ParkGateWorker.cancelAutomaticGate(appCtx)
                SentryLockWidget.updateState(appCtx, armed = false)
                AutomationStatusNotifier.dismiss(appCtx, com.openzeekr.app.parkgate.ParkGateWorker.NOTIF_ID_ALERT)
                AutomationStatusNotifier.dismiss(appCtx, com.openzeekr.app.parkgate.CloudRemoteParkObserver.NOTIF_ID_REMOTE_UNLOCKED)
            }
            Logx.d("btsentry", "ACL_CONNECTED ($mac) -> cleared cooldown & cancelled any pending gate")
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

        com.openzeekr.app.carbridge.CarBtEventService.stop(appCtx)

        com.openzeekr.app.parkgate.CloudRemoteParkObserver.noteLocalBtActivity(appCtx)
        com.openzeekr.app.energy.PhoneDriveSensorTracker.stopDriveCapture(appCtx)
        val valetStore = com.openzeekr.app.parkgate.ValetModeStore.get(appCtx)
        val valetActive = valetStore.current().isValetActive
        if (valetActive) {
            valetStore.markBtDisconnected()
        }
        val drainEnabled = com.openzeekr.app.parkeddrain.ParkedDrainStore.get(appCtx).current().enabled
        val overheatEnabled = com.openzeekr.app.overheat.CabinOverheatStore.get(appCtx).current().enabled
        val ntfyCfg = com.openzeekr.app.sentryntfy.SentryNtfyStore.get(appCtx).current()
        val ntfyEnabled = ntfyCfg.enabled && ntfyCfg.isConfigured
        com.openzeekr.app.carlogs.CarLogsSyncWorker.enqueuePostDriveSync(appCtx)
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
}
