package com.openzeekr.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.EvStation
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.R
import com.openzeekr.app.ui.theme.Brand

/*
 * The Android Auto tab ("Android Auto Enhancement") in the Studio look. Layout only: AndroidAutoScreen owns the
 * state, the stored settings and every call for both looks and hands them in here.
 */

internal class StudioAaState(
    /** Android 13 or newer: the feature can run on this phone. */
    val supported: Boolean,
    /** The phone's Android version, for the "too old" notice. */
    val androidRelease: String,
    val enabled: Boolean,
    /** What the projection bridge last reported; empty when it has said nothing yet. */
    val connStage: String,
    /** Reading the Android Auto certificate failed completely (the only state that shows the certificate card). */
    val certFailed: Boolean,
    val certDetail: String,
)

internal class StudioAaActions(
    val onEnabled: (Boolean) -> Unit,
    val onReextractCert: () -> Unit,
    val onOpenAndroidAuto: () -> Unit,
    val onDevModeHelp: () -> Unit,
)

@Composable
internal fun StudioAndroidAuto(s: StudioAaState, a: StudioAaActions, modifier: Modifier = Modifier) {
    StudioPage(modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            StudioPageHeader(stringResource(R.string.aa_heading))
            // Live diagnostic status: what the projection bridge last reported.
            val stage = if (s.enabled && s.connStage.isNotEmpty())
                stringResource(R.string.aa_status_line, stringResource(R.string.aa_status_header), s.connStage) else null
            when {
                !s.supported -> StudioHeaderStatus(stringResource(R.string.aa_studio_state_unsupported), Brand.crit, Icons.Filled.ErrorOutline, stage)
                s.enabled -> StudioHeaderStatus(stringResource(R.string.aa_studio_state_on), Brand.good, Icons.Filled.CheckCircle, stage)
                else -> StudioHeaderStatus(stringResource(R.string.aa_studio_state_off), Brand.muted, Icons.Filled.RadioButtonUnchecked, stage)
            }
        }

        if (!s.supported) StudioNote(stringResource(R.string.aa_android_version_notice, s.androidRelease), color = Brand.crit, icon = Icons.Filled.Warning)

        // The main switch, and what it turns on.
        StudioCard(radius = 28.dp, padding = PaddingValues(20.dp)) {
            StudioSwitchRow(stringResource(R.string.aa_enable_feature), s.enabled, subtitle = stringResource(R.string.aa_enable_feature_desc),
                enabled = s.supported, onCheckedChange = a.onEnabled)
            StudioDivider()
            PersistentCollapsibleDrawer(
                storageKey = UiCollapseStore.KEY_AA_WHAT_IT_DOES,
                title = stringResource(R.string.aa_what_header),
                summary = stringResource(R.string.aa_what_drawer_summary),
                defaultExpanded = !s.enabled,
                summaryColor = Brand.muted,
            ) {
                FeatureLine(Icons.Filled.EvStation, stringResource(R.string.aa_what_ev_routing))
                FeatureLine(Icons.Filled.Map, stringResource(R.string.aa_what_windshield_hud))
                FeatureLine(Icons.Filled.LockOpen, stringResource(R.string.aa_what_passenger_unlock))
                FeatureLine(Icons.Filled.Sync, stringResource(R.string.aa_what_reconnect))
            }
        }

        // The certificate is handled silently; this card exists only when reading it failed completely.
        if (s.certFailed) StudioCard {
            StudioCardTitle(stringResource(R.string.aa_cert_header))
            StudioNote(stringResource(R.string.aa_cert_error_desc), color = Brand.crit, icon = Icons.Filled.ErrorOutline)
            if (s.certDetail.isNotEmpty()) Text(s.certDetail, fontSize = 12.5.sp, color = Brand.muted)
            StudioButton(stringResource(R.string.aa_reextract_cert), Modifier.fillMaxWidth(), icon = Icons.Filled.Refresh, onClick = a.onReextractCert)
            StudioButton(stringResource(R.string.aa_open_android_auto), Modifier.fillMaxWidth(), StudioButtonStyle.Tonal, icon = Icons.Filled.Cast,
                onClick = a.onOpenAndroidAuto)
        }

        // One-time setup checklist: auto-collapsed once AA enhancement is turned on.
        StudioCard(spacing = 12.dp) {
            PersistentCollapsibleDrawer(
                storageKey = UiCollapseStore.KEY_AA_SETUP_CARD,
                title = stringResource(R.string.aa_setup_header),
                summary = stringResource(if (s.enabled) R.string.aa_setup_summary_done else R.string.aa_setup_summary_needed),
                defaultExpanded = !s.enabled,
                summaryColor = if (s.enabled) Brand.good else Brand.energy,
            ) {
                SetupStep(1, stringResource(R.string.aa_setup_step1)) {
                    StudioButton(stringResource(R.string.aa_open_android_auto), Modifier.fillMaxWidth(), StudioButtonStyle.Tonal, icon = Icons.Filled.Cast,
                        onClick = a.onOpenAndroidAuto)
                }
                SetupStep(2, stringResource(R.string.aa_setup_step2))
                SetupStep(3, stringResource(R.string.aa_setup_step3))
                SetupStep(4, stringResource(R.string.aa_setup_step4))
                StudioDivider()
                LinkRow(stringResource(R.string.aa_setup_devmode_help), a.onDevModeHelp)
            }
        }

        // Windshield AR-HUD controls stay visible even when AA Enhancement is OFF so sliders
        // live-tune Zeekr Shortcut's Experimental HUD Screen Mirror over Bluetooth.
        com.openzeekr.app.aahacks.WindshieldHudSection(aaEnhancementEnabled = s.enabled)

        // AA-proxy-only tweaks: only while AA Enhancement is on.
        if (s.enabled) {
            com.openzeekr.app.aahacks.AaProTweaksSection()
        }

        // Diagnostic log & 1-tap Car HVAC probe stay accessible even in stock AA / Mirror mode.
        com.openzeekr.app.aahacks.AaDiagLogSection()
    }
}

/** One thing the feature does: an icon and a sentence. */
@Composable
private fun FeatureLine(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        StudioIconDot(icon, size = 36.dp)
        Text(text, fontSize = 14.sp, color = Brand.text, modifier = Modifier.weight(1f))
    }
}

/** A numbered setup step, with an optional button under its text. */
@Composable
private fun SetupStep(number: Int, text: String, action: (@Composable () -> Unit)? = null) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            Modifier.defaultMinSize(minWidth = 28.dp, minHeight = 28.dp).clip(CircleShape).background(Brand.tint(Brand.accent))
                .border(1.dp, Brand.accent, CircleShape).padding(horizontal = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(number.toString(), fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Brand.accent)
        }
        Column(Modifier.weight(1f).padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(text, fontSize = 14.sp, color = Brand.text)
            action?.invoke()
        }
    }
}

/** A row that opens a web page in the browser. */
@Composable
private fun LinkRow(title: String, onClick: () -> Unit) {
    StudioRow(title, titleColor = Brand.accent, onClick = onClick) {
        Icon(Icons.AutoMirrored.Filled.OpenInNew, null, tint = Brand.accent, modifier = Modifier.size(20.dp))
    }
}
