package com.silentexec.android.ui

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.silentexec.android.R

class SilentExecTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_ACTIVE
            val appearance = OverlayPresentation.visualContext(this@SilentExecTileService)
            label = appearance.getString(R.string.app_name)
            icon = Icon.createWithResource(this@SilentExecTileService, R.drawable.ic_overlay_mic)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                subtitle = appearance.getString(R.string.overlay_tile_subtitle)
            }
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(EXTRA_TRIGGER_VOICE, true)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        const val EXTRA_TRIGGER_VOICE = "EXTRA_TRIGGER_VOICE"
    }
}
