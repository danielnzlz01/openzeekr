package com.openzeekr.app.widget

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.openzeekr.app.DepsHolder
import com.openzeekr.app.R
import com.openzeekr.app.btautosentry.BtAutoSentryStore
import com.openzeekr.app.parkgate.ParkGateWorker
import com.openzeekr.app.parkgate.ValetLockWidget
import com.openzeekr.app.parkgate.ValetModeStore
import com.openzeekr.app.smartclimate.SmartClimateLockWidget
import com.openzeekr.app.smartclimate.SmartClimateStore
import com.openzeekr.app.smartclimate.SmartClimateWorker
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.CarNotifier
import com.openzeekr.app.util.Logx

/**
 * Hybrid pocket-proof confirmation guard for Smart Cool, Smart Heat, and Valet Mode widgets
 * (both ON and OFF transitions):
 *
 *  - **Tap #1:** arms a 12-second pending window, vibrates lightly, flips the widget label to
 *    `"On?"` / `"Off?"`, and posts a compact confirmation notification with `[Confirm]` & `[Cancel]`
 *    buttons that auto-dismisses after 12 seconds.
 *  - **Tap #2 on the widget** (after a 350 ms anti-mash debounce) **OR** tapping **`[Confirm]`**
 *    in the notification executes the toggle immediately.
 *  - Pocket brushes never trigger a toggle and auto-clear silently after 12 seconds.
 */
object WidgetConfirmGuard {

    enum class GuardedAction(val notifId: Int, val reqBase: Int) {
        SMART_COOL(notifId = 9501, reqBase = 4810),
        SMART_HEAT(notifId = 9502, reqBase = 4820),
        VALET(notifId = 9503, reqBase = 4830),
        ;

        companion object {
            fun fromName(raw: String?): GuardedAction? =
                entries.firstOrNull { it.name == raw }
        }
    }

    data class PendingConfirmation(
        val action: GuardedAction,
        val turningOn: Boolean,
        val armedAtMs: Long,
        val expiresAtMs: Long,
    )

    sealed interface TapOutcome {
        data class Armed(val turningOn: Boolean) : TapOutcome
        data object Debounced : TapOutcome
        data class Confirmed(val turningOn: Boolean) : TapOutcome
    }

    const val ARM_WINDOW_MS = 12_000L
    const val MIN_DOUBLE_TAP_GAP_MS = 350L

    private const val PREFS_NAME = "openzeekr_widget_confirm.prefs"
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val expireRunnables = HashMap<GuardedAction, Runnable>()

    /** Pure state evaluation for JVM unit tests. */
    internal fun evaluateTap(
        existing: PendingConfirmation?,
        action: GuardedAction,
        currentlyActive: Boolean,
        nowMs: Long,
    ): TapOutcome {
        if (existing != null && existing.action == action && nowMs <= existing.expiresAtMs) {
            val gap = nowMs - existing.armedAtMs
            if (gap < MIN_DOUBLE_TAP_GAP_MS) {
                return TapOutcome.Debounced
            }
            return TapOutcome.Confirmed(turningOn = existing.turningOn)
        }
        return TapOutcome.Armed(turningOn = !currentlyActive)
    }

    fun pendingFor(
        context: Context,
        action: GuardedAction,
        nowMs: Long = System.currentTimeMillis(),
    ): PendingConfirmation? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val expiresAt = prefs.getLong("${action.name}_exp", 0L)
        if (expiresAt <= 0L || nowMs > expiresAt) return null
        val armedAt = prefs.getLong("${action.name}_arm", 0L)
        val turningOn = prefs.getBoolean("${action.name}_on", true)
        return PendingConfirmation(
            action = action,
            turningOn = turningOn,
            armedAtMs = armedAt,
            expiresAtMs = expiresAt,
        )
    }

    private fun savePending(context: Context, pending: PendingConfirmation) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putLong("${pending.action.name}_arm", pending.armedAtMs)
            .putLong("${pending.action.name}_exp", pending.expiresAtMs)
            .putBoolean("${pending.action.name}_on", pending.turningOn)
            .apply()
    }

    fun clearPending(context: Context, action: GuardedAction) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .remove("${action.name}_arm")
            .remove("${action.name}_exp")
            .remove("${action.name}_on")
            .apply()
        expireRunnables.remove(action)?.let { mainHandler.removeCallbacks(it) }
        cancelExpireAlarm(appCtx, action)
        runCatching { NotificationManagerCompat.from(appCtx).cancel(action.notifId) }
    }

    /**
     * Entry point called by Smart Cool, Smart Heat, and Valet widgets when tapped.
     * Returns `true` if the action was confirmed and executed immediately (Tap #2), or `false`
     * if Tap #1 armed confirmation (or was debounced).
     */
    fun handleWidgetTap(context: Context, action: GuardedAction, currentlyActive: Boolean): Boolean {
        val appCtx = context.applicationContext
        val nowMs = System.currentTimeMillis()
        val existing = pendingFor(appCtx, action, nowMs)
        return when (val outcome = evaluateTap(existing, action, currentlyActive, nowMs)) {
            TapOutcome.Debounced -> {
                Logx.d("widget", "confirm guard debounced $action (pocket bounce)")
                false
            }
            is TapOutcome.Confirmed -> {
                clearPending(appCtx, action)
                vibrateConfirm(appCtx, strong = true)
                executeAction(appCtx, action, outcome.turningOn)
                refreshWidgetsFor(appCtx, action)
                true
            }
            is TapOutcome.Armed -> {
                val pending = PendingConfirmation(
                    action = action,
                    turningOn = outcome.turningOn,
                    armedAtMs = nowMs,
                    expiresAtMs = nowMs + ARM_WINDOW_MS,
                )
                savePending(appCtx, pending)
                vibrateConfirm(appCtx, strong = false)
                postConfirmNotification(appCtx, pending)
                scheduleExpireRefresh(appCtx, action)
                refreshWidgetsFor(appCtx, action)
                Logx.d("widget", "confirm guard armed $action (turningOn=${outcome.turningOn})")
                false
            }
        }
    }

    internal fun executeAction(context: Context, action: GuardedAction, turningOn: Boolean) {
        val appCtx = context.applicationContext
        when (action) {
            GuardedAction.SMART_COOL -> {
                val cur = SmartClimateStore.get(appCtx).current().activeMode
                if (turningOn) {
                    if (cur != SmartClimateStore.Mode.COOL) {
                        SmartClimateWorker.startMode(appCtx, SmartClimateStore.Mode.COOL)
                    }
                } else {
                    if (cur == SmartClimateStore.Mode.COOL) {
                        SmartClimateWorker.toggleMode(appCtx, SmartClimateStore.Mode.COOL)
                    }
                }
            }
            GuardedAction.SMART_HEAT -> {
                val cur = SmartClimateStore.get(appCtx).current().activeMode
                if (turningOn) {
                    if (cur != SmartClimateStore.Mode.HEAT) {
                        SmartClimateWorker.startMode(appCtx, SmartClimateStore.Mode.HEAT)
                    }
                } else {
                    if (cur == SmartClimateStore.Mode.HEAT) {
                        SmartClimateWorker.toggleMode(appCtx, SmartClimateStore.Mode.HEAT)
                    }
                }
            }
            GuardedAction.VALET -> {
                val store = ValetModeStore.get(appCtx)
                if (turningOn) {
                    if (!store.current().isValetActive) {
                        ParkGateWorker.startValetFromUser(appCtx, delaySec = 10)
                        Logx.d("parkgate", "Valet Mode turned ON (confirmed)")
                    }
                } else {
                    if (store.current().isValetActive) {
                        ParkGateWorker.stopValetFromUser(appCtx)
                        Logx.d("parkgate", "Valet Mode turned OFF (confirmed)")
                    }
                }
            }
        }
    }

    internal fun refreshWidgetsFor(context: Context, action: GuardedAction) {
        val appCtx = context.applicationContext
        when (action) {
            GuardedAction.SMART_COOL -> {
                SmartClimateLockWidget.refreshAll(appCtx)
                QuickActionWidget.refreshAllAsync(
                    appCtx,
                    clearStaleConfirmStatus = pendingFor(appCtx, GuardedAction.SMART_COOL) == null,
                )
            }
            GuardedAction.SMART_HEAT -> {
                SmartClimateLockWidget.refreshAll(appCtx)
            }
            GuardedAction.VALET -> {
                ValetLockWidget.refreshAll(appCtx)
            }
        }
    }

    private fun expirePendingIntent(context: Context, action: GuardedAction): PendingIntent {
        val intent = Intent(context, WidgetConfirmReceiver::class.java).apply {
            this.action = WidgetConfirmReceiver.ACTION_EXPIRE
            putExtra(WidgetConfirmReceiver.EXTRA_ACTION, action.name)
        }
        return PendingIntent.getBroadcast(
            context,
            action.reqBase + 3,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun cancelExpireAlarm(context: Context, action: GuardedAction) {
        runCatching {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager ?: return
            am.cancel(expirePendingIntent(context, action))
        }
    }

    private fun scheduleExpireRefresh(context: Context, action: GuardedAction) {
        val appCtx = context.applicationContext
        expireRunnables.remove(action)?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            clearPending(appCtx, action)
            refreshWidgetsFor(appCtx, action)
        }
        expireRunnables[action] = r
        mainHandler.postDelayed(r, ARM_WINDOW_MS + 250L)

        // Process-death / Samsung Freecess backup alarm so pills never get stuck on "On?"/"Off?".
        runCatching {
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager ?: return@runCatching
            am.set(
                android.app.AlarmManager.ELAPSED_REALTIME,
                android.os.SystemClock.elapsedRealtime() + ARM_WINDOW_MS + 500L,
                expirePendingIntent(appCtx, action),
            )
        }
    }

    private fun postConfirmNotification(context: Context, pending: PendingConfirmation) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val category = when (pending.action) {
            GuardedAction.SMART_COOL, GuardedAction.SMART_HEAT -> CarNotificationCategory.VEHICLE
            GuardedAction.VALET -> CarNotificationCategory.SECURITY
        }
        CarNotifier.ensureChannels(context)

        val smartTarget = SmartClimateStore.formatCompactTemp(SmartClimateStore.get(context).current().targetTempC)
        val title = when (pending.action) {
            GuardedAction.SMART_COOL -> context.getString(
                if (pending.turningOn) R.string.widget_confirm_enable_cool else R.string.widget_confirm_disable_cool,
                smartTarget,
            )
            GuardedAction.SMART_HEAT -> context.getString(
                if (pending.turningOn) R.string.widget_confirm_enable_heat else R.string.widget_confirm_disable_heat,
                smartTarget,
            )
            GuardedAction.VALET -> context.getString(
                if (pending.turningOn) R.string.widget_confirm_enable_valet else R.string.widget_confirm_disable_valet,
            )
        }
        val body = context.getString(R.string.widget_confirm_body)

        val confirmIntent = Intent(context, WidgetConfirmReceiver::class.java).apply {
            action = WidgetConfirmReceiver.ACTION_CONFIRM
            putExtra(WidgetConfirmReceiver.EXTRA_ACTION, pending.action.name)
            putExtra(WidgetConfirmReceiver.EXTRA_TURNING_ON, pending.turningOn)
        }
        val confirmPi = PendingIntent.getBroadcast(
            context,
            pending.action.reqBase + 1,
            confirmIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val cancelIntent = Intent(context, WidgetConfirmReceiver::class.java).apply {
            action = WidgetConfirmReceiver.ACTION_CANCEL
            putExtra(WidgetConfirmReceiver.EXTRA_ACTION, pending.action.name)
        }
        val cancelPi = PendingIntent.getBroadcast(
            context,
            pending.action.reqBase + 2,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val confirmBtn = context.getString(
            if (pending.turningOn) R.string.widget_confirm_btn_enable else R.string.widget_confirm_btn_disable,
        )
        val notif = NotificationCompat.Builder(context, category.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setTimeoutAfter(ARM_WINDOW_MS)
            .setDeleteIntent(cancelPi)
            .addAction(0, confirmBtn, confirmPi)
            .addAction(0, context.getString(R.string.widget_confirm_btn_cancel), cancelPi)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(pending.action.notifId, notif) }
    }

    @Suppress("DEPRECATION")
    private fun vibrateConfirm(context: Context, strong: Boolean) {
        runCatching {
            val ms = if (strong) 45L else 22L
            val amp = if (strong) 180 else 90
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(VibrationEffect.createOneShot(ms, amp))
            } else {
                val v = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v?.vibrate(VibrationEffect.createOneShot(ms, amp))
                } else {
                    v?.vibrate(ms)
                }
            }
        }
    }
}

class WidgetConfirmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val guarded = WidgetConfirmGuard.GuardedAction.fromName(intent?.getStringExtra(EXTRA_ACTION)) ?: return
        when (intent?.action) {
            ACTION_CONFIRM -> {
                val pending = WidgetConfirmGuard.pendingFor(appCtx, guarded)
                if (pending == null) {
                    Logx.d("widget", "ignoring expired confirmation for $guarded")
                    WidgetConfirmGuard.clearPending(appCtx, guarded)
                    WidgetConfirmGuard.refreshWidgetsFor(appCtx, guarded)
                    return
                }
                WidgetConfirmGuard.clearPending(appCtx, guarded)
                WidgetConfirmGuard.executeAction(appCtx, guarded, pending.turningOn)
                WidgetConfirmGuard.refreshWidgetsFor(appCtx, guarded)
            }
            ACTION_CANCEL -> {
                WidgetConfirmGuard.clearPending(appCtx, guarded)
                WidgetConfirmGuard.refreshWidgetsFor(appCtx, guarded)
            }
            ACTION_EXPIRE -> {
                if (WidgetConfirmGuard.pendingFor(appCtx, guarded) == null) {
                    WidgetConfirmGuard.clearPending(appCtx, guarded)
                    WidgetConfirmGuard.refreshWidgetsFor(appCtx, guarded)
                }
            }
        }
    }

    companion object {
        const val ACTION_CONFIRM = "com.openzeekr.app.widget.CONFIRM_ACTION"
        const val ACTION_CANCEL = "com.openzeekr.app.widget.CANCEL_ACTION"
        const val ACTION_EXPIRE = "com.openzeekr.app.widget.EXPIRE_ACTION"
        const val EXTRA_ACTION = "extra_guarded_action"
        const val EXTRA_TURNING_ON = "extra_turning_on"
    }
}
