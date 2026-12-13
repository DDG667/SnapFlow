package dev.cplusdroid.screenshot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.core.view.ViewCompat
import com.google.android.material.color.MaterialColors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Interactive region-selection view for [RegionCaptureActivity].
 * Supports freehand rectangle drawing, 4-corner / 4-edge resizing (with optional
 * aspect ratio lock), dragging to reposition, and live `W × H` badge.
 */
class RegionSelectionView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private enum class DragMode {
        NONE, MOVE, NEW_RECT,
        LEFT, TOP, RIGHT, BOTTOM,
        TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT
    }

    private val density = resources.displayMetrics.density
    private var sourceBitmap: Bitmap? = null
    private val imageBounds = RectF()
    private val selRect = RectF()
    private val anchorRect = RectF()
    private var aspectRatio: Float? = null

    private var dragMode = DragMode.NONE
    private var downX = 0f
    private var downY = 0f
    private var loupeViewX = 0f
    private var loupeViewY = 0f
    private var showLoupe = false

    var onSelectionChanged: ((Rect) -> Unit)? = null

    private val colorPrimary = MaterialColors.getColor(
        context, com.google.android.material.R.attr.colorPrimary, Color.rgb(27, 110, 243)
    )
    private val colorOnPrimary = MaterialColors.getColor(
        context, com.google.android.material.R.attr.colorOnPrimary, Color.WHITE
    )

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val scrimPaint = Paint().apply {
        color = Color.argb(145, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorPrimary
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorPrimary
        style = Paint.Style.STROKE
        strokeWidth = 4.5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorPrimary
        style = Paint.Style.FILL
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorOnPrimary
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val badgeRect = RectF()
    private val loupeClipPath = android.graphics.Path()
    private val loupeSrcRect = Rect()
    private val loupeDstRect = RectF()
    private val loupeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }
    private val loupeRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorPrimary
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    private val loupeCrossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val leftExclRect = Rect()
    private val rightExclRect = Rect()
    private val exclusionRects = listOf(leftExclRect, rightExclRect)

    fun setBitmap(bitmap: Bitmap) {
        sourceBitmap = bitmap
        updateImageBoundsAndDefaultSelection()
        invalidate()
    }

    fun setAspectRatio(ratio: Float?) {
        aspectRatio = ratio
        val bmp = sourceBitmap ?: return
        if (!imageBounds.isEmpty && !selRect.isEmpty) {
            val pxRect = getSelectedRectPx()
            val adjusted = CaptureGeometryMath.clampRegionRect(
                CaptureGeometryMath.IntRect(pxRect.left, pxRect.top, pxRect.right, pxRect.bottom),
                maxW = bmp.width,
                maxH = bmp.height,
                minSize = MIN_SIZE_PX,
                aspectRatio = ratio
            )
            setSelFromImageRect(adjusted)
            invalidate()
            notifyChanged()
        }
    }

    fun selectFull() {
        aspectRatio = null
        if (!imageBounds.isEmpty) {
            selRect.set(imageBounds)
            invalidate()
            notifyChanged()
        }
    }

    fun getSelectedRectPx(): Rect {
        val bmp = sourceBitmap ?: return Rect(0, 0, 1, 1)
        if (imageBounds.isEmpty) return Rect(0, 0, bmp.width, bmp.height)
        val scaleX = bmp.width / imageBounds.width()
        val scaleY = bmp.height / imageBounds.height()
        val left = ((selRect.left - imageBounds.left) * scaleX).roundToInt()
        val top = ((selRect.top - imageBounds.top) * scaleY).roundToInt()
        val right = ((selRect.right - imageBounds.left) * scaleX).roundToInt()
        val bottom = ((selRect.bottom - imageBounds.top) * scaleY).roundToInt()
        val clamped = CaptureGeometryMath.clampRegionRect(
            CaptureGeometryMath.IntRect(left, top, right, bottom),
            maxW = bmp.width,
            maxH = bmp.height,
            minSize = MIN_SIZE_PX
        )
        return Rect(clamped.left, clamped.top, clamped.right, clamped.bottom)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateImageBoundsAndDefaultSelection()
    }

    private fun updateImageBoundsAndDefaultSelection() {
        val bmp = sourceBitmap ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f || bmp.width <= 0 || bmp.height <= 0) return

        val scale = min(vw / bmp.width, vh / bmp.height)
        val drawW = bmp.width * scale
        val drawH = bmp.height * scale
        val left = (vw - drawW) / 2f
        val top = (vh - drawH) / 2f
        imageBounds.set(left, top, left + drawW, top + drawH)

        val defW = drawW * 0.78f
        val defH = drawH * 0.42f
        val cx = imageBounds.centerX()
        val cy = imageBounds.centerY()
        selRect.set(cx - defW / 2f, cy - defH / 2f, cx + defW / 2f, cy + defH / 2f)
        notifyChanged()
    }

    private fun setSelFromImageRect(rect: CaptureGeometryMath.IntRect) {
        val bmp = sourceBitmap ?: return
        val scaleX = imageBounds.width() / bmp.width
        val scaleY = imageBounds.height() / bmp.height
        selRect.set(
            imageBounds.left + rect.left * scaleX,
            imageBounds.top + rect.top * scaleY,
            imageBounds.left + rect.right * scaleX,
            imageBounds.top + rect.bottom * scaleY
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = sourceBitmap ?: return
        if (imageBounds.isEmpty) return

        canvas.drawBitmap(bmp, null, imageBounds, bmpPaint)

        // Four non-overlapping scrims around selection
        canvas.drawRect(imageBounds.left, imageBounds.top, imageBounds.right, selRect.top, scrimPaint)
        canvas.drawRect(imageBounds.left, selRect.bottom, imageBounds.right, imageBounds.bottom, scrimPaint)
        canvas.drawRect(imageBounds.left, selRect.top, selRect.left, selRect.bottom, scrimPaint)
        canvas.drawRect(selRect.right, selRect.top, imageBounds.right, selRect.bottom, scrimPaint)

        // Subtle rule-of-thirds lines while dragging
        if (dragMode != DragMode.NONE) {
            val w3 = selRect.width() / 3f
            val h3 = selRect.height() / 3f
            canvas.drawLine(selRect.left + w3, selRect.top, selRect.left + w3, selRect.bottom, gridPaint)
            canvas.drawLine(selRect.left + 2 * w3, selRect.top, selRect.left + 2 * w3, selRect.bottom, gridPaint)
            canvas.drawLine(selRect.left, selRect.top + h3, selRect.right, selRect.top + h3, gridPaint)
            canvas.drawLine(selRect.left, selRect.top + 2 * h3, selRect.right, selRect.top + 2 * h3, gridPaint)
        }

        canvas.drawRect(selRect, borderPaint)
        drawCornerBrackets(canvas)
        drawSizeBadge(canvas)
        if (showLoupe) {
            drawMagnifierLoupe(canvas, bmp)
        }
        updateGestureExclusion()
    }

    private fun updateGestureExclusion() {
        val exclHalfW = (32f * density).roundToInt()
        val exclHalfH = (80f * density).roundToInt()
        val cy = selRect.centerY().roundToInt().coerceIn(0, height)
        val lxL = max(0, selRect.left.roundToInt() - exclHalfW)
        val nyT = max(0, cy - exclHalfH)
        val lxR = min(width, selRect.left.roundToInt() + exclHalfW)
        val nyB = min(height, cy + exclHalfH)
        val rxL = max(0, selRect.right.roundToInt() - exclHalfW)
        val rxR = min(width, selRect.right.roundToInt() + exclHalfW)
        if (leftExclRect.left == lxL && leftExclRect.top == nyT &&
            leftExclRect.right == lxR && leftExclRect.bottom == nyB &&
            rightExclRect.left == rxL && rightExclRect.right == rxR
        ) {
            return
        }
        leftExclRect.set(lxL, nyT, lxR, nyB)
        rightExclRect.set(rxL, nyT, rxR, nyB)
        post {
            if (isAttachedToWindow) {
                ViewCompat.setSystemGestureExclusionRects(this, exclusionRects)
            }
        }
    }

    private fun drawCornerBrackets(canvas: Canvas) {
        val arm = min(22f * density, min(selRect.width(), selRect.height()) * 0.35f)
        val l = selRect.left
        val t = selRect.top
        val r = selRect.right
        val b = selRect.bottom

        canvas.drawLine(l, t, l + arm, t, cornerPaint)
        canvas.drawLine(l, t, l, t + arm, cornerPaint)

        canvas.drawLine(r, t, r - arm, t, cornerPaint)
        canvas.drawLine(r, t, r, t + arm, cornerPaint)

        canvas.drawLine(l, b, l + arm, b, cornerPaint)
        canvas.drawLine(l, b, l, b - arm, cornerPaint)

        canvas.drawLine(r, b, r - arm, b, cornerPaint)
        canvas.drawLine(r, b, r, b - arm, cornerPaint)
    }

    private fun drawSizeBadge(canvas: Canvas) {
        val px = getSelectedRectPx()
        val label = "${px.width()} × ${px.height()}"
        val textW = badgeTextPaint.measureText(label)
        val pillW = textW + 20f * density
        val pillH = 24f * density
        val gap = 8f * density
        val top = if (selRect.top - gap - pillH >= imageBounds.top) {
            selRect.top - gap - pillH
        } else {
            (selRect.top + gap).coerceAtMost(imageBounds.bottom - pillH)
        }
        val cx = selRect.centerX().coerceIn(
            imageBounds.left + pillW / 2f + 4f,
            (imageBounds.right - pillW / 2f - 4f).coerceAtLeast(imageBounds.left + pillW / 2f)
        )
        badgeRect.set(cx - pillW / 2f, top, cx + pillW / 2f, top + pillH)
        canvas.drawRoundRect(badgeRect, pillH / 2f, pillH / 2f, badgeBgPaint)
        val fm = badgeTextPaint.fontMetrics
        val textY = badgeRect.centerY() - (fm.ascent + fm.descent) / 2f
        canvas.drawText(label, cx, textY, badgeTextPaint)
    }

    private fun drawMagnifierLoupe(canvas: Canvas, bmp: Bitmap) {
        if (imageBounds.width() <= 0f || imageBounds.height() <= 0f) return
        val radius = 46f * density
        val zoom = 2.4f
        val verticalOffset = 76f * density
        val minTop = imageBounds.top + radius + 6f * density
        val centerY = if (loupeViewY - verticalOffset >= minTop) {
            loupeViewY - verticalOffset
        } else {
            (loupeViewY + verticalOffset).coerceAtMost(imageBounds.bottom - radius - 6f * density)
        }
        val centerX = loupeViewX.coerceIn(
            imageBounds.left + radius + 6f * density,
            (imageBounds.right - radius - 6f * density).coerceAtLeast(imageBounds.left + radius + 6f * density)
        )

        val focusU = ((loupeViewX - imageBounds.left) / imageBounds.width()).coerceIn(0f, 1f)
        val focusV = ((loupeViewY - imageBounds.top) / imageBounds.height()).coerceIn(0f, 1f)
        val srcCenterX = focusU * bmp.width
        val srcCenterY = focusV * bmp.height
        val srcHalfW = (radius / zoom) * (bmp.width / imageBounds.width())
        val srcHalfH = (radius / zoom) * (bmp.height / imageBounds.height())

        val sL = (srcCenterX - srcHalfW).roundToInt().coerceIn(0, max(0, bmp.width - 2))
        val sT = (srcCenterY - srcHalfH).roundToInt().coerceIn(0, max(0, bmp.height - 2))
        val sR = (srcCenterX + srcHalfW).roundToInt().coerceIn(sL + 1, bmp.width)
        val sB = (srcCenterY + srcHalfH).roundToInt().coerceIn(sT + 1, bmp.height)
        loupeSrcRect.set(sL, sT, sR, sB)
        loupeDstRect.set(centerX - radius, centerY - radius, centerX + radius, centerY + radius)

        canvas.save()
        loupeClipPath.reset()
        loupeClipPath.addCircle(centerX, centerY, radius, android.graphics.Path.Direction.CW)
        canvas.drawCircle(centerX, centerY, radius, loupeBgPaint)
        canvas.clipPath(loupeClipPath)
        canvas.drawBitmap(bmp, loupeSrcRect, loupeDstRect, bmpPaint)
        val crossArm = 10f * density
        canvas.drawLine(centerX - crossArm, centerY, centerX + crossArm, centerY, loupeCrossPaint)
        canvas.drawLine(centerX, centerY - crossArm, centerX, centerY + crossArm, loupeCrossPaint)
        canvas.restore()

        canvas.drawCircle(centerX, centerY, radius, loupeRingPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (imageBounds.isEmpty) return false
        val minViewDim = 40f * density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x.coerceIn(imageBounds.left, imageBounds.right)
                downY = event.y.coerceIn(imageBounds.top, imageBounds.bottom)
                anchorRect.set(selRect)
                dragMode = hitTest(downX, downY)
                if (dragMode != DragMode.NONE) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                updateLoupeAnchor(downX, downY)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val x = event.x.coerceIn(imageBounds.left, imageBounds.right)
                val y = event.y.coerceIn(imageBounds.top, imageBounds.bottom)
                val dx = x - downX
                val dy = y - downY

                when (dragMode) {
                    DragMode.MOVE -> {
                        val w = anchorRect.width()
                        val h = anchorRect.height()
                        val nl = (anchorRect.left + dx).coerceIn(imageBounds.left, imageBounds.right - w)
                        val nt = (anchorRect.top + dy).coerceIn(imageBounds.top, imageBounds.bottom - h)
                        selRect.set(nl, nt, nl + w, nt + h)
                    }
                    DragMode.NEW_RECT -> {
                        var l = min(downX, x)
                        var r = max(downX, x)
                        var t = min(downY, y)
                        var b = max(downY, y)
                        if (r - l < minViewDim) r = (l + minViewDim).coerceAtMost(imageBounds.right)
                        if (b - t < minViewDim) b = (t + minViewDim).coerceAtMost(imageBounds.bottom)
                        selRect.set(l, t, r, b)
                        applyAspectRatio(keepCenter = false)
                    }
                    DragMode.LEFT -> {
                        selRect.left = (anchorRect.left + dx).coerceIn(imageBounds.left, selRect.right - minViewDim)
                        applyAspectRatio(anchorRight = true, anchorBottom = false)
                    }
                    DragMode.RIGHT -> {
                        selRect.right = (anchorRect.right + dx).coerceIn(selRect.left + minViewDim, imageBounds.right)
                        applyAspectRatio(anchorRight = false, anchorBottom = false)
                    }
                    DragMode.TOP -> {
                        selRect.top = (anchorRect.top + dy).coerceIn(imageBounds.top, selRect.bottom - minViewDim)
                        applyAspectRatio(anchorRight = false, anchorBottom = true)
                    }
                    DragMode.BOTTOM -> {
                        selRect.bottom = (anchorRect.bottom + dy).coerceIn(selRect.top + minViewDim, imageBounds.bottom)
                        applyAspectRatio(anchorRight = false, anchorBottom = false)
                    }
                    DragMode.TOP_LEFT -> {
                        selRect.left = (anchorRect.left + dx).coerceIn(imageBounds.left, selRect.right - minViewDim)
                        selRect.top = (anchorRect.top + dy).coerceIn(imageBounds.top, selRect.bottom - minViewDim)
                        applyAspectRatio(anchorRight = true, anchorBottom = true)
                    }
                    DragMode.TOP_RIGHT -> {
                        selRect.right = (anchorRect.right + dx).coerceIn(selRect.left + minViewDim, imageBounds.right)
                        selRect.top = (anchorRect.top + dy).coerceIn(imageBounds.top, selRect.bottom - minViewDim)
                        applyAspectRatio(anchorRight = false, anchorBottom = true)
                    }
                    DragMode.BOTTOM_LEFT -> {
                        selRect.left = (anchorRect.left + dx).coerceIn(imageBounds.left, selRect.right - minViewDim)
                        selRect.bottom = (anchorRect.bottom + dy).coerceIn(selRect.top + minViewDim, imageBounds.bottom)
                        applyAspectRatio(anchorRight = true, anchorBottom = false)
                    }
                    DragMode.BOTTOM_RIGHT -> {
                        selRect.right = (anchorRect.right + dx).coerceIn(selRect.left + minViewDim, imageBounds.right)
                        selRect.bottom = (anchorRect.bottom + dy).coerceIn(selRect.top + minViewDim, imageBounds.bottom)
                        applyAspectRatio(anchorRight = false, anchorBottom = false)
                    }
                    DragMode.NONE -> Unit
                }
                updateLoupeAnchor(x, y)
                invalidate()
                notifyChanged()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragMode = DragMode.NONE
                showLoupe = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateLoupeAnchor(touchX: Float, touchY: Float) {
        showLoupe = dragMode != DragMode.NONE && dragMode != DragMode.MOVE
        if (!showLoupe) return
        when (dragMode) {
            DragMode.LEFT -> {
                loupeViewX = selRect.left
                loupeViewY = touchY
            }
            DragMode.RIGHT -> {
                loupeViewX = selRect.right
                loupeViewY = touchY
            }
            DragMode.TOP -> {
                loupeViewX = touchX
                loupeViewY = selRect.top
            }
            DragMode.BOTTOM -> {
                loupeViewX = touchX
                loupeViewY = selRect.bottom
            }
            DragMode.TOP_LEFT -> {
                loupeViewX = selRect.left
                loupeViewY = selRect.top
            }
            DragMode.TOP_RIGHT -> {
                loupeViewX = selRect.right
                loupeViewY = selRect.top
            }
            DragMode.BOTTOM_LEFT -> {
                loupeViewX = selRect.left
                loupeViewY = selRect.bottom
            }
            DragMode.BOTTOM_RIGHT -> {
                loupeViewX = selRect.right
                loupeViewY = selRect.bottom
            }
            DragMode.NEW_RECT -> {
                loupeViewX = touchX
                loupeViewY = touchY
            }
            DragMode.NONE, DragMode.MOVE -> Unit
        }
    }

    private fun applyAspectRatio(
        keepCenter: Boolean = false,
        anchorRight: Boolean = false,
        anchorBottom: Boolean = false
    ) {
        val ratio = aspectRatio ?: return
        var w = selRect.width()
        var h = w / ratio
        if (h > imageBounds.height()) {
            h = imageBounds.height()
            w = h * ratio
        }
        if (w > imageBounds.width()) {
            w = imageBounds.width()
            h = w / ratio
        }
        val l: Float
        val t: Float
        if (keepCenter) {
            l = (selRect.centerX() - w / 2f).coerceIn(imageBounds.left, imageBounds.right - w)
            t = (selRect.centerY() - h / 2f).coerceIn(imageBounds.top, imageBounds.bottom - h)
        } else {
            l = if (anchorRight) (selRect.right - w).coerceIn(imageBounds.left, imageBounds.right - w)
            else selRect.left.coerceIn(imageBounds.left, imageBounds.right - w)
            t = if (anchorBottom) (selRect.bottom - h).coerceIn(imageBounds.top, imageBounds.bottom - h)
            else selRect.top.coerceIn(imageBounds.top, imageBounds.bottom - h)
        }
        selRect.set(l, t, l + w, t + h)
    }

    private fun hitTest(x: Float, y: Float): DragMode {
        val r = 28f * density
        val nearL = abs(x - selRect.left) <= r
        val nearR = abs(x - selRect.right) <= r
        val nearT = abs(y - selRect.top) <= r
        val nearB = abs(y - selRect.bottom) <= r
        val inX = x in (selRect.left - r)..(selRect.right + r)
        val inY = y in (selRect.top - r)..(selRect.bottom + r)

        return when {
            nearL && nearT -> DragMode.TOP_LEFT
            nearR && nearT -> DragMode.TOP_RIGHT
            nearL && nearB -> DragMode.BOTTOM_LEFT
            nearR && nearB -> DragMode.BOTTOM_RIGHT
            nearL && inY -> DragMode.LEFT
            nearR && inY -> DragMode.RIGHT
            nearT && inX -> DragMode.TOP
            nearB && inX -> DragMode.BOTTOM
            selRect.contains(x, y) -> DragMode.MOVE
            else -> DragMode.NEW_RECT
        }
    }

    private fun notifyChanged() {
        if (sourceBitmap != null) {
            onSelectionChanged?.invoke(getSelectedRectPx())
        }
    }

    companion object {
        private const val MIN_SIZE_PX = 64
    }
}
