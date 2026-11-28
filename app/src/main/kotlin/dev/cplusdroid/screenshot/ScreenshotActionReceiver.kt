package dev.cplusdroid.screenshot

import android.content.BroadcastReceiver
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat

/**
 * Handles quick action buttons (Copy / Delete) attached to saved-screenshot notifications.
 */
class ScreenshotActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: android.content.Intent) {
        val uri = intent.data ?: return
        val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, -1)
        val appContext = context.applicationContext

        when (intent.action) {
            ACTION_COPY -> {
                val mime = intent.getStringExtra(EXTRA_MIME) ?: "image/png"
                val ok = ImageSaver.copyUriToClipboard(appContext, uri, mime)
                if (ok) {
                    Toast.makeText(appContext, R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
                }
            }
            ACTION_DELETE -> {
                val pendingResult = goAsync()
                val mainHandler = Handler(Looper.getMainLooper())
                ImageSaver.runOnSaveThread {
                    val deleted = try {
                        appContext.contentResolver.delete(uri, null, null) > 0
                    } catch (_: Throwable) {
                        false
                    }
                    mainHandler.post {
                        if (notifId != -1) {
                            NotificationManagerCompat.from(appContext).cancel(notifId)
                        }
                        if (deleted) {
                            Toast.makeText(appContext, R.string.deleted_screenshot, Toast.LENGTH_SHORT).show()
                        }
                        pendingResult.finish()
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_COPY = "dev.cplusdroid.screenshot.NOTIF_COPY"
        const val ACTION_DELETE = "dev.cplusdroid.screenshot.NOTIF_DELETE"
        const val EXTRA_MIME = "mime_type"
        const val EXTRA_NOTIF_ID = "notif_id"
    }
}
