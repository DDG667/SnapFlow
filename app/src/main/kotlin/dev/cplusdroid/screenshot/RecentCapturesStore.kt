package dev.cplusdroid.screenshot

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore

/** Loads recent app-captured screenshots from MediaStore with optional cached thumbnails. */
object RecentCapturesStore {

    data class RecentItem(
        val uri: Uri,
        val displayName: String,
        val thumbnail: Bitmap? = null,
        val dateAddedSec: Long = 0L
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    fun loadRecentAsync(
        context: Context,
        limit: Int = 8,
        onResult: (List<RecentItem>) -> Unit
    ) {
        loadAllAsync(
            context = context,
            filterPrefix = null,
            query = null,
            limit = limit,
            loadThumbnails = true,
            onResult = onResult
        )
    }

    fun loadAllAsync(
        context: Context,
        filterPrefix: String? = null,
        query: String? = null,
        limit: Int = 120,
        loadThumbnails: Boolean = false,
        onResult: (List<RecentItem>) -> Unit
    ) {
        val appContext = context.applicationContext
        ImageSaver.runOnSaveThread {
            val items = queryMedia(
                appContext,
                filterPrefix,
                query?.trim().orEmpty(),
                limit,
                loadThumbnails
            )
            mainHandler.post { onResult(items) }
        }
    }

    private fun queryMedia(
        context: Context,
        filterPrefix: String?,
        query: String,
        limit: Int,
        loadThumbnails: Boolean
    ): List<RecentItem> {
        val list = ArrayList<RecentItem>()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_ADDED
        )
        val prefixes = if (filterPrefix != null) {
            listOf(filterPrefix)
        } else {
            listOf(
                ImageSaver.PREFIX_LONG,
                ImageSaver.PREFIX_REGION,
                ImageSaver.PREFIX_FULL,
                ImageSaver.PREFIX_STITCH
            )
        }
        val likeExpr = prefixes.joinToString(" OR ") { "${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?" }
        val selection = "${MediaStore.Images.Media.IS_PENDING}=0 AND ($likeExpr)"
        val args = prefixes.map { "$it%" }.toTypedArray()
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"
        val lowerQuery = query.lowercase()
        try {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                while (cursor.moveToNext() && list.size < limit) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: continue
                    if (lowerQuery.isNotEmpty() && !name.lowercase().contains(lowerQuery)) {
                        continue
                    }
                    val dateSec = cursor.getLong(dateCol)
                    val uri = ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        id
                    )
                    val thumb = if (loadThumbnails) {
                        ThumbnailCache.loadSync(context, uri, 260, 340) ?: continue
                    } else {
                        null
                    }
                    list.add(RecentItem(uri, name, thumb, dateSec))
                }
            }
        } catch (_: Throwable) {
        }
        return list
    }
}
