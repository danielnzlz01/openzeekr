package com.openzeekr.app.carbridge

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.R
import com.openzeekr.app.ui.theme.Brand
import java.util.Locale

/**
 * Compact real-time telemetry header for [com.openzeekr.app.ui.VehicleScreen] backed by
 * `zeekr-shortcut-car`'s `ntfy` `status` ping.
 *
 * Shows a tappable `● Live (Car)` (green) or `● Cloud` (muted) pill plus live local ECARX pills
 * (cabin/outside temps, sunshade %, battery temp, Sentry tier, Valet badge, and open door warnings)
 * whenever the car replied within [CarLiveStatus.FRESH_WINDOW_MS].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LiveTelemetryBar(
    ntfyConfigured: Boolean,
    liveStatus: CarLiveStatus?,
    pinging: Boolean,
    securingAll: Boolean,
    findingLights: Boolean,
    onPingNow: () -> Unit,
    onSecureAll: () -> Unit,
    onFindLights: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val nowMs = System.currentTimeMillis()
    val fresh = ntfyConfigured && liveStatus != null && liveStatus.isFresh(nowMs)
    val ageSec = if (fresh) ((nowMs - liveStatus!!.receivedAtMs) / 1000L).coerceAtLeast(0L) else -1L

    val pillColor = when {
        pinging -> Brand.accent
        fresh -> Brand.good
        else -> Brand.muted
    }
    val pillLabel = when {
        pinging -> stringResource(R.string.live_dash_pill_pinging)
        fresh -> {
            val ageText = if (ageSec < 5L) stringResource(R.string.live_dash_age_just_now)
            else stringResource(R.string.live_dash_age_sec, ageSec.toInt())
            "${stringResource(R.string.live_dash_pill_live)} · $ageText"
        }
        else -> stringResource(R.string.live_dash_pill_cloud)
    }

    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (ntfyConfigured) {
                Text(
                    text = pillLabel,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = pillColor,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(pillColor.copy(alpha = 0.14f))
                        .border(1.dp, pillColor.copy(alpha = 0.45f), CircleShape)
                        .clickable(enabled = !pinging, onClick = onPingNow)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
            Text(
                text = if (securingAll) "…" else stringResource(R.string.car_action_secure_all_btn),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = Brand.accent,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(Brand.accent.copy(alpha = 0.12f))
                    .border(1.dp, Brand.accent.copy(alpha = 0.4f), CircleShape)
                    .clickable(enabled = !securingAll, onClick = onSecureAll)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
            Text(
                text = if (findingLights) "…" else stringResource(R.string.car_action_find_lights_btn),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = Brand.energy,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(Brand.energy.copy(alpha = 0.12f))
                    .border(1.dp, Brand.energy.copy(alpha = 0.4f), CircleShape)
                    .clickable(enabled = !findingLights, onClick = onFindLights)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
            if (fresh && liveStatus!!.valetActive) {
                MiniTelemetryChip(stringResource(R.string.live_dash_valet_active), Brand.energy)
            }
            if (fresh) {
                when (liveStatus!!.sentry) {
                    4 -> MiniTelemetryChip(stringResource(R.string.live_dash_sentry_alarm), Brand.crit)
                    3 -> MiniTelemetryChip(stringResource(R.string.live_dash_sentry_alert), Brand.energy)
                    2 -> MiniTelemetryChip(stringResource(R.string.live_dash_sentry_armed), Brand.good)
                }
            }
        }

        if (fresh) {
            val openParts = buildList {
                if (liveStatus!!.doorDriverOpen) add(ctx.getString(R.string.live_dash_part_driver))
                if (liveStatus.doorPassengerOpen) add(ctx.getString(R.string.live_dash_part_passenger))
                if (liveStatus.doorRearLeftOpen) add(ctx.getString(R.string.live_dash_part_rl))
                if (liveStatus.doorRearRightOpen) add(ctx.getString(R.string.live_dash_part_rr))
                if (liveStatus.frunkOpen) add(ctx.getString(R.string.live_dash_part_frunk))
                if (liveStatus.trunkOpen) add(ctx.getString(R.string.live_dash_part_trunk))
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                liveStatus!!.cabinC?.let {
                    MiniTelemetryChip(
                        stringResource(R.string.live_dash_cabin_fmt, String.format(Locale.US, "%.1f", it)),
                        Brand.accent,
                    )
                }
                liveStatus.outC?.let {
                    MiniTelemetryChip(
                        stringResource(R.string.live_dash_out_fmt, String.format(Locale.US, "%.1f", it)),
                        Brand.muted,
                    )
                }
                liveStatus.shadePct?.let {
                    MiniTelemetryChip(
                        stringResource(R.string.live_dash_shade_fmt, it),
                        Brand.accent,
                    )
                }
                liveStatus.battC?.let {
                    MiniTelemetryChip(
                        stringResource(R.string.live_dash_batt_fmt, String.format(Locale.US, "%.1f", it)),
                        Brand.muted,
                    )
                }
                if (openParts.isNotEmpty()) {
                    MiniTelemetryChip(
                        stringResource(R.string.live_dash_open_prefix, openParts.joinToString(", ")),
                        Brand.energy,
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniTelemetryChip(text: String, color: Color) {
    Text(
        text = text,
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}
