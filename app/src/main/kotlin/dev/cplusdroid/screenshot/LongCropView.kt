package dev.cplusdroid.screenshot

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import androidx.core.view.ViewCompat
import com.google.android.material.color.MaterialColors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Tiled long-image preview, 4-edge/4-corner crop, privacy mosaic/annotation, and
 * pinch/double-tap zoom view.
 *
 * Renders the bitmap in <= 1800px vertical tiles so arbitrarily tall screenshots stay
 * within OpenGL texture limits, keeps left/right side crop handles centered in the
 * visible viewport, and previews mosaic redactions in real time.
 */
class LongCropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private data class Tile(val bitmap: Bitmap, val srcTop: Int, val srcHeight: Int)

    private enum class DragHandle {
        NONE, PAN,
        LEFT, TOP, RIGHT, BOTTOM,
        TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT
    }

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val tiles = ArrayList<Tile>()
    private var mosaicBase: Bitmap? = null
    private val mosaicSamples = HashMap<Int, Bitmap>()
    private val mosaicShaders = HashMap<Int, BitmapShader>()

    private var sourceWidth = 0
    private var sourceHeight = 0
    private var previewScale = 1f

    private var cropLeftFrac = 0f
    private var cropTopFrac = 0f
    private var cropRightFrac = 1f
    private var cropBottomFrac = 1f
    private var minCropFracW = 0.1f
    private var minCropFracH = 0.05f

    private var activeHandle = DragHandle.NONE
    private var dragStartContentX = 0f
    private var dragStartContentY = 0f
    private var dragStartScreenX = 0f
    private var dragStartScreenY = 0f
    private var startLeftFrac = 0f
    private var startTopFrac = 0f
    private var startRightFrac = 1f
    private var startBottomFrac = 1f
    private var startPanX = 0f
    private var startPanY = 0f

    private var zoomScale = 1f
    private var panX = 0f
    private var panY = 0f

    private var currentTool = ImageEditor.EditorTool.CROP
    private var mosaicMode = ImageEditor.MosaicMode.BRUSH
    private var activeMosaicIntensity = ImageEditor.DEFAULT_MOSAIC_INTENSITY
    private var activeMosaicBrushWidthFrac = ImageEditor.mosaicBrushLevelToFrac(ImageEditor.DEFAULT_MOSAIC_BRUSH_LEVEL)
    private var activeColor = Color.rgb(229, 57, 53)
    private var activeStrokeWidthFrac = ImageEditor.widthLevelToFrac(ImageEditor.DEFAULT_WIDTH_LEVEL)
    private val editOps = ArrayList<ImageEditor.EditOp>()
    private val redoOps = ArrayList<ImageEditor.EditOp>()
    private var beautifyConfig = ImageEditor.BeautifyConfig()
    private val splitCutFractions = ArrayList<Float>()
    private var activeSplitIndex = -1
    private var movingOpIndex = -1
    private var movingOpDragged = false
    private var movingOpOrigX = 0f
    private var movingOpOrigY = 0f
    private var draftRect: RectF? = null
    private var draftStroke: ArrayList<PointF>? = null
    private var draftStart: PointF? = null
    private var draftEnd: PointF? = null

    var onCropChanged: ((Rect) -> Unit)? = null
    var onEditsChanged: (() -> Unit)? = null
    var onTextPlacementRequested: ((PointF) -> Unit)? = null
    var onEditTextRequested: ((Int, ImageEditor.EditOp.TextNote) -> Unit)? = null
    var onSplitLinesChanged: ((Int) -> Unit)? = null

    private val colorPrimary = MaterialColors.getColor(
        context, com.google.android.material.R.attr.colorPrimary, Color.rgb(27, 110, 243)
    )
    private val colorOnPrimary = MaterialColors.getColor(
        context, com.google.android.material.R.attr.colorOnPrimary, Color.WHITE
    )
    private val colorOutline = MaterialColors.getColor(
        context, com.google.android.material.R.attr.colorOutlineVariant, Color.argb(90, 128, 128, 128)
    )
    private val cropHandleTop = context.getString(R.string.crop_handle_top)
    private val cropHandleBottom = context.getString(R.string.crop_handle_bottom)

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val mosaicPreviewPaint = Paint().apply { isFilterBitmap = false }
    private val scrimPaint = Paint().apply {
        color = Color.argb(150, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorOutline
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorPrimary
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorPrimary
        style = Paint.Style.STROKE
        strokeWidth = 4.5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val pillFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorPrimary
        style = Paint.Style.FILL
    }
    private val sideGripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorOnPrimary
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorOnPrimary
        textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics
        )
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val annoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val mosaicStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isFilterBitmap = false
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val mosaicDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isFilterBitmap = false
        style = Paint.Style.FILL
    }
    private val mosaicShaderMatrix = Matrix()
    private val draftMosaicPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val clipRect = Rect()
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val pillRect = RectF()
    private val tempRectF = RectF()
    private val annoTextPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val annoPath = Path()
    private val leftExclRect = Rect()
    private val rightExclRect = Rect()
    private val exclusionRects = listOf(leftExclRect, rightExclRect)

    private var scalePrevFocusX = 0f
    private var scalePrevFocusY = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                scalePrevFocusX = detector.focusX
                scalePrevFocusY = detector.focusY
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val prev = zoomScale
                val next = (zoomScale * detector.scaleFactor).coerceIn(1f, MAX_ZOOM)
                val ratio = next / prev
                val dfx = detector.focusX - scalePrevFocusX
                val dfy = detector.focusY - scalePrevFocusY
                scalePrevFocusX = detector.focusX
                scalePrevFocusY = detector.focusY
                panX = detector.focusX - (detector.focusX - panX) * ratio + dfx
                panY = detector.focusY - (detector.focusY - panY) * ratio + dfy
                zoomScale = next
                clampPan()
                invalidate()
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (zoomScale > 1.05f) {
                    zoomScale = 1f
                    panX = 0f
                    panY = 0f
                } else {
                    val target = 2.2f
                    val ratio = target / zoomScale
                    panX = e.x - (e.x - panX) * ratio
                    panY = e.y - (e.y - panY) * ratio
                    zoomScale = target
                    clampPan()
                }
                invalidate()
                return true
            }
        }
    )

    fun setBitmap(
        bitmap: Bitmap,
        cropLeft: Float = 0f,
        cropTop: Float = 0f,
        cropRight: Float = 1f,
        cropBottom: Float = 1f,
        initialOps: List<ImageEditor.EditOp> = emptyList()
    ) {
        releaseTiles()
        sourceWidth = bitmap.width
        sourceHeight = bitmap.height
        minCropFracW = (MIN_CROP_W_PX.toFloat() / sourceWidth).coerceIn(0.05f, 0.5f)
        minCropFracH = (MIN_CROP_H_PX.toFloat() / sourceHeight).coerceIn(0.01f, 0.5f)
        cropLeftFrac = cropLeft.coerceIn(0f, 1f - minCropFracW)
        cropTopFrac = cropTop.coerceIn(0f, 1f - minCropFracH)
        cropRightFrac = cropRight.coerceIn(cropLeftFrac + minCropFracW, 1f)
        cropBottomFrac = cropBottom.coerceIn(cropTopFrac + minCropFracH, 1f)
        zoomScale = 1f
        panX = 0f
        panY = 0f
        editOps.clear()
        editOps.addAll(initialOps)
        redoOps.clear()
        draftRect = null
        draftStroke = null
        draftStart = null
        draftEnd = null

        val previewW = min(bitmap.width, MAX_PREVIEW_WIDTH)
        previewScale = previewW.toFloat() / bitmap.width

        var y = 0
        while (y < bitmap.height) {
            val sliceH = min(MAX_TILE_SOURCE_HEIGHT, bitmap.height - y)
            val destH = max(1, (sliceH * previewScale).roundToInt())
            val rawSlice = Bitmap.createBitmap(bitmap, 0, y, bitmap.width, sliceH)
            val tileBmp = if (previewW != bitmap.width) {
                Bitmap.createScaledBitmap(rawSlice, previewW, destH, true).also {
                    if (it !== rawSlice) rawSlice.recycle()
                }
            } else {
                rawSlice
            }
            tiles.add(Tile(tileBmp, y, sliceH))
            y += sliceH
        }

        buildMosaicSample(bitmap)
        requestLayout()
        invalidate()
        notifyCropChanged()
        onEditsChanged?.invoke()
    }

    private fun buildMosaicSample(bitmap: Bitmap) {
        val stepW = min(bitmap.width, 360)
        val stepH = min(2400, max(1, (bitmap.height.toLong() * stepW / bitmap.width).toInt()))
        mosaicBase = Bitmap.createScaledBitmap(bitmap, stepW, stepH, true)
    }

    private fun getOrBuildMosaicSample(intensity: Int): Bitmap? {
        val clamped = intensity.coerceIn(ImageEditor.MIN_MOSAIC_INTENSITY, ImageEditor.MAX_MOSAIC_INTENSITY)
        val cached = mosaicSamples[clamped]
        if (cached != null && !cached.isRecycled) return cached
        val base = mosaicBase ?: return null
        if (base.isRecycled) return null
        val block = ImageEditor.mosaicBlockPx(sourceWidth, clamped)
        val sampleW = (sourceWidth.toFloat() / block).roundToInt().coerceIn(8, 360)
        val sampleH = (sourceHeight.toFloat() / block).roundToInt().coerceIn(8, 2400)
        return Bitmap.createScaledBitmap(base, sampleW, sampleH, true).also {
            mosaicSamples[clamped] = it
        }
    }

    fun setTool(tool: ImageEditor.EditorTool) {
        currentTool = tool
        draftRect = null
        draftStroke = null
        draftStart = null
        draftEnd = null
        invalidate()
    }

    fun setBeautifyConfig(config: ImageEditor.BeautifyConfig) {
        beautifyConfig = config
        invalidate()
    }

    fun enterSplitLineMode(cuts: List<Float>) {
        splitCutFractions.clear()
        splitCutFractions.addAll(cuts.sorted())
        activeSplitIndex = -1
        currentTool = ImageEditor.EditorTool.SPLIT_LINES
        invalidate()
        onSplitLinesChanged?.invoke(splitCutFractions.size + 1)
    }

    fun addSplitLine() {
        val points = listOf(0f) + splitCutFractions + listOf(1f)
        var bestIdx = 0
        var maxGap = 0f
        for (i in 0 until points.lastIndex) {
            val gap = points[i + 1] - points[i]
            if (gap > maxGap) {
                maxGap = gap
                bestIdx = i
            }
        }
        if (maxGap >= 0.14f) {
            val newCut = (points[bestIdx] + points[bestIdx + 1]) * 0.5f
            splitCutFractions.add(newCut)
            splitCutFractions.sort()
            invalidate()
            onSplitLinesChanged?.invoke(splitCutFractions.size + 1)
        }
    }

    fun removeLastSplitLine() {
        if (splitCutFractions.isEmpty()) return
        splitCutFractions.removeAt(splitCutFractions.lastIndex)
        invalidate()
        onSplitLinesChanged?.invoke(splitCutFractions.size + 1)
    }

    fun getSplitCutFractions(): List<Float> = splitCutFractions.toList()

    fun exitSplitLineMode() {
        splitCutFractions.clear()
        activeSplitIndex = -1
        if (currentTool == ImageEditor.EditorTool.SPLIT_LINES) {
            currentTool = ImageEditor.EditorTool.CROP
        }
        invalidate()
    }

    fun setMosaicMode(mode: ImageEditor.MosaicMode) {
        mosaicMode = mode
        draftRect = null
        draftStroke = null
        invalidate()
    }

    fun setMosaicIntensity(intensity: Int) {
        activeMosaicIntensity = intensity.coerceIn(ImageEditor.MIN_MOSAIC_INTENSITY, ImageEditor.MAX_MOSAIC_INTENSITY)
    }

    fun setMosaicBrushWidthFrac(frac: Float) {
        activeMosaicBrushWidthFrac = frac.coerceIn(ImageEditor.MIN_MOSAIC_BRUSH_FRAC, ImageEditor.MAX_MOSAIC_BRUSH_FRAC)
    }

    fun setActiveColor(color: Int) {
        activeColor = color
    }

    fun setActiveStrokeWidthFrac(frac: Float) {
        activeStrokeWidthFrac = frac.coerceIn(ImageEditor.MIN_STROKE_FRAC, ImageEditor.MAX_STROKE_FRAC)
    }

    fun addTextNote(anchor: PointF, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        commitEditOp(ImageEditor.EditOp.TextNote(anchor, clean, activeColor, activeStrokeWidthFrac))
    }

    fun updateTextNote(index: Int, newText: String) {
        if (index !in editOps.indices) return
        val op = editOps[index] as? ImageEditor.EditOp.TextNote ?: return
        val clean = newText.trim()
        redoOps.clear()
        if (clean.isEmpty()) {
            editOps.removeAt(index)
        } else {
            editOps[index] = op.copy(text = clean)
        }
        invalidate()
        onEditsChanged?.invoke()
    }

    private fun commitEditOp(op: ImageEditor.EditOp) {
        redoOps.clear()
        editOps.add(op)
        invalidate()
        onEditsChanged?.invoke()
    }

    fun undoLastOp() {
        if (editOps.isNotEmpty()) {
            redoOps.add(editOps.removeAt(editOps.lastIndex))
            invalidate()
            onEditsChanged?.invoke()
        }
    }

    fun redoLastOp() {
        if (redoOps.isNotEmpty()) {
            editOps.add(redoOps.removeAt(redoOps.lastIndex))
            invalidate()
            onEditsChanged?.invoke()
        }
    }

    fun canRedo(): Boolean = redoOps.isNotEmpty()

    fun hasEdits(): Boolean = editOps.isNotEmpty()

    fun getEditOps(): List<ImageEditor.EditOp> = editOps.toList()

    fun getCropFractions(): FloatArray =
        floatArrayOf(cropLeftFrac, cropTopFrac, cropRightFrac, cropBottomFrac)

    fun resetCrop() {
        cropLeftFrac = 0f
        cropTopFrac = 0f
        cropRightFrac = 1f
        cropBottomFrac = 1f
        zoomScale = 1f
        panX = 0f
        panY = 0f
        invalidate()
        notifyCropChanged()
    }

    fun isCropped(): Boolean {
        val r = cropRectPx()
        return r.left > 0 || r.top > 0 || r.right < sourceWidth || r.bottom < sourceHeight
    }

    fun cropRectPx(): Rect {
        if (sourceWidth <= 0 || sourceHeight <= 0) return Rect(0, 0, 1, 1)
        val left = (cropLeftFrac * sourceWidth).roundToInt().coerceIn(0, max(0, sourceWidth - 1))
        val top = (cropTopFrac * sourceHeight).roundToInt().coerceIn(0, max(0, sourceHeight - 1))
        val right = (cropRightFrac * sourceWidth).roundToInt().coerceIn(left + 1, sourceWidth)
        val bottom = (cropBottomFrac * sourceHeight).roundToInt().coerceIn(top + 1, sourceHeight)
        return Rect(left, top, right, bottom)
    }

    fun releaseTiles() {
        for (t in tiles) {
            if (!t.bitmap.isRecycled) t.bitmap.recycle()
        }
        tiles.clear()
        for (bmp in mosaicSamples.values) {
            if (!bmp.isRecycled) bmp.recycle()
        }
        mosaicSamples.clear()
        mosaicShaders.clear()
        mosaicBase?.let { if (!it.isRecycled) it.recycle() }
        mosaicBase = null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
        val h = if (sourceWidth > 0 && sourceHeight > 0) {
            (w.toLong() * sourceHeight / sourceWidth).toInt().coerceAtLeast(1)
        } else {
            1
        }
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || sourceHeight <= 0) return

        canvas.save()
        if (zoomScale > 1f) {
            canvas.translate(panX, panY)
            canvas.scale(zoomScale, zoomScale)
        }

        canvas.getClipBounds(clipRect)
        val scaleY = h / sourceHeight.toFloat()

        for (tile in tiles) {
            val dstTop = tile.srcTop * scaleY
            val dstBottom = (tile.srcTop + tile.srcHeight) * scaleY
            if (dstBottom < clipRect.top || dstTop > clipRect.bottom) continue
            srcRect.set(0, 0, tile.bitmap.width, tile.bitmap.height)
            dstRect.set(0f, dstTop, w, dstBottom)
            canvas.drawBitmap(tile.bitmap, srcRect, dstRect, bmpPaint)
        }

        // Render committed annotations & mosaic
        for (op in editOps) {
            drawEditOp(canvas, op, w, h)
        }
        // Render in-progress draft
        draftRect?.let { r ->
            when (currentTool) {
                ImageEditor.EditorTool.MOSAIC -> {
                    drawMosaicNormalized(canvas, r, activeMosaicIntensity, w, h)
                    canvas.drawRect(r.left * w, r.top * h, r.right * w, r.bottom * h, draftMosaicPaint)
                }
                ImageEditor.EditorTool.RECT -> {
                    drawEditOp(
                        canvas,
                        ImageEditor.EditOp.HighlightRect(r, activeColor, activeStrokeWidthFrac),
                        w,
                        h
                    )
                }
                ImageEditor.EditorTool.OVAL -> {
                    drawEditOp(
                        canvas,
                        ImageEditor.EditOp.OvalRect(r, activeColor, activeStrokeWidthFrac),
                        w,
                        h
                    )
                }
                ImageEditor.EditorTool.SPOTLIGHT -> {
                    drawEditOp(canvas, ImageEditor.EditOp.SpotlightRect(r), w, h)
                }
                else -> Unit
            }
        }
        val ds = draftStart
        val de = draftEnd
        if (ds != null && de != null) {
            when (currentTool) {
                ImageEditor.EditorTool.LINE -> drawEditOp(
                    canvas,
                    ImageEditor.EditOp.LineStroke(ds, de, activeColor, activeStrokeWidthFrac),
                    w,
                    h
                )
                ImageEditor.EditorTool.ARROW -> drawEditOp(
                    canvas,
                    ImageEditor.EditOp.ArrowStroke(ds, de, activeColor, activeStrokeWidthFrac),
                    w,
                    h
                )
                else -> Unit
            }
        }
        draftStroke?.let { pts ->
            if (pts.isNotEmpty()) {
                when (currentTool) {
                    ImageEditor.EditorTool.MOSAIC -> if (mosaicMode == ImageEditor.MosaicMode.BRUSH) {
                        drawEditOp(
                            canvas,
                            ImageEditor.EditOp.MosaicStroke(
                                pts, activeMosaicBrushWidthFrac, activeMosaicIntensity
                            ),
                            w,
                            h
                        )
                    }
                    ImageEditor.EditorTool.PEN -> {
                        drawEditOp(
                            canvas,
                            ImageEditor.EditOp.PenStroke(pts, activeColor, activeStrokeWidthFrac),
                            w,
                            h
                        )
                    }
                    else -> Unit
                }
            }
        }

        canvas.drawRect(0.5f, 0.5f, w - 0.5f, h - 0.5f, borderPaint)

        val leftX = cropLeftFrac * w
        val topY = cropTopFrac * h
        val rightX = cropRightFrac * w
        val bottomY = cropBottomFrac * h

        if (beautifyConfig.background != ImageEditor.FrameBackground.NONE) {
            val (frameStart, _) = ImageEditor.frameGradientColors(beautifyConfig)
            val prevCol = annoPaint.color
            val prevW = annoPaint.strokeWidth
            annoPaint.color = frameStart
            annoPaint.strokeWidth = 7f * density / zoomScale
            tempRectF.set(leftX, topY, rightX, bottomY)
            canvas.drawRoundRect(
                tempRectF,
                12f * density,
                12f * density,
                annoPaint
            )
            annoPaint.color = prevCol
            annoPaint.strokeWidth = prevW
        }

        if (currentTool == ImageEditor.EditorTool.SPLIT_LINES) {
            drawSplitCutLines(canvas, w, h)
        } else {
            // Four non-overlapping scrim rectangles
            if (topY > 0f) canvas.drawRect(0f, 0f, w, topY, scrimPaint)
            if (bottomY < h) canvas.drawRect(0f, bottomY, w, h, scrimPaint)
            if (leftX > 0f) canvas.drawRect(0f, topY, leftX, bottomY, scrimPaint)
            if (rightX < w) canvas.drawRect(rightX, topY, w, bottomY, scrimPaint)

            // Outer crop frame & bold corners
            canvas.drawRect(leftX, topY, rightX, bottomY, linePaint)
            CropOverlayRenderer.drawCornerBrackets(canvas, leftX, topY, rightX, bottomY, density, cornerPaint)

            // Top & Bottom pill handles centered horizontally within crop box
            val midX = (leftX + rightX) / 2f
            val cropSpanPx = (cropRightFrac - cropLeftFrac) * w
            CropOverlayRenderer.drawHorizontalPill(
                canvas, midX, topY, true, cropHandleTop, h, cropSpanPx,
                density, zoomScale, pillRect, pillFillPaint, pillTextPaint
            )
            CropOverlayRenderer.drawHorizontalPill(
                canvas, midX, bottomY, false, cropHandleBottom, h, cropSpanPx,
                density, zoomScale, pillRect, pillFillPaint, pillTextPaint
            )

            // Viewport-following Left & Right side crop capsule handles
            val boxH = bottomY - topY
            val margin = min(44f * density, boxH * 0.3f)
            val sideY = if (boxH > margin * 2f) {
                clipRect.centerY().toFloat().coerceIn(topY + margin, bottomY - margin)
            } else {
                (topY + bottomY) / 2f
            }
            CropOverlayRenderer.drawSideHandle(canvas, leftX, sideY, w, h, density, zoomScale, pillRect, pillFillPaint, sideGripPaint)
            CropOverlayRenderer.drawSideHandle(canvas, rightX, sideY, w, h, density, zoomScale, pillRect, pillFillPaint, sideGripPaint)
            updateGestureExclusion(leftX, rightX, sideY)
        }

        canvas.restore()
    }

    private fun drawSplitCutLines(canvas: Canvas, w: Float, h: Float) {
        CropOverlayRenderer.drawSplitCutLines(
            canvas = canvas,
            viewW = w,
            viewH = h,
            splitCutFractions = splitCutFractions,
            cropSpanPx = (cropRightFrac - cropLeftFrac) * w,
            density = density,
            zoomScale = zoomScale,
            lineColor = colorPrimary,
            annoPaint = annoPaint,
            pillRect = pillRect,
            pillFillPaint = pillFillPaint,
            pillTextPaint = pillTextPaint
        )
    }

    private fun updateGestureExclusion(leftX: Float, rightX: Float, sideY: Float) {
        val exclHalfW = (28f * density).roundToInt()
        val exclHalfH = (64f * density).roundToInt()
        val vLeftX = (leftX * zoomScale + panX).roundToInt().coerceIn(0, width)
        val vRightX = (rightX * zoomScale + panX).roundToInt().coerceIn(0, width)
        val vSideY = (sideY * zoomScale + panY).roundToInt().coerceIn(0, height)
        val nxL = max(0, vLeftX - exclHalfW)
        val nyT = max(0, vSideY - exclHalfH)
        val nxR = min(width, vLeftX + exclHalfW)
        val nyB = min(height, vSideY + exclHalfH)
        val rxL = max(0, vRightX - exclHalfW)
        val rxR = min(width, vRightX + exclHalfW)
        if (leftExclRect.left == nxL && leftExclRect.top == nyT &&
            leftExclRect.right == nxR && leftExclRect.bottom == nyB &&
            rightExclRect.left == rxL && rightExclRect.right == rxR
        ) {
            return
        }
        leftExclRect.set(nxL, nyT, nxR, nyB)
        rightExclRect.set(rxL, nyT, rxR, nyB)
        post {
            if (isAttachedToWindow) {
                ViewCompat.setSystemGestureExclusionRects(this, exclusionRects)
            }
        }
    }

    private fun drawEditOp(canvas: Canvas, op: ImageEditor.EditOp, w: Float, h: Float) {
        when (op) {
            is ImageEditor.EditOp.MosaicRect -> drawMosaicNormalized(canvas, op.rect, op.intensity, w, h)
            is ImageEditor.EditOp.MosaicStroke -> drawMosaicStroke(
                canvas, op.points, op.brushWidthFrac, op.intensity, w, h
            )
            is ImageEditor.EditOp.HighlightRect -> {
                annoPaint.color = op.color
                annoPaint.strokeWidth = max(1.5f * density, op.strokeWidthFrac * w)
                tempRectF.set(op.rect.left * w, op.rect.top * h, op.rect.right * w, op.rect.bottom * h)
                val rad = min(tempRectF.width(), tempRectF.height()) * 0.08f
                canvas.drawRoundRect(tempRectF, rad, rad, annoPaint)
            }
            is ImageEditor.EditOp.OvalRect -> {
                annoPaint.color = op.color
                annoPaint.strokeWidth = max(1.5f * density, op.strokeWidthFrac * w)
                tempRectF.set(op.rect.left * w, op.rect.top * h, op.rect.right * w, op.rect.bottom * h)
                canvas.drawOval(tempRectF, annoPaint)
            }
            is ImageEditor.EditOp.LineStroke -> {
                annoPaint.color = op.color
                annoPaint.strokeWidth = max(1.5f * density, op.strokeWidthFrac * w)
                canvas.drawLine(op.start.x * w, op.start.y * h, op.end.x * w, op.end.y * h, annoPaint)
            }
            is ImageEditor.EditOp.ArrowStroke -> {
                ImageEditor.drawArrow(
                    canvas = canvas,
                    sx = op.start.x * w,
                    sy = op.start.y * h,
                    ex = op.end.x * w,
                    ey = op.end.y * h,
                    strokeW = max(1.5f * density, op.strokeWidthFrac * w),
                    color = op.color,
                    strokePaint = annoPaint,
                    fillPaint = dotPaint,
                    outPath = annoPath
                )
            }
            is ImageEditor.EditOp.PenStroke -> {
                if (op.points.isEmpty()) return
                val strokeW = max(1.5f * density, op.strokeWidthFrac * w)
                if (op.points.size == 1) {
                    dotPaint.color = op.color
                    val p = op.points[0]
                    canvas.drawCircle(p.x * w, p.y * h, strokeW / 2f, dotPaint)
                    return
                }
                annoPaint.color = op.color
                annoPaint.strokeWidth = strokeW
                ImageEditor.buildSmoothPenPath(op.points, w, h, outPath = annoPath)
                canvas.drawPath(annoPath, annoPaint)
            }
            is ImageEditor.EditOp.StepBadge -> {
                ImageEditor.drawStepBadge(
                    canvas = canvas,
                    cx = op.center.x * w,
                    cy = op.center.y * h,
                    radius = max(12f * density, op.sizeFrac * w * 2.1f),
                    number = op.number,
                    color = op.color,
                    fillPaint = dotPaint,
                    textPaint = annoTextPaint
                )
            }
            is ImageEditor.EditOp.TextNote -> {
                ImageEditor.drawTextNote(
                    canvas = canvas,
                    x = op.anchor.x * w,
                    y = op.anchor.y * h,
                    text = op.text,
                    textSize = max(14f * density, op.sizeFrac * w * 3.8f),
                    color = op.color,
                    bgPaint = dotPaint,
                    textPaint = annoTextPaint,
                    outRect = tempRectF
                )
            }
            is ImageEditor.EditOp.SpotlightRect -> {
                tempRectF.set(op.rect.left * w, op.rect.top * h, op.rect.right * w, op.rect.bottom * h)
                ImageEditor.drawSpotlight(canvas, tempRectF, w, h, dotPaint, annoPaint, tempRectF)
            }
        }
    }

    private fun drawMosaicNormalized(
        canvas: Canvas,
        normRect: RectF,
        intensity: Int,
        w: Float,
        h: Float
    ) {
        val sample = getOrBuildMosaicSample(intensity) ?: return
        val sl = (normRect.left * sample.width).roundToInt().coerceIn(0, sample.width - 1)
        val st = (normRect.top * sample.height).roundToInt().coerceIn(0, sample.height - 1)
        val sr = (normRect.right * sample.width).roundToInt().coerceIn(sl + 1, sample.width)
        val sb = (normRect.bottom * sample.height).roundToInt().coerceIn(st + 1, sample.height)
        srcRect.set(sl, st, sr, sb)
        dstRect.set(normRect.left * w, normRect.top * h, normRect.right * w, normRect.bottom * h)
        canvas.drawBitmap(sample, srcRect, dstRect, mosaicPreviewPaint)
    }

    private fun drawMosaicStroke(
        canvas: Canvas,
        points: List<PointF>,
        brushWidthFrac: Float,
        intensity: Int,
        w: Float,
        h: Float
    ) {
        if (points.isEmpty()) return
        val sample = getOrBuildMosaicSample(intensity) ?: return
        val shader = mosaicShaders.getOrPut(intensity) {
            BitmapShader(sample, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    filterMode = BitmapShader.FILTER_MODE_NEAREST
                }
            }
        }
        mosaicShaderMatrix.reset()
        mosaicShaderMatrix.setScale(w / sample.width, h / sample.height)
        shader.setLocalMatrix(mosaicShaderMatrix)
        val brushW = max(8f * density, brushWidthFrac * w)
        if (points.size == 1) {
            mosaicDotPaint.shader = shader
            val p = points[0]
            canvas.drawCircle(p.x * w, p.y * h, brushW / 2f, mosaicDotPaint)
            mosaicDotPaint.shader = null
            return
        }
        mosaicStrokePaint.shader = shader
        mosaicStrokePaint.strokeWidth = brushW
        ImageEditor.buildSmoothPenPath(points, w, h, outPath = annoPath)
        canvas.drawPath(annoPath, mosaicStrokePaint)
        mosaicStrokePaint.shader = null
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return false

        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        if (event.pointerCount >= 2 || scaleDetector.isInProgress) {
            activeHandle = DragHandle.NONE
            activeSplitIndex = -1
            movingOpIndex = -1
            draftRect = null
            draftStroke = null
            draftStart = null
            draftEnd = null
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }

        val cx = ((event.x - panX) / zoomScale).coerceIn(0f, w)
        val cy = ((event.y - panY) / zoomScale).coerceIn(0f, h)
        val nx = (cx / w).coerceIn(0f, 1f)
        val ny = (cy / h).coerceIn(0f, 1f)

        if (currentTool == ImageEditor.EditorTool.SPLIT_LINES) {
            return handleSplitLineTouch(event.actionMasked, cy, h)
        }
        if (currentTool != ImageEditor.EditorTool.CROP) {
            return handleEditorTouch(event.actionMasked, nx, ny)
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activeHandle = hitTestCropHandle(cx, cy, w, h)
                if (activeHandle == DragHandle.NONE) {
                    if (zoomScale > 1.02f) {
                        activeHandle = DragHandle.PAN
                        dragStartScreenX = event.x
                        dragStartScreenY = event.y
                        startPanX = panX
                        startPanY = panY
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                    return false
                }
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                dragStartContentX = cx
                dragStartContentY = cy
                startLeftFrac = cropLeftFrac
                startTopFrac = cropTopFrac
                startRightFrac = cropRightFrac
                startBottomFrac = cropBottomFrac
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                when (activeHandle) {
                    DragHandle.NONE -> return false
                    DragHandle.PAN -> {
                        panX = startPanX + (event.x - dragStartScreenX)
                        panY = startPanY + (event.y - dragStartScreenY)
                        clampPan()
                        invalidate()
                        return true
                    }
                    DragHandle.LEFT -> {
                        cropLeftFrac = (startLeftFrac + (cx - dragStartContentX) / w)
                            .coerceIn(0f, cropRightFrac - minCropFracW)
                    }
                    DragHandle.RIGHT -> {
                        cropRightFrac = (startRightFrac + (cx - dragStartContentX) / w)
                            .coerceIn(cropLeftFrac + minCropFracW, 1f)
                    }
                    DragHandle.TOP -> {
                        cropTopFrac = (startTopFrac + (cy - dragStartContentY) / h)
                            .coerceIn(0f, cropBottomFrac - minCropFracH)
                    }
                    DragHandle.BOTTOM -> {
                        cropBottomFrac = (startBottomFrac + (cy - dragStartContentY) / h)
                            .coerceIn(cropTopFrac + minCropFracH, 1f)
                    }
                    DragHandle.TOP_LEFT -> {
                        cropLeftFrac = (startLeftFrac + (cx - dragStartContentX) / w)
                            .coerceIn(0f, cropRightFrac - minCropFracW)
                        cropTopFrac = (startTopFrac + (cy - dragStartContentY) / h)
                            .coerceIn(0f, cropBottomFrac - minCropFracH)
                    }
                    DragHandle.TOP_RIGHT -> {
                        cropRightFrac = (startRightFrac + (cx - dragStartContentX) / w)
                            .coerceIn(cropLeftFrac + minCropFracW, 1f)
                        cropTopFrac = (startTopFrac + (cy - dragStartContentY) / h)
                            .coerceIn(0f, cropBottomFrac - minCropFracH)
                    }
                    DragHandle.BOTTOM_LEFT -> {
                        cropLeftFrac = (startLeftFrac + (cx - dragStartContentX) / w)
                            .coerceIn(0f, cropRightFrac - minCropFracW)
                        cropBottomFrac = (startBottomFrac + (cy - dragStartContentY) / h)
                            .coerceIn(cropTopFrac + minCropFracH, 1f)
                    }
                    DragHandle.BOTTOM_RIGHT -> {
                        cropRightFrac = (startRightFrac + (cx - dragStartContentX) / w)
                            .coerceIn(cropLeftFrac + minCropFracW, 1f)
                        cropBottomFrac = (startBottomFrac + (cy - dragStartContentY) / h)
                            .coerceIn(cropTopFrac + minCropFracH, 1f)
                    }
                }
                invalidate()
                notifyCropChanged()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (activeHandle != DragHandle.NONE) {
                    activeHandle = DragHandle.NONE
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handleSplitLineTouch(action: Int, cy: Float, h: Float): Boolean {
        val hitTol = (38f * density) / zoomScale
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val bestIdx = EditorGestureMath.hitTestSplitLine(splitCutFractions, cy, h, hitTol)
                if (bestIdx >= 0) {
                    activeSplitIndex = bestIdx
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = activeSplitIndex
                if (idx < 0 || idx >= splitCutFractions.size) return false
                val minGap = 0.06f
                val minFrac = if (idx == 0) minGap else splitCutFractions[idx - 1] + minGap
                val maxFrac = if (idx == splitCutFractions.lastIndex) {
                    1f - minGap
                } else {
                    splitCutFractions[idx + 1] - minGap
                }
                if (minFrac <= maxFrac) {
                    splitCutFractions[idx] = (cy / h).coerceIn(minFrac, maxFrac)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (activeSplitIndex >= 0) {
                    activeSplitIndex = -1
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return true
                }
            }
        }
        return false
    }

    private fun handleEditorTouch(action: Int, nx: Float, ny: Float): Boolean {
        val usingMosaicBrush = currentTool == ImageEditor.EditorTool.MOSAIC &&
            mosaicMode == ImageEditor.MosaicMode.BRUSH
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragStartContentX = nx
                dragStartContentY = ny
                when {
                    currentTool == ImageEditor.EditorTool.TEXT ||
                        currentTool == ImageEditor.EditorTool.STEP -> {
                        val hitRadius = (28f * density) / zoomScale
                        val targets = editOps.mapIndexedNotNull { idx, op ->
                            when (op) {
                                is ImageEditor.EditOp.TextNote ->
                                    EditorGestureMath.MovableTarget(idx, op.anchor.x, op.anchor.y, true, op.text.length)
                                is ImageEditor.EditOp.StepBadge ->
                                    EditorGestureMath.MovableTarget(idx, op.center.x, op.center.y, false, 0)
                                else -> null
                            }
                        }
                        val hitIdx = EditorGestureMath.hitTestMovableTarget(
                            targets, nx, ny, width.toFloat(), height.toFloat(), hitRadius
                        )
                        movingOpIndex = hitIdx
                        movingOpDragged = false
                        movingOpOrigX = nx
                        movingOpOrigY = ny
                        if (hitIdx >= 0) {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                    }
                    usingMosaicBrush || currentTool == ImageEditor.EditorTool.PEN -> {
                        draftStroke = arrayListOf(PointF(nx, ny))
                    }
                    currentTool == ImageEditor.EditorTool.LINE ||
                        currentTool == ImageEditor.EditorTool.ARROW -> {
                        draftStart = PointF(nx, ny)
                        draftEnd = PointF(nx, ny)
                    }
                    currentTool == ImageEditor.EditorTool.MOSAIC ||
                        currentTool == ImageEditor.EditorTool.RECT ||
                        currentTool == ImageEditor.EditorTool.OVAL ||
                        currentTool == ImageEditor.EditorTool.SPOTLIGHT -> {
                        draftRect = RectF(nx, ny, nx, ny)
                    }
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                when {
                    movingOpIndex in editOps.indices &&
                        (currentTool == ImageEditor.EditorTool.TEXT ||
                            currentTool == ImageEditor.EditorTool.STEP) -> {
                        val dxPx = (nx - movingOpOrigX) * width.toFloat() * zoomScale
                        val dyPx = (ny - movingOpOrigY) * height.toFloat() * zoomScale
                        if (movingOpDragged || kotlin.math.hypot(dxPx, dyPx) >= touchSlop * 0.5f) {
                            movingOpDragged = true
                            val clampedPt = PointF(nx.coerceIn(0.02f, 0.98f), ny.coerceIn(0.02f, 0.98f))
                            when (val op = editOps[movingOpIndex]) {
                                is ImageEditor.EditOp.TextNote ->
                                    editOps[movingOpIndex] = op.copy(anchor = clampedPt)
                                is ImageEditor.EditOp.StepBadge ->
                                    editOps[movingOpIndex] = op.copy(center = clampedPt)
                                else -> Unit
                            }
                        }
                    }
                    usingMosaicBrush || currentTool == ImageEditor.EditorTool.PEN -> {
                        val pts = draftStroke
                        if (pts != null) {
                            val last = pts.lastOrNull()
                            val viewW = width.toFloat().coerceAtLeast(1f)
                            val viewH = height.toFloat().coerceAtLeast(1f)
                            val dx = if (last != null) (nx - last.x) * viewW else Float.MAX_VALUE
                            val dy = if (last != null) (ny - last.y) * viewH else Float.MAX_VALUE
                            val minStep = 2.5f * density
                            if (last == null || dx * dx + dy * dy >= minStep * minStep) {
                                pts.add(PointF(nx, ny))
                            }
                        }
                    }
                    currentTool == ImageEditor.EditorTool.LINE ||
                        currentTool == ImageEditor.EditorTool.ARROW -> {
                        draftEnd = PointF(nx, ny)
                    }
                    currentTool == ImageEditor.EditorTool.MOSAIC ||
                        currentTool == ImageEditor.EditorTool.RECT ||
                        currentTool == ImageEditor.EditorTool.OVAL ||
                        currentTool == ImageEditor.EditorTool.SPOTLIGHT -> {
                        draftRect = RectF(
                            min(dragStartContentX, nx),
                            min(dragStartContentY, ny),
                            max(dragStartContentX, nx),
                            max(dragStartContentY, ny)
                        )
                    }
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                val w = width.toFloat()
                val h = height.toFloat()
                when (currentTool) {
                    ImageEditor.EditorTool.MOSAIC -> {
                        if (mosaicMode == ImageEditor.MosaicMode.BRUSH) {
                            val pts = draftStroke
                            draftStroke = null
                            if (pts != null && pts.isNotEmpty()) {
                                commitEditOp(
                                    ImageEditor.EditOp.MosaicStroke(
                                        pts, activeMosaicBrushWidthFrac, activeMosaicIntensity
                                    )
                                )
                            }
                        } else {
                            val r = draftRect
                            draftRect = null
                            if (r != null && (r.width() * w >= touchSlop || r.height() * h >= touchSlop)) {
                                commitEditOp(ImageEditor.EditOp.MosaicRect(r, activeMosaicIntensity))
                            }
                        }
                    }
                    ImageEditor.EditorTool.RECT -> {
                        val r = draftRect
                        draftRect = null
                        if (r != null && (r.width() * w >= touchSlop || r.height() * h >= touchSlop)) {
                            commitEditOp(ImageEditor.EditOp.HighlightRect(r, activeColor, activeStrokeWidthFrac))
                        }
                    }
                    ImageEditor.EditorTool.OVAL -> {
                        val r = draftRect
                        draftRect = null
                        if (r != null && (r.width() * w >= touchSlop || r.height() * h >= touchSlop)) {
                            commitEditOp(ImageEditor.EditOp.OvalRect(r, activeColor, activeStrokeWidthFrac))
                        }
                    }
                    ImageEditor.EditorTool.SPOTLIGHT -> {
                        val r = draftRect
                        draftRect = null
                        if (r != null && (r.width() * w >= touchSlop || r.height() * h >= touchSlop)) {
                            commitEditOp(ImageEditor.EditOp.SpotlightRect(r))
                        }
                    }
                    ImageEditor.EditorTool.LINE -> {
                        val s = draftStart
                        val e = draftEnd
                        draftStart = null
                        draftEnd = null
                        if (s != null && e != null &&
                            kotlin.math.hypot((e.x - s.x) * w, (e.y - s.y) * h) >= touchSlop
                        ) {
                            commitEditOp(ImageEditor.EditOp.LineStroke(s, e, activeColor, activeStrokeWidthFrac))
                        }
                    }
                    ImageEditor.EditorTool.ARROW -> {
                        val s = draftStart
                        val e = draftEnd
                        draftStart = null
                        draftEnd = null
                        if (s != null && e != null &&
                            kotlin.math.hypot((e.x - s.x) * w, (e.y - s.y) * h) >= touchSlop
                        ) {
                            commitEditOp(ImageEditor.EditOp.ArrowStroke(s, e, activeColor, activeStrokeWidthFrac))
                        }
                    }
                    ImageEditor.EditorTool.PEN -> {
                        val pts = draftStroke
                        draftStroke = null
                        if (pts != null && pts.isNotEmpty()) {
                            commitEditOp(ImageEditor.EditOp.PenStroke(pts, activeColor, activeStrokeWidthFrac))
                        }
                    }
                    ImageEditor.EditorTool.STEP -> {
                        val hitIdx = movingOpIndex
                        val moved = movingOpDragged
                        movingOpIndex = -1
                        movingOpDragged = false
                        if (hitIdx in editOps.indices) {
                            if (moved) {
                                redoOps.clear()
                                onEditsChanged?.invoke()
                            }
                        } else {
                            val nextNum = (editOps.filterIsInstance<ImageEditor.EditOp.StepBadge>()
                                .maxOfOrNull { it.number } ?: 0) + 1
                            commitEditOp(
                                ImageEditor.EditOp.StepBadge(PointF(nx, ny), nextNum, activeColor, activeStrokeWidthFrac)
                            )
                        }
                    }
                    ImageEditor.EditorTool.TEXT -> {
                        val hitIdx = movingOpIndex
                        val moved = movingOpDragged
                        movingOpIndex = -1
                        movingOpDragged = false
                        if (hitIdx in editOps.indices) {
                            if (moved) {
                                redoOps.clear()
                                onEditsChanged?.invoke()
                            } else {
                                val note = editOps[hitIdx] as? ImageEditor.EditOp.TextNote
                                if (note != null) {
                                    onEditTextRequested?.invoke(hitIdx, note)
                                } else {
                                    onTextPlacementRequested?.invoke(PointF(nx, ny))
                                }
                            }
                        } else {
                            onTextPlacementRequested?.invoke(PointF(nx, ny))
                        }
                    }
                    else -> Unit
                }
                invalidate()
                return true
            }
        }
        return false
    }

    private fun hitTestCropHandle(cx: Float, cy: Float, w: Float, h: Float): DragHandle {
        val leftX = cropLeftFrac * w
        val topY = cropTopFrac * h
        val rightX = cropRightFrac * w
        val bottomY = cropBottomFrac * h
        val rEdge = (36f * density) / zoomScale
        val rTB = (46f * density) / zoomScale

        val pillTopY = topY + 20f * density / zoomScale
        val pillBotY = bottomY - 20f * density / zoomScale
        val nearTop = min(abs(cy - topY), abs(cy - pillTopY)) <= rTB &&
            cx in (leftX - rEdge)..(rightX + rEdge)
        val nearBottom = min(abs(cy - bottomY), abs(cy - pillBotY)) <= rTB &&
            cx in (leftX - rEdge)..(rightX + rEdge)
        val nearLeft = abs(cx - leftX) <= rEdge && cy in (topY - rEdge)..(bottomY + rEdge)
        val nearRight = abs(cx - rightX) <= rEdge && cy in (topY - rEdge)..(bottomY + rEdge)

        return when {
            nearLeft && nearTop && abs(cx - leftX) <= rEdge && abs(cy - topY) <= rEdge -> DragHandle.TOP_LEFT
            nearRight && nearTop && abs(cx - rightX) <= rEdge && abs(cy - topY) <= rEdge -> DragHandle.TOP_RIGHT
            nearLeft && nearBottom && abs(cx - leftX) <= rEdge && abs(cy - bottomY) <= rEdge -> DragHandle.BOTTOM_LEFT
            nearRight && nearBottom && abs(cx - rightX) <= rEdge && abs(cy - bottomY) <= rEdge -> DragHandle.BOTTOM_RIGHT
            nearTop && (!nearBottom || abs(cy - topY) <= abs(cy - bottomY)) -> {
                if (nearLeft && abs(cx - leftX) < abs(cy - topY)) DragHandle.LEFT
                else if (nearRight && abs(cx - rightX) < abs(cy - topY)) DragHandle.RIGHT
                else DragHandle.TOP
            }
            nearBottom -> {
                if (nearLeft && abs(cx - leftX) < abs(cy - bottomY)) DragHandle.LEFT
                else if (nearRight && abs(cx - rightX) < abs(cy - bottomY)) DragHandle.RIGHT
                else DragHandle.BOTTOM
            }
            nearLeft && (!nearRight || abs(cx - leftX) <= abs(cx - rightX)) -> DragHandle.LEFT
            nearRight -> DragHandle.RIGHT
            else -> DragHandle.NONE
        }
    }

    private fun clampPan() {
        panX = EditorGestureMath.clampPan(panX, width.toFloat(), zoomScale)
        panY = EditorGestureMath.clampPan(panY, height.toFloat(), zoomScale)
    }

    private fun notifyCropChanged() {
        if (sourceHeight > 0 && sourceWidth > 0) {
            onCropChanged?.invoke(cropRectPx())
        }
    }

    companion object {
        private const val MAX_TILE_SOURCE_HEIGHT = 1800
        private const val MAX_PREVIEW_WIDTH = 1080
        private const val MIN_CROP_W_PX = 160
        private const val MIN_CROP_H_PX = 160
        private const val MAX_ZOOM = 3.0f
    }
}
