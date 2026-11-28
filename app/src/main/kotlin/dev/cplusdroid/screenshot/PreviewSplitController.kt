package dev.cplusdroid.screenshot

import android.graphics.Bitmap
import android.graphics.Rect
import kotlin.math.roundToInt

/**
 * Manages split-line adjustment flag and multi-page editing state for [PreviewActivity].
 */
class PreviewSplitController {

    data class SplitPageState(
        val bitmap: Bitmap,
        var cropLeftFrac: Float = 0f,
        var cropTopFrac: Float = 0f,
        var cropRightFrac: Float = 1f,
        var cropBottomFrac: Float = 1f,
        var ops: MutableList<ImageEditor.EditOp> = ArrayList()
    )

    val pages = ArrayList<SplitPageState>()
    var currentIndex: Int = 0
        private set
    var splitLineModeActive: Boolean = false

    val isActive: Boolean
        get() = pages.isNotEmpty()

    val count: Int
        get() = pages.size

    fun current(): SplitPageState? = pages.getOrNull(currentIndex)

    fun enterPages(bitmaps: List<Bitmap>) {
        recycleAll()
        for (bmp in bitmaps) {
            pages.add(SplitPageState(bmp))
        }
        currentIndex = 0
    }

    fun deleteCurrentPage(): Boolean {
        if (pages.size <= 1) return false
        val removed = pages.removeAt(currentIndex)
        if (!removed.bitmap.isRecycled) removed.bitmap.recycle()
        currentIndex = currentIndex.coerceIn(0, pages.lastIndex)
        return true
    }

    fun switchTo(newIndex: Int): Boolean {
        if (pages.isEmpty() || newIndex == currentIndex) return false
        currentIndex = newIndex.coerceIn(0, pages.lastIndex)
        return true
    }

    fun saveCurrentState(fracs: FloatArray, ops: List<ImageEditor.EditOp>) {
        val state = current() ?: return
        state.cropLeftFrac = fracs[0]
        state.cropTopFrac = fracs[1]
        state.cropRightFrac = fracs[2]
        state.cropBottomFrac = fracs[3]
        state.ops = ops.toMutableList()
    }

    fun computeCropRect(state: SplitPageState): Rect {
        val w = state.bitmap.width
        val h = state.bitmap.height
        val l = (state.cropLeftFrac * w).roundToInt().coerceIn(0, maxOf(0, w - 1))
        val t = (state.cropTopFrac * h).roundToInt().coerceIn(0, maxOf(0, h - 1))
        val r = (state.cropRightFrac * w).roundToInt().coerceIn(l + 1, w)
        val b = (state.cropBottomFrac * h).roundToInt().coerceIn(t + 1, h)
        return Rect(l, t, r, b)
    }

    fun recycleAll() {
        for (page in pages) {
            if (!page.bitmap.isRecycled) page.bitmap.recycle()
        }
        pages.clear()
        currentIndex = 0
    }
}
