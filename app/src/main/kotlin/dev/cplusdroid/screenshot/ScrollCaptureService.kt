package dev.cplusdroid.screenshot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * AccessibilityService implementation of [CaptureBackend] providing unprivileged
 * `AccessibilityService.takeScreenshot()`, segmented zero-fling `dispatchGesture()`,
 * `rootInActiveWindow` inspection, and opt-in `ScreenshotObserver` assist prompts.
 */
class ScrollCaptureService : AccessibilityService(), CaptureBackend {

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var workThread: HandlerThread
    private lateinit var workHandler: Handler
    private lateinit var assistOverlay: AssistOverlayController
    private lateinit var screenshotObserver: ScreenshotObserver

    private val swipeCancelled = AtomicBoolean(false)

    override val kind: BackendKind = BackendKind.ACCESSIBILITY
    override val overlayWindowType: Int = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    override val minShotIntervalMs: Long = 360L

    override fun onCreate() {
        super.onCreate()
        workThread = HandlerThread("a11y-capture-work").also { it.start() }
        workHandler = Handler(workThread.looper)
        assistOverlay = AssistOverlayController(this)
        screenshotObserver = ScreenshotObserver(this, workHandler) { uri ->
            onSystemScreenshotDetected(uri)
        }
    }

    override fun onServiceConnected() {
        instance = this
        Log.d(TAG, "service connected")
        CaptureBackendManager.registerAccessibilityBackend(this)
        refreshScreenshotObserver()
    }

    fun refreshScreenshotObserver() {
        if (!::screenshotObserver.isInitialized) return
        if (AppPrefs.isScreenshotAssistEnabled(this)) {
            screenshotObserver.start()
        } else {
            screenshotObserver.stop()
            mainHandler.post { assistOverlay.hide() }
        }
    }

    fun hideAssistOverlay() {
        if (::assistOverlay.isInitialized) {
            mainHandler.post { assistOverlay.hide() }
        }
    }

    private fun onSystemScreenshotDetected(uri: Uri) {
        if (CaptureEngine.isCapturing || !AppPrefs.isScreenshotAssistEnabled(this)) return
        val pkg = currentActivePackage()
        if (pkg == packageName) return
        val bottomMargin = computeBottomOverlayMarginPx()
        assistOverlay.show(
            bottomMarginPx = bottomMargin,
            overlayWindowType = overlayWindowType,
            onScroll = { CaptureRunner.start(applicationContext, CaptureAction.SCROLL) },
            onRegion = { CaptureRunner.start(applicationContext, CaptureAction.REGION) },
            onEdit = { CaptureRunner.openUriInPreview(applicationContext, uri) }
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED) return
        if (event.packageName == packageName) return
        CaptureEngine.onExternalScrollEvent()
    }

    override fun onInterrupt() {
        hideAssistOverlay()
        CaptureEngine.cancelCapture()
    }

    override fun onDestroy() {
        CaptureBackendManager.unregisterAccessibilityBackend(this)
        if (CaptureEngine.isCapturing &&
            CaptureBackendManager.resolveActiveBackend(this) == null
        ) {
            CaptureEngine.cancelCapture()
        }
        screenshotObserver.stop()
        if (::assistOverlay.isInitialized) {
            assistOverlay.hide()
        }
        instance = null
        workThread.quitSafely()
        super.onDestroy()
    }

    // ------------------------------------------------------------- CaptureBackend

    override fun overlayHostContext(fallbackContext: Context): Context = this

    override fun isReady(context: Context): Boolean = instance != null

    override fun ensureOverlayPermission(context: Context): Boolean = true

    override fun isSystemShadeOpen(context: Context): Boolean {
        val pkg = currentActivePackage()
        return pkg == null || pkg == SYSTEM_UI_PACKAGE
    }

    override fun getActiveWindowBounds(context: Context, screenW: Int, screenH: Int): Rect? {
        val root = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        } ?: return null
        return try {
            val pkg = root.packageName?.toString()
            if (pkg == packageName || pkg == SYSTEM_UI_PACKAGE) return null
            val raw = Rect()
            root.getBoundsInScreen(raw)
            val crop = CaptureGeometryMath.resolveWindowCrop(
                screenW = screenW,
                screenH = screenH,
                windowBounds = CaptureGeometryMath.IntRect(raw.left, raw.top, raw.right, raw.bottom)
            ) ?: return null
            Log.d(TAG, "split/window crop detected: $crop")
            Rect(crop.left, crop.top, crop.right, crop.bottom)
        } finally {
            root.recycleCompat()
        }
    }

    override fun findScrollableBounds(context: Context, screenW: Int, screenH: Int): Rect? {
        val root = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        } ?: return null

        var bestRect: Rect? = null
        var bestArea = 0L
        val minW = (screenW * 0.25f).toInt()
        val minH = (screenH * 0.30f).toInt()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0

        try {
            while (queue.isNotEmpty() && visited < MAX_A11Y_NODES) {
                val node = queue.removeFirst()
                visited++
                val pkg = node.packageName?.toString()
                val skipSubtree = pkg == packageName || pkg == SYSTEM_UI_PACKAGE
                if (!skipSubtree && node.isVisibleToUser) {
                    if (node.isScrollable) {
                        val r = Rect()
                        node.getBoundsInScreen(r)
                        val w = r.width()
                        val h = r.height()
                        if (w >= minW && h >= minH) {
                            val area = w.toLong() * h.toLong()
                            if (area > bestArea) {
                                bestArea = area
                                bestRect = r
                            }
                        }
                    }
                    for (i in 0 until node.childCount) {
                        node.getChild(i)?.let { queue.addLast(it) }
                    }
                }
                if (node !== root) {
                    node.recycleCompat()
                }
            }
        } finally {
            while (queue.isNotEmpty()) {
                val leftover = queue.removeFirst()
                if (leftover !== root) {
                    leftover.recycleCompat()
                }
            }
            root.recycleCompat()
        }
        return bestRect
    }

    override fun takeScreenshot(context: Context, onResult: (Bitmap?) -> Unit) {
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            { r -> workHandler.post(r) },
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                    val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    hw?.recycle()
                    screenshot.hardwareBuffer.close()
                    mainHandler.post { onResult(bmp) }
                }

                override fun onFailure(errorCode: Int) {
                    Log.w(TAG, "takeScreenshot failed: errorCode=$errorCode")
                    mainHandler.post { onResult(null) }
                }
            }
        )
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
        swipeCancelled.set(false)
        val segmentCount = GLIDE_SEGMENTS
        val segDuration = max(60L, glideMs / segmentCount)
        val totalDelta = yEnd - yStart

        fun dispatchHold(prevStroke: GestureDescription.StrokeDescription) {
            if (swipeCancelled.get()) {
                onDone(false)
                return
            }
            val holdX = if (x + 2f < screenWidthPx) x + 2f else x - 2f
            val holdPath = Path().apply {
                moveTo(x, yEnd)
                lineTo(holdX, yEnd)
            }
            val hold = prevStroke.continueStroke(holdPath, 0, holdMs, /* willContinue = */ false)
            val ok = dispatchGesture(
                GestureDescription.Builder().addStroke(hold).build(),
                object : GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) {
                        onDone(!swipeCancelled.get())
                    }

                    override fun onCancelled(g: GestureDescription?) {
                        onDone(false)
                    }
                },
                mainHandler
            )
            if (!ok) onDone(false)
        }

        fun dispatchSegment(index: Int, prevStroke: GestureDescription.StrokeDescription?) {
            if (swipeCancelled.get()) {
                onDone(false)
                return
            }
            val segStartY = yStart + totalDelta * (index.toFloat() / segmentCount)
            val segEndY = yStart + totalDelta * ((index + 1).toFloat() / segmentCount)
            val path = Path().apply {
                moveTo(x, segStartY)
                lineTo(x, segEndY)
            }
            val stroke = if (prevStroke == null) {
                GestureDescription.StrokeDescription(path, 0, segDuration, /* willContinue = */ true)
            } else {
                prevStroke.continueStroke(path, 0, segDuration, /* willContinue = */ true)
            }
            if (prevStroke == null) {
                onDownSent()
            }
            val ok = dispatchGesture(
                GestureDescription.Builder().addStroke(stroke).build(),
                object : GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) {
                        if (swipeCancelled.get()) {
                            onDone(false)
                            return
                        }
                        if (index + 1 < segmentCount) {
                            dispatchSegment(index + 1, stroke)
                        } else {
                            dispatchHold(stroke)
                        }
                    }

                    override fun onCancelled(g: GestureDescription?) {
                        onDone(false)
                    }
                },
                mainHandler
            )
            if (!ok) onDone(false)
        }

        dispatchSegment(0, null)
    }

    override fun cancelActiveSwipe() {
        swipeCancelled.set(true)
    }

    // ------------------------------------------------------------- helpers

    private fun currentActivePackage(): String? {
        val root = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        } ?: return null
        return try {
            root.packageName?.toString()
        } finally {
            root.recycleCompat()
        }
    }

    private fun computeBottomOverlayMarginPx(): Int {
        val wm = getSystemService(WindowManager::class.java)
        val navPx = if (wm != null) {
            wm.maximumWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
                .bottom
        } else {
            0
        }
        return navPx + (12 * resources.displayMetrics.density).roundToInt()
    }

    @Suppress("DEPRECATION")
    private fun AccessibilityNodeInfo.recycleCompat() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            recycle()
        }
    }

    companion object {
        @Volatile
        var instance: ScrollCaptureService? = null
            private set

        val isRunning: Boolean
            get() = instance != null

        private const val TAG = "ScrollCapture"
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val GLIDE_SEGMENTS = 4
        private const val MAX_A11Y_NODES = 120
    }
}
