package com.wirelessmonitor

import android.annotation.TargetApi
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

@TargetApi(Build.VERSION_CODES.N)
class StreamTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTileState()
    }

    override fun onClick() {
        super.onClick()
        if (ScreenCaptureService.isStreamingActive) {
            val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_STOP
            }
            startService(stopIntent)
            qsTile?.apply {
                state = Tile.STATE_INACTIVE
                label = "WirelessMonitor"
                updateTile()
            }
        } else {
            val launchIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            if (Build.VERSION.SDK_INT >= 34) {
                val pi = PendingIntent.getActivity(
                    this,
                    3001,
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                try {
                    val method = TileService::class.java.getMethod(
                        "startActivityAndCollapse",
                        PendingIntent::class.java
                    )
                    method.invoke(this, pi)
                } catch (_: Exception) {
                    startActivity(launchIntent)
                }
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(launchIntent)
            }
        }
    }

    private fun refreshTileState() {
        qsTile?.apply {
            val active = ScreenCaptureService.isStreamingActive
            state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = if (active) "Stop Stream" else "WirelessMonitor"
            updateTile()
        }
    }
}
