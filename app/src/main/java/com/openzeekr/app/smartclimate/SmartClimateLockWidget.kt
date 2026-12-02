package com.openzeekr.app.smartclimate

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.RemoteViews
import androidx.core.content.IntentCompat
import com.openzeekr.app.R
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.util.Logx
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Samsung One UI (`SEP10`) Lock Screen & Always-On Display (AOD) 1x1 brief widgets + Home Screen
 * shortcuts for one-tap **Rapid Cool -> Hold** and **Rapid Heat -> Hold** without unlocking the phone.
 */
object SmartClimateLockWidget {

    private const val SEM_WIDGET_STYLE = "semWidgetStyle"
    private const val SEM_STYLE_MONOTONE = 2
    private const val REQ_TOGGLE_COOL = 4420
    private const val REQ_TOGGLE_HEAT = 4421

    fun refreshAll(context: Context) {
        val appCtx = context.applicationContext
        val mgr = AppWidgetManager.getInstance(appCtx) ?: return
        val cfg = SmartClimateStore.get(appCtx).current()

        val coolIds = mgr.getAppWidgetIds(ComponentName(appCtx, SmartCoolLockWidgetReceiver::class.java))
        for (id in coolIds) {
            val opts = runCatching { mgr.getAppWidgetOptions(id) }.getOrNull()
            mgr.updateAppWidget(id, buildCoolViews(appCtx, cfg, isMonotoneHost(opts)))
        }

        val heatIds = mgr.getAppWidgetIds(ComponentName(appCtx, SmartHeatLockWidgetReceiver::class.java))
        for (id in heatIds) {
            val opts = runCatching { mgr.getAppWidgetOptions(id) }.getOrNull()
            mgr.updateAppWidget(id, buildHeatViews(appCtx, cfg, isMonotoneHost(opts)))
        }

        com.openzeekr.app.widget.GroupedLockWidgets.refreshAll(appCtx)
    }

    internal fun isMonotoneHost(options: Bundle?): Boolean =
        options?.getInt(SEM_WIDGET_STYLE, 0) == SEM_STYLE_MONOTONE

    internal fun buildCoolViews(
        context: Context,
        cfg: SmartClimateStore.Config,
        monotone: Boolean,
    ): RemoteViews {
        val layoutRes = if (monotone) R.layout.widget_smart_cool_mono else R.layout.widget_smart_cool_tiny
        val views = RemoteViews(context.packageName, layoutRes)
        val targetStr = SmartClimateStore.formatCompactTemp(cfg.targetTempC)
        val isActive = cfg.activeMode == SmartClimateStore.Mode.COOL
        val isRapid = isActive && cfg.currentSetpointSentC <= SmartClimateStore.RAPID_COOL_TEMP_C + 0.05
        val pending = com.openzeekr.app.widget.WidgetConfirmGuard.pendingFor(
            context,
            com.openzeekr.app.widget.WidgetConfirmGuard.GuardedAction.SMART_COOL,
        )

        val label = when {
            pending != null -> context.getString(
                if (pending.turningOn) R.string.widget_confirm_pill_on else R.string.widget_confirm_pill_off,
            )
            !isActive -> context.getString(R.string.widget_label_cool_idle)
            cfg.retryAttempt > 0 -> context.getString(R.string.smart_climate_widget_retry)
            isRapid -> "16°→${targetStr}°"
            else -> "ON ${targetStr}°"
        }
        views.setTextViewText(R.id.widget_label, label)

        val bgRes = when {
            monotone -> R.drawable.bg_lock_widget_pill
            pending != null -> R.drawable.bg_lock_widget_pill_heat
            isActive -> R.drawable.bg_lock_widget_pill_cool
            else -> R.drawable.bg_lock_widget_pill
        }
        views.setImageViewResource(android.R.id.background, bgRes)
        val iconTint = when {
            monotone -> Color.WHITE
            pending != null -> Color.WHITE
            isActive -> Color.WHITE
            else -> Color.parseColor("#5AA9FF")
        }
        views.setInt(R.id.widget_icon, "setColorFilter", iconTint)

        val tapIntent = Intent(context, SmartClimateActionReceiver::class.java).apply {
            action = SmartClimateActionReceiver.ACTION_TOGGLE_COOL
        }
        val pi = PendingIntent.getBroadcast(
            context,
            REQ_TOGGLE_COOL,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        views.setOnClickPendingIntent(R.id.widget_root, pi)
        return views
    }

    internal fun buildHeatViews(
        context: Context,
        cfg: SmartClimateStore.Config,
        monotone: Boolean,
    ): RemoteViews {
        val layoutRes = if (monotone) R.layout.widget_smart_heat_mono else R.layout.widget_smart_heat_tiny
        val views = RemoteViews(context.packageName, layoutRes)
        val targetStr = SmartClimateStore.formatCompactTemp(cfg.targetTempC)
        val isActive = cfg.activeMode == SmartClimateStore.Mode.HEAT
        val isRapid = isActive && cfg.currentSetpointSentC >= SmartClimateStore.RAPID_HEAT_TEMP_C - 0.05
        val pending = com.openzeekr.app.widget.WidgetConfirmGuard.pendingFor(
            context,
            com.openzeekr.app.widget.WidgetConfirmGuard.GuardedAction.SMART_HEAT,
        )

        val label = when {
            pending != null -> context.getString(
                if (pending.turningOn) R.string.widget_confirm_pill_on else R.string.widget_confirm_pill_off,
            )
            !isActive -> context.getString(R.string.widget_label_heat_idle)
            cfg.retryAttempt > 0 -> context.getString(R.string.smart_climate_widget_retry)
            isRapid -> "28°→${targetStr}°"
            else -> "ON ${targetStr}°"
        }
        views.setTextViewText(R.id.widget_label, label)

        val bgRes = when {
            monotone -> R.drawable.bg_lock_widget_pill
            pending != null -> R.drawable.bg_lock_widget_pill_heat
            isActive -> R.drawable.bg_lock_widget_pill_heat
            else -> R.drawable.bg_lock_widget_pill
        }
        views.setImageViewResource(android.R.id.background, bgRes)
        val iconTint = when {
            monotone -> Color.WHITE
            pending != null -> Color.WHITE
            isActive -> Color.WHITE
            else -> Color.parseColor("#F5B740")
        }
        views.setInt(R.id.widget_icon, "setColorFilter", iconTint)

        val tapIntent = Intent(context, SmartClimateActionReceiver::class.java).apply {
            action = SmartClimateActionReceiver.ACTION_TOGGLE_HEAT
        }
        val pi = PendingIntent.getBroadcast(
            context,
            REQ_TOGGLE_HEAT,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        views.setOnClickPendingIntent(R.id.widget_root, pi)
        return views
    }
}

/** 1x1 Samsung One UI Lock Screen / AOD + Home widget for Rapid Cool (`16 °C -> 20 °C` Hold). */
class SmartCoolLockWidgetReceiver : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val cfg = SmartClimateStore.get(context).current()
        for (id in appWidgetIds) {
            val opts = runCatching { appWidgetManager.getAppWidgetOptions(id) }.getOrNull()
            appWidgetManager.updateAppWidget(
                id,
                SmartClimateLockWidget.buildCoolViews(context, cfg, SmartClimateLockWidget.isMonotoneHost(opts)),
            )
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        val cfg = SmartClimateStore.get(context).current()
        appWidgetManager.updateAppWidget(
            appWidgetId,
            SmartClimateLockWidget.buildCoolViews(context, cfg, SmartClimateLockWidget.isMonotoneHost(newOptions)),
        )
    }
}

/** 1x1 Samsung One UI Lock Screen / AOD + Home widget for Rapid Heat (`28 °C -> target` Hold). */
class SmartHeatLockWidgetReceiver : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val cfg = SmartClimateStore.get(context).current()
        for (id in appWidgetIds) {
            val opts = runCatching { appWidgetManager.getAppWidgetOptions(id) }.getOrNull()
            appWidgetManager.updateAppWidget(
                id,
                SmartClimateLockWidget.buildHeatViews(context, cfg, SmartClimateLockWidget.isMonotoneHost(opts)),
            )
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        val cfg = SmartClimateStore.get(context).current()
        appWidgetManager.updateAppWidget(
            appWidgetId,
            SmartClimateLockWidget.buildHeatViews(context, cfg, SmartClimateLockWidget.isMonotoneHost(newOptions)),
        )
    }
}

/**
 * Non-exported receiver (`android:exported="false"`) for internal Lock Screen / AOD widget taps
 * and Smart Climate notification Stop/Retry buttons.
 */
class SmartClimateActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        when (intent?.action) {
            ACTION_TOGGLE_COOL -> {
                val curActive = SmartClimateStore.get(appCtx).current().activeMode == SmartClimateStore.Mode.COOL
                com.openzeekr.app.widget.WidgetConfirmGuard.handleWidgetTap(
                    appCtx,
                    com.openzeekr.app.widget.WidgetConfirmGuard.GuardedAction.SMART_COOL,
                    currentlyActive = curActive,
                )
            }
            ACTION_TOGGLE_HEAT -> {
                val curActive = SmartClimateStore.get(appCtx).current().activeMode == SmartClimateStore.Mode.HEAT
                com.openzeekr.app.widget.WidgetConfirmGuard.handleWidgetTap(
                    appCtx,
                    com.openzeekr.app.widget.WidgetConfirmGuard.GuardedAction.SMART_HEAT,
                    currentlyActive = curActive,
                )
            }
            ACTION_RETRY_START -> {
                val rawMode = intent.getStringExtra(EXTRA_MODE).orEmpty()
                val mode = runCatching { SmartClimateStore.Mode.valueOf(rawMode) }
                    .getOrDefault(SmartClimateStore.Mode.COOL)
                SmartClimateWorker.startMode(appCtx, mode)
            }
            ACTION_STOP_USER -> {
                val timeStr = LocalTime.now().format(TIME_FMT)
                SmartClimateWorker.stopHold(
                    context = appCtx,
                    sendAcOff = true,
                    reasonSummary = appCtx.getString(R.string.smart_climate_status_stopped_user, timeStr),
                )
            }
        }
    }

    companion object {
        const val ACTION_TOGGLE_COOL = "com.openzeekr.app.smartclimate.TOGGLE_COOL"
        const val ACTION_TOGGLE_HEAT = "com.openzeekr.app.smartclimate.TOGGLE_HEAT"
        const val ACTION_RETRY_START = "com.openzeekr.app.smartclimate.RETRY_START"
        const val ACTION_STOP_USER = "com.openzeekr.app.smartclimate.STOP_USER"
        const val EXTRA_MODE = "extra_mode"
        internal val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
    }
}

/**
 * Exported receiver (`android:exported="true"`) listening ONLY for car Bluetooth
 * `ACTION_ACL_CONNECTED` so Smart Climate Hold completes cleanly when you enter the car.
 */
class SmartClimateBtReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        if (intent?.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        if (!BtAutoSentryStore.hasBluetoothConnectPermission(appCtx)) return
        val dev = runCatching {
            IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        }.getOrNull() ?: return
        val mac = runCatching { dev.address?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return
        val bonded = runCatching { dev.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
        val name = runCatching { dev.name?.trim().orEmpty() }.getOrDefault("")
        val targetMac = BtAutoSentryStore.get(appCtx).current().deviceMac
        if (!BtAutoSentryStore.matchesTargetDevice(targetMac, mac, name, isBonded = bonded)) return

        val timeStr = LocalTime.now().format(SmartClimateActionReceiver.TIME_FMT)
        Logx.d("smartclimate", "car Bluetooth connected -> completing Hold Until In Car & cancelling any pending offline stop")
        SmartClimateWorker.onCarBluetoothConnected(
            context = appCtx,
            reasonSummary = appCtx.getString(R.string.smart_climate_status_stopped_bt, timeStr),
        )
    }
}
