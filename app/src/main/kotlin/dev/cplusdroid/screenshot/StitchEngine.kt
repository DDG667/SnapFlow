package dev.cplusdroid.screenshot

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin frame matching and seam-selection engine for vertical scroll stitching.
 *
 * Designed to run with zero Android framework dependencies so every edge case
 * (fixed headers/footers, scrollbars, floating action buttons, repetitive list
 * rows, solid white areas, and upward scrolls) is unit-testable on the JVM.
 */
object StitchEngine {

    const val DEFAULT_COLS = 128
    private const val MIN_AVAILABLE_HEIGHT = 180
    private const val MIN_ACTIVE_HEIGHT = 200
    private const val MIN_SCROLL = 12
    private const val COARSE_STEP = 4
    private const val FINE_RADIUS = 5
    private const val MIN_SEPARATION_PX = 20
    private const val STATIC_FULL_DIFF = 1.5
    private const val STATIC_ROW_TOL = 4.0
    private const val TRUNC_ERR_CAP = 30.0
    private const val INLIER_ERR_TOL = 8.0
    private const val MIN_BAND_ROWS = 10

    class FrameSignature(
        val height: Int,
        val cols: Int,
        val rgb: ByteArray,
        val rowEnergy: IntArray
    ) {
        init {
            require(height >= 0)
            require(cols > 0)
            require(rgb.size == height * cols * 3)
            require(rowEnergy.size == height)
        }
    }

    sealed class MatchOutcome {
        data class Matched(
            val deltaY: Int,
            val cutY: Int,
            val activeTop: Int,
            val activeBottom: Int,
            val score: Double,
            val inlierRatio: Double
        ) : MatchOutcome()

        data object Static : MatchOutcome()
        data object ScrolledUp : MatchOutcome()
        data object NoMatchMoved : MatchOutcome()
    }

    fun match(
        prev: FrameSignature,
        curr: FrameSignature,
        safeTop: Int,
        safeBottom: Int
    ): MatchOutcome {
        return NativeStitchBridge.match(prev, curr, safeTop, safeBottom)
            ?: matchKotlin(prev, curr, safeTop, safeBottom)
    }

    internal fun matchKotlin(
        prev: FrameSignature,
        curr: FrameSignature,
        safeTop: Int,
        safeBottom: Int
    ): MatchOutcome {
        val maxH = min(prev.height, curr.height)
        val top = safeTop.coerceIn(0, maxH)
        val bottom = safeBottom.coerceIn(top, maxH)
        val availH = bottom - top
        if (availH < MIN_AVAILABLE_HEIGHT) return MatchOutcome.NoMatchMoved

        // 1. Quick global static check.
        val quickDiff = rangeDiff(prev, curr, top, bottom, rowStride = 4, colStride = 2)
        if (quickDiff < STATIC_FULL_DIFF) {
            return MatchOutcome.Static
        }

        // 2. Detect fixed top header and fixed bottom bar.
        val maxTopScan = top + (availH * 0.35).toInt()
        var staticTopEnd = top
        while (staticTopEnd < maxTopScan && rowDiff(prev, staticTopEnd, curr, staticTopEnd) <= STATIC_ROW_TOL) {
            staticTopEnd++
        }

        val minBottomScan = bottom - (availH * 0.30).toInt()
        var staticBottomStart = bottom
        while (staticBottomStart > minBottomScan &&
            rowDiff(prev, staticBottomStart - 1, curr, staticBottomStart - 1) <= STATIC_ROW_TOL
        ) {
            staticBottomStart--
        }

        val (activeTop, activeBottom) = if (staticBottomStart - staticTopEnd >= MIN_ACTIVE_HEIGHT) {
            staticTopEnd to staticBottomStart
        } else {
            top to bottom
        }
        val activeH = activeBottom - activeTop
        val minOverlap = max(120, (activeH * 0.12).toInt())
        val maxShift = activeH - minOverlap
        if (maxShift < MIN_SCROLL) {
            return checkStaticFallback(prev, curr, top, bottom)
        }

        // 3. Coarse global shift search with truncated L1 error.
        val coarseCandidates = ArrayList<Pair<Int, Double>>((maxShift - MIN_SCROLL) / COARSE_STEP + 2)
        var d = MIN_SCROLL
        while (d <= maxShift) {
            val overlapH = activeBottom - (activeTop + d)
            val stride = max(1, overlapH / 28)
            var sum = 0.0
            var count = 0
            var y = activeTop + d
            while (y < activeBottom) {
                val err = rowDiff(prev, y, curr, y - d, colStride = 4)
                sum += min(err, TRUNC_ERR_CAP)
                count++
                y += stride
            }
            if (count > 0) {
                coarseCandidates.add(d to (sum / count))
            }
            d += COARSE_STEP
        }

        coarseCandidates.sortBy { it.second }
        val topSeeds = ArrayList<Int>(4)
        for ((shift, _) in coarseCandidates) {
            if (topSeeds.none { abs(it - shift) < MIN_SEPARATION_PX }) {
                topSeeds.add(shift)
                if (topSeeds.size == 4) break
            }
        }

        // 4. Fine 1px refinement around top 4 distinct seeds.
        val evaluated = HashMap<Int, FineStats>()
        for (seed in topSeeds) {
            val lo = max(MIN_SCROLL, seed - FINE_RADIUS)
            val hi = min(maxShift, seed + FINE_RADIUS)
            for (shift in lo..hi) {
                if (!evaluated.containsKey(shift)) {
                    evaluated[shift] = evaluateShift(prev, curr, activeTop, activeBottom, shift)
                }
            }
        }

        val bestEntry = evaluated.entries.minByOrNull { it.value.trimmedScore }
        if (bestEntry != null) {
            val bestShift = bestEntry.key
            val best = bestEntry.value
            val secondBestScore = evaluated.entries
                .filter { abs(it.key - bestShift) > MIN_SEPARATION_PX }
                .minOfOrNull { it.value.trimmedScore }
                ?: Double.MAX_VALUE

            val scoreOk = best.trimmedScore <= 7.0 ||
                (best.trimmedScore <= 9.5 && best.inlierRatio >= 0.82)
            val inliersOk = best.inlierRatio >= 0.65
            val textureOk = if (best.texturedTotal >= 6) {
                best.texturedInliers >= 4 && best.texturedInlierRatio >= 0.50
            } else {
                best.trimmedScore <= 3.0 && best.inlierRatio >= 0.85
            }
            val beatsStatic = (best.staticScore - best.trimmedScore >= 2.5) ||
                (best.inlierRatio >= 0.85 && best.staticScore >= 4.0)
            val uniqueOk = (secondBestScore - best.trimmedScore >= 2.0) ||
                (best.inlierRatio >= 0.90 && best.trimmedScore <= 2.5)

            if (scoreOk && inliersOk && textureOk && beatsStatic && uniqueOk) {
                val cutY = selectCutY(prev, curr, activeTop, activeBottom, bestShift)
                return MatchOutcome.Matched(
                    deltaY = bestShift,
                    cutY = cutY,
                    activeTop = activeTop,
                    activeBottom = activeBottom,
                    score = best.trimmedScore,
                    inlierRatio = best.inlierRatio
                )
            }
        }

        // 5. Fallback static check (handles small cursor/clock change or 1-11px overscroll settle).
        if (isMostlyStatic(prev, curr, top, bottom) || hasMicroShiftStatic(prev, curr, activeTop, activeBottom)) {
            return MatchOutcome.Static
        }

        // 6. Check if the user scrolled upward instead of downward.
        if (detectScrolledUp(prev, curr, activeTop, activeBottom)) {
            return MatchOutcome.ScrolledUp
        }

        return MatchOutcome.NoMatchMoved
    }

    private data class FineStats(
        val trimmedScore: Double,
        val staticScore: Double,
        val inlierRatio: Double,
        val texturedInliers: Int,
        val texturedTotal: Int
    ) {
        val texturedInlierRatio: Double
            get() = if (texturedTotal > 0) texturedInliers.toDouble() / texturedTotal else 1.0
    }

    private fun evaluateShift(
        prev: FrameSignature,
        curr: FrameSignature,
        activeTop: Int,
        activeBottom: Int,
        shift: Int
    ): FineStats = evaluateOverlap(prev, curr, activeTop + shift, activeBottom, currOffset = -shift)

    /**
     * Evaluates trimmed 85% L1 RGB error, static baseline, and textured-row
     * agreement across `[yStart, yEnd)` where `prev[y]` maps to `curr[y + currOffset]`.
     */
    private fun evaluateOverlap(
        prev: FrameSignature,
        curr: FrameSignature,
        yStart: Int,
        yEnd: Int,
        currOffset: Int
    ): FineStats {
        val overlapH = yEnd - yStart
        val maxSamples = max(1, overlapH / 3 + 1)
        val errs = DoubleArray(maxSamples)
        val staticErrs = DoubleArray(maxSamples)
        var n = 0
        var inliers = 0
        var texturedInliers = 0
        var texturedTotal = 0

        var y = yStart
        while (y < yEnd) {
            val e = rowDiff(prev, y, curr, y + currOffset)
            val se = rowDiff(prev, y, curr, y)
            errs[n] = e
            staticErrs[n] = se
            val isTextured = prev.rowEnergy[y] >= 3
            if (isTextured) texturedTotal++
            if (e <= INLIER_ERR_TOL) {
                inliers++
                if (isTextured) texturedInliers++
            }
            n++
            y += 3
        }
        if (n == 0) {
            return FineStats(Double.MAX_VALUE, 0.0, 0.0, 0, 0)
        }

        val trimmedCount = max(1, (n * 0.85).toInt())
        val sortedErrs = errs.copyOf(n).apply { sort() }
        val sortedStatic = staticErrs.copyOf(n).apply { sort() }
        var sumErr = 0.0
        var sumStatic = 0.0
        for (i in 0 until trimmedCount) {
            sumErr += sortedErrs[i]
            sumStatic += sortedStatic[i]
        }
        return FineStats(
            trimmedScore = sumErr / trimmedCount,
            staticScore = sumStatic / trimmedCount,
            inlierRatio = inliers.toDouble() / n,
            texturedInliers = texturedInliers,
            texturedTotal = texturedTotal
        )
    }

    private fun selectCutY(
        prev: FrameSignature,
        curr: FrameSignature,
        activeTop: Int,
        activeBottom: Int,
        shift: Int
    ): Int {
        val minY = activeTop + shift
        val len = activeBottom - minY
        if (len <= 0) return activeBottom

        val rowErr = DoubleArray(len)
        for (i in 0 until len) {
            val y = minY + i
            rowErr[i] = rowDiff(prev, y, curr, y - shift)
        }

        // If a localized floating element (e.g. a FAB) sits near the bottom with a
        // short clean gap beneath it, prefer cutting above the occluded block so
        // the FAB is not baked into the middle of the stitched image.
        val bottomSearchBound = findCleanCutoffAboveBottomOcclusion(rowErr, len)

        val tight = findLowestCleanBand(rowErr, minY, bottomSearchBound, tol = 8.0)
        if (tight != null) return tight

        val tightFull = findLowestCleanBand(rowErr, minY, len, tol = 8.0)
        if (tightFull != null) return tightFull

        val relaxed = findLowestCleanBand(rowErr, minY, len, tol = 12.0)
        if (relaxed != null) return relaxed

        // Fallback: lowest 9-row moving average, preferring lower positions on ties.
        val win = min(9, len)
        var bestIdx = len - 1
        var bestAvg = Double.MAX_VALUE
        for (end in len downTo win) {
            var sum = 0.0
            for (k in (end - win) until end) sum += rowErr[k]
            val avg = sum / win
            if (avg < bestAvg) {
                bestAvg = avg
                bestIdx = end - win / 2 - 1
            }
        }
        return (minY + bestIdx).coerceIn(minY, activeBottom)
    }

    /**
     * Scans upward through the bottom 300px of [rowErr] to detect if there is a
     * dirty block (>= 15 rows above tolerance) above the bottom edge. If so,
     * returns the start index of that dirty block so [findLowestCleanBand] cuts
     * cleanly above it when possible.
     */
    private fun findCleanCutoffAboveBottomOcclusion(rowErr: DoubleArray, len: Int): Int {
        val scanLimit = max(0, len - 320)
        var dirtyRun = 0
        var dirtyStart = -1
        for (i in (len - 1) downTo scanLimit) {
            if (rowErr[i] > INLIER_ERR_TOL) {
                dirtyRun++
                dirtyStart = i
            } else {
                if (dirtyRun >= 15) {
                    return dirtyStart
                }
                dirtyRun = 0
                dirtyStart = -1
            }
        }
        return len
    }

    private fun findLowestCleanBand(
        rowErr: DoubleArray,
        minY: Int,
        endExclusive: Int,
        tol: Double
    ): Int? {
        if (endExclusive < MIN_BAND_ROWS) return null
        var runEnd = -1
        var runLen = 0
        for (i in (endExclusive - 1) downTo 0) {
            if (rowErr[i] <= tol) {
                if (runEnd < 0) runEnd = i
                runLen++
                if (runLen >= MIN_BAND_ROWS) {
                    var bandStart = i
                    while (bandStart > 0 && rowErr[bandStart - 1] <= tol && (runEnd - bandStart) < 40) {
                        bandStart--
                    }
                    val chosen = (bandStart + runEnd * 2) / 3
                    return minY + chosen + 1
                }
            } else {
                runEnd = -1
                runLen = 0
            }
        }
        return null
    }

    private fun detectScrolledUp(
        prev: FrameSignature,
        curr: FrameSignature,
        activeTop: Int,
        activeBottom: Int
    ): Boolean {
        val activeH = activeBottom - activeTop
        val maxUp = min(activeH / 2, 800)
        if (maxUp < MIN_SCROLL) return false

        val coarse = ArrayList<Pair<Int, Double>>((maxUp - MIN_SCROLL) / COARSE_STEP + 2)
        var absD = MIN_SCROLL
        while (absD <= maxUp) {
            val overlapH = activeH - absD
            if (overlapH < 120) break
            val stride = max(1, overlapH / 28)
            var sum = 0.0
            var count = 0
            var y = activeTop
            while (y < activeBottom - absD) {
                sum += min(rowDiff(prev, y, curr, y + absD, colStride = 4), TRUNC_ERR_CAP)
                count++
                y += stride
            }
            if (count > 0) {
                coarse.add(absD to (sum / count))
            }
            absD += COARSE_STEP
        }
        coarse.sortBy { it.second }

        val seeds = ArrayList<Int>(3)
        for ((s, _) in coarse) {
            if (seeds.none { abs(it - s) < MIN_SEPARATION_PX }) {
                seeds.add(s)
                if (seeds.size == 3) break
            }
        }

        var bestTrimmed = Double.MAX_VALUE
        var bestInlier = 0.0
        var bestTexOk = false
        var bestStatic = 0.0
        var bestShift = 0
        val refined = HashMap<Int, Double>()

        for (seed in seeds) {
            val lo = max(MIN_SCROLL, seed - FINE_RADIUS)
            val hi = min(maxUp, seed + FINE_RADIUS)
            for (s in lo..hi) {
                if (refined.containsKey(s)) continue
                if (activeH - s < 120) continue
                val stats = evaluateOverlap(prev, curr, activeTop, activeBottom - s, currOffset = s)
                val textureOk = if (stats.texturedTotal >= 6) {
                    stats.texturedInliers >= 5 && stats.texturedInlierRatio >= 0.55
                } else {
                    stats.trimmedScore <= 3.0 && stats.inlierRatio >= 0.85
                }
                refined[s] = stats.trimmedScore
                if (stats.trimmedScore < bestTrimmed) {
                    bestTrimmed = stats.trimmedScore
                    bestInlier = stats.inlierRatio
                    bestTexOk = textureOk
                    bestStatic = stats.staticScore
                    bestShift = s
                }
            }
        }

        if (bestShift == 0) return false
        val secondBest = refined.entries
            .filter { abs(it.key - bestShift) > MIN_SEPARATION_PX }
            .minOfOrNull { it.value }
            ?: Double.MAX_VALUE
        val uniqueOk = (secondBest - bestTrimmed >= 2.0) || (bestInlier >= 0.90 && bestTrimmed <= 2.5)
        return bestTrimmed <= 5.5 &&
            bestInlier >= 0.75 &&
            bestTexOk &&
            bestStatic - bestTrimmed >= 2.5 &&
            uniqueOk
    }

    private fun checkStaticFallback(
        prev: FrameSignature,
        curr: FrameSignature,
        top: Int,
        bottom: Int
    ): MatchOutcome {
        return if (isMostlyStatic(prev, curr, top, bottom)) {
            MatchOutcome.Static
        } else {
            MatchOutcome.NoMatchMoved
        }
    }

    private fun hasMicroShiftStatic(
        prev: FrameSignature,
        curr: FrameSignature,
        activeTop: Int,
        activeBottom: Int
    ): Boolean {
        val activeH = activeBottom - activeTop
        if (activeH < MIN_AVAILABLE_HEIGHT) return false
        for (d in -(MIN_SCROLL - 1) until MIN_SCROLL) {
            if (d == 0) continue
            val yStart = if (d > 0) activeTop + d else activeTop
            val yEnd = if (d > 0) activeBottom else activeBottom + d
            val len = yEnd - yStart
            if (len < 120) continue
            val errs = DoubleArray(len / 4 + 1)
            var n = 0
            var inliers = 0
            var y = yStart
            while (y < yEnd) {
                val e = rowDiff(prev, y, curr, y - d, colStride = 2)
                errs[n++] = e
                if (e <= INLIER_ERR_TOL) inliers++
                y += 4
            }
            if (n == 0) continue
            val trimmedCount = max(1, (n * 0.85).toInt())
            val sorted = errs.copyOf(n).apply { sort() }
            var sum = 0.0
            for (i in 0 until trimmedCount) sum += sorted[i]
            val trimmed = sum / trimmedCount
            val inlierRatio = inliers.toDouble() / n
            if (trimmed <= 5.5 && inlierRatio >= 0.78) {
                return true
            }
        }
        return false
    }

    private fun isMostlyStatic(
        prev: FrameSignature,
        curr: FrameSignature,
        top: Int,
        bottom: Int
    ): Boolean {
        var total = 0
        var clean = 0
        var y = top
        while (y < bottom) {
            if (rowDiff(prev, y, curr, y, colStride = 2) <= 3.0) {
                clean++
            }
            total++
            y += 4
        }
        return total > 0 && clean.toDouble() / total >= 0.88
    }

    private fun rangeDiff(
        prev: FrameSignature,
        curr: FrameSignature,
        top: Int,
        bottom: Int,
        rowStride: Int,
        colStride: Int
    ): Double {
        var sum = 0.0
        var count = 0
        var y = top
        while (y < bottom) {
            sum += rowDiff(prev, y, curr, y, colStride)
            count++
            y += rowStride
        }
        return if (count > 0) sum / count else Double.MAX_VALUE
    }

    fun rowDiff(
        a: FrameSignature,
        ay: Int,
        b: FrameSignature,
        by: Int,
        colStride: Int = 1
    ): Double {
        val cols = a.cols
        val aBase = ay * cols * 3
        val bBase = by * cols * 3
        val aRgb = a.rgb
        val bRgb = b.rgb
        var sum = 0
        var count = 0
        var c = 0
        while (c < cols) {
            val idxA = aBase + c * 3
            val idxB = bBase + c * 3
            val dr = abs((aRgb[idxA].toInt() and 0xFF) - (bRgb[idxB].toInt() and 0xFF))
            val dg = abs((aRgb[idxA + 1].toInt() and 0xFF) - (bRgb[idxB + 1].toInt() and 0xFF))
            val db = abs((aRgb[idxA + 2].toInt() and 0xFF) - (bRgb[idxB + 2].toInt() and 0xFF))
            sum += dr + dg + db
            count += 3
            c += colStride
        }
        return if (count > 0) sum.toDouble() / count else 0.0
    }
}
