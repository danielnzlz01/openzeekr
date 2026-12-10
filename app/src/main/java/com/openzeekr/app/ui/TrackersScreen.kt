package com.openzeekr.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.openzeekr.app.Deps
import com.openzeekr.app.R
import com.openzeekr.app.carlogs.ChargingTrackerSection
import com.openzeekr.app.carlogs.TripLogSection
import com.openzeekr.app.parkeddrain.ParkedDrainSection
import com.openzeekr.app.ui.theme.Brand

/**
 * Dedicated **Trackers** tab combining:
 *  - Passive Parked Drain Tracker
 *  - Offline Charging & Cost Tracker (BT-first + ntfy fallback, Home/Public tariffs & receipts)
 *  - Offline Trip & Efficiency Log (distance, Wh/km, regen %, routes)
 */
@Composable
fun TrackersScreen(
    deps: Deps,
    snackbar: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val gridSpacing = if (Brand.isStudio) 12.dp else 16.dp
    val balancedContent: @Composable () -> Unit = {
        com.openzeekr.app.foldable.AdaptiveTwoColumns(
            left = listOf(
                { com.openzeekr.app.energy.RangePredictorSection(deps) },
                { ParkedDrainSection(deps, snackbar) },
            ),
            right = listOf(
                { ChargingTrackerSection(snackbar = snackbar) },
                { TripLogSection() },
            ),
            spacing = gridSpacing,
        )
    }

    if (Brand.isStudio) {
        StudioPage(modifier) {
            StudioPageHeader(
                stringResource(R.string.nav_tab_trackers),
                stringResource(R.string.trackers_subtitle),
            )
            balancedContent()
        }
    } else {
        Column(
            modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            balancedContent()
            Spacer(Modifier.size(8.dp))
        }
    }
}
