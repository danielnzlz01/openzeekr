package com.openzeekr.app.applang

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * Modular per-app language manager (zero `AppCompatActivity` requirement).
 *
 * - On Android 13+ (`API 33+`, including Samsung One UI 5–8), delegates to the OS framework
 *   [LocaleManager.setApplicationLocales], which switches `:app` and `:core` resources immediately,
 *   persists across app updates, and stays synced with Samsung *Settings -> Apps -> OpenZeekr -> Language*.
 * - On Android 8–12 (`API 26–32`), persists the chosen BCP-47 tag in isolated SharedPreferences and
 *   wraps `MainActivity`'s base context on recreation.
 */
object AppLanguageManager {

    const val TAG_SYSTEM = ""
    const val TAG_ENGLISH = "en"
    const val TAG_SPANISH = "es"

    private const val PREFS_NAME = "openzeekr_app_language.prefs"
    private const val KEY_LANG_TAG = "lang_tag"

    fun getSelectedTag(context: Context): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val mgr = context.getSystemService(LocaleManager::class.java)
            val locales = mgr?.applicationLocales
            if (locales == null || locales.isEmpty) return TAG_SYSTEM
            return normalizeTag(locales[0]?.toLanguageTag().orEmpty())
        }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return normalizeTag(prefs.getString(KEY_LANG_TAG, TAG_SYSTEM).orEmpty())
    }

    fun applyLanguage(context: Context, tag: String) {
        val appCtx = context.applicationContext
        val clean = normalizeTag(tag)
        appCtx
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANG_TAG, clean)
            .apply()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val mgr = context.getSystemService(LocaleManager::class.java) ?: return
            val target = if (clean.isBlank()) {
                LocaleList.getEmptyLocaleList()
            } else {
                LocaleList.forLanguageTags(clean)
            }
            mgr.applicationLocales = target
        } else {
            val targetLocale = if (clean.isNotBlank()) {
                Locale.forLanguageTag(clean)
            } else {
                android.content.res.Resources.getSystem().configuration.locales[0] ?: Locale.getDefault()
            }
            Locale.setDefault(targetLocale)
            findActivity(context)?.recreate()
        }

        // Refresh channel labels, home/lock-screen widgets, and Quick Settings tiles for the new locale.
        runCatching {
            val localizedCtx = wrapContext(appCtx)
            com.openzeekr.app.util.CarNotifier.refreshChannels(localizedCtx)
            com.openzeekr.app.smartclimate.SmartClimateLockWidget.refreshAll(localizedCtx)
            com.openzeekr.app.btautosentry.SentryLockWidget.refreshAll(localizedCtx)
            com.openzeekr.app.parkgate.ValetLockWidget.refreshAll(localizedCtx)
            com.openzeekr.app.smartclimate.SmartClimateTileService.requestRefresh(localizedCtx)
        }
    }

    fun wrapContext(base: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return base
        val prefs = base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val clean = normalizeTag(prefs.getString(KEY_LANG_TAG, TAG_SYSTEM).orEmpty())
        if (clean.isBlank()) return base
        val locale = Locale.forLanguageTag(clean)
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        return base.createConfigurationContext(config)
    }

    internal fun normalizeTag(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return TAG_SYSTEM
        val lower = trimmed.lowercase(Locale.ROOT)
        return when {
            lower == "en" || lower.startsWith("en-") || lower.startsWith("en_") -> TAG_ENGLISH
            lower == "es" || lower.startsWith("es-") || lower.startsWith("es_") -> TAG_SPANISH
            else -> trimmed
        }
    }

    private tailrec fun findActivity(context: Context?): Activity? = when (context) {
        is Activity -> context
        is ContextWrapper -> findActivity(context.baseContext)
        else -> null
    }
}
