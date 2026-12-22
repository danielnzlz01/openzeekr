package com.openzeekr.app.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Remembers user-chosen expanded/collapsed state for collapsible configuration drawers across
 * tab switches, fold/unfold posture changes, and process restarts.
 *
 * When a key has never been explicitly toggled by the user, callers provide a smart
 * `defaultExpanded` boolean (e.g. expanded while unconfigured, collapsed once set up).
 * As soon as the user taps a drawer, their explicit preference is stored in SharedPreferences
 * and takes precedence on subsequent renders.
 */
class UiCollapseStore private constructor(private val prefs: SharedPreferences) {

    private val _overrides = MutableStateFlow(loadAll())
    val overrides: StateFlow<Map<String, Boolean>> = _overrides.asStateFlow()

    private fun loadAll(): Map<String, Boolean> = buildMap {
        for ((k, v) in prefs.all) {
            if (v is Boolean) put(k, v)
        }
    }

    fun isExpanded(key: String, defaultExpanded: Boolean): Boolean =
        resolveExpanded(_overrides.value, key, defaultExpanded)

    fun reload() {
        _overrides.value = loadAll()
    }

    fun setExpanded(key: String, expanded: Boolean) {
        prefs.edit().putBoolean(key, expanded).apply()
        _overrides.value = _overrides.value + (key to expanded)
    }

    fun toggle(key: String, defaultExpanded: Boolean): Boolean {
        val next = !isExpanded(key, defaultExpanded)
        setExpanded(key, next)
        return next
    }

    companion object {
        private const val PREFS_NAME = "openzeekr_ui_collapse_v1"

        @Volatile
        private var instance: UiCollapseStore? = null

        fun get(context: Context): UiCollapseStore =
            instance ?: synchronized(this) {
                instance ?: UiCollapseStore(
                    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                ).also { instance = it }
            }

        /** Pure resolution helper (unit-testable without Android framework). */
        fun resolveExpanded(
            overrides: Map<String, Boolean>,
            key: String,
            defaultExpanded: Boolean,
        ): Boolean = overrides[key] ?: defaultExpanded

        // Stable section keys
        const val KEY_SEC_SENTRY_ZONES = "sec_sentry_zones"
        const val KEY_PROX_ZONES = "key_prox_zones"
        const val KEY_SEC_BT_SENTRY_CFG = "sec_bt_sentry_cfg"
        const val KEY_SEC_NTFY_CONN = "sec_ntfy_conn"
        const val KEY_SEC_NTFY_STORAGE = "sec_ntfy_storage"
        const val KEY_SEC_DETER_CFG = "sec_deter_cfg"
        const val KEY_AUTO_VALET_CFG = "auto_valet_cfg"
        const val KEY_AUTO_RTD_VENT = "auto_rtd_vent"
        const val KEY_AUTO_RTD_HEAT = "auto_rtd_heat"
        const val KEY_AUTO_RTD_STEER = "auto_rtd_steer"
        const val KEY_AUTO_RTD_MASSAGE = "auto_rtd_massage"
        const val KEY_AUTO_SUNSHADE_CLOUDY = "auto_sunshade_cloudy"
        const val KEY_AUTO_SUNSHADE_OFFSETS = "auto_sunshade_offsets"
        const val KEY_AUTO_SUNSHADE_MANUAL = "auto_sunshade_manual"
        const val KEY_AUTO_OVERHEAT_TUNING = "auto_overheat_tuning"
        const val KEY_TRACK_DRAIN_CFG = "track_drain_cfg"
        const val KEY_TRACK_DRAIN_HISTORY = "track_drain_history"
        const val KEY_TRACK_TRIPS_LOG = "track_trips_log"
        const val KEY_TRACK_CHARGES_LOG = "track_charges_log"
        const val KEY_TRACK_RANGE_ESTIMATOR = "track_range_estimator"
        const val KEY_TRACK_RANGE_MODEL = "track_range_model"
        const val KEY_SEC_NTFY_GALLERY = "sec_ntfy_gallery"
        const val KEY_AA_WHAT_IT_DOES = "aa_what_it_does"
        const val KEY_AA_SETUP_CARD = "aa_setup_card"
        const val KEY_AA_WHUD_GEOM = "aa_whud_geom"
        const val KEY_AA_WHUD_VISUAL = "aa_whud_visual"
        const val KEY_AA_WHUD_RADXA = "aa_whud_radxa"
        const val KEY_AA_DIAG_LOG = "aa_diag_log"
        const val KEY_CLIMATE_HOLD_CFG = "climate_hold_cfg"
        const val KEY_SETTINGS_CAR_ASSETS = "settings_car_assets"
        const val KEY_SETTINGS_DRIVE_BACKUP = "settings_drive_backup"
        const val KEY_SETTINGS_DIAGNOSTICS = "settings_diagnostics"
        const val KEY_TRACK_FREQ_SPOTS = "track_freq_spots"
        const val KEY_LOC_SPOT_MEMO = "loc_spot_memo"
        const val KEY_LOC_RECENT_STOPS = "loc_recent_stops"
    }
}

/**
 * Composable helper that reads and updates [UiCollapseStore] for [key], falling back to
 * [defaultExpanded] until the user explicitly toggles the drawer.
 */
@Composable
fun rememberPersistentExpanded(
    key: String,
    defaultExpanded: Boolean,
): Pair<Boolean, () -> Unit> {
    val ctx = LocalContext.current
    val store = remember(ctx) { UiCollapseStore.get(ctx) }
    val overrides by store.overrides.collectAsState()
    val expanded = UiCollapseStore.resolveExpanded(overrides, key, defaultExpanded)
    return expanded to { store.toggle(key, defaultExpanded) }
}

/**
 * Shared inline collapsible drawer backed by [UiCollapseStore]. Shows a crisp title + live
 * compact summary + animated chevron so secondary settings stay tucked away yet readable at a
 * glance across both Studio and Classic themes.
 */
@Composable
fun PersistentCollapsibleDrawer(
    storageKey: String,
    title: String,
    summary: String,
    defaultExpanded: Boolean = false,
    modifier: Modifier = Modifier,
    summaryColor: Color = Brand.accent,
    content: @Composable () -> Unit,
) {
    val (expanded, onToggle) = rememberPersistentExpanded(storageKey, defaultExpanded)
    CollapsibleDrawerShell(
        title = title,
        summary = summary,
        expanded = expanded,
        onToggle = onToggle,
        modifier = modifier,
        summaryColor = summaryColor,
        content = content,
    )
}

@Composable
fun CollapsibleDrawerShell(
    title: String,
    summary: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    summaryColor: Color = Brand.accent,
    content: @Composable () -> Unit,
) {
    val chevronDeg by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "drawer_chevron",
    )
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Brand.surface2)
                .border(
                    1.dp,
                    if (expanded) Brand.accent.copy(alpha = 0.45f) else Brand.cardBorder,
                    RoundedCornerShape(12.dp),
                )
                .clickable(onClick = onToggle)
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    fontSize = 12.5.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Brand.text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (summary.isNotBlank()) {
                    Text(
                        text = summary,
                        fontSize = 11.5.sp,
                        lineHeight = 15.sp,
                        color = summaryColor,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Icon(
                imageVector = Icons.Filled.ExpandMore,
                contentDescription = null,
                tint = if (expanded) Brand.accent else Brand.muted,
                modifier = Modifier
                    .size(20.dp)
                    .rotate(chevronDeg),
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                content()
            }
        }
    }
}
