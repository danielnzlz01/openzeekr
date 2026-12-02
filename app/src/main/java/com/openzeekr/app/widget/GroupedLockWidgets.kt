package com.openzeekr.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.RemoteViews
import com.openzeekr.app.R
import com.openzeekr.app.btautosentry.SentryLockWidget
import com.openzeekr.app.btautosentry.SentryLockWidgetReceiver
import com.openzeekr.app.parkgate.ValetLockWidget
import com.openzeekr.app.parkgate.ValetLockWidgetReceiver
import com.openzeekr.app.parkgate.ValetModeStore
import com.openzeekr.app.smartclimate.SmartClimateActionReceiver
import com.openzeekr.app.smartclimate.SmartClimateStore

/**
 * Grouped Samsung One UI (`SEP10+`) `2x1` (`small`) Lock Screen / AOD + Home widgets:
 *
 *  - **Option 1a — Climate (`2x1`):** `[ Heat | Cool ]`
 *  - **Option 1b — Security (`2x1`):** `[ Sentry Check | Valet Mode ]`
 *  - **Option 2  — All-in-One (`2x1`):** `[ Heat | Cool | Sentry | Valet ]`
 *
 * All individual `1x1` (`tiny`) widgets remain available too for custom layouts.
 */
object GroupedLockWidgets {

    private const val SEM_WIDGET_STYLE = "semWidgetStyle"
    private const val SEM_STYLE_MONOTONE = 2

    private const val REQ_HEAT = 4910
    private const val REQ_COOL = 4911
    private const val REQ_SENTRY = 4912
    private const val REQ_VALET = 4913

    fun refreshAll(context: Context) {
        val appCtx = context.applicationContext
        val mgr = AppWidgetManager.getInstance(appCtx) ?: return

        val climateIds = mgr.getAppWidgetIds(ComponentName(appCtx, ClimateGroupLockWidgetReceiver::class.java))
        for (id in climateIds) {
            val opts = runCatching { mgr.getAppWidgetOptions(id) }.getOrNull()
            mgr.updateAppWidget(id, buildClimateViews(appCtx, isMonotoneHost(opts)))
        }

        val securityIds = mgr.getAppWidgetIds(ComponentName(appCtx, SecurityGroupLockWidgetReceiver::class.java))
        for (id in securityIds) {
            val opts = runCatching { mgr.getAppWidgetOptions(id) }.getOrNull()
            mgr.updateAppWidget(id, buildSecurityViews(appCtx, isMonotoneHost(opts)))
        }

        val allIds = mgr.getAppWidgetIds(ComponentName(appCtx, AllInOneLockWidgetReceiver::class.java))
        for (id in allIds) {
            val opts = runCatching { mgr.getAppWidgetOptions(id) }.getOrNull()
            mgr.updateAppWidget(id, buildAllInOneViews(appCtx, isMonotoneHost(opts)))
        }
    }

    internal fun isMonotoneHost(options: Bundle?): Boolean =
        options?.getInt(SEM_WIDGET_STYLE, 0) == SEM_STYLE_MONOTONE

    private fun heatPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQ_HEAT,
            Intent(context, SmartClimateActionReceiver::class.java).apply {
                action = SmartClimateActionReceiver.ACTION_TOGGLE_HEAT
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun coolPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQ_COOL,
            Intent(context, SmartClimateActionReceiver::class.java).apply {
                action = SmartClimateActionReceiver.ACTION_TOGGLE_COOL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun sentryPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQ_SENTRY,
            Intent(context, SentryLockWidgetReceiver::class.java).apply {
                action = SentryLockWidget.ACTION_REFRESH
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun valetPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQ_VALET,
            Intent(context, ValetLockWidgetReceiver::class.java).apply {
                action = ValetLockWidget.ACTION_TOGGLE_VALET
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    internal fun buildClimateViews(context: Context, monotone: Boolean): RemoteViews {
        val layoutRes = if (monotone) R.layout.widget_group_climate_mono else R.layout.widget_group_climate_small
        val views = RemoteViews(context.packageName, layoutRes)
        val cfg = SmartClimateStore.get(context).current()
        val targetStr = SmartClimateStore.formatCompactTemp(cfg.targetTempC)

        // Left slot: Smart Heat
        val heatActive = cfg.activeMode == SmartClimateStore.Mode.HEAT
        val heatRapid = heatActive && cfg.currentSetpointSentC >= SmartClimateStore.RAPID_HEAT_TEMP_C - 0.05
        val heatPending = WidgetConfirmGuard.pendingFor(context, WidgetConfirmGuard.GuardedAction.SMART_HEAT)
        val heatLabel = when {
            heatPending != null -> context.getString(
                if (heatPending.turningOn) R.string.widget_confirm_pill_on else R.string.widget_confirm_pill_off,
            )
            !heatActive -> context.getString(R.string.widget_label_heat_idle)
            cfg.retryAttempt > 0 -> context.getString(R.string.smart_climate_widget_retry)
            heatRapid -> "28°→${targetStr}°"
            else -> "ON ${targetStr}°"
        }
        views.setTextViewText(R.id.label_left, heatLabel)
        views.setInt(
            R.id.slot_left,
            "setBackgroundResource",
            if (!monotone && (heatActive || heatPending != null)) R.drawable.bg_lock_widget_pill_heat else 0,
        )
        views.setInt(
            R.id.icon_left,
            "setColorFilter",
            when {
                monotone || heatActive || heatPending != null -> Color.WHITE
                else -> Color.parseColor("#F5B740")
            },
        )
        views.setOnClickPendingIntent(R.id.slot_left, heatPendingIntent(context))

        // Right slot: Smart Cool
        val coolActive = cfg.activeMode == SmartClimateStore.Mode.COOL
        val coolRapid = coolActive && cfg.currentSetpointSentC <= SmartClimateStore.RAPID_COOL_TEMP_C + 0.05
        val coolPending = WidgetConfirmGuard.pendingFor(context, WidgetConfirmGuard.GuardedAction.SMART_COOL)
        val coolLabel = when {
            coolPending != null -> context.getString(
                if (coolPending.turningOn) R.string.widget_confirm_pill_on else R.string.widget_confirm_pill_off,
            )
            !coolActive -> context.getString(R.string.widget_label_cool_idle)
            cfg.retryAttempt > 0 -> context.getString(R.string.smart_climate_widget_retry)
            coolRapid -> "16°→${targetStr}°"
            else -> "ON ${targetStr}°"
        }
        views.setTextViewText(R.id.label_right, coolLabel)
        views.setInt(
            R.id.slot_right,
            "setBackgroundResource",
            when {
                monotone -> 0
                coolPending != null -> R.drawable.bg_lock_widget_pill_heat
                coolActive -> R.drawable.bg_lock_widget_pill_cool
                else -> 0
            },
        )
        views.setInt(
            R.id.icon_right,
            "setColorFilter",
            when {
                monotone || coolActive || coolPending != null -> Color.WHITE
                else -> Color.parseColor("#5AA9FF")
            },
        )
        views.setOnClickPendingIntent(R.id.slot_right, coolPendingIntent(context))
        return views
    }

    internal fun buildSecurityViews(context: Context, monotone: Boolean): RemoteViews {
        val layoutRes = if (monotone) R.layout.widget_group_security_mono else R.layout.widget_group_security_small
        val views = RemoteViews(context.packageName, layoutRes)

        // Left slot: Sentry live status check
        val sentryState = SentryLockWidget.currentState(context)
        val lastArmed = SentryLockWidget.lastConfirmedArmed(context)
        val sentryArmed = sentryState == SentryLockWidget.DisplayState.ARMED ||
            (sentryState == SentryLockWidget.DisplayState.OFFLINE && lastArmed == true)
        val sentryLabel = when (sentryState) {
            SentryLockWidget.DisplayState.ARMED -> context.getString(R.string.sentry_lock_widget_armed)
            SentryLockWidget.DisplayState.OFF -> context.getString(R.string.sentry_lock_widget_off)
            SentryLockWidget.DisplayState.SYNCING -> context.getString(R.string.sentry_lock_widget_syncing)
            SentryLockWidget.DisplayState.OFFLINE -> when (lastArmed) {
                true -> context.getString(R.string.sentry_lock_widget_armed_stale)
                false -> context.getString(R.string.sentry_lock_widget_off_stale)
                null -> context.getString(R.string.sentry_lock_widget_offline)
            }
            SentryLockWidget.DisplayState.UNKNOWN -> context.getString(R.string.sentry_lock_widget_unknown)
        }
        views.setTextViewText(R.id.label_left, sentryLabel)
        views.setImageViewResource(
            R.id.icon_left,
            if (sentryArmed) R.drawable.ic_widget_sentry else R.drawable.ic_widget_sentry_off,
        )
        views.setInt(
            R.id.slot_left,
            "setBackgroundResource",
            if (!monotone && sentryArmed) R.drawable.bg_lock_widget_pill_sentry else 0,
        )
        views.setInt(
            R.id.icon_left,
            "setColorFilter",
            when {
                monotone -> Color.WHITE
                sentryState == SentryLockWidget.DisplayState.ARMED -> Color.parseColor("#46D8A0")
                sentryState == SentryLockWidget.DisplayState.SYNCING -> Color.parseColor("#5AA9FF")
                sentryState == SentryLockWidget.DisplayState.OFFLINE -> Color.parseColor("#F5B942")
                else -> Color.parseColor("#B9C2C8")
            },
        )
        views.setOnClickPendingIntent(R.id.slot_left, sentryPendingIntent(context))

        // Right slot: Valet Mode
        val valetActive = ValetModeStore.get(context).current().isValetActive
        val valetPending = WidgetConfirmGuard.pendingFor(context, WidgetConfirmGuard.GuardedAction.VALET)
        val valetLabel = when {
            valetPending != null -> context.getString(
                if (valetPending.turningOn) R.string.widget_confirm_pill_on else R.string.widget_confirm_pill_off,
            )
            valetActive -> context.getString(R.string.valet_widget_on)
            else -> context.getString(R.string.valet_widget_off)
        }
        views.setTextViewText(R.id.label_right, valetLabel)
        views.setImageViewResource(
            R.id.icon_right,
            if (valetActive) R.drawable.ic_widget_lock else R.drawable.ic_widget_unlock,
        )
        views.setInt(
            R.id.slot_right,
            "setBackgroundResource",
            when {
                monotone -> 0
                valetPending != null -> R.drawable.bg_lock_widget_pill_heat
                valetActive -> R.drawable.bg_lock_widget_pill_sentry
                else -> 0
            },
        )
        views.setInt(
            R.id.icon_right,
            "setColorFilter",
            when {
                monotone || valetPending != null -> Color.WHITE
                valetActive -> Color.parseColor("#46D8A0")
                else -> Color.parseColor("#B9C2C8")
            },
        )
        views.setOnClickPendingIntent(R.id.slot_right, valetPendingIntent(context))
        return views
    }

    internal fun buildAllInOneViews(context: Context, monotone: Boolean): RemoteViews {
        val layoutRes = if (monotone) R.layout.widget_group_all4_mono else R.layout.widget_group_all4_small
        val views = RemoteViews(context.packageName, layoutRes)
        val cfg = SmartClimateStore.get(context).current()
        val sentryState = SentryLockWidget.currentState(context)
        val lastArmed = SentryLockWidget.lastConfirmedArmed(context)
        val sentryArmed = sentryState == SentryLockWidget.DisplayState.ARMED ||
            (sentryState == SentryLockWidget.DisplayState.OFFLINE && lastArmed == true)
        val valetActive = ValetModeStore.get(context).current().isValetActive
        val brightText = Color.WHITE
        val dimText = Color.parseColor("#99FFFFFF")

        val heatActive = cfg.activeMode == SmartClimateStore.Mode.HEAT
        val heatPending = WidgetConfirmGuard.pendingFor(context, WidgetConfirmGuard.GuardedAction.SMART_HEAT)
        views.setTextViewText(
            R.id.label_heat,
            when {
                heatPending != null -> context.getString(
                    if (heatPending.turningOn) R.string.widget_confirm_pill_on else R.string.widget_confirm_pill_off,
                )
                heatActive && cfg.retryAttempt > 0 -> "↻"
                heatActive -> "ON"
                else -> "·"
            },
        )
        views.setTextColor(R.id.label_heat, if (heatActive || heatPending != null) brightText else dimText)
        views.setInt(
            R.id.slot_heat,
            "setBackgroundResource",
            if (!monotone && (heatActive || heatPending != null)) R.drawable.bg_lock_widget_pill_heat else 0,
        )
        views.setInt(
            R.id.icon_heat,
            "setColorFilter",
            if (monotone || heatActive || heatPending != null) Color.WHITE else Color.parseColor("#F5B740"),
        )
        views.setOnClickPendingIntent(R.id.slot_heat, heatPendingIntent(context))

        val coolActive = cfg.activeMode == SmartClimateStore.Mode.COOL
        val coolPending = WidgetConfirmGuard.pendingFor(context, WidgetConfirmGuard.GuardedAction.SMART_COOL)
        views.setTextViewText(
            R.id.label_cool,
            when {
                coolPending != null -> context.getString(
                    if (coolPending.turningOn) R.string.widget_confirm_pill_on else R.string.widget_confirm_pill_off,
                )
                coolActive && cfg.retryAttempt > 0 -> "↻"
                coolActive -> "ON"
                else -> "·"
            },
        )
        views.setTextColor(R.id.label_cool, if (coolActive || coolPending != null) brightText else dimText)
        views.setInt(
            R.id.slot_cool,
            "setBackgroundResource",
            when {
                monotone -> 0
                coolPending != null -> R.drawable.bg_lock_widget_pill_heat
                coolActive -> R.drawable.bg_lock_widget_pill_cool
                else -> 0
            },
        )
        views.setInt(
            R.id.icon_cool,
            "setColorFilter",
            if (monotone || coolActive || coolPending != null) Color.WHITE else Color.parseColor("#5AA9FF"),
        )
        views.setOnClickPendingIntent(R.id.slot_cool, coolPendingIntent(context))

        views.setImageViewResource(
            R.id.icon_sentry,
            if (sentryArmed) R.drawable.ic_widget_sentry else R.drawable.ic_widget_sentry_off,
        )
        views.setTextViewText(
            R.id.label_sentry,
            when (sentryState) {
                SentryLockWidget.DisplayState.ARMED -> "ON"
                SentryLockWidget.DisplayState.SYNCING -> "…"
                SentryLockWidget.DisplayState.OFFLINE -> "?"
                else -> "·"
            },
        )
        views.setTextColor(
            R.id.label_sentry,
            if (sentryArmed || sentryState == SentryLockWidget.DisplayState.SYNCING || sentryState == SentryLockWidget.DisplayState.OFFLINE) {
                brightText
            } else {
                dimText
            },
        )
        views.setInt(
            R.id.slot_sentry,
            "setBackgroundResource",
            if (!monotone && sentryArmed) R.drawable.bg_lock_widget_pill_sentry else 0,
        )
        views.setInt(
            R.id.icon_sentry,
            "setColorFilter",
            when {
                monotone -> Color.WHITE
                sentryState == SentryLockWidget.DisplayState.ARMED -> Color.parseColor("#46D8A0")
                sentryState == SentryLockWidget.DisplayState.SYNCING -> Color.parseColor("#5AA9FF")
                sentryState == SentryLockWidget.DisplayState.OFFLINE -> Color.parseColor("#F5B942")
                else -> Color.parseColor("#B9C2C8")
            },
        )
        views.setOnClickPendingIntent(R.id.slot_sentry, sentryPendingIntent(context))

        val valetPending = WidgetConfirmGuard.pendingFor(context, WidgetConfirmGuard.GuardedAction.VALET)
        views.setImageViewResource(
            R.id.icon_valet,
            if (valetActive) R.drawable.ic_widget_lock else R.drawable.ic_widget_unlock,
        )
        views.setTextViewText(
            R.id.label_valet,
            when {
                valetPending != null -> context.getString(
                    if (valetPending.turningOn) R.string.widget_confirm_pill_on else R.string.widget_confirm_pill_off,
                )
                valetActive -> "ON"
                else -> "·"
            },
        )
        views.setTextColor(R.id.label_valet, if (valetActive || valetPending != null) brightText else dimText)
        views.setInt(
            R.id.slot_valet,
            "setBackgroundResource",
            when {
                monotone -> 0
                valetPending != null -> R.drawable.bg_lock_widget_pill_heat
                valetActive -> R.drawable.bg_lock_widget_pill_sentry
                else -> 0
            },
        )
        views.setInt(
            R.id.icon_valet,
            "setColorFilter",
            when {
                monotone || valetPending != null -> Color.WHITE
                valetActive -> Color.parseColor("#46D8A0")
                else -> Color.parseColor("#B9C2C8")
            },
        )
        views.setOnClickPendingIntent(R.id.slot_valet, valetPendingIntent(context))
        return views
    }
}

class ClimateGroupLockWidgetReceiver : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            val opts = runCatching { appWidgetManager.getAppWidgetOptions(id) }.getOrNull()
            appWidgetManager.updateAppWidget(
                id,
                GroupedLockWidgets.buildClimateViews(context, GroupedLockWidgets.isMonotoneHost(opts)),
            )
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        appWidgetManager.updateAppWidget(
            appWidgetId,
            GroupedLockWidgets.buildClimateViews(context, GroupedLockWidgets.isMonotoneHost(newOptions)),
        )
    }
}

class SecurityGroupLockWidgetReceiver : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            val opts = runCatching { appWidgetManager.getAppWidgetOptions(id) }.getOrNull()
            appWidgetManager.updateAppWidget(
                id,
                GroupedLockWidgets.buildSecurityViews(context, GroupedLockWidgets.isMonotoneHost(opts)),
            )
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        appWidgetManager.updateAppWidget(
            appWidgetId,
            GroupedLockWidgets.buildSecurityViews(context, GroupedLockWidgets.isMonotoneHost(newOptions)),
        )
    }
}

class AllInOneLockWidgetReceiver : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            val opts = runCatching { appWidgetManager.getAppWidgetOptions(id) }.getOrNull()
            appWidgetManager.updateAppWidget(
                id,
                GroupedLockWidgets.buildAllInOneViews(context, GroupedLockWidgets.isMonotoneHost(opts)),
            )
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        appWidgetManager.updateAppWidget(
            appWidgetId,
            GroupedLockWidgets.buildAllInOneViews(context, GroupedLockWidgets.isMonotoneHost(newOptions)),
        )
    }
}
