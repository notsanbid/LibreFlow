package com.libreflow.service

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.libreflow.LibreFlowApplication
import kotlinx.coroutines.launch

/**
 * Quick Settings tile ("LibreFlow Bubble") for 1-tap show/hide of the floating bubble
 * without unloading VAD/ASR/SLM models from RAM — ideal before opening UPI or banking apps.
 */
class LibreFlowBubbleTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pending = PendingIntent.getActivity(
                    this,
                    0,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                startActivityAndCollapse(pending)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
            return
        }

        if (FlowOverlayService.isRunning) {
            FlowOverlayService.setBubbleVisible(this, !FlowOverlayService.isBubbleVisible)
        } else {
            val app = application as LibreFlowApplication
            app.applicationScope.launch {
                app.preferences.setOverlayEnabled(true)
            }
            FlowOverlayService.start(this)
        }
        syncTileState()
    }

    private fun syncTileState() {
        val tile = qsTile ?: return
        val visible = FlowOverlayService.isRunning && FlowOverlayService.isBubbleVisible
        tile.state = if (visible) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                visible -> "Visible"
                FlowOverlayService.isRunning -> "Hidden"
                else -> "Off"
            }
        }
        tile.updateTile()
    }
}
