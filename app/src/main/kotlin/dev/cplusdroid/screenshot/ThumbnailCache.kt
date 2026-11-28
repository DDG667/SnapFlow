package dev.cplusdroid.screenshot

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import java.util.concurrent.Executors

/**
 * Shared LRU thumbnail cache and asynchronous loader for capture history and recent cards.
 */
object ThumbnailCache {

    private val cacheKb = ((Runtime.getRuntime().maxMemory() / 1024L) / 10L)
        .toInt()
        .coerceIn(4096, 24576)

    private val cache = object : LruCache<Uri, Bitmap>(cacheKb) {
        override fun sizeOf(key: Uri, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    private val loaderExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "SnapFlowThumb").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    fun getCached(uri: Uri): Bitmap? {
        val bmp = cache.get(uri) ?: return null
        return if (!bmp.isRecycled) bmp else {
            cache.remove(uri)
            null
        }
    }

    fun loadSync(
        context: Context,
        uri: Uri,
        width: Int = 260,
        height: Int = 340
    ): Bitmap? {
        getCached(uri)?.let { return it }
        val decoded = try {
            context.contentResolver.loadThumbnail(uri, Size(width, height), null)
        } catch (_: Throwable) {
            null
        } ?: return null
        cache.put(uri, decoded)
        return decoded
    }

    fun loadInto(
        context: Context,
        uri: Uri,
        imageView: ImageView,
        width: Int = 260,
        height: Int = 340
    ) {
        imageView.tag = uri
        val cached = getCached(uri)
        if (cached != null) {
            imageView.setImageBitmap(cached)
            return
        }
        imageView.setImageDrawable(null)
        val appContext = context.applicationContext
        loaderExecutor.execute {
            val bmp = loadSync(appContext, uri, width, height)
            mainHandler.post {
                if (imageView.tag == uri) {
                    imageView.setImageBitmap(bmp)
                }
            }
        }
    }

    fun evict(uri: Uri) {
        cache.remove(uri)
    }

    fun clear() {
        cache.evictAll()
    }
}
