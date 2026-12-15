package com.openzeekr.app.autosunshade

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.openzeekr.app.util.Logx
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Arms and cancels the next astronomical Sunrise / Sunset transition using both:
 *  1. [AlarmManager.setExactAndAllowWhileIdle] when exact-alarm permission is available (falling
 *     back cleanly to [AlarmManager.setAndAllowWhileIdle]), waking reliably in Doze near the solar
 *     event, and
 *  2. A WorkManager unique backup job (+2 min) in case an aggressive OEM battery killer drops
 *     the alarm. If the alarm already succeeded for that period key, the backup exits immediately.
 *
 * Also schedules Doze-proof retry alarms (`ACTION_SOLAR_RETRY`) so bounded sleeping-car retries
 * (`30s -> 90s -> 3m`) cannot be deferred for an hour by overnight Deep Doze.
 */
object AutoSunshadeScheduler {

    const val ACTION_SOLAR_ALARM = "com.openzeekr.app.autosunshade.ACTION_SOLAR_ALARM"
    const val ACTION_SOLAR_RETRY = "com.openzeekr.app.autosunshade.ACTION_SOLAR_RETRY"
    const val EXTRA_PERIOD_KEY = "period_key"
    const val EXTRA_ACTION = "solar_action"
    const val EXTRA_RETRY_ATTEMPT = "retry_attempt"

    private const val ALARM_REQ_CODE = 42_611
    private const val RETRY_ALARM_REQ_CODE = 42_615
    private const val WORK_BACKUP = "auto_sunshade_solar_backup"
    private const val BACKUP_GRACE_MS = 120_000L // +2 min safety net
    private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

    /**
     * Recompute and arm the next sunrise/sunset trigger, or cancel everything if disabled.
     * Safe to call from UI toggles, app startup, `BOOT_COMPLETED`, timezone changes, or workers.
     */
    fun syncSchedule(context: Context, now: ZonedDateTime = ZonedDateTime.now()): SolarCalculator.NextSolarEvent? {
        val appCtx = context.applicationContext
        val cfg = AutoSunshadeStore.get(appCtx).current()
        if (!cfg.enabled) {
            cancelAll(appCtx)
            return null
        }

        val lat = cfg.cachedLat ?: Double.NaN
        val lon = cfg.cachedLon ?: Double.NaN
        val state = SolarCalculator.evaluateByElevation(
            now = now,
            latDeg = lat,
            lonDeg = lon,
            amCloseElevDeg = cfg.amCloseElevDeg,
            pmOpenElevDeg = cfg.pmOpenElevDeg,
        )
        val next = state.nextEvent
        val nowMs = now.toInstant().toEpochMilli()
        val triggerMs = next.triggerAt.toInstant().toEpochMilli().coerceAtLeast(nowMs + 5_000L)

        // 1. Primary: exact Doze wakeup when permitted, graceful fallback to inexact allow-while-idle.
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pi = buildAlarmPendingIntent(appCtx, next.periodKey, next.action)
        val exactUsed = scheduleDozeAlarm(am, triggerMs, pi, label = "solar")

        // 2. Safety net: WorkManager delayed backup (+2 min).
        val delayMs = (triggerMs - nowMs + BACKUP_GRACE_MS).coerceAtLeast(15_000L)
        val backupReq = OneTimeWorkRequestBuilder<AutoSunshadeWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setInputData(
                workDataOf(
                    AutoSunshadeWorker.KEY_TRIGGER to TriggerSource.SOLAR_ALARM.name,
                    AutoSunshadeWorker.KEY_EXPECTED_PERIOD to next.periodKey,
                ),
            )
            .build()
        WorkManager.getInstance(appCtx).enqueueUniqueWork(
            WORK_BACKUP,
            ExistingWorkPolicy.REPLACE,
            backupReq,
        )

        Logx.d(
            "sunshade",
            "scheduled next ${next.action} (${next.periodKey}) at ${next.triggerAt.format(TIME_FMT)} " +
                "(exact=$exactUsed, fallbackCoords=${state.today.fallbackUsed})",
        )
        return next
    }

    /**
     * Arms a Doze-piercing AlarmManager wakeup for a sunshade retry so short backoff delays
     * (`30s / 90s / 180s`) run on schedule instead of sitting in WorkManager overnight Doze.
     */
    fun scheduleRetryAlarm(
        context: Context,
        trigger: TriggerSource,
        expectedPeriodKey: String,
        deviceName: String,
        nextAttempt: Int,
        delaySec: Int,
    ) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val triggerMs = System.currentTimeMillis() + delaySec.coerceAtLeast(5).toLong() * 1_000L
        val pi = buildRetryPendingIntent(appCtx, trigger, expectedPeriodKey, deviceName, nextAttempt)
        val exactUsed = scheduleDozeAlarm(am, triggerMs, pi, label = "retry#$nextAttempt")
        Logx.d("sunshade", "armed retry #$nextAttempt alarm in ${delaySec}s (exact=$exactUsed)")
    }

    fun cancelRetryAlarm(context: Context) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pi = buildRetryPendingIntent(appCtx, TriggerSource.SOLAR_ALARM, "", "", 0)
        runCatching { am?.cancel(pi) }
    }

    fun cancelAll(context: Context) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pi = buildAlarmPendingIntent(appCtx, "", SolarCalculator.SunshadeAction.CLOSE)
        runCatching { am?.cancel(pi) }
        cancelRetryAlarm(appCtx)
        WorkManager.getInstance(appCtx).cancelUniqueWork(WORK_BACKUP)
        AutoSunshadeWorker.cancelAllRetries(appCtx)
        Logx.d("sunshade", "cancelled all Auto Sunshade alarms and pending work")
    }

    /** True on Android < 12 or whenever the OS allows exact sunrise/retry alarms for OpenZeekr. */
    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
    }

    private fun scheduleDozeAlarm(
        am: AlarmManager?,
        triggerMs: Long,
        pi: PendingIntent,
        label: String,
    ): Boolean {
        if (am == null) return false
        runCatching { am.cancel(pi) }
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
        if (canExact) {
            val exactOk = runCatching {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi)
            }.isSuccess
            if (exactOk) return true
        }
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi)
        }.onFailure { e ->
            Logx.w("sunshade", "AlarmManager $label schedule failed (WorkManager backup active): ${e.message}")
        }
        return false
    }

    private fun buildAlarmPendingIntent(
        context: Context,
        periodKey: String,
        action: SolarCalculator.SunshadeAction,
    ): PendingIntent {
        val intent = Intent(context, AutoSunshadeInternalReceiver::class.java).apply {
            this.action = ACTION_SOLAR_ALARM
            putExtra(EXTRA_PERIOD_KEY, periodKey)
            putExtra(EXTRA_ACTION, action.name)
        }
        return PendingIntent.getBroadcast(
            context,
            ALARM_REQ_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildRetryPendingIntent(
        context: Context,
        trigger: TriggerSource,
        periodKey: String,
        deviceName: String,
        nextAttempt: Int,
    ): PendingIntent {
        val intent = Intent(context, AutoSunshadeInternalReceiver::class.java).apply {
            this.action = ACTION_SOLAR_RETRY
            putExtra(AutoSunshadeReceiver.EXTRA_TRIGGER, trigger.name)
            putExtra(EXTRA_PERIOD_KEY, periodKey)
            putExtra(AutoSunshadeReceiver.EXTRA_DEVICE_NAME, deviceName)
            putExtra(EXTRA_RETRY_ATTEMPT, nextAttempt)
        }
        return PendingIntent.getBroadcast(
            context,
            RETRY_ALARM_REQ_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
