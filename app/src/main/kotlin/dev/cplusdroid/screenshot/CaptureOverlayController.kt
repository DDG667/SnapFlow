package dev.cplusdroid.screenshot

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.ProgressBar
import android.widget.TextView
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Manages the draggable floating Material 3 Monet control pill displayed via
 * [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY] or
 * [WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY]. Supports docking to
 * the top or bottom edge, haptic feedback, and a subtle capacity progress bar.
 */
class CaptureOverlayController(private val serviceContext: Context) {

    private var overlayContext: Context? = null
    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var overlayTitle: TextView? = null
    private var overlaySubtitle: TextView? = null
    private var overlayDot: View? = null
    private var overlayProgress: ProgressBar? = null
    private var overlayHeightProgress: ProgressBar? = null
    private var overlayModeBtn: TextView? = null
    private var overlayCancelBtn: TextView? = null
    private var overlayDoneBtn: TextView? = null

    private var cachedScreenHeightPx = 1
    private var cachedTopMarginPx = 0
    private var cachedBottomMarginPx = 0
    private var cachedBarHeightPx = 1
    private var dockedTop = false
    private var lastMilestoneReached = false

    @SuppressLint("ClickableViewAccessibility")
    fun show(
        overlayWindowType: Int = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        screenWidthPx: Int,
        screenHeightPx: Int,
        topMarginPx: Int,
        bottomMarginPx: Int,
        barHeightPx: Int,
        initialDockTop: Boolean,
        onToggleMode: () -> Unit,
        onCancel: () -> Unit,
        onDone: () -> Unit,
        onDockChanged: (dockedTop: Boolean) -> Unit,
        onOutsideTouch: (MotionEvent) -> Unit = {}
    ): Boolean {
        if (overlayView != null) return true
        val wm = serviceContext.getSystemService(WindowManager::class.java) ?: return false
        val density = serviceContext.resources.displayMetrics.density
        val barWidth = (screenWidthPx - (24 * density).toInt()).coerceAtLeast((260 * density).toInt())

        cachedScreenHeightPx = screenHeightPx.coerceAtLeast(1)
        cachedTopMarginPx = topMarginPx
        cachedBottomMarginPx = bottomMarginPx
        cachedBarHeightPx = barHeightPx.coerceAtLeast(1)
        dockedTop = initialDockTop
        lastMilestoneReached = false

        val themedCtx = DynamicColors.wrapContextIfAvailable(
            ContextThemeWrapper(serviceContext, R.style.Theme_ScrollCapture)
        )
        overlayContext = themedCtx

        val view = LayoutInflater.from(themedCtx).inflate(R.layout.overlay_control, null)
        overlayTitle = view.findViewById(R.id.overlay_title)
        overlaySubtitle = view.findViewById(R.id.overlay_subtitle)
        overlayDot = view.findViewById(R.id.overlay_dot)
        overlayProgress = view.findViewById(R.id.overlay_progress)
        overlayHeightProgress = view.findViewById(R.id.overlay_height_progress)
        overlayModeBtn = view.findViewById(R.id.overlay_mode_btn)
        overlayCancelBtn = view.findViewById(R.id.overlay_cancel)
        overlayDoneBtn = view.findViewById(R.id.overlay_done)

        overlayModeBtn?.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onToggleMode()
        }
        overlayCancelBtn?.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onCancel()
        }
        overlayDoneBtn?.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            onDone()
        }

        val params = WindowManager.LayoutParams(
            barWidth,
            barHeightPx,
            overlayWindowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = (if (dockedTop) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL
            y = if (dockedTop) cachedTopMarginPx else cachedBottomMarginPx
            title = themedCtx.getString(R.string.overlay_window_title)
        }
        layoutParams = params

        val touchSlop = ViewConfiguration.get(themedCtx).scaledTouchSlop
        var dragStartRawY = 0f
        var dragStartWindowTop = 0f
        var dragging = false

        view.setOnTouchListener { v, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                onOutsideTouch(event)
                return@setOnTouchListener false
            }
            val currentParams = layoutParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartRawY = event.rawY
                    dragStartWindowTop = if (dockedTop) {
                        currentParams.y.toFloat()
                    } else {
                        (cachedScreenHeightPx - cachedBarHeightPx - currentParams.y).toFloat()
                    }
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - dragStartRawY
                    if (!dragging && abs(dy) > touchSlop) {
                        dragging = true
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    if (dragging) {
                        val minTop = cachedTopMarginPx
                        val maxTop = (cachedScreenHeightPx - cachedBarHeightPx - cachedBottomMarginPx)
                            .coerceAtLeast(minTop)
                        val newTop = (dragStartWindowTop + dy).roundToInt().coerceIn(minTop, maxTop)
                        currentParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                        currentParams.y = newTop
                        try {
                            wm.updateViewLayout(v, currentParams)
                        } catch (_: Throwable) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragging) return@setOnTouchListener false
                    val centerTop = currentParams.y + cachedBarHeightPx / 2
                    val dockTop = centerTop < cachedScreenHeightPx / 2
                    dockedTop = dockTop
                    currentParams.gravity = (if (dockTop) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL
                    currentParams.y = if (dockTop) cachedTopMarginPx else cachedBottomMarginPx
                    try {
                        wm.updateViewLayout(v, currentParams)
                    } catch (_: Throwable) {
                    }
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    AppPrefs.setOverlayDockTop(serviceContext, dockTop)
                    onDockChanged(dockTop)
                    dragging = false
                    true
                }
                else -> false
            }
        }

        return try {
            view.alpha = 0f
            view.translationY = (if (dockedTop) -14f else 14f) * density
            wm.addView(view, params)
            overlayView = view
            view.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(110L)
                .setInterpolator(DecelerateInterpolator())
                .start()
            Log.d(TAG, "overlay shown width=$barWidth height=$barHeightPx dockTop=$dockedTop")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "overlay add failed", t)
            clearRefs()
            false
        }
    }

    fun updateStatus(
        mode: CaptureMode,
        screenCount: Float,
        heightProgress: Float,
        reachedBottom: Boolean,
        hitMaxHeight: Boolean,
        switchedByUser: Boolean = false,
        customSubtitle: String? = null
    ) {
        val ctx = overlayContext ?: serviceContext
        val screenText = String.format(Locale.US, "%.1f", max(1.0f, screenCount))
        val isAutoActive = mode == CaptureMode.AUTO && !reachedBottom && !hitMaxHeight

        val title = when {
            hitMaxHeight -> ctx.getString(R.string.overlay_title_full, screenText)
            reachedBottom -> ctx.getString(R.string.overlay_title_bottom, screenText)
            mode == CaptureMode.AUTO -> ctx.getString(R.string.overlay_title_auto, screenText)
            else -> ctx.getString(R.string.overlay_title_manual, screenText)
        }
        val subtitle = when {
            customSubtitle != null -> customSubtitle
            hitMaxHeight -> ctx.getString(R.string.overlay_full_subtitle)
            reachedBottom -> ctx.getString(R.string.overlay_bottom_subtitle)
            switchedByUser -> ctx.getString(R.string.overlay_switched_subtitle)
            mode == CaptureMode.AUTO -> ctx.getString(R.string.overlay_auto_subtitle)
            else -> ctx.getString(R.string.overlay_manual_subtitle)
        }

        val dotColor = when {
            hitMaxHeight || reachedBottom -> MaterialColors.getColor(
                ctx, com.google.android.material.R.attr.colorTertiary, 0xFF6750A4.toInt()
            )
            else -> MaterialColors.getColor(
                ctx, com.google.android.material.R.attr.colorPrimary, 0xFF6750A4.toInt()
            )
        }

        overlayTitle?.text = title
        showSubtitle(subtitle, isWarn = customSubtitle != null || hitMaxHeight)
        overlayProgress?.visibility = if (isAutoActive) View.VISIBLE else View.GONE
        overlayDot?.visibility = if (isAutoActive) View.GONE else View.VISIBLE
        overlayDot?.backgroundTintList = ColorStateList.valueOf(dotColor)

        val clampedProgress = (heightProgress.coerceIn(0f, 1f) * 1000f).roundToInt()
        overlayHeightProgress?.apply {
            progress = clampedProgress
            val tint = if (clampedProgress >= 850) {
                MaterialColors.getColor(ctx, androidx.appcompat.R.attr.colorError, 0xFFB3261E.toInt())
            } else {
                MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorPrimary, 0xFF6750A4.toInt())
            }
            progressTintList = ColorStateList.valueOf(tint)
        }

        val milestoneNow = reachedBottom || hitMaxHeight
        if (milestoneNow && !lastMilestoneReached) {
            overlayView?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
        lastMilestoneReached = milestoneNow

        overlayModeBtn?.apply {
            visibility = if (hitMaxHeight) View.GONE else View.VISIBLE
            text = ctx.getString(
                if (isAutoActive) R.string.overlay_btn_pause else R.string.overlay_btn_auto
            )
        }
    }

    fun showSubtitle(text: String, isWarn: Boolean) {
        val ctx = overlayContext ?: return
        val color = if (isWarn) {
            MaterialColors.getColor(ctx, androidx.appcompat.R.attr.colorError, 0xFFB3261E.toInt())
        } else {
            MaterialColors.getColor(
                ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF49454F.toInt()
            )
        }
        overlaySubtitle?.apply {
            this.text = text
            setTextColor(color)
        }
    }

    fun hide() {
        val view = overlayView ?: return
        clearRefs()
        val wm = serviceContext.getSystemService(WindowManager::class.java) ?: return
        try {
            wm.removeViewImmediate(view)
        } catch (_: Throwable) {
            try {
                wm.removeView(view)
            } catch (t: Throwable) {
                Log.w(TAG, "overlay remove failed", t)
            }
        }
    }

    private fun clearRefs() {
        overlayView = null
        layoutParams = null
        overlayContext = null
        overlayTitle = null
        overlaySubtitle = null
        overlayDot = null
        overlayProgress = null
        overlayHeightProgress = null
        overlayModeBtn = null
        overlayCancelBtn = null
        overlayDoneBtn = null
    }

    companion object {
        private const val TAG = "CaptureOverlay"
    }
}
