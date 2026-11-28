package dev.cplusdroid.screenshot

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log

/**
 * Quick Settings tile for starting or finishing a scrolling long screenshot.
 */
class LongScreenshotTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val service = ScrollCaptureService.instance
        if (service == null) {
            launchAndCollapse(MainActivity::class.java, null)
            return
        }
        if (service.isCapturing) {
            service.requestStop()
            return
        }
        launchAndCollapse(CaptureActivity::class.java, CaptureAction.FULL)
    }

    private fun launchAndCollapse(target: Class<*>, action: CaptureAction?) {
        val intent = Intent(this, target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (action != null) {
            intent.putExtra(CaptureActivity.EXTRA_ACTION, action.name)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                1,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTile() {
        qsTile?.apply {
            state = if (ScrollCaptureService.isRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = getString(R.string.tile_label)
            subtitle = getString(R.string.tile_subtitle_main)
            updateTile()
        }
    }
}
