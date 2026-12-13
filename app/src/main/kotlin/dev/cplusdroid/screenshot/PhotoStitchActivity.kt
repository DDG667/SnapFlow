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
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.os.BundleCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import dev.cplusdroid.screenshot.databinding.ActivityPhotoStitchBinding
import java.util.Collections
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Multi-photo vertical/horizontal stitcher allowing up to 12 gallery images to be
 * reordered by dragging, trimmed individually, joined with configurable spacing
 * and rounded corners, then edited or saved with OOM protection.
 */
class PhotoStitchActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPhotoStitchBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private val selectedUris = ArrayList<Uri>()
    private var previewBitmap: Bitmap? = null
    private var vertical = true
    private var spacingPx = 8
    private var cornerPx = 12
    private var busy = false
    private var appendOnPick = false
    private var previewGeneration = 0
    private val previewDebounceRunnable = Runnable { rebuildPreview() }
    private lateinit var thumbAdapter: ThumbStripAdapter

    private val pickerLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_PHOTOS)
    ) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        if (appendOnPick) {
            val remaining = MAX_PHOTOS - selectedUris.size
            if (remaining <= 0) {
                Toast.makeText(this, R.string.stitch_max_reached, Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            selectedUris.addAll(uris.take(remaining))
            if (uris.size > remaining) {
                Toast.makeText(this, R.string.stitch_max_reached, Toast.LENGTH_SHORT).show()
            }
        } else {
            selectedUris.clear()
            selectedUris.addAll(uris.take(MAX_PHOTOS))
        }
        thumbAdapter.notifyDataSetChanged()
        rebuildPreview()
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

        binding.stitchSpacingValue.text = getString(R.string.stitch_px_fmt, spacingPx)
        binding.stitchCornerValue.text = getString(R.string.stitch_px_fmt, cornerPx)
        binding.stitchSpacingSlider.addOnChangeListener { _, value, fromUser ->
            spacingPx = value.roundToInt()
            binding.stitchSpacingValue.text = getString(R.string.stitch_px_fmt, spacingPx)
            if (fromUser) scheduleDebouncedPreview()
        }
        binding.stitchCornerSlider.addOnChangeListener { _, value, fromUser ->
            cornerPx = value.roundToInt()
            binding.stitchCornerValue.text = getString(R.string.stitch_px_fmt, cornerPx)
            if (fromUser) scheduleDebouncedPreview()
        }

        thumbAdapter = ThumbStripAdapter()
        binding.stitchThumbStrip.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.stitchThumbStrip.adapter = thumbAdapter

        val dragCallback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0
        ) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                Collections.swap(selectedUris, from, to)
                thumbAdapter.notifyItemMoved(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun clearView(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ) {
                super.clearView(recyclerView, viewHolder)
                thumbAdapter.notifyDataSetChanged()
                rebuildPreview()
            }
        }
        ItemTouchHelper(dragCallback).attachToRecyclerView(binding.stitchThumbStrip)

        val launchPicker = { append: Boolean ->
            appendOnPick = append
            pickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        binding.btnPickPhotos.setOnClickListener { launchPicker(false) }
        binding.btnAddPhotos.setOnClickListener { launchPicker(true) }
        binding.btnEmptyPick.setOnClickListener { launchPicker(false) }
        binding.btnStitchEdit.setOnClickListener { exportStitched(openInPreview = true) }
        binding.btnStitchSave.setOnClickListener { exportStitched(openInPreview = false) }

        if (savedInstanceState != null) {
            BundleCompat.getParcelableArrayList(savedInstanceState, STATE_SELECTED_URIS, Uri::class.java)
                ?.let { restored ->
                    selectedUris.clear()
                    selectedUris.addAll(restored.take(MAX_PHOTOS))
                }
            thumbAdapter.notifyDataSetChanged()
            rebuildPreview()
        } else {
            launchPicker(false)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putParcelableArrayList(STATE_SELECTED_URIS, selectedUris)
    }

    private fun scheduleDebouncedPreview() {
        mainHandler.removeCallbacks(previewDebounceRunnable)
        mainHandler.postDelayed(previewDebounceRunnable, PREVIEW_DEBOUNCE_MS)
    }

    private fun updateStripVisibility() {
        val hasItems = selectedUris.isNotEmpty()
        binding.stitchThumbStrip.visibility = if (hasItems) View.VISIBLE else View.GONE
        binding.stitchReorderHint.visibility = if (selectedUris.size > 1) View.VISIBLE else View.GONE
        binding.btnAddPhotos.visibility = if (selectedUris.size in 1 until MAX_PHOTOS) View.VISIBLE else View.GONE
    }

    private fun rebuildPreview() {
        mainHandler.removeCallbacks(previewDebounceRunnable)
        val gen = ++previewGeneration
        updateStripVisibility()
        val uris = selectedUris.toList()
        if (uris.isEmpty()) {
            binding.stitchProgress.visibility = View.GONE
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
            if (gen != previewGeneration) return@runOnSaveThread
            val bmp = renderStitched(uris, isVert, space, corner, bgColor, maxEdge = 900)
            runOnUiThread {
                if (gen != previewGeneration || isDestroyed || isFinishing) {
                    if (bmp != null && !bmp.isRecycled) bmp.recycle()
                    return@runOnUiThread
                }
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
        val uris = selectedUris.toList()
        val isVert = vertical
        val space = spacingPx
        val corner = cornerPx
        val appContext = applicationContext

        ImageSaver.runOnSaveThread {
            val fullBmp = renderStitched(uris, isVert, space, corner, bgColor, maxEdge = 1440)
            runOnUiThread {
                if (isDestroyed || isFinishing) {
                    if (fullBmp != null && !fullBmp.isRecycled) fullBmp.recycle()
                    return@runOnUiThread
                }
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

            val rawSizes = decoded.map { it.width to it.height }
            val probeLayout = PhotoStitchMath.computeLayout(rawSizes, isVertical, spacing, maxEdge)
                ?: return null
            val budgetScale = MemoryBudget.computeSafeScale(
                probeLayout.outWidth,
                probeLayout.outHeight,
                MemoryBudget.currentFreeHeapBytes()
            )
            val safeMaxEdge = max(320, (maxEdge * budgetScale).roundToInt())
            val layout = if (budgetScale < 0.999f) {
                PhotoStitchMath.computeLayout(rawSizes, isVertical, spacing, safeMaxEdge) ?: return null
            } else {
                probeLayout
            }

            return drawStitchedBitmap(decoded, layout, cornerRadius, bgColor)
                ?: run {
                    System.gc()
                    val fallbackLayout = PhotoStitchMath.computeLayout(
                        rawSizes,
                        isVertical,
                        spacing,
                        max(280, (safeMaxEdge * 0.6f).roundToInt())
                    ) ?: return null
                    drawStitchedBitmap(decoded, fallbackLayout, cornerRadius, bgColor)
                }
        } catch (_: Throwable) {
            return null
        } finally {
            for (b in decoded) {
                if (!b.isRecycled) b.recycle()
            }
        }
    }

    private fun drawStitchedBitmap(
        decoded: List<Bitmap>,
        layout: PhotoStitchMath.StitchLayout,
        cornerRadius: Int,
        bgColor: Int
    ): Bitmap? {
        val out = try {
            Bitmap.createBitmap(layout.outWidth, layout.outHeight, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            return null
        }
        val canvas = Canvas(out)
        canvas.drawColor(bgColor)
        val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        val clipPath = Path()
        val cellCount = min(decoded.size, layout.cells.size)
        for (idx in 0 until cellCount) {
            val cell = layout.cells[idx]
            val dst = RectF(
                cell.left.toFloat(),
                cell.top.toFloat(),
                cell.right.toFloat(),
                cell.bottom.toFloat()
            )
            canvas.save()
            if (cornerRadius > 0) {
                clipPath.reset()
                clipPath.addRoundRect(
                    dst,
                    cornerRadius.toFloat(),
                    cornerRadius.toFloat(),
                    Path.Direction.CW
                )
                canvas.clipPath(clipPath)
            }
            canvas.drawBitmap(decoded[idx], null, dst, bmpPaint)
            canvas.restore()
        }
        return out
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(previewDebounceRunnable)
        binding.stitchPreviewImage.setImageDrawable(null)
        previewBitmap?.let { if (!it.isRecycled) it.recycle() }
        previewBitmap = null
        super.onDestroy()
    }

    private inner class ThumbStripAdapter : RecyclerView.Adapter<ThumbVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ThumbVH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_stitch_thumb, parent, false)
            return ThumbVH(v)
        }

        override fun getItemCount(): Int = selectedUris.size

        override fun onBindViewHolder(holder: ThumbVH, position: Int) {
            val uri = selectedUris[position]
            ThumbnailCache.loadInto(this@PhotoStitchActivity, uri, holder.img, 180, 180)
            holder.index.text = (position + 1).toString()
            holder.remove.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos in selectedUris.indices) {
                    selectedUris.removeAt(pos)
                    notifyDataSetChanged()
                    rebuildPreview()
                }
            }
        }
    }

    private class ThumbVH(view: View) : RecyclerView.ViewHolder(view) {
        val img: ImageView = view.findViewById(R.id.stitchThumbImg)
        val index: TextView = view.findViewById(R.id.stitchThumbIndex)
        val remove: TextView = view.findViewById(R.id.stitchThumbRemove)
    }

    companion object {
        private const val MAX_PHOTOS = 12
        private const val PREVIEW_DEBOUNCE_MS = 90L
        private const val STATE_SELECTED_URIS = "selected_uris"
    }
}
