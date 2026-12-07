package dev.logicaltea.recorder

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.os.Build

/** A user-selected foreground entry point. Neither the tile nor the notification grants capture. */
internal object ArmOnceShortcut {
    const val ACTION = "dev.logicaltea.recorder.ARM_SHORTCUT_CONSENT"

    fun intent(context: Context) = Intent(context, CaptureConsentActivity::class.java).setAction(ACTION)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    fun pending(context: Context): PendingIntent = PendingIntent.getActivity(context, 41, intent(context),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}

class ArmOnceTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            label = "Rift Arm once"
            state = if (RecorderService.sharingArmed) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            subtitle = when {
                RecorderService.sharingArmed -> "Screen sharing armed"
                RecorderService.phase == RecorderService.Phase.RECORDING -> "Recording"
                else -> "Arm screen sharing"
            }
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun(::launchRift) else launchRift()
    }

    @Suppress("DEPRECATION")
    private fun launchRift() {
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(ArmOnceShortcut.pending(this))
        else startActivityAndCollapse(ArmOnceShortcut.intent(this))
    }
}
