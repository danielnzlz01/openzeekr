package com.openzeekr.app.sentryntfy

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
 * Handles:
 *  - Notification buttons (`ACTION_LOAD_SNAPSHOT` to pull a deferred ~100 KB photo on-demand, and
 *    `ACTION_FLASH_HORN` to deter intruders directly from the alert banner).
 *  - Parked session lifecycle (`ACL_DISCONNECTED` starts lightweight periodic checks while parked;
 *    `ACL_CONNECTED` stops them immediately when you return to the car).
 */
class SentryNtfyReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val action = intent?.action ?: return
        val store = SentryNtfyStore.get(appCtx)
        val cfg = store.current()

        when (action) {
            ACTION_LOAD_SNAPSHOT -> {
                val eventId = intent.getStringExtra(EXTRA_EVENT_ID).orEmpty()
                if (eventId.isNotBlank()) {
                    Logx.d("sentryntfy", "on-demand snapshot requested for event=$eventId")
                    SentryNtfyWorker.enqueueDownloadOne(appCtx, eventId)
                }
            }

            ACTION_FLASH_HORN -> {
                Logx.d("sentryntfy", "Flash + Horn triggered from Sentry ntfy notification")
                SentryNtfyWorker.enqueueFlashHorn(appCtx)
            }

            ACTION_CANCEL_FLASH_RETRY -> {
                SentryNtfyWorker.cancelFlashHorn(appCtx)
                AutomationStatusNotifier.dismiss(appCtx, SentryNtfyWorker.NOTIF_ID_ACTION)
                Logx.d("sentryntfy", "cancelled Flash + Horn retry from notification")
            }

            BluetoothDevice.ACTION_ACL_CONNECTED,
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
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
                    if (!cfg.enabled || !cfg.isConfigured) return
                    Logx.d("sentryntfy", "car BT disconnected -> starting parked ntfy watch")
                    SentryNtfyWorker.startParkedWatch(appCtx)
                } else {
                    Logx.d("sentryntfy", "car BT connected -> stopping parked ntfy watch")
                    SentryNtfyWorker.stopParkedWatch(appCtx)
                    AutomationStatusNotifier.dismiss(appCtx, SentryNtfyWorker.NOTIF_ID_ACTION)
                }
            }
        }
    }

    companion object {
        const val ACTION_LOAD_SNAPSHOT = "com.openzeekr.app.sentryntfy.ACTION_LOAD_SNAPSHOT"
        const val ACTION_FLASH_HORN = "com.openzeekr.app.sentryntfy.ACTION_FLASH_HORN"
        const val ACTION_CANCEL_FLASH_RETRY = "com.openzeekr.app.sentryntfy.ACTION_CANCEL_FLASH_RETRY"
        const val EXTRA_EVENT_ID = "event_id"
    }
}
