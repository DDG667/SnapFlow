package dev.cplusdroid.screenshot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.roundToLong

/**
 * [CaptureBackend] powered by `su` (Root): uses `/system/bin/screencap` for fast raw RGBA
 * captures and a persistent `app_process` (`PrivilegedRootMain`) helper for smooth 60 Hz
 * `TouchInjector` auto-scroll swipes with instant `CANCEL` interruption.
 */
object RootCaptureBackend : CaptureBackend {

    private const val TAG = "RootBackend"

    override val kind: BackendKind = BackendKind.ROOT
    override val overlayWindowType: Int = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    override val minShotIntervalMs: Long = 180L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val helperLock = Any()
    private val watchdogExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "root-watchdog").apply { isDaemon = true }
    }

    private var helperProcess: Process? = null
    private var helperWriter: BufferedWriter? = null
    private var helperReader: BufferedReader? = null

    fun probeAndAuthorize(context: Context): Boolean {
        val app = context.applicationContext
        val out = runSuCapture("id", timeoutSec = 4L)
        val granted = out != null && out.contains("uid=0")
        AppPrefs.setRootAuthorized(app, granted)
        if (granted) {
            ensureOverlayPermission(app)
        }
        CaptureBackendManager.notifyStatusChanged()
        return granted
    }

    override fun isReady(context: Context): Boolean {
        val app = context.applicationContext
        return AppPrefs.isRootAuthorized(app) && Settings.canDrawOverlays(app)
    }

    override fun ensureOverlayPermission(context: Context): Boolean {
        val app = context.applicationContext
        if (Settings.canDrawOverlays(app)) return true
        val safePkg = app.packageName.replace(Regex("[^a-zA-Z0-9._]"), "")
        runSuStatus("appops set $safePkg SYSTEM_ALERT_WINDOW allow", timeoutSec = 3L)
        return Settings.canDrawOverlays(app)
    }

    override fun isSystemShadeOpen(context: Context): Boolean {
        val dump = runSuCapture("dumpsys window displays", timeoutSec = 3L) ?: return false
        return WindowStateParser.isShadeOpen(dump)
    }

    override fun getActiveWindowBounds(context: Context, screenW: Int, screenH: Int): Rect? {
        val dump = runSuCapture(
            "dumpsys window displays; dumpsys window windows",
            timeoutSec = 4L
        ) ?: return null
        val r = WindowStateParser.parseFocusedWindowBounds(
            dumpsysOutput = dump,
            screenW = screenW,
            screenH = screenH,
            ownPackage = context.packageName
        ) ?: return null
        return Rect(r.left, r.top, r.right, r.bottom)
    }

    override fun findScrollableBounds(context: Context, screenW: Int, screenH: Int): Rect? = null

    override fun takeScreenshot(context: Context, onResult: (Bitmap?) -> Unit) {
        CaptureBackendManager.ioExecutor.execute {
            var proc: Process? = null
            var watchdog: java.util.concurrent.ScheduledFuture<*>? = null
            val bmp = try {
                val p = ProcessBuilder("su", "-c", "/system/bin/screencap")
                    .redirectErrorStream(false)
                    .start()
                proc = p
                watchdog = watchdogExecutor.schedule({
                    if (p.isAlive) {
                        Log.w(TAG, "Root screencap timed out; destroying process")
                        p.destroyForcibly()
                    }
                }, 6, TimeUnit.SECONDS)
                val decoded = p.inputStream.use { ScreencapDecoder.decodeRawOrPng(it) }
                val ok = p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
                if (!p.isAlive && ok) {
                    decoded
                } else {
                    if (p.isAlive) p.destroyForcibly()
                    decoded?.recycle()
                    null
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Root screencap failed", t)
                null
            } finally {
                watchdog?.cancel(false)
                proc?.let { if (it.isAlive) it.destroyForcibly() }
            }
            mainHandler.post { onResult(bmp) }
        }
    }

    override fun onSessionStart(context: Context) {
        val app = context.applicationContext
        CaptureBackendManager.ioExecutor.execute {
            ensureSwipeHelperLocked(app)
        }
    }

    override fun onSessionEnd() {
        CaptureBackendManager.ioExecutor.execute {
            destroySwipeHelperLocked()
        }
    }

    override fun performGlideSwipe(
        context: Context,
        x: Float,
        yStart: Float,
        yEnd: Float,
        glideMs: Long,
        holdMs: Long,
        screenWidthPx: Int,
        onDownSent: () -> Unit,
        onDone: (Boolean) -> Unit
    ) {
        val app = context.applicationContext
        CaptureBackendManager.ioExecutor.execute {
            var completed = false
            var usedHelper = false
            synchronized(helperLock) {
                if (ensureSwipeHelperLocked(app)) {
                    val writer = helperWriter
                    val reader = helperReader
                    if (writer != null && reader != null) {
                        try {
                            usedHelper = true
                            mainHandler.post { onDownSent() }
                            writer.write("SWIPE $x $yStart $yEnd $glideMs $holdMs $screenWidthPx\n")
                            writer.flush()
                            val resp = reader.readLine()?.trim()
                            completed = resp == "OK"
                            if (resp == null) {
                                destroySwipeHelperLocked()
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "PrivilegedRootMain swipe error, falling back", t)
                            destroySwipeHelperLocked()
                            usedHelper = false
                        }
                    }
                }
            }

            if (!usedHelper) {
                mainHandler.post { onDownSent() }
                val dur = (glideMs + holdMs).coerceAtLeast(100L)
                completed = runSuStatus(
                    "/system/bin/input swipe ${x.roundToLong()} ${yStart.roundToLong()} " +
                        "${x.roundToLong()} ${yEnd.roundToLong()} $dur",
                    timeoutSec = 5L
                )
            }
            mainHandler.post { onDone(completed) }
        }
    }

    override fun cancelActiveSwipe() {
        val writer = helperWriter ?: return
        CaptureBackendManager.ioExecutor.execute {
            try {
                writer.write("CANCEL\n")
                writer.flush()
            } catch (_: Throwable) {
            }
        }
    }

    private fun ensureSwipeHelperLocked(context: Context): Boolean {
        val existing = helperProcess
        if (existing != null && existing.isAlive && helperWriter != null && helperReader != null) {
            return true
        }
        destroySwipeHelperLocked()
        return try {
            val escapedApkPath = context.applicationInfo.sourceDir.replace("'", "'\\''")
            val cmd = "CLASSPATH='$escapedApkPath' /system/bin/app_process /system/bin " +
                "dev.cplusdroid.screenshot.PrivilegedRootMain 2>/dev/null"
            val proc = ProcessBuilder("su", "-c", cmd).start()
            val writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))

            // Read initial READY banner on a quick watchdog so broken su never hangs forever
            var readyLine: String? = null
            val t = Thread {
                try {
                    readyLine = reader.readLine()
                } catch (_: Throwable) {
                }
            }.apply { start() }
            t.join(3000)

            if (readyLine?.trim() == "READY" && proc.isAlive) {
                helperProcess = proc
                helperWriter = writer
                helperReader = reader
                Log.d(TAG, "PrivilegedRootMain helper ready")
                true
            } else {
                Log.w(TAG, "PrivilegedRootMain did not report READY (line=$readyLine)")
                proc.destroyForcibly()
                false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to start PrivilegedRootMain", t)
            destroySwipeHelperLocked()
            false
        }
    }

    private fun destroySwipeHelperLocked() {
        try {
            helperWriter?.write("QUIT\n")
            helperWriter?.flush()
        } catch (_: Throwable) {
        }
        try {
            helperWriter?.close()
        } catch (_: Throwable) {
        }
        try {
            helperReader?.close()
        } catch (_: Throwable) {
        }
        try {
            helperProcess?.let { p ->
                if (!p.waitFor(400, TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly()
                }
            }
        } catch (_: Throwable) {
        }
        helperProcess = null
        helperWriter = null
        helperReader = null
    }

    private fun runSuStatus(shellCmd: String, timeoutSec: Long): Boolean {
        return try {
            val proc = ProcessBuilder("su", "-c", shellCmd).start()
            if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                return false
            }
            proc.exitValue() == 0
        } catch (t: Throwable) {
            Log.w(TAG, "runSuStatus failed: $shellCmd", t)
            false
        }
    }

    private fun runSuCapture(shellCmd: String, timeoutSec: Long): String? {
        return try {
            val proc = ProcessBuilder("su", "-c", shellCmd).start()
            val out = ByteArrayOutputStream()
            val reader = Thread {
                try {
                    proc.inputStream.copyTo(out)
                } catch (_: Throwable) {
                }
            }.apply { start() }
            if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                return null
            }
            reader.join(500)
            if (proc.exitValue() != 0) return null
            out.toString(Charsets.UTF_8.name())
        } catch (t: Throwable) {
            Log.w(TAG, "runSuCapture failed: $shellCmd", t)
            null
        }
    }
}
