package com.openzeekr.app.aahacks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.R
import com.openzeekr.app.ui.CockpitCard
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.StudioSwitchRow
import com.openzeekr.app.ui.brandSwitchColors
import com.openzeekr.app.ui.theme.Brand
import io.aawireless.wirelessaamanipulator.hud.AaHacksConfig

/**
 * Dual-theme (Studio & Classic) Android Auto fork section:
 * - Windshield AR-HUD (clean 1:1 panoramic Waze map on Display 3)
 * - Unlock driving restrictions (passenger typing & full scroll in Waze / Spotify)
 * - Live AA Diagnostic Log
 */
@Composable
fun AaProTweaksSection(
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val prefs = remember(ctx) { ctx.getSharedPreferences(AaHacksConfig.PREFS, Context.MODE_PRIVATE) }
    var unlockDriving by remember { mutableStateOf(AaHacksConfig.isUnlockDrivingEnabled(ctx)) }
    var expAa18Probe by remember { mutableStateOf(AaHacksConfig.isExperimentalAa18ProbeEnabled(ctx)) }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        WindshieldHudSection()
        if (Brand.isStudio) {
            StudioCard {
                StudioSwitchRow(
                    title = stringResource(R.string.aa_hacks_unlock_driving_title),
                    subtitle = stringResource(R.string.aa_hacks_unlock_driving_sub),
                    checked = unlockDriving,
                    onCheckedChange = { on ->
                        unlockDriving = on
                        prefs.edit().putBoolean(AaHacksConfig.KEY_UNLOCK_DRIVING, on).apply()
                    },
                )
                StudioSwitchRow(
                    title = stringResource(R.string.aa_hacks_exp_aa18_probe_title),
                    subtitle = stringResource(R.string.aa_hacks_exp_aa18_probe_sub),
                    checked = expAa18Probe,
                    onCheckedChange = { on ->
                        expAa18Probe = on
                        prefs.edit().putBoolean(AaHacksConfig.KEY_EXPERIMENTAL_AA18_PROBE, on).apply()
                    },
                )
            }
        } else {
            CockpitCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.aa_hacks_unlock_driving_title),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = Brand.text,
                            )
                            Text(
                                text = stringResource(R.string.aa_hacks_unlock_driving_sub),
                                fontSize = 11.sp,
                                color = Brand.muted,
                            )
                        }
                        Switch(
                            checked = unlockDriving,
                            onCheckedChange = { on ->
                                unlockDriving = on
                                prefs.edit().putBoolean(AaHacksConfig.KEY_UNLOCK_DRIVING, on).apply()
                            },
                            colors = brandSwitchColors(),
                        )
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.aa_hacks_exp_aa18_probe_title),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = Brand.text,
                            )
                            Text(
                                text = stringResource(R.string.aa_hacks_exp_aa18_probe_sub),
                                fontSize = 11.sp,
                                color = Brand.muted,
                            )
                        }
                        Switch(
                            checked = expAa18Probe,
                            onCheckedChange = { on ->
                                expAa18Probe = on
                                prefs.edit().putBoolean(AaHacksConfig.KEY_EXPERIMENTAL_AA18_PROBE, on).apply()
                            },
                            colors = brandSwitchColors(),
                        )
                    }
                }
            }
        }
        AaDiagLogSection()
    }
}
