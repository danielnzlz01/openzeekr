package com.openzeekr.app.smartclimate

import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.openzeekr.app.R

/**
 * Shared base for the pull-down Quick Panel / Quick Settings tiles:
 *  - 1st tap when inactive starts Rapid Cool (`16 °C -> target`) or Rapid Heat (`28 °C -> target`).
 *  - 2nd tap when active performs a full hard stop (cancels renewals and turns off A/C, driver
 *    seat cooling/heating, and cabin ventilation).
 */
abstract class BaseSmartClimateTileService : TileService() {

    protected abstract val tileMode: SmartClimateStore.Mode
    protected abstract val tileIconRes: Int
    protected abstract val tileLabelRes: Int
    protected abstract val tileRapidSubRes: Int

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        SmartClimateWorker.toggleMode(applicationContext, tileMode)
        syncTile()
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val cfg = SmartClimateStore.get(applicationContext).current()
        val targetStr = SmartClimateStore.formatCompactTemp(cfg.targetTempC)
        val active = cfg.activeMode == tileMode
        val isRapid = when {
            !active -> false
            tileMode == SmartClimateStore.Mode.COOL ->
                cfg.currentSetpointSentC <= SmartClimateStore.RAPID_COOL_TEMP_C + 0.05
            tileMode == SmartClimateStore.Mode.HEAT ->
                cfg.currentSetpointSentC >= SmartClimateStore.RAPID_HEAT_TEMP_C - 0.05
            else -> false
        }

        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.icon = Icon.createWithResource(applicationContext, tileIconRes)
        tile.label = getString(tileLabelRes)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                !active -> getString(R.string.smart_climate_tile_sub_idle, targetStr)
                cfg.retryAttempt > 0 -> getString(
                    R.string.smart_climate_tile_sub_retry,
                    cfg.retryAttempt,
                    com.openzeekr.app.resilience.CloudRetryPolicy.CLIMATE_START_BACKOFF_SEC.size,
                )
                isRapid -> getString(tileRapidSubRes, targetStr)
                else -> getString(R.string.smart_climate_tile_sub_hold, targetStr)
            }
        }
        tile.updateTile()
    }
}

/** Pull-down Quick Panel tile for 1-tap Rapid Cool (`16 °C -> 20 °C` Hold) + 2nd-tap Hard Stop. */
class SmartClimateTileService : BaseSmartClimateTileService() {
    override val tileMode = SmartClimateStore.Mode.COOL
    override val tileIconRes = R.drawable.ic_widget_cool
    override val tileLabelRes = R.string.smart_climate_tile_label
    override val tileRapidSubRes = R.string.smart_climate_tile_sub_rapid

    companion object {
        fun requestRefresh(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                requestListeningState(
                    appCtx,
                    ComponentName(appCtx, SmartClimateTileService::class.java),
                )
            }
            runCatching {
                requestListeningState(
                    appCtx,
                    ComponentName(appCtx, SmartHeatTileService::class.java),
                )
            }
        }
    }
}

/** Pull-down Quick Panel tile for 1-tap Rapid Heat (`28 °C -> target` Hold) + 2nd-tap Hard Stop. */
class SmartHeatTileService : BaseSmartClimateTileService() {
    override val tileMode = SmartClimateStore.Mode.HEAT
    override val tileIconRes = R.drawable.ic_widget_heat
    override val tileLabelRes = R.string.smart_heat_tile_label
    override val tileRapidSubRes = R.string.smart_heat_tile_sub_rapid
}
