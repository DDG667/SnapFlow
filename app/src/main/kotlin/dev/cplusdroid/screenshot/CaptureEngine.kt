package dev.cplusdroid.screenshot

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowManager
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
 * Shared screenshot & scrolling-capture state machine decoupled from the privileged transport
 * ([CaptureBackend]), supporting Accessibility, Shizuku, and Root seamlessly.
 */
object CaptureEngine {

    private const val TAG = "CaptureEngine"
    private const val MAX_SHADE_WAIT_ATTEMPTS = 15
    private const val SHADE_POLL_MS = 100L
    private const val SETTLE_AFTER_SHADE_MS = 280L

    private const val RETRY_ATTEMPTS = 3
    private const val RETRY_DELAY_MS = 280L
    private const val DEFAULT_MIN_SHOT_INTERVAL_MS = 360L
    private const val OVERLAY_SETTLE_DELAY_MS = 120L
    private const val FINAL_OVERLAY_HIDE_MS = 140L
    private const val MANUAL_POLL_MS = 360L
    private const val MAX_SESSION_MS = 5 * 60 * 1000L

    private const val AUTO_TURNAROUND_MS = 40L
    private const val AUTO_STATIC_SETTLE_MS = 260L
    private const val AUTO_GESTURE_IGNORE_MS = 220L
    private const val AUTO_MAX_CONSECUTIVE_UNMATCHED = 4

    private val mainHandler = Handler(Looper.getMainLooper())
    private val workThread = HandlerThread("capture-work").apply { start() }
    private val workHandler = Handler(workThread.looper)

    @Volatile
    private var appContext: Context? = null
    private var overlay: CaptureOverlayController? = null
    private var countdownOverlay: CountdownOverlayController? = null

    private val capturing = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private val injectedGesture = AtomicBoolean(false)
    private val sessionFinished = AtomicBoolean(false)
    private val autoTouchGuard = AutoTouchGuard()

    @Volatile private var activeBackend: CaptureBackend? = null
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

    @Synchronized
    private fun ensureContext(context: Context): Context {
        val existing = appContext
        if (existing != null) return existing
        val app = context.applicationContext
        appContext = app
        return app
    }

    fun startDelayedCapture(context: Context, seconds: Int, onReady: () -> Unit) {
        val app = ensureContext(context)
        if (seconds <= 0) {
            onReady()
            return
        }
        if (capturing.get()) return
        val backend = CaptureBackendManager.resolveActiveBackend(app)
        val hostContext = backend?.overlayHostContext(app) ?: app
        val windowType = backend?.overlayWindowType
            ?: WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        ScrollCaptureService.instance?.hideAssistOverlay()
        updateDisplayGeometry(app)
        countdownOverlay?.cancel()
        val countdown = CountdownOverlayController(hostContext)
        countdownOverlay = countdown
        countdown.start(
            seconds = seconds,
            topMarginPx = statusBarPx,
            overlayWindowType = windowType
        ) {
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
        countdownOverlay?.cancel()
        if (!capturing.get() || sessionFinished.get()) return
        cancelRequested.set(true)
        stopRequested.set(true)
        activeBackend?.cancelActiveSwipe()
        Log.d(TAG, "cancel requested")
        finishSession(cancelled = true)
    }

    fun onExternalScrollEvent() {
        if (!capturing.get() || sessionFinished.get()) return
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

    // ------------------------------------------------------------- single frame

    fun captureSingleFrame(
        context: Context,
        waitForShade: Boolean,
        onResult: (FrameSnapshot?) -> Unit
    ) {
        val app = ensureContext(context)
        val backend = CaptureBackendManager.resolveActiveBackend(app)
        if (backend == null) {
            mainHandler.post { onResult(null) }
            return
        }
        if (!capturing.compareAndSet(false, true)) {
            mainHandler.post { onResult(null) }
            return
        }
        activeBackend = backend
        countdownOverlay?.cancel()
        ScrollCaptureService.instance?.hideAssistOverlay()
        updateDisplayGeometry(app)

        val takeNow = {
            workHandler.post {
                val winBounds = backend.getActiveWindowBounds(app, screenWidthPx, screenHeightPx)
                mainHandler.post {
                    val minGap = backend.minShotIntervalMs
                    val delay = max(0L, minGap - (SystemClock.uptimeMillis() - lastShotAtMs))
                    mainHandler.postDelayed({
                        takeShotWithRetry(app, backend, RETRY_ATTEMPTS) { bmp ->
                            capturing.set(false)
                            activeBackend = null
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
            }
        }

        if (waitForShade) {
            waitForShadeDismiss(app, backend, attempt = 0) {
                takeNow()
            }
        } else {
            takeNow()
        }
    }

    private fun waitForShadeDismiss(
        app: Context,
        backend: CaptureBackend,
        attempt: Int,
        onReady: () -> Unit
    ) {
        workHandler.post {
            val shadeOpen = backend.isSystemShadeOpen(app)
            mainHandler.post {
                if (shadeOpen && attempt < MAX_SHADE_WAIT_ATTEMPTS) {
                    mainHandler.postDelayed(
                        { waitForShadeDismiss(app, backend, attempt + 1, onReady) },
                        SHADE_POLL_MS
                    )
                    return@post
                }
                if (attempt > 0) {
                    mainHandler.postDelayed(onReady, SETTLE_AFTER_SHADE_MS)
                } else {
                    onReady()
                }
            }
        }
    }

    // ------------------------------------------------------------- scroll session

    fun capture(
        context: Context,
        initialMode: CaptureMode,
        onResult: (Bitmap?, Boolean) -> Unit
    ) {
        val app = ensureContext(context)
        val backend = CaptureBackendManager.resolveActiveBackend(app)
        if (backend == null) {
            Log.w(TAG, "capture requested with no active backend")
            mainHandler.post { onResult(null, false) }
            return
        }
        Log.d(TAG, "capture start backend=${backend.kind} mode=$initialMode")
        if (!capturing.compareAndSet(false, true)) {
            Log.d(TAG, "capture already running")
            mainHandler.post { onResult(null, false) }
            return
        }

        activeBackend = backend
        backend.onSessionStart(app)
        countdownOverlay?.cancel()
        ScrollCaptureService.instance?.hideAssistOverlay()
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
        sessionSpeed = AppPrefs.getScrollSpeed(app)
        overlayDockedTop = AppPrefs.isOverlayDockTop(app)
        sessionStart = SystemClock.uptimeMillis()

        updateDisplayGeometry(app)
        val trimBars = AppPrefs.isTrimSystemBars(app)
        val diagEnabled = AppPrefs.isDiagnosticsEnabled(app)

        sessionResult = onResult
        val gen = ++sessionGeneration

        waitForTargetAppReady(app, backend, gen, attempt = 0) {
            if (!isCurrent(gen)) return@waitForTargetAppReady
            workHandler.post {
                if (!isCurrent(gen)) return@post
                val winBounds = backend.getActiveWindowBounds(app, screenWidthPx, screenHeightPx)
                activeWindowBounds = winBounds
                val diag = if (diagEnabled) {
                    StitchDiagnostics.Session(
                        appContext = app,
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
                    cacheDir = app.cacheDir,
                    diagnostics = diag
                )
                sessionStitcher = stitcher

                mainHandler.post {
                    if (!isCurrent(gen)) return@post
                    // Capture Frame 1 cleanly BEFORE showing the floating control pill.
                    takeShotWithRetry(app, backend, RETRY_ATTEMPTS) { frame ->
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
                                overlay?.hide()
                                val sessionOverlay = CaptureOverlayController(backend.overlayHostContext(app))
                                overlay = sessionOverlay
                                val shown = sessionOverlay.show(
                                    overlayWindowType = backend.overlayWindowType,
                                    screenWidthPx = screenWidthPx,
                                    screenHeightPx = screenHeightPx,
                                    topMarginPx = overlayMarginTopPx,
                                    bottomMarginPx = overlayMarginBottomPx,
                                    barHeightPx = overlayBarHeightPx(app),
                                    initialDockTop = overlayDockedTop,
                                    onToggleMode = { toggleModeFromOverlay() },
                                    onCancel = { cancelCapture() },
                                    onDone = { requestStop() },
                                    onDockChanged = { dockedTop -> overlayDockedTop = dockedTop },
                                    onOutsideTouch = { ev -> onOverlayOutsideTouch(ev) }
                                ) == true
                                if (!shown) {
                                    Log.w(TAG, "failed to add control overlay")
                                }
                                refreshOverlayStatus()
                                mainHandler.postDelayed({
                                    if (isCurrent(gen)) startLoop(gen)
                                }, OVERLAY_SETTLE_DELAY_MS)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun waitForTargetAppReady(
        app: Context,
        backend: CaptureBackend,
        gen: Int,
        attempt: Int,
        onReady: () -> Unit
    ) {
        if (!isCurrent(gen)) return
        workHandler.post {
            if (!isCurrent(gen)) return@post
            val shadeStillOpen = backend.isSystemShadeOpen(app)
            mainHandler.post {
                if (!isCurrent(gen)) return@post
                if (shadeStillOpen && attempt < MAX_SHADE_WAIT_ATTEMPTS) {
                    mainHandler.postDelayed({
                        waitForTargetAppReady(app, backend, gen, attempt + 1, onReady)
                    }, SHADE_POLL_MS)
                    return@post
                }
                if (attempt > 0) {
                    Log.d(TAG, "target window ready after ${attempt * SHADE_POLL_MS}ms")
                    mainHandler.postDelayed({
                        if (isCurrent(gen)) onReady()
                    }, SETTLE_AFTER_SHADE_MS)
                } else {
                    onReady()
                }
            }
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
        val app = appContext
        val backend = activeBackend
        val gen = ++sessionGeneration
        val stitcher = sessionStitcher
        val diag = sessionDiagnostics
        val result = sessionResult
        autoTouchGuard.reset()
        backend?.cancelActiveSwipe()
        sessionStitcher = null
        sessionDiagnostics = null
        sessionResult = null
        activeWindowBounds = null

        mainHandler.post {
            overlay?.hide()
            overlay = null
            if (cancelled || stitcher == null || stitcher.frameCount == 0 || app == null || backend == null) {
                workHandler.post {
                    val frames = stitcher?.frameCount ?: 0
                    stitcher?.recycle()
                    diag?.finish(cancelled = cancelled, finalWidth = 0, finalHeight = 0, frameCount = frames)
                    backend?.onSessionEnd()
                    mainHandler.post {
                        activeBackend = null
                        capturing.set(false)
                        result?.invoke(null, cancelled)
                    }
                }
                return@post
            }

            val elapsed = SystemClock.uptimeMillis() - lastShotAtMs
            val waitMs = max(FINAL_OVERLAY_HIDE_MS, backend.minShotIntervalMs - elapsed)
            mainHandler.postDelayed({
                if (gen != sessionGeneration) return@postDelayed
                takeShotWithRetry(app, backend, 2) { cleanFrame ->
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
                        backend.onSessionEnd()
                        mainHandler.post {
                            activeBackend = null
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
        val app = appContext ?: return
        val backend = activeBackend ?: return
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

        takeShotRespectingInterval(app, backend, RETRY_ATTEMPTS) { frame ->
            if (!isCurrent(gen) || sessionMode != CaptureMode.MANUAL) {
                frame?.recycle()
                return@takeShotRespectingInterval
            }
            if (frame == null) {
                Log.w(TAG, "manual capture failed")
                overlay?.showSubtitle(app.getString(R.string.overlay_capture_failed), isWarn = true)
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
                                    overlay?.showSubtitle(app.getString(R.string.overlay_gap_hint), isWarn = true)
                                }
                            }
                        }
                        ScrollStitcher.OfferResult.SCROLLED_UP -> {
                            if (stitcher.frameCount >= 2) {
                                overlay?.showSubtitle(app.getString(R.string.overlay_scroll_up_hint), isWarn = true)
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
        val app = appContext ?: return
        val backend = activeBackend ?: return
        if (!isCurrent(gen) || sessionMode != CaptureMode.AUTO || reachedBottom || hitMaxHeight) return
        if (stopRequested.get() || cancelRequested.get() || sessionExpired()) {
            finishSession(cancelRequested.get())
            return
        }

        val sweepStartMs = SystemClock.uptimeMillis()
        scrollGlide(app, backend, gen = gen, alternateX = alternateX) { completed ->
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
                        if (AppPrefs.isAutoFinishOnBottom(app)) {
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
        val app = appContext ?: return
        val backend = activeBackend ?: return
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

        takeShotRespectingInterval(app, backend, RETRY_ATTEMPTS) { frame ->
            if (!isCurrent(gen) || sessionMode != CaptureMode.AUTO || reachedBottom || hitMaxHeight) {
                frame?.recycle()
                return@takeShotRespectingInterval
            }
            if (frame == null) {
                scheduleNextAutoSample(gen, backend)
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
                                        customSubtitle = app.getString(R.string.overlay_auto_paused_hint)
                                    )
                                    return@post
                                }
                            }
                        }
                    }
                    scheduleNextAutoSample(gen, backend)
                }
            }
        }
    }

    private fun scheduleNextAutoSample(gen: Int, backend: CaptureBackend) {
        val elapsed = SystemClock.uptimeMillis() - lastShotAtMs
        val targetInterval = max(backend.minShotIntervalMs, sessionSpeed.sampleIntervalMs)
        val delay = max(40L, targetInterval - elapsed)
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
        activeBackend?.cancelActiveSwipe()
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
            activeBackend?.cancelActiveSwipe()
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

    private fun takeShotRespectingInterval(
        app: Context,
        backend: CaptureBackend,
        attemptsLeft: Int,
        onResult: (Bitmap?) -> Unit
    ) {
        val elapsed = SystemClock.uptimeMillis() - lastShotAtMs
        val wait = backend.minShotIntervalMs - elapsed
        if (wait > 0) {
            mainHandler.postDelayed({ takeShotWithRetry(app, backend, attemptsLeft, onResult) }, wait)
        } else {
            takeShotWithRetry(app, backend, attemptsLeft, onResult)
        }
    }

    private fun takeShotWithRetry(
        app: Context,
        backend: CaptureBackend,
        attemptsLeft: Int,
        onResult: (Bitmap?) -> Unit
    ) {
        lastShotAtMs = SystemClock.uptimeMillis()
        backend.takeScreenshot(app) { bmp ->
            if (bmp != null) {
                onResult(bmp)
            } else if (attemptsLeft > 1 && capturing.get() && !cancelRequested.get()) {
                Log.w(TAG, "takeScreenshot returned null (${backend.kind}); retrying attemptsLeft=${attemptsLeft - 1}")
                mainHandler.postDelayed({
                    takeShotWithRetry(app, backend, attemptsLeft - 1, onResult)
                }, RETRY_DELAY_MS)
            } else {
                onResult(null)
            }
        }
    }

    // ----------------------------------------------------------- gestures

    private fun scrollGlide(
        app: Context,
        backend: CaptureBackend,
        gen: Int,
        alternateX: Boolean,
        onDone: (Boolean) -> Unit
    ) {
        val speed = sessionSpeed
        val safeTop = max((statusBarPx + dp(app, 48)), currentTopExcludePx() + dp(app, 24)).toFloat()
        val bottomGuard = max(overlayExcludeBottomPx, navBarPx + dp(app, 12))
        val safeBottom = max(safeTop + dp(app, 120), (screenHeightPx - bottomGuard - dp(app, 24)).toFloat())
        val baseSpan = screenHeightPx * speed.spanFraction

        val win = activeWindowBounds
        val bounds = backend.findScrollableBounds(app, screenWidthPx, screenHeightPx)
        val x: Float
        val yStart: Float
        val yEnd: Float

        val region = bounds ?: win
        if (region != null) {
            val insetX = region.width() * (if (alternateX) 0.28f else 0.50f)
            x = (region.left + insetX).coerceIn(dp(app, 24).toFloat(), (screenWidthPx - dp(app, 24)).toFloat())
            val availTop = max(safeTop, (region.top + dp(app, 32)).toFloat())
            val availBottom = min(safeBottom, (region.bottom - dp(app, 32)).toFloat())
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

        if (!isCurrent(gen) || sessionMode != CaptureMode.AUTO) {
            onDone(false)
            return
        }

        backend.performGlideSwipe(
            context = app,
            x = x,
            yStart = yStart,
            yEnd = yEnd,
            glideMs = speed.glideMs,
            holdMs = speed.holdMs,
            screenWidthPx = screenWidthPx,
            onDownSent = {
                injectedGesture.set(true)
                autoTouchGuard.onInjectedDownSent(SystemClock.uptimeMillis())
            },
            onDone = { completed ->
                injectedGesture.set(false)
                autoTouchGuard.onInjectedGestureEnded()
                lastInjectedGestureEnd = SystemClock.uptimeMillis()
                onDone(completed)
            }
        )
    }

    // ---------------------------------------------------------- helpers

    private fun refreshOverlayStatus(switchedByUser: Boolean = false, customSubtitle: String? = null) {
        val stitcher = sessionStitcher
        val progress = if (stitcher != null && stitcher.maxHeight > 0) {
            stitcher.totalHeightPx.toFloat() / stitcher.maxHeight.toFloat()
        } else {
            0f
        }
        overlay?.updateStatus(
            mode = sessionMode,
            screenCount = stitcher?.screenCount ?: 1f,
            heightProgress = progress,
            reachedBottom = reachedBottom,
            hitMaxHeight = hitMaxHeight,
            switchedByUser = switchedByUser,
            customSubtitle = customSubtitle
        )
    }

    private fun updateDisplayGeometry(app: Context) {
        val wm = app.getSystemService(WindowManager::class.java)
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
            val dm = app.resources.displayMetrics
            screenWidthPx = dm.widthPixels
            screenHeightPx = dm.heightPixels
            statusBarPx = systemDimen("status_bar_height")
            navBarPx = systemDimen("navigation_bar_height")
        }
        overlayMarginTopPx = statusBarPx + dp(app, 8)
        overlayMarginBottomPx = navBarPx + dp(app, 12)
        overlayExcludeTopPx = overlayBarHeightPx(app) + overlayMarginTopPx + dp(app, 4)
        overlayExcludeBottomPx = overlayBarHeightPx(app) + overlayMarginBottomPx + dp(app, 4)
    }

    private fun overlayBarHeightPx(app: Context): Int =
        app.resources.getDimensionPixelSize(R.dimen.overlay_bar_height)

    private fun dp(app: Context, value: Int): Int =
        (value * app.resources.displayMetrics.density).roundToInt()

    private fun systemDimen(name: String): Int {
        val res = Resources.getSystem()
        val id = res.getIdentifier(name, "dimen", "android")
        return if (id > 0) res.getDimensionPixelSize(id) else 0
    }
}
