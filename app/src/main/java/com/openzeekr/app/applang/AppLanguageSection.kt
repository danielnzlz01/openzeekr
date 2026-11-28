package com.openzeekr.app.applang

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openzeekr.app.R
import com.openzeekr.app.ui.StudioDivider
import com.openzeekr.app.ui.theme.Brand

/**
 * Self-contained 3-way language selector (**System** | **English** | **Español**) rendered inside
 * Settings -> Appearance with a 1-line hook in `SettingsScreen.kt`.
 */
@Composable
fun AppLanguageSection(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val config = LocalConfiguration.current
    var selectedTag by remember(config) {
        mutableStateOf(AppLanguageManager.getSelectedTag(ctx))
    }

    val options = listOf(
        AppLanguageManager.TAG_SYSTEM to stringResource(R.string.app_lang_system),
        AppLanguageManager.TAG_ENGLISH to stringResource(R.string.app_lang_en),
        AppLanguageManager.TAG_SPANISH to stringResource(R.string.app_lang_es),
    )

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (Brand.isStudio) {
            StudioDivider()
        }
        Text(
            stringResource(R.string.app_lang_title),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = Brand.muted,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { (tag, label) ->
                val active = selectedTag == tag
                val shape = RoundedCornerShape(12.dp)
                val bg = if (active) Brand.tint(Brand.accent) else Brand.surface2
                val borderCol = if (active) Brand.accent else Color.Transparent
                val textCol = if (active) Brand.accent else Brand.text
                Box(
                    Modifier.weight(1f)
                        .heightIn(min = 40.dp)
                        .clip(shape)
                        .background(bg)
                        .border(1.5.dp, borderCol, shape)
                        .clickable(role = Role.RadioButton) {
                            if (selectedTag != tag) {
                                selectedTag = tag
                                AppLanguageManager.applyLanguage(ctx, tag)
                            }
                        }
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label,
                        fontSize = 13.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        color = textCol,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
