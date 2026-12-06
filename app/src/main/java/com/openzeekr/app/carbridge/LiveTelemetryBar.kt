package com.openzeekr.app.carbridge

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.R
import com.openzeekr.app.ui.theme.Brand

/**
 * Compact action bar at the top of [com.openzeekr.app.ui.VehicleScreen]:
 *  - Compact `Telemetry →` shortcut pill (green dot when a fresh car snapshot is loaded; opens the
 *    dedicated Telemetry tab without auto-firing any `ntfy` call)
 *  - `Close & Secure All`
 *  - `Find (Flash)`
 *  - `Car Actions` (opens local-first [CarQuickActionsSheet] for ECARX toggles)
 *
 * Detailed live ECARX data (temps, windows, sunshade, doors, seats, lights, powertrain, USB)
 * lives cleanly in [TelemetryScreen].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LiveTelemetryBar(
    ntfyConfigured: Boolean,
    liveStatus: CarLiveStatus?,
    securingAll: Boolean,
    findingLights: Boolean,
    onOpenTelemetry: () -> Unit,
    onSecureAll: () -> Unit,
    onFindLights: () -> Unit,
    onQuickActionResult: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val inDualPane = com.openzeekr.app.foldable.LocalInDualPaneCockpit.current
    var showQuickActions by remember { mutableStateOf(false) }
    val nowMs = System.currentTimeMillis()
    val fresh = ntfyConfigured && liveStatus != null && liveStatus.isFresh(nowMs)
    val pillColor = if (fresh) Brand.good else Brand.muted
    val pillLabel = if (fresh) {
        stringResource(R.string.live_dash_pill_telemetry_live)
    } else {
        stringResource(R.string.live_dash_pill_telemetry)
    }
    val pillTextSize = if (inDualPane) 11.sp else 11.5.sp
    val pillPadH = if (inDualPane) 8.dp else 10.dp
    val barPadH = if (inDualPane) 10.dp else 14.dp
    val gap = if (inDualPane) 5.dp else 6.dp

    FlowRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = barPadH, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(gap),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (ntfyConfigured && !inDualPane) {
            Text(
                text = pillLabel,
                fontSize = pillTextSize,
                fontWeight = FontWeight.SemiBold,
                color = pillColor,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(pillColor.copy(alpha = 0.14f))
                    .border(1.dp, pillColor.copy(alpha = 0.45f), CircleShape)
                    .clickable(onClick = onOpenTelemetry)
                    .padding(horizontal = pillPadH, vertical = 4.dp),
            )
        }
        Text(
            text = if (securingAll) "…" else stringResource(R.string.car_action_secure_all_btn),
            fontSize = pillTextSize,
            fontWeight = FontWeight.SemiBold,
            color = Brand.accent,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier
                .clip(CircleShape)
                .background(Brand.accent.copy(alpha = 0.12f))
                .border(1.dp, Brand.accent.copy(alpha = 0.4f), CircleShape)
                .clickable(enabled = !securingAll, onClick = onSecureAll)
                .padding(horizontal = pillPadH, vertical = 4.dp),
        )
        Text(
            text = if (findingLights) "…" else stringResource(R.string.car_action_find_lights_btn),
            fontSize = pillTextSize,
            fontWeight = FontWeight.SemiBold,
            color = Brand.energy,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier
                .clip(CircleShape)
                .background(Brand.energy.copy(alpha = 0.12f))
                .border(1.dp, Brand.energy.copy(alpha = 0.4f), CircleShape)
                .clickable(enabled = !findingLights, onClick = onFindLights)
                .padding(horizontal = pillPadH, vertical = 4.dp),
        )
        if (ntfyConfigured) {
            Text(
                text = stringResource(R.string.car_quick_actions_pill),
                fontSize = pillTextSize,
                fontWeight = FontWeight.SemiBold,
                color = Brand.good,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(Brand.good.copy(alpha = 0.12f))
                    .border(1.dp, Brand.good.copy(alpha = 0.4f), CircleShape)
                    .clickable { showQuickActions = true }
                    .padding(horizontal = pillPadH, vertical = 4.dp),
            )
        }
    }

    if (showQuickActions) {
        CarQuickActionsSheet(
            onDismiss = { showQuickActions = false },
            onResult = onQuickActionResult,
        )
    }
}
