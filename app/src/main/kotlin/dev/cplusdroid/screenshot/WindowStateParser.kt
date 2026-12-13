package dev.cplusdroid.screenshot

/**
 * Pure-Kotlin parser for `dumpsys window displays` / `dumpsys window windows` output used
 * by Shizuku & Root backends to detect Quick Settings shade dismissal and split-screen bounds.
 */
object WindowStateParser {

    private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    private val FOCUS_LINE_REGEX = Regex("""mCurrentFocus=Window\{([^}]+)\}""")
    private val FRAME_REGEX = Regex("""frame=\[(\d+),(\d+)\]\[(\d+),(\d+)\]""")

    fun parseFocusLine(dumpsysOutput: String): String? =
        FOCUS_LINE_REGEX.find(dumpsysOutput)?.groupValues?.getOrNull(1)?.trim()

    fun isShadeOpen(dumpsysOutput: String): Boolean {
        val focus = parseFocusLine(dumpsysOutput) ?: return true
        if (focus.isBlank() || focus == "null") return true
        return focus.contains("NotificationShade", ignoreCase = true) ||
            focus.contains("QuickSettings", ignoreCase = true) ||
            focus.contains("StatusBar", ignoreCase = true) ||
            focus.contains(SYSTEM_UI_PACKAGE)
    }

    fun parseFocusedWindowBounds(
        dumpsysOutput: String,
        screenW: Int,
        screenH: Int,
        ownPackage: String
    ): CaptureGeometryMath.IntRect? {
        val focus = parseFocusLine(dumpsysOutput) ?: return null
        if (focus.isBlank() || focus == "null") return null
        if ((ownPackage.isNotBlank() && focus.contains(ownPackage)) ||
            focus.contains(SYSTEM_UI_PACKAGE) ||
            focus.contains("NotificationShade", ignoreCase = true)
        ) {
            return null
        }

        val token = focus.substringBefore(' ').trim()
        if (token.isEmpty()) return null

        val entryMatch = Regex("""Window\s+#\d+\s+Window\{${Regex.escape(token)}\b""")
            .find(dumpsysOutput) ?: return null
        val startIdx = entryMatch.range.first

        val nextWinIdx = dumpsysOutput.indexOf("\n  Window #", startIdx + entryMatch.value.length)
        val block = if (nextWinIdx > startIdx) {
            dumpsysOutput.substring(startIdx, nextWinIdx)
        } else {
            dumpsysOutput.substring(startIdx)
        }

        val frameMatch = FRAME_REGEX.find(block) ?: return null
        val raw = CaptureGeometryMath.IntRect(
            left = frameMatch.groupValues[1].toInt(),
            top = frameMatch.groupValues[2].toInt(),
            right = frameMatch.groupValues[3].toInt(),
            bottom = frameMatch.groupValues[4].toInt()
        )
        return CaptureGeometryMath.resolveWindowCrop(screenW, screenH, raw)
    }
}
