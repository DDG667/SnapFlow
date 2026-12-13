package dev.cplusdroid.screenshot

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * [CaptureBackend] powered by Shizuku (`PrivilegedCaptureUserService` via AIDL),
 * supporting zero-throttling screenshots, 60 Hz touch-glide swipes, and overlay Auto-grant
 * without Accessibility permission.
 */
object ShizukuCaptureBackend : CaptureBackend {

    private const val TAG = "ShizukuBackend"
    private const val SERVICE_BIND_TIMEOUT_MS = 5000L

    override val kind: BackendKind = BackendKind.SHIZUKU
    override val overlayWindowType: Int = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    override val minShotIntervalMs: Long = 180L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceRef = AtomicReference<IPrivilegedCapture?>(null)
    private val bindLock = Any()

    @Volatile
    private var boundArgs: Shizuku.UserServiceArgs? = null

    @Volatile
    private var pendingLatch: CountDownLatch? = null

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder != null && binder.pingBinder()) {
                serviceRef.set(IPrivilegedCapture.Stub.asInterface(binder))
                Log.d(TAG, "PrivilegedCaptureUserService connected")
            }
            pendingLatch?.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.d(TAG, "PrivilegedCaptureUserService disconnected")
            serviceRef.set(null)
            pendingLatch?.countDown()
        }
    }

    fun isBinderAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    fun hasPermission(): Boolean = try {
        isBinderAlive() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun canRequestPermission(): Boolean = try {
        isBinderAlive() && !Shizuku.isPreV11()
    } catch (_: Throwable) {
        false
    }

    override fun isReady(context: Context): Boolean =
        hasPermission() && Settings.canDrawOverlays(context)

    fun onBinderDead() {
        serviceRef.set(null)
        pendingLatch?.countDown()
        pendingLatch = null
        boundArgs = null
    }

    private fun getOrBindService(context: Context): IPrivilegedCapture? {
        serviceRef.get()?.takeIf { it.asBinder().pingBinder() }?.let { return it }
        if (!hasPermission()) return null

        synchronized(bindLock) {
            serviceRef.get()?.takeIf { it.asBinder().pingBinder() }?.let { return it }
            serviceRef.set(null)

            val app = context.applicationContext
            val args = Shizuku.UserServiceArgs(
                ComponentName(app.packageName, PrivilegedCaptureUserService::class.java.name)
            )
                .daemon(false)
                .processNameSuffix("shizuku_capture")
                .debuggable(false)
                .version(BuildConfigVersion.serviceVersion(app))

            val latch = CountDownLatch(1)
            pendingLatch = latch
            boundArgs = args
            try {
                Shizuku.bindUserService(args, userServiceConnection)
            } catch (t: Throwable) {
                Log.w(TAG, "bindUserService threw", t)
                pendingLatch = null
                return null
            }

            try {
                latch.await(SERVICE_BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            } finally {
                pendingLatch = null
            }
            return serviceRef.get()?.takeIf { it.asBinder().pingBinder() }
        }
    }

    override fun ensureOverlayPermission(context: Context): Boolean {
        val app = context.applicationContext
        if (Settings.canDrawOverlays(app)) return true
        val svc = getOrBindService(app) ?: return false
        try {
            svc.grantOverlayPermission(app.packageName)
        } catch (t: Throwable) {
            Log.w(TAG, "grantOverlayPermission failed", t)
        }
        return Settings.canDrawOverlays(app)
    }

    override fun isSystemShadeOpen(context: Context): Boolean {
        val svc = getOrBindService(context) ?: return false
        return try {
            val dump = svc.queryWindowDump(false) ?: return false
            WindowStateParser.isShadeOpen(dump)
        } catch (t: Throwable) {
            Log.w(TAG, "isSystemShadeOpen failed", t)
            false
        }
    }

    override fun getActiveWindowBounds(context: Context, screenW: Int, screenH: Int): Rect? {
        val svc = getOrBindService(context) ?: return null
        return try {
            val dump = svc.queryWindowDump(true) ?: return null
            val r = WindowStateParser.parseFocusedWindowBounds(
                dumpsysOutput = dump,
                screenW = screenW,
                screenH = screenH,
                ownPackage = context.packageName
            ) ?: return null
            Rect(r.left, r.top, r.right, r.bottom)
        } catch (t: Throwable) {
            Log.w(TAG, "getActiveWindowBounds failed", t)
            null
        }
    }

    override fun findScrollableBounds(context: Context, screenW: Int, screenH: Int): Rect? = null

    override fun takeScreenshot(context: Context, onResult: (Bitmap?) -> Unit) {
        val app = context.applicationContext
        CaptureBackendManager.ioExecutor.execute {
            val bmp = try {
                val svc = getOrBindService(app)
                if (svc == null) {
                    null
                } else {
                    val pipe = ParcelFileDescriptor.createPipe()
                    val readFd = pipe[0]
                    val writeFd = pipe[1]
                    var exitCode = -1
                    val writerTask = CaptureBackendManager.ioExecutor.submit {
                        try {
                            exitCode = svc.captureScreenToFd(writeFd)
                        } catch (t: Throwable) {
                            Log.w(TAG, "captureScreenToFd binder error", t)
                        } finally {
                            try {
                                writeFd.close()
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    val decoded = ParcelFileDescriptor.AutoCloseInputStream(readFd).use { input ->
                        ScreencapDecoder.decodeRawOrPng(input)
                    }
                    try {
                        writerTask.get(5, TimeUnit.SECONDS)
                    } catch (_: TimeoutException) {
                        writerTask.cancel(true)
                        Log.w(TAG, "captureScreenToFd timed out")
                    } catch (_: Throwable) {
                    }
                    if (exitCode == 0) decoded else {
                        decoded?.recycle()
                        null
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Shizuku takeScreenshot failed", t)
                null
            }
            mainHandler.post { onResult(bmp) }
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
            val svc = getOrBindService(app)
            if (svc == null) {
                mainHandler.post { onDone(false) }
                return@execute
            }
            mainHandler.post { onDownSent() }
            val completed = try {
                svc.performGlideSwipe(x, yStart, yEnd, glideMs, holdMs, screenWidthPx)
            } catch (t: Throwable) {
                Log.w(TAG, "Shizuku performGlideSwipe failed", t)
                false
            }
            mainHandler.post { onDone(completed) }
        }
    }

    override fun cancelActiveSwipe() {
        val svc = serviceRef.get() ?: return
        CaptureBackendManager.ioExecutor.execute {
            try {
                svc.cancelSwipe()
            } catch (_: Throwable) {
            }
        }
    }

    override fun onSessionEnd() {
        cancelActiveSwipe()
    }
}

private object BuildConfigVersion {
    @Suppress("DEPRECATION")
    fun serviceVersion(context: Context): Int = try {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        pi.longVersionCode.toInt()
    } catch (_: Throwable) {
        1
    }
}
