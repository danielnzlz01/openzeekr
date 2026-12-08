package com.openzeekr.app.btautosentry

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.openzeekr.app.DepsHolder
import com.openzeekr.app.R
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.resilience.CloudRetryPolicy
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.CarNotifier
import com.openzeekr.app.util.Logx
import java.util.concurrent.TimeUnit

/**
 * Compact 56x56dp Samsung One UI Lock Screen / AOD & Home Screen status indicator for Sentry mode.
 *
 * - Automatically updates whenever Auto-Sentry arms the car, `SecurityScreen` / `QuickActionWidget`
 *   reads or toggles Sentry, or car Bluetooth connects (`ACTION_ACL_CONNECTED` -> Off).
 * - Tapping the tile refreshes live `getVehicleState` (`vstdModeState == "1"`) from the car
 *   without risking accidental lock-screen disarming.
 * - When a refresh fails offline, preserves the last confirmed state as `Armed?` / `Off?` (instead
 *   of wiping to `Unknown`) and schedules one automatic retry once network connectivity returns.
 */
object SentryLockWidget {

    enum class DisplayState {
        UNKNOWN,
        OFF,
        ARMED,
        SYNCING,
        OFFLINE,
    }

    private const val PREFS_NAME = "sentry_lock_widget.prefs"
    private const val KEY_STATE = "state"
    private const val KEY_LAST_ARMED = "last_armed" // -1 = unknown, 0 = off, 1 = armed
    private const val SEM_WIDGET_STYLE = "semWidgetStyle"
    private const val SEM_STYLE_MONOTONE = 2
    private const val REQ_REFRESH = 4450
    internal const val ACTION_REFRESH = "com.openzeekr.app.btautosentry.REFRESH_SENTRY_WIDGET"

    fun currentState(context: Context): DisplayState {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_STATE, DisplayState.UNKNOWN.name)
            .orEmpty()
        return runCatching { DisplayState.valueOf(raw) }.getOrDefault(DisplayState.UNKNOWN)
    }

    internal fun lastConfirmedArmed(context: Context): Boolean? {
        val v = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_LAST_ARMED, -1)
        return when (v) {
            1 -> true
            0 -> false
            else -> null
        }
    }

    fun updateState(context: Context, armed: Boolean) {
        val appCtx = context.applicationContext
        val next = if (armed) DisplayState.ARMED else DisplayState.OFF
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STATE, next.name)
            .putInt(KEY_LAST_ARMED, if (armed) 1 else 0)
            .apply()
        com.openzeekr.app.parkeddrain.ParkedDrainStore.get(appCtx).recordSentryState(armed)
        com.openzeekr.app.carbridge.CarBridgeStore.get(appCtx).syncSentryStateFromCloud(armed)
        refreshAll(appCtx)
    }

    internal fun onSyncFailed(context: Context) {
        setState(context, DisplayState.OFFLINE)
    }

    internal fun setState(context: Context, state: DisplayState) {
        val appCtx = context.applicationContext
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STATE, state.name)
            .apply()
        refreshAll(appCtx)
    }

    fun refreshAll(context: Context) {
        val appCtx = context.applicationContext
        val mgr = AppWidgetManager.getInstance(appCtx) ?: return
        val state = currentState(appCtx)
        val ids = mgr.getAppWidgetIds(ComponentName(appCtx, SentryLockWidgetReceiver::class.java))
        for (id in ids) {
            val opts = runCatching { mgr.getAppWidgetOptions(id) }.getOrNull()
            mgr.updateAppWidget(id, buildViews(appCtx, state, isMonotoneHost(opts)))
        }
        com.openzeekr.app.widget.GroupedLockWidgets.refreshAll(appCtx)
        com.openzeekr.app.widget.QuickActionWidget.refreshAllAsync(appCtx)
        com.openzeekr.app.widget.SentryCheckTileService.requestRefresh(appCtx)
    }

    /**
     * Triggers an immediate Sentry status refresh from a widget or Quick Settings tile tap.
     * Checks connectivity synchronously so tapping while offline immediately shows `"Offline"`
     * (preserving last confirmed state as `"Armed?"`/`"Off?"`) and queues an automatic sync once
     * connectivity returns — never freezing indefinitely on `"Sync…"`.
     */
    fun requestLiveSync(context: Context) {
        val appCtx = context.applicationContext
        if (!hasInternetConnection(appCtx)) {
            onSyncFailed(appCtx)
            SentryStatusRefreshWorker.enqueueAutoRetry(appCtx, delaySec = 0L)
            return
        }
        setState(appCtx, DisplayState.SYNCING)
        SentryStatusRefreshWorker.enqueue(appCtx)
    }

    private fun hasInternetConnection(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    internal fun isMonotoneHost(options: Bundle?): Boolean =
        options?.getInt(SEM_WIDGET_STYLE, 0) == SEM_STYLE_MONOTONE

    internal fun buildViews(
        context: Context,
        state: DisplayState,
        monotone: Boolean,
    ): RemoteViews {
        val layoutRes = if (monotone) R.layout.widget_sentry_mono else R.layout.widget_sentry_tiny
        val views = RemoteViews(context.packageName, layoutRes)
        val lastArmed = lastConfirmedArmed(context)

        val label = when (state) {
            DisplayState.ARMED -> context.getString(R.string.sentry_lock_widget_armed)
            DisplayState.OFF -> context.getString(R.string.sentry_lock_widget_off)
            DisplayState.SYNCING -> context.getString(R.string.sentry_lock_widget_syncing)
            DisplayState.OFFLINE -> when (lastArmed) {
                true -> context.getString(R.string.sentry_lock_widget_armed_stale)
                false -> context.getString(R.string.sentry_lock_widget_off_stale)
                null -> context.getString(R.string.sentry_lock_widget_offline)
            }
            DisplayState.UNKNOWN -> context.getString(R.string.sentry_lock_widget_unknown)
        }
        views.setTextViewText(R.id.widget_label, label)

        val showArmedShield = state == DisplayState.ARMED ||
            (state == DisplayState.OFFLINE && lastArmed == true)
        val iconRes = if (showArmedShield) R.drawable.ic_widget_sentry else R.drawable.ic_widget_sentry_off
        views.setImageViewResource(R.id.widget_icon, iconRes)

        val bgRes = if (showArmedShield && !monotone) {
            R.drawable.bg_lock_widget_pill_sentry
        } else {
            R.drawable.bg_lock_widget_pill
        }
        views.setImageViewResource(android.R.id.background, bgRes)

        val iconTint = when {
            monotone -> Color.WHITE
            state == DisplayState.ARMED -> Color.parseColor("#46D8A0")
            state == DisplayState.SYNCING -> Color.parseColor("#5AA9FF")
            state == DisplayState.OFFLINE -> Color.parseColor("#F5B942")
            else -> Color.parseColor("#B9C2C8")
        }
        views.setInt(R.id.widget_icon, "setColorFilter", iconTint)

        val tapIntent = Intent(context, SentryLockWidgetReceiver::class.java).apply {
            action = ACTION_REFRESH
        }
        val pi = PendingIntent.getBroadcast(
            context,
            REQ_REFRESH,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        views.setOnClickPendingIntent(R.id.widget_root, pi)
        return views
    }
}

/** Compact Samsung One UI Lock Screen / AOD & Home widget showing live Sentry armed status. */
class SentryLockWidgetReceiver : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == SentryLockWidget.ACTION_REFRESH) {
            SentryLockWidget.requestLiveSync(context.applicationContext)
            return
        }
        super.onReceive(context, intent)
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val state = SentryLockWidget.currentState(context)
        for (id in appWidgetIds) {
            val opts = runCatching { appWidgetManager.getAppWidgetOptions(id) }.getOrNull()
            appWidgetManager.updateAppWidget(
                id,
                SentryLockWidget.buildViews(context, state, SentryLockWidget.isMonotoneHost(opts)),
            )
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        val state = SentryLockWidget.currentState(context)
        appWidgetManager.updateAppWidget(
            appWidgetId,
            SentryLockWidget.buildViews(context, state, SentryLockWidget.isMonotoneHost(newOptions)),
        )
    }
}

/** Expedited worker that queries live `getVehicleState` (`vstdModeState`) when user taps the Sentry widget. */
class SentryStatusRefreshWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        CarNotifier.ensureChannels(applicationContext)
        val notif = NotificationCompat.Builder(applicationContext, CarNotificationCategory.SECURITY.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(applicationContext.getString(R.string.sentry_lock_widget_label))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .build()
        return ForegroundInfo(NOTIF_ID_SYNC, notif)
    }

    override suspend fun doWork(): Result {
        val deps = (applicationContext as? DepsHolder)?.deps ?: run {
            SentryLockWidget.onSyncFailed(applicationContext)
            return Result.success()
        }
        val secrets = deps.config.current()
        if (secrets.vin.isBlank() || !secrets.cloudReady) {
            SentryLockWidget.setState(applicationContext, SentryLockWidget.DisplayState.UNKNOWN)
            return Result.success()
        }
        val isAutoRetry = inputData.getBoolean(KEY_AUTO_RETRY, false)
        when (val res = deps.control.controlState()) {
            is CallResult.Ok -> {
                val armed = res.value["vstdModeState"] == "1"
                Logx.d("btsentry", "sentry widget sync -> vstdModeState=${res.value["vstdModeState"]} (armed=$armed)")
                SentryLockWidget.updateState(applicationContext, armed)
            }
            is CallResult.Err -> {
                Logx.w("btsentry", "sentry widget sync failed (autoRetry=$isAutoRetry): ${res.message}")
                SentryLockWidget.onSyncFailed(applicationContext)
                if (!isAutoRetry && CloudRetryPolicy.isTransient(res.message)) {
                    enqueueAutoRetry(applicationContext, delaySec = 30L)
                }
            }
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "sentry_lock_widget_sync"
        private const val KEY_AUTO_RETRY = "auto_retry"
        private const val NOTIF_ID_SYNC = 4451
        private val NET_CONSTRAINTS = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        fun enqueue(context: Context) {
            val req = OneTimeWorkRequestBuilder<SentryStatusRefreshWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(workDataOf(KEY_AUTO_RETRY to false))
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, req)
        }

        internal fun enqueueAutoRetry(context: Context, delaySec: Long) {
            val builder = OneTimeWorkRequestBuilder<SentryStatusRefreshWorker>()
                .setConstraints(NET_CONSTRAINTS)
                .setInputData(workDataOf(KEY_AUTO_RETRY to true))
            if (delaySec > 0L) {
                builder.setInitialDelay(delaySec, TimeUnit.SECONDS)
            }
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, builder.build())
        }
    }
}
