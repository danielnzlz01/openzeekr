package com.openzeekr.app.devbridge

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.Deps
import com.openzeekr.app.ui.PersistentCollapsibleDrawer
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.theme.Brand
import com.openzeekr.app.updater.InAppUpdater
import kotlinx.coroutines.launch

/**
 * Collapsible Dev Bridge card inside Settings (both Studio and Classic themes):
 *  - 1-Tap Rolling Dev Build updater (`dev-latest` pre-release)
 *  - Dry-Run Sunrise Check (verifies covered Trusted Areas without sending Cloud commands)
 *  - Live Car State Probe (`diag_state` via BT or ntfy)
 *  - 1-Tap Upload Debug Bundle directly to private `danielnzlz01/zeekr-debug-logs` repo
 */
@Composable
fun DevBridgeSection(
    deps: Deps,
    onFeedback: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(ctx) { DevBridgeStore.get(ctx) }
    val cfg by store.state.collectAsState()

    var busyAction by remember { mutableStateOf<String?>(null) }
    var outputText by remember { mutableStateOf("") }
    var includeFullCarDiagBt by remember { mutableStateOf(false) }
    var showTokenEditor by remember { mutableStateOf(false) }
    var tokenDraft by remember(cfg.githubToken) { mutableStateOf(cfg.githubToken) }
    var repoDraft by remember(cfg.targetRepo) { mutableStateOf(cfg.targetRepo) }

    val summary = when {
        cfg.lastUploadPath.isNotBlank() -> cfg.lastUploadSummary
        cfg.hasToken -> "Ready (${cfg.targetRepo})"
        else -> "Dev updater, probes & GitHub logs"
    }

    val content: @Composable () -> Unit = {
        PersistentCollapsibleDrawer(
            storageKey = "settings_dev_bridge",
            title = "Dev Bridge (Fast Debug)",
            summary = summary,
            defaultExpanded = false,
            summaryColor = if (cfg.hasToken) Brand.accent else Brand.muted,
        ) {
            Text(
                text = "Install rolling dev builds, run dry-run checks, probe car state, or upload a scrubbed debug bundle directly to your private GitHub repo.",
                color = Brand.muted,
                fontSize = 12.sp,
            )

            // 1-Tap Rolling Dev Build Installer
            OutlinedButton(
                onClick = {
                    if (busyAction != null) return@OutlinedButton
                    busyAction = "dev_update"
                    outputText = "Checking rolling dev-latest build..."
                    scope.launch {
                        val rel = InAppUpdater.fetchDevLatestRelease()
                        busyAction = null
                        if (rel == null) {
                            outputText = "No dev-latest build published yet. Push to `dev` branch first."
                            onFeedback(outputText)
                        } else {
                            outputText = "Found ${rel.version}\n${rel.notes.take(260)}"
                            InAppUpdater.startDownload(ctx, rel)
                        }
                    }
                },
                enabled = busyAction == null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (busyAction == "dev_update") "Checking Dev Build..." else "Install Latest Dev Build (OpenZeekr)")
            }

            // Dry-Run Sunrise + Live Car Probe row
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        if (busyAction != null) return@OutlinedButton
                        busyAction = "dry_run"
                        outputText = "Running dry-run Sunrise check..."
                        scope.launch {
                            val res = DevBridgeManager.runDryRunSunriseCheck(ctx, deps)
                            busyAction = null
                            outputText = res.summaryText
                        }
                    },
                    enabled = busyAction == null,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (busyAction == "dry_run") "Running..." else "Dry-Run Sunrise", maxLines = 1)
                }

                OutlinedButton(
                    onClick = {
                        if (busyAction != null) return@OutlinedButton
                        busyAction = "probe"
                        outputText = "Probing car state (BT -> ntfy)..."
                        scope.launch {
                            val res = DevBridgeManager.probeCarDiagState(ctx)
                            busyAction = null
                            outputText = res.summaryText
                        }
                    },
                    enabled = busyAction == null,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (busyAction == "probe") "Probing..." else "Probe Car State", maxLines = 1)
                }
            }

            // Optional full car diagnostics JSON via BT checkbox
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(
                    checked = includeFullCarDiagBt,
                    onCheckedChange = { includeFullCarDiagBt = it },
                )
                Text(
                    text = "Include full Car Diagnostics JSON (BT when connected)",
                    color = Brand.muted,
                    fontSize = 12.sp,
                )
            }

            // 1-Tap Upload Debug Bundle
            OutlinedButton(
                onClick = {
                    if (busyAction != null) return@OutlinedButton
                    if (!cfg.hasToken) {
                        showTokenEditor = true
                        outputText = "Paste a fine-grained GitHub PAT (Contents: Read & Write on ${cfg.targetRepo}) below first."
                        return@OutlinedButton
                    }
                    busyAction = "upload"
                    outputText = "Building & uploading scrubbed debug bundle to ${cfg.targetRepo}..."
                    scope.launch {
                        val res = DevBridgeManager.uploadDebugBundle(ctx, deps, includeFullCarDiagBt)
                        busyAction = null
                        res.onSuccess { up ->
                            outputText = buildString {
                                appendLine("Uploaded: ${up.repoPath} (${up.sizeKb} KB)")
                                appendLine("Car diag_state: ${if (up.includedCarState) "included" else "car unreachable"}")
                                if (includeFullCarDiagBt) {
                                    val diagStatus = when {
                                        up.includedCarDiagJson -> "included"
                                        up.carDiagBtError.isNotBlank() -> "failed (${up.carDiagBtError})"
                                        else -> "skipped/offline"
                                    }
                                    appendLine("Full Car JSON (BT): $diagStatus")
                                }
                                append("Tell Antigravity: \"check latest bundle\"")
                            }
                            onFeedback("Uploaded ${up.repoPath} (${up.sizeKb} KB)")
                        }.onFailure { err ->
                            outputText = "Upload failed: ${err.message}"
                            onFeedback(outputText)
                        }
                    }
                },
                enabled = busyAction == null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (busyAction == "upload") "Uploading Debug Bundle..."
                    else "Upload Debug Bundle to GitHub",
                )
            }

            // Collapsible GitHub Token config
            OutlinedButton(
                onClick = { showTokenEditor = !showTokenEditor },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (showTokenEditor) "Hide GitHub Token Settings"
                    else if (cfg.hasToken) "GitHub Token Configured (Tap to Edit)"
                    else "Configure GitHub Debug-Logs Token",
                )
            }

            if (showTokenEditor) {
                OutlinedTextField(
                    value = repoDraft,
                    onValueChange = { repoDraft = it },
                    label = { Text("Private Repo (owner/repo)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = tokenDraft,
                    onValueChange = { tokenDraft = it },
                    label = { Text("GitHub Fine-Grained PAT (Contents: R/W)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(
                    onClick = {
                        store.saveTokenAndRepo(tokenDraft, repoDraft)
                        showTokenEditor = false
                        onFeedback("Saved Dev Bridge token for ${repoDraft.trim().ifBlank { DevBridgeStore.DEFAULT_REPO }}")
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Save Dev Bridge Credentials")
                }
            }

            if (outputText.isNotBlank()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Brand.surface2)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "Output",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 11.sp,
                        color = Brand.accent,
                    )
                    Text(
                        text = outputText,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Brand.muted,
                    )
                }
            }
        }
    }

    if (Brand.isStudio) {
        StudioCard(modifier = modifier) { content() }
    } else {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Brand.surface)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            content()
        }
    }
}
