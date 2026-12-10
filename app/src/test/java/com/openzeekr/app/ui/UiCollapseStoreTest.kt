package com.openzeekr.app.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiCollapseStoreTest {

    @Test
    fun resolveExpandedUsesSmartDefaultWhenUnset() {
        val empty = emptyMap<String, Boolean>()
        assertTrue(UiCollapseStore.resolveExpanded(empty, UiCollapseStore.KEY_SEC_SENTRY_ZONES, defaultExpanded = true))
        assertFalse(UiCollapseStore.resolveExpanded(empty, UiCollapseStore.KEY_SEC_SENTRY_ZONES, defaultExpanded = false))
    }

    @Test
    fun resolveExpandedPrefersExplicitUserOverrideOverSmartDefault() {
        val overrides = mapOf(
            UiCollapseStore.KEY_SEC_SENTRY_ZONES to true,
            UiCollapseStore.KEY_AA_SETUP_CARD to false,
        )
        assertTrue(UiCollapseStore.resolveExpanded(overrides, UiCollapseStore.KEY_SEC_SENTRY_ZONES, defaultExpanded = false))
        assertFalse(UiCollapseStore.resolveExpanded(overrides, UiCollapseStore.KEY_AA_SETUP_CARD, defaultExpanded = true))
    }

    @Test
    fun allSectionKeysAreUnique() {
        val keys = listOf(
            UiCollapseStore.KEY_SEC_SENTRY_ZONES,
            UiCollapseStore.KEY_PROX_ZONES,
            UiCollapseStore.KEY_SEC_BT_SENTRY_CFG,
            UiCollapseStore.KEY_SEC_NTFY_CONN,
            UiCollapseStore.KEY_SEC_NTFY_STORAGE,
            UiCollapseStore.KEY_SEC_DETER_CFG,
            UiCollapseStore.KEY_AUTO_VALET_CFG,
            UiCollapseStore.KEY_AUTO_RTD_VENT,
            UiCollapseStore.KEY_AUTO_RTD_HEAT,
            UiCollapseStore.KEY_AUTO_RTD_STEER,
            UiCollapseStore.KEY_AUTO_RTD_MASSAGE,
            UiCollapseStore.KEY_AUTO_SUNSHADE_CLOUDY,
            UiCollapseStore.KEY_AUTO_SUNSHADE_OFFSETS,
            UiCollapseStore.KEY_AUTO_OVERHEAT_TUNING,
            UiCollapseStore.KEY_TRACK_DRAIN_CFG,
            UiCollapseStore.KEY_AA_SETUP_CARD,
            UiCollapseStore.KEY_AA_WHUD_GEOM,
            UiCollapseStore.KEY_AA_WHUD_VISUAL,
            UiCollapseStore.KEY_AA_DIAG_LOG,
            UiCollapseStore.KEY_CLIMATE_HOLD_CFG,
            UiCollapseStore.KEY_SETTINGS_CAR_ASSETS,
            UiCollapseStore.KEY_SETTINGS_DRIVE_BACKUP,
            UiCollapseStore.KEY_SETTINGS_DIAGNOSTICS,
        )
        assertTrue("Duplicate collapse keys found", keys.size == keys.toSet().size)
    }
}
