package dev.cplusdroid.screenshot

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.color.MaterialColors
import dev.cplusdroid.screenshot.databinding.ActivityPhotoStitchBinding
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Multi-photo vertical/horizontal stitcher allowing up to 12 gallery images to be
 * joined with configurable spacing and rounded corners, then edited or saved.
 */
class PhotoStitchActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPhotoStitchBinding
    private var selectedUris: List<Uri> = emptyList()
    private var previewBitmap: Bitmap? = null
    private var vertical = true
    private var spacingPx = 8
    private var cornerPx = 12
    private var busy = false

    private val pickerLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(12)
    ) { uris ->
        if (uris.isNotEmpty()) {
            selectedUris = uris
            rebuildPreview()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureEdgeToEdge()

        binding = ActivityPhotoStitchBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.stitchRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.stitchToolbar.setNavigationOnClickListener { finish() }
        binding.stitchOrientationToggle.check(R.id.stitchVertical)
        binding.stitchOrientationToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            vertical = checkedId == R.id.stitchVertical
            rebuildPreview()
        }

        binding.stitchSpacingSlider.addOnChangeListener { _, value, fromUser ->
            spacingPx = value.roundToInt()
            if (fromUser) rebuildPreview()
        }
        binding.stitchCornerSlider.addOnChangeListener { _, value, fromUser ->
            cornerPx = value.roundToInt()
            if (fromUser) rebuildPreview()
        }

        val launchPicker = {
            pickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        binding.btnPickPhotos.setOnClickListener { launchPicker() }
        binding.btnEmptyPick.setOnClickListener { launchPicker() }
        binding.btnStitchEdit.setOnClickListener { exportStitched(openInPreview = true) }
        binding.btnStitchSave.setOnClickListener { exportStitched(openInPreview = false) }

        if (savedInstanceState == null) {
            launchPicker()
        }
    }

    private fun rebuildPreview() {
        val uris = selectedUris
        if (uris.isEmpty()) {
            binding.stitchEmptyBox.visibility = View.VISIBLE
            binding.stitchPreviewImage.setImageDrawable(null)
            binding.btnStitchEdit.isEnabled = false
            binding.btnStitchSave.isEnabled = false
            return
        }
        binding.stitchEmptyBox.visibility = View.GONE
        binding.stitchProgress.visibility = View.VISIBLE
        val bgColor = MaterialColors.getColor(
            binding.root, com.google.android.material.R.attr.colorSurfaceContainer, Color.LTGRAY
        )
        val isVert = vertical
        val space = spacingPx
        val corner = cornerPx

        ImageSaver.runOnSaveThread {
            val bmp = renderStitched(uris, isVert, space, corner, bgColor, maxEdge = 900)
            runOnUiThread {
                binding.stitchProgress.visibility = View.GONE
                val old = previewBitmap
                previewBitmap = bmp
                binding.stitchPreviewImage.setImageBitmap(bmp)
                if (old != null && old !== bmp && !old.isRecycled) old.recycle()
                val ok = bmp != null
                binding.btnStitchEdit.isEnabled = ok && !busy
                binding.btnStitchSave.isEnabled = ok && !busy
            }
        }
    }

    private fun exportStitched(openInPreview: Boolean) {
        if (busy || selectedUris.isEmpty()) return
        busy = true
        binding.btnStitchEdit.isEnabled = false
        binding.btnStitchSave.isEnabled = false
        binding.stitchProgress.visibility = View.VISIBLE

        val bgColor = MaterialColors.getColor(
            binding.root, com.google.android.material.R.attr.colorSurfaceContainer, Color.LTGRAY
        )
        val uris = selectedUris
        val isVert = vertical
        val space = spacingPx
        val corner = cornerPx
        val appContext = applicationContext

        ImageSaver.runOnSaveThread {
            val fullBmp = renderStitched(uris, isVert, space, corner, bgColor, maxEdge = 1440)
            runOnUiThread {
                binding.stitchProgress.visibility = View.GONE
                if (fullBmp == null) {
                    busy = false
                    binding.btnStitchEdit.isEnabled = true
                    binding.btnStitchSave.isEnabled = true
                    Toast.makeText(this, R.string.capture_failed, Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                if (openInPreview) {
                    CaptureSessionStore.put(fullBmp, ImageSaver.PREFIX_STITCH)
                    startActivity(Intent(this, PreviewActivity::class.java))
                    finish()
                } else {
                    val w = fullBmp.width
                    val h = fullBmp.height
                    ImageSaver.saveAsync(
                        context = appContext,
                        bitmap = fullBmp,
                        prefix = ImageSaver.PREFIX_STITCH,
                        recycleAfter = true
                    ) { uri ->
                        busy = false
                        val msg = if (uri != null) {
                            getString(R.string.saved_to_gallery, w, h)
                        } else {
                            getString(R.string.save_failed)
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        if (uri != null) finish()
                    }
                }
            }
        }
    }

    private fun renderStitched(
        uris: List<Uri>,
        isVertical: Boolean,
        spacing: Int,
        cornerRadius: Int,
        bgColor: Int,
        maxEdge: Int
    ): Bitmap? {
        val decoded = ArrayList<Bitmap>(uris.size)
        try {
            val perSideCap = max(400, min(maxEdge, 32000 / max(1, uris.size)))
            for (uri in uris) {
                val bmp = try {
                    val src = ImageDecoder.createSource(contentResolver, uri)
                    ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val w = info.size.width.coerceAtLeast(1)
                        val h = info.size.height.coerceAtLeast(1)
                        if (isVertical && w > perSideCap) {
                            decoder.setTargetSize(perSideCap, max(1, (h.toLong() * perSideCap / w).toInt()))
                        } else if (!isVertical && h > perSideCap) {
                            decoder.setTargetSize(max(1, (w.toLong() * perSideCap / h).toInt()), perSideCap)
                        }
                    }
                } catch (_: Throwable) {
                    null
                }
                if (bmp != null) decoded.add(bmp)
            }
            if (decoded.isEmpty()) return null

            val pad = spacing.coerceAtLeast(0)
            if (isVertical) {
                val targetW = decoded.minOf { it.width }.coerceIn(1, maxEdge)
                val heights = decoded.map { b -> max(1, (b.height.toLong() * targetW / b.width).toInt()) }
                val totalH = (heights.sum() + pad * (decoded.size + 1)).coerceIn(1, 36000)
                val outW = (targetW + pad * 2).coerceAtLeast(1)
                val out = Bitmap.createBitmap(outW, totalH, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(out)
                canvas.drawColor(bgColor)
                val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
                val clipPath = Path()
                var y = pad.toFloat()
                for ((idx, bmp) in decoded.withIndex()) {
                    val h = heights[idx].toFloat()
                    if (y >= totalH) break
                    val dst = RectF(pad.toFloat(), y, pad + targetW.toFloat(), min(totalH.toFloat(), y + h))
                    canvas.save()
                    if (cornerRadius > 0) {
                        clipPath.reset()
                        clipPath.addRoundRect(dst, cornerRadius.toFloat(), cornerRadius.toFloat(), Path.Direction.CW)
                        canvas.clipPath(clipPath)
                    }
                    canvas.drawBitmap(bmp, null, dst, bmpPaint)
                    canvas.restore()
                    y += h + pad
                }
                return out
            } else {
                val targetH = decoded.minOf { it.height }.coerceIn(1, maxEdge)
                val widths = decoded.map { b -> max(1, (b.width.toLong() * targetH / b.height).toInt()) }
                val totalW = (widths.sum() + pad * (decoded.size + 1)).coerceIn(1, 36000)
                val outH = (targetH + pad * 2).coerceAtLeast(1)
                val out = Bitmap.createBitmap(totalW, outH, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(out)
                canvas.drawColor(bgColor)
                val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
                val clipPath = Path()
                var x = pad.toFloat()
                for ((idx, bmp) in decoded.withIndex()) {
                    val w = widths[idx].toFloat()
                    if (x >= totalW) break
                    val dst = RectF(x, pad.toFloat(), min(totalW.toFloat(), x + w), pad + targetH.toFloat())
                    canvas.save()
                    if (cornerRadius > 0) {
                        clipPath.reset()
                        clipPath.addRoundRect(dst, cornerRadius.toFloat(), cornerRadius.toFloat(), Path.Direction.CW)
                        canvas.clipPath(clipPath)
                    }
                    canvas.drawBitmap(bmp, null, dst, bmpPaint)
                    canvas.restore()
                    x += w + pad
                }
                return out
            }
        } catch (_: Throwable) {
            return null
        } finally {
            for (b in decoded) {
                if (!b.isRecycled) b.recycle()
            }
        }
    }

    override fun onDestroy() {
        binding.stitchPreviewImage.setImageDrawable(null)
        previewBitmap?.let { if (!it.isRecycled) it.recycle() }
        previewBitmap = null
        super.onDestroy()
    }
}
