package com.openzeekr.app.widget

import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.openzeekr.app.R
import com.openzeekr.app.btautosentry.SentryLockWidget
import com.openzeekr.app.btautosentry.SentryStatusRefreshWorker
import com.openzeekr.app.parkgate.ValetLockWidget
import com.openzeekr.app.parkgate.ValetModeStore

/**
 * Pull-down Quick Settings / Quick Panel tile for checking live Sentry armed status without
 * risking accidental disarming (matches [SentryLockWidget]).
 */
class SentryCheckTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        SentryLockWidget.setState(applicationContext, SentryLockWidget.DisplayState.SYNCING)
        SentryStatusRefreshWorker.enqueue(applicationContext)
        syncTile()
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val state = SentryLockWidget.currentState(applicationContext)
        val lastArmed = SentryLockWidget.lastConfirmedArmed(applicationContext)
        val armed = state == SentryLockWidget.DisplayState.ARMED ||
            (state == SentryLockWidget.DisplayState.OFFLINE && lastArmed == true)

        tile.state = if (armed) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.icon = Icon.createWithResource(
            applicationContext,
            if (armed) R.drawable.ic_widget_sentry else R.drawable.ic_widget_sentry_off,
        )
        tile.label = getString(R.string.sentry_check_tile_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when (state) {
                SentryLockWidget.DisplayState.ARMED -> getString(R.string.sentry_lock_widget_armed)
                SentryLockWidget.DisplayState.OFF -> getString(R.string.sentry_lock_widget_off)
                SentryLockWidget.DisplayState.SYNCING -> getString(R.string.sentry_check_tile_checking)
                SentryLockWidget.DisplayState.OFFLINE -> when (lastArmed) {
                    true -> getString(R.string.sentry_lock_widget_armed_stale)
                    false -> getString(R.string.sentry_lock_widget_off_stale)
                    null -> getString(R.string.sentry_lock_widget_offline)
                }
                SentryLockWidget.DisplayState.UNKNOWN -> getString(R.string.sentry_check_tile_tap)
            }
        }
        tile.updateTile()
    }

    companion object {
        fun requestRefresh(context: Context) {
            runCatching {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, SentryCheckTileService::class.java),
                )
            }
        }
    }
}

/**
 * Pull-down Quick Settings / Quick Panel tile for toggling Manual Valet Mode.
 */
class ValetModeTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val appCtx = applicationContext
        val currentlyActive = ValetModeStore.get(appCtx).current().isValetActive
        WidgetConfirmGuard.executeAction(appCtx, WidgetConfirmGuard.GuardedAction.VALET, turningOn = !currentlyActive)
        ValetLockWidget.refreshAll(appCtx)
        syncTile()
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val active = ValetModeStore.get(applicationContext).current().isValetActive
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.icon = Icon.createWithResource(
            applicationContext,
            if (active) R.drawable.ic_widget_lock else R.drawable.ic_widget_unlock,
        )
        tile.label = getString(R.string.valet_tile_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = getString(if (active) R.string.valet_tile_sub_on else R.string.valet_tile_sub_off)
        }
        tile.updateTile()
    }

    companion object {
        fun requestRefresh(context: Context) {
            runCatching {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, ValetModeTileService::class.java),
                )
            }
        }
    }
}
