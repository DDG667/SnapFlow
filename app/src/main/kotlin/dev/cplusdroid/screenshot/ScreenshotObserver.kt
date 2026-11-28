package dev.cplusdroid.screenshot

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Watches [MediaStore.Images.Media.EXTERNAL_CONTENT_URI] for newly finalized
 * system screenshots (ignoring app-saved images and pending writes) to drive
 * the quick-action assist pill.
 */
class ScreenshotObserver(
    private val context: Context,
    private val workHandler: Handler,
    private val onNewScreenshot: (Uri) -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var registered = false
    private var lastHandledId = -1L

    private val queryRunnable = Runnable { queryLatestScreenshot() }

    private val contentObserver = object : ContentObserver(workHandler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            workHandler.removeCallbacks(queryRunnable)
            workHandler.postDelayed(queryRunnable, DEBOUNCE_MS)
        }
    }

    fun start() {
        if (registered || !hasMediaPermission(context)) return
        try {
            context.contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                contentObserver
            )
            registered = true
            Log.d(TAG, "observer started")
        } catch (t: Throwable) {
            Log.w(TAG, "failed to register MediaStore observer", t)
        }
    }

    fun stop() {
        workHandler.removeCallbacks(queryRunnable)
        if (!registered) return
        try {
            context.contentResolver.unregisterContentObserver(contentObserver)
        } catch (_: Throwable) {
        }
        registered = false
    }

    private fun queryLatestScreenshot() {
        val nowSec = System.currentTimeMillis() / 1000L
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.IS_PENDING
        )
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"
        try {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val pathCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val pendingCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.IS_PENDING)

                var checked = 0
                while (cursor.moveToNext() && checked < 4) {
                    checked++
                    val id = cursor.getLong(idCol)
                    val dateAdded = cursor.getLong(dateCol)
                    if (nowSec - dateAdded > MAX_AGE_SECONDS) break
                    val isPending = cursor.getInt(pendingCol)
                    if (isPending != 0) continue
                    val name = cursor.getString(nameCol) ?: continue
                    if (ImageSaver.isSelfSavedDisplayName(name)) continue
                    val relPath = cursor.getString(pathCol) ?: ""
                    if (!relPath.contains("Screenshots", ignoreCase = true) &&
                        !name.contains("Screenshot", ignoreCase = true)
                    ) {
                        continue
                    }
                    if (id == lastHandledId) return
                    lastHandledId = id
                    val uri = ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        id
                    )
                    mainHandler.post { onNewScreenshot(uri) }
                    return
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "queryLatestScreenshot failed", t)
        }
    }

    companion object {
        private const val TAG = "ScreenshotObserver"
        private const val DEBOUNCE_MS = 900L
        private const val MAX_AGE_SECONDS = 8L

        fun requiredPermission(): String =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_IMAGES
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }

        fun hasMediaPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, requiredPermission()) ==
                PackageManager.PERMISSION_GRANTED
    }
}
