package dev.cplusdroid.screenshot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lossless ARGB_8888 incremental stitcher backed by [StitchEngine].
 *
 * Supports:
 * - Split-screen / freeform active window cropping ([windowBounds])
 * - Dynamic top/bottom overlay exclusion ([offer] with `topExcludePx` & `bottomExcludePx`)
 * - Frame-1 transition rebasing when a shade or animation is still settling
 * - Disk-backed strip spilling ([cacheDir]) to keep heap usage bounded on tall pages
 * - Optional automatic trimming of status and navigation bars on final export
 */
class ScrollStitcher(
    private val statusBarPx: Int,
    private val navBarPx: Int = 0,
    private val trimSystemBars: Boolean = false,
    private val windowBounds: Rect? = null,
    private val cacheDir: File? = null,
    private val diagnostics: StitchDiagnostics.Session? = null,
    val maxHeight: Int = DEFAULT_MAX_HEIGHT,
    private val maxWidth: Int = DEFAULT_MAX_WIDTH
) {

    enum class OfferResult {
        FIRST_FRAME,
        REBASING,
        REBASED,
        ADDED,
        STATIC,
        SCROLLED_UP,
        NO_MATCH_MOVED,
        FULL
    }

    private sealed class CommittedStrip(val width: Int, val height: Int) {
        class InMemory(val bitmap: Bitmap) : CommittedStrip(bitmap.width, bitmap.height)
        class Spilled(val file: File, width: Int, height: Int) : CommittedStrip(width, height)
    }

    private val committedStrips = ArrayList<CommittedStrip>()
    private var committedHeight = 0
    private var inMemoryStripBytes = 0L
    private var spillDir: File? = null
    private var spillCounter = 0

    private var targetW = 0
    private var scale = 1f
    private var cropRect: Rect? = null
    private var frameH = 0
    private var scaledStatusBarPx = 0
    private var scaledNavBarPx = 0

    private var tailFrame: Bitmap? = null
    private var tailSignature: StitchEngine.FrameSignature? = null
    private var tailStartY = 0
    private var tailSafeTop = 0
    private var tailSafeBottom = 0

    private var pendingRebaseFrame: Bitmap? = null
    private var pendingRebaseSig: StitchEngine.FrameSignature? = null
    private var pendingRebaseSafeTop = 0
    private var pendingRebaseSafeBottom = 0

    @Volatile var frameCount = 0
        private set

    @Volatile var totalHeightPx = 0
        private set

    @Volatile var screenHeightPx = 0
        private set

    val isFull: Boolean
        get() = totalHeightPx >= maxHeight

    val screenCount: Float
        get() = if (screenHeightPx > 0) totalHeightPx.toFloat() / screenHeightPx else 0f

    fun offer(
        frame: Bitmap,
        bottomExcludePx: Int,
        topExcludePx: Int = 0
    ): OfferResult {
        ensureGeometry(frame)
        val currCopy = prepareFrame(frame)
        val currSig = extractSignature(currCopy)
        val safeTop = max(scaledStatusBarPx, scalePx(topExcludePx)).coerceIn(0, frameH)
        val safeBottom = (frameH - max(scaledNavBarPx / 2, scalePx(bottomExcludePx)))
            .coerceIn(safeTop, frameH)

        val prevTail = tailFrame
        val prevSig = tailSignature
        if (prevTail == null || prevSig == null) {
            tailFrame = currCopy
            tailSignature = currSig
            tailStartY = 0
            tailSafeTop = safeTop
            tailSafeBottom = safeBottom
            frameCount = 1
            updateTotalHeight()
            Log.d(TAG, "first frame ${targetW}x$frameH safe=[$safeTop,$safeBottom)")
            diagnostics?.recordFrame(frameCount, OfferResult.FIRST_FRAME, totalH = totalHeightPx)
            return OfferResult.FIRST_FRAME
        }

        val matchTop = max(tailSafeTop, safeTop)
        val matchBottom = min(tailSafeBottom, safeBottom)
        when (val outcome = StitchEngine.match(prevSig, currSig, matchTop, matchBottom)) {
            is StitchEngine.MatchOutcome.Matched -> {
                clearPendingRebase()
                commitMatch(prevTail, outcome, currCopy, currSig, safeTop, safeBottom)
                val res = if (isFull) OfferResult.FULL else OfferResult.ADDED
                diagnostics?.recordFrame(
                    frameCount, res,
                    deltaY = outcome.deltaY, cutY = outcome.cutY, score = outcome.score, totalH = totalHeightPx
                )
                return res
            }
            StitchEngine.MatchOutcome.Static -> {
                clearPendingRebase()
                currCopy.recycle()
                return OfferResult.STATIC
            }
            StitchEngine.MatchOutcome.ScrolledUp,
            StitchEngine.MatchOutcome.NoMatchMoved -> {
                if (frameCount == 1) {
                    return tryRebaseFrame1(prevTail, currCopy, currSig, safeTop, safeBottom)
                }
                currCopy.recycle()
                val res = if (outcome == StitchEngine.MatchOutcome.ScrolledUp) {
                    OfferResult.SCROLLED_UP
                } else {
                    Log.d(TAG, "no match moved (safe=[$matchTop,$matchBottom))")
                    OfferResult.NO_MATCH_MOVED
                }
                diagnostics?.recordFrame(frameCount, res, totalH = totalHeightPx)
                return res
            }
        }
    }

    private fun tryRebaseFrame1(
        poisonedTail: Bitmap,
        currCopy: Bitmap,
        currSig: StitchEngine.FrameSignature,
        safeTop: Int,
        safeBottom: Int
    ): OfferResult {
        val pending = pendingRebaseFrame
        val pendingSig = pendingRebaseSig
        if (pending == null || pendingSig == null) {
            pendingRebaseFrame = currCopy
            pendingRebaseSig = currSig
            pendingRebaseSafeTop = safeTop
            pendingRebaseSafeBottom = safeBottom
            Log.d(TAG, "frame 1 mismatch; staging candidate for rebase")
            return OfferResult.REBASING
        }

        val rebaseTop = max(pendingRebaseSafeTop, safeTop)
        val rebaseBottom = min(pendingRebaseSafeBottom, safeBottom)
        return when (val rebaseOutcome = StitchEngine.match(pendingSig, currSig, rebaseTop, rebaseBottom)) {
            StitchEngine.MatchOutcome.Static -> {
                poisonedTail.recycle()
                currCopy.recycle()
                tailFrame = pending
                tailSignature = pendingSig
                tailStartY = 0
                tailSafeTop = pendingRebaseSafeTop
                tailSafeBottom = pendingRebaseSafeBottom
                pendingRebaseFrame = null
                pendingRebaseSig = null
                pendingRebaseSafeTop = 0
                pendingRebaseSafeBottom = 0
                updateTotalHeight()
                Log.d(TAG, "rebased frame 1 after transition totalH=$totalHeightPx")
                diagnostics?.recordFrame(frameCount, OfferResult.REBASED, totalH = totalHeightPx)
                OfferResult.REBASED
            }
            is StitchEngine.MatchOutcome.Matched -> {
                poisonedTail.recycle()
                tailFrame = pending
                tailSignature = pendingSig
                tailStartY = 0
                tailSafeTop = pendingRebaseSafeTop
                tailSafeBottom = pendingRebaseSafeBottom
                pendingRebaseFrame = null
                pendingRebaseSig = null
                pendingRebaseSafeTop = 0
                pendingRebaseSafeBottom = 0
                commitMatch(pending, rebaseOutcome, currCopy, currSig, safeTop, safeBottom)
                Log.d(TAG, "rebased frame 1 + matched delta=${rebaseOutcome.deltaY} totalH=$totalHeightPx")
                val res = if (isFull) OfferResult.FULL else OfferResult.ADDED
                diagnostics?.recordFrame(
                    frameCount, res,
                    deltaY = rebaseOutcome.deltaY, cutY = rebaseOutcome.cutY,
                    score = rebaseOutcome.score, totalH = totalHeightPx, note = "after_rebase"
                )
                res
            }
            else -> {
                pending.recycle()
                pendingRebaseFrame = currCopy
                pendingRebaseSig = currSig
                pendingRebaseSafeTop = safeTop
                pendingRebaseSafeBottom = safeBottom
                Log.d(TAG, "updating rebase candidate (transition ongoing)")
                OfferResult.REBASING
            }
        }
    }

    private fun commitMatch(
        prevTail: Bitmap,
        outcome: StitchEngine.MatchOutcome.Matched,
        currCopy: Bitmap,
        currSig: StitchEngine.FrameSignature,
        safeTop: Int,
        safeBottom: Int
    ) {
        if (outcome.cutY > tailStartY) {
            val stripH = outcome.cutY - tailStartY
            val strip = crop(prevTail, tailStartY, stripH)
            addCommittedStrip(strip)
            committedHeight += stripH
            tailStartY = (outcome.cutY - outcome.deltaY).coerceIn(0, safeBottom)
        } else {
            tailStartY = (tailStartY - outcome.deltaY).coerceAtLeast(outcome.activeTop)
        }
        prevTail.recycle()
        tailFrame = currCopy
        tailSignature = currSig
        tailSafeTop = safeTop
        tailSafeBottom = safeBottom
        frameCount++
        updateTotalHeight()
        Log.d(
            TAG,
            "matched delta=${outcome.deltaY} cut=${outcome.cutY} " +
                "score=${"%.2f".format(outcome.score)} totalH=$totalHeightPx frames=$frameCount"
        )
    }

    private fun addCommittedStrip(strip: Bitmap) {
        val stripBytes = strip.width.toLong() * strip.height.toLong() * 4L
        if (cacheDir != null && inMemoryStripBytes >= MAX_IN_MEMORY_STRIP_BYTES) {
            val dir = spillDir ?: File(cacheDir, "stitch_${System.nanoTime()}").also {
                it.mkdirs()
                spillDir = it
            }
            val file = File(dir, "strip_${spillCounter++}.rgba")
            try {
                val buffer = ByteBuffer.allocate(stripBytes.toInt())
                strip.copyPixelsToBuffer(buffer)
                file.outputStream().use { out -> out.write(buffer.array()) }
                val w = strip.width
                val h = strip.height
                strip.recycle()
                committedStrips.add(CommittedStrip.Spilled(file, w, h))
                return
            } catch (t: Throwable) {
                Log.w(TAG, "strip spill failed, keeping in RAM", t)
            }
        }
        inMemoryStripBytes += stripBytes
        committedStrips.add(CommittedStrip.InMemory(strip))
    }

    /**
     * Called once at the end of a session after the floating control bar has been
     * dismissed so any covered top or bottom region is filled cleanly.
     */
    fun offerFinalCleanFrame(frame: Bitmap) {
        ensureGeometry(frame)
        val currCopy = prepareFrame(frame)
        val prevTail = tailFrame
        val prevSig = tailSignature
        if (prevTail == null || prevSig == null) {
            clearPendingRebase()
            tailFrame = currCopy
            tailSignature = extractSignature(currCopy)
            tailStartY = 0
            tailSafeTop = scaledStatusBarPx
            tailSafeBottom = frameH
            frameCount = 1
            updateTotalHeight()
            return
        }

        val currSig = extractSignature(currCopy)
        val matchTop = max(tailSafeTop, scaledStatusBarPx).coerceIn(0, frameH)
        when (val outcome = StitchEngine.match(prevSig, currSig, matchTop, tailSafeBottom)) {
            StitchEngine.MatchOutcome.Static -> {
                clearPendingRebase()
                prevTail.recycle()
                tailFrame = currCopy
                tailSignature = currSig
                tailSafeTop = scaledStatusBarPx
                tailSafeBottom = frameH
                updateTotalHeight()
                Log.d(TAG, "final clean frame static-swap totalH=$totalHeightPx")
                diagnostics?.recordFrame(frameCount, OfferResult.STATIC, totalH = totalHeightPx, note = "final_clean")
            }
            is StitchEngine.MatchOutcome.Matched -> {
                clearPendingRebase()
                commitMatch(prevTail, outcome, currCopy, currSig, scaledStatusBarPx, frameH)
                Log.d(TAG, "final clean frame matched delta=${outcome.deltaY} totalH=$totalHeightPx")
                diagnostics?.recordFrame(
                    frameCount, OfferResult.ADDED,
                    deltaY = outcome.deltaY, cutY = outcome.cutY, score = outcome.score,
                    totalH = totalHeightPx, note = "final_clean"
                )
            }
            else -> {
                if (frameCount == 1) {
                    clearPendingRebase()
                    prevTail.recycle()
                    tailFrame = currCopy
                    tailSignature = currSig
                    tailStartY = 0
                    tailSafeTop = scaledStatusBarPx
                    tailSafeBottom = frameH
                    updateTotalHeight()
                    Log.d(TAG, "final clean frame replaced unmatched frame 1 totalH=$totalHeightPx")
                    diagnostics?.recordFrame(frameCount, OfferResult.REBASED, totalH = totalHeightPx, note = "final_clean_f1")
                } else {
                    currCopy.recycle()
                    Log.d(TAG, "final clean frame ignored outcome=$outcome")
                }
            }
        }
    }

    fun stitch(): Bitmap? {
        val height = min(totalHeightPx, maxHeight)
        if (targetW <= 0 || height <= 0) return null

        val raw = try {
            Bitmap.createBitmap(targetW, height, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            Log.w(TAG, "ARGB_8888 OOM at ${targetW}x$height, falling back to RGB_565")
            Bitmap.createBitmap(targetW, height, Bitmap.Config.RGB_565)
        }

        val canvas = Canvas(raw)
        var y = 0
        for (strip in committedStrips) {
            if (y >= height) break
            val drawH = min(strip.height, height - y)
            when (strip) {
                is CommittedStrip.InMemory -> drawStripBitmap(canvas, strip.bitmap, y, drawH)
                is CommittedStrip.Spilled -> {
                    val restored = loadSpilledStrip(strip)
                    if (restored != null) {
                        drawStripBitmap(canvas, restored, y, drawH)
                        restored.recycle()
                    }
                }
            }
            y += drawH
        }

        val tail = tailFrame
        if (tail != null && y < height) {
            val availTail = (tailSafeBottom - tailStartY).coerceAtLeast(0)
            val drawH = min(availTail, height - y)
            if (drawH > 0) {
                val sub = crop(tail, tailStartY, drawH)
                canvas.drawBitmap(sub, 0f, y.toFloat(), null)
                sub.recycle()
            }
        }

        if (!trimSystemBars) return raw

        val trim = CaptureGeometryMath.computeTrimRect(
            imageW = raw.width,
            imageH = raw.height,
            trimTopPx = scaledStatusBarPx,
            trimBottomPx = scaledNavBarPx
        )
        if (trim.top == 0 && trim.height == raw.height) {
            return raw
        }
        val trimmed = Bitmap.createBitmap(raw, trim.left, trim.top, trim.width, trim.height)
        raw.recycle()
        return trimmed
    }

    private fun drawStripBitmap(canvas: Canvas, bmp: Bitmap, y: Int, drawH: Int) {
        if (drawH == bmp.height) {
            canvas.drawBitmap(bmp, 0f, y.toFloat(), null)
        } else {
            val sub = crop(bmp, 0, drawH)
            canvas.drawBitmap(sub, 0f, y.toFloat(), null)
            sub.recycle()
        }
    }

    private fun loadSpilledStrip(strip: CommittedStrip.Spilled): Bitmap? {
        return try {
            val bytes = strip.file.readBytes()
            val bmp = Bitmap.createBitmap(strip.width, strip.height, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
            bmp
        } catch (t: Throwable) {
            Log.w(TAG, "failed reading spilled strip ${strip.file}", t)
            null
        }
    }

    fun recycle() {
        for (s in committedStrips) {
            if (s is CommittedStrip.InMemory && !s.bitmap.isRecycled) {
                s.bitmap.recycle()
            }
        }
        committedStrips.clear()
        committedHeight = 0
        inMemoryStripBytes = 0L
        spillDir?.deleteRecursively()
        spillDir = null
        tailFrame?.recycle()
        tailFrame = null
        tailSignature = null
        tailStartY = 0
        tailSafeTop = 0
        tailSafeBottom = 0
        clearPendingRebase()
        totalHeightPx = 0
    }

    private fun clearPendingRebase() {
        pendingRebaseFrame?.recycle()
        pendingRebaseFrame = null
        pendingRebaseSig = null
        pendingRebaseSafeTop = 0
        pendingRebaseSafeBottom = 0
    }

    private fun ensureGeometry(frame: Bitmap) {
        if (targetW != 0) return
        val crop = windowBounds?.let { b ->
            Rect(
                b.left.coerceIn(0, frame.width),
                b.top.coerceIn(0, frame.height),
                b.right.coerceIn(0, frame.width),
                b.bottom.coerceIn(0, frame.height)
            ).takeIf { it.width() > 0 && it.height() > 0 }
        }
        cropRect = crop
        val srcW = crop?.width() ?: frame.width
        val srcH = crop?.height() ?: frame.height
        val topInsetInCrop = if (crop != null) (statusBarPx - crop.top).coerceAtLeast(0) else statusBarPx
        val bottomInsetInCrop = if (crop != null) {
            (crop.bottom - (frame.height - navBarPx)).coerceAtLeast(0)
        } else {
            navBarPx
        }

        targetW = min(srcW, maxWidth)
        scale = targetW.toFloat() / srcW
        frameH = (srcH * scale).roundToInt().coerceAtLeast(1)
        screenHeightPx = frameH
        scaledStatusBarPx = scalePx(topInsetInCrop)
        scaledNavBarPx = scalePx(bottomInsetInCrop)
    }

    private fun scalePx(px: Int): Int = (px * scale).roundToInt().coerceAtLeast(0)

    private fun updateTotalHeight() {
        val tailH = if (tailFrame != null) (tailSafeBottom - tailStartY).coerceAtLeast(0) else 0
        totalHeightPx = min(committedHeight + tailH, maxHeight)
    }

    private fun prepareFrame(frame: Bitmap): Bitmap {
        val crop = cropRect
        val cropped = if (crop != null) {
            Bitmap.createBitmap(frame, crop.left, crop.top, crop.width(), crop.height())
        } else {
            frame
        }
        return try {
            if (cropped.width != targetW || cropped.height != frameH) {
                Bitmap.createScaledBitmap(cropped, targetW, frameH, true)
            } else {
                cropped.copy(Bitmap.Config.ARGB_8888, false)
            }
        } finally {
            if (cropped !== frame && !cropped.isRecycled) {
                cropped.recycle()
            }
        }
    }

    private fun crop(src: Bitmap, top: Int, height: Int): Bitmap {
        return Bitmap.createBitmap(src, 0, top, src.width, height)
    }

    private fun extractSignature(bmp: Bitmap): StitchEngine.FrameSignature {
        NativeStitchBridge.extractSignature(bmp, StitchEngine.DEFAULT_COLS)?.let { return it }
        return extractSignatureKotlin(bmp)
    }

    private fun extractSignatureKotlin(bmp: Bitmap): StitchEngine.FrameSignature {
        val w = bmp.width
        val h = bmp.height
        val cols = StitchEngine.DEFAULT_COLS
        val marginX = (w * 0.04f).roundToInt().coerceIn(0, w / 4)
        val usableW = (w - 2 * marginX).coerceAtLeast(1)
        val xs = IntArray(cols) { c ->
            (marginX + (c.toLong() * (usableW - 1) / maxOf(1, cols - 1)).toInt()).coerceIn(0, w - 1)
        }

        val rowPixels = IntArray(w)
        val rgb = ByteArray(h * cols * 3)
        val rowEnergy = IntArray(h)
        var outIdx = 0

        for (y in 0 until h) {
            bmp.getPixels(rowPixels, 0, w, 0, y, w, 1)
            var energySum = 0
            var prevR = 0
            var prevG = 0
            var prevB = 0
            for (c in 0 until cols) {
                val p = rowPixels[xs[c]]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                rgb[outIdx++] = r.toByte()
                rgb[outIdx++] = g.toByte()
                rgb[outIdx++] = b.toByte()
                if (c > 0) {
                    energySum += (kotlin.math.abs(r - prevR) + kotlin.math.abs(g - prevG) + kotlin.math.abs(b - prevB)) / 3
                }
                prevR = r
                prevG = g
                prevB = b
            }
            rowEnergy[y] = if (cols > 1) energySum / (cols - 1) else 0
        }

        return StitchEngine.FrameSignature(h, cols, rgb, rowEnergy)
    }

    companion object {
        private const val TAG = "ScrollStitcher"
        const val DEFAULT_MAX_HEIGHT = 36000
        const val DEFAULT_MAX_WIDTH = 1440
        private const val MAX_IN_MEMORY_STRIP_BYTES = 16L * 1024 * 1024
    }
}
