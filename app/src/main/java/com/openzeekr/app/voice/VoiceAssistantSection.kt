package com.openzeekr.app.voice

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.R
import com.openzeekr.app.ui.PersistentCollapsibleDrawer
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.theme.Brand

/**
 * Minimal collapsible Jarvis Voice Assistant (Gemini 3.5 Flash-Lite) settings card inside OpenZeekr Settings.
 */
@Composable
fun VoiceAssistantSection(
    onFeedback: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val store = remember(ctx) { VoiceAssistantStore.get(ctx) }
    val cfg by store.state.collectAsState()

    var showKeyEditor by remember { mutableStateOf(false) }
    var keyDraft by remember(cfg.geminiApiKey) { mutableStateOf(cfg.geminiApiKey) }
    var modelDraft by remember(cfg.modelName) { mutableStateOf(cfg.modelName) }

    val summary = if (cfg.hasApiKey) {
        stringResource(R.string.jarvis_summary_ready, cfg.modelName)
    } else {
        stringResource(R.string.jarvis_summary_setup)
    }

    val content: @Composable () -> Unit = {
        PersistentCollapsibleDrawer(
            storageKey = "settings_jarvis_voice",
            title = stringResource(R.string.jarvis_section_title),
            summary = summary,
            defaultExpanded = false,
            summaryColor = if (cfg.hasApiKey) Brand.accent else Brand.muted,
        ) {
            Text(
                text = stringResource(R.string.jarvis_section_desc),
                color = Brand.muted,
                fontSize = 12.sp,
            )

            OutlinedButton(
                onClick = { showKeyEditor = !showKeyEditor },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    when {
                        showKeyEditor -> stringResource(R.string.jarvis_btn_hide_key)
                        cfg.hasApiKey -> stringResource(R.string.jarvis_btn_edit_key)
                        else -> stringResource(R.string.jarvis_btn_set_key)
                    },
                )
            }

            if (showKeyEditor) {
                OutlinedTextField(
                    value = keyDraft,
                    onValueChange = { keyDraft = it },
                    label = { Text(stringResource(R.string.jarvis_key_label)) },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = modelDraft,
                    onValueChange = { modelDraft = it },
                    label = { Text(stringResource(R.string.jarvis_model_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(
                    onClick = {
                        store.saveApiKey(keyDraft, modelDraft)
                        showKeyEditor = false
                        onFeedback("Saved Jarvis Gemini API settings")
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.jarvis_btn_save_key))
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
