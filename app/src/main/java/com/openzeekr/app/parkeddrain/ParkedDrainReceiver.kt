package com.openzeekr.app.parkeddrain

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.IntentCompat
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.resilience.AutomationStatusNotifier
import com.openzeekr.app.util.Logx

/**
 * Triggers passive Parked Drain Tracker end snapshots on car Bluetooth reconnect
 * (`ACTION_ACL_CONNECTED`), using the exact same paired-car filter as Auto-Sentry and Cabin Overheat.
 * Start baselines on park are recorded by `ParkGateWorker`.
 */
class ParkedDrainReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        if (intent?.action != BluetoothDevice.ACTION_ACL_CONNECTED) return

        val store = ParkedDrainStore.get(appCtx)
        if (!store.current().enabled) return
        if (!BtAutoSentryStore.hasBluetoothConnectPermission(appCtx)) return

        val dev = runCatching {
            IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        }.getOrNull() ?: return
        val mac = runCatching { dev.address?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return
        val bonded = runCatching { dev.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
        val name = runCatching { dev.name?.trim().orEmpty() }.getOrDefault("")
        val targetMac = BtAutoSentryStore.get(appCtx).current().deviceMac
        if (!BtAutoSentryStore.matchesTargetDevice(targetMac, mac, name, isBonded = bonded)) return

        AutomationStatusNotifier.dismiss(appCtx, ParkedDrainWorker.NOTIF_ID_DRAIN_ALERT)
        if (store.current().activeSession != null) {
            Logx.d("parkdrain", "car BT connected -> scheduling parked drain end snapshot")
            ParkedDrainWorker.enqueueParkEnd(appCtx, eventTimeMs = System.currentTimeMillis())
        }
    }
}
