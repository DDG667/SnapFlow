package dev.cplusdroid.screenshot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class FrameSnapshot(
    val bitmap: Bitmap,
    val statusBarPx: Int,
    val navBarPx: Int,
    val windowBounds: Rect?
)

/**
 * Screenshot & scrolling-capture service built on AccessibilityService.takeScreenshot(),
 * continuous pipelined zero-fling gliding, and [ScrollStitcher].
 *
 * Supports scroll capture, single-frame snapshots for region/full capture,
 * split-screen active-window cropping, draggable top/bottom control pill docking,
 * configurable scroll speed, system-bar trimming, optional diagnostics, and
 * system-screenshot assist prompts.
 */
class ScrollCaptureService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var workThread: HandlerThread
    private lateinit var workHandler: Handler
    private lateinit var overlay: CaptureOverlayController
    private lateinit var assistOverlay: AssistOverlayController
    private lateinit var countdownOverlay: CountdownOverlayController
    private lateinit var screenshotObserver: ScreenshotObserver

    private val capturing = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private val injectedGesture = AtomicBoolean(false)
    private val sessionFinished = AtomicBoolean(false)
    private val autoTouchGuard = AutoTouchGuard()

    @Volatile private var lastInjectedGestureEnd = 0L
    @Volatile private var lastShotAtMs = 0L
    @Volatile private var lastAutoProgressMs = 0L
    @Volatile private var sessionMode = CaptureMode.MANUAL
    @Volatile private var sessionSpeed = AppPrefs.ScrollSpeed.BALANCED
    @Volatile private var sessionGeneration = 0
    @Volatile private var reachedBottom = false
    @Volatile private var hitMaxHeight = false
    @Volatile private var overlayDockedTop = false

    private var sessionStart = 0L
    private var autoStaticSweeps = 0
    private var autoNoMatchCount = 0
    private var manualGapCount = 0

    private var screenWidthPx = 0
    private var screenHeightPx = 0
    private var statusBarPx = 0
    private var navBarPx = 0
    private var overlayExcludeTopPx = 0
    private var overlayExcludeBottomPx = 0
    private var overlayMarginTopPx = 0
    private var overlayMarginBottomPx = 0
    private var activeWindowBounds: Rect? = null

    private var sessionStitcher: ScrollStitcher? = null
    private var sessionDiagnostics: StitchDiagnostics.Session? = null
    private var sessionResult: ((Bitmap?, Boolean) -> Unit)? = null

    val isCapturing: Boolean
        get() = capturing.get()

    override fun onCreate() {
        super.onCreate()
        workThread = HandlerThread("capture-work").also { it.start() }
        workHandler = Handler(workThread.looper)
        overlay = CaptureOverlayController(this)
        assistOverlay = AssistOverlayController(this)
        countdownOverlay = CountdownOverlayController(this)
        screenshotObserver = ScreenshotObserver(this, workHandler) { uri ->
            onSystemScreenshotDetected(uri)
        }
    }

    override fun onServiceConnected() {
        instance = this
        Log.d(TAG, "service connected")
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

    private fun onSystemScreenshotDetected(uri: Uri) {
        if (capturing.get() || !AppPrefs.isScreenshotAssistEnabled(this)) return
        val pkg = currentActivePackage()
        if (pkg == packageName) return
        updateDisplayGeometry()
        assistOverlay.show(
            bottomMarginPx = overlayMarginBottomPx,
            onScroll = { CaptureRunner.start(applicationContext, CaptureAction.SCROLL) },
            onRegion = { CaptureRunner.start(applicationContext, CaptureAction.REGION) },
            onEdit = { CaptureRunner.openUriInPreview(applicationContext, uri) }
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED) return
        if (!capturing.get() || sessionFinished.get()) return
        if (event.packageName == packageName) return

        val now = SystemClock.uptimeMillis()
        if (injectedGesture.get() || now - lastInjectedGestureEnd <= AUTO_GESTURE_IGNORE_MS) {
            return
        }

        if (sessionMode == CaptureMode.AUTO) {
            Log.d(TAG, "user scroll detected -> switching to manual")
            switchToManual(byUser = true)
        } else if (reachedBottom && !hitMaxHeight) {
            reachedBottom = false
            val gen = ++sessionGeneration
            mainHandler.post {
                if (!isCurrent(gen)) return@post
                refreshOverlayStatus()
                manualTick(gen)
            }
        }
    }

    override fun onInterrupt() {
        countdownOverlay.cancel()
        assistOverlay.hide()
        cancelCapture()
    }

    override fun onDestroy() {
        cancelRequested.set(true)
        stopRequested.set(true)
        if (capturing.get()) {
            finishSession(cancelled = true)
        }
        countdownOverlay.cancel()
        screenshotObserver.stop()
        assistOverlay.hide()
        overlay.hide()
        instance = null
        workThread.quitSafely()
        super.onDestroy()
    }

    fun startDelayedCapture(seconds: Int, onReady: () -> Unit) {
        if (seconds <= 0) {
            onReady()
            return
        }
        if (capturing.get()) return
        assistOverlay.hide()
        updateDisplayGeometry()
        countdownOverlay.start(seconds = seconds, topMarginPx = statusBarPx) {
            onReady()
        }
    }

    fun requestStop() {
        if (!capturing.get() || sessionFinished.get()) return
        stopRequested.set(true)
        Log.d(TAG, "stop requested")
        finishSession(cancelled = false)
    }

    fun cancelCapture() {
        if (!capturing.get() || sessionFinished.get()) return
        cancelRequested.set(true)
        stopRequested.set(true)
        Log.d(TAG, "cancel requested")
        finishSession(cancelled = true)
    }

    // ------------------------------------------------------------- single frame

    fun captureSingleFrame(waitForShade: Boolean, onResult: (FrameSnapshot?) -> Unit) {
        if (!capturing.compareAndSet(false, true)) {
            mainHandler.post { onResult(null) }
            return
        }
        countdownOverlay.cancel()
        assistOverlay.hide()
        updateDisplayGeometry()

        val takeNow = {
            val winBounds = findActiveAppWindowBounds()
            val delay = max(0L, MIN_SHOT_INTERVAL_MS - (SystemClock.uptimeMillis() - lastShotAtMs))
            mainHandler.postDelayed({
                takeShotWithRetry(RETRY_ATTEMPTS) { bmp ->
                    capturing.set(false)
                    val snapshot = bmp?.let {
                        FrameSnapshot(
                            bitmap = it,
                            statusBarPx = statusBarPx,
                            navBarPx = navBarPx,
                            windowBounds = winBounds
                        )
                    }
                    onResult(snapshot)
                }
            }, delay)
        }

        if (waitForShade) {
            waitForShadeDismiss(attempt = 0) {
                takeNow()
            }
        } else {
            takeNow()
        }
    }

    private fun waitForShadeDismiss(attempt: Int, onReady: () -> Unit) {
        val pkg = currentActivePackage()
        val shadeOpen = pkg == null || pkg == SYSTEM_UI_PACKAGE
        if (shadeOpen && attempt < MAX_SHADE_WAIT_ATTEMPTS) {
            mainHandler.postDelayed({ waitForShadeDismiss(attempt + 1, onReady) }, SHADE_POLL_MS)
            return
        }
        if (attempt > 0) {
            mainHandler.postDelayed(onReady, SETTLE_AFTER_SHADE_MS)
        } else {
            onReady()
        }
    }

    // ------------------------------------------------------------- scroll session

    fun capture(initialMode: CaptureMode, onResult: (Bitmap?, Boolean) -> Unit) {
        Log.d(TAG, "capture start mode=$initialMode")
        if (!capturing.compareAndSet(false, true)) {
            Log.d(TAG, "capture already running")
            mainHandler.post { onResult(null, false) }
            return
        }

        countdownOverlay.cancel()
        assistOverlay.hide()
        stopRequested.set(false)
        cancelRequested.set(false)
        sessionFinished.set(false)
        injectedGesture.set(false)
        autoTouchGuard.reset()
        lastInjectedGestureEnd = 0L
        lastShotAtMs = 0L
        lastAutoProgressMs = 0L
        reachedBottom = false
        hitMaxHeight = false
        autoStaticSweeps = 0
        autoNoMatchCount = 0
        manualGapCount = 0
        sessionMode = initialMode
        sessionSpeed = AppPrefs.getScrollSpeed(this)
        overlayDockedTop = AppPrefs.isOverlayDockTop(this)
        sessionStart = SystemClock.uptimeMillis()

        updateDisplayGeometry()
        val trimBars = AppPrefs.isTrimSystemBars(this)
        val diagEnabled = AppPrefs.isDiagnosticsEnabled(this)

        sessionResult = onResult
        val gen = ++sessionGeneration

        waitForTargetAppReady(gen, attempt = 0) {
            if (!isCurrent(gen)) return@waitForTargetAppReady
            val winBounds = findActiveAppWindowBounds()
            activeWindowBounds = winBounds
            val diag = if (diagEnabled) {
                StitchDiagnostics.Session(
                    appContext = applicationContext,
                    mode = initialMode,
                    speed = sessionSpeed,
                    screenW = screenWidthPx,
                    screenH = screenHeightPx,
                    windowCrop = winBounds?.let {
                        CaptureGeometryMath.IntRect(it.left, it.top, it.right, it.bottom)
                    },
                    trimBars = trimBars
                )
            } else {
                null
            }
            sessionDiagnostics = diag
            val stitcher = ScrollStitcher(
                statusBarPx = statusBarPx,
                navBarPx = navBarPx,
                trimSystemBars = trimBars,
                windowBounds = winBounds,
                cacheDir = cacheDir,
                diagnostics = diag
            )
            sessionStitcher = stitcher

            // Capture Frame 1 cleanly BEFORE showing the floating control pill.
            takeShotWithRetry(RETRY_ATTEMPTS) { frame ->
                if (!isCurrent(gen)) {
                    frame?.recycle()
                    return@takeShotWithRetry
                }
                if (frame == null) {
                    Log.w(TAG, "initial frame capture failed")
                    finishSession(cancelled = false)
                    return@takeShotWithRetry
                }
                workHandler.post {
                    if (!isCurrent(gen)) {
                        frame.recycle()
                        return@post
                    }
                    stitcher.offer(frame, bottomExcludePx = 0, topExcludePx = 0)
                    frame.recycle()
                    mainHandler.post {
                        if (!isCurrent(gen)) return@post
                        overlay.show(
                            screenWidthPx = screenWidthPx,
                            screenHeightPx = screenHeightPx,
                            topMarginPx = overlayMarginTopPx,
                            bottomMarginPx = overlayMarginBottomPx,
                            barHeightPx = overlayBarHeightPx(),
                            initialDockTop = overlayDockedTop,
                            onToggleMode = { toggleModeFromOverlay() },
                            onCancel = { cancelCapture() },
                            onDone = { requestStop() },
                            onDockChanged = { dockedTop -> overlayDockedTop = dockedTop },
                            onOutsideTouch = { ev -> onOverlayOutsideTouch(ev) }
                        )
                        refreshOverlayStatus()
                        mainHandler.postDelayed({
                            if (isCurrent(gen)) startLoop(gen)
                        }, OVERLAY_SETTLE_DELAY_MS)
                    }
                }
            }
        }
    }

    private fun waitForTargetAppReady(gen: Int, attempt: Int, onReady: () -> Unit) {
        if (!isCurrent(gen)) return
        val pkg = currentActivePackage()
        val shadeStillOpen = pkg == null || pkg == SYSTEM_UI_PACKAGE
        if (shadeStillOpen && attempt < MAX_SHADE_WAIT_ATTEMPTS) {
            mainHandler.postDelayed({
                waitForTargetAppReady(gen, attempt + 1, onReady)
            }, SHADE_POLL_MS)
            return
        }
        if (attempt > 0) {
            Log.d(TAG, "target window ready after ${attempt * SHADE_POLL_MS}ms (pkg=$pkg)")
            mainHandler.postDelayed({
                if (isCurrent(gen)) onReady()
            }, SETTLE_AFTER_SHADE_MS)
        } else {
            onReady()
        }
    }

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

    private fun findActiveAppWindowBounds(): Rect? {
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
                screenW = screenWidthPx,
                screenH = screenHeightPx,
                windowBounds = CaptureGeometryMath.IntRect(raw.left, raw.top, raw.right, raw.bottom)
            ) ?: return null
            Log.d(TAG, "split/window crop detected: $crop")
            Rect(crop.left, crop.top, crop.right, crop.bottom)
        } finally {
            root.recycleCompat()
        }
    }

    private fun startLoop(gen: Int) {
        if (!isCurrent(gen)) return
        when (sessionMode) {
            CaptureMode.MANUAL -> manualTick(gen)
            CaptureMode.AUTO -> startAutoPipeline(gen)
        }
    }

    private fun isCurrent(gen: Int): Boolean =
        capturing.get() && !sessionFinished.get() && gen == sessionGeneration

    private fun sessionExpired(): Boolean =
        SystemClock.uptimeMillis() - sessionStart >= MAX_SESSION_MS

    private fun finishSession(cancelled: Boolean) {
        if (!sessionFinished.compareAndSet(false, true)) return
        val gen = ++sessionGeneration
        val stitcher = sessionStitcher
        val diag = sessionDiagnostics
        val result = sessionResult
        autoTouchGuard.reset()
        sessionStitcher = null
        sessionDiagnostics = null
        sessionResult = null
        activeWindowBounds = null

        mainHandler.post {
            overlay.hide()
            if (cancelled || stitcher == null || stitcher.frameCount == 0) {
                workHandler.post {
                    val frames = stitcher?.frameCount ?: 0
                    stitcher?.recycle()
                    diag?.finish(cancelled = cancelled, finalWidth = 0, finalHeight = 0, frameCount = frames)
                    mainHandler.post {
                        capturing.set(false)
                        result?.invoke(null, cancelled)
                    }
                }
                return@post
            }

            val elapsed = SystemClock.uptimeMillis() - lastShotAtMs
            val waitMs = max(FINAL_OVERLAY_HIDE_MS, MIN_SHOT_INTERVAL_MS - elapsed)
            mainHandler.postDelayed({
                if (gen != sessionGeneration) return@postDelayed
                takeShotWithRetry(2) { cleanFrame ->
                    workHandler.post {
                        if (cleanFrame != null) {
                            stitcher.offerFinalCleanFrame(cleanFrame)
                            cleanFrame.recycle()
                        }
                        val frames = stitcher.frameCount
                        val stitched = stitcher.stitch()
                        stitcher.recycle()
                        diag?.finish(
                            cancelled = false,
                            finalWidth = stitched?.width ?: 0,
                            finalHeight = stitched?.height ?: 0,
                            frameCount = frames
                        )
                        mainHandler.post {
                            capturing.set(false)
                            result?.invoke(stitched, false)
                        }
                    }
                }
            }, waitMs)
        }
    }

    private fun currentTopExcludePx(): Int =
        if (overlayDockedTop) overlayExcludeTopPx else 0

    private fun currentBottomExcludePx(): Int =
        if (overlayDockedTop) 0 else overlayExcludeBottomPx

    // ------------------------------------------------------- manual mode

    private fun manualTick(gen: Int) {
        if (!isCurrent(gen) || sessionMode != CaptureMode.MANUAL || reachedBottom || hitMaxHeight) return
        val stitcher = sessionStitcher ?: return
        if (cancelRequested.get() || stopRequested.get() || sessionExpired()) {
            finishSession(cancelRequested.get())
            return
        }
        if (stitcher.isFull) {
            hitMaxHeight = true
            refreshOverlayStatus()
            return
        }

        takeShotRespectingInterval(RETRY_ATTEMPTS) { frame ->
            if (!isCurrent(gen) || sessionMode != CaptureMode.MANUAL) {
                frame?.recycle()
                return@takeShotRespectingInterval
            }
            if (frame == null) {
                Log.w(TAG, "manual capture failed")
                overlay.showSubtitle(getString(R.string.overlay_capture_failed), isWarn = true)
                mainHandler.postDelayed({ manualTick(gen) }, MANUAL_POLL_MS)
                return@takeShotRespectingInterval
            }

            val topExcl = currentTopExcludePx()
            val botExcl = currentBottomExcludePx()
            workHandler.post {
                if (!isCurrent(gen) || sessionMode != CaptureMode.MANUAL) {
                    frame.recycle()
                    return@post
                }
                val outcome = stitcher.offer(frame, bottomExcludePx = botExcl, topExcludePx = topExcl)
                frame.recycle()
                mainHandler.post {
                    if (!isCurrent(gen) || sessionMode != CaptureMode.MANUAL) return@post
                    when (outcome) {
                        ScrollStitcher.OfferResult.ADDED,
                        ScrollStitcher.OfferResult.REBASED -> {
                            manualGapCount = 0
                            refreshOverlayStatus()
                        }
                        ScrollStitcher.OfferResult.REBASING -> {
                            manualGapCount = 0
                        }
                        ScrollStitcher.OfferResult.FULL -> {
                            manualGapCount = 0
                            hitMaxHeight = true
                            refreshOverlayStatus()
                            return@post
                        }
                        ScrollStitcher.OfferResult.NO_MATCH_MOVED -> {
                            if (stitcher.frameCount >= 2) {
                                manualGapCount++
                                if (manualGapCount >= 2) {
                                    overlay.showSubtitle(getString(R.string.overlay_gap_hint), isWarn = true)
                                }
                            }
                        }
                        ScrollStitcher.OfferResult.SCROLLED_UP -> {
                            if (stitcher.frameCount >= 2) {
                                overlay.showSubtitle(getString(R.string.overlay_scroll_up_hint), isWarn = true)
                            }
                        }
                        ScrollStitcher.OfferResult.STATIC,
                        ScrollStitcher.OfferResult.FIRST_FRAME -> Unit
                    }

                    if (stopRequested.get() || cancelRequested.get() || sessionExpired()) {
                        finishSession(cancelRequested.get())
                    } else {
                        mainHandler.postDelayed({ manualTick(gen) }, MANUAL_POLL_MS)
                    }
                }
            }
        }
    }

    // --------------------------------------------------------- continuous pipelined auto mode

    private fun startAutoPipeline(gen: Int) {
        if (!isCurrent(gen) || sessionMode != CaptureMode.AUTO) return
        lastAutoProgressMs = SystemClock.uptimeMillis()
        autoStaticSweeps = 0
        autoNoMatchCount = 0
        autoGestureStep(gen, alternateX = false)
        mainHandler.postDelayed({ autoSampleTick(gen) }, sessionSpeed.sampleIntervalMs)
    }

    private fun autoGestureStep(gen: Int, alternateX: Boolean) {
        if (!isCurrent(gen) || sessionMode != CaptureMode.AUTO || reachedBottom || hitMaxHeight) return
        if (stopRequested.get() || cancelRequested.get() || sessionExpired()) {
            finishSession(cancelRequested.get())
            return
        }

        val sweepStartMs = SystemClock.uptimeMillis()
        scrollGlide(gen = gen, alternateX = alternateX) { completed ->
            if (!isCurrent(gen) || sessionMode != CaptureMode.AUTO) return@scrollGlide
            if (cancelRequested.get() || stopRequested.get()) {
                finishSession(cancelRequested.get())
                return@scrollGlide
            }
            if (!completed) {
                Log.d(TAG, "auto gesture cancelled -> switching to manual")
                switchToManual(byUser = true)
                return@scrollGlide
            }
            if (reachedBottom || hitMaxHeight) return@scrollGlide

            if (lastAutoProgressMs > sweepStartMs) {
                autoStaticSweeps = 0
                mainHandler.postDelayed({ autoGestureStep(gen, alternateX = false) }, AUTO_TURNAROUND_MS)
            } else {
                autoStaticSweeps++
                mainHandler.postDelayed({
                    if (!isCurrent(gen) || sessionMode != CaptureMode.AUTO || reachedBottom || hitMaxHeight) {
                        return@postDelayed
                    }
                    if (lastAutoProgressMs > sweepStartMs) {
                        autoStaticSweeps = 0
                        autoGestureStep(gen, alternateX = false)
                    } else if (autoStaticSweeps == 1) {
                        Log.d(TAG, "auto: static sweep 1, retrying alternate x")
                        autoGestureStep(gen, alternateX = true)
                    } else {
                        Log.d(TAG, "auto: reached bottom")
                        reachedBottom = true
                        if (AppPrefs.isAutoFinishOnBottom(this)) {
                            finishSession(cancelled = false)
                        } else {
                            refreshOverlayStatus()
                        }
                    }
                }, AUTO_STATIC_SETTLE_MS)
            }
        }
    }

    private fun autoSampleTick(gen: Int) {
        if (!isCurrent(gen) || sessionMode != CaptureMode.AUTO || reachedBottom || hitMaxHeight) return
        val stitcher = sessionStitcher ?: return
        if (stopRequested.get() || cancelRequested.get() || sessionExpired()) {
            finishSession(cancelRequested.get())
            return
        }
        if (stitcher.isFull) {
            hitMaxHeight = true
            refreshOverlayStatus()
            return
        }

        takeShotRespectingInterval(RETRY_ATTEMPTS) { frame ->
            if (!isCurrent(gen) || sessionMode != CaptureMode.AUTO || reachedBottom || hitMaxHeight) {
                frame?.recycle()
                return@takeShotRespectingInterval
            }
            if (frame == null) {
                scheduleNextAutoSample(gen)
                return@takeShotRespectingInterval
            }

            val topExcl = currentTopExcludePx()
            val botExcl = currentBottomExcludePx()
            workHandler.post {
                if (!isCurrent(gen) || sessionMode != CaptureMode.AUTO) {
                    frame.recycle()
                    return@post
                }
                val result = stitcher.offer(frame, bottomExcludePx = botExcl, topExcludePx = topExcl)
                frame.recycle()
                mainHandler.post {
                    if (!isCurrent(gen) || sessionMode != CaptureMode.AUTO || reachedBottom || hitMaxHeight) {
                        return@post
                    }
                    when (result) {
                        ScrollStitcher.OfferResult.ADDED,
                        ScrollStitcher.OfferResult.REBASED,
                        ScrollStitcher.OfferResult.FIRST_FRAME -> {
                            lastAutoProgressMs = SystemClock.uptimeMillis()
                            autoNoMatchCount = 0
                            autoStaticSweeps = 0
                            refreshOverlayStatus()
                        }
                        ScrollStitcher.OfferResult.FULL -> {
                            lastAutoProgressMs = SystemClock.uptimeMillis()
                            hitMaxHeight = true
                            refreshOverlayStatus()
                            return@post
                        }
                        ScrollStitcher.OfferResult.STATIC,
                        ScrollStitcher.OfferResult.REBASING -> {
                            autoNoMatchCount = 0
                        }
                        ScrollStitcher.OfferResult.NO_MATCH_MOVED,
                        ScrollStitcher.OfferResult.SCROLLED_UP -> {
                            if (!injectedGesture.get()) {
                                autoNoMatchCount++
                                if (autoNoMatchCount >= AUTO_MAX_CONSECUTIVE_UNMATCHED) {
                                    Log.d(TAG, "auto: repeated unmatched ($result), pausing to manual")
                                    switchToManual(
                                        byUser = false,
                                        customSubtitle = getString(R.string.overlay_auto_paused_hint)
                                    )
                                    return@post
                                }
                            }
                        }
                    }
                    scheduleNextAutoSample(gen)
                }
            }
        }
    }

    private fun scheduleNextAutoSample(gen: Int) {
        val elapsed = SystemClock.uptimeMillis() - lastShotAtMs
        val delay = max(40L, sessionSpeed.sampleIntervalMs - elapsed)
        mainHandler.postDelayed({ autoSampleTick(gen) }, delay)
    }

    private fun onOverlayOutsideTouch(event: MotionEvent) {
        if (!capturing.get() || sessionFinished.get()) return
        if (sessionMode != CaptureMode.AUTO) return
        val dev = if (event.deviceId > 0) InputDevice.getDevice(event.deviceId) else null
        val isPhysical = dev != null && !dev.isVirtual && (
            dev.supportsSource(InputDevice.SOURCE_TOUCHSCREEN) ||
                dev.supportsSource(InputDevice.SOURCE_STYLUS)
            )
        if (!autoTouchGuard.shouldSwitchToManual(SystemClock.uptimeMillis(), isPhysical)) {
            Log.d(TAG, "ignored synthetic ACTION_OUTSIDE deviceId=${event.deviceId}")
            return
        }
        Log.d(TAG, "user outside touch detected (deviceId=${event.deviceId}, physical=$isPhysical) -> switching to manual")
        switchToManual(byUser = true)
    }

    private fun switchToManual(byUser: Boolean, customSubtitle: String? = null) {
        if (!capturing.get() || sessionFinished.get()) return
        val wasAuto = sessionMode == CaptureMode.AUTO
        if (!wasAuto && customSubtitle == null) return
        sessionMode = CaptureMode.MANUAL
        reachedBottom = false
        manualGapCount = 0
        autoTouchGuard.reset()
        val gen = ++sessionGeneration
        mainHandler.post {
            if (!isCurrent(gen)) return@post
            refreshOverlayStatus(switchedByUser = byUser, customSubtitle = customSubtitle)
            manualTick(gen)
        }
    }

    private fun toggleModeFromOverlay() {
        if (!capturing.get() || sessionFinished.get() || hitMaxHeight) return
        if (sessionMode == CaptureMode.AUTO && !reachedBottom) {
            switchToManual(byUser = false)
        } else {
            sessionMode = CaptureMode.AUTO
            reachedBottom = false
            val gen = ++sessionGeneration
            refreshOverlayStatus()
            startAutoPipeline(gen)
        }
    }

    // ---------------------------------------------------------- screenshot

    private fun takeShotRespectingInterval(attemptsLeft: Int, onResult: (Bitmap?) -> Unit) {
        val elapsed = SystemClock.uptimeMillis() - lastShotAtMs
        val wait = MIN_SHOT_INTERVAL_MS - elapsed
        if (wait > 0) {
            mainHandler.postDelayed({ takeShotWithRetry(attemptsLeft, onResult) }, wait)
        } else {
            takeShotWithRetry(attemptsLeft, onResult)
        }
    }

    private fun takeShotWithRetry(attemptsLeft: Int, onResult: (Bitmap?) -> Unit) {
        lastShotAtMs = SystemClock.uptimeMillis()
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
                    Log.w(TAG, "takeScreenshot failed: errorCode=$errorCode attemptsLeft=$attemptsLeft")
                    val retryDelay = if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                        RATE_LIMIT_RETRY_MS
                    } else {
                        RETRY_DELAY_MS
                    }
                    if (attemptsLeft > 1) {
                        mainHandler.postDelayed({
                            takeShotWithRetry(attemptsLeft - 1, onResult)
                        }, retryDelay)
                    } else {
                        mainHandler.post { onResult(null) }
                    }
                }
            }
        )
    }

    // ----------------------------------------------------------- gestures

    private fun findScrollableBounds(): Rect? {
        val root = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        } ?: return null

        var bestRect: Rect? = null
        var bestArea = 0L
        val minW = (screenWidthPx * 0.25f).toInt()
        val minH = (screenHeightPx * 0.30f).toInt()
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

    /**
     * Smooth segmented continuous glide + 2px dy=0 micro-hold so momentum decays
     * cleanly to zero, while allowing instant mid-glide handoff to manual mode.
     */
    private fun scrollGlide(gen: Int, alternateX: Boolean, onDone: (Boolean) -> Unit) {
        val speed = sessionSpeed
        val safeTop = max((statusBarPx + dp(48)), currentTopExcludePx() + dp(24)).toFloat()
        val bottomGuard = max(overlayExcludeBottomPx, navBarPx + dp(12))
        val safeBottom = max(safeTop + dp(120), (screenHeightPx - bottomGuard - dp(24)).toFloat())
        val baseSpan = screenHeightPx * speed.spanFraction

        val win = activeWindowBounds
        val bounds = findScrollableBounds()
        val x: Float
        val yStart: Float
        val yEnd: Float

        val region = bounds ?: win
        if (region != null) {
            val insetX = region.width() * (if (alternateX) 0.28f else 0.50f)
            x = (region.left + insetX).coerceIn(dp(24).toFloat(), (screenWidthPx - dp(24)).toFloat())
            val availTop = max(safeTop, (region.top + dp(32)).toFloat())
            val availBottom = min(safeBottom, (region.bottom - dp(32)).toFloat())
            if (availBottom - availTop >= screenHeightPx * 0.25f) {
                val span = min(availBottom - availTop, baseSpan)
                yStart = min(availBottom, availTop + (availBottom - availTop) * 0.85f)
                yEnd = max(availTop, yStart - span)
            } else {
                yStart = min(safeBottom, screenHeightPx * 0.76f)
                yEnd = max(safeTop, yStart - baseSpan)
            }
        } else {
            x = screenWidthPx * (if (alternateX) 0.28f else 0.50f)
            yStart = min(safeBottom, screenHeightPx * 0.76f)
            yEnd = max(safeTop, yStart - baseSpan)
        }

        val segmentCount = GLIDE_SEGMENTS
        val segDuration = max(60L, speed.glideMs / segmentCount)
        val totalDelta = yEnd - yStart

        fun isAutoStillActive(): Boolean =
            isCurrent(gen) && sessionMode == CaptureMode.AUTO &&
                !stopRequested.get() && !cancelRequested.get() &&
                !reachedBottom && !hitMaxHeight

        fun dispatchHold(prevStroke: GestureDescription.StrokeDescription) {
            if (!isAutoStillActive()) {
                finishInjectedGesture()
                return
            }
            val holdX = if (x + 2f < screenWidthPx) x + 2f else x - 2f
            val holdPath = Path().apply {
                moveTo(x, yEnd)
                lineTo(holdX, yEnd)
            }
            val hold = prevStroke.continueStroke(holdPath, 0, speed.holdMs, /* willContinue = */ false)
            val ok = dispatchGesture(
                GestureDescription.Builder().addStroke(hold).build(),
                object : GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) {
                        finishInjectedGesture()
                        onDone(true)
                    }

                    override fun onCancelled(g: GestureDescription?) {
                        finishInjectedGesture()
                        onDone(false)
                    }
                },
                mainHandler
            )
            if (!ok) {
                finishInjectedGesture()
                onDone(false)
            }
        }

        fun dispatchSegment(index: Int, prevStroke: GestureDescription.StrokeDescription?) {
            if (!isAutoStillActive()) {
                finishInjectedGesture()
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
                injectedGesture.set(true)
                autoTouchGuard.onInjectedDownSent(SystemClock.uptimeMillis())
            }
            val ok = dispatchGesture(
                GestureDescription.Builder().addStroke(stroke).build(),
                object : GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) {
                        if (!isAutoStillActive()) {
                            finishInjectedGesture()
                            return
                        }
                        if (index + 1 < segmentCount) {
                            dispatchSegment(index + 1, stroke)
                        } else {
                            dispatchHold(stroke)
                        }
                    }

                    override fun onCancelled(g: GestureDescription?) {
                        finishInjectedGesture()
                        onDone(false)
                    }
                },
                mainHandler
            )
            if (!ok) {
                finishInjectedGesture()
                onDone(false)
            }
        }

        dispatchSegment(0, null)
    }

    private fun finishInjectedGesture() {
        injectedGesture.set(false)
        autoTouchGuard.onInjectedGestureEnded()
        lastInjectedGestureEnd = SystemClock.uptimeMillis()
    }

    // ---------------------------------------------------------- helpers

    private fun refreshOverlayStatus(switchedByUser: Boolean = false, customSubtitle: String? = null) {
        val stitcher = sessionStitcher
        val progress = if (stitcher != null && stitcher.maxHeight > 0) {
            stitcher.totalHeightPx.toFloat() / stitcher.maxHeight.toFloat()
        } else {
            0f
        }
        overlay.updateStatus(
            mode = sessionMode,
            screenCount = stitcher?.screenCount ?: 1f,
            heightProgress = progress,
            reachedBottom = reachedBottom,
            hitMaxHeight = hitMaxHeight,
            switchedByUser = switchedByUser,
            customSubtitle = customSubtitle
        )
    }

    private fun updateDisplayGeometry() {
        val wm = getSystemService(WindowManager::class.java)
        if (wm != null) {
            val metrics = wm.maximumWindowMetrics
            screenWidthPx = metrics.bounds.width()
            screenHeightPx = metrics.bounds.height()
            val insets = metrics.windowInsets
            statusBarPx = insets.getInsetsIgnoringVisibility(
                WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()
            ).top
            navBarPx = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
        } else {
            val dm = resources.displayMetrics
            screenWidthPx = dm.widthPixels
            screenHeightPx = dm.heightPixels
            statusBarPx = systemDimen("status_bar_height")
            navBarPx = systemDimen("navigation_bar_height")
        }
        overlayMarginTopPx = statusBarPx + dp(8)
        overlayMarginBottomPx = navBarPx + dp(12)
        overlayExcludeTopPx = overlayBarHeightPx() + overlayMarginTopPx + dp(4)
        overlayExcludeBottomPx = overlayBarHeightPx() + overlayMarginBottomPx + dp(4)
    }

    private fun overlayBarHeightPx(): Int =
        resources.getDimensionPixelSize(R.dimen.overlay_bar_height)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun systemDimen(name: String): Int {
        val res = android.content.res.Resources.getSystem()
        val id = res.getIdentifier(name, "dimen", "android")
        return if (id > 0) res.getDimensionPixelSize(id) else 0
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
        private const val MAX_SHADE_WAIT_ATTEMPTS = 15
        private const val SHADE_POLL_MS = 100L
        private const val SETTLE_AFTER_SHADE_MS = 280L

        private const val RETRY_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 350L
        private const val RATE_LIMIT_RETRY_MS = 220L
        private const val MIN_SHOT_INTERVAL_MS = 360L
        private const val OVERLAY_SETTLE_DELAY_MS = 120L
        private const val FINAL_OVERLAY_HIDE_MS = 140L
        private const val MANUAL_POLL_MS = 360L
        private const val MAX_SESSION_MS = 5 * 60 * 1000L

        private const val AUTO_TURNAROUND_MS = 40L
        private const val AUTO_STATIC_SETTLE_MS = 260L
        private const val AUTO_GESTURE_IGNORE_MS = 220L
        private const val AUTO_MAX_CONSECUTIVE_UNMATCHED = 4
        private const val GLIDE_SEGMENTS = 4
        private const val MAX_A11Y_NODES = 120
    }
}
