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
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.EnumMap
import java.util.LinkedHashSet
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Offline OCR (Chinese + Latin via ML Kit bundled model) and QR/barcode scanner
 * (ZXing) supporting tall scrolling screenshots via chunked slicing.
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
        val step = max(200, sliceSrcH - CHUNK_OVERLAP)
        var y = 0
        while (y < bitmap.height) {
            val h = min(sliceSrcH, bitmap.height - y)
            val raw = Bitmap.createBitmap(bitmap, 0, y, bitmap.width, h)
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
                val binary = BinaryBitmap(HybridBinarizer(source))
                try {
                    val res = reader.decodeWithState(binary)
                    res.text?.trim()?.takeIf { it.isNotEmpty() }?.let { found.add(it) }
                } catch (_: NotFoundException) {
                } finally {
                    reader.reset()
                }
            } finally {
                if (!chunk.isRecycled) chunk.recycle()
            }
            if (y + h >= bitmap.height) break
            y += step
        }
        return found.toList()
    }

    private fun recognizeText(bitmap: Bitmap): String {
        val client = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        val lines = ArrayList<String>()
        val seenTail = LinkedHashSet<String>()
        try {
            var y = 0
            val step = max(400, OCR_CHUNK_HEIGHT - CHUNK_OVERLAP)
            while (y < bitmap.height) {
                val h = min(OCR_CHUNK_HEIGHT, bitmap.height - y)
                val chunk = Bitmap.createBitmap(bitmap, 0, y, bitmap.width, h)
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
                if (y + h >= bitmap.height) break
                y += step
            }
        } finally {
            client.close()
        }
        return lines.joinToString("\n\n")
    }
}
