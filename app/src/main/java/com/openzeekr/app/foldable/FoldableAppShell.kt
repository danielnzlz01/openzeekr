package com.openzeekr.app.foldable

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
    val sectionBreakBefore: Boolean = false,
)

/**
 * Sleek left-edge Navigation Rail used when unfolded (`>= 600 dp`) in both Studio and Classic
 * looks. In Studio, renders as a floating rounded card (`22 dp` corners) matching `StudioCard`
 * instead of a harsh full-height wireframe strip, with a subtle group divider separating daily
 * driving tabs from setup/system tabs.
 */
@Composable
fun <T> FoldableNavRail(
    items: List<FoldableNavItem<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = Brand.isStudio
    if (studio) {
        val shape = RoundedCornerShape(22.dp)
        Box(
            modifier = modifier
                .fillMaxHeight()
                .padding(start = 8.dp, top = 4.dp, bottom = 10.dp),
        ) {
            Column(
                modifier = Modifier
                    .width(FoldableMetrics.RAIL_WIDTH_DP.dp)
                    .fillMaxHeight()
                    .clip(shape)
                    .background(Brand.surface)
                    .border(1.dp, Brand.cardBorder, shape)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 4.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items.forEach { item ->
                    if (item.sectionBreakBefore) {
                        Box(
                            Modifier
                                .padding(vertical = 5.dp)
                                .width(28.dp)
                                .height(1.dp)
                                .background(Brand.line),
                        )
                    }
                    val isSelected = item.id == selected
                    val tint = if (isSelected) Brand.text else Brand.muted
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .selectable(selected = isSelected, role = Role.Tab) { onSelect(item.id) }
                            .padding(vertical = 4.dp, horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = 48.dp, height = 28.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (isSelected) Brand.surface2 else Color.Transparent),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                item.icon,
                                contentDescription = item.label,
                                tint = tint,
                                modifier = Modifier.size(20.dp),
                            )
                            if (item.attention) {
                                Box(
                                    Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(top = 3.dp, end = 9.dp)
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
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        )
                    }
                }
            }
        }
    } else {
        Row(modifier.fillMaxHeight()) {
            Column(
                modifier = Modifier
                    .width(FoldableMetrics.RAIL_WIDTH_DP.dp)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.surface)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 4.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items.forEach { item ->
                    if (item.sectionBreakBefore) {
                        Box(
                            Modifier
                                .padding(vertical = 4.dp)
                                .width(28.dp)
                                .height(1.dp)
                                .background(Brand.line),
                        )
                    }
                    val isSelected = item.id == selected
                    val tint = if (isSelected) Brand.accent else Brand.muted
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isSelected) Brand.accent.copy(alpha = 0.13f) else Color.Transparent)
                            .selectable(selected = isSelected, role = Role.Tab) { onSelect(item.id) }
                            .padding(vertical = 6.dp, horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                item.icon,
                                contentDescription = item.label,
                                tint = tint,
                                modifier = Modifier.size(20.dp),
                            )
                            if (item.attention) {
                                Box(
                                    Modifier
                                        .align(Alignment.TopEnd)
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(Brand.accent),
                                )
                            }
                        }
                        Text(
                            text = item.label,
                            color = tint,
                            fontSize = 9.5.sp,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        )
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
}

/**
 * Dual-Pane unfolded Cockpit layout for the Vehicle home tab:
 *  - **Left pane (54%):** Upstream `VehicleScreen` with enough width (~340–360 dp) so the 3D car
 *    hero, `Slide to unlock`, and single-row quick action pills stay crisp with zero truncation.
 *  - **Right pane (46%):** Switchable live companion (`Telemetry` default, `Security`, `Location`,
 *    `Auto`) with a floating segmented control, smooth crossfade, and one-tap full-width expand.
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
        val studio = Brand.isStudio
        Row(Modifier.fillMaxSize()) {
            Box(
                Modifier
                    .weight(0.54f)
                    .fillMaxHeight(),
            ) {
                CompositionLocalProvider(LocalInDualPaneCockpit provides true) {
                    vehicleContent(Modifier.fillMaxSize())
                }
            }
            if (!studio) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .width(1.dp)
                        .background(Brand.line),
                )
            } else {
                Spacer(Modifier.width(2.dp))
            }
            Column(
                Modifier
                    .weight(0.46f)
                    .fillMaxHeight(),
            ) {
                CompanionSwitcherBar(
                    selected = companionPane,
                    onSelect = onSelectCompanion,
                    onExpand = { onExpandCompanion(companionPane) },
                )
                AnimatedContent(
                    targetState = companionPane,
                    transitionSpec = {
                        fadeIn(animationSpec = tween(180)) togetherWith fadeOut(animationSpec = tween(140))
                    },
                    label = "companion_pane",
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) { pane ->
                    companionContent(pane, Modifier.fillMaxSize())
                }
            }
        }
    }
}

/**
 * Floating segmented companion bar: active segment displays icon + full title in an elevated
 * capsule while inactive segments show compact icon buttons — fits all 4 cleanly in EN & ES
 * without horizontal scrolling or text truncation.
 */
@Composable
private fun CompanionSwitcherBar(
    selected: CompanionPane,
    onSelect: (CompanionPane) -> Unit,
    onExpand: () -> Unit,
) {
    val studio = Brand.isStudio
    val capsuleBg = if (studio) Brand.surface else MaterialTheme.colorScheme.surfaceVariant
    val capsuleBorder = if (studio) Brand.cardBorder else Brand.line
    val capsuleShape = RoundedCornerShape(18.dp)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(capsuleShape)
                .background(capsuleBg)
                .border(1.dp, capsuleBorder, capsuleShape)
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CompanionPane.entries.forEach { pane ->
                val on = pane == selected
                val label = stringResource(pane.labelRes)
                val pillShape = RoundedCornerShape(14.dp)
                val bg = if (on) Brand.accent.copy(alpha = 0.16f) else Color.Transparent
                val fg = if (on) Brand.accent else Brand.muted
                Row(
                    modifier = Modifier
                        .then(if (on) Modifier.weight(1f) else Modifier)
                        .height(32.dp)
                        .clip(pillShape)
                        .background(bg)
                        .then(
                            if (on) Modifier.border(1.dp, Brand.accent.copy(alpha = 0.45f), pillShape)
                            else Modifier,
                        )
                        .semantics { contentDescription = label }
                        .selectable(selected = on, role = Role.Tab) { onSelect(pane) }
                        .padding(horizontal = if (on) 10.dp else 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = pane.icon,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(16.dp),
                    )
                    if (on) {
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = label,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = fg,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(capsuleBg)
                .border(1.dp, capsuleBorder, CircleShape)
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

/**
 * Unfolded `62% / 38%` layout for single-column upstream utility tabs (`Schedule`, `Key`,
 * `Updates`, `Android Auto`, `Settings`): keeps upstream buttons & cards at their natural ~400 dp
 * phone design width on the left while displaying a live [FoldableCarGlancePane] sidebar on the
 * right (zero edits to upstream screens).
 */
@Composable
fun FoldableUtilityWithGlance(
    mainContent: @Composable (Modifier) -> Unit,
    glanceContent: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        if (maxWidth.value.toInt() < FoldableMetrics.DUAL_PANE_CONTENT_DP) {
            mainContent(Modifier.fillMaxSize())
            return@BoxWithConstraints
        }
        val studio = Brand.isStudio
        Row(Modifier.fillMaxSize()) {
            Box(
                Modifier
                    .weight(0.62f)
                    .fillMaxHeight(),
            ) {
                mainContent(Modifier.fillMaxSize())
            }
            if (!studio) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .width(1.dp)
                        .background(Brand.line),
                )
            } else {
                Spacer(Modifier.width(2.dp))
            }
            Box(
                Modifier
                    .weight(0.38f)
                    .fillMaxHeight(),
            ) {
                glanceContent(Modifier.fillMaxSize())
            }
        }
    }
}

/**
 * Clean weighted two-pane split for full-width tabs that split cleanly into independent scrollable
 * left/right panes (e.g. Security: Sentry Guard & Exclusion Zones on left, Camera Snapshots &
 * Exterior Deterrence immediately visible on right).
 */
@Composable
fun FoldableTwoPaneSplit(
    leftWeight: Float,
    rightWeight: Float,
    leftContent: @Composable (Modifier) -> Unit,
    rightContent: @Composable (Modifier) -> Unit,
    fallbackSinglePane: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        if (maxWidth.value.toInt() < FoldableMetrics.DUAL_PANE_CONTENT_DP) {
            fallbackSinglePane(Modifier.fillMaxSize())
            return@BoxWithConstraints
        }
        val studio = Brand.isStudio
        Row(Modifier.fillMaxSize()) {
            Box(
                Modifier
                    .weight(leftWeight)
                    .fillMaxHeight(),
            ) {
                leftContent(Modifier.fillMaxSize())
            }
            if (!studio) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .width(1.dp)
                        .background(Brand.line),
                )
            } else {
                Spacer(Modifier.width(2.dp))
            }
            Box(
                Modifier
                    .weight(rightWeight)
                    .fillMaxHeight(),
            ) {
                rightContent(Modifier.fillMaxSize())
            }
        }
    }
}
