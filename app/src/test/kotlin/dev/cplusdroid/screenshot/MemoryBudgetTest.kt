package dev.cplusdroid.screenshot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryBudgetTest {

    @Test
    fun abundantHeapReturnsFullScale() {
        val scale = MemoryBudget.computeSafeScale(
            width = 1264,
            height = 6000,
            freeHeapBytes = 512L * 1024 * 1024
        )
        assertEquals(1f, scale, 0.0001f)
    }

    @Test
    fun tightHeapDownscalesTallImageSafely() {
        val scale = MemoryBudget.computeSafeScale(
            width = 1440,
            height = 30000,
            freeHeapBytes = 64L * 1024 * 1024
        )
        assertTrue("Expected scale < 1f for 43M pixels on 64MB heap, got $scale", scale < 1f)
        assertTrue("Expected scale >= 0.15f, got $scale", scale >= 0.15f)
    }

    @Test
    fun hardMaxDimClampsExcessiveLength() {
        val scale = MemoryBudget.computeSafeScale(
            width = 1000,
            height = 72000,
            freeHeapBytes = 1024L * 1024 * 1024,
            hardMaxDim = 36000,
            maxPixelsCap = 200_000_000L
        )
        assertEquals(0.5f, scale, 0.001f)
    }

    @Test
    fun nonPositiveDimensionsDefaultToUnitScale() {
        assertEquals(1f, MemoryBudget.computeSafeScale(0, 1000, 128L * 1024 * 1024), 0.0001f)
        assertEquals(1f, MemoryBudget.computeSafeScale(1000, -5, 128L * 1024 * 1024), 0.0001f)
    }
}
