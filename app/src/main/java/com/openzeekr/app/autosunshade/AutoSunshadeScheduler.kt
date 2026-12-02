package com.openzeekr.app.autosunshade

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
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
 *  1. [AlarmManager.setAndAllowWhileIdle] (no special `SCHEDULE_EXACT_ALARM` permission needed,
 *     wakes reliably in Doze near the solar event), and
 *  2. A WorkManager unique backup job (+2 min) in case an aggressive OEM battery killer drops
 *     the alarm. If the alarm already succeeded for that period key, the backup exits immediately.
 */
object AutoSunshadeScheduler {

    const val ACTION_SOLAR_ALARM = "com.openzeekr.app.autosunshade.ACTION_SOLAR_ALARM"
    const val EXTRA_PERIOD_KEY = "period_key"
    const val EXTRA_ACTION = "solar_action"

    private const val ALARM_REQ_CODE = 42_611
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
        val state = SolarCalculator.evaluate(
            now = now,
            latDeg = lat,
            lonDeg = lon,
            sunriseOffsetMin = cfg.sunriseOffsetMin,
            sunsetOffsetMin = cfg.sunsetOffsetMin,
        )
        val next = state.nextEvent
        val nowMs = now.toInstant().toEpochMilli()
        val triggerMs = next.triggerAt.toInstant().toEpochMilli().coerceAtLeast(nowMs + 5_000L)

        // 1. Primary: AlarmManager.setAndAllowWhileIdle (no SCHEDULE_EXACT_ALARM needed).
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pi = buildAlarmPendingIntent(appCtx, next.periodKey, next.action)
        runCatching {
            am?.cancel(pi)
            am?.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi)
        }.onFailure { e ->
            Logx.w("sunshade", "AlarmManager schedule failed (WorkManager backup active): ${e.message}")
        }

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
                "(fallbackCoords=${state.today.fallbackUsed})",
        )
        return next
    }

    fun cancelAll(context: Context) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pi = buildAlarmPendingIntent(appCtx, "", SolarCalculator.SunshadeAction.CLOSE)
        runCatching { am?.cancel(pi) }
        WorkManager.getInstance(appCtx).cancelUniqueWork(WORK_BACKUP)
        AutoSunshadeWorker.cancelAllRetries(appCtx)
        Logx.d("sunshade", "cancelled all Auto Sunshade alarms and pending work")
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
}
