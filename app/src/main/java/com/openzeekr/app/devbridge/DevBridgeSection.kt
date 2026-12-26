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
    var includeFullCarDiagBt by remember { mutableStateOf(true) }
    var pendingCount by remember { mutableStateOf(DevBridgeManager.pendingBundleCount(ctx)) }
    var showTokenEditor by remember { mutableStateOf(false) }
    var tokenDraft by remember(cfg.githubToken) { mutableStateOf(cfg.githubToken) }
    var repoDraft by remember(cfg.targetRepo) { mutableStateOf(cfg.targetRepo) }

    val summary = when {
        pendingCount > 0 -> "$pendingCount bundle(s) saved on phone (tap Upload)"
        cfg.lastUploadPath.isNotBlank() -> cfg.lastUploadSummary
        cfg.hasToken -> "Ready (${cfg.targetRepo})"
        else -> "Dev updater & GitHub debug logs"
    }

    val content: @Composable () -> Unit = {
        PersistentCollapsibleDrawer(
            storageKey = "settings_dev_bridge",
            title = "Dev Bridge (Fast Debug)",
            summary = summary,
            defaultExpanded = false,
            summaryColor = if (pendingCount > 0) Brand.energy else if (cfg.hasToken) Brand.accent else Brand.muted,
        ) {
            Text(
                text = "Install rolling dev builds or save & upload scrubbed debug bundles (phone state, logs, car diagnostics & Radxa Wi-Fi logs) to GitHub. Offline bundles stay queued on phone until uploaded.",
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

            // Optional full car diagnostics JSON via BT checkbox (default ON)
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

            // On-device non-destructive Audit Self-Test (logs [SELFTEST] lines into Upload Debug Bundle)
            OutlinedButton(
                onClick = {
                    if (busyAction != null) return@OutlinedButton
                    busyAction = "selftest"
                    outputText = "Running on-device audit self-test..."
                    scope.launch {
                        val res = DevBridgeSelfTest.runAll(ctx, deps)
                        busyAction = null
                        outputText = res.formatSummary()
                        onFeedback("Self-Test: ${res.passedCount} PASS, ${res.failedCount} FAIL, ${res.skippedCount} SKIP")
                    }
                },
                enabled = busyAction == null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (busyAction == "selftest") "Running Audit Self-Test..." else "Run Audit Self-Test (Logs to Bundle)")
            }

            // Temporary direct 5-step Rear Door Sunshade Probe (skips Jarvis completely, 5s pause between steps)
            OutlinedButton(
                onClick = {
                    if (busyAction != null) return@OutlinedButton
                    busyAction = "rear_shade_probe"
                    scope.launch {
                        val steps = listOf(
                            "rear_shade_p1" to "Step 1/5: OPEN_REQ (0x20322200) @ winRL",
                            "rear_shade_p2" to "Step 2/5: OPEN_REQ (0x20322200) @ doorRL",
                            "rear_shade_p3" to "Step 3/5: CLOSE_REQ (0x20322300) @ winRL",
                            "rear_shade_p4" to "Step 4/5: CLOSE_REQ (0x20322300) @ doorRL",
                            "rear_shade_p5" to "Step 5/5: WinClose HOLD 2.0s @ winRL",
                        )
                        val logLines = mutableListOf<String>()
                        for ((idx, entry) in steps.withIndex()) {
                            val (actKey, title) = entry
                            outputText = "Running $title...\nWatch rear-left sunshade & car screen Toast."
                            val out = com.openzeekr.app.carbridge.CarRemoteActions.sendCarAction(ctx, actKey, title)
                            logLines += "$title -> ${if (out.ok) "OK" else "ERR"} (${out.summary})"
                            outputText = logLines.joinToString("\n")
                            if (idx < steps.lastIndex) {
                                kotlinx.coroutines.delay(5_000L)
                            }
                        }
                        busyAction = null
                        onFeedback("Rear shade 5-step probe finished")
                    }
                },
                enabled = busyAction == null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (busyAction == "rear_shade_probe") "Probing Rear Shade (Watch Car)..." else "Probe Rear Shade (5 Steps, Skip Jarvis)")
            }

            // 1-Tap Offline-Safe Upload Debug Bundle (flushes phone queue first, else captures -> saves -> uploads)
            OutlinedButton(
                onClick = {
                    if (busyAction != null) return@OutlinedButton
                    if (!cfg.hasToken) {
                        showTokenEditor = true
                        outputText = "Paste a fine-grained GitHub PAT (Contents: Read & Write on ${cfg.targetRepo}) below first."
                        return@OutlinedButton
                    }
                    busyAction = "upload"
                    val curPending = DevBridgeManager.pendingBundleCount(ctx)
                    pendingCount = curPending
                    outputText = if (curPending > 0) {
                        "Checking & uploading $curPending saved bundle(s) from phone to ${cfg.targetRepo}..."
                    } else {
                        "Collecting, saving & uploading debug bundle to ${cfg.targetRepo}..."
                    }
                    scope.launch {
                        val res = DevBridgeManager.uploadDebugBundle(ctx, deps, includeFullCarDiagBt)
                        busyAction = null
                        pendingCount = DevBridgeManager.pendingBundleCount(ctx)
                        res.onSuccess { up ->
                            outputText = buildString {
                                if (up.flushedPendingQueue) {
                                    if (up.savedLocallyOnly) {
                                        appendLine("Pending queue partially uploaded (${up.uploadedCount} sent, ${up.pendingRemaining} still saved on phone).")
                                        appendLine("Upload error: ${up.uploadError}")
                                        append("Tap Upload again once you have signal.")
                                    } else {
                                        appendLine("Uploaded ${up.uploadedCount} queued bundle(s) from phone (${up.sizeKb} KB total) & cleared local copy.")
                                        if (up.alreadyOnGithubCount > 0) {
                                            appendLine("Skipped ${up.alreadyOnGithubCount} already on GitHub (deleted local copy).")
                                        }
                                        appendLine("Latest: ${up.repoPath}")
                                        append("Tell Antigravity: \"check latest bundle\"")
                                    }
                                } else if (up.savedLocallyOnly) {
                                    appendLine("Saved to phone: ${up.repoPath} (${up.sizeKb} KB) — NOT uploaded yet.")
                                    appendLine("Reason: ${up.uploadError}")
                                    appendLine("Car diag_state: ${if (up.includedCarState) "included" else "car unreachable"}")
                                    if (includeFullCarDiagBt) {
                                        val diagStatus = when {
                                            up.includedCarDiagJson -> "included"
                                            up.carDiagBtError.isNotBlank() -> "failed (${up.carDiagBtError})"
                                            else -> "skipped/offline"
                                        }
                                        appendLine("Full Car JSON (BT): $diagStatus")
                                    }
                                    appendLine("Radxa Wi-Fi (10.0.0.1): ${up.radxaSummary.ifBlank { "offline" }}")
                                    append("Tap Upload again when you have internet signal to push it to GitHub.")
                                } else {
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
                                    appendLine("Radxa Wi-Fi (10.0.0.1): ${up.radxaSummary.ifBlank { "offline" }}")
                                    append("Tell Antigravity: \"check latest bundle\"")
                                }
                            }
                            onFeedback(
                                when {
                                    up.savedLocallyOnly -> "Saved on phone (${up.pendingRemaining} pending upload)"
                                    up.flushedPendingQueue -> "Uploaded ${up.uploadedCount} saved bundle(s) to GitHub"
                                    else -> "Uploaded ${up.repoPath} (${up.sizeKb} KB)"
                                },
                            )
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
                    when {
                        busyAction == "upload" -> "Uploading Debug Bundle..."
                        pendingCount > 0 -> "Upload Saved Bundles to GitHub ($pendingCount pending)"
                        else -> "Upload Debug Bundle to GitHub"
                    },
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
