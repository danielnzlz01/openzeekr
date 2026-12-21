package com.openzeekr.app.btautosentry

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

data class BtAutoSentryConfig(
    val enabled: Boolean = false,
    /** Selected bonded BT MAC address, or blank for default ("any paired ZEEKR* device"). */
    val deviceMac: String = "",
    /** Cached friendly name of the selected BT device for display when BT is off. */
    val deviceName: String = "",
    /** Initial debounce delay after ACL disconnect before cloud polling starts (seconds). */
    val initialDelaySec: Int = BtAutoSentryStore.DEFAULT_INITIAL_DELAY_SEC,
    /** Maximum window spent waiting for the car to lock on its own (seconds, 120..1200 = 2..20 min). */
    val lockWaitTimeoutSec: Int = BtAutoSentryStore.DEFAULT_LOCK_TIMEOUT_SEC,
)

data class BondedBtDevice(
    val name: String,
    val address: String,
    val isClassicOrDual: Boolean,
) {
    val isZeekrNamed: Boolean
        get() = name.trim().startsWith(BtAutoSentryStore.DEFAULT_NAME_PREFIX, ignoreCase = true)
}

/**
 * Isolated persistence and device-matching rules for Bluetooth-Disconnect Auto-Sentry.
 *
 * Kept in its own SharedPreferences file rather than [com.openzeekr.app.config.SecretsConfig] so
 * upstream rebases against `borconi/openzeekr` never conflict on config serialization.
 */
class BtAutoSentryStore internal constructor(private val prefs: SharedPreferences) {

    private val lock = Any()
    private val _state = MutableStateFlow(load())
    val state: StateFlow<BtAutoSentryConfig> = _state.asStateFlow()

    fun current(): BtAutoSentryConfig = _state.value

    fun reload() = synchronized(lock) {
        _state.value = load()
    }

    private fun load(): BtAutoSentryConfig = BtAutoSentryConfig(
        enabled = prefs.getBoolean(KEY_ENABLED, false),
        deviceMac = prefs.getString(KEY_DEVICE_MAC, "").orEmpty().trim(),
        deviceName = prefs.getString(KEY_DEVICE_NAME, "").orEmpty().trim(),
        initialDelaySec = prefs.getInt(KEY_INITIAL_DELAY_SEC, DEFAULT_INITIAL_DELAY_SEC)
            .coerceIn(MIN_INITIAL_DELAY_SEC, MAX_INITIAL_DELAY_SEC),
        lockWaitTimeoutSec = prefs.getInt(KEY_LOCK_TIMEOUT_V2_SEC, DEFAULT_LOCK_TIMEOUT_SEC)
            .coerceIn(MIN_LOCK_TIMEOUT_SEC, MAX_LOCK_TIMEOUT_SEC),
    )

    fun update(transform: (BtAutoSentryConfig) -> BtAutoSentryConfig) {
        synchronized(lock) {
            val raw = transform(_state.value)
            val next = raw.copy(
                deviceMac = raw.deviceMac.trim(),
                deviceName = raw.deviceName.trim(),
                initialDelaySec = raw.initialDelaySec.coerceIn(MIN_INITIAL_DELAY_SEC, MAX_INITIAL_DELAY_SEC),
                lockWaitTimeoutSec = raw.lockWaitTimeoutSec.coerceIn(MIN_LOCK_TIMEOUT_SEC, MAX_LOCK_TIMEOUT_SEC),
            )
            prefs.edit()
                .putBoolean(KEY_ENABLED, next.enabled)
                .putString(KEY_DEVICE_MAC, next.deviceMac)
                .putString(KEY_DEVICE_NAME, next.deviceName)
                .putInt(KEY_INITIAL_DELAY_SEC, next.initialDelaySec)
                .putInt(KEY_LOCK_TIMEOUT_V2_SEC, next.lockWaitTimeoutSec)
                .apply()
            _state.value = next
        }
    }

    /**
     * Record a live classic ACL connection for [mac]. Also clears any prior disconnect cooldown
     * for [mac] so a quick re-entry + second exit from the car is never suppressed.
     */
    fun onAclConnected(mac: String) {
        val norm = normalizeMac(mac) ?: return
        synchronized(lock) {
            prefs.edit()
                .putBoolean(KEY_ACL_PREFIX + norm, true)
                .remove(KEY_COOLDOWN_PREFIX + norm)
                .apply()
        }
    }

    /** Mark [mac]'s ACL link as disconnected. */
    fun onAclDisconnected(mac: String) {
        val norm = normalizeMac(mac) ?: return
        synchronized(lock) {
            prefs.edit().putBoolean(KEY_ACL_PREFIX + norm, false).apply()
        }
    }

    /** Clears all persisted `acl_up_*` flags (called on phone reboot or Bluetooth adapter turn-off). */
    fun clearAllAclConnected() {
        synchronized(lock) {
            val edit = prefs.edit()
            prefs.all.keys.filter { it.startsWith(KEY_ACL_PREFIX) }.forEach { edit.remove(it) }
            edit.apply()
        }
    }

    /** True if [mac] reconnected after the last disconnect broadcast. */
    fun isAclConnected(mac: String): Boolean {
        val norm = normalizeMac(mac) ?: return false
        synchronized(lock) {
            return prefs.getBoolean(KEY_ACL_PREFIX + norm, false)
        }
    }

    /**
     * True if Bluetooth is currently enabled on the phone and the configured target car (or any
     * bonded `ZEEKR*` head unit when no specific MAC is pinned) has an active ACL connection.
     */
    fun isTargetDeviceConnected(context: Context): Boolean {
        val appCtx = context.applicationContext
        val mgr = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        if (mgr?.adapter?.isEnabled != true) return false

        val pinned = normalizeMac(current().deviceMac)
        if (pinned != null) return isAclConnected(pinned)

        return bondedDevices(appCtx).any { dev ->
            matchesTargetDevice("", dev.address, dev.name, isBonded = true) && isAclConnected(dev.address)
        }
    }

    /**
     * Deduplicate rapid multi-profile disconnect broadcasts (e.g. HFP + A2DP tearing down within
     * seconds) using a 60-second per-MAC cooldown. Persisted so process death doesn't lose it.
     *
     * @return true if this disconnect should be processed; false if suppressed by cooldown.
     */
    fun tryAcquireDisconnectCooldown(mac: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val norm = normalizeMac(mac) ?: return false
        synchronized(lock) {
            val key = KEY_COOLDOWN_PREFIX + norm
            val lastMs = prefs.getLong(key, 0L)
            // Guard against wall-clock jumps backward (nowMs < lastMs -> treat as expired).
            if (lastMs > 0L && nowMs >= lastMs && (nowMs - lastMs) < DISCONNECT_COOLDOWN_MS) {
                return false
            }
            prefs.edit().putLong(key, nowMs).apply()
            return true
        }
    }

    companion object {
        private const val FILE = "bt_auto_sentry_prefs"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_DEVICE_MAC = "device_mac"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_INITIAL_DELAY_SEC = "initial_delay_sec"
        private const val KEY_LOCK_TIMEOUT_V2_SEC = "lock_wait_timeout_v2_sec"
        private const val KEY_COOLDOWN_PREFIX = "cooldown_"
        private const val KEY_ACL_PREFIX = "acl_up_"

        const val DEFAULT_NAME_PREFIX = "ZEEKR"
        const val DEFAULT_INITIAL_DELAY_SEC = 20
        const val MIN_INITIAL_DELAY_SEC = 5
        const val MAX_INITIAL_DELAY_SEC = 60

        /** Dynamic stepped lock-wait window: 2 min..20 min (default 15 min = 900 s). */
        const val DEFAULT_LOCK_TIMEOUT_SEC = 900
        const val MIN_LOCK_TIMEOUT_SEC = 120
        const val MAX_LOCK_TIMEOUT_SEC = 1_200

        /** Keep the initial expedited in-process worker <= 5 min so it stays well under WorkManager's 10-min cap. */
        const val IN_PROCESS_CAP_SEC = 300
        const val DISCONNECT_COOLDOWN_MS = 60_000L

        @Volatile private var instance: BtAutoSentryStore? = null

        fun get(context: Context): BtAutoSentryStore = instance ?: synchronized(this) {
            instance ?: BtAutoSentryStore(
                context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE),
            ).also { instance = it }
        }

        internal fun normalizeMac(mac: String?): String? =
            mac?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT)

        /**
         * Dynamic stepped polling cadence matching `ParkGateWorker`:
         * - 0–2 min (`< 120s`): every 20 s (catches normal walk-away / fob lock fast)
         * - 2–5 min (`< 300s`): every 30 s (grabbing bags / passengers exiting)
         * - 5–10 min (`< 600s`): every 60 s (unloading groceries / luggage)
         * - 10–20 min (`>= 600s`): every 120 s (extended unloading with minimal cloud calls)
         */
        fun stepIntervalSec(elapsedSec: Int): Int = when {
            elapsedSec < 120 -> 20
            elapsedSec < 300 -> 30
            elapsedSec < 600 -> 60
            else -> 120
        }

        /**
         * Ordered list of cumulative poll offsets (in seconds from the end of the initial delay)
         * up to [timeoutSec]. Always starts at `0` and ends at [timeoutSec].
         */
        fun buildPollOffsetsSec(timeoutSec: Int): List<Int> {
            val clamped = timeoutSec.coerceIn(MIN_LOCK_TIMEOUT_SEC, MAX_LOCK_TIMEOUT_SEC)
            val out = ArrayList<Int>(28)
            var t = 0
            out.add(0)
            while (t < clamped) {
                val next = t + stepIntervalSec(t)
                if (next <= clamped) {
                    t = next
                    out.add(t)
                } else {
                    if (out.last() < clamped) out.add(clamped)
                    break
                }
            }
            return out
        }

        fun countPlannedChecks(timeoutSec: Int): Int = buildPollOffsetsSec(timeoutSec).size

        /**
         * Pure target-matching rule:
         * - Only OS-bonded devices ([isBonded] == true) can trigger Auto-Sentry, preventing
         *   unbonded BLE GATT advertisements/connections from ever matching.
         * - If [selectedMac] is set, matches that exact MAC (case-insensitive).
         * - If [selectedMac] is blank, defaults to any bonded device whose name starts with `ZEEKR`.
         */
        fun matchesTargetDevice(
            selectedMac: String,
            candidateMac: String?,
            candidateName: String?,
            isBonded: Boolean,
        ): Boolean {
            if (!isBonded) return false
            val mac = normalizeMac(candidateMac) ?: return false
            val pinned = normalizeMac(selectedMac)
            return if (pinned != null) {
                mac == pinned
            } else {
                candidateName?.trim()?.startsWith(DEFAULT_NAME_PREFIX, ignoreCase = true) == true
            }
        }

        /** True when we hold permission to read bonded Bluetooth devices / device names. */
        fun hasBluetoothConnectPermission(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                    PackageManager.PERMISSION_GRANTED
            } else {
                true
            }

        /**
         * Read bonded Bluetooth devices safely. Sorts `ZEEKR*` and Classic/Dual-mode head units
         * first so the car's hands-free connection sits at the top of the picker.
         */
        @SuppressLint("MissingPermission")
        fun bondedDevices(context: Context): List<BondedBtDevice> {
            if (!hasBluetoothConnectPermission(context)) return emptyList()
            return runCatching {
                val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                val raw = mgr?.adapter?.bondedDevices.orEmpty()
                raw.mapNotNull { dev ->
                    val addr = dev.address?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    val nm = runCatching { dev.name?.trim().orEmpty() }.getOrDefault("")
                    val type = runCatching { dev.type }.getOrDefault(BluetoothDevice.DEVICE_TYPE_UNKNOWN)
                    val classicOrDual = type == BluetoothDevice.DEVICE_TYPE_CLASSIC ||
                        type == BluetoothDevice.DEVICE_TYPE_DUAL ||
                        type == BluetoothDevice.DEVICE_TYPE_UNKNOWN
                    BondedBtDevice(
                        name = nm.ifBlank { addr },
                        address = addr,
                        isClassicOrDual = classicOrDual,
                    )
                }.sortedWith(
                    compareByDescending<BondedBtDevice> { it.isZeekrNamed }
                        .thenByDescending { it.isClassicOrDual }
                        .thenBy { it.name.lowercase(Locale.ROOT) },
                )
            }.getOrDefault(emptyList())
        }
    }
}
