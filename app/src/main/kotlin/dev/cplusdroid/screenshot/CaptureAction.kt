package dev.cplusdroid.screenshot

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Capture entry actions exposed via launcher UI, QS tiles, and app shortcuts. */
enum class CaptureAction {
    SCROLL,
    REGION,
    FULL
}

/**
 * Pure-Kotlin geometry utilities for split-screen window cropping, system-bar
 * trimming, balanced multi-page splitting, and aspect-locked region clamping.
 */
object CaptureGeometryMath {

    data class IntRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val isEmpty: Boolean get() = width <= 0 || height <= 0
    }

    /**
     * Resolves an active split-screen/freeform window crop when [windowBounds] is a
     * meaningful subset of the display. Returns `null` when full-screen capture should
     * be used instead.
     */
    fun resolveWindowCrop(screenW: Int, screenH: Int, windowBounds: IntRect?): IntRect? {
        if (windowBounds == null || screenW <= 0 || screenH <= 0) return null
        val clamped = IntRect(
            left = windowBounds.left.coerceIn(0, screenW),
            top = windowBounds.top.coerceIn(0, screenH),
            right = windowBounds.right.coerceIn(0, screenW),
            bottom = windowBounds.bottom.coerceIn(0, screenH)
        )
        if (clamped.isEmpty) return null

        val minW = (screenW * 0.30f).roundToInt()
        val minH = (screenH * 0.30f).roundToInt()
        if (clamped.width < minW || clamped.height < minH) return null

        val area = clamped.width.toLong() * clamped.height.toLong()
        val screenArea = screenW.toLong() * screenH.toLong()
        if (area >= (screenArea * 0.92).toLong()) return null

        return clamped
    }

    /**
     * Computes a vertical trim rectangle excluding [trimTopPx] and [trimBottomPx]
     * while guaranteeing at least [minHeightPx] remains if possible.
     */
    fun computeTrimRect(
        imageW: Int,
        imageH: Int,
        trimTopPx: Int,
        trimBottomPx: Int,
        minHeightPx: Int = 160
    ): IntRect {
        if (imageW <= 0 || imageH <= 0) return IntRect(0, 0, 0, 0)
        val minH = min(imageH, max(1, minHeightPx))
        val safeTop = trimTopPx.coerceIn(0, max(0, imageH - minH))
        val safeBottom = (imageH - trimBottomPx.coerceAtLeast(0))
            .coerceIn(safeTop + minH, imageH)
        return IntRect(0, safeTop, imageW, safeBottom)
    }

    /**
     * Splits [totalHeight] into roughly equal vertical slices sized around [pageHeight],
     * avoiding a tiny orphan trailing page when slightly taller than 1 screen.
     */
    fun computePageSlices(totalHeight: Int, pageHeight: Int): List<IntRange> {
        if (totalHeight <= 0) return emptyList()
        val target = pageHeight.coerceAtLeast(1)
        if (totalHeight <= (target * 1.4f).roundToInt()) {
            return listOf(0 until totalHeight)
        }
        val count = max(2, ceil(totalHeight.toDouble() / target.toDouble()).toInt())
        val base = totalHeight / count
        val rem = totalHeight % count
        val slices = ArrayList<IntRange>(count)
        var y = 0
        for (i in 0 until count) {
            val h = base + if (i < rem) 1 else 0
            val end = min(totalHeight, y + h)
            slices.add(y until end)
            y = end
        }
        return slices
    }

    /**
     * Clamps a selection rectangle within `0..maxW` x `0..maxH`, enforcing
     * [minSize] and an optional target [aspectRatio] (`width / height`).
     */
    fun clampRegionRect(
        rect: IntRect,
        maxW: Int,
        maxH: Int,
        minSize: Int = 64,
        aspectRatio: Float? = null
    ): IntRect {
        if (maxW <= 0 || maxH <= 0) return IntRect(0, 0, 0, 0)
        val minDim = min(minSize.coerceAtLeast(1), min(maxW, maxH))

        var left = rect.left.coerceIn(0, max(0, maxW - minDim))
        var top = rect.top.coerceIn(0, max(0, maxH - minDim))
        var right = rect.right.coerceIn(left + minDim, maxW)
        var bottom = rect.bottom.coerceIn(top + minDim, maxH)

        if (aspectRatio != null && aspectRatio > 0f) {
            val cx = (left + right) / 2f
            val cy = (top + bottom) / 2f
            var w = (right - left).toFloat()
            var h = w / aspectRatio
            if (h > maxH) {
                h = maxH.toFloat()
                w = h * aspectRatio
            }
            if (w > maxW) {
                w = maxW.toFloat()
                h = w / aspectRatio
            }
            if (w < minDim) {
                w = minDim.toFloat()
                h = (w / aspectRatio).coerceIn(minDim.toFloat(), maxH.toFloat())
                w = (h * aspectRatio).coerceAtMost(maxW.toFloat())
            }
            if (h < minDim) {
                h = minDim.toFloat()
                w = (h * aspectRatio).coerceIn(minDim.toFloat(), maxW.toFloat())
                h = (w / aspectRatio).coerceAtMost(maxH.toFloat())
            }
            val iw = w.roundToInt().coerceIn(minDim, maxW)
            val ih = h.roundToInt().coerceIn(minDim, maxH)
            left = (cx - iw / 2f).roundToInt().coerceIn(0, maxW - iw)
            top = (cy - ih / 2f).roundToInt().coerceIn(0, maxH - ih)
            right = left + iw
            bottom = top + ih
        }

        return IntRect(left, top, right, bottom)
    }

    /** Sanitizes a user-supplied subfolder name inside `Pictures/`. */
    fun sanitizeSubdirName(raw: String): String {
        val cleaned = raw.trim()
            .replace(Regex("[/\\\\:*?\"<>|]"), "")
            .trim('.', ' ')
            .replace(Regex("\\s+"), " ")
        return if (cleaned.isEmpty()) "Screenshots" else cleaned.take(40)
    }

    /**
     * Derives normalized `0f..1f` split-cut positions matching [computePageSlices].
     * Returns an empty list when the capture fits on a single page.
     */
    fun defaultCutFractions(totalHeight: Int, pageHeight: Int): List<Float> {
        val slices = computePageSlices(totalHeight, pageHeight)
        if (slices.size <= 1 || totalHeight <= 0) return emptyList()
        return (0 until slices.lastIndex).map { idx ->
            (slices[idx].last + 1).toFloat() / totalHeight.toFloat()
        }
    }

    /**
     * Splits `0 until totalHeight` at custom normalized [cutFractions], sorting and
     * enforcing at least [minSlicePx] between consecutive boundaries.
     */
    fun computeCustomPageSlices(
        totalHeight: Int,
        cutFractions: List<Float>,
        minSlicePx: Int = 160
    ): List<IntRange> {
        if (totalHeight <= 0) return emptyList()
        val floor = min(totalHeight, max(1, minSlicePx))
        val validPoints = ArrayList<Int>()
        var lastY = 0
        for (y in cutFractions.map { (it * totalHeight).roundToInt() }.sorted()) {
            if (y - lastY >= floor && totalHeight - y >= floor) {
                validPoints.add(y)
                lastY = y
            }
        }
        val out = ArrayList<IntRange>(validPoints.size + 1)
        var start = 0
        for (cutY in validPoints) {
            out.add(start until cutY)
            start = cutY
        }
        out.add(start until totalHeight)
        return out
    }

    /** Computes padded canvas size for Beautify frame export, capped within 36,000px. */
    fun computeBeautifyCanvasSize(imgW: Int, imgH: Int, padFrac: Float): Pair<Int, Int> {
        val w = imgW.coerceAtLeast(1)
        val h = imgH.coerceAtLeast(1)
        val safePadFrac = padFrac.coerceIn(0f, 0.25f)
        val pad = max(24, (min(w, h) * safePadFrac).roundToInt())
        val outW = w + pad * 2
        val outH = min(36000, h + pad * 2)
        return outW to outH
    }
}
