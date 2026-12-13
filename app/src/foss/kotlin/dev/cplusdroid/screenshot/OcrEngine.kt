package dev.cplusdroid.screenshot

import android.graphics.Bitmap

/**
 * Pure-FOSS stub for OCR; the `foss` flavor provides offline ZXing QR/barcode scanning only.
 */
internal object OcrEngine {

    const val isAvailable: Boolean = false

    fun recognizeText(bitmap: Bitmap): String = ""
}
