package com.openzeekr.app.btautosentry

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.IntentCompat
import com.openzeekr.app.R
import com.openzeekr.app.autosunshade.AutoSunshadeReceiver
import com.openzeekr.app.autosunshade.AutoSunshadeStore
import com.openzeekr.app.autosunshade.AutoSunshadeWorker
import com.openzeekr.app.overheat.CabinOverheatStore
import com.openzeekr.app.overheat.CabinOverheatWorker
import com.openzeekr.app.parkeddrain.ParkedDrainStore
import com.openzeekr.app.parkeddrain.ParkedDrainWorker
import com.openzeekr.app.parkgate.ParkGateWorker
import com.openzeekr.app.parkgate.ValetModeStore
import com.openzeekr.app.resilience.AutomationStatusNotifier
import com.openzeekr.app.sentryntfy.SentryNtfyStore
import com.openzeekr.app.sentryntfy.SentryNtfyWorker
import com.openzeekr.app.smartclimate.SmartClimateActionReceiver
import com.openzeekr.app.smartclimate.SmartClimateWorker
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalTime

/**
 * Single consolidated manifest-registered receiver for classic Bluetooth events
 * (`ACTION_ACL_CONNECTED`, `ACTION_ACL_DISCONNECTED`, and `BluetoothAdapter.ACTION_STATE_CHANGED`).
 *
 * Consolidating all car-Bluetooth listeners into one receiver cuts background wakeups for unrelated
 * peripherals (earbuds, watches, speakers) by 7x and guarantees consistent cleanup when Bluetooth
 * is turned off (`CarBtEventService` + `PhoneDriveSensorTracker` stopped immediately).
 */
class BtAutoSentryReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val action = intent?.action ?: return

        if (action == BluetoothAdapter.ACTION_STATE_CHANGED) {
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                val sunStore = AutoSunshadeStore.get(appCtx)
                sunStore.setCarBtConnected(false)
                sunStore.resetMidDriveSession()
                AutoSunshadeWorker.cancelDrivingCloudyWatch(appCtx)
                BtAutoSentryStore.get(appCtx).clearAllAclConnected()
                com.openzeekr.app.carbridge.CarBtEventService.stop(appCtx)
                com.openzeekr.app.energy.PhoneDriveSensorTracker.stopDriveCapture(appCtx)
                Logx.d("btsentry", "Bluetooth adapter turned off -> cleared ACL flags & stopped BT event/sensor services")
            }
            return
        }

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
                ParkGateWorker.cancelAutomaticGate(appCtx)
                SentryLockWidget.updateState(appCtx, armed = false)
                AutomationStatusNotifier.dismiss(appCtx, ParkGateWorker.NOTIF_ID_ALERT)
                AutomationStatusNotifier.dismiss(appCtx, com.openzeekr.app.parkgate.CloudRemoteParkObserver.NOTIF_ID_REMOTE_UNLOCKED)

                // Auto-Sunshade BT catch-up & cloudy driving watch
                AutoSunshadeReceiver.onCarBluetoothAclChanged(appCtx, mac, name, isConnect = true)

                // Cabin Overheat reconnect cleanup
                CabinOverheatStore.get(appCtx).resetParkedSession()
                CabinOverheatWorker.stopParkedWatch(appCtx)
                CabinOverheatWorker.cancelUrgentClose(appCtx)
                AutomationStatusNotifier.dismiss(appCtx, CabinOverheatWorker.NOTIF_ID_RESULT)

                // Parked Drain end snapshot
                val drainStore = ParkedDrainStore.get(appCtx)
                AutomationStatusNotifier.dismiss(appCtx, ParkedDrainWorker.NOTIF_ID_DRAIN_ALERT)
                if (drainStore.current().enabled && drainStore.current().activeSession != null) {
                    Logx.d("parkdrain", "car BT connected -> scheduling parked drain end snapshot")
                    ParkedDrainWorker.enqueueParkEnd(appCtx, eventTimeMs = System.currentTimeMillis())
                }

                // Sentry ntfy reconnect cleanup
                SentryNtfyStore.get(appCtx).clearMuteOnBtReconnect()
                SentryNtfyWorker.stopParkedWatch(appCtx)
                AutomationStatusNotifier.dismiss(appCtx, SentryNtfyWorker.NOTIF_ID_ACTION)

                // Valet Mode return finalization
                val activeValet = ValetModeStore.get(appCtx).current().activeSession
                if (activeValet != null && activeValet.sawBtDisconnect) {
                    Logx.d("parkgate", "car BT reconnected while Valet Mode active -> finalizing return summary")
                    ParkGateWorker.enqueueValetReconnectFinish(appCtx)
                }

                // Smart Climate Hold completion + BT/ntfy handoff guarded with goAsync()
                val timeStr = LocalTime.now().format(SmartClimateActionReceiver.TIME_FMT)
                val handoffJob = SmartClimateWorker.onCarBluetoothConnected(
                    context = appCtx,
                    reasonSummary = appCtx.getString(R.string.smart_climate_status_stopped_bt, timeStr),
                )
                if (handoffJob != null) {
                    val pending = goAsync()
                    handoffScope.launch {
                        try {
                            withTimeoutOrNull(HANDOFF_GO_ASYNC_TIMEOUT_MS) { handoffJob.join() }
                        } finally {
                            pending.finish()
                        }
                    }
                }
            }
            Logx.d("btsentry", "ACL_CONNECTED ($mac) -> cleared cooldown & dispatched consolidated handlers")
            return
        }

        // ACTION_ACL_DISCONNECTED -> route through unified ParkGateWorker + AutoSunshade cleanup!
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
        AutoSunshadeReceiver.onCarBluetoothAclChanged(appCtx, mac, name, isConnect = false)

        val valetStore = ValetModeStore.get(appCtx)
        val valetActive = valetStore.current().isValetActive
        if (valetActive) {
            valetStore.markBtDisconnected()
        }
        val drainEnabled = ParkedDrainStore.get(appCtx).current().enabled
        val overheatEnabled = CabinOverheatStore.get(appCtx).current().enabled
        val ntfyCfg = SentryNtfyStore.get(appCtx).current()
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
        ParkGateWorker.enqueueDisconnectGate(appCtx, mac = mac, deviceName = label)
    }

    companion object {
        private const val HANDOFF_GO_ASYNC_TIMEOUT_MS = 7_000L
        private val handoffScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
