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
        if (!CaptureBackendManager.isAnyBackendReady(this)) {
            launchAndCollapse(MainActivity::class.java, null)
            return
        }
        if (CaptureEngine.isCapturing) {
            CaptureEngine.requestStop()
            return
        }
        when (AppPrefs.getTileTapAction(this)) {
            AppPrefs.TileTapAction.FULL -> launchAndCollapse(CaptureActivity::class.java, CaptureAction.FULL)
            AppPrefs.TileTapAction.SCROLL -> launchAndCollapse(CaptureActivity::class.java, CaptureAction.SCROLL)
            AppPrefs.TileTapAction.REGION -> launchAndCollapse(CaptureActivity::class.java, CaptureAction.REGION)
            AppPrefs.TileTapAction.CHOOSER -> launchAndCollapse(CaptureChooserActivity::class.java, null)
        }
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
            state = if (CaptureBackendManager.isAnyBackendReady(this@LongScreenshotTileService)) {
                Tile.STATE_ACTIVE
            } else {
                Tile.STATE_INACTIVE
            }
            label = getString(R.string.tile_label)
            val subtitleRes = when (AppPrefs.getTileTapAction(this@LongScreenshotTileService)) {
                AppPrefs.TileTapAction.FULL -> R.string.tile_subtitle_main_full
                AppPrefs.TileTapAction.SCROLL -> R.string.tile_subtitle_main_scroll
                AppPrefs.TileTapAction.REGION -> R.string.tile_subtitle_main_region
                AppPrefs.TileTapAction.CHOOSER -> R.string.tile_subtitle_main_chooser
            }
            subtitle = getString(subtitleRes)
            updateTile()
        }
    }
}
