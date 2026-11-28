package dev.cplusdroid.screenshot

import org.junit.Assert.assertEquals
import org.junit.Test

class EditorGestureMathTest {

    @Test
    fun clampPanLocksOriginAtUnitZoomAndAllowsPanWhenZoomed() {
        assertEquals(0f, EditorGestureMath.clampPan(40f, 1000f, 1f), 0.001f)
        assertEquals(0f, EditorGestureMath.clampPan(-40f, 1000f, 1f), 0.001f)
        assertEquals(-500f, EditorGestureMath.clampPan(-500f, 1000f, 2f), 0.001f)
        assertEquals(-1000f, EditorGestureMath.clampPan(-1400f, 1000f, 2f), 0.001f)
    }

    @Test
    fun hitTestSplitLineSelectsNearestInsideRadius() {
        val cuts = listOf(0.25f, 0.50f, 0.75f)
        assertEquals(1, EditorGestureMath.hitTestSplitLine(cuts, 1015f, 2000f, 40f))
        assertEquals(0, EditorGestureMath.hitTestSplitLine(cuts, 490f, 2000f, 40f))
        assertEquals(-1, EditorGestureMath.hitTestSplitLine(cuts, 1250f, 2000f, 40f))
    }

    @Test
    fun hitTestMovableTargetPrefersTopmostAndExpandsForText() {
        val targets = listOf(
            EditorGestureMath.MovableTarget(index = 0, normX = 0.5f, normY = 0.5f, isText = false),
            EditorGestureMath.MovableTarget(index = 1, normX = 0.5f, normY = 0.5f, isText = true, textLength = 10)
        )
        assertEquals(1, EditorGestureMath.hitTestMovableTarget(targets, 0.51f, 0.50f, 1000f, 2000f, 30f))
        assertEquals(1, EditorGestureMath.hitTestMovableTarget(targets, 0.56f, 0.50f, 1000f, 2000f, 30f))
        assertEquals(-1, EditorGestureMath.hitTestMovableTarget(targets, 0.1f, 0.1f, 1000f, 2000f, 30f))
    }
}
