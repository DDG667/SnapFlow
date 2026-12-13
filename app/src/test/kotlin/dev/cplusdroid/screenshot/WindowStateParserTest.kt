package dev.cplusdroid.screenshot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowStateParserTest {

    @Test
    fun detectsShadeAndStatusBarFocus() {
        assertTrue(WindowStateParser.isShadeOpen("  mCurrentFocus=Window{e248030 u0 NotificationShade}"))
        assertTrue(WindowStateParser.isShadeOpen("  mCurrentFocus=Window{997ffe1 u0 StatusBar}"))
        assertTrue(WindowStateParser.isShadeOpen("  mCurrentFocus=null"))
        assertTrue(WindowStateParser.isShadeOpen("empty output without focus"))
        assertFalse(WindowStateParser.isShadeOpen("  mCurrentFocus=Window{971b57a u0 com.tencent.mobileqq/com.tencent.mobileqq.activity.SplashActivity}"))
    }

    @Test
    fun parsesSplitScreenBoundsFromAndroid16Dumpsys() {
        val dump = """
            mCurrentFocus=Window{abc1234 u0 com.example.reader/.MainActivity}
            mFocusedApp=ActivityRecord{999 u0 com.example.reader/.MainActivity t12}
              Window #4 Window{e248030 u0 NotificationShade}:
                Frames: parent=[0,0][1264,2780] display=[0,0][1264,2780] frame=[0,0][1264,2780]
              Window #8 Window{abc1234 u0 com.example.reader/.MainActivity}:
                Frames: parent=[0,0][1264,2780] display=[0,120][1264,2780] frame=[0,120][1264,1420] last=[0,120][1264,1420]
        """.trimIndent()

        val bounds = WindowStateParser.parseFocusedWindowBounds(
            dumpsysOutput = dump,
            screenW = 1264,
            screenH = 2780,
            ownPackage = "dev.cplusdroid.screenshot"
        )
        assertNotNull(bounds)
        assertEquals(CaptureGeometryMath.IntRect(0, 120, 1264, 1420), bounds)
    }

    @Test
    fun skipsOwnAppAndFullscreenWindows() {
        val ownDump = """
            mCurrentFocus=Window{4e55862 u0 dev.cplusdroid.screenshot/dev.cplusdroid.screenshot.MainActivity}
              Window #8 Window{4e55862 u0 dev.cplusdroid.screenshot/dev.cplusdroid.screenshot.MainActivity}:
                Frames: parent=[0,0][1264,2780] display=[0,0][1264,2780] frame=[0,120][1264,1420]
        """.trimIndent()
        assertNull(WindowStateParser.parseFocusedWindowBounds(ownDump, 1264, 2780, "dev.cplusdroid.screenshot"))

        val fullDump = """
            mCurrentFocus=Window{1122334 u0 org.mozilla.fenix/.App}
              Window #8 Window{1122334 u0 org.mozilla.fenix/.App}:
                Frames: parent=[0,0][1264,2780] display=[0,0][1264,2780] frame=[0,0][1264,2780]
        """.trimIndent()
        assertNull(WindowStateParser.parseFocusedWindowBounds(fullDump, 1264, 2780, "dev.cplusdroid.screenshot"))
    }
}
