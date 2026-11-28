package dev.cplusdroid.screenshot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoTouchGuardTest {

    @Test
    fun physicalTouch_switchesImmediatelyEvenWithinInjectedWindow() {
        val guard = AutoTouchGuard()
        guard.onInjectedDownSent(nowMs = 1000L)

        assertTrue(guard.shouldSwitchToManual(nowMs = 1010L, isRealPhysicalTouch = true))
        // Synthetic down expectation wasn't consumed by unrelated physical touch.
        assertFalse(guard.shouldSwitchToManual(nowMs = 1015L, isRealPhysicalTouch = false))
    }

    @Test
    fun singleMaskedInjectedEvent_isIgnoredAndConsumesExpectation() {
        val guard = AutoTouchGuard()
        guard.onInjectedDownSent(nowMs = 2000L)

        // First masked outside touch within window corresponds to our dispatchGesture ACTION_DOWN.
        assertFalse(guard.shouldSwitchToManual(nowMs = 2030L, isRealPhysicalTouch = false))
        // Any subsequent outside touch is a real user touch and switches immediately.
        assertTrue(guard.shouldSwitchToManual(nowMs = 2050L, isRealPhysicalTouch = false))
    }

    @Test
    fun maskedTouchAfterWindowOrAfterGestureEnd_switchesImmediately() {
        val guard = AutoTouchGuard()
        guard.onInjectedDownSent(nowMs = 3000L)
        assertTrue(
            guard.shouldSwitchToManual(
                nowMs = 3000L + AutoTouchGuard.INJECTED_DOWN_WINDOW_MS + 10L,
                isRealPhysicalTouch = false
            )
        )

        guard.onInjectedDownSent(nowMs = 4000L)
        guard.onInjectedGestureEnded()
        assertTrue(guard.shouldSwitchToManual(nowMs = 4010L, isRealPhysicalTouch = false))
    }

    @Test
    fun widthLevelToFrac_clampsAndIncreasesMonotonically() {
        val minFrac = ImageEditor.widthLevelToFrac(0)
        val midFrac = ImageEditor.widthLevelToFrac(ImageEditor.DEFAULT_WIDTH_LEVEL)
        val maxFrac = ImageEditor.widthLevelToFrac(99)

        assertEquals(ImageEditor.MIN_STROKE_FRAC, minFrac, 1e-6f)
        assertEquals(ImageEditor.MAX_STROKE_FRAC, maxFrac, 1e-6f)
        assertTrue(minFrac < midFrac && midFrac < maxFrac)
    }

    @Test
    fun mosaicBlockPx_scalesAndRespectsFloor() {
        val tiny = ImageEditor.mosaicBlockPx(imageWidthPx = 100, intensity = 1)
        val low = ImageEditor.mosaicBlockPx(imageWidthPx = 1264, intensity = 1)
        val mid = ImageEditor.mosaicBlockPx(imageWidthPx = 1264, intensity = 5)
        val high = ImageEditor.mosaicBlockPx(imageWidthPx = 1264, intensity = 10)
        val clampedHigh = ImageEditor.mosaicBlockPx(imageWidthPx = 1264, intensity = 99)

        assertTrue(tiny >= 6)
        assertTrue(low < mid && mid < high)
        assertEquals(high, clampedHigh)
    }

    @Test
    fun mosaicBrushLevelToFrac_clampsAndIncreasesMonotonically() {
        val minFrac = ImageEditor.mosaicBrushLevelToFrac(-5)
        val midFrac = ImageEditor.mosaicBrushLevelToFrac(ImageEditor.DEFAULT_MOSAIC_BRUSH_LEVEL)
        val maxFrac = ImageEditor.mosaicBrushLevelToFrac(100)

        assertEquals(ImageEditor.MIN_MOSAIC_BRUSH_FRAC, minFrac, 1e-6f)
        assertEquals(ImageEditor.MAX_MOSAIC_BRUSH_FRAC, maxFrac, 1e-6f)
        assertTrue(minFrac < midFrac && midFrac < maxFrac)
    }
}
