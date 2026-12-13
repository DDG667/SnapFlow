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

    @Test
    fun parseStreamHeaderSupports16And12ByteHeadersAndRejectsPngOrInvalid() {
        val h16 = ByteArray(16)
        ByteBuffer.wrap(h16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(1264)
            .putInt(2780)
            .putInt(1) // RGBA_8888
            .putInt(1) // sRGB colorspace
        val parsed16 = ScreencapDecoder.parseStreamHeader(h16, 16)
        assertNotNull(parsed16)
        assertEquals(1264, parsed16!!.width)
        assertEquals(2780, parsed16.height)
        assertEquals(16, parsed16.headerBytes)

        // Legacy 12-byte header followed by an opaque white RGBA pixel (-1 int32, outside 0..32)
        val h12 = ByteArray(16)
        ByteBuffer.wrap(h12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(720)
            .putInt(1280)
            .putInt(1)
            .putInt(-1)
        val parsed12 = ScreencapDecoder.parseStreamHeader(h12, 16)
        assertNotNull(parsed12)
        assertEquals(720, parsed12!!.width)
        assertEquals(1280, parsed12.height)
        assertEquals(12, parsed12.headerBytes)

        val png = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0, 0, 0, 13, 0x49, 0x48, 0x44, 0x52
        )
        assertNull(ScreencapDecoder.parseStreamHeader(png, 16))

        val badDim = ByteArray(16)
        ByteBuffer.wrap(badDim).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0)
            .putInt(100)
            .putInt(1)
            .putInt(1)
        assertNull(ScreencapDecoder.parseStreamHeader(badDim, 16))
    }
}
