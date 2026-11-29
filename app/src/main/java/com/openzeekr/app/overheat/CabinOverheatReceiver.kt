package com.openzeekr.app.overheat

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
 * Starts parked Cabin Overheat Protection checks when your car's Bluetooth disconnects, cancels
 * them immediately when you return (`ACTION_ACL_CONNECTED`), and handles 1-tap Rain-Guard window
 * close retry actions from notifications.
 */
class CabinOverheatReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val action = intent?.action ?: return

        when (action) {
            ACTION_CLOSE_WINDOWS_NOW -> {
                val zone = intent.getStringExtra(EXTRA_ZONE_NAME).orEmpty()
                Logx.d("overheat", "manual Close Windows Now tapped from Rain Guard notification")
                CabinOverheatWorker.enqueueUrgentWindowClose(appCtx, retryAttempt = 0, delaySec = 0, zoneName = zone)
                return
            }

            ACTION_CANCEL_RAIN_RETRY -> {
                CabinOverheatWorker.cancelUrgentClose(appCtx)
                AutomationStatusNotifier.dismiss(appCtx, CabinOverheatWorker.NOTIF_ID_RESULT)
                Logx.d("overheat", "cancelled Rain Guard window-close retry from notification")
                return
            }
        }

        if (action != BluetoothDevice.ACTION_ACL_DISCONNECTED && action != BluetoothDevice.ACTION_ACL_CONNECTED) {
            return
        }
        val store = CabinOverheatStore.get(appCtx)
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
            if (!store.current().enabled) return
            Logx.d("overheat", "car BT disconnected -> resetting session & starting parked overheat watch")
            store.resetParkedSession()
            CabinOverheatWorker.startParkedWatch(appCtx)
        } else {
            Logx.d("overheat", "car BT connected -> stopping parked overheat watch & rain retry")
            store.resetParkedSession()
            CabinOverheatWorker.stopParkedWatch(appCtx)
            CabinOverheatWorker.cancelUrgentClose(appCtx)
            AutomationStatusNotifier.dismiss(appCtx, CabinOverheatWorker.NOTIF_ID_RESULT)
        }
    }

    companion object {
        const val ACTION_CLOSE_WINDOWS_NOW = "com.openzeekr.app.overheat.ACTION_CLOSE_WINDOWS_NOW"
        const val ACTION_CANCEL_RAIN_RETRY = "com.openzeekr.app.overheat.ACTION_CANCEL_RAIN_RETRY"
        const val EXTRA_ZONE_NAME = "extra_zone_name"
    }
}
