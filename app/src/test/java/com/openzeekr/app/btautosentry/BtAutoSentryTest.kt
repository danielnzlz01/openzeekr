package com.openzeekr.app.btautosentry

import android.content.SharedPreferences
import com.openzeekr.app.config.GeoZone
import com.openzeekr.app.net.model.AdditionalStatusVo
import com.openzeekr.app.net.model.BasicVehicleStatusVo
import com.openzeekr.app.net.model.DrivingSafetyStatusVo
import com.openzeekr.app.net.model.PositionVo
import com.openzeekr.app.net.model.VehicleStatusBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BtAutoSentryTest {

    @Test
    fun `default target matching accepts only bonded ZEEKR-prefixed devices`() {
        assertTrue(
            BtAutoSentryStore.matchesTargetDevice(
                selectedMac = "",
                candidateMac = "AA:BB:CC:11:22:33",
                candidateName = "ZEEKR 001",
                isBonded = true,
            ),
        )
        assertTrue(
            BtAutoSentryStore.matchesTargetDevice(
                selectedMac = "",
                candidateMac = "AA:BB:CC:11:22:33",
                candidateName = "zeekr_7x",
                isBonded = true,
            ),
        )
        // Unbonded BLE GATT device with ZEEKR name must be ignored.
        assertFalse(
            BtAutoSentryStore.matchesTargetDevice(
                selectedMac = "",
                candidateMac = "AA:BB:CC:11:22:33",
                candidateName = "ZEEKR 001",
                isBonded = false,
            ),
        )
        // Non-Zeekr headphones ignored in auto mode.
        assertFalse(
            BtAutoSentryStore.matchesTargetDevice(
                selectedMac = "",
                candidateMac = "11:22:33:44:55:66",
                candidateName = "Pixel Buds Pro",
                isBonded = true,
            ),
        )
    }

    @Test
    fun `pinned MAC matches case-insensitively regardless of name when bonded`() {
        assertTrue(
            BtAutoSentryStore.matchesTargetDevice(
                selectedMac = "aa:bb:cc:dd:ee:ff",
                candidateMac = "AA:BB:CC:DD:EE:FF",
                candidateName = "My Custom Car Name",
                isBonded = true,
            ),
        )
        assertFalse(
            BtAutoSentryStore.matchesTargetDevice(
                selectedMac = "aa:bb:cc:dd:ee:ff",
                candidateMac = "AA:BB:CC:DD:EE:00",
                candidateName = "ZEEKR 001",
                isBonded = true,
            ),
        )
    }

    @Test
    fun `60s cooldown deduplicates rapid multi-profile disconnects and clears on reconnect`() {
        val store = BtAutoSentryStore(InMemoryPrefs())
        val mac = "aa:bb:cc:11:22:33"

        assertTrue(store.tryAcquireDisconnectCooldown(mac, nowMs = 100_000L))
        // Rapid second disconnect (e.g. A2DP right after HFP) within 60 s is suppressed.
        assertFalse(store.tryAcquireDisconnectCooldown(mac, nowMs = 102_500L))
        assertFalse(store.tryAcquireDisconnectCooldown(mac, nowMs = 159_999L))
        // Other MAC is unaffected.
        assertTrue(store.tryAcquireDisconnectCooldown("99:88:77:66:55:44", nowMs = 102_500L))
        // After 60 s, allowed again.
        assertTrue(store.tryAcquireDisconnectCooldown(mac, nowMs = 160_000L))

        // Reconnecting (driver re-enters car briefly) marks ACL connected and clears cooldown.
        store.onAclConnected(mac)
        assertTrue(store.isAclConnected(mac))
        store.onAclDisconnected(mac)
        assertFalse(store.isAclConnected(mac))
        assertTrue(store.tryAcquireDisconnectCooldown(mac, nowMs = 175_000L))
    }

    @Test
    fun `trusted areas classify inside vs outside and reject untrusted zero coords`() {
        val home = GeoZone(name = "Home", lat = 59.3293, lng = 18.0686, radiusMeters = 150.0)

        // ~40 m away -> inside Home exclusion zone
        val inside = BtAutoSentryLocation.classifyPoint(59.3296, 18.0689, listOf(home), "test")
        assertTrue(inside is BtAutoSentryLocation.ZoneVerdict.InsideZone)
        assertEquals("Home", (inside as BtAutoSentryLocation.ZoneVerdict.InsideZone).zoneName)

        // ~1.2 km away -> outside Home exclusion zone
        val outside = BtAutoSentryLocation.classifyPoint(59.3400, 18.0686, listOf(home), "test")
        assertTrue(outside is BtAutoSentryLocation.ZoneVerdict.OutsideZones)

        // (0.0, 0.0) and posCanBeTrusted=false are rejected (fail-closed)
        assertNull(BtAutoSentryLocation.extractTrustedCarCoords(PositionVo(latitude = 0.0, longitude = 0.0, posCanBeTrusted = true)))
        assertNull(BtAutoSentryLocation.extractTrustedCarCoords(PositionVo(latitude = 59.3293, longitude = 18.0686, posCanBeTrusted = false)))
        assertEquals(
            59.3293 to 18.0686,
            BtAutoSentryLocation.extractTrustedCarCoords(PositionVo(latitude = 59.3293, longitude = 18.0686, posCanBeTrusted = true)),
        )
    }

    @Test
    fun `lock readiness requires parked car, central lock 1, and all closures shut`() {
        val readyBean = statusBean(locked = "1", engine = "engine-off", speed = 0)
        assertEquals(BtAutoSentryWorker.LockReadiness.ReadyToArm, BtAutoSentryWorker.evaluateLockReadiness(readyBean))

        val unlockedBean = statusBean(locked = "0", engine = "engine-off", speed = 0)
        assertEquals(BtAutoSentryWorker.LockReadiness.NotLocked(null), BtAutoSentryWorker.evaluateLockReadiness(unlockedBean))

        val trunkOpenBean = statusBean(locked = "1", trunkOpen = "1", engine = "engine-off", speed = 0)
        assertEquals(BtAutoSentryWorker.LockReadiness.NotLocked("trunk"), BtAutoSentryWorker.evaluateLockReadiness(trunkOpenBean))

        val drivingBean = statusBean(locked = "1", engine = "engine-running", speed = 50)
        assertEquals(BtAutoSentryWorker.LockReadiness.VehicleActive, BtAutoSentryWorker.evaluateLockReadiness(drivingBean))
    }

    @Test
    fun `dynamic stepped schedule backs off 15s to 30s to 60s to 120s up to 20 min`() {
        assertEquals(15, BtAutoSentryStore.stepIntervalSec(0))
        assertEquals(15, BtAutoSentryStore.stepIntervalSec(105))
        assertEquals(30, BtAutoSentryStore.stepIntervalSec(120))
        assertEquals(30, BtAutoSentryStore.stepIntervalSec(270))
        assertEquals(60, BtAutoSentryStore.stepIntervalSec(300))
        assertEquals(60, BtAutoSentryStore.stepIntervalSec(540))
        assertEquals(120, BtAutoSentryStore.stepIntervalSec(600))

        // 2 min (120s): 0, 15, 30, 45, 60, 75, 90, 105, 120 -> 9 checks
        val twoMin = BtAutoSentryStore.buildPollOffsetsSec(120)
        assertEquals(listOf(0, 15, 30, 45, 60, 75, 90, 105, 120), twoMin)

        // 15 min (900s): ends right at 900s in 23 checks instead of 60 fixed-15s calls
        val fifteenMin = BtAutoSentryStore.buildPollOffsetsSec(900)
        assertEquals(0, fifteenMin.first())
        assertEquals(900, fifteenMin.last())
        assertEquals(23, fifteenMin.size)

        // 20 min (1200s): ends at 1200s in 25 checks instead of 80 fixed-15s calls
        val twentyMin = BtAutoSentryStore.buildPollOffsetsSec(1_200)
        assertEquals(1_200, twentyMin.last())
        assertEquals(25, twentyMin.size)
    }

    private fun statusBean(
        locked: String,
        trunkOpen: String = "0",
        engine: String = "engine-off",
        speed: Int = 0,
    ) = VehicleStatusBean(
        basicVehicleStatus = BasicVehicleStatusVo(engineStatus = engine, speed = speed),
        additionalVehicleStatus = AdditionalStatusVo(
            drivingSafetyStatus = DrivingSafetyStatusVo(
                centralLockingStatus = locked,
                doorOpenStatusDriver = "0",
                doorOpenStatusPassenger = "0",
                doorOpenStatusDriverRear = "0",
                doorOpenStatusPassengerRear = "0",
                trunkOpenStatus = trunkOpen,
                engineHoodOpenStatus = "0",
            ),
        ),
    )

    private class InMemoryPrefs : SharedPreferences {
        private val data = HashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private inner class EditorImpl : SharedPreferences.Editor {
            private val staged = HashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { if (key != null) staged[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) staged[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { if (key != null) staged[key] = value }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { if (key != null) staged[key] = value }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { if (key != null) staged[key] = value }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { if (key != null) staged[key] = value }
            override fun remove(key: String?): SharedPreferences.Editor = apply { if (key != null) removals.add(key) }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                staged.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }
}
