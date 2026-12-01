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

        val label = context.getString(if (active) R.string.valet_widget_on else R.string.valet_widget_off)
        views.setTextViewText(R.id.widget_label, label)

        val iconRes = if (active) R.drawable.ic_widget_lock else R.drawable.ic_widget_unlock
        views.setImageViewResource(R.id.widget_icon, iconRes)

        val bgRes = if (active && !monotone) {
            R.drawable.bg_lock_widget_pill_sentry
        } else {
            R.drawable.bg_lock_widget_pill
        }
        views.setImageViewResource(android.R.id.background, bgRes)

        val iconTint = when {
            monotone -> Color.WHITE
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
            val store = ValetModeStore.get(appCtx)
            if (store.current().isValetActive) {
                store.finishValetSession()
                ParkGateWorker.cancelValetLoop(appCtx)
                Logx.d("parkgate", "Valet Mode turned OFF via widget")
            } else {
                val cachedOdo = (appCtx as? DepsHolder)?.deps?.vehicleState?.state?.value
                    ?.additionalVehicleStatus?.maintenanceStatus?.odometer
                val deviceName = BtAutoSentryStore.get(appCtx).current().deviceName.ifBlank { "Zeekr" }
                store.startValetSession(initialOdometerKm = cachedOdo)
                ParkGateWorker.cancelAutomaticGate(appCtx)
                ParkGateWorker.enqueueValetPoll(appCtx, deviceName, delaySec = 10)
                Logx.d("parkgate", "Valet Mode turned ON via widget")
            }
            ValetLockWidget.refreshAll(appCtx)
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
