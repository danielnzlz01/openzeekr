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
 * Exported manifest receiver for Sentry ntfy reconnect cleanup (`ACTION_ACL_CONNECTED` only).
 * Internal notification button actions live in [SentryNtfyActionReceiver] (`android:exported="false"`).
 */
class SentryNtfyReceiver : BroadcastReceiver() {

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

        Logx.d("sentryntfy", "car BT connected -> clearing mute & stopping parked ntfy watch")
        SentryNtfyStore.get(appCtx).clearMuteOnBtReconnect()
        SentryNtfyWorker.stopParkedWatch(appCtx)
        AutomationStatusNotifier.dismiss(appCtx, SentryNtfyWorker.NOTIF_ID_ACTION)
    }

    companion object {
        const val ACTION_LOAD_SNAPSHOT = "com.openzeekr.app.sentryntfy.ACTION_LOAD_SNAPSHOT"
        const val ACTION_FLASH_HORN = "com.openzeekr.app.sentryntfy.ACTION_FLASH_HORN"
        const val ACTION_CANCEL_FLASH_RETRY = "com.openzeekr.app.sentryntfy.ACTION_CANCEL_FLASH_RETRY"
        const val ACTION_MUTE_1H = "com.openzeekr.app.sentryntfy.ACTION_MUTE_1H"
        const val ACTION_MUTE_UNTIL_BACK = "com.openzeekr.app.sentryntfy.ACTION_MUTE_UNTIL_BACK"
        const val ACTION_MARK_REAL = "com.openzeekr.app.sentryntfy.ACTION_MARK_REAL"
        const val ACTION_ARM_SENTRY_AND_SNAP = "com.openzeekr.app.sentryntfy.ACTION_ARM_SENTRY_AND_SNAP"
        const val ACTION_WARN_PRESET = "com.openzeekr.app.sentryntfy.ACTION_WARN_PRESET"
        const val EXTRA_EVENT_ID = "event_id"
        const val EXTRA_VIEW = "snap_view"
        const val EXTRA_QUALITY = "snap_quality"
    }
}

/** Non-exported receiver for internal Sentry ntfy notification buttons (`exported="false"`). */
class SentryNtfyActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val action = intent?.action ?: return
        val store = SentryNtfyStore.get(appCtx)

        when (action) {
            SentryNtfyReceiver.ACTION_LOAD_SNAPSHOT -> {
                val eventId = intent.getStringExtra(SentryNtfyReceiver.EXTRA_EVENT_ID).orEmpty()
                if (eventId.isNotBlank()) {
                    Logx.d("sentryntfy", "on-demand snapshot requested for event=$eventId")
                    SentryNtfyWorker.enqueueDownloadOne(appCtx, eventId)
                }
            }

            SentryNtfyReceiver.ACTION_FLASH_HORN -> {
                Logx.d("sentryntfy", "Flash + Horn triggered from Sentry ntfy notification")
                SentryNtfyWorker.enqueueFlashHorn(appCtx)
            }

            SentryNtfyReceiver.ACTION_WARN_PRESET -> {
                Logx.d("sentryntfy", "Exterior Warn triggered from Sentry ntfy notification")
                SentryNtfyWorker.enqueueWarnPreset(appCtx)
            }

            SentryNtfyReceiver.ACTION_CANCEL_FLASH_RETRY -> {
                SentryNtfyWorker.cancelFlashHorn(appCtx)
                AutomationStatusNotifier.dismiss(appCtx, SentryNtfyWorker.NOTIF_ID_ACTION)
                Logx.d("sentryntfy", "cancelled Flash + Horn retry from notification")
            }

            SentryNtfyReceiver.ACTION_MUTE_1H -> {
                val until = (System.currentTimeMillis() / 1000L) + 3_600L
                store.update { it.copy(mutedUntilSec = until) }
                AutomationStatusNotifier.dismiss(appCtx, SentryNtfyWorker.NOTIF_ID_ALERT)
                Logx.d("sentryntfy", "Sentry wind/foliage alerts muted for 1 hour")
            }

            SentryNtfyReceiver.ACTION_MUTE_UNTIL_BACK -> {
                store.update { it.copy(mutedUntilBack = true) }
                AutomationStatusNotifier.dismiss(appCtx, SentryNtfyWorker.NOTIF_ID_ALERT)
                Logx.d("sentryntfy", "Sentry wind/foliage alerts muted until BT reconnect")
            }

            SentryNtfyReceiver.ACTION_MARK_REAL -> {
                store.update { it.copy(mutedUntilSec = 0L, mutedUntilBack = false) }
                val eventId = intent.getStringExtra(SentryNtfyReceiver.EXTRA_EVENT_ID).orEmpty()
                SentryNtfyWorker.repostAsConfirmedReal(appCtx, eventId)
                Logx.d("sentryntfy", "user marked burst as real incident (eventId=$eventId)")
            }

            SentryNtfyReceiver.ACTION_ARM_SENTRY_AND_SNAP -> {
                val view = SnapshotView.fromWire(intent.getStringExtra(SentryNtfyReceiver.EXTRA_VIEW))
                val quality = SnapshotQuality.fromWire(intent.getStringExtra(SentryNtfyReceiver.EXTRA_QUALITY))
                Logx.d("sentryntfy", "Arm Sentry & retry snapshot requested ($view/$quality)")
                SentryNtfyWorker.enqueueManualCommand(
                    context = appCtx,
                    cmd = SentryNtfyWorker.CMD_SNAP,
                    view = view,
                    quality = quality,
                    armSentryFirst = true,
                )
            }
        }
    }
}
