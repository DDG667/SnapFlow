package dev.cplusdroid.screenshot

import android.app.Application
import com.google.android.material.color.DynamicColors
import java.io.File

class ScrollCaptureApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        CaptureBackendManager.init(this)
        pruneStaleCache()
    }

    private fun pruneStaleCache() {
        val cache = cacheDir
        ImageSaver.runOnSaveThread {
            val cutoff = System.currentTimeMillis() - STALE_CACHE_MS
            File(cache, "clipboard").listFiles()?.forEach { f ->
                if (f.lastModified() < cutoff) f.delete()
            }
            cache.listFiles()?.forEach { f ->
                if (f.name.startsWith("stitch_") && f.name.endsWith(".rgba") && f.lastModified() < cutoff) {
                    f.delete()
                }
            }
        }
    }

    companion object {
        private const val STALE_CACHE_MS = 60 * 60 * 1000L
    }
}
