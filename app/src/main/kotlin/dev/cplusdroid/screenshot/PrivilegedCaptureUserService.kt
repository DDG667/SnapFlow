package dev.cplusdroid.screenshot

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.annotation.Keep
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Shizuku `UserService` running in the privileged ADB shell / Root process, providing
 * zero-throttling `screencap`, smooth `TouchInjector` swipes, window state queries,
 * and automatic `SYSTEM_ALERT_WINDOW` AppOps granting.
 */
@Keep
class PrivilegedCaptureUserService @Keep constructor() : IPrivilegedCapture.Stub() {

    @Suppress("unused")
    @Keep
    constructor(context: Context) : this()

    private val swipeCancelled = AtomicBoolean(false)

    override fun destroy() {
        exitProcess(0)
    }

    override fun captureScreenToFd(writeFd: ParcelFileDescriptor?): Int {
        if (writeFd == null) return -1
        return try {
            ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { out ->
                val proc = ProcessBuilder("/system/bin/screencap")
                    .redirectErrorStream(false)
                    .start()
                proc.inputStream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    out.flush()
                }
                if (!proc.waitFor(5, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                    return -2
                }
                proc.exitValue()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "captureScreenToFd failed", t)
            -1
        }
    }

    override fun performGlideSwipe(
        x: Float,
        yStart: Float,
        yEnd: Float,
        glideMs: Long,
        holdMs: Long,
        screenWidthPx: Int
    ): Boolean {
        swipeCancelled.set(false)
        return TouchInjector.performGlideSwipe(
            x = x,
            yStart = yStart,
            yEnd = yEnd,
            glideMs = glideMs,
            holdMs = holdMs,
            screenWidthPx = screenWidthPx,
            cancelled = swipeCancelled
        )
    }

    override fun cancelSwipe() {
        swipeCancelled.set(true)
    }

    override fun queryWindowDump(includeWindows: Boolean): String {
        val sb = StringBuilder()
        runCommandCapture("/system/bin/dumpsys", "window", "displays")?.let { sb.append(it) }
        if (includeWindows) {
            runCommandCapture("/system/bin/dumpsys", "window", "windows")?.let {
                sb.append('\n').append(it)
            }
        }
        return sb.toString()
    }

    override fun grantOverlayPermission(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return try {
            val proc = ProcessBuilder(
                "/system/bin/appops",
                "set",
                packageName,
                "SYSTEM_ALERT_WINDOW",
                "allow"
            ).start()
            proc.waitFor(3, TimeUnit.SECONDS) && proc.exitValue() == 0
        } catch (t: Throwable) {
            Log.w(TAG, "grantOverlayPermission failed", t)
            false
        }
    }

    private fun runCommandCapture(vararg cmd: String): String? {
        return try {
            val proc = ProcessBuilder(*cmd).start()
            val out = ByteArrayOutputStream()
            val reader = Thread {
                try {
                    proc.inputStream.copyTo(out)
                } catch (_: Throwable) {
                }
            }
            reader.start()
            val finished = proc.waitFor(3, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return null
            }
            reader.join(500)
            out.toString(Charsets.UTF_8.name())
        } catch (t: Throwable) {
            Log.w(TAG, "runCommandCapture failed: ${cmd.joinToString(" ")}", t)
            null
        }
    }

    companion object {
        private const val TAG = "PrivilegedCaptureSvc"
    }
}
