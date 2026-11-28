package com.openzeekr.app.overheat

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.IntentCompat
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.util.Logx

/**
 * Starts parked Cabin Overheat Protection checks when your car's Bluetooth disconnects and cancels
 * them immediately when you return (`ACTION_ACL_CONNECTED`).
 */
class CabinOverheatReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val action = intent?.action ?: return
        if (action != BluetoothDevice.ACTION_ACL_DISCONNECTED && action != BluetoothDevice.ACTION_ACL_CONNECTED) {
            return
        }
        val store = CabinOverheatStore.get(appCtx)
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

        if (action == BluetoothDevice.ACTION_ACL_DISCONNECTED) {
            Logx.d("overheat", "car BT disconnected -> resetting session & starting parked overheat watch")
            store.resetParkedSession()
            CabinOverheatWorker.startParkedWatch(appCtx)
        } else {
            Logx.d("overheat", "car BT connected -> stopping parked overheat watch")
            store.resetParkedSession()
            CabinOverheatWorker.stopParkedWatch(appCtx)
        }
    }
}
