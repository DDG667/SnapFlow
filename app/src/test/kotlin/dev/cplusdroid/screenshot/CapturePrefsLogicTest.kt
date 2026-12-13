package dev.cplusdroid.screenshot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CapturePrefsLogicTest {

    @Test
    fun parsesTileTapActionWithFullDefault() {
        assertEquals(AppPrefs.TileTapAction.FULL, AppPrefs.parseTileTapAction(null))
        assertEquals(AppPrefs.TileTapAction.FULL, AppPrefs.parseTileTapAction("UNKNOWN"))
        assertEquals(AppPrefs.TileTapAction.SCROLL, AppPrefs.parseTileTapAction("SCROLL"))
        assertEquals(AppPrefs.TileTapAction.REGION, AppPrefs.parseTileTapAction("REGION"))
        assertEquals(AppPrefs.TileTapAction.CHOOSER, AppPrefs.parseTileTapAction("CHOOSER"))
    }

    @Test
    fun parsesBackendModeWithAutoDefault() {
        assertEquals(AppPrefs.CaptureBackendMode.AUTO, AppPrefs.parseBackendMode(null))
        assertEquals(AppPrefs.CaptureBackendMode.AUTO, AppPrefs.parseBackendMode("INVALID"))
        assertEquals(AppPrefs.CaptureBackendMode.ACCESSIBILITY, AppPrefs.parseBackendMode("ACCESSIBILITY"))
        assertEquals(AppPrefs.CaptureBackendMode.SHIZUKU, AppPrefs.parseBackendMode("SHIZUKU"))
        assertEquals(AppPrefs.CaptureBackendMode.ROOT, AppPrefs.parseBackendMode("ROOT"))
    }

    @Test
    fun selectsBackendRespectingModeAndPriority() {
        // AUTO prefers Accessibility -> Shizuku -> Root
        assertEquals(
            "a11y",
            CaptureBackendManager.selectBackendForMode(
                AppPrefs.CaptureBackendMode.AUTO,
                accessibilityReady = true,
                shizukuReady = true,
                rootReady = true,
                accessibility = "a11y",
                shizuku = "shizuku",
                root = "root"
            )
        )
        assertEquals(
            "shizuku",
            CaptureBackendManager.selectBackendForMode(
                AppPrefs.CaptureBackendMode.AUTO,
                accessibilityReady = false,
                shizukuReady = true,
                rootReady = true,
                accessibility = "a11y",
                shizuku = "shizuku",
                root = "root"
            )
        )
        assertEquals(
            "root",
            CaptureBackendManager.selectBackendForMode(
                AppPrefs.CaptureBackendMode.AUTO,
                accessibilityReady = false,
                shizukuReady = false,
                rootReady = true,
                accessibility = "a11y",
                shizuku = "shizuku",
                root = "root"
            )
        )
        assertNull(
            CaptureBackendManager.selectBackendForMode(
                AppPrefs.CaptureBackendMode.ROOT,
                accessibilityReady = true,
                shizukuReady = true,
                rootReady = false,
                accessibility = "a11y",
                shizuku = "shizuku",
                root = "root"
            )
        )
    }
}
