package com.openzeekr.app.parkgate

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.IntentCompat
import com.openzeekr.app.DepsHolder
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.resilience.AutomationStatusNotifier
import com.openzeekr.app.util.Logx

/**
 * Exported manifest receiver for ParkGate & Manual Valet Mode — handles ONLY system Bluetooth
 * `ACTION_ACL_CONNECTED` broadcasts. Internal notification actions live in [ParkGateActionReceiver]
 * (`android:exported="false"`).
 */
class ParkGateReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        if (intent?.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        if (!BtAutoSentryStore.hasBluetoothConnectPermission(appCtx)) return
        val dev = runCatching {
            IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        }.getOrNull() ?: return
        val mac = runCatching { dev.address?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return
        val bonded = runCatching { dev.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
        val name = runCatching { dev.name?.trim().orEmpty() }.getOrDefault("")
        val targetMac = BtAutoSentryStore.get(appCtx).current().deviceMac
        if (!BtAutoSentryStore.matchesTargetDevice(targetMac, mac, name, isBonded = bonded)) return

        ParkGateWorker.cancelAutomaticGate(appCtx)
        val activeValet = ValetModeStore.get(appCtx).current().activeSession
        if (activeValet != null && activeValet.sawBtDisconnect) {
            Logx.d("parkgate", "car BT reconnected while Valet Mode active -> finalizing return summary")
            ParkGateWorker.enqueueValetReconnectFinish(appCtx)
        }
    }

    companion object {
        const val ACTION_LOCK_AND_SENTRY = "com.openzeekr.app.parkgate.ACTION_LOCK_AND_SENTRY"
        const val ACTION_ENABLE_VALET = "com.openzeekr.app.parkgate.ACTION_ENABLE_VALET"
        const val ACTION_KEEP_UNLOCKED = "com.openzeekr.app.parkgate.ACTION_KEEP_UNLOCKED"
        const val ACTION_STOP_VALET = "com.openzeekr.app.parkgate.ACTION_STOP_VALET"
        const val EXTRA_DEVICE_NAME = "extra_device_name"
    }
}

/** Non-exported receiver for internal ParkGate / Valet notification buttons (`exported="false"`). */
class ParkGateActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val action = intent?.action ?: return
        val valetStore = ValetModeStore.get(appCtx)

        when (action) {
            ParkGateReceiver.ACTION_LOCK_AND_SENTRY -> {
                val label = intent.getStringExtra(ParkGateReceiver.EXTRA_DEVICE_NAME).orEmpty().ifBlank { "Zeekr" }
                AutomationStatusNotifier.dismiss(appCtx, CloudRemoteParkObserver.NOTIF_ID_REMOTE_UNLOCKED)
                Logx.d("parkgate", "user tapped Lock + Sentry from notification")
                ParkGateWorker.enqueueExplicitLockAndSentry(appCtx, label)
            }

            ParkGateReceiver.ACTION_ENABLE_VALET -> {
                val label = intent.getStringExtra(ParkGateReceiver.EXTRA_DEVICE_NAME).orEmpty().ifBlank { "Zeekr" }
                ParkGateWorker.startValetFromUser(appCtx, deviceName = label, delaySec = 5)
                Logx.d("parkgate", "Valet Mode enabled from 'Car moving without phone' notification")
            }

            ParkGateReceiver.ACTION_KEEP_UNLOCKED -> {
                valetStore.skipAutoLockForCurrentStop()
                AutomationStatusNotifier.dismiss(appCtx, ParkGateWorker.NOTIF_ID_VALET)
                Logx.d("parkgate", "user tapped Leave unlocked for current valet stop")
            }

            ParkGateReceiver.ACTION_STOP_VALET -> {
                ParkGateWorker.stopValetFromUser(appCtx)
                Logx.d("parkgate", "Valet Mode stopped from notification/widget")
            }
        }
    }
}
