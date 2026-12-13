package dev.cplusdroid.screenshot

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager
import android.accessibilityservice.AccessibilityServiceInfo
import rikka.shizuku.Shizuku
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Capture execution backend options. */
enum class BackendKind {
    ACCESSIBILITY,
    SHIZUKU,
    ROOT
}

/**
 * Abstracts privileged capabilities required by [CaptureEngine]: screenshot capture,
 * swipe injection, shade/window bounds inspection, and overlay window type.
 */
interface CaptureBackend {
    val kind: BackendKind
    val overlayWindowType: Int
    val minShotIntervalMs: Long

    fun overlayHostContext(fallbackContext: Context): Context = fallbackContext.applicationContext
    fun isReady(context: Context): Boolean
    fun ensureOverlayPermission(context: Context): Boolean
    fun isSystemShadeOpen(context: Context): Boolean
    fun getActiveWindowBounds(context: Context, screenW: Int, screenH: Int): Rect?
    fun findScrollableBounds(context: Context, screenW: Int, screenH: Int): Rect?
    fun takeScreenshot(context: Context, onResult: (Bitmap?) -> Unit)
    fun performGlideSwipe(
        context: Context,
        x: Float,
        yStart: Float,
        yEnd: Float,
        glideMs: Long,
        holdMs: Long,
        screenWidthPx: Int,
        onDownSent: () -> Unit,
        onDone: (Boolean) -> Unit
    )
    fun cancelActiveSwipe()
    fun onSessionStart(context: Context) {}
    fun onSessionEnd() {}
}

/**
 * Coordinates backend discovery and selection across Accessibility, Shizuku, and Root.
 */
object CaptureBackendManager {

    private const val TAG = "BackendManager"
    const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001

    data class BackendStatus(
        val selectedMode: AppPrefs.CaptureBackendMode,
        val activeBackend: CaptureBackend?,
        val accessibilityServiceEnabled: Boolean,
        val accessibilityConnected: Boolean,
        val shizukuBinderAlive: Boolean,
        val shizukuPermissionGranted: Boolean,
        val rootAuthorized: Boolean,
        val overlayPermissionGranted: Boolean
    ) {
        val isReady: Boolean get() = activeBackend != null
    }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var accessibilityBackend: CaptureBackend? = null

    @Volatile
    private var shizukuInitialized = false

    private val statusListeners = CopyOnWriteArraySet<() -> Unit>()

    internal val ioExecutor: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "snapflow-backend-io").apply { isDaemon = true }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.d(TAG, "Shizuku binder received")
        val ctx = appContext
        if (ctx != null && ShizukuCaptureBackend.hasPermission()) {
            ioExecutor.execute {
                ShizukuCaptureBackend.ensureOverlayPermission(ctx)
                notifyStatusChanged()
            }
        } else {
            notifyStatusChanged()
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.d(TAG, "Shizuku binder dead")
        ShizukuCaptureBackend.onBinderDead()
        notifyStatusChanged()
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                Log.d(TAG, "Shizuku permission result=$grantResult")
                val ctx = appContext
                if (ctx != null && grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    ioExecutor.execute {
                        ShizukuCaptureBackend.ensureOverlayPermission(ctx)
                        notifyStatusChanged()
                    }
                } else {
                    notifyStatusChanged()
                }
            }
        }

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (!shizukuInitialized) {
            shizukuInitialized = true
            try {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to register Shizuku listeners", t)
            }
        }
    }

    fun registerAccessibilityBackend(backend: CaptureBackend) {
        accessibilityBackend = backend
        notifyStatusChanged()
    }

    fun unregisterAccessibilityBackend(backend: CaptureBackend) {
        if (accessibilityBackend === backend) {
            accessibilityBackend = null
            notifyStatusChanged()
        }
    }

    fun addStatusListener(listener: () -> Unit) {
        statusListeners.add(listener)
    }

    fun removeStatusListener(listener: () -> Unit) {
        statusListeners.remove(listener)
    }

    fun notifyStatusChanged() {
        statusListeners.forEach { it() }
    }

    fun resolveActiveBackend(context: Context): CaptureBackend? {
        val app = context.applicationContext
        return selectBackendForMode(
            mode = AppPrefs.getBackendMode(app),
            accessibilityReady = accessibilityBackend?.isReady(app) == true,
            shizukuReady = ShizukuCaptureBackend.isReady(app),
            rootReady = RootCaptureBackend.isReady(app),
            accessibility = accessibilityBackend,
            shizuku = ShizukuCaptureBackend,
            root = RootCaptureBackend
        )
    }

    internal fun <T> selectBackendForMode(
        mode: AppPrefs.CaptureBackendMode,
        accessibilityReady: Boolean,
        shizukuReady: Boolean,
        rootReady: Boolean,
        accessibility: T?,
        shizuku: T,
        root: T
    ): T? = when (mode) {
        AppPrefs.CaptureBackendMode.AUTO -> when {
            accessibilityReady -> accessibility
            shizukuReady -> shizuku
            rootReady -> root
            else -> null
        }
        AppPrefs.CaptureBackendMode.ACCESSIBILITY -> if (accessibilityReady) accessibility else null
        AppPrefs.CaptureBackendMode.SHIZUKU -> if (shizukuReady) shizuku else null
        AppPrefs.CaptureBackendMode.ROOT -> if (rootReady) root else null
    }

    fun isAnyBackendReady(context: Context): Boolean = resolveActiveBackend(context) != null

    fun describeStatus(context: Context): BackendStatus {
        val app = context.applicationContext
        val a11yEnabled = isAccessibilityServiceEnabled(app)
        val a11yConnected = accessibilityBackend?.isReady(app) == true
        val shizukuAlive = ShizukuCaptureBackend.isBinderAlive()
        val shizukuGranted = ShizukuCaptureBackend.hasPermission()
        val rootAuth = AppPrefs.isRootAuthorized(app)
        val overlayOk = Settings.canDrawOverlays(app)
        return BackendStatus(
            selectedMode = AppPrefs.getBackendMode(app),
            activeBackend = resolveActiveBackend(app),
            accessibilityServiceEnabled = a11yEnabled,
            accessibilityConnected = a11yConnected,
            shizukuBinderAlive = shizukuAlive,
            shizukuPermissionGranted = shizukuGranted,
            rootAuthorized = rootAuth,
            overlayPermissionGranted = overlayOk
        )
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val manager = context.getSystemService(AccessibilityManager::class.java) ?: return false
        val component = ComponentName(context, ScrollCaptureService::class.java)
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { info ->
                val serviceInfo = info.resolveInfo.serviceInfo
                serviceInfo.packageName == component.packageName &&
                    serviceInfo.name == component.className
            }
    }
}
