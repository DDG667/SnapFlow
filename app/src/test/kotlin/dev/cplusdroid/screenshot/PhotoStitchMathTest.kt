package dev.cplusdroid.screenshot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoStitchMathTest {

    @Test
    fun emptyInputsReturnNull() {
        assertNull(PhotoStitchMath.computeLayout(emptyList(), isVertical = true, spacing = 8, maxEdge = 1440))
    }

    @Test
    fun verticalLayoutScalesUniformWidthAndAddsSpacing() {
        val layout = PhotoStitchMath.computeLayout(
            sizes = listOf(1000 to 500, 2000 to 1000),
            isVertical = true,
            spacing = 10,
            maxEdge = 1440
        )
        assertNotNull(layout)
        layout!!
        assertEquals(1020, layout.outWidth)
        assertEquals(1030, layout.outHeight)
        assertEquals(2, layout.cells.size)
        assertEquals(PhotoStitchMath.StitchCell(10, 10, 1010, 510), layout.cells[0])
        assertEquals(PhotoStitchMath.StitchCell(10, 520, 1010, 1020), layout.cells[1])
    }

    @Test
    fun horizontalLayoutScalesUniformHeightAndAddsSpacing() {
        val layout = PhotoStitchMath.computeLayout(
            sizes = listOf(400 to 800, 600 to 1600),
            isVertical = false,
            spacing = 12,
            maxEdge = 1440
        )
        assertNotNull(layout)
        layout!!
        assertEquals(824, layout.outHeight)
        assertEquals(400 + 300 + 36, layout.outWidth)
        assertEquals(PhotoStitchMath.StitchCell(12, 12, 412, 812), layout.cells[0])
        assertEquals(PhotoStitchMath.StitchCell(424, 12, 724, 812), layout.cells[1])
    }

    @Test
    fun excessiveTotalDimensionClampsToMaxCap() {
        val layout = PhotoStitchMath.computeLayout(
            sizes = List(10) { 1000 to 5000 },
            isVertical = true,
            spacing = 20,
            maxEdge = 1440,
            maxTotalDim = 36000
        )
        assertNotNull(layout)
        assertTrue(layout!!.outHeight <= 36000)
    }
}
