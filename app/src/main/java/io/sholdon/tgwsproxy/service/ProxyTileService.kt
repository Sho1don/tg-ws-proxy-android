package io.sholdon.tgwsproxy.service

import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.sholdon.tgwsproxy.R

class ProxyTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        try {
            val running = RunStateStore.isServiceRunning(this)
            if (running) {
                ProxyService.stop(this)
            } else {
                ProxyController.init(applicationContext)
                ProxyService.start(this)
            }
        } catch (_: Exception) {
        }
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val running = RunStateStore.isServiceRunning(this)
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "TG WS Proxy"
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = if (running) "Активен" else "Выключен"
        }
        try {
            tile.icon = Icon.createWithResource(this, R.drawable.ic_qs_proxy)
        } catch (_: Exception) {
        }
        tile.updateTile()
    }

    companion object {
        fun requestUpdate(context: android.content.Context) {
            try {
                requestListeningState(context, android.content.ComponentName(context, ProxyTileService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
