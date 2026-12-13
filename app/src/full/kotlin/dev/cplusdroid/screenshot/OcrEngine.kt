package dev.cplusdroid.screenshot

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.LinkedHashSet

/**
 * Proprietary ML Kit Chinese + Latin offline OCR implementation for the `full` flavor.
 */
internal object OcrEngine {

    const val isAvailable: Boolean = true

    fun recognizeText(bitmap: Bitmap): String {
        val client = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        val lines = ArrayList<String>()
        val seenTail = LinkedHashSet<String>()
        try {
            val ranges = TextQrRecognizer.computeChunkRanges(
                bitmap.height,
                TextQrRecognizer.OCR_CHUNK_HEIGHT,
                TextQrRecognizer.CHUNK_OVERLAP
            )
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
