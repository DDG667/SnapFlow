package dev.cplusdroid.screenshot

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.ByteBuffer

/**
 * Decodes `/system/bin/screencap` output — both raw RGBA_8888 frames (streaming
 * zero-copy directly into an `ARGB_8888` [Bitmap] via [NativeStitchBridge] when
 * available, supporting 12-byte or 16-byte headers) and PNG fallback.
 */
object ScreencapDecoder {

    private const val PIXEL_FORMAT_RGBA_8888 = 1
    private const val MAX_DIMENSION_PX = 16384
    private const val STREAM_BUFFER_BYTES = 128 * 1024

    data class RawHeader(
        val width: Int,
        val height: Int,
        val format: Int,
        val pixelOffset: Int
    )

    internal data class StreamHeader(
        val width: Int,
        val height: Int,
        val headerBytes: Int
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

    internal fun parseStreamHeader(head: ByteArray, length: Int = head.size): StreamHeader? {
        if (length < 12 || head.size < length || isPng(head, length)) return null
        val w = readLeInt(head, 0)
        val h = readLeInt(head, 4)
        val format = readLeInt(head, 8)
        if (w !in 1..MAX_DIMENSION_PX || h !in 1..MAX_DIMENSION_PX) return null
        if (format != PIXEL_FORMAT_RGBA_8888) return null
        val pixelBytesLong = w.toLong() * h.toLong() * 4L
        if (pixelBytesLong <= 0L || pixelBytesLong > Int.MAX_VALUE - 32L) return null
        val headerBytes = if (length >= 16 && readLeInt(head, 12) in 0..32) 16 else 12
        return StreamHeader(w, h, headerBytes)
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
        val head = ByteArray(16)
        val read = readUpTo(input, head, 16)
        if (read < 8) return null

        if (isPng(head, read)) {
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = false
            }
            return SequenceInputStream(ByteArrayInputStream(head, 0, read), input).use { seq ->
                BitmapFactory.decodeStream(seq, null, opts)
            }
        }

        val header = parseStreamHeader(head, read) ?: return null
        val pixelBytes = header.width * header.height * 4
        val bitmap = Bitmap.createBitmap(header.width, header.height, Bitmap.Config.ARGB_8888)
        val leftover = (read - header.headerBytes).coerceAtLeast(0)

        if (NativeStitchBridge.isAvailable) {
            var dstOffset = 0
            if (leftover > 0) {
                val take = minOf(leftover, pixelBytes)
                if (!NativeStitchBridge.copyRgbaChunk(bitmap, head, header.headerBytes, take, 0)) {
                    bitmap.recycle()
                    return null
                }
                dstOffset += take
            }
            val chunk = ByteArray(STREAM_BUFFER_BYTES)
            while (dstOffset < pixelBytes) {
                val toRead = minOf(chunk.size, pixelBytes - dstOffset)
                val n = input.read(chunk, 0, toRead)
                if (n <= 0) break
                if (!NativeStitchBridge.copyRgbaChunk(bitmap, chunk, 0, n, dstOffset)) {
                    bitmap.recycle()
                    return null
                }
                dstOffset += n
            }
            if (dstOffset < pixelBytes) {
                bitmap.recycle()
                return null
            }
            // Drain any tiny trailing metadata bytes (up to 64 bytes) cleanly.
            var drained = 0
            while (drained < 64 && input.read(chunk, 0, minOf(chunk.size, 64 - drained)) > 0) {
                drained += 64
            }
            return bitmap
        }

        // Pure-Kotlin exact-allocation fallback when native library is unavailable.
        val pixels = ByteArray(pixelBytes)
        var offset = 0
        if (leftover > 0) {
            val take = minOf(leftover, pixelBytes)
            System.arraycopy(head, header.headerBytes, pixels, 0, take)
            offset = take
        }
        while (offset < pixelBytes) {
            val n = input.read(pixels, offset, pixelBytes - offset)
            if (n <= 0) break
            offset += n
        }
        if (offset < pixelBytes) {
            bitmap.recycle()
            return null
        }
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
        return bitmap
    }

    private fun readUpTo(input: InputStream, dst: ByteArray, target: Int): Int {
        var total = 0
        while (total < target) {
            val n = input.read(dst, total, target - total)
            if (n <= 0) break
            total += n
        }
        return total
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
