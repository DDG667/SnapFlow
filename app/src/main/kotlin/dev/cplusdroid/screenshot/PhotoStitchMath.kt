package dev.cplusdroid.screenshot

import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin layout math for multi-photo vertical/horizontal stitching.
 */
object PhotoStitchMath {

    data class StitchCell(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    data class StitchLayout(
        val outWidth: Int,
        val outHeight: Int,
        val cells: List<StitchCell>
    )

    fun computeLayout(
        sizes: List<Pair<Int, Int>>,
        isVertical: Boolean,
        spacing: Int,
        maxEdge: Int,
        maxTotalDim: Int = MemoryBudget.DEFAULT_MAX_DIM
    ): StitchLayout? {
        if (sizes.isEmpty()) return null
        val pad = max(0, spacing)
        val safeEdgeCap = max(1, maxEdge)
        val safeTotalCap = max(1, maxTotalDim)

        if (isVertical) {
            val targetW = sizes.minOf { max(1, it.first) }.coerceIn(1, safeEdgeCap)
            val heights = sizes.map { (w, h) ->
                max(1, (max(1, h).toLong() * targetW / max(1, w)).toInt())
            }
            val totalH = (heights.sumOf { it.toLong() } + pad.toLong() * (sizes.size + 1))
                .coerceIn(1L, safeTotalCap.toLong())
                .toInt()
            val outW = (targetW + pad * 2).coerceAtLeast(1)
            val cells = ArrayList<StitchCell>(sizes.size)
            var y = pad
            for (h in heights) {
                if (y >= totalH) break
                val bottom = min(totalH, y + h)
                cells.add(StitchCell(pad, y, pad + targetW, bottom))
                y += h + pad
            }
            return StitchLayout(outW, totalH, cells)
        } else {
            val targetH = sizes.minOf { max(1, it.second) }.coerceIn(1, safeEdgeCap)
            val widths = sizes.map { (w, h) ->
                max(1, (max(1, w).toLong() * targetH / max(1, h)).toInt())
            }
            val totalW = (widths.sumOf { it.toLong() } + pad.toLong() * (sizes.size + 1))
                .coerceIn(1L, safeTotalCap.toLong())
                .toInt()
            val outH = (targetH + pad * 2).coerceAtLeast(1)
            val cells = ArrayList<StitchCell>(sizes.size)
            var x = pad
            for (w in widths) {
                if (x >= totalW) break
                val right = min(totalW, x + w)
                cells.add(StitchCell(x, pad, right, pad + targetH))
                x += w + pad
            }
            return StitchLayout(totalW, outH, cells)
        }
    }
}
