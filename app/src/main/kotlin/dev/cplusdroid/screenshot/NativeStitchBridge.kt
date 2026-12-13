package dev.cplusdroid.screenshot

import android.graphics.Bitmap
import android.util.Log

/**
 * JNI bridge to the Rust `snapflow_native` shared library.
 *
 * Gracefully reports [isAvailable] = `false` when the native `.so` cannot be
 * loaded (for example inside host JVM unit tests) so callers fall back to the
 * equivalent Kotlin implementation seamlessly.
 */
object NativeStitchBridge {

    private const val TAG = "NativeStitchBridge"

    val isAvailable: Boolean = try {
        System.loadLibrary("snapflow_native")
        runCatching { Log.i(TAG, "Loaded libsnapflow_native.so") }
        true
    } catch (t: Throwable) {
        runCatching { Log.w(TAG, "Native lib unavailable, using Kotlin fallback", t) }
        false
    }

    fun extractSignature(bmp: Bitmap, cols: Int): StitchEngine.FrameSignature? {
        if (!isAvailable || bmp.config != Bitmap.Config.ARGB_8888) return null
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0 || cols <= 0) return null

        val rgb = ByteArray(h * cols * 3)
        val rowEnergy = IntArray(h)
        val ok = nativeExtractSignature(bmp, cols, rgb, rowEnergy)
        if (!ok) return null
        return StitchEngine.FrameSignature(h, cols, rgb, rowEnergy)
    }

    fun match(
        prev: StitchEngine.FrameSignature,
        curr: StitchEngine.FrameSignature,
        safeTop: Int,
        safeBottom: Int
    ): StitchEngine.MatchOutcome? {
        if (!isAvailable || prev.cols != curr.cols) return null
        val outInts = IntArray(5)
        val outDoubles = DoubleArray(2)
        val ok = nativeMatch(
            prevHeight = prev.height,
            cols = prev.cols,
            prevRgb = prev.rgb,
            prevEnergy = prev.rowEnergy,
            currHeight = curr.height,
            currRgb = curr.rgb,
            currEnergy = curr.rowEnergy,
            safeTop = safeTop,
            safeBottom = safeBottom,
            outInts = outInts,
            outDoubles = outDoubles
        )
        if (!ok) return null
        return when (outInts[0]) {
            1 -> StitchEngine.MatchOutcome.Matched(
                deltaY = outInts[1],
                cutY = outInts[2],
                activeTop = outInts[3],
                activeBottom = outInts[4],
                score = outDoubles[0],
                inlierRatio = outDoubles[1]
            )
            2 -> StitchEngine.MatchOutcome.Static
            3 -> StitchEngine.MatchOutcome.ScrolledUp
            else -> StitchEngine.MatchOutcome.NoMatchMoved
        }
    }

    fun copyRgbaChunk(
        bmp: Bitmap,
        src: ByteArray,
        srcOffset: Int,
        length: Int,
        dstPixelByteOffset: Int
    ): Boolean {
        if (!isAvailable || bmp.config != Bitmap.Config.ARGB_8888) return false
        if (srcOffset < 0 || length < 0 || dstPixelByteOffset < 0) return false
        if (srcOffset + length > src.size) return false
        return nativeCopyRgbaChunk(bmp, src, srcOffset, length, dstPixelByteOffset)
    }

    fun extractLuminance(bmp: Bitmap): ByteArray? {
        if (!isAvailable || bmp.config != Bitmap.Config.ARGB_8888) return null
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return null
        val luma = ByteArray(w * h)
        return if (nativeExtractLuminance(bmp, luma)) luma else null
    }

    @JvmStatic
    private external fun nativeExtractSignature(
        bitmap: Bitmap,
        cols: Int,
        outRgb: ByteArray,
        outEnergy: IntArray
    ): Boolean

    @JvmStatic
    private external fun nativeMatch(
        prevHeight: Int,
        cols: Int,
        prevRgb: ByteArray,
        prevEnergy: IntArray,
        currHeight: Int,
        currRgb: ByteArray,
        currEnergy: IntArray,
        safeTop: Int,
        safeBottom: Int,
        outInts: IntArray,
        outDoubles: DoubleArray
    ): Boolean

    @JvmStatic
    private external fun nativeCopyRgbaChunk(
        bitmap: Bitmap,
        src: ByteArray,
        srcOffset: Int,
        length: Int,
        dstPixelByteOffset: Int
    ): Boolean

    @JvmStatic
    private external fun nativeExtractLuminance(
        bitmap: Bitmap,
        outLuma: ByteArray
    ): Boolean
}
