package dev.cplusdroid.screenshot

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Interactive 2D HSV Hue-Saturation color wheel for RGB/custom pen color selection.
 */
class ColorWheelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private var wheelBitmap: Bitmap? = null
    private var centerX = 0f
    private var centerY = 0f
    private var radius = 0f

    private var hue = 0f
    private var sat = 0.85f
    private var value = 1f

    var onColorChanged: ((Int) -> Unit)? = null

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = Color.argb(48, 0, 0, 0)
    }
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val reticleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val reticleOuterStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        color = Color.WHITE
    }
    private val reticleInnerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        color = Color.argb(180, 0, 0, 0)
    }

    fun getColor(): Int = Color.HSVToColor(floatArrayOf(hue, sat, value))

    fun setColor(rgb: Int) {
        val hsv = FloatArray(3)
        Color.colorToHSV(rgb, hsv)
        hue = hsv[0]
        sat = hsv[1]
        value = hsv[2].coerceAtLeast(0.08f)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        wheelBitmap?.recycle()
        wheelBitmap = null
        val pad = 14f * density
        centerX = w * 0.5f
        centerY = h * 0.5f
        radius = (min(w, h) * 0.5f - pad).coerceAtLeast(16f)
        if (w > 0 && h > 0) {
            wheelBitmap = buildWheelBitmap(w, h, centerX, centerY, radius)
        }
    }

    private fun buildWheelBitmap(w: Int, h: Int, cx: Float, cy: Float, r: Float): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val hueColors = intArrayOf(
            Color.RED,
            Color.MAGENTA,
            Color.BLUE,
            Color.CYAN,
            Color.GREEN,
            Color.YELLOW,
            Color.RED
        )
        val sweep = SweepGradient(cx, cy, hueColors, null)
        val radial = RadialGradient(cx, cy, r, Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        val wheelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = ComposeShader(sweep, radial, PorterDuff.Mode.SRC_OVER)
        }
        c.drawCircle(cx, cy, r, wheelPaint)
        return bmp
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = wheelBitmap ?: return
        canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)
        if (value < 0.99f) {
            val alpha = ((1f - value) * 210f).toInt().coerceIn(0, 210)
            dimPaint.color = Color.argb(alpha, 0, 0, 0)
            canvas.drawCircle(centerX, centerY, radius, dimPaint)
        }
        canvas.drawCircle(centerX, centerY, radius, rimPaint)

        // Note: SweepGradient advances clockwise in screen space (+y down), matching negative hue angle.
        val angleRad = (-hue * PI / 180.0)
        val dist = sat * radius
        val rx = centerX + (cos(angleRad) * dist).toFloat()
        val ry = centerY + (sin(angleRad) * dist).toFloat()
        val indicatorR = 11f * density
        reticleFillPaint.color = getColor()
        canvas.drawCircle(rx, ry, indicatorR, reticleFillPaint)
        canvas.drawCircle(rx, ry, indicatorR, reticleOuterStroke)
        canvas.drawCircle(rx, ry, indicatorR + 1.2f * density, reticleInnerStroke)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (radius <= 0f) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val dx = event.x - centerX
                val dy = event.y - centerY
                val dist = hypot(dx, dy).coerceAtMost(radius)
                var deg = Math.toDegrees((-atan2(dy.toDouble(), dx.toDouble()))).toFloat()
                if (deg < 0f) deg += 360f
                hue = deg % 360f
                sat = (dist / radius).coerceIn(0f, 1f)
                if (value < 0.15f) value = 1f
                invalidate()
                onColorChanged?.invoke(getColor())
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        wheelBitmap?.recycle()
        wheelBitmap = null
        super.onDetachedFromWindow()
    }
}
