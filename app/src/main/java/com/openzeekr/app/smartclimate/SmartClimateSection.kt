package com.openzeekr.app.smartclimate

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AcUnit
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Whatshot
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.Deps
import com.openzeekr.app.R
import com.openzeekr.app.ui.StudioSlider
import com.openzeekr.app.ui.cardSurface
import com.openzeekr.app.ui.theme.Brand
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/**
 * In-app control card inside the Climate bottom sheet for Adaptive "Hold Until In Car"
 * (`16 °C -> 20 °C` cool hold & `28 °C -> target` heat hold).
 */
@Composable
fun SmartClimateSection(
    deps: Deps,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val store = remember(context) { SmartClimateStore.get(context) }
    val cfg by store.state.collectAsState()
    val caps by deps.capabilities.state.collectAsState()

    val targetStr = SmartClimateStore.formatCompactTemp(cfg.targetTempC)
    val isActive = cfg.activeMode != SmartClimateStore.Mode.OFF
    val summaryText = cfg.lastSummary.ifBlank {
        stringResource(R.string.smart_climate_status_idle, targetStr)
    }

    val containerMod = if (Brand.isStudio) {
        modifier.fillMaxWidth().cardSurface().padding(16.dp)
    } else {
        val shape = RoundedCornerShape(22.dp)
        modifier.fillMaxWidth()
            .clip(shape)
            .background(Color(0xFF141A1E))
            .border(1.dp, Brand.line, shape)
            .padding(16.dp)
    }

    Column(containerMod, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                stringResource(R.string.smart_climate_title),
                fontFamily = Brand.display,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = Brand.text,
            )
            Text(
                stringResource(R.string.smart_climate_subtitle),
                fontSize = 12.sp,
                color = Brand.muted,
            )
        }

        // Status banner
        Box(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(if (isActive) Brand.tint(Brand.accent) else Brand.surface2)
                .padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            Text(
                summaryText,
                fontSize = 12.5.sp,
                fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                color = if (isActive) Brand.accent else Brand.text,
            )
        }

        // Primary action pills: Hold Cool, Hold Heat, or Stop
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HoldPill(
                icon = Icons.Filled.AcUnit,
                label = stringResource(R.string.smart_climate_cool_btn, targetStr),
                active = cfg.activeMode == SmartClimateStore.Mode.COOL,
                color = Brand.accent,
                onColor = Brand.onAccent,
                modifier = Modifier.weight(1f),
                onClick = { SmartClimateWorker.toggleMode(context, SmartClimateStore.Mode.COOL) },
            )
            HoldPill(
                icon = Icons.Filled.Whatshot,
                label = stringResource(R.string.smart_climate_heat_btn, targetStr),
                active = cfg.activeMode == SmartClimateStore.Mode.HEAT,
                color = Brand.energy,
                onColor = Brand.onEnergy,
                modifier = Modifier.weight(1f),
                onClick = { SmartClimateWorker.toggleMode(context, SmartClimateStore.Mode.HEAT) },
            )
        }

        if (isActive) {
            val timeFmt = remember { DateTimeFormatter.ofPattern("HH:mm", Locale.US) }
            HoldPill(
                icon = Icons.Filled.Stop,
                label = stringResource(R.string.smart_climate_stop_btn),
                active = true,
                color = Brand.crit,
                onColor = Brand.onCrit,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    val nowStr = LocalTime.now().format(timeFmt)
                    SmartClimateWorker.stopHold(
                        context = context,
                        sendAcOff = true,
                        reasonSummary = context.getString(R.string.smart_climate_status_stopped_user, nowStr),
                    )
                },
            )
        }

        val holdSummary = if (caps.seatCool && cfg.driverSeatVentOnCool) {
            stringResource(R.string.smart_climate_drawer_summary_vent_fmt, targetStr, cfg.maxHoldMinutes)
        } else {
            stringResource(R.string.smart_climate_drawer_summary_fmt, targetStr, cfg.maxHoldMinutes)
        }

        com.openzeekr.app.ui.PersistentCollapsibleDrawer(
            storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_CLIMATE_HOLD_CFG,
            title = stringResource(R.string.smart_climate_drawer_title),
            summary = holdSummary,
            defaultExpanded = false,
        ) {
            // Comfort target slider (18.0 .. 26.0 °C in 0.5 °C steps -> 15 intermediate steps)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        stringResource(R.string.smart_climate_target_label),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Brand.text,
                    )
                    Text(
                        "$targetStr °C",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = Brand.accent,
                    )
                }
                Text(
                    stringResource(R.string.smart_climate_target_sub, targetStr),
                    fontSize = 11.5.sp,
                    color = Brand.muted,
                )
                StudioSlider(
                    value = cfg.targetTempC.toFloat(),
                    onValueChange = { v ->
                        store.update { it.copy(targetTempC = v.toDouble()) }
                    },
                    onValueChangeFinished = {
                        SmartClimateWorker.refreshSurfaces(context)
                    },
                    valueRange = 18f..26f,
                    steps = 15,
                )
            }

            // Max hold duration slider (15 .. 90 min in 15-min steps -> 4 intermediate steps)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        stringResource(R.string.smart_climate_max_hold_label),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Brand.text,
                    )
                    Text(
                        stringResource(R.string.smart_climate_max_hold_fmt, cfg.maxHoldMinutes),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Brand.muted,
                    )
                }
                StudioSlider(
                    value = cfg.maxHoldMinutes.toFloat(),
                    onValueChange = { v ->
                        val snapped = ((v / 15f).roundToInt() * 15).coerceIn(15, 90)
                        store.update { it.copy(maxHoldMinutes = snapped) }
                    },
                    valueRange = 15f..90f,
                    steps = 4,
                )
            }

            if (caps.seatCool) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.smart_climate_seat_vent_label),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Brand.text,
                        )
                        Text(
                            stringResource(R.string.smart_climate_seat_vent_sub),
                            fontSize = 11.5.sp,
                            color = Brand.muted,
                        )
                    }
                    Switch(
                        checked = cfg.driverSeatVentOnCool,
                        onCheckedChange = { checked ->
                            store.update { it.copy(driverSeatVentOnCool = checked) }
                        },
                        colors = SwitchDefaults.colors(checkedTrackColor = Brand.accent),
                    )
                }
            }

            Text(
                stringResource(R.string.smart_climate_lock_hint),
                fontSize = 11.sp,
                color = Brand.muted,
            )
        }
    }
}

@Composable
private fun HoldPill(
    icon: ImageVector,
    label: String,
    active: Boolean,
    color: Color,
    onColor: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    val tint = if (active) onColor else color
    Row(
        modifier.heightIn(min = 44.dp)
            .clip(shape)
            .background(if (active) color else Color.Transparent)
            .border(1.5.dp, color, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp))
        Text(
            label,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
