package dev.cplusdroid.screenshot

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer

/**
 * Decodes `/system/bin/screencap` output — both raw RGBA_8888 frames (fast path,
 * 12-byte or 16-byte header) and PNG fallback — into software `ARGB_8888` bitmaps.
 */
object ScreencapDecoder {

    private const val PIXEL_FORMAT_RGBA_8888 = 1
    private const val MAX_DIMENSION_PX = 16384

    data class RawHeader(
        val width: Int,
        val height: Int,
        val format: Int,
        val pixelOffset: Int
    )

    internal fun parseHeader(bytes: ByteArray, length: Int = bytes.size): RawHeader? {
        if (length < 12 || bytes.size < length) return null
        val w = readLeInt(bytes, 0)
        val h = readLeInt(bytes, 4)
        val format = readLeInt(bytes, 8)
        if (w !in 1..MAX_DIMENSION_PX || h !in 1..MAX_DIMENSION_PX) return null
        if (format != PIXEL_FORMAT_RGBA_8888) return null

        val pixelBytesLong = w.toLong() * h.toLong() * 4L
        if (pixelBytesLong <= 0L || pixelBytesLong > Int.MAX_VALUE - 32L) return null
        val pixelBytes = pixelBytesLong.toInt()

        if (length >= 16 && length.toLong() == pixelBytesLong + 16L) {
            return RawHeader(w, h, format, pixelOffset = 16)
        }
        if (length.toLong() == pixelBytesLong + 12L) {
            return RawHeader(w, h, format, pixelOffset = 12)
        }
        // Fallback when raw dump includes a 16-byte header plus trailing metadata/alignment
        if (length >= 16 + pixelBytes) {
            val colorspace = readLeInt(bytes, 12)
            if (colorspace in 0..32) {
                return RawHeader(w, h, format, pixelOffset = 16)
            }
        }
        return null
    }

    internal fun isPng(bytes: ByteArray, length: Int = bytes.size): Boolean {
        if (length < 8 || bytes.size < 8) return false
        return bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()
    }

    fun decodeRawOrPng(input: InputStream): Bitmap? {
        val baos = ByteArrayOutputStream(16 * 1024 * 1024)
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            baos.write(buf, 0, n)
        }
        return decodeRawOrPng(baos.toByteArray())
    }

    fun decodeRawOrPng(bytes: ByteArray): Bitmap? {
        if (bytes.isEmpty()) return null
        if (isPng(bytes)) {
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = false
            }
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }
        val header = parseHeader(bytes) ?: return null
        val pixelBytes = header.width * header.height * 4
        if (header.pixelOffset + pixelBytes > bytes.size) return null
        val bitmap = Bitmap.createBitmap(header.width, header.height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(bytes, header.pixelOffset, pixelBytes))
        return bitmap
    }

    private fun readLeInt(b: ByteArray, offset: Int): Int =
        (b[offset].toInt() and 0xFF) or
            ((b[offset + 1].toInt() and 0xFF) shl 8) or
            ((b[offset + 2].toInt() and 0xFF) shl 16) or
            ((b[offset + 3].toInt() and 0xFF) shl 24)
}
