package com.openzeekr.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.AaCertMaintenance
import com.openzeekr.app.Deps
import com.openzeekr.app.R
import com.openzeekr.app.ui.theme.Brand
import io.aawireless.wirelessaamanipulator.helpers.GearheadSettings
import io.aawireless.wirelessaamanipulator.helpers.ssl.CertProvider
import io.aawireless.wirelessaamanipulator.status.AppStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** SharedPreferences store the ported service + helpers read from. Keep the name and keys
 *  byte-identical to the original app so the Compose controls drive the same logic.
 *  The master on/off flag lives here too (AaCertMaintenance.KEY_ENABLED), and the :aa
 *  BluetoothReceiver reads it from this same store. */
private const val AA_PREFS = AaCertMaintenance.PREFS

/** External help link opened from this screen (not translated). */
private const val URL_AA_DEVMODE_DOCS = "https://developer.android.com/training/cars/testing"

/** Open a URL in the user's browser; swallow failures (no browser / malformed intent). */
private fun openUrl(context: Context, url: String) {
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

/**
 * "Android Auto Enhancement" tab - the Compose control surface for the ported Wireless Android
 * Auto manipulator (:aa module). It drives the exact same SharedPreferences, status bus
 * (AppStatus), cert extractor (CertProvider) and background service (MainTaskService).
 */
@Composable
fun AndroidAutoScreen(deps: Deps, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences(AA_PREFS, Context.MODE_PRIVATE) }
    val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    // ---- Cert status (process-wide bus the service posts to). Only EXTRACTION_FAILED surfaces. ----
    var certSource by remember { mutableStateOf(AppStatus.getCertSource()) }
    var certDetail by remember { mutableStateOf(AppStatus.getCertDetail().orEmpty()) }
    var connStage by remember { mutableStateOf(AppStatus.getConnectionStage().orEmpty()) }

    DisposableEffect(Unit) {
        val l = AppStatus.Listener {
            certSource = AppStatus.getCertSource()
            certDetail = AppStatus.getCertDetail().orEmpty()
            connStage = AppStatus.getConnectionStage().orEmpty()
        }
        AppStatus.addListener(l)
        onDispose { AppStatus.removeListener(l) }
    }

    var enabled by remember { mutableStateOf(prefs.getBoolean(AaCertMaintenance.KEY_ENABLED, false)) }

    fun applyEnabled(on: Boolean) {
        enabled = on
        prefs.edit().putBoolean(AaCertMaintenance.KEY_ENABLED, on).apply()
        if (on) AaCertMaintenance.maintain(context, deps.appScope)
    }

    val reextractingDetail = stringResource(R.string.aa_reextracting_detail)
    fun reextractCert() {
        scope.launch {
            withContext(Dispatchers.IO) {
                CertProvider.invalidate(context)
                AppStatus.setCert(AppStatus.CertSource.CHECKING, reextractingDetail)
                runCatching { CertProvider.getKeyStore(context) }
            }
        }
    }
    fun openAndroidAuto() { GearheadSettings.openAndroidAutoSettings(context) }

    if (Brand.isStudio) StudioAndroidAuto(
        StudioAaState(
            supported = supported,
            androidRelease = Build.VERSION.RELEASE,
            enabled = enabled,
            connStage = connStage,
            certFailed = certSource == AppStatus.CertSource.EXTRACTION_FAILED,
            certDetail = certDetail,
        ),
        StudioAaActions(
            onEnabled = { applyEnabled(it) },
            onReextractCert = { reextractCert() },
            onOpenAndroidAuto = { openAndroidAuto() },
            onDevModeHelp = { openUrl(context, URL_AA_DEVMODE_DOCS) },
        ),
        modifier,
    ) else Column(
        modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(stringResource(R.string.aa_heading), fontWeight = FontWeight.Bold, fontSize = 22.sp, color = MaterialTheme.colorScheme.onSurface)

        if (!supported) {
            Box(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(Brand.crit.copy(alpha = 0.12f))
                    .border(1.dp, Brand.crit.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                    .padding(12.dp),
            ) {
                Text(
                    stringResource(R.string.aa_android_version_notice, Build.VERSION.RELEASE),
                    fontSize = 12.5.sp, color = Brand.crit,
                )
            }
        }

        // ---- Master on/off toggle for the whole feature ----
        CockpitCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.aa_enable_feature), color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Text(stringResource(R.string.aa_enable_feature_desc), fontSize = 11.5.sp, color = Brand.muted)
                }
                Switch(
                    checked = enabled,
                    enabled = supported,
                    onCheckedChange = { applyEnabled(it) },
                    colors = brandSwitchColors(),
                )
            }
            if (enabled && connStage.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.aa_status_line, stringResource(R.string.aa_status_header), connStage),
                    fontSize = 12.sp, color = Brand.muted,
                )
            }
        }

        // ---- Android Auto cert: only shown when extraction completely failed ----
        if (certSource == AppStatus.CertSource.EXTRACTION_FAILED) {
            CockpitCard {
                SectionHeader(stringResource(R.string.aa_cert_header))
                Text(stringResource(R.string.aa_cert_error_desc), fontSize = 12.5.sp, color = Brand.crit)
                if (certDetail.isNotEmpty()) Text(certDetail, color = Brand.muted, fontSize = 11.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    GhostButton(
                        text = stringResource(R.string.aa_reextract_cert),
                        modifier = Modifier.weight(1f),
                        onClick = { reextractCert() },
                    )
                    GhostButton(
                        text = stringResource(R.string.aa_open_android_auto),
                        modifier = Modifier.weight(1f),
                        onClick = { openAndroidAuto() },
                    )
                }
            }
        }

        // ---- What it does (plain-language explainer, auto-collapsed once enabled) ----
        CockpitCard {
            PersistentCollapsibleDrawer(
                storageKey = UiCollapseStore.KEY_AA_WHAT_IT_DOES,
                title = stringResource(R.string.aa_what_header),
                summary = stringResource(R.string.aa_what_drawer_summary),
                defaultExpanded = !enabled,
                summaryColor = Brand.muted,
            ) {
                BulletLine(stringResource(R.string.aa_what_ev_routing))
                BulletLine(stringResource(R.string.aa_what_windshield_hud))
                BulletLine(stringResource(R.string.aa_what_passenger_unlock))
                BulletLine(stringResource(R.string.aa_what_reconnect))
            }
        }

        // ---- One-time setup steps (auto-collapsed once AA enhancement is enabled) ----
        CockpitCard {
            PersistentCollapsibleDrawer(
                storageKey = UiCollapseStore.KEY_AA_SETUP_CARD,
                title = stringResource(R.string.aa_setup_header),
                summary = stringResource(if (enabled) R.string.aa_setup_summary_done else R.string.aa_setup_summary_needed),
                defaultExpanded = !enabled,
                summaryColor = if (enabled) Brand.good else Brand.energy,
            ) {
                StepLine(1, stringResource(R.string.aa_setup_step1))
                Box(
                    Modifier.clip(RoundedCornerShape(12.dp)).background(Brand.surface2)
                        .border(1.dp, Brand.line, RoundedCornerShape(12.dp))
                        .clickable { openAndroidAuto() }
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Filled.Cast, contentDescription = null, tint = Brand.accent, modifier = Modifier.size(18.dp))
                        Text(stringResource(R.string.aa_open_android_auto), color = Brand.accent, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    }
                }
                StepLine(2, stringResource(R.string.aa_setup_step2))
                StepLine(3, stringResource(R.string.aa_setup_step3))
                StepLine(4, stringResource(R.string.aa_setup_step4))
                TextButton(onClick = { openUrl(context, URL_AA_DEVMODE_DOCS) }) {
                    Text(stringResource(R.string.aa_setup_devmode_help), color = Brand.accent, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }
            }
        }

        com.openzeekr.app.aahacks.WindshieldHudSection(aaEnhancementEnabled = enabled)

        if (enabled) {
            com.openzeekr.app.aahacks.AaProTweaksSection()
        }

        com.openzeekr.app.aahacks.AaDiagLogSection()

        Spacer(Modifier.height(8.dp))
    }
}

/** A single "what it does" bullet line: a dot and a wrapped sentence. */
@Composable
private fun BulletLine(text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.aa_bullet), color = Brand.accent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        Text(text, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp)
    }
}

/** A numbered setup step: an accent-tinted number chip and the step text. */
@Composable
private fun StepLine(number: Int, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
        Box(
            Modifier.size(22.dp).clip(RoundedCornerShape(11.dp)).background(Brand.accent.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(number.toString(), color = Brand.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        Text(text, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
    }
}
