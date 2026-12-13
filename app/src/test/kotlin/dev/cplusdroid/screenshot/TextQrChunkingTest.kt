package dev.cplusdroid.screenshot

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextQrChunkingTest {

    @Test
    fun shortImageUsesSingleChunk() {
        val ranges = TextQrRecognizer.computeChunkRanges(totalHeight = 1500, chunkHeight = 2200, overlap = 160)
        assertEquals(listOf(0 until 1500), ranges)
    }

    @Test
    fun exactChunkHeightUsesSingleChunk() {
        val ranges = TextQrRecognizer.computeChunkRanges(totalHeight = 2200, chunkHeight = 2200, overlap = 160)
        assertEquals(listOf(0 until 2200), ranges)
    }

    @Test
    fun tallImageCoversFullHeightWithOverlap() {
        val totalH = 5400
        val chunkH = 2200
        val overlap = 160
        val ranges = TextQrRecognizer.computeChunkRanges(totalH, chunkH, overlap)
        assertEquals(0, ranges.first().first)
        assertEquals(totalH - 1, ranges.last().last)
        for (i in 0 until ranges.lastIndex) {
            assertTrue(
                "Adjacent chunks must overlap cleanly: ${ranges[i]} vs ${ranges[i + 1]}",
                ranges[i + 1].first <= ranges[i].last + 1
            )
            assertEquals(ranges[i].first + (chunkH - overlap), ranges[i + 1].first)
        }
    }

    @Test
    fun zeroOrNegativeHeightReturnsEmpty() {
        assertTrue(TextQrRecognizer.computeChunkRanges(0, 2200, 160).isEmpty())
        assertTrue(TextQrRecognizer.computeChunkRanges(-10, 2200, 160).isEmpty())
    }

    @Test
    fun byteArrayLuminanceSourceExtractsRowsMatrixAndCrop() {
        val plane = byteArrayOf(
            1, 2, 3, 4,
            5, 6, 7, 8,
            9, 10, 11, 12
        )
        val full = TextQrRecognizer.ByteArrayLuminanceSource(4, 3, plane)
        assertArrayEquals(byteArrayOf(5, 6, 7, 8), full.getRow(1, null))
        assertArrayEquals(plane, full.matrix)
        assertTrue(full.isCropSupported)

        val cropped = full.crop(1, 1, 2, 2)
        assertArrayEquals(byteArrayOf(6, 7), cropped.getRow(0, null))
        assertArrayEquals(byteArrayOf(10, 11), cropped.getRow(1, null))
        assertArrayEquals(byteArrayOf(6, 7, 10, 11), cropped.matrix)
    }
}
