package dev.cplusdroid.screenshot

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import java.util.EnumMap
import java.util.LinkedHashSet
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Offline QR/barcode scanner (ZXing) and optional flavor-supplied offline OCR
 * ([OcrEngine]) supporting tall scrolling screenshots via overlapped slicing and
 * dark-mode / low-contrast fallback binarizers.
 */
object TextQrRecognizer {

    private const val TAG = "TextQrRecognizer"
    internal const val OCR_CHUNK_HEIGHT = 2200
    private const val QR_MAX_WIDTH = 1200
    private const val QR_CHUNK_HEIGHT = 1600
    internal const val CHUNK_OVERLAP = 160
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    internal class ByteArrayLuminanceSource(
        width: Int,
        height: Int,
        private val yPlane: ByteArray,
        private val dataWidth: Int = width,
        private val dataHeight: Int = height,
        private val left: Int = 0,
        private val top: Int = 0
    ) : LuminanceSource(width, height) {

        init {
            require(left >= 0 && top >= 0 && left + width <= dataWidth && top + height <= dataHeight)
            require(yPlane.size >= dataWidth * dataHeight)
        }

        override fun getRow(y: Int, row: ByteArray?): ByteArray {
            require(y in 0 until height) { "Requested row is outside the image: $y" }
            val w = width
            val out = if (row == null || row.size < w) ByteArray(w) else row
            System.arraycopy(yPlane, (y + top) * dataWidth + left, out, 0, w)
            return out
        }

        override fun getMatrix(): ByteArray {
            val w = width
            val h = height
            if (w == dataWidth && h == dataHeight && left == 0 && top == 0) {
                return yPlane
            }
            val matrix = ByteArray(w * h)
            var dst = 0
            var src = top * dataWidth + left
            for (y in 0 until h) {
                System.arraycopy(yPlane, src, matrix, dst, w)
                dst += w
                src += dataWidth
            }
            return matrix
        }

        override fun isCropSupported(): Boolean = true

        override fun crop(left: Int, top: Int, width: Int, height: Int): LuminanceSource =
            ByteArrayLuminanceSource(
                width = width,
                height = height,
                yPlane = yPlane,
                dataWidth = dataWidth,
                dataHeight = dataHeight,
                left = this.left + left,
                top = this.top + top
            )
    }

    val supportsOcr: Boolean
        get() = OcrEngine.isAvailable

    data class RecognitionResult(
        val qrContents: List<String>,
        val ocrText: String
    )

    internal fun computeChunkRanges(
        totalHeight: Int,
        chunkHeight: Int,
        overlap: Int
    ): List<IntRange> {
        if (totalHeight <= 0 || chunkHeight <= 0) return emptyList()
        if (totalHeight <= chunkHeight) return listOf(0 until totalHeight)
        val step = max(1, chunkHeight - overlap.coerceIn(0, chunkHeight - 1))
        val ranges = ArrayList<IntRange>()
        var y = 0
        while (y < totalHeight) {
            val endExclusive = min(totalHeight, y + chunkHeight)
            ranges.add(y until endExclusive)
            if (endExclusive >= totalHeight) break
            y += step
        }
        return ranges
    }

    fun analyzeAsync(bitmap: Bitmap, onResult: (RecognitionResult) -> Unit) {
        ImageSaver.runOnSaveThread {
            val result = try {
                if (bitmap.isRecycled) {
                    RecognitionResult(emptyList(), "")
                } else {
                    val qrs = scanBarcodes(bitmap)
                    val text = OcrEngine.recognizeText(bitmap)
                    RecognitionResult(qrs, text)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "recognition failed", t)
                RecognitionResult(emptyList(), "")
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
            mainHandler.post { onResult(result) }
        }
    }

    private fun scanBarcodes(bitmap: Bitmap): List<String> {
        val found = LinkedHashSet<String>()
        val scale = if (bitmap.width > QR_MAX_WIDTH) {
            QR_MAX_WIDTH.toFloat() / bitmap.width
        } else {
            1f
        }
        val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
            put(DecodeHintType.TRY_HARDER, java.lang.Boolean.TRUE)
            put(
                DecodeHintType.POSSIBLE_FORMATS,
                listOf(
                    BarcodeFormat.QR_CODE,
                    BarcodeFormat.DATA_MATRIX,
                    BarcodeFormat.AZTEC,
                    BarcodeFormat.EAN_13,
                    BarcodeFormat.CODE_128
                )
            )
        }
        val reader = MultiFormatReader().apply { setHints(hints) }

        val sliceSrcH = max(400, (QR_CHUNK_HEIGHT / scale).roundToInt())
        val ranges = computeChunkRanges(bitmap.height, sliceSrcH, CHUNK_OVERLAP)
        for (range in ranges) {
            val h = range.last - range.first + 1
            val raw = Bitmap.createBitmap(bitmap, 0, range.first, bitmap.width, h)
            val chunk = if (scale < 1f) {
                val tw = max(1, (raw.width * scale).roundToInt())
                val th = max(1, (raw.height * scale).roundToInt())
                Bitmap.createScaledBitmap(raw, tw, th, true).also {
                    if (it !== raw) raw.recycle()
                }
            } else {
                raw
            }
            try {
                val nativeLuma = NativeStitchBridge.extractLuminance(chunk)
                val source: LuminanceSource = if (nativeLuma != null) {
                    ByteArrayLuminanceSource(chunk.width, chunk.height, nativeLuma)
                } else {
                    val pixels = IntArray(chunk.width * chunk.height)
                    chunk.getPixels(pixels, 0, chunk.width, 0, 0, chunk.width, chunk.height)
                    RGBLuminanceSource(chunk.width, chunk.height, pixels)
                }
                decodeWithFallbacks(reader, source)?.let { found.add(it) }
            } finally {
                if (!chunk.isRecycled) chunk.recycle()
            }
        }
        return found.toList()
    }

    private fun decodeWithFallbacks(
        reader: MultiFormatReader,
        source: LuminanceSource
    ): String? {
        val attempts = listOf(
            { BinaryBitmap(HybridBinarizer(source)) },
            { BinaryBitmap(GlobalHistogramBinarizer(source)) },
            { BinaryBitmap(HybridBinarizer(source.invert())) }
        )
        for (buildBinary in attempts) {
            try {
                val res = reader.decodeWithState(buildBinary())
                val txt = res.text?.trim()
                if (!txt.isNullOrEmpty()) return txt
            } catch (_: NotFoundException) {
            } finally {
                reader.reset()
            }
        }
        return null
    }
}
