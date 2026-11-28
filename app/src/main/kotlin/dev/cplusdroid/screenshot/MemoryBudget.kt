package dev.cplusdroid.screenshot

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-Kotlin memory budget calculator for large-bitmap rendering and multi-photo stitching.
 */
object MemoryBudget {

    const val DEFAULT_MAX_DIM = 36000
    const val DEFAULT_MAX_PIXELS = 38_000_000L
    private const val MIN_BUDGET_PIXELS = 6_000_000L

    /**
     * Computes a safe uniform scale in `[0.15f, 1f]` so an `ARGB_8888` bitmap of size
     * `width x height` fits within both [hardMaxDim] and available heap headroom.
     */
    fun computeSafeScale(
        width: Int,
        height: Int,
        freeHeapBytes: Long,
        hardMaxDim: Int = DEFAULT_MAX_DIM,
        maxPixelsCap: Long = DEFAULT_MAX_PIXELS
    ): Float {
        if (width <= 0 || height <= 0) return 1f
        val safeMaxDim = max(1, hardMaxDim)
        val longest = max(width, height).toFloat()
        val dimScale = if (longest > safeMaxDim) safeMaxDim / longest else 1f

        val clampedHeap = max(0L, freeHeapBytes)
        val budgetPixels = min(maxPixelsCap, max(MIN_BUDGET_PIXELS, clampedHeap / 16L))
        val pixels = width.toDouble() * height.toDouble()
        val areaScale = if (pixels > budgetPixels) {
            sqrt(budgetPixels.toDouble() / pixels).toFloat()
        } else {
            1f
        }
        return min(1f, min(dimScale, areaScale)).coerceAtLeast(0.15f)
    }

    fun currentFreeHeapBytes(): Long {
        val rt = Runtime.getRuntime()
        val used = rt.totalMemory() - rt.freeMemory()
        return max(0L, rt.maxMemory() - used)
    }
}
