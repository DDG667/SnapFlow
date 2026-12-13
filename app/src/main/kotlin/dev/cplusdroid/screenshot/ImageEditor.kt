package dev.cplusdroid.screenshot

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Non-destructive vector/redaction model and renderer for [PreviewActivity] / [LongCropView].
 * All [EditOp] coordinates are normalized to `0f..1f` of the full source image so preview
 * overlays and full-resolution export stay pixel-aligned.
 */
object ImageEditor {

    const val MIN_WIDTH_LEVEL = 1
    const val MAX_WIDTH_LEVEL = 20
    const val DEFAULT_WIDTH_LEVEL = 6
    const val MIN_STROKE_FRAC = 0.0022f
    const val MAX_STROKE_FRAC = 0.026f

    const val MIN_MOSAIC_INTENSITY = 1
    const val MAX_MOSAIC_INTENSITY = 10
    const val DEFAULT_MOSAIC_INTENSITY = 5
    const val MIN_MOSAIC_BLOCK_FRAC = 0.008f
    const val MAX_MOSAIC_BLOCK_FRAC = 0.048f

    const val MIN_MOSAIC_BRUSH_LEVEL = 1
    const val MAX_MOSAIC_BRUSH_LEVEL = 20
    const val DEFAULT_MOSAIC_BRUSH_LEVEL = 10
    const val MIN_MOSAIC_BRUSH_FRAC = 0.018f
    const val MAX_MOSAIC_BRUSH_FRAC = 0.095f

    fun widthLevelToFrac(level: Int): Float {
        val clamped = level.coerceIn(MIN_WIDTH_LEVEL, MAX_WIDTH_LEVEL)
        val t = (clamped - MIN_WIDTH_LEVEL).toFloat() / (MAX_WIDTH_LEVEL - MIN_WIDTH_LEVEL)
        return MIN_STROKE_FRAC + t * (MAX_STROKE_FRAC - MIN_STROKE_FRAC)
    }

    fun mosaicBlockPx(imageWidthPx: Int, intensity: Int): Int {
        val clamped = intensity.coerceIn(MIN_MOSAIC_INTENSITY, MAX_MOSAIC_INTENSITY)
        val t = (clamped - MIN_MOSAIC_INTENSITY).toFloat() / (MAX_MOSAIC_INTENSITY - MIN_MOSAIC_INTENSITY)
        val frac = MIN_MOSAIC_BLOCK_FRAC + t * (MAX_MOSAIC_BLOCK_FRAC - MIN_MOSAIC_BLOCK_FRAC)
        return max(6, (imageWidthPx.coerceAtLeast(1) * frac).roundToInt())
    }

    fun mosaicBrushLevelToFrac(level: Int): Float {
        val clamped = level.coerceIn(MIN_MOSAIC_BRUSH_LEVEL, MAX_MOSAIC_BRUSH_LEVEL)
        val t = (clamped - MIN_MOSAIC_BRUSH_LEVEL).toFloat() / (MAX_MOSAIC_BRUSH_LEVEL - MIN_MOSAIC_BRUSH_LEVEL)
        return MIN_MOSAIC_BRUSH_FRAC + t * (MAX_MOSAIC_BRUSH_FRAC - MIN_MOSAIC_BRUSH_FRAC)
    }

    /**
     * Builds a smooth quadratic-Bezier path through normalized [points], scaling and
     * translating into target canvas coordinates.
     */
    fun buildSmoothPenPath(
        points: List<PointF>,
        scaleX: Float,
        scaleY: Float,
        offsetX: Float = 0f,
        offsetY: Float = 0f,
        outPath: Path = Path()
    ): Path {
        outPath.reset()
        if (points.isEmpty()) return outPath
        val x0 = points[0].x * scaleX - offsetX
        val y0 = points[0].y * scaleY - offsetY
        outPath.moveTo(x0, y0)
        if (points.size == 2) {
            outPath.lineTo(points[1].x * scaleX - offsetX, points[1].y * scaleY - offsetY)
            return outPath
        }
        var prevX = x0
        var prevY = y0
        for (i in 1 until points.size - 1) {
            val curX = points[i].x * scaleX - offsetX
            val curY = points[i].y * scaleY - offsetY
            val midX = (prevX + curX) * 0.5f
            val midY = (prevY + curY) * 0.5f
            outPath.quadTo(prevX, prevY, midX, midY)
            prevX = curX
            prevY = curY
        }
        val last = points.last()
        outPath.lineTo(last.x * scaleX - offsetX, last.y * scaleY - offsetY)
        return outPath
    }

    enum class EditorTool {
        CROP,
        MOSAIC,
        PEN,
        ARROW,
        LINE,
        RECT,
        OVAL,
        STEP,
        TEXT,
        SPOTLIGHT,
        SPLIT_LINES
    }

    enum class MosaicMode {
        BRUSH,
        RECT
    }

    enum class AnnotateMode {
        PEN,
        ARROW,
        LINE,
        RECT,
        OVAL,
        STEP,
        TEXT,
        SPOTLIGHT;

        fun toEditorTool(): EditorTool = when (this) {
            PEN -> EditorTool.PEN
            ARROW -> EditorTool.ARROW
            LINE -> EditorTool.LINE
            RECT -> EditorTool.RECT
            OVAL -> EditorTool.OVAL
            STEP -> EditorTool.STEP
            TEXT -> EditorTool.TEXT
            SPOTLIGHT -> EditorTool.SPOTLIGHT
        }
    }

    enum class FrameBackground {
        NONE,
        MONET,
        OCEAN,
        SUNSET,
        FOREST,
        SLATE,
        LIGHT
    }

    data class BeautifyConfig(
        val background: FrameBackground = FrameBackground.NONE,
        val cornerRadiusFrac: Float = 0.032f,
        val paddingFrac: Float = 0.055f,
        val monetStartColor: Int = Color.rgb(103, 80, 164),
        val monetEndColor: Int = Color.rgb(208, 188, 255)
    )

    sealed class EditOp {
        data class MosaicRect(
            val rect: RectF,
            val intensity: Int = DEFAULT_MOSAIC_INTENSITY
        ) : EditOp()
        data class MosaicStroke(
            val points: List<PointF>,
            val brushWidthFrac: Float = mosaicBrushLevelToFrac(DEFAULT_MOSAIC_BRUSH_LEVEL),
            val intensity: Int = DEFAULT_MOSAIC_INTENSITY
        ) : EditOp()
        data class HighlightRect(
            val rect: RectF,
            val color: Int,
            val strokeWidthFrac: Float = widthLevelToFrac(DEFAULT_WIDTH_LEVEL)
        ) : EditOp()
        data class OvalRect(
            val rect: RectF,
            val color: Int,
            val strokeWidthFrac: Float = widthLevelToFrac(DEFAULT_WIDTH_LEVEL)
        ) : EditOp()
        data class LineStroke(
            val start: PointF,
            val end: PointF,
            val color: Int,
            val strokeWidthFrac: Float = widthLevelToFrac(DEFAULT_WIDTH_LEVEL)
        ) : EditOp()
        data class ArrowStroke(
            val start: PointF,
            val end: PointF,
            val color: Int,
            val strokeWidthFrac: Float = widthLevelToFrac(DEFAULT_WIDTH_LEVEL)
        ) : EditOp()
        data class PenStroke(
            val points: List<PointF>,
            val color: Int,
            val strokeWidthFrac: Float = widthLevelToFrac(DEFAULT_WIDTH_LEVEL)
        ) : EditOp()
        data class StepBadge(
            val center: PointF,
            val number: Int,
            val color: Int,
            val sizeFrac: Float = widthLevelToFrac(DEFAULT_WIDTH_LEVEL)
        ) : EditOp()
        data class TextNote(
            val anchor: PointF,
            val text: String,
            val color: Int,
            val sizeFrac: Float = widthLevelToFrac(DEFAULT_WIDTH_LEVEL)
        ) : EditOp()
        data class SpotlightRect(val rect: RectF) : EditOp()
    }

    fun applyEditsAndCrop(
        src: Bitmap,
        cropRect: Rect,
        ops: List<EditOp>,
        beautify: BeautifyConfig = BeautifyConfig()
    ): Bitmap {
        val safeCrop = Rect(
            cropRect.left.coerceIn(0, max(0, src.width - 1)),
            cropRect.top.coerceIn(0, max(0, src.height - 1)),
            cropRect.right.coerceIn(1, src.width),
            cropRect.bottom.coerceIn(1, src.height)
        )
        val outW = safeCrop.width().coerceAtLeast(1)
        val outH = safeCrop.height().coerceAtLeast(1)

        val safeScale = MemoryBudget.computeSafeScale(outW, outH, MemoryBudget.currentFreeHeapBytes())
        if (safeScale < 0.999f) {
            return renderScaledFallback(src, safeCrop, ops, beautify, safeScale)
        }

        return try {
            renderCropAndOps(src, safeCrop, ops, beautify)
        } catch (_: OutOfMemoryError) {
            System.gc()
            renderScaledFallback(src, safeCrop, ops, beautify, 0.6f)
        }
    }

    private fun renderScaledFallback(
        src: Bitmap,
        safeCrop: Rect,
        ops: List<EditOp>,
        beautify: BeautifyConfig,
        scale: Float
    ): Bitmap {
        val sw = max(1, (src.width * scale).toInt())
        val sh = max(1, (src.height * scale).toInt())
        val scaledSrc = try {
            Bitmap.createScaledBitmap(src, sw, sh, true)
        } catch (_: OutOfMemoryError) {
            return src
        }
        val scaledCrop = Rect(
            (safeCrop.left * scale).toInt().coerceIn(0, max(0, sw - 1)),
            (safeCrop.top * scale).toInt().coerceIn(0, max(0, sh - 1)),
            (safeCrop.right * scale).toInt().coerceIn(1, sw),
            (safeCrop.bottom * scale).toInt().coerceIn(1, sh)
        )
        return try {
            renderCropAndOps(scaledSrc, scaledCrop, ops, beautify)
        } catch (_: OutOfMemoryError) {
            scaledSrc
        } finally {
            if (scaledSrc !== src && !scaledSrc.isRecycled) scaledSrc.recycle()
        }
    }

    private fun renderCropAndOps(
        src: Bitmap,
        safeCrop: Rect,
        ops: List<EditOp>,
        beautify: BeautifyConfig
    ): Bitmap {
        val outW = safeCrop.width().coerceAtLeast(1)
        val outH = safeCrop.height().coerceAtLeast(1)

        val work = if (safeCrop.left == 0 && safeCrop.top == 0 &&
            outW == src.width && outH == src.height
        ) {
            src.copy(Bitmap.Config.ARGB_8888, true)
        } else {
            val cropped = Bitmap.createBitmap(src, safeCrop.left, safeCrop.top, outW, outH)
            if (cropped.isMutable && cropped.config == Bitmap.Config.ARGB_8888) {
                cropped
            } else {
                cropped.copy(Bitmap.Config.ARGB_8888, true).also {
                    if (it !== cropped) cropped.recycle()
                }
            }
        }

        if (ops.isEmpty()) {
            return applyBeautifyFrame(work, beautify, recycleInput = true)
        }

        val canvas = Canvas(work)
        val srcW = src.width.toFloat()
        val srcH = src.height.toFloat()
        val mosaicPaint = Paint().apply { isFilterBitmap = false }
        val mosaicBrushPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            isFilterBitmap = false
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val mosaicMatrix = Matrix()
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val tempRectF = RectF()

        for (op in ops) {
            when (op) {
                is EditOp.MosaicRect -> {
                    val left = (op.rect.left * srcW - safeCrop.left).roundToInt().coerceIn(0, outW - 1)
                    val top = (op.rect.top * srcH - safeCrop.top).roundToInt().coerceIn(0, outH - 1)
                    val right = (op.rect.right * srcW - safeCrop.left).roundToInt().coerceIn(left + 1, outW)
                    val bottom = (op.rect.bottom * srcH - safeCrop.top).roundToInt().coerceIn(top + 1, outH)
                    val rw = right - left
                    val rh = bottom - top
                    if (rw < 4 || rh < 4) continue
                    val block = mosaicBlockPx(src.width, op.intensity)
                    val smallW = max(1, (rw.toFloat() / block).roundToInt())
                    val smallH = max(1, (rh.toFloat() / block).roundToInt())
                    val region = Bitmap.createBitmap(work, left, top, rw, rh)
                    val tiny = Bitmap.createScaledBitmap(region, smallW, smallH, true)
                    region.recycle()
                    canvas.drawBitmap(
                        tiny,
                        Rect(0, 0, smallW, smallH),
                        Rect(left, top, right, bottom),
                        mosaicPaint
                    )
                    tiny.recycle()
                }
                is EditOp.MosaicStroke -> {
                    if (op.points.isEmpty()) continue
                    val brushW = max(10f, op.brushWidthFrac * srcW)
                    val pad = (brushW * 0.5f + 2f).roundToInt()
                    var minX = Float.POSITIVE_INFINITY
                    var minY = Float.POSITIVE_INFINITY
                    var maxX = Float.NEGATIVE_INFINITY
                    var maxY = Float.NEGATIVE_INFINITY
                    for (p in op.points) {
                        val px = p.x * srcW - safeCrop.left
                        val py = p.y * srcH - safeCrop.top
                        if (px < minX) minX = px
                        if (py < minY) minY = py
                        if (px > maxX) maxX = px
                        if (py > maxY) maxY = py
                    }
                    val left = (minX.toInt() - pad).coerceIn(0, outW - 1)
                    val top = (minY.toInt() - pad).coerceIn(0, outH - 1)
                    val right = (maxX.roundToInt() + pad).coerceIn(left + 1, outW)
                    val bottom = (maxY.roundToInt() + pad).coerceIn(top + 1, outH)
                    val rw = right - left
                    val rh = bottom - top
                    if (rw < 2 || rh < 2) continue

                    val block = mosaicBlockPx(src.width, op.intensity)
                    val smallW = max(1, (rw.toFloat() / block).roundToInt())
                    val smallH = max(1, (rh.toFloat() / block).roundToInt())
                    val region = Bitmap.createBitmap(work, left, top, rw, rh)
                    val tiny = Bitmap.createScaledBitmap(region, smallW, smallH, true)
                    region.recycle()

                    val shader = BitmapShader(tiny, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                    mosaicMatrix.reset()
                    mosaicMatrix.setScale(rw.toFloat() / smallW, rh.toFloat() / smallH)
                    mosaicMatrix.postTranslate(left.toFloat(), top.toFloat())
                    shader.setLocalMatrix(mosaicMatrix)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        shader.filterMode = BitmapShader.FILTER_MODE_NEAREST
                    }
                    mosaicBrushPaint.shader = shader
                    if (op.points.size == 1) {
                        mosaicBrushPaint.style = Paint.Style.FILL
                        val p = op.points[0]
                        canvas.drawCircle(
                            p.x * srcW - safeCrop.left,
                            p.y * srcH - safeCrop.top,
                            brushW / 2f,
                            mosaicBrushPaint
                        )
                    } else {
                        mosaicBrushPaint.style = Paint.Style.STROKE
                        mosaicBrushPaint.strokeWidth = brushW
                        val path = buildSmoothPenPath(
                            points = op.points,
                            scaleX = srcW,
                            scaleY = srcH,
                            offsetX = safeCrop.left.toFloat(),
                            offsetY = safeCrop.top.toFloat()
                        )
                        canvas.drawPath(path, mosaicBrushPaint)
                    }
                    mosaicBrushPaint.shader = null
                    tiny.recycle()
                }
                is EditOp.HighlightRect -> {
                    strokePaint.color = op.color
                    strokePaint.strokeWidth = max(2f, op.strokeWidthFrac * srcW)
                    val r = RectF(
                        op.rect.left * srcW - safeCrop.left,
                        op.rect.top * srcH - safeCrop.top,
                        op.rect.right * srcW - safeCrop.left,
                        op.rect.bottom * srcH - safeCrop.top
                    )
                    val radius = min(r.width(), r.height()) * 0.08f
                    canvas.drawRoundRect(r, radius, radius, strokePaint)
                }
                is EditOp.OvalRect -> {
                    strokePaint.color = op.color
                    strokePaint.strokeWidth = max(2f, op.strokeWidthFrac * srcW)
                    val r = RectF(
                        op.rect.left * srcW - safeCrop.left,
                        op.rect.top * srcH - safeCrop.top,
                        op.rect.right * srcW - safeCrop.left,
                        op.rect.bottom * srcH - safeCrop.top
                    )
                    canvas.drawOval(r, strokePaint)
                }
                is EditOp.LineStroke -> {
                    val strokeW = max(2f, op.strokeWidthFrac * srcW)
                    strokePaint.color = op.color
                    strokePaint.strokeWidth = strokeW
                    canvas.drawLine(
                        op.start.x * srcW - safeCrop.left,
                        op.start.y * srcH - safeCrop.top,
                        op.end.x * srcW - safeCrop.left,
                        op.end.y * srcH - safeCrop.top,
                        strokePaint
                    )
                }
                is EditOp.ArrowStroke -> {
                    val strokeW = max(2f, op.strokeWidthFrac * srcW)
                    drawArrow(
                        canvas = canvas,
                        sx = op.start.x * srcW - safeCrop.left,
                        sy = op.start.y * srcH - safeCrop.top,
                        ex = op.end.x * srcW - safeCrop.left,
                        ey = op.end.y * srcH - safeCrop.top,
                        strokeW = strokeW,
                        color = op.color,
                        strokePaint = strokePaint,
                        fillPaint = dotPaint
                    )
                }
                is EditOp.PenStroke -> {
                    if (op.points.isEmpty()) continue
                    val strokeW = max(2f, op.strokeWidthFrac * srcW)
                    if (op.points.size == 1) {
                        dotPaint.color = op.color
                        val p = op.points[0]
                        canvas.drawCircle(
                            p.x * srcW - safeCrop.left,
                            p.y * srcH - safeCrop.top,
                            strokeW / 2f,
                            dotPaint
                        )
                        continue
                    }
                    strokePaint.color = op.color
                    strokePaint.strokeWidth = strokeW
                    val path = buildSmoothPenPath(
                        points = op.points,
                        scaleX = srcW,
                        scaleY = srcH,
                        offsetX = safeCrop.left.toFloat(),
                        offsetY = safeCrop.top.toFloat()
                    )
                    canvas.drawPath(path, strokePaint)
                }
                is EditOp.StepBadge -> {
                    val radius = max(14f, op.sizeFrac * srcW * 2.1f)
                    drawStepBadge(
                        canvas = canvas,
                        cx = op.center.x * srcW - safeCrop.left,
                        cy = op.center.y * srcH - safeCrop.top,
                        radius = radius,
                        number = op.number,
                        color = op.color,
                        fillPaint = dotPaint,
                        textPaint = textPaint
                    )
                }
                is EditOp.TextNote -> {
                    val textSize = max(24f, op.sizeFrac * srcW * 3.8f)
                    drawTextNote(
                        canvas = canvas,
                        x = op.anchor.x * srcW - safeCrop.left,
                        y = op.anchor.y * srcH - safeCrop.top,
                        text = op.text,
                        textSize = textSize,
                        color = op.color,
                        bgPaint = dotPaint,
                        textPaint = textPaint,
                        outRect = tempRectF
                    )
                }
                is EditOp.SpotlightRect -> {
                    tempRectF.set(
                        op.rect.left * srcW - safeCrop.left,
                        op.rect.top * srcH - safeCrop.top,
                        op.rect.right * srcW - safeCrop.left,
                        op.rect.bottom * srcH - safeCrop.top
                    )
                    drawSpotlight(canvas, tempRectF, outW.toFloat(), outH.toFloat(), dotPaint, strokePaint, tempRectF)
                }
            }
        }
        return applyBeautifyFrame(work, beautify, recycleInput = true)
    }

    fun drawArrow(
        canvas: Canvas,
        sx: Float,
        sy: Float,
        ex: Float,
        ey: Float,
        strokeW: Float,
        color: Int,
        strokePaint: Paint,
        fillPaint: Paint,
        outPath: Path = Path()
    ) {
        val dx = ex - sx
        val dy = ey - sy
        val len = kotlin.math.hypot(dx, dy)
        if (len < 1f) return
        val angle = atan2(dy.toDouble(), dx.toDouble())
        val headLen = max(strokeW * 3.4f, min(len * 0.45f, strokeW * 4.5f))
        val lineEndX = ex - (cos(angle) * headLen * 0.55).toFloat()
        val lineEndY = ey - (sin(angle) * headLen * 0.55).toFloat()

        strokePaint.color = color
        strokePaint.strokeWidth = strokeW
        canvas.drawLine(sx, sy, lineEndX, lineEndY, strokePaint)

        val spread = Math.toRadians(28.0)
        val x1 = ex - (headLen * cos(angle - spread)).toFloat()
        val y1 = ey - (headLen * sin(angle - spread)).toFloat()
        val x2 = ex - (headLen * cos(angle + spread)).toFloat()
        val y2 = ey - (headLen * sin(angle + spread)).toFloat()

        outPath.reset()
        outPath.moveTo(ex, ey)
        outPath.lineTo(x1, y1)
        outPath.lineTo(x2, y2)
        outPath.close()
        fillPaint.color = color
        canvas.drawPath(outPath, fillPaint)
    }

    fun drawStepBadge(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        number: Int,
        color: Int,
        fillPaint: Paint,
        textPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    ) {
        fillPaint.color = Color.WHITE
        canvas.drawCircle(cx, cy, radius + max(2f, radius * 0.14f), fillPaint)
        fillPaint.color = color
        canvas.drawCircle(cx, cy, radius, fillPaint)

        textPaint.reset()
        textPaint.isAntiAlias = true
        textPaint.color = if (androidx.core.graphics.ColorUtils.calculateLuminance(color) > 0.6) {
            Color.BLACK
        } else {
            Color.WHITE
        }
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.typeface = Typeface.DEFAULT_BOLD
        textPaint.textSize = radius * 1.18f
        val fm = textPaint.fontMetrics
        val ty = cy - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(number.toString(), cx, ty, textPaint)
    }

    fun drawTextNote(
        canvas: Canvas,
        x: Float,
        y: Float,
        text: String,
        textSize: Float,
        color: Int,
        bgPaint: Paint,
        textPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG),
        outRect: RectF = RectF()
    ) {
        if (text.isBlank()) return
        textPaint.reset()
        textPaint.isAntiAlias = true
        textPaint.color = color
        textPaint.textSize = textSize
        textPaint.typeface = Typeface.DEFAULT_BOLD
        val lines = text.trim().lines()
        val fm = textPaint.fontMetrics
        val lineH = (fm.descent - fm.ascent) * 1.15f
        var maxW = 0f
        for (line in lines) {
            maxW = max(maxW, textPaint.measureText(line))
        }
        val padH = textSize * 0.42f
        val padV = textSize * 0.28f
        val boxW = maxW + padH * 2f
        val boxH = lineH * lines.size + padV * 2f
        val left = (x - boxW * 0.5f).coerceAtLeast(4f)
        val top = (y - boxH * 0.5f).coerceAtLeast(4f)
        outRect.set(left, top, left + boxW, top + boxH)

        val lum = androidx.core.graphics.ColorUtils.calculateLuminance(color)
        bgPaint.color = if (lum > 0.65) Color.argb(215, 24, 24, 28) else Color.argb(225, 255, 255, 255)
        canvas.drawRoundRect(outRect, textSize * 0.35f, textSize * 0.35f, bgPaint)

        var curY = outRect.top + padV - fm.ascent
        for (line in lines) {
            canvas.drawText(line, outRect.left + padH, curY, textPaint)
            curY += lineH
        }
    }

    fun drawSpotlight(
        canvas: Canvas,
        focusRect: RectF,
        totalW: Float,
        totalH: Float,
        scrimPaint: Paint,
        borderPaint: Paint,
        outRect: RectF = RectF()
    ) {
        val left = focusRect.left.coerceIn(0f, totalW)
        val top = focusRect.top.coerceIn(0f, totalH)
        val right = focusRect.right.coerceIn(left, totalW)
        val bottom = focusRect.bottom.coerceIn(top, totalH)

        scrimPaint.color = Color.argb(148, 0, 0, 0)
        if (top > 0f) canvas.drawRect(0f, 0f, totalW, top, scrimPaint)
        if (bottom < totalH) canvas.drawRect(0f, bottom, totalW, totalH, scrimPaint)
        if (left > 0f) canvas.drawRect(0f, top, left, bottom, scrimPaint)
        if (right < totalW) canvas.drawRect(right, top, totalW, bottom, scrimPaint)

        borderPaint.color = Color.argb(220, 255, 255, 255)
        borderPaint.strokeWidth = max(2f, totalW * 0.003f)
        outRect.set(left, top, right, bottom)
        canvas.drawRoundRect(outRect, 12f, 12f, borderPaint)
    }

    fun frameGradientColors(config: BeautifyConfig): Pair<Int, Int> = when (config.background) {
        FrameBackground.NONE -> Color.TRANSPARENT to Color.TRANSPARENT
        FrameBackground.MONET -> config.monetStartColor to config.monetEndColor
        FrameBackground.OCEAN -> Color.rgb(33, 147, 176) to Color.rgb(109, 213, 237)
        FrameBackground.SUNSET -> Color.rgb(255, 126, 95) to Color.rgb(254, 180, 123)
        FrameBackground.FOREST -> Color.rgb(17, 153, 142) to Color.rgb(56, 239, 125)
        FrameBackground.SLATE -> Color.rgb(35, 37, 38) to Color.rgb(65, 67, 69)
        FrameBackground.LIGHT -> Color.rgb(244, 245, 248) to Color.rgb(225, 229, 238)
    }

    fun applyBeautifyFrame(
        src: Bitmap,
        config: BeautifyConfig,
        recycleInput: Boolean = false
    ): Bitmap {
        if (config.background == FrameBackground.NONE) return src
        val (outW, outH) = CaptureGeometryMath.computeBeautifyCanvasSize(src.width, src.height, config.paddingFrac)
        val padX = ((outW - src.width) * 0.5f)
        val padY = ((outH - src.height) * 0.5f)
        if (padX <= 0f || padY <= 0f) return src

        val out = try {
            Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            System.gc()
            return src
        }
        val canvas = Canvas(out)
        val (startCol, endCol) = frameGradientColors(config)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, outW.toFloat(), outH.toFloat(),
                startCol, endCol, Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, outW.toFloat(), outH.toFloat(), bgPaint)

        val cornerR = max(12f, min(src.width, src.height) * config.cornerRadiusFrac)
        val dst = RectF(padX, padY, padX + src.width, padY + src.height)
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(46, 0, 0, 0)
            style = Paint.Style.FILL
        }
        val shadowOffset = max(6f, padX * 0.16f)
        canvas.drawRoundRect(
            RectF(dst.left, dst.top + shadowOffset, dst.right, dst.bottom + shadowOffset),
            cornerR,
            cornerR,
            shadowPaint
        )

        val clipPath = Path().apply { addRoundRect(dst, cornerR, cornerR, Path.Direction.CW) }
        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawBitmap(src, null, dst, Paint(Paint.FILTER_BITMAP_FLAG))
        canvas.restore()

        if (recycleInput && !src.isRecycled) src.recycle()
        return out
    }
}
