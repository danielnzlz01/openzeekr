package com.openzeekr.app.autosunshade

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.IntentCompat
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.util.Logx

/**
 * Exported manifest receiver for Auto Sunshade system broadcasts ONLY:
 *  - [BluetoothDevice.ACTION_ACL_CONNECTED] / [BluetoothDevice.ACTION_ACL_DISCONNECTED]
 *  - [android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED]
 *  - `BOOT_COMPLETED` / `TIMEZONE_CHANGED` / `TIME_SET`
 *
 * Internal solar alarms and notification retry/cancel actions live in
 * [AutoSunshadeInternalReceiver] (`android:exported="false"`).
 */
class AutoSunshadeReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val action = intent?.action ?: return
        val store = AutoSunshadeStore.get(appCtx)
        val cfg = store.current()

        when (action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                store.setCarBtConnected(false)
                store.resetMidDriveSession()
                AutoSunshadeWorker.cancelDrivingCloudyWatch(appCtx)
                BtAutoSentryStore.get(appCtx).clearAllAclConnected()
                if (cfg.enabled) {
                    Logx.d("sunshade", "BOOT_COMPLETED -> cleared stale BT flags & re-arming sunrise/sunset schedule")
                    AutoSunshadeScheduler.syncSchedule(appCtx)
                }
            }

            android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(
                    android.bluetooth.BluetoothAdapter.EXTRA_STATE,
                    android.bluetooth.BluetoothAdapter.ERROR,
                )
                if (state == android.bluetooth.BluetoothAdapter.STATE_OFF ||
                    state == android.bluetooth.BluetoothAdapter.STATE_TURNING_OFF
                ) {
                    store.setCarBtConnected(false)
                    store.resetMidDriveSession()
                    AutoSunshadeWorker.cancelDrivingCloudyWatch(appCtx)
                    BtAutoSentryStore.get(appCtx).clearAllAclConnected()
                    Logx.d("sunshade", "Bluetooth adapter turned off -> cleared persisted car ACL flags")
                }
            }

            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_TIME_CHANGED -> {
                if (cfg.enabled) {
                    Logx.d("sunshade", "$action -> re-arming sunrise/sunset schedule")
                    AutoSunshadeScheduler.syncSchedule(appCtx)
                }
            }

            BluetoothDevice.ACTION_ACL_CONNECTED,
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                if (!BtAutoSentryStore.hasBluetoothConnectPermission(appCtx)) {
                    Logx.d("sunshade", "$action ignored: BLUETOOTH_CONNECT permission not granted")
                    return
                }
                val device = runCatching {
                    IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                }.getOrNull() ?: return
                val mac = runCatching { device.address?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return
                val bonded = runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
                val name = runCatching { device.name?.trim().orEmpty() }.getOrDefault("")
                val targetMac = BtAutoSentryStore.get(appCtx).current().deviceMac

                if (!BtAutoSentryStore.matchesTargetDevice(targetMac, mac, name, isBonded = bonded)) {
                    return
                }

                val isConnect = action == BluetoothDevice.ACTION_ACL_CONNECTED
                store.setCarBtConnected(isConnect)

                if (isConnect) {
                    com.openzeekr.app.carbridge.CarBridgeSyncWorker.enqueueBtCatchUpIfPending(appCtx)
                }

                if (!cfg.enabled) return

                // Stamp nightTripOpenedKey immediately offline (0 network required) on both BT connect
                // and BT disconnect during nighttime so even an underground drive across sunset still
                // triggers tomorrow morning's parked sunrise close!
                val offlineSolar = SolarCalculator.evaluateByElevation(
                    now = java.time.ZonedDateTime.now(),
                    latDeg = cfg.cachedLat ?: Double.NaN,
                    lonDeg = cfg.cachedLon ?: Double.NaN,
                    amCloseElevDeg = cfg.amCloseElevDeg,
                    pmOpenElevDeg = cfg.pmOpenElevDeg,
                )
                if (offlineSolar.desiredAction == SolarCalculator.SunshadeAction.OPEN) {
                    store.markNightTripOpened(offlineSolar.currentPeriodKey)
                }

                if (isConnect) {
                    AutoSunshadeWorker.cancelCloudyParkedWatch(appCtx)
                    if (cfg.cloudyDayOpenEnabled && offlineSolar.desiredAction == SolarCalculator.SunshadeAction.CLOSE) {
                        AutoSunshadeWorker.enqueueDrivingCloudyWatch(
                            appCtx,
                            delayMin = AutoSunshadeWorker.DRIVING_WATCH_INTERVAL_MIN,
                        )
                    }
                    if (!cfg.btCatchUpEnabled && !cfg.cloudyDayOpenEnabled) return
                    if (!store.tryAcquireBtConnectDebounce(mac)) {
                        Logx.d("sunshade", "ACL_CONNECTED deduplicated (3m debounce) for $mac")
                        return
                    }
                    store.resetMidDriveSession()
                    val label = name.ifBlank { mac }
                    Logx.d("sunshade", "ACL_CONNECTED matched \"$label\" ($mac) -> enqueuing BT catch-up")
                    AutoSunshadeWorker.enqueueBtEvent(appCtx, TriggerSource.BT_CONNECT, label)
                } else {
                    store.clearBtConnectDebounce(mac)
                    store.resetMidDriveSession()
                    AutoSunshadeWorker.cancelBtWork(appCtx)
                    AutoSunshadeWorker.cancelDrivingCloudyWatch(appCtx)
                    val label = name.ifBlank { mac }
                    val valetActive = com.openzeekr.app.parkgate.ValetModeStore.get(appCtx).current().isValetActive
                    // Clear any stale openedForCloudsPeriodKey from a prior day so it can't trigger a spurious close!
                    if (cfg.openedForCloudsPeriodKey.isNotEmpty() &&
                        cfg.openedForCloudsPeriodKey != offlineSolar.currentPeriodKey
                    ) {
                        store.update { it.copy(openedForCloudsPeriodKey = "") }
                    } else if (!valetActive &&
                        cfg.cloudyDayOpenEnabled &&
                        cfg.openedForCloudsPeriodKey == offlineSolar.currentPeriodKey &&
                        offlineSolar.desiredAction == SolarCalculator.SunshadeAction.CLOSE
                    ) {
                        Logx.d("sunshade", "ACL_DISCONNECTED ($label) with cloudy-opened shade -> starting Parked Cloudy-to-Sunny Watch")
                        AutoSunshadeWorker.enqueueCloudyParkedWatch(appCtx, delayMin = AutoSunshadeWorker.CLOUDY_WATCH_INTERVAL_MIN)
                    } else {
                        Logx.d("sunshade", "ACL_DISCONNECTED matched \"$label\" ($mac) -> cleared debounce (no disconnect close command)")
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_RETRY_NOW = "com.openzeekr.app.autosunshade.RETRY_NOW"
        const val ACTION_CANCEL_RETRY = "com.openzeekr.app.autosunshade.CANCEL_RETRY"
        const val EXTRA_TRIGGER = "extra_trigger"
        const val EXTRA_DEVICE_NAME = "extra_device_name"
    }
}

/** Non-exported receiver for internal Auto Sunshade solar alarms and notification retry/cancel buttons. */
class AutoSunshadeInternalReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val action = intent?.action ?: return
        val cfg = AutoSunshadeStore.get(appCtx).current()

        when (action) {
            AutoSunshadeScheduler.ACTION_SOLAR_ALARM -> {
                if (!cfg.enabled) return
                val expectedPeriod = intent.getStringExtra(AutoSunshadeScheduler.EXTRA_PERIOD_KEY).orEmpty()
                Logx.d("sunshade", "solar alarm fired (period=$expectedPeriod) -> enqueuing worker")
                AutoSunshadeWorker.enqueueSolarAlarm(appCtx, expectedPeriod)
            }

            AutoSunshadeScheduler.ACTION_SOLAR_RETRY -> {
                if (!cfg.enabled) return
                val triggerName = intent.getStringExtra(AutoSunshadeReceiver.EXTRA_TRIGGER).orEmpty()
                val deviceLabel = intent.getStringExtra(AutoSunshadeReceiver.EXTRA_DEVICE_NAME).orEmpty()
                val expectedPeriod = intent.getStringExtra(AutoSunshadeScheduler.EXTRA_PERIOD_KEY).orEmpty()
                val retryAttempt = intent.getIntExtra(AutoSunshadeScheduler.EXTRA_RETRY_ATTEMPT, 1).coerceAtLeast(1)
                val trigger = runCatching { TriggerSource.valueOf(triggerName) }
                    .getOrDefault(TriggerSource.SOLAR_ALARM)
                Logx.d("sunshade", "retry #$retryAttempt alarm fired ($trigger) -> enqueuing expedited worker")
                AutoSunshadeWorker.enqueueRetryNow(
                    context = appCtx,
                    trigger = trigger,
                    expectedPeriodKey = expectedPeriod,
                    deviceName = deviceLabel,
                    retryAttempt = retryAttempt,
                )
            }

            AutoSunshadeReceiver.ACTION_RETRY_NOW -> {
                if (!cfg.enabled) return
                val triggerName = intent.getStringExtra(AutoSunshadeReceiver.EXTRA_TRIGGER).orEmpty()
                val deviceLabel = intent.getStringExtra(AutoSunshadeReceiver.EXTRA_DEVICE_NAME).orEmpty()
                val expectedPeriod = intent.getStringExtra(AutoSunshadeScheduler.EXTRA_PERIOD_KEY).orEmpty()
                val trigger = runCatching { TriggerSource.valueOf(triggerName) }
                    .getOrDefault(TriggerSource.MANUAL)
                Logx.d("sunshade", "manual retry requested from notification ($trigger)")
                if (trigger == TriggerSource.SOLAR_ALARM) {
                    AutoSunshadeWorker.enqueueSolarAlarm(appCtx, expectedPeriod)
                } else {
                    AutoSunshadeWorker.enqueueBtEvent(appCtx, trigger, deviceLabel)
                }
            }

            AutoSunshadeReceiver.ACTION_CANCEL_RETRY -> {
                Logx.d("sunshade", "user cancelled sunshade retry loop")
                AutoSunshadeWorker.cancelAllRetries(appCtx)
            }
        }
    }
}
