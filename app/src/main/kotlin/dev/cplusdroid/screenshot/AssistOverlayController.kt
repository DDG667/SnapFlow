package dev.cplusdroid.screenshot

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.google.android.material.color.DynamicColors

/**
 * Ephemeral Material 3 Monet assist pill shown briefly when the system takes a
 * screenshot, offering one-tap Scroll, Region, or Edit actions.
 */
class AssistOverlayController(private val serviceContext: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var assistView: View? = null
    private val autoDismissRunnable = Runnable { hide() }

    fun show(
        bottomMarginPx: Int,
        overlayWindowType: Int = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        onScroll: () -> Unit,
        onRegion: () -> Unit,
        onEdit: () -> Unit
    ) {
        hide()
        val wm = serviceContext.getSystemService(WindowManager::class.java) ?: return
        val themedCtx = DynamicColors.wrapContextIfAvailable(
            ContextThemeWrapper(serviceContext, R.style.Theme_ScrollCapture)
        )
        val view = LayoutInflater.from(themedCtx).inflate(R.layout.overlay_assist, null)

        view.findViewById<TextView>(R.id.assist_scroll).setOnClickListener {
            hide()
            onScroll()
        }
        view.findViewById<TextView>(R.id.assist_region).setOnClickListener {
            hide()
            onRegion()
        }
        view.findViewById<TextView>(R.id.assist_edit).setOnClickListener {
            hide()
            onEdit()
        }
        view.findViewById<TextView>(R.id.assist_close).setOnClickListener {
            hide()
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = bottomMarginPx
            title = themedCtx.getString(R.string.assist_window_title)
        }

        try {
            wm.addView(view, params)
            assistView = view
            mainHandler.postDelayed(autoDismissRunnable, AUTO_DISMISS_MS)
        } catch (t: Throwable) {
            Log.w(TAG, "assist overlay failed", t)
            assistView = null
        }
    }

    fun hide() {
        mainHandler.removeCallbacks(autoDismissRunnable)
        val view = assistView ?: return
        assistView = null
        val wm = serviceContext.getSystemService(WindowManager::class.java) ?: return
        try {
            wm.removeViewImmediate(view)
        } catch (_: Throwable) {
            try {
                wm.removeView(view)
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "AssistOverlay"
        private const val AUTO_DISMISS_MS = 6500L
    }
}
