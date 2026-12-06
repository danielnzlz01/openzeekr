package com.openzeekr.app.foldable

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.R
import com.openzeekr.app.ui.theme.Brand

/** Generic tab descriptor passed from `AppRoot` so the rail never couples to private `Tab`. */
data class FoldableNavItem<T>(
    val id: T,
    val label: String,
    val icon: ImageVector,
    val attention: Boolean = false,
)

/**
 * Sleek left-edge Navigation Rail used when unfolded (`>= 600 dp`) in both Studio and Classic
 * looks. Vertically scrollable so all 10–11 tabs fit cleanly in portrait, landscape, or larger
 * display scaling without ever hiding tabs behind horizontal scroll chevrons.
 */
@Composable
fun <T> FoldableNavRail(
    items: List<FoldableNavItem<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = Brand.isStudio
    val railBg = if (studio) Brand.surface else MaterialTheme.colorScheme.surface
    Row(modifier.fillMaxHeight()) {
        Column(
            modifier = Modifier
                .width(FoldableMetrics.RAIL_WIDTH_DP.dp)
                .fillMaxHeight()
                .background(railBg)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 5.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items.forEach { item ->
                val isSelected = item.id == selected
                if (studio) {
                    val tint = if (isSelected) Brand.text else Brand.muted
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .selectable(selected = isSelected, role = Role.Tab) { onSelect(item.id) }
                            .padding(vertical = 5.dp, horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = 56.dp, height = 30.dp)
                                .clip(RoundedCornerShape(15.dp))
                                .background(if (isSelected) Brand.surface2 else Color.Transparent),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(item.icon, contentDescription = item.label, tint = tint, modifier = Modifier.size(22.dp))
                            if (item.attention) {
                                Box(
                                    Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(top = 3.dp, end = 11.dp)
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(Brand.accent),
                                )
                            }
                        }
                        Text(
                            text = item.label,
                            color = tint,
                            fontSize = 10.5.sp,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        )
                    }
                } else {
                    val tint = if (isSelected) Brand.accent else Brand.muted
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (isSelected) Brand.accent.copy(alpha = 0.12f) else Color.Transparent)
                            .selectable(selected = isSelected, role = Role.Tab) { onSelect(item.id) }
                            .padding(vertical = 7.dp, horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(item.icon, contentDescription = item.label, tint = tint, modifier = Modifier.size(22.dp))
                            if (item.attention) {
                                Box(
                                    Modifier
                                        .align(Alignment.TopEnd)
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(Brand.accent),
                                )
                            }
                        }
                        Text(
                            text = item.label,
                            color = tint,
                            fontSize = 10.sp,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    }
                }
            }
        }
        Box(
            Modifier
                .fillMaxHeight()
                .width(1.dp)
                .background(Brand.line),
        )
    }
}

/**
 * Dual-Pane unfolded Cockpit layout for the Vehicle home tab:
 *  - **Left pane (52%):** Upstream `VehicleScreen` at natural phone-like width (~340 dp) so the
 *    3D car hero, slide-to-lock, and quick controls stay crisp with zero upstream edits.
 *  - **Right pane (48%):** Switchable live companion (`Telemetry` default, `Security`, `Parking`,
 *    `Automations`) with an expand button to open that section full-width on the rail.
 */
@Composable
fun FoldableDualPaneVehicle(
    companionPane: CompanionPane,
    onSelectCompanion: (CompanionPane) -> Unit,
    onExpandCompanion: (CompanionPane) -> Unit,
    vehicleContent: @Composable (Modifier) -> Unit,
    companionContent: @Composable (CompanionPane, Modifier) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        if (maxWidth.value.toInt() < FoldableMetrics.DUAL_PANE_CONTENT_DP) {
            vehicleContent(Modifier.fillMaxSize())
            return@BoxWithConstraints
        }
        Row(Modifier.fillMaxSize()) {
            Box(
                Modifier
                    .weight(0.52f)
                    .fillMaxHeight(),
            ) {
                vehicleContent(Modifier.fillMaxSize())
            }
            Box(
                Modifier
                    .fillMaxHeight()
                    .width(1.dp)
                    .background(Brand.line),
            )
            Column(
                Modifier
                    .weight(0.48f)
                    .fillMaxHeight(),
            ) {
                CompanionSwitcherBar(
                    selected = companionPane,
                    onSelect = onSelectCompanion,
                    onExpand = { onExpandCompanion(companionPane) },
                )
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    companionContent(companionPane, Modifier.fillMaxSize())
                }
            }
        }
    }
}

@Composable
private fun CompanionSwitcherBar(
    selected: CompanionPane,
    onSelect: (CompanionPane) -> Unit,
    onExpand: () -> Unit,
) {
    val studio = Brand.isStudio
    val barBg = if (studio) Brand.bg else MaterialTheme.colorScheme.surface
    Column(Modifier.fillMaxWidth().background(barBg)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CompanionPane.entries.forEach { pane ->
                    val on = pane == selected
                    val bg = when {
                        on && studio -> Brand.accent.copy(alpha = 0.16f)
                        on -> Brand.accent.copy(alpha = 0.18f)
                        studio -> Brand.surface
                        else -> MaterialTheme.colorScheme.surfaceVariant
                    }
                    val borderColor = if (on) Brand.accent.copy(alpha = 0.55f) else Brand.line
                    val fg = if (on) Brand.accent else Brand.muted
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(bg)
                            .border(1.dp, borderColor, RoundedCornerShape(14.dp))
                            .selectable(selected = on, role = Role.Tab) { onSelect(pane) }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(pane.labelRes),
                            fontSize = 11.5.sp,
                            fontWeight = if (on) FontWeight.Bold else FontWeight.Medium,
                            color = fg,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onExpand),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.OpenInFull,
                    contentDescription = stringResource(R.string.foldable_expand_pane_cd),
                    tint = Brand.muted,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(Brand.line),
        )
    }
}

/**
 * Centers narrow single-column upstream screens (`Settings`, `Schedule`, `Key`, `Updates`,
 * `Android Auto`) at a comfortable readable max width when unfolded, while giving full width
 * to maps, dual-pane cockpit, and 2-column fork bento screens.
 */
@Composable
fun FoldableReadableContainer(
    fullWidth: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    if (fullWidth) {
        Box(modifier.fillMaxSize()) {
            content(Modifier.fillMaxSize())
        }
    } else {
        Box(
            modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Box(
                Modifier
                    .widthIn(max = FoldableMetrics.READABLE_MAX_WIDTH_DP.dp)
                    .fillMaxSize(),
            ) {
                content(Modifier.fillMaxSize())
            }
        }
    }
}
