package dev.cplusdroid.screenshot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureGeometryMathTest {

    @Test
    fun resolveWindowCrop_returnsNullForFullScreenAndTinyPopups() {
        assertNull(CaptureGeometryMath.resolveWindowCrop(1264, 2780, null))
        assertNull(
            CaptureGeometryMath.resolveWindowCrop(
                1264, 2780,
                CaptureGeometryMath.IntRect(0, 0, 1264, 2780)
            )
        )
        assertNull(
            CaptureGeometryMath.resolveWindowCrop(
                1264, 2780,
                CaptureGeometryMath.IntRect(0, 0, 200, 200)
            )
        )
    }

    @Test
    fun resolveWindowCrop_clampsSplitScreenWindowCleanly() {
        val crop = CaptureGeometryMath.resolveWindowCrop(
            1264, 2780,
            CaptureGeometryMath.IntRect(-10, 120, 1270, 1450)
        )
        assertEquals(CaptureGeometryMath.IntRect(0, 120, 1264, 1450), crop)
    }

    @Test
    fun computeTrimRect_respectsMinHeightFloor() {
        val trimmed = CaptureGeometryMath.computeTrimRect(
            imageW = 1264,
            imageH = 5000,
            trimTopPx = 110,
            trimBottomPx = 70
        )
        assertEquals(CaptureGeometryMath.IntRect(0, 110, 1264, 4930), trimmed)

        val shortTrimmed = CaptureGeometryMath.computeTrimRect(
            imageW = 500,
            imageH = 200,
            trimTopPx = 120,
            trimBottomPx = 120,
            minHeightPx = 160
        )
        assertTrue(shortTrimmed.height >= 160)
    }

    @Test
    fun computePageSlices_coversWholeHeightEvenlyWithoutOrphans() {
        val single = CaptureGeometryMath.computePageSlices(totalHeight = 3200, pageHeight = 2500)
        assertEquals(listOf(0 until 3200), single)

        val multi = CaptureGeometryMath.computePageSlices(totalHeight = 8100, pageHeight = 2500)
        assertEquals(4, multi.size)
        assertEquals(0, multi.first().first)
        assertEquals(8099, multi.last().last)
        for (i in 1 until multi.size) {
            assertEquals(multi[i - 1].last + 1, multi[i].first)
        }
    }

    @Test
    fun clampRegionRect_enforcesBoundsAndAspectRatio() {
        val clampedSquare = CaptureGeometryMath.clampRegionRect(
            CaptureGeometryMath.IntRect(-50, 100, 600, 400),
            maxW = 1000,
            maxH = 2000,
            minSize = 64,
            aspectRatio = 1f
        )
        assertTrue(clampedSquare.left >= 0 && clampedSquare.right <= 1000)
        assertTrue(clampedSquare.top >= 0 && clampedSquare.bottom <= 2000)
        assertEquals(clampedSquare.width, clampedSquare.height)

        val clampedWide = CaptureGeometryMath.clampRegionRect(
            CaptureGeometryMath.IntRect(100, 200, 900, 1000),
            maxW = 1000,
            maxH = 2000,
            minSize = 64,
            aspectRatio = 16f / 9f
        )
        val ratio = clampedWide.width.toFloat() / clampedWide.height.toFloat()
        assertTrue("Expected ~1.78 ratio, got $ratio", kotlin.math.abs(ratio - 16f / 9f) < 0.03f)
    }

    @Test
    fun sanitizeSubdirName_cleansPathSeparatorsAndBlankInputs() {
        assertEquals("Screenshots", CaptureGeometryMath.sanitizeSubdirName("   "))
        assertEquals("Screenshots", CaptureGeometryMath.sanitizeSubdirName("///..."))
        assertEquals("My Captures", CaptureGeometryMath.sanitizeSubdirName(" /My\\:*?   Captures/ "))
    }

    @Test
    fun customPageSlices_respectsOrderAndMinSliceFloor() {
        val cuts = CaptureGeometryMath.defaultCutFractions(totalHeight = 8100, pageHeight = 2500)
        assertEquals(3, cuts.size)

        val custom = CaptureGeometryMath.computeCustomPageSlices(
            totalHeight = 4000,
            cutFractions = listOf(0.8f, 0.25f, 0.26f, 0.99f),
            minSlicePx = 200
        )
        assertEquals(3, custom.size)
        assertEquals(0 until 1000, custom[0])
        assertEquals(1000 until 3200, custom[1])
        assertEquals(3200 until 4000, custom[2])
    }

    @Test
    fun computeBeautifyCanvasSize_addsPaddingWithinHeightCap() {
        val (w, h) = CaptureGeometryMath.computeBeautifyCanvasSize(1000, 2000, 0.05f)
        assertEquals(1100, w)
        assertEquals(2100, h)

        val (_, cappedH) = CaptureGeometryMath.computeBeautifyCanvasSize(1000, 35990, 0.1f)
        assertEquals(36000, cappedH)
    }
}
