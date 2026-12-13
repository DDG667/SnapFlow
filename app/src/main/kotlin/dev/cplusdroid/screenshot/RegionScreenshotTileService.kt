package dev.cplusdroid.screenshot

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile for taking an immediate region screenshot with freeform
 * or aspect-locked cropping.
 */
class RegionScreenshotTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (!CaptureBackendManager.isAnyBackendReady(this)) {
            launchAndCollapse(MainActivity::class.java, null)
            return
        }
        if (CaptureEngine.isCapturing) return
        launchAndCollapse(CaptureActivity::class.java, CaptureAction.REGION)
    }

    private fun launchAndCollapse(target: Class<*>, action: CaptureAction?) {
        val intent = Intent(this, target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (action != null) {
            intent.putExtra(CaptureActivity.EXTRA_ACTION, action.name)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                2,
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
            state = if (CaptureBackendManager.isAnyBackendReady(this@RegionScreenshotTileService)) {
                Tile.STATE_ACTIVE
            } else {
                Tile.STATE_INACTIVE
            }
            label = getString(R.string.tile_region_label)
            subtitle = getString(R.string.tile_subtitle_region)
            updateTile()
        }
    }
}
