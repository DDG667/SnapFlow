package dev.cplusdroid.screenshot

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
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
 * Offline OCR (Chinese + Latin via ML Kit bundled model) and QR/barcode scanner
 * (ZXing) supporting tall scrolling screenshots via overlapped slicing and
 * dark-mode / low-contrast fallback binarizers.
 */
object TextQrRecognizer {

    private const val TAG = "TextQrRecognizer"
    private const val OCR_CHUNK_HEIGHT = 2200
    private const val QR_MAX_WIDTH = 1200
    private const val QR_CHUNK_HEIGHT = 1600
    private const val CHUNK_OVERLAP = 160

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
        val mainHandler = Handler(Looper.getMainLooper())
        ImageSaver.runOnSaveThread {
            val result = try {
                if (bitmap.isRecycled) {
                    RecognitionResult(emptyList(), "")
                } else {
                    val qrs = scanBarcodes(bitmap)
                    val text = recognizeText(bitmap)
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
                val pixels = IntArray(chunk.width * chunk.height)
                chunk.getPixels(pixels, 0, chunk.width, 0, 0, chunk.width, chunk.height)
                val source = RGBLuminanceSource(chunk.width, chunk.height, pixels)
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

    private fun recognizeText(bitmap: Bitmap): String {
        val client = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        val lines = ArrayList<String>()
        val seenTail = LinkedHashSet<String>()
        try {
            val ranges = computeChunkRanges(bitmap.height, OCR_CHUNK_HEIGHT, CHUNK_OVERLAP)
            for (range in ranges) {
                val h = range.last - range.first + 1
                val chunk = Bitmap.createBitmap(bitmap, 0, range.first, bitmap.width, h)
                try {
                    val result = Tasks.await(client.process(InputImage.fromBitmap(chunk, 0)))
                    for (block in result.textBlocks) {
                        val txt = block.text.trim()
                        if (txt.isNotEmpty() && !seenTail.contains(txt)) {
                            lines.add(txt)
                            seenTail.add(txt)
                        }
                    }
                } finally {
                    if (!chunk.isRecycled) chunk.recycle()
                }
            }
        } finally {
            client.close()
        }
        return lines.joinToString("\n\n")
    }
}
