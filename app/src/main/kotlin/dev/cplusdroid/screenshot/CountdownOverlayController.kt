package dev.cplusdroid.screenshot

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors

/**
 * Ephemeral circular Material 3 Monet countdown badge shown near the top edge
 * during delayed capture so users can open menus/toasts cleanly before capture starts.
 */
class CountdownOverlayController(private val serviceContext: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var badgeView: TextView? = null
    private var tickRunnable: Runnable? = null

    fun start(
        seconds: Int,
        topMarginPx: Int,
        overlayWindowType: Int = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        onFinished: () -> Unit
    ) {
        cancel()
        if (seconds <= 0) {
            onFinished()
            return
        }
        val wm = serviceContext.getSystemService(WindowManager::class.java)
        if (wm == null) {
            mainHandler.postDelayed(onFinished, seconds * 1000L)
            return
        }

        val density = serviceContext.resources.displayMetrics.density
        val themedCtx = DynamicColors.wrapContextIfAvailable(
            ContextThemeWrapper(serviceContext, R.style.Theme_ScrollCapture)
        )
        val bgColor = MaterialColors.getColor(
            themedCtx, com.google.android.material.R.attr.colorPrimaryContainer, Color.rgb(33, 150, 243)
        )
        val fgColor = MaterialColors.getColor(
            themedCtx, com.google.android.material.R.attr.colorOnPrimaryContainer, Color.WHITE
        )

        val sizePx = (72 * density).toInt()
        val view = TextView(themedCtx).apply {
            gravity = Gravity.CENTER
            setTextColor(fgColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(bgColor)
                setStroke((1.5f * density).toInt().coerceAtLeast(1), fgColor)
            }
            elevation = 8f * density
        }

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            overlayWindowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topMarginPx + (24 * density).toInt()
            title = themedCtx.getString(R.string.delay_countdown_title)
        }

        try {
            wm.addView(view, params)
            badgeView = view
        } catch (t: Throwable) {
            Log.w(TAG, "countdown overlay failed", t)
            badgeView = null
            mainHandler.postDelayed(onFinished, seconds * 1000L)
            return
        }

        var remaining = seconds
        val stepper = object : Runnable {
            override fun run() {
                val activeView = badgeView ?: return
                if (remaining > 0) {
                    activeView.text = remaining.toString()
                    activeView.scaleX = 0.85f
                    activeView.scaleY = 0.85f
                    activeView.animate().scaleX(1f).scaleY(1f).setDuration(180L).start()
                    remaining--
                    mainHandler.postDelayed(this, 1000L)
                } else {
                    removeViewOnly()
                    mainHandler.postDelayed(onFinished, HIDE_SETTLE_MS)
                }
            }
        }
        tickRunnable = stepper
        stepper.run()
    }

    fun cancel() {
        tickRunnable?.let { mainHandler.removeCallbacks(it) }
        tickRunnable = null
        removeViewOnly()
    }

    private fun removeViewOnly() {
        val v = badgeView ?: return
        badgeView = null
        val wm = serviceContext.getSystemService(WindowManager::class.java) ?: return
        try {
            wm.removeViewImmediate(v)
        } catch (_: Throwable) {
            try {
                wm.removeView(v)
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "CountdownOverlay"
        private const val HIDE_SETTLE_MS = 180L
    }
}
