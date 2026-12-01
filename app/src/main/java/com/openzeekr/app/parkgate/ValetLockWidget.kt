package com.openzeekr.app.parkgate

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.RemoteViews
import com.openzeekr.app.DepsHolder
import com.openzeekr.app.R
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.util.Logx

/**
 * 1-tap Home & Samsung Lock-Screen / AOD widget to toggle Manual Valet Mode when handing over the key.
 */
object ValetLockWidget {

    private const val SEM_WIDGET_STYLE = "semWidgetStyle"
    private const val SEM_STYLE_MONOTONE = 2
    private const val REQ_TOGGLE = 4460
    internal const val ACTION_TOGGLE_VALET = "com.openzeekr.app.parkgate.TOGGLE_VALET_WIDGET"

    fun refreshAll(context: Context) {
        val appCtx = context.applicationContext
        val mgr = AppWidgetManager.getInstance(appCtx) ?: return
        val active = ValetModeStore.get(appCtx).current().isValetActive
        val ids = mgr.getAppWidgetIds(ComponentName(appCtx, ValetLockWidgetReceiver::class.java))
        for (id in ids) {
            val opts = runCatching { mgr.getAppWidgetOptions(id) }.getOrNull()
            mgr.updateAppWidget(id, buildViews(appCtx, active, isMonotoneHost(opts)))
        }
        com.openzeekr.app.widget.GroupedLockWidgets.refreshAll(appCtx)
        com.openzeekr.app.widget.ValetModeTileService.requestRefresh(appCtx)
    }

    internal fun isMonotoneHost(options: Bundle?): Boolean =
        options?.getInt(SEM_WIDGET_STYLE, 0) == SEM_STYLE_MONOTONE

    internal fun buildViews(
        context: Context,
        active: Boolean,
        monotone: Boolean,
    ): RemoteViews {
        val layoutRes = if (monotone) R.layout.widget_sentry_mono else R.layout.widget_sentry_tiny
        val views = RemoteViews(context.packageName, layoutRes)

        val pending = com.openzeekr.app.widget.WidgetConfirmGuard.pendingFor(
            context,
            com.openzeekr.app.widget.WidgetConfirmGuard.GuardedAction.VALET,
        )
        val label = when {
            pending != null -> context.getString(
                if (pending.turningOn) R.string.widget_confirm_pill_on else R.string.widget_confirm_pill_off,
            )
            active -> context.getString(R.string.valet_widget_on)
            else -> context.getString(R.string.valet_widget_off)
        }
        views.setTextViewText(R.id.widget_label, label)

        val iconRes = if (active) R.drawable.ic_widget_lock else R.drawable.ic_widget_unlock
        views.setImageViewResource(R.id.widget_icon, iconRes)

        val bgRes = when {
            monotone -> R.drawable.bg_lock_widget_pill
            pending != null -> R.drawable.bg_lock_widget_pill_heat
            active -> R.drawable.bg_lock_widget_pill_sentry
            else -> R.drawable.bg_lock_widget_pill
        }
        views.setImageViewResource(android.R.id.background, bgRes)

        val iconTint = when {
            monotone -> Color.WHITE
            pending != null -> Color.WHITE
            active -> Color.parseColor("#46D8A0")
            else -> Color.parseColor("#B9C2C8")
        }
        views.setInt(R.id.widget_icon, "setColorFilter", iconTint)

        val tapIntent = Intent(context, ValetLockWidgetReceiver::class.java).apply {
            action = ACTION_TOGGLE_VALET
        }
        val pi = PendingIntent.getBroadcast(
            context,
            REQ_TOGGLE,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        views.setOnClickPendingIntent(R.id.widget_root, pi)
        return views
    }
}

class ValetLockWidgetReceiver : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ValetLockWidget.ACTION_TOGGLE_VALET) {
            val appCtx = context.applicationContext
            val active = ValetModeStore.get(appCtx).current().isValetActive
            com.openzeekr.app.widget.WidgetConfirmGuard.handleWidgetTap(
                appCtx,
                com.openzeekr.app.widget.WidgetConfirmGuard.GuardedAction.VALET,
                currentlyActive = active,
            )
            return
        }
        super.onReceive(context, intent)
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val active = ValetModeStore.get(context).current().isValetActive
        for (id in appWidgetIds) {
            val opts = runCatching { appWidgetManager.getAppWidgetOptions(id) }.getOrNull()
            appWidgetManager.updateAppWidget(
                id,
                ValetLockWidget.buildViews(context, active, ValetLockWidget.isMonotoneHost(opts)),
            )
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        val active = ValetModeStore.get(context).current().isValetActive
        appWidgetManager.updateAppWidget(
            appWidgetId,
            ValetLockWidget.buildViews(context, active, ValetLockWidget.isMonotoneHost(newOptions)),
        )
    }
}
