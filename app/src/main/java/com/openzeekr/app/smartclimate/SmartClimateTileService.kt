package com.openzeekr.app.smartclimate

import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.openzeekr.app.R
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Pull-down Quick Settings / Quick Actions panel tile for 1-tap "Hold 20 °C Until In Car" cooling.
 */
class SmartClimateTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val appCtx = applicationContext
        val cfg = SmartClimateStore.get(appCtx).current()
        if (cfg.activeMode != SmartClimateStore.Mode.OFF) {
            val timeStr = LocalTime.now().format(TIME_FMT)
            SmartClimateWorker.stopHold(
                context = appCtx,
                sendAcOff = true,
                reasonSummary = appCtx.getString(R.string.smart_climate_status_stopped_user, timeStr),
            )
        } else {
            SmartClimateWorker.startMode(appCtx, SmartClimateStore.Mode.COOL)
        }
        syncTile()
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val cfg = SmartClimateStore.get(applicationContext).current()
        val targetStr = SmartClimateStore.formatCompactTemp(cfg.targetTempC)
        val active = cfg.activeMode != SmartClimateStore.Mode.OFF
        val isRapidCool = cfg.activeMode == SmartClimateStore.Mode.COOL &&
            cfg.currentSetpointSentC <= SmartClimateStore.RAPID_COOL_TEMP_C + 0.05

        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.icon = Icon.createWithResource(
            applicationContext,
            if (cfg.activeMode == SmartClimateStore.Mode.HEAT) R.drawable.ic_widget_heat else R.drawable.ic_widget_cool,
        )
        tile.label = getString(R.string.smart_climate_tile_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                !active -> getString(R.string.smart_climate_tile_sub_idle, targetStr)
                isRapidCool -> getString(R.string.smart_climate_tile_sub_rapid, targetStr)
                else -> getString(R.string.smart_climate_tile_sub_hold, targetStr)
            }
        }
        tile.updateTile()
    }

    companion object {
        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

        fun requestRefresh(context: Context) {
            runCatching {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, SmartClimateTileService::class.java),
                )
            }
        }
    }
}
