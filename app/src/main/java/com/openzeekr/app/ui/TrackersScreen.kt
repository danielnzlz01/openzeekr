package com.openzeekr.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.Deps
import com.openzeekr.app.R
import com.openzeekr.app.parkeddrain.ParkedDrainSection
import com.openzeekr.app.ui.theme.Brand

/**
 * Dedicated **Trackers** tab for battery drain telemetry and future charging/efficiency trackers.
 */
@Composable
fun TrackersScreen(
    deps: Deps,
    snackbar: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (Brand.isStudio) {
        StudioPage(modifier) {
            StudioPageHeader(
                stringResource(R.string.nav_tab_trackers),
                stringResource(R.string.trackers_subtitle),
            )
            ParkedDrainSection(deps, snackbar)
            StudioCard {
                StudioCardTitle(
                    stringResource(R.string.trackers_charging_title),
                    stringResource(R.string.trackers_charging_sub),
                ) {
                    StudioPill(stringResource(R.string.trackers_coming_soon), Brand.muted)
                }
            }
        }
    } else {
        Column(
            modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ParkedDrainSection(deps, snackbar)
            SectionHeader(stringResource(R.string.trackers_charging_title))
            CockpitCard {
                Text(stringResource(R.string.trackers_charging_sub), fontSize = 12.sp, color = Brand.muted)
                Text(stringResource(R.string.trackers_coming_soon), fontSize = 11.5.sp, color = Brand.faint)
            }
            Spacer(Modifier.size(8.dp))
        }
    }
}
