package dev.cplusdroid.screenshot

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.cplusdroid.screenshot.databinding.ActivityRegionCaptureBinding

/**
 * Full-screen Material 3 region selector over the captured frame.
 * Lets the user adjust or draw a freeform/aspect-locked rectangle and Save,
 * Copy to clipboard, or open in [PreviewActivity] for redaction/annotations.
 */
class RegionCaptureActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRegionCaptureBinding
    private var sourceBitmap: Bitmap? = null
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureEdgeToEdge()

        binding = ActivityRegionCaptureBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val baseBottomMargin = (16 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.regionRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val lp = binding.regionBottomCard.layoutParams as ViewGroup.MarginLayoutParams
            lp.bottomMargin = bars.bottom + baseBottomMargin
            binding.regionBottomCard.layoutParams = lp
            insets
        }

        val bmp = CaptureSessionStore.takeRegion()
        if (bmp == null) {
            finish()
            return
        }
        sourceBitmap = bmp
        binding.regionSelectionView.setBitmap(bmp)

        binding.ratioToggle.check(R.id.ratioFree)
        binding.ratioToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            when (checkedId) {
                R.id.ratioFree -> binding.regionSelectionView.setAspectRatio(null)
                R.id.ratio1_1 -> binding.regionSelectionView.setAspectRatio(1f)
                R.id.ratio4_3 -> binding.regionSelectionView.setAspectRatio(4f / 3f)
                R.id.ratio16_9 -> binding.regionSelectionView.setAspectRatio(16f / 9f)
            }
        }
        binding.ratioFull.setOnClickListener {
            binding.ratioToggle.check(R.id.ratioFree)
            binding.regionSelectionView.selectFull()
        }

        binding.regionCancel.setOnClickListener {
            if (!busy) finish()
        }
        binding.regionEdit.setOnClickListener {
            openInEditor()
        }
        binding.regionCopy.setOnClickListener {
            copySelection()
        }
        binding.regionSave.setOnClickListener {
            saveSelection()
        }
    }

    private fun cropSelection(): Bitmap? {
        val src = sourceBitmap ?: return null
        val r = binding.regionSelectionView.getSelectedRectPx()
        return Bitmap.createBitmap(src, r.left, r.top, r.width(), r.height())
    }

    private fun openInEditor() {
        if (busy) return
        val cropped = cropSelection() ?: return
        busy = true
        sourceBitmap?.let { if (it !== cropped && !it.isRecycled) it.recycle() }
        sourceBitmap = null
        CaptureSessionStore.put(cropped, ImageSaver.PREFIX_REGION)
        startActivity(Intent(this, PreviewActivity::class.java))
        finish()
    }

    private fun copySelection() {
        if (busy) return
        val cropped = cropSelection() ?: return
        busy = true
        val appContext = applicationContext
        ImageSaver.runOnSaveThread {
            val ok = ImageSaver.copyBitmapToClipboard(appContext, cropped)
            if (!cropped.isRecycled) cropped.recycle()
            runOnUiThread {
                busy = false
                Toast.makeText(
                    this,
                    if (ok) R.string.copied_to_clipboard else R.string.save_failed,
                    Toast.LENGTH_SHORT
                ).show()
                if (ok) finish()
            }
        }
    }

    private fun saveSelection() {
        if (busy) return
        val cropped = cropSelection() ?: return
        busy = true
        val w = cropped.width
        val h = cropped.height
        val appContext = applicationContext
        ImageSaver.saveAsync(
            context = appContext,
            bitmap = cropped,
            prefix = ImageSaver.PREFIX_REGION,
            recycleAfter = true
        ) { uri ->
            busy = false
            if (uri == null) {
                Toast.makeText(this, R.string.save_failed, Toast.LENGTH_LONG).show()
                return@saveAsync
            }
            Toast.makeText(
                this,
                getString(R.string.saved_to_gallery, w, h),
                Toast.LENGTH_SHORT
            ).show()
            finish()
        }
    }

    override fun onDestroy() {
        val src = sourceBitmap
        sourceBitmap = null
        if (src != null && !src.isRecycled) {
            src.recycle()
        }
        super.onDestroy()
    }
}
