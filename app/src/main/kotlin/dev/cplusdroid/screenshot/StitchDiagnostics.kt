package dev.cplusdroid.screenshot

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Optional on-demand diagnostic logger for stitch sessions.
 * Writes the latest session summary to `cacheDir/last_stitch_report.txt`
 * when enabled in [AppPrefs].
 */
object StitchDiagnostics {

    private const val TAG = "StitchDiagnostics"
    private const val REPORT_FILE = "last_stitch_report.txt"
    private const val MAX_EVENTS = 160

    @Volatile
    private var lastReport: String = ""

    class Session(
        private val appContext: Context,
        mode: CaptureMode,
        speed: AppPrefs.ScrollSpeed,
        screenW: Int,
        screenH: Int,
        windowCrop: CaptureGeometryMath.IntRect?,
        trimBars: Boolean
    ) {
        private val startMs = SystemClock.uptimeMillis()
        private val lines = ArrayList<String>(32)
        private val lock = Any()

        init {
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            lines.add("ScrollCapture Diagnostic Report ($ts)")
            lines.add("Device: ${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT})")
            lines.add(
                "Config: screen=${screenW}x$screenH mode=$mode speed=$speed " +
                    "windowCrop=${windowCrop ?: "full"} trimBars=$trimBars"
            )
            lines.add("--- Events ---")
        }

        fun recordFrame(
            frameIndex: Int,
            result: ScrollStitcher.OfferResult,
            deltaY: Int = 0,
            cutY: Int = 0,
            score: Double = 0.0,
            totalH: Int = 0,
            note: String? = null
        ) {
            val dt = SystemClock.uptimeMillis() - startMs
            val msg = buildString {
                append("+${dt}ms frame=$frameIndex res=$result")
                if (deltaY != 0 || cutY != 0) {
                    append(" deltaY=$deltaY cutY=$cutY score=${"%.2f".format(Locale.US, score)}")
                }
                if (totalH > 0) append(" totalH=$totalH")
                if (!note.isNullOrEmpty()) append(" [$note]")
            }
            synchronized(lock) {
                if (lines.size < MAX_EVENTS) {
                    lines.add(msg)
                }
            }
        }

        fun finish(cancelled: Boolean, finalWidth: Int, finalHeight: Int, frameCount: Int) {
            val dt = SystemClock.uptimeMillis() - startMs
            val text = synchronized(lock) {
                lines.add("--- Summary ---")
                lines.add(
                    "duration=${dt}ms cancelled=$cancelled frames=$frameCount " +
                        "output=${finalWidth}x$finalHeight"
                )
                lines.joinToString("\n")
            }
            lastReport = text
            try {
                File(appContext.cacheDir, REPORT_FILE).writeText(text)
            } catch (t: Throwable) {
                Log.w(TAG, "failed to persist diagnostic report", t)
            }
        }
    }

    fun hasReport(context: Context): Boolean {
        if (lastReport.isNotEmpty()) return true
        return File(context.cacheDir, REPORT_FILE).exists()
    }

    fun readReport(context: Context): String {
        if (lastReport.isNotEmpty()) return lastReport
        val file = File(context.cacheDir, REPORT_FILE)
        return if (file.exists()) file.readText() else ""
    }

    fun getReportShareUri(context: Context): Uri? {
        val file = File(context.cacheDir, REPORT_FILE)
        if (!file.exists()) return null
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }
}
