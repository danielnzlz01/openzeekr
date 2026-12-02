package com.openzeekr.app.resilience

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.openzeekr.app.MainActivity
import com.openzeekr.app.R
import com.openzeekr.app.util.CarNotificationCategory
import com.openzeekr.app.util.CarNotifier

/**
 * Single-ID, self-updating notification helper shared by OpenZeekr's background automations.
 *
 * Each feature passes its own fixed `notificationId` so transient retries, eventual recovery,
 * or actionable terminal failures **update the exact same notification card in-place**
 * (`setOnlyAlertOnce(true)`) without stacking duplicate banners or buzzing on every retry.
 */
object AutomationStatusNotifier {

    fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    /**
     * Updates [notificationId] in-place with an ongoing, silent retry progress banner.
     */
    fun postRetrying(
        context: Context,
        notificationId: Int,
        category: CarNotificationCategory,
        title: String,
        body: String,
        attemptNumber: Int,
        maxRetries: Int,
        cancelActionLabel: String? = null,
        cancelPendingIntent: PendingIntent? = null,
    ) {
        val appCtx = context.applicationContext
        if (!canPost(appCtx)) return
        CarNotifier.ensureChannels(appCtx)

        val builder = NotificationCompat.Builder(appCtx, category.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setProgress(maxRetries.coerceAtLeast(1), attemptNumber.coerceAtLeast(1), false)
            .setContentIntent(defaultOpenAppIntent(appCtx, notificationId))

        if (!cancelActionLabel.isNullOrBlank() && cancelPendingIntent != null) {
            builder.addAction(0, cancelActionLabel, cancelPendingIntent)
        }
        runCatching { NotificationManagerCompat.from(appCtx).notify(notificationId, builder.build()) }
    }

    /**
     * Overwrites [notificationId] in-place with a clean completion/recovery card (clearing any
     * ongoing retry progress bar).
     */
    fun postCompleted(
        context: Context,
        notificationId: Int,
        category: CarNotificationCategory,
        title: String,
        body: String,
        recoveredAfterAttempt: Int = 0,
        silent: Boolean = true,
    ) {
        val appCtx = context.applicationContext
        if (!canPost(appCtx)) return
        CarNotifier.ensureChannels(appCtx)

        val fullBody = if (recoveredAfterAttempt > 0) {
            "$body (${appCtx.getString(R.string.resilience_recovered_suffix, recoveredAfterAttempt)})"
        } else {
            body
        }
        val builder = NotificationCompat.Builder(appCtx, category.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(title)
            .setContentText(fullBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(fullBody))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
            .setSilent(silent)
            .setOnlyAlertOnce(silent)
            .setOngoing(false)
            .setAutoCancel(true)
            .setProgress(0, 0, false)
            .setContentIntent(defaultOpenAppIntent(appCtx, notificationId))

        runCatching { NotificationManagerCompat.from(appCtx).notify(notificationId, builder.build()) }
    }

    /**
     * Overwrites [notificationId] in-place with an actionable failure card (optional 1-tap Retry
     * button) once retries are exhausted or a permanent error occurs.
     */
    fun postFailure(
        context: Context,
        notificationId: Int,
        category: CarNotificationCategory,
        title: String,
        body: String,
        alertUser: Boolean,
        retryActionLabel: String? = null,
        retryPendingIntent: PendingIntent? = null,
    ) {
        val appCtx = context.applicationContext
        if (!canPost(appCtx)) return
        CarNotifier.ensureChannels(appCtx)

        val builder = NotificationCompat.Builder(appCtx, category.channelId)
            .setSmallIcon(com.openzeekr.core.R.drawable.ic_logo)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setPriority(if (alertUser) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setSilent(!alertUser)
            .setOnlyAlertOnce(!alertUser)
            .setOngoing(false)
            .setAutoCancel(true)
            .setProgress(0, 0, false)
            .setContentIntent(defaultOpenAppIntent(appCtx, notificationId))

        if (!retryActionLabel.isNullOrBlank() && retryPendingIntent != null) {
            builder.addAction(0, retryActionLabel, retryPendingIntent)
        }
        runCatching { NotificationManagerCompat.from(appCtx).notify(notificationId, builder.build()) }
    }

    fun dismiss(context: Context, notificationId: Int) {
        runCatching { NotificationManagerCompat.from(context.applicationContext).cancel(notificationId) }
    }

    private fun defaultOpenAppIntent(context: Context, reqCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
