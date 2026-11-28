package dev.cplusdroid.screenshot

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/**
 * Transparent one-shot activity used by Quick Settings tiles.
 *
 * TileService.startActivityAndCollapse dismisses the notification shade cleanly.
 * This activity finishes immediately and dispatches the requested [CaptureAction]
 * after the collapse animation settles.
 */
class CaptureActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val actionName = intent?.getStringExtra(EXTRA_ACTION)
        val action = CaptureAction.entries.firstOrNull { it.name == actionName } ?: CaptureAction.FULL
        finish()
        Handler(Looper.getMainLooper()).postDelayed({
            CaptureRunner.start(applicationContext, action)
        }, START_DELAY_MS)
    }

    companion object {
        const val EXTRA_ACTION = "capture_action"
        private const val START_DELAY_MS = 650L
    }
}
