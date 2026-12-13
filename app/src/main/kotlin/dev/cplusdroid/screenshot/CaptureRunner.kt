package dev.cplusdroid.screenshot

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import android.widget.Toast
import kotlin.math.min
import kotlin.math.roundToInt

/** Orchestrates scroll, region, and full-screen captures and routes outputs to preview or direct save. */
object CaptureRunner {

    private const val TAG = "CaptureRunner"

    fun isAuto(context: Context): Boolean = AppPrefs.isAuto(context)
    fun setAuto(context: Context, enabled: Boolean) = AppPrefs.setAuto(context, enabled)
    fun isDirectSave(context: Context): Boolean = AppPrefs.isDirectSave(context)
    fun setDirectSave(context: Context, enabled: Boolean) = AppPrefs.setDirectSave(context, enabled)

    fun startDelayed(context: Context, action: CaptureAction, delaySeconds: Int) {
        if (delaySeconds <= 0) {
            start(context, action)
            return
        }
        if (!CaptureBackendManager.isAnyBackendReady(context)) {
            Toast.makeText(context, R.string.status_off, Toast.LENGTH_LONG).show()
            return
        }
        if (CaptureEngine.isCapturing) return
        val appContext = context.applicationContext
        CaptureEngine.startDelayedCapture(appContext, delaySeconds) {
            start(appContext, action)
        }
    }

    fun start(context: Context, action: CaptureAction = CaptureAction.SCROLL) {
        if (!CaptureBackendManager.isAnyBackendReady(context)) {
            Toast.makeText(context, R.string.status_off, Toast.LENGTH_LONG).show()
            return
        }
        if (CaptureEngine.isCapturing) return

        val appContext = context.applicationContext
        when (action) {
            CaptureAction.SCROLL -> {
                val mode = if (AppPrefs.isAuto(appContext)) CaptureMode.AUTO else CaptureMode.MANUAL
                CaptureEngine.capture(appContext, mode) { bitmap, cancelled ->
                    handleBitmapResult(appContext, bitmap, cancelled, ImageSaver.PREFIX_LONG)
                }
            }
            CaptureAction.REGION -> {
                CaptureEngine.captureSingleFrame(appContext, waitForShade = true) { snapshot ->
                    if (snapshot == null) {
                        Toast.makeText(appContext, R.string.capture_failed, Toast.LENGTH_LONG).show()
                        return@captureSingleFrame
                    }
                    CaptureSessionStore.putRegion(snapshot.bitmap)
                    val intent = Intent(appContext, RegionCaptureActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    try {
                        appContext.startActivity(intent)
                    } catch (t: Throwable) {
                        Log.w(TAG, "failed to launch RegionCaptureActivity", t)
                        CaptureSessionStore.takeRegion()?.recycle()
                    }
                }
            }
            CaptureAction.FULL -> {
                CaptureEngine.captureSingleFrame(appContext, waitForShade = true) { snapshot ->
                    if (snapshot == null) {
                        Toast.makeText(appContext, R.string.capture_failed, Toast.LENGTH_LONG).show()
                        return@captureSingleFrame
                    }
                    ImageSaver.runOnSaveThread {
                        val processed = processFullSnapshot(appContext, snapshot)
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            handleBitmapResult(appContext, processed, cancelled = false, prefix = ImageSaver.PREFIX_FULL)
                        }
                    }
                }
            }
        }
    }

    fun openUriInPreview(context: Context, uri: Uri) {
        val appContext = context.applicationContext
        ImageSaver.runOnSaveThread {
            val decoded = try {
                val source = ImageDecoder.createSource(appContext.contentResolver, uri)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val w = info.size.width
                    val h = info.size.height
                    if (w > ScrollStitcher.DEFAULT_MAX_WIDTH) {
                        val targetW = ScrollStitcher.DEFAULT_MAX_WIDTH
                        val targetH = ((h.toLong() * targetW) / w).toInt().coerceAtLeast(1)
                        decoder.setTargetSize(targetW, targetH)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "openUriInPreview failed for $uri", t)
                null
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (decoded == null) {
                    Toast.makeText(appContext, R.string.capture_failed, Toast.LENGTH_SHORT).show()
                    return@post
                }
                CaptureSessionStore.put(decoded, ImageSaver.PREFIX_FULL)
                val intent = Intent(appContext, PreviewActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                try {
                    appContext.startActivity(intent)
                } catch (t: Throwable) {
                    Log.w(TAG, "failed launching PreviewActivity for $uri", t)
                    CaptureSessionStore.take()?.recycle()
                }
            }
        }
    }

    private fun processFullSnapshot(context: Context, snapshot: FrameSnapshot): Bitmap {
        var current = snapshot.bitmap
        var topInset = snapshot.statusBarPx
        var bottomInset = snapshot.navBarPx

        snapshot.windowBounds?.let { wb ->
            val clamped = CaptureGeometryMath.resolveWindowCrop(
                screenW = current.width,
                screenH = current.height,
                windowBounds = CaptureGeometryMath.IntRect(wb.left, wb.top, wb.right, wb.bottom)
            )
            if (clamped != null) {
                topInset = (topInset - clamped.top).coerceAtLeast(0)
                bottomInset = (clamped.bottom - (current.height - bottomInset)).coerceAtLeast(0)
                val cropped = Bitmap.createBitmap(
                    current,
                    clamped.left,
                    clamped.top,
                    clamped.width,
                    clamped.height
                )
                current.recycle()
                current = cropped
            }
        }

        if (AppPrefs.isTrimSystemBars(context)) {
            val trim = CaptureGeometryMath.computeTrimRect(
                imageW = current.width,
                imageH = current.height,
                trimTopPx = topInset,
                trimBottomPx = bottomInset
            )
            if (trim.top > 0 || trim.height < current.height) {
                val trimmed = Bitmap.createBitmap(current, trim.left, trim.top, trim.width, trim.height)
                current.recycle()
                current = trimmed
            }
        }
        return current
    }

    private fun handleBitmapResult(
        context: Context,
        bitmap: Bitmap?,
        cancelled: Boolean,
        prefix: String
    ) {
        if (cancelled) {
            bitmap?.recycle()
            Log.d(TAG, "capture cancelled by user")
            return
        }
        if (bitmap == null) {
            Toast.makeText(context, R.string.capture_failed, Toast.LENGTH_LONG).show()
            return
        }

        if (AppPrefs.isDirectSave(context)) {
            saveDirectly(context, bitmap, prefix)
        } else {
            CaptureSessionStore.put(bitmap, prefix)
            val intent = Intent(context, PreviewActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            try {
                context.startActivity(intent)
            } catch (t: Throwable) {
                Log.w(TAG, "failed to launch PreviewActivity, falling back to direct save", t)
                val payload = CaptureSessionStore.takePayload() ?: return
                saveDirectly(context, payload.bitmap, payload.prefix)
            }
        }
    }

    private fun saveDirectly(context: Context, bitmap: Bitmap, prefix: String) {
        val width = bitmap.width
        val height = bitmap.height
        ImageSaver.saveAsync(context, bitmap, prefix = prefix, recycleAfter = true) { uri ->
            if (uri == null) {
                Toast.makeText(context, R.string.save_failed, Toast.LENGTH_LONG).show()
                return@saveAsync
            }
            Log.d(TAG, "saved $uri ${width}x$height")
            Toast.makeText(
                context,
                context.getString(R.string.saved_to_gallery, width, height),
                Toast.LENGTH_SHORT
            ).show()
        }
    }
}
