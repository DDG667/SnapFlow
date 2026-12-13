package dev.cplusdroid.screenshot

import android.content.Context
import android.graphics.Bitmap

/**
 * Centralized preferences store for capture behavior, UI options, and export settings.
 * Preserves existing `long_screenshot` preference keys for backwards compatibility.
 */
object AppPrefs {

    private const val PREFS = "long_screenshot"
    private const val KEY_AUTO = "auto_scroll"
    private const val KEY_DIRECT_SAVE = "direct_save"
    private const val KEY_SCROLL_SPEED = "scroll_speed"
    private const val KEY_TRIM_SYSTEM_BARS = "trim_system_bars"
    private const val KEY_EXPORT_FORMAT = "export_format"
    private const val KEY_EXPORT_QUALITY = "export_quality"
    private const val KEY_SCREENSHOT_ASSIST = "screenshot_assist"
    private const val KEY_DIAGNOSTICS = "diagnostics_enabled"
    private const val KEY_OVERLAY_DOCK_TOP = "overlay_dock_top"
    private const val KEY_PEN_COLOR = "pen_color"
    private const val KEY_PEN_WIDTH_LEVEL = "pen_width_level"
    private const val KEY_MOSAIC_MODE = "mosaic_mode"
    private const val KEY_MOSAIC_INTENSITY = "mosaic_intensity"
    private const val KEY_MOSAIC_BRUSH_LEVEL = "mosaic_brush_level"
    private const val KEY_ANNOTATE_MODE = "annotate_mode"
    private const val KEY_AUTO_FINISH_BOTTOM = "auto_finish_bottom"
    private const val KEY_SAVE_SUBDIR = "save_subdir"
    private const val KEY_DELAY_SECONDS = "delay_seconds"
    private const val KEY_TILE_TAP_ACTION = "tile_tap_action"
    private const val KEY_BACKEND_MODE = "capture_backend_mode"
    private const val KEY_ROOT_AUTHORIZED = "root_authorized"

    enum class TileTapAction {
        FULL,
        SCROLL,
        REGION,
        CHOOSER
    }

    enum class CaptureBackendMode {
        AUTO,
        ACCESSIBILITY,
        SHIZUKU,
        ROOT
    }

    enum class ScrollSpeed(
        val glideMs: Long,
        val spanFraction: Float,
        val sampleIntervalMs: Long,
        val holdMs: Long
    ) {
        SLOW(glideMs = 1250L, spanFraction = 0.36f, sampleIntervalMs = 420L, holdMs = 140L),
        BALANCED(glideMs = 950L, spanFraction = 0.46f, sampleIntervalMs = 380L, holdMs = 120L),
        FAST(glideMs = 700L, spanFraction = 0.56f, sampleIntervalMs = 360L, holdMs = 100L)
    }

    enum class ExportFormat(
        val ext: String,
        val mimeType: String,
        val compressFormat: Bitmap.CompressFormat
    ) {
        PNG("png", "image/png", Bitmap.CompressFormat.PNG),
        WEBP("webp", "image/webp", Bitmap.CompressFormat.WEBP_LOSSY),
        JPEG("jpg", "image/jpeg", Bitmap.CompressFormat.JPEG)
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isAuto(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO, false)

    fun setAuto(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO, enabled).apply()
    }

    fun isDirectSave(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DIRECT_SAVE, false)

    fun setDirectSave(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DIRECT_SAVE, enabled).apply()
    }

    fun getScrollSpeed(context: Context): ScrollSpeed {
        val raw = prefs(context).getString(KEY_SCROLL_SPEED, null)
        return ScrollSpeed.entries.firstOrNull { it.name == raw } ?: ScrollSpeed.BALANCED
    }

    fun setScrollSpeed(context: Context, speed: ScrollSpeed) {
        prefs(context).edit().putString(KEY_SCROLL_SPEED, speed.name).apply()
    }

    fun isTrimSystemBars(context: Context): Boolean =
        prefs(context).getBoolean(KEY_TRIM_SYSTEM_BARS, true)

    fun setTrimSystemBars(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_TRIM_SYSTEM_BARS, enabled).apply()
    }

    fun getExportFormat(context: Context): ExportFormat {
        val raw = prefs(context).getString(KEY_EXPORT_FORMAT, null)
        return ExportFormat.entries.firstOrNull { it.name == raw } ?: ExportFormat.PNG
    }

    fun setExportFormat(context: Context, format: ExportFormat) {
        prefs(context).edit().putString(KEY_EXPORT_FORMAT, format.name).apply()
    }

    fun getExportQuality(context: Context): Int =
        prefs(context).getInt(KEY_EXPORT_QUALITY, 92).coerceIn(60, 100)

    fun setExportQuality(context: Context, quality: Int) {
        prefs(context).edit().putInt(KEY_EXPORT_QUALITY, quality.coerceIn(60, 100)).apply()
    }

    fun isScreenshotAssistEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SCREENSHOT_ASSIST, false)

    fun setScreenshotAssistEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SCREENSHOT_ASSIST, enabled).apply()
    }

    fun isDiagnosticsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DIAGNOSTICS, false)

    fun setDiagnosticsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DIAGNOSTICS, enabled).apply()
    }

    fun isOverlayDockTop(context: Context): Boolean =
        prefs(context).getBoolean(KEY_OVERLAY_DOCK_TOP, false)

    fun setOverlayDockTop(context: Context, top: Boolean) {
        prefs(context).edit().putBoolean(KEY_OVERLAY_DOCK_TOP, top).apply()
    }

    fun getPenColor(context: Context, defaultColor: Int): Int {
        if (!prefs(context).contains(KEY_PEN_COLOR)) return defaultColor
        return (0xFF000000.toInt()) or (prefs(context).getInt(KEY_PEN_COLOR, defaultColor) and 0x00FFFFFF)
    }

    fun setPenColor(context: Context, color: Int) {
        val opaque = (0xFF000000.toInt()) or (color and 0x00FFFFFF)
        prefs(context).edit().putInt(KEY_PEN_COLOR, opaque).apply()
    }

    fun getPenWidthLevel(context: Context): Int =
        prefs(context).getInt(KEY_PEN_WIDTH_LEVEL, ImageEditor.DEFAULT_WIDTH_LEVEL)
            .coerceIn(ImageEditor.MIN_WIDTH_LEVEL, ImageEditor.MAX_WIDTH_LEVEL)

    fun setPenWidthLevel(context: Context, level: Int) {
        prefs(context).edit()
            .putInt(KEY_PEN_WIDTH_LEVEL, level.coerceIn(ImageEditor.MIN_WIDTH_LEVEL, ImageEditor.MAX_WIDTH_LEVEL))
            .apply()
    }

    fun getMosaicMode(context: Context): ImageEditor.MosaicMode {
        val raw = prefs(context).getString(KEY_MOSAIC_MODE, null)
        return ImageEditor.MosaicMode.entries.firstOrNull { it.name == raw } ?: ImageEditor.MosaicMode.BRUSH
    }

    fun setMosaicMode(context: Context, mode: ImageEditor.MosaicMode) {
        prefs(context).edit().putString(KEY_MOSAIC_MODE, mode.name).apply()
    }

    fun getMosaicIntensity(context: Context): Int =
        prefs(context).getInt(KEY_MOSAIC_INTENSITY, ImageEditor.DEFAULT_MOSAIC_INTENSITY)
            .coerceIn(ImageEditor.MIN_MOSAIC_INTENSITY, ImageEditor.MAX_MOSAIC_INTENSITY)

    fun setMosaicIntensity(context: Context, intensity: Int) {
        prefs(context).edit()
            .putInt(KEY_MOSAIC_INTENSITY, intensity.coerceIn(ImageEditor.MIN_MOSAIC_INTENSITY, ImageEditor.MAX_MOSAIC_INTENSITY))
            .apply()
    }

    fun getMosaicBrushLevel(context: Context): Int =
        prefs(context).getInt(KEY_MOSAIC_BRUSH_LEVEL, ImageEditor.DEFAULT_MOSAIC_BRUSH_LEVEL)
            .coerceIn(ImageEditor.MIN_MOSAIC_BRUSH_LEVEL, ImageEditor.MAX_MOSAIC_BRUSH_LEVEL)

    fun setMosaicBrushLevel(context: Context, level: Int) {
        prefs(context).edit()
            .putInt(KEY_MOSAIC_BRUSH_LEVEL, level.coerceIn(ImageEditor.MIN_MOSAIC_BRUSH_LEVEL, ImageEditor.MAX_MOSAIC_BRUSH_LEVEL))
            .apply()
    }

    fun getAnnotateMode(context: Context): ImageEditor.AnnotateMode {
        val raw = prefs(context).getString(KEY_ANNOTATE_MODE, null)
        return ImageEditor.AnnotateMode.entries.firstOrNull { it.name == raw } ?: ImageEditor.AnnotateMode.PEN
    }

    fun setAnnotateMode(context: Context, mode: ImageEditor.AnnotateMode) {
        prefs(context).edit().putString(KEY_ANNOTATE_MODE, mode.name).apply()
    }

    fun isAutoFinishOnBottom(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_FINISH_BOTTOM, false)

    fun setAutoFinishOnBottom(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_FINISH_BOTTOM, enabled).apply()
    }

    fun getSaveSubdir(context: Context): String {
        val raw = prefs(context).getString(KEY_SAVE_SUBDIR, null) ?: return "Screenshots"
        return CaptureGeometryMath.sanitizeSubdirName(raw)
    }

    fun setSaveSubdir(context: Context, raw: String) {
        val clean = CaptureGeometryMath.sanitizeSubdirName(raw)
        prefs(context).edit().putString(KEY_SAVE_SUBDIR, clean).apply()
    }

    fun getDelaySeconds(context: Context): Int {
        return when (prefs(context).getInt(KEY_DELAY_SECONDS, 0)) {
            3 -> 3
            5 -> 5
            else -> 0
        }
    }

    fun setDelaySeconds(context: Context, seconds: Int) {
        val valid = when (seconds) {
            3 -> 3
            5 -> 5
            else -> 0
        }
        prefs(context).edit().putInt(KEY_DELAY_SECONDS, valid).apply()
    }

    fun getTileTapAction(context: Context): TileTapAction =
        parseTileTapAction(prefs(context).getString(KEY_TILE_TAP_ACTION, null))

    fun setTileTapAction(context: Context, action: TileTapAction) {
        prefs(context).edit().putString(KEY_TILE_TAP_ACTION, action.name).apply()
    }

    fun getBackendMode(context: Context): CaptureBackendMode =
        parseBackendMode(prefs(context).getString(KEY_BACKEND_MODE, null))

    fun setBackendMode(context: Context, mode: CaptureBackendMode) {
        prefs(context).edit().putString(KEY_BACKEND_MODE, mode.name).apply()
    }

    fun isRootAuthorized(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ROOT_AUTHORIZED, false)

    fun setRootAuthorized(context: Context, authorized: Boolean) {
        prefs(context).edit().putBoolean(KEY_ROOT_AUTHORIZED, authorized).apply()
    }

    internal fun parseTileTapAction(raw: String?): TileTapAction =
        TileTapAction.entries.firstOrNull { it.name == raw } ?: TileTapAction.FULL

    internal fun parseBackendMode(raw: String?): CaptureBackendMode =
        CaptureBackendMode.entries.firstOrNull { it.name == raw } ?: CaptureBackendMode.AUTO
}
