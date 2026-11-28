package dev.cplusdroid.screenshot

import android.graphics.Bitmap

/**
 * In-process handoff store between capture triggers and [PreviewActivity] /
 * [RegionCaptureActivity]. Recycles any displaced unconsumed bitmaps.
 */
object CaptureSessionStore {

    data class PreviewPayload(val bitmap: Bitmap, val prefix: String)

    private val lock = Any()
    private var pendingPreview: PreviewPayload? = null
    private var pendingRegion: Bitmap? = null

    fun put(bitmap: Bitmap, prefix: String = ImageSaver.PREFIX_LONG) {
        val old: PreviewPayload?
        synchronized(lock) {
            old = pendingPreview
            pendingPreview = PreviewPayload(bitmap, prefix)
        }
        val oldBmp = old?.bitmap
        if (oldBmp != null && oldBmp !== bitmap && !oldBmp.isRecycled) {
            oldBmp.recycle()
        }
    }

    fun takePayload(): PreviewPayload? {
        synchronized(lock) {
            val payload = pendingPreview
            pendingPreview = null
            return if (payload != null && !payload.bitmap.isRecycled) payload else null
        }
    }

    fun take(): Bitmap? = takePayload()?.bitmap

    fun putRegion(bitmap: Bitmap) {
        val old: Bitmap?
        synchronized(lock) {
            old = pendingRegion
            pendingRegion = bitmap
        }
        if (old != null && old !== bitmap && !old.isRecycled) {
            old.recycle()
        }
    }

    fun takeRegion(): Bitmap? {
        synchronized(lock) {
            val bmp = pendingRegion
            pendingRegion = null
            return if (bmp != null && !bmp.isRecycled) bmp else null
        }
    }

    fun clear() {
        val oldPrev: PreviewPayload?
        val oldReg: Bitmap?
        synchronized(lock) {
            oldPrev = pendingPreview
            oldReg = pendingRegion
            pendingPreview = null
            pendingRegion = null
        }
        oldPrev?.bitmap?.let { if (!it.isRecycled) it.recycle() }
        oldReg?.let { if (!it.isRecycled) it.recycle() }
    }
}
