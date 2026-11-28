package dev.cplusdroid.screenshot

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Pure-Kotlin gesture & hit-testing geometry helpers shared by [LongCropView]
 * and covered directly by JVM unit tests.
 */
object EditorGestureMath {

    data class MovableTarget(
        val index: Int,
        val normX: Float,
        val normY: Float,
        val isText: Boolean = false,
        val textLength: Int = 0
    )

    fun clampPan(pan: Float, viewSize: Float, zoomScale: Float): Float {
        val minPan = min(0f, viewSize * (1f - zoomScale))
        return pan.coerceIn(minPan, 0f)
    }

    fun hitTestSplitLine(
        cuts: List<Float>,
        cy: Float,
        viewHeight: Float,
        hitRadiusPx: Float
    ): Int {
        if (viewHeight <= 0f || hitRadiusPx <= 0f) return -1
        var bestIdx = -1
        var bestDist = hitRadiusPx
        for ((idx, cut) in cuts.withIndex()) {
            val d = abs(cy - cut * viewHeight)
            if (d <= bestDist) {
                bestDist = d
                bestIdx = idx
            }
        }
        return bestIdx
    }

    fun hitTestMovableTarget(
        targets: List<MovableTarget>,
        nx: Float,
        ny: Float,
        viewW: Float,
        viewH: Float,
        hitRadiusPx: Float
    ): Int {
        if (viewW <= 0f || viewH <= 0f || hitRadiusPx <= 0f) return -1
        val px = nx * viewW
        val py = ny * viewH
        for (i in targets.indices.reversed()) {
            val t = targets[i]
            val tx = t.normX * viewW
            val ty = t.normY * viewH
            if (t.isText) {
                val halfW = hitRadiusPx * (1.2f + (t.textLength.coerceAtMost(20) * 0.14f))
                val dx = abs(px - tx)
                val dy = abs(py - ty)
                if (dx <= halfW && dy <= hitRadiusPx) {
                    return t.index
                }
            } else {
                if (hypot(px - tx, py - ty) <= hitRadiusPx) {
                    return t.index
                }
            }
        }
        return -1
    }
}
