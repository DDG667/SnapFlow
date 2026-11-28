package dev.cplusdroid.screenshot

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import kotlin.math.max
import kotlin.math.min

/**
 * Shared overlay renderer for [LongCropView] crop handles, viewport-following side grips,
 * and visual split-line markers.
 */
object CropOverlayRenderer {

    fun drawCornerBrackets(
        canvas: Canvas,
        leftX: Float,
        topY: Float,
        rightX: Float,
        bottomY: Float,
        density: Float,
        cornerPaint: Paint
    ) {
        val arm = min(20f * density, min(rightX - leftX, bottomY - topY) * 0.32f)
        canvas.drawLine(leftX, topY, leftX + arm, topY, cornerPaint)
        canvas.drawLine(leftX, topY, leftX, topY + arm, cornerPaint)

        canvas.drawLine(rightX, topY, rightX - arm, topY, cornerPaint)
        canvas.drawLine(rightX, topY, rightX, topY + arm, cornerPaint)

        canvas.drawLine(leftX, bottomY, leftX + arm, bottomY, cornerPaint)
        canvas.drawLine(leftX, bottomY, leftX, bottomY - arm, cornerPaint)

        canvas.drawLine(rightX, bottomY, rightX - arm, bottomY, cornerPaint)
        canvas.drawLine(rightX, bottomY, rightX, bottomY - arm, cornerPaint)
    }

    fun drawHorizontalPill(
        canvas: Canvas,
        cx: Float,
        lineY: Float,
        isTop: Boolean,
        label: String,
        viewH: Float,
        cropSpanPx: Float,
        density: Float,
        zoomScale: Float,
        pillRect: RectF,
        pillFillPaint: Paint,
        pillTextPaint: Paint
    ) {
        val invScale = 1f / zoomScale
        val pillW = min(cropSpanPx - 16f * density, 108f * density * invScale)
            .coerceAtLeast(64f * density * invScale)
        val pillH = 26f * density * invScale
        val gap = 6f * density * invScale
        val top = if (isTop) {
            (lineY + gap).coerceAtMost(viewH - pillH)
        } else {
            (lineY - gap - pillH).coerceAtLeast(0f)
        }
        pillRect.set(cx - pillW / 2f, top, cx + pillW / 2f, top + pillH)
        val r = pillH / 2f
        canvas.drawRoundRect(pillRect, r, r, pillFillPaint)

        val prevTextSize = pillTextPaint.textSize
        pillTextPaint.textSize = prevTextSize * invScale
        val fm = pillTextPaint.fontMetrics
        val textY = pillRect.centerY() - (fm.ascent + fm.descent) / 2f
        canvas.drawText(label, cx, textY, pillTextPaint)
        pillTextPaint.textSize = prevTextSize
    }

    fun drawSideHandle(
        canvas: Canvas,
        edgeX: Float,
        cy: Float,
        viewW: Float,
        viewH: Float,
        density: Float,
        zoomScale: Float,
        pillRect: RectF,
        pillFillPaint: Paint,
        sideGripPaint: Paint
    ) {
        val invScale = 1f / zoomScale
        val capW = 16f * density * invScale
        val capH = 44f * density * invScale
        val left = (edgeX - capW / 2f).coerceIn(0f, max(0f, viewW - capW))
        val top = (cy - capH / 2f).coerceIn(0f, max(0f, viewH - capH))
        pillRect.set(left, top, left + capW, top + capH)
        canvas.drawRoundRect(pillRect, capW / 2f, capW / 2f, pillFillPaint)
        val lineX = pillRect.centerX()
        val insetY = capH * 0.28f
        canvas.drawLine(lineX, pillRect.top + insetY, lineX, pillRect.bottom - insetY, sideGripPaint)
    }

    fun drawSplitCutLines(
        canvas: Canvas,
        viewW: Float,
        viewH: Float,
        splitCutFractions: List<Float>,
        cropSpanPx: Float,
        density: Float,
        zoomScale: Float,
        lineColor: Int,
        annoPaint: Paint,
        pillRect: RectF,
        pillFillPaint: Paint,
        pillTextPaint: Paint
    ) {
        val inv = 1f / zoomScale
        for ((index, cutFrac) in splitCutFractions.withIndex()) {
            val y = cutFrac * viewH
            annoPaint.color = lineColor
            annoPaint.strokeWidth = 3f * density * inv
            canvas.drawLine(0f, y, viewW, y, annoPaint)
            drawHorizontalPill(
                canvas = canvas,
                cx = viewW * 0.5f,
                lineY = y - 13f * density * inv,
                isTop = true,
                label = "✂ ${index + 1} / ${index + 2}",
                viewH = viewH,
                cropSpanPx = cropSpanPx,
                density = density,
                zoomScale = zoomScale,
                pillRect = pillRect,
                pillFillPaint = pillFillPaint,
                pillTextPaint = pillTextPaint
            )
        }
    }
}
