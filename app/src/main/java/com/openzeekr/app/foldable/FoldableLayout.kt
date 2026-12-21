package com.openzeekr.app.foldable

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.R
import com.openzeekr.app.ui.StudioDivider
import com.openzeekr.app.ui.StudioSwitchRow
import com.openzeekr.app.ui.brandSwitchColors
import com.openzeekr.app.ui.theme.Brand
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** True when rendering inside the Dual-Pane Vehicle Cockpit (so fork bars can omit redundant shortcuts). */
val LocalInDualPaneCockpit = compositionLocalOf { false }

/** Companion panes available alongside the Vehicle cockpit on unfolded foldables / tablets. */
enum class CompanionPane(
    val wire: String,
    @StringRes val labelRes: Int,
    val icon: ImageVector,
) {
    TELEMETRY("telemetry", R.string.foldable_companion_telemetry, Icons.Filled.Speed),
    SECURITY("security", R.string.foldable_companion_security, Icons.Filled.Shield),
    PARKING("parking", R.string.foldable_companion_parking, Icons.Filled.LocationOn),
    AUTOMATIONS("automations", R.string.foldable_companion_automations, Icons.Filled.AutoAwesome),
    ;

    companion object {
        fun fromWire(raw: String?): CompanionPane =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: TELEMETRY
    }
}

/** Pure adaptive layout decision snapshot (unit-tested without Robolectric). */
data class FoldableLayoutState(
    val screenWidthDp: Int,
    val useExpandedChrome: Boolean,
    val useDualPaneVehicle: Boolean,
    val contentWidthEstimateDp: Int,
)

/**
 * Pure breakpoint math for foldable inner screens (e.g. Galaxy Z Fold ~670–760 dp unfolded)
 * vs. cover screens (~360–410 dp) and Android multi-window split-screen.
 */
object FoldableMetrics {
    const val EXPANDED_SCREEN_DP = 600
    const val RAIL_WIDTH_DP = 70
    const val DUAL_PANE_CONTENT_DP = 560
    const val TWO_COLUMN_PANE_DP = 540
    const val READABLE_MAX_WIDTH_DP = 620

    fun computeLayoutState(
        screenWidthDp: Int,
        userEnabled: Boolean,
    ): FoldableLayoutState {
        val expanded = userEnabled && screenWidthDp >= EXPANDED_SCREEN_DP
        val contentEstimate = if (expanded) (screenWidthDp - RAIL_WIDTH_DP).coerceAtLeast(0) else screenWidthDp
        val dualPane = expanded && contentEstimate >= DUAL_PANE_CONTENT_DP
        return FoldableLayoutState(
            screenWidthDp = screenWidthDp,
            useExpandedChrome = expanded,
            useDualPaneVehicle = dualPane,
            contentWidthEstimateDp = contentEstimate,
        )
    }

    /**
     * Checks ACTUAL pane width (from `BoxWithConstraints`) so a screen automatically renders
     * 1-column inside a ~310 dp companion pane and expands to 2 columns when opened full-width.
     */
    fun shouldUseTwoColumns(
        paneWidthDp: Int,
        userEnabled: Boolean = true,
    ): Boolean = userEnabled && paneWidthDp >= TWO_COLUMN_PANE_DP

    /**
     * Tabs that benefit from full unfolded width (dual-pane cockpit, full-bleed map, or
     * 2-column fork bento grids). Other upstream single-column tabs are centered cleanly at
     * [READABLE_MAX_WIDTH_DP] so toggles/buttons don't stretch excessively.
     */
    fun usesFullWidthPane(tabName: String): Boolean = when (tabName) {
        "VEHICLE", "TELEMETRY", "PARKING", "SECURITY", "AUTOMATIONS", "TRACKERS" -> true
        else -> false
    }
}

data class FoldableUiConfig(
    val enabled: Boolean = true,
    val companionPane: CompanionPane = CompanionPane.TELEMETRY,
)

/** Dedicated fork-only SharedPreferences store for unfolded layout preferences. */
class FoldableUiStore private constructor(private val prefs: SharedPreferences) {

    private val _state = MutableStateFlow(read())
    val state: StateFlow<FoldableUiConfig> = _state.asStateFlow()

    fun current(): FoldableUiConfig = _state.value

    fun reload() {
        _state.value = read()
    }

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(K_ENABLED, enabled).apply()
        _state.value = _state.value.copy(enabled = enabled)
    }

    fun setCompanionPane(pane: CompanionPane) {
        prefs.edit().putString(K_COMPANION, pane.wire).apply()
        _state.value = _state.value.copy(companionPane = pane)
    }

    private fun read(): FoldableUiConfig = FoldableUiConfig(
        enabled = prefs.getBoolean(K_ENABLED, true),
        companionPane = CompanionPane.fromWire(prefs.getString(K_COMPANION, null)),
    )

    companion object {
        private const val PREFS_NAME = "foldable_ui_prefs"
        private const val K_ENABLED = "unfolded_layout_enabled"
        private const val K_COMPANION = "default_companion_pane"

        @Volatile
        private var instance: FoldableUiStore? = null

        fun get(context: Context): FoldableUiStore {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: FoldableUiStore(
                    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                ).also { instance = it }
            }
        }
    }
}

/** Reactive helper returning current foldable layout state for the active window width. */
@Composable
fun rememberFoldableLayoutState(): FoldableLayoutState {
    val ctx = LocalContext.current
    val store = remember(ctx) { FoldableUiStore.get(ctx) }
    val cfg by store.state.collectAsState()
    val widthDp = LocalConfiguration.current.screenWidthDp
    return remember(widthDp, cfg.enabled) {
        FoldableMetrics.computeLayoutState(widthDp, cfg.enabled)
    }
}

/**
 * Responsive 2-column masonry/bento layout that measures its OWN available width via
 * [BoxWithConstraints]. When wide (`>= 540 dp`) and enabled, distributes cards across two
 * balanced columns; when narrow (cover screen or right companion pane), stacks in 1 column.
 */
@Composable
fun AdaptiveTwoColumnGrid(
    items: List<@Composable () -> Unit>,
    modifier: Modifier = Modifier,
    spacing: Dp = 12.dp,
) {
    if (items.isEmpty()) return
    val ctx = LocalContext.current
    val cfg by remember(ctx) { FoldableUiStore.get(ctx).state }.collectAsState()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val twoCol = items.size >= 2 && FoldableMetrics.shouldUseTwoColumns(maxWidth.value.toInt(), cfg.enabled)
        if (!twoCol) {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(spacing),
            ) {
                items.forEach { item -> item() }
            }
        } else {
            val left = items.filterIndexed { idx, _ -> idx % 2 == 0 }
            val right = items.filterIndexed { idx, _ -> idx % 2 == 1 }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(spacing),
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(spacing),
                ) {
                    left.forEach { item -> item() }
                }
                Column(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(spacing),
                ) {
                    right.forEach { item -> item() }
                }
            }
        }
    }
}

/**
 * Places two related sections (e.g. Tier 4 Alarm and Tier 3 Alert deterrence blocks) side-by-side
 * when the local container is wide (`>= 540 dp`), or stacks them vertically when narrow.
 */
@Composable
fun AdaptiveSideBySidePair(
    first: @Composable () -> Unit,
    second: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    spacing: Dp = 14.dp,
    divider: (@Composable () -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val cfg by remember(ctx) { FoldableUiStore.get(ctx).state }.collectAsState()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val twoCol = FoldableMetrics.shouldUseTwoColumns(maxWidth.value.toInt(), cfg.enabled)
        if (!twoCol) {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(spacing),
            ) {
                first()
                divider?.invoke()
                second()
            }
        } else {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(spacing),
                verticalAlignment = Alignment.Top,
            ) {
                Column(Modifier.weight(1f)) { first() }
                Box(
                    Modifier
                        .fillMaxHeight()
                        .width(1.dp)
                        .background(Brand.line),
                )
                Column(Modifier.weight(1f)) { second() }
            }
        }
    }
}

/**
 * Places two independent cards side-by-side (`Row` of `weight(1f)`) when wide (`>= 540 dp`),
 * or stacks them vertically when narrow — ideal for height-matched card pairs on `Automations`
 * without forcing `IntrinsicSize.Min` or adding a divider between rounded cards.
 */
@Composable
fun AdaptivePairedRow(
    first: @Composable () -> Unit,
    second: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    spacing: Dp = 12.dp,
) {
    val ctx = LocalContext.current
    val cfg by remember(ctx) { FoldableUiStore.get(ctx).state }.collectAsState()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val twoCol = FoldableMetrics.shouldUseTwoColumns(maxWidth.value.toInt(), cfg.enabled)
        if (!twoCol) {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(spacing),
            ) {
                first()
                second()
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(spacing),
                verticalAlignment = Alignment.Top,
            ) {
                Box(Modifier.weight(1f)) { first() }
                Box(Modifier.weight(1f)) { second() }
            }
        }
    }
}

/**
 * True independent 2-column masonry container (`left` column + `right` column) when wide
 * (`>= 540 dp`), stacking `left` then `right` in a single column when narrow. Unlike
 * [AdaptivePairedRow], cards inside each column pack tightly with zero empty gap even when
 * cards expand/collapse to different heights.
 */
@Composable
fun AdaptiveTwoColumns(
    left: List<@Composable () -> Unit>,
    right: List<@Composable () -> Unit>,
    modifier: Modifier = Modifier,
    spacing: Dp = 12.dp,
) {
    val ctx = LocalContext.current
    val cfg by remember(ctx) { FoldableUiStore.get(ctx).state }.collectAsState()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val twoCol = FoldableMetrics.shouldUseTwoColumns(maxWidth.value.toInt(), cfg.enabled)
        if (!twoCol) {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(spacing),
            ) {
                left.forEach { it() }
                right.forEach { it() }
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(spacing),
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(spacing),
                ) {
                    left.forEach { it() }
                }
                Column(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(spacing),
                ) {
                    right.forEach { it() }
                }
            }
        }
    }
}

/**
 * Compact Appearance toggle allowing the user to enable/disable the unfolded dual-pane +
 * navigation rail layout anytime (works in both Studio and Classic Settings).
 */
@Composable
fun FoldableLayoutSettingsSection(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val store = remember(ctx) { FoldableUiStore.get(ctx) }
    val cfg by store.state.collectAsState()

    if (Brand.isStudio) {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            StudioDivider()
            StudioSwitchRow(
                title = stringResource(R.string.foldable_settings_title),
                subtitle = stringResource(R.string.foldable_settings_sub),
                checked = cfg.enabled,
                onCheckedChange = store::setEnabled,
            )
        }
    } else {
        Row(
            modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.foldable_settings_title),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = Brand.text,
                )
                Text(
                    stringResource(R.string.foldable_settings_sub),
                    fontSize = 11.5.sp,
                    color = Brand.muted,
                )
            }
            Switch(
                checked = cfg.enabled,
                onCheckedChange = store::setEnabled,
                colors = brandSwitchColors(Brand.accent),
            )
        }
    }
}
