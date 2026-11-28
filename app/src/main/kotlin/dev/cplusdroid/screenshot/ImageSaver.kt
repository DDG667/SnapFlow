package dev.cplusdroid.screenshot

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Handles background encoding/saving to MediaStore (`Pictures/Screenshots`),
 * balanced multi-page splitting, clipboard image copy via [FileProvider], and
 * rich action notifications (`Share`, `Copy`, `Delete`).
 */
object ImageSaver {

    private const val TAG = "ImageSaver"
    private const val CHANNEL_ID = "long_screenshots"
    private const val NOTIFICATION_ID = 1001
    private const val MAX_NOTIF_PREVIEW_WIDTH = 640

    const val PREFIX_LONG = "LongScreenshot_"
    const val PREFIX_REGION = "RegionShot_"
    const val PREFIX_FULL = "FullShot_"
    const val PREFIX_STITCH = "StitchedShot_"

    private val selfSavedNames: MutableSet<String> = Collections.synchronizedSet(HashSet())

    private val saveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "longshot-saver").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    fun isSelfSavedDisplayName(name: String): Boolean {
        if (selfSavedNames.contains(name)) return true
        return name.startsWith(PREFIX_LONG) ||
            name.startsWith(PREFIX_REGION) ||
            name.startsWith(PREFIX_FULL) ||
            name.startsWith(PREFIX_STITCH)
    }

    fun relativeSavePath(context: Context): String =
        "${Environment.DIRECTORY_PICTURES}/${AppPrefs.getSaveSubdir(context)}"

    fun runOnSaveThread(block: () -> Unit) {
        saveExecutor.execute(block)
    }

    fun saveAsync(
        context: Context,
        bitmap: Bitmap,
        prefix: String = PREFIX_LONG,
        recycleAfter: Boolean = true,
        onComplete: (Uri?) -> Unit
    ) {
        val appContext = context.applicationContext
        val format = AppPrefs.getExportFormat(appContext)
        val quality = AppPrefs.getExportQuality(appContext)
        saveExecutor.execute {
            val uri = saveScreenshot(appContext, bitmap, prefix, format, quality)
            val thumb = if (uri != null && !bitmap.isRecycled) buildNotificationThumb(bitmap) else null
            if (recycleAfter && !bitmap.isRecycled) {
                bitmap.recycle()
            }
            mainHandler.post {
                if (uri != null) {
                    showSavedNotification(
                        context = appContext,
                        uri = uri,
                        width = thumb?.second ?: 0,
                        height = thumb?.third ?: 0,
                        mimeType = format.mimeType,
                        thumbnail = thumb?.first
                    )
                }
                thumb?.first?.recycle()
                onComplete(uri)
            }
        }
    }

    fun saveScreenshot(
        context: Context,
        bitmap: Bitmap,
        prefix: String = PREFIX_LONG,
        format: AppPrefs.ExportFormat = AppPrefs.getExportFormat(context),
        quality: Int = AppPrefs.getExportQuality(context),
        suffix: String = ""
    ): Uri? {
        val resolver = context.contentResolver
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "$prefix$stamp$suffix.${format.ext}"
        selfSavedNames.add(name)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, format.mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, relativeSavePath(context))
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            val effectiveQuality = if (format == AppPrefs.ExportFormat.PNG) 100 else quality.coerceIn(60, 100)
            val written = resolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(format.compressFormat, effectiveQuality, out)
            } ?: false
            if (!written) {
                resolver.delete(uri, null, null)
                return null
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (t: Throwable) {
            Log.w(TAG, "saveScreenshot failed", t)
            try {
                resolver.delete(uri, null, null)
            } catch (_: Throwable) {
            }
            null
        }
    }

    fun saveSplitPages(
        context: Context,
        bitmap: Bitmap,
        pageHeightPx: Int,
        prefix: String = PREFIX_LONG,
        format: AppPrefs.ExportFormat = AppPrefs.getExportFormat(context),
        quality: Int = AppPrefs.getExportQuality(context)
    ): List<Uri> {
        val slices = CaptureGeometryMath.computePageSlices(bitmap.height, pageHeightPx)
        return saveSlices(context, bitmap, slices, prefix, format, quality)
    }

    fun saveSplitPages(
        context: Context,
        bitmap: Bitmap,
        cutFractions: List<Float>,
        prefix: String = PREFIX_LONG,
        format: AppPrefs.ExportFormat = AppPrefs.getExportFormat(context),
        quality: Int = AppPrefs.getExportQuality(context)
    ): List<Uri> {
        val slices = CaptureGeometryMath.computeCustomPageSlices(bitmap.height, cutFractions)
        return saveSlices(context, bitmap, slices, prefix, format, quality)
    }

    private fun saveSlices(
        context: Context,
        bitmap: Bitmap,
        slices: List<IntRange>,
        prefix: String,
        format: AppPrefs.ExportFormat,
        quality: Int
    ): List<Uri> {
        val saved = ArrayList<Uri>(slices.size)
        for ((index, range) in slices.withIndex()) {
            val h = (range.last - range.first + 1).coerceAtLeast(1)
            val sliceBmp = Bitmap.createBitmap(bitmap, 0, range.first, bitmap.width, h)
            val suffix = if (slices.size > 1) "_p${index + 1}" else ""
            val uri = saveScreenshot(context, sliceBmp, prefix, format, quality, suffix)
            sliceBmp.recycle()
            if (uri != null) {
                saved.add(uri)
            }
        }
        return saved
    }

    fun copyBitmapToClipboard(context: Context, bitmap: Bitmap): Boolean {
        val appContext = context.applicationContext
        return try {
            val dir = File(appContext.cacheDir, "clipboard").apply { mkdirs() }
            dir.listFiles()?.forEach { old -> old.delete() }
            val file = File(dir, "clip_${System.currentTimeMillis()}.png")
            file.outputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            val uri = FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.fileprovider",
                file
            )
            copyUriToClipboard(appContext, uri, "image/png")
        } catch (t: Throwable) {
            Log.w(TAG, "copyBitmapToClipboard failed", t)
            false
        }
    }

    fun copyUriToClipboard(context: Context, uri: Uri, mimeType: String = "image/png"): Boolean {
        val appContext = context.applicationContext
        val clipboard = appContext.getSystemService(ClipboardManager::class.java) ?: return false
        return try {
            val clip = ClipData(
                appContext.getString(R.string.app_name),
                arrayOf(mimeType),
                ClipData.Item(uri)
            )
            clipboard.setPrimaryClip(clip)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "copyUriToClipboard failed", t)
            false
        }
    }

    fun buildNotificationThumb(bitmap: Bitmap): Triple<Bitmap, Int, Int>? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        val targetW = min(bitmap.width, MAX_NOTIF_PREVIEW_WIDTH)
        val targetH = ((bitmap.height.toLong() * targetW) / bitmap.width).toInt()
            .coerceIn(1, (targetW * 2.5f).roundToInt())
        val sliceSrcH = min(bitmap.height, ((bitmap.width.toFloat() / targetW) * targetH).roundToInt())
            .coerceAtLeast(1)
        val topSlice = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, sliceSrcH)
        val scaled = if (topSlice.width != targetW || topSlice.height != targetH) {
            Bitmap.createScaledBitmap(topSlice, targetW, targetH, true).also {
                if (it !== topSlice) topSlice.recycle()
            }
        } else {
            topSlice
        }
        return Triple(scaled, bitmap.width, bitmap.height)
    }

    fun showSavedNotification(
        context: Context,
        uri: Uri,
        width: Int,
        height: Int,
        mimeType: String = "image/png",
        thumbnail: Bitmap? = null,
        pageCount: Int = 1
    ) {
        val appContext = context.applicationContext
        ensureChannel(appContext)
        val viewIntent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mimeType)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val viewPendingIntent = PendingIntent.getActivity(
            appContext,
            10,
            viewIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val shareIntent = Intent.createChooser(
            Intent(Intent.ACTION_SEND)
                .setType(mimeType)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            appContext.getString(R.string.preview_share)
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val sharePendingIntent = PendingIntent.getActivity(
            appContext,
            11,
            shareIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val copyIntent = Intent(appContext, ScreenshotActionReceiver::class.java).apply {
            action = ScreenshotActionReceiver.ACTION_COPY
            data = uri
            putExtra(ScreenshotActionReceiver.EXTRA_MIME, mimeType)
            putExtra(ScreenshotActionReceiver.EXTRA_NOTIF_ID, NOTIFICATION_ID)
        }
        val copyPendingIntent = PendingIntent.getBroadcast(
            appContext,
            12,
            copyIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val deleteIntent = Intent(appContext, ScreenshotActionReceiver::class.java).apply {
            action = ScreenshotActionReceiver.ACTION_DELETE
            data = uri
            putExtra(ScreenshotActionReceiver.EXTRA_NOTIF_ID, NOTIFICATION_ID)
        }
        val deletePendingIntent = PendingIntent.getBroadcast(
            appContext,
            13,
            deleteIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val text = if (pageCount > 1) {
            appContext.getString(R.string.saved_split_pages, pageCount)
        } else if (width > 0 && height > 0) {
            appContext.getString(R.string.saved_to_gallery, width, height)
        } else {
            appContext.getString(R.string.notification_saved)
        }

        val builder = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_longshot)
            .setContentTitle(appContext.getString(R.string.notification_saved))
            .setContentText(text)
            .setContentIntent(viewPendingIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .addAction(R.drawable.ic_share, appContext.getString(R.string.preview_share), sharePendingIntent)
            .addAction(R.drawable.ic_copy, appContext.getString(R.string.action_copy), copyPendingIntent)
            .addAction(R.drawable.ic_delete, appContext.getString(R.string.action_delete), deletePendingIntent)

        if (thumbnail != null && !thumbnail.isRecycled) {
            builder.setStyle(
                NotificationCompat.BigPictureStyle()
                    .bigPicture(thumbnail)
                    .bigLargeIcon(null as Bitmap?)
            )
            builder.setLargeIcon(thumbnail)
        }

        try {
            NotificationManagerCompat.from(appContext).notify(NOTIFICATION_ID, builder.build())
        } catch (t: Throwable) {
            Log.w(TAG, "notification failed", t)
        }
    }

    private fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.notification_channel),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }
}
