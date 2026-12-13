package dev.cplusdroid.screenshot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ScreencapDecoderTest {

    @Test
    fun parses16ByteHeaderCorrectly() {
        val w = 100
        val h = 200
        val total = 16 + w * h * 4
        val bytes = ByteArray(total)
        ByteBuffer.wrap(bytes, 0, 16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(w)
            .putInt(h)
            .putInt(1) // RGBA_8888
            .putInt(1) // sRGB colorspace

        val header = ScreencapDecoder.parseHeader(bytes)
        assertNotNull(header)
        assertEquals(100, header!!.width)
        assertEquals(200, header.height)
        assertEquals(16, header.pixelOffset)
    }

    @Test
    fun parses12ByteLegacyHeaderCorrectly() {
        val w = 64
        val h = 128
        val total = 12 + w * h * 4
        val bytes = ByteArray(total)
        ByteBuffer.wrap(bytes, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(w)
            .putInt(h)
            .putInt(1)

        val header = ScreencapDecoder.parseHeader(bytes)
        assertNotNull(header)
        assertEquals(64, header!!.width)
        assertEquals(128, header.height)
        assertEquals(12, header.pixelOffset)
    }

    @Test
    fun rejectsTruncatedOrUnsupportedFormat() {
        val truncated = ByteArray(100)
        ByteBuffer.wrap(truncated, 0, 16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(100)
            .putInt(200)
            .putInt(1)
            .putInt(1)
        assertNull(ScreencapDecoder.parseHeader(truncated))

        val badFormat = ByteArray(16 + 10 * 10 * 4)
        ByteBuffer.wrap(badFormat, 0, 16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(10)
            .putInt(10)
            .putInt(4) // RGB_565
            .putInt(0)
        assertNull(ScreencapDecoder.parseHeader(badFormat))
    }

    @Test
    fun detectsPngSignature() {
        val pngPrefix = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00)
        assertTrue(ScreencapDecoder.isPng(pngPrefix))
        assertFalse(ScreencapDecoder.isPng(ByteArray(16)))
    }
}
