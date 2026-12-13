package dev.cplusdroid.screenshot

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.TooltipCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import dev.cplusdroid.screenshot.databinding.ActivityPreviewBinding
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Post-capture Material 3 preview & editor screen supporting 4-edge cropping
 * (top, bottom, left, right), Brush/Box mosaic with adjustable strength,
 * Annotate tools (Pen, Arrow, Line, Box, Oval, Step badge, Text, Spotlight),
 * Undo/Redo, Beautify gradient frames, visual custom Split lines, multi-page
 * split editing, offline OCR + QR recognition, clipboard copy, and export.
 */
class PreviewActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPreviewBinding
    private var sourceBitmap: Bitmap? = null
    private val splitCtrl = PreviewSplitController()
    private var beautifyConfig = ImageEditor.BeautifyConfig()
    private var filePrefix = ImageSaver.PREFIX_LONG
    private var screenHeightPx = 1
    private var saving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureEdgeToEdge()

        binding = ActivityPreviewBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.previewRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val payload = CaptureSessionStore.takePayload()
        if (payload == null) {
            finish()
            return
        }
        sourceBitmap = payload.bitmap
        filePrefix = payload.prefix
        screenHeightPx = resolveScreenHeightPx()

        binding.cropView.onCropChanged = { rect ->
            updateMetrics(rect)
        }
        binding.cropView.onEditsChanged = {
            updateToolbarButtons()
        }
        binding.cropView.onTextPlacementRequested = { anchor ->
            promptTextNote(anchor)
        }
        binding.cropView.onEditTextRequested = { idx, existing ->
            promptEditTextNote(idx, existing)
        }
        binding.cropView.onSplitLinesChanged = { pageCount ->
            binding.splitAdjustCount.text = getString(R.string.split_lines_count_fmt, pageCount)
        }
        binding.cropView.setBitmap(payload.bitmap)

        setupToolsAndColors()
        TooltipCompat.setTooltipText(binding.btnRecognize, getString(R.string.preview_recognize_desc))
        TooltipCompat.setTooltipText(binding.btnUndo, getString(R.string.preview_undo))
        TooltipCompat.setTooltipText(binding.btnRedo, getString(R.string.preview_redo))
        TooltipCompat.setTooltipText(binding.btnRgbPicker, getString(R.string.color_picker_custom_desc))

        binding.btnRecognize.setOnClickListener {
            runRecognition()
        }
        binding.btnUndo.setOnClickListener {
            binding.cropView.undoLastOp()
        }
        binding.btnRedo.setOnClickListener {
            binding.cropView.redoLastOp()
        }
        binding.btnReset.setOnClickListener {
            binding.cropView.resetCrop()
        }
        binding.btnDiscard.setOnClickListener {
            if (!saving) finish()
        }
        binding.btnCopy.setOnClickListener {
            copyImageToClipboard()
        }
        binding.btnSplit.setOnClickListener {
            startSplitAdjustment()
        }
        binding.btnSplitAddLine.setOnClickListener {
            binding.cropView.addSplitLine()
        }
        binding.btnSplitRemoveLine.setOnClickListener {
            binding.cropView.removeLastSplitLine()
        }
        binding.btnSplitCancel.setOnClickListener {
            cancelSplitAdjustment()
        }
        binding.btnSplitConfirm.setOnClickListener {
            confirmSplitAdjustment()
        }
        binding.btnPrevPage.setOnClickListener {
            if (!saving && splitCtrl.currentIndex > 0) {
                switchToSplitPage(splitCtrl.currentIndex - 1)
            }
        }
        binding.btnNextPage.setOnClickListener {
            if (!saving && splitCtrl.currentIndex < splitCtrl.count - 1) {
                switchToSplitPage(splitCtrl.currentIndex + 1)
            }
        }
        binding.btnDeletePage.setOnClickListener {
            if (!saving) deleteCurrentSplitPage()
        }
        binding.btnSaveCurrentPage.setOnClickListener {
            if (!saving) saveSingleCurrentPage()
        }
        binding.btnShare.setOnClickListener {
            commitImage(shareAfterSave = true, splitPages = false)
        }
        binding.btnSave.setOnClickListener {
            commitImage(shareAfterSave = false, splitPages = false)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (saving) return
                if (splitCtrl.splitLineModeActive) {
                    cancelSplitAdjustment()
                    return
                }
                if (binding.cropView.hasEdits() || binding.cropView.isCropped() || splitCtrl.isActive) {
                    MaterialAlertDialogBuilder(this@PreviewActivity)
                        .setTitle(R.string.discard_confirm_title)
                        .setMessage(R.string.discard_confirm_msg)
                        .setNegativeButton(R.string.region_cancel, null)
                        .setPositiveButton(R.string.preview_discard) { _, _ -> finish() }
                        .show()
                } else {
                    finish()
                }
            }
        })
    }

    private fun setupToolsAndColors() {
        val density = resources.displayMetrics.density
        val primaryColor = MaterialColors.getColor(
            binding.root, com.google.android.material.R.attr.colorPrimary, Color.rgb(27, 110, 243)
        )
        val outline = MaterialColors.getColor(
            binding.root, com.google.android.material.R.attr.colorOutline, Color.GRAY
        )
        val surfaceHighest = MaterialColors.getColor(
            binding.root, com.google.android.material.R.attr.colorSurfaceContainerHighest, Color.LTGRAY
        )
        val onSurface = MaterialColors.getColor(
            binding.root, com.google.android.material.R.attr.colorOnSurface, Color.BLACK
        )

        val swatchColors = listOf(
            binding.colorRed to Color.rgb(229, 57, 53),
            binding.colorAmber to Color.rgb(251, 140, 0),
            binding.colorYellow to Color.rgb(253, 216, 53),
            binding.colorGreen to Color.rgb(67, 160, 71),
            binding.colorBlue to Color.rgb(30, 136, 229),
            binding.colorPrimary to primaryColor,
            binding.colorPurple to Color.rgb(142, 36, 170),
            binding.colorWhite to Color.WHITE,
            binding.colorInk to Color.rgb(28, 27, 31)
        )

        val defaultColor = Color.rgb(229, 57, 53)
        var currentColor = AppPrefs.getPenColor(this, defaultColor)
        var currentWidthLevel = AppPrefs.getPenWidthLevel(this)

        fun updateStrokePreview() {
            val minPx = 4f * density
            val maxPx = 22f * density
            val frac = (currentWidthLevel - ImageEditor.MIN_WIDTH_LEVEL).toFloat() /
                (ImageEditor.MAX_WIDTH_LEVEL - ImageEditor.MIN_WIDTH_LEVEL)
            val dotPx = (minPx + frac * (maxPx - minPx)).roundToInt()
            val lp = binding.strokePreviewDot.layoutParams
            lp.width = dotPx
            lp.height = dotPx
            binding.strokePreviewDot.layoutParams = lp
            binding.strokePreviewDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(currentColor)
                setStroke((1f * density).roundToInt().coerceAtLeast(1), outline)
            }
            binding.penWidthLabel.text = currentWidthLevel.toString()
        }

        fun applyColor(color: Int, selectedPreset: MaterialButton?, persist: Boolean) {
            currentColor = (0xFF000000.toInt()) or (color and 0x00FFFFFF)
            binding.cropView.setActiveColor(currentColor)
            if (persist) AppPrefs.setPenColor(this, currentColor)

            val selectedStrokeW = (3f * density).roundToInt()
            for ((btn, presetColor) in swatchColors) {
                val selected = btn === selectedPreset
                btn.strokeWidth = if (selected) selectedStrokeW else 1
                val ringColor = if (selected) {
                    if (ColorUtils.calculateLuminance(presetColor) > 0.78) primaryColor else presetColor
                } else {
                    outline
                }
                btn.strokeColor = ColorStateList.valueOf(ringColor)
            }

            if (selectedPreset == null) {
                binding.btnRgbPicker.backgroundTintList = ColorStateList.valueOf(currentColor)
                val iconTint = if (ColorUtils.calculateLuminance(currentColor) > 0.55) Color.BLACK else Color.WHITE
                binding.btnRgbPicker.iconTint = ColorStateList.valueOf(iconTint)
                binding.btnRgbPicker.strokeWidth = selectedStrokeW
                binding.btnRgbPicker.strokeColor = ColorStateList.valueOf(primaryColor)
            } else {
                binding.btnRgbPicker.backgroundTintList = ColorStateList.valueOf(surfaceHighest)
                binding.btnRgbPicker.iconTint = ColorStateList.valueOf(onSurface)
                binding.btnRgbPicker.strokeWidth = 1
                binding.btnRgbPicker.strokeColor = ColorStateList.valueOf(outline)
            }

            updateStrokePreview()
        }

        for ((btn, color) in swatchColors) {
            btn.setOnClickListener { applyColor(color, btn, persist = true) }
        }
        binding.btnRgbPicker.setOnClickListener {
            RgbColorPickerDialog.show(this, currentColor) { picked ->
                val matching = swatchColors.firstOrNull { (_, c) ->
                    (c and 0x00FFFFFF) == (picked and 0x00FFFFFF)
                }?.first
                applyColor(picked, matching, persist = true)
            }
        }

        val initialMatch = swatchColors.firstOrNull { (_, c) ->
            (c and 0x00FFFFFF) == (currentColor and 0x00FFFFFF)
        }?.first
        applyColor(currentColor, initialMatch, persist = false)

        binding.penWidthSlider.value = currentWidthLevel.toFloat()
        binding.cropView.setActiveStrokeWidthFrac(ImageEditor.widthLevelToFrac(currentWidthLevel))
        updateStrokePreview()

        binding.penWidthSlider.addOnChangeListener { _, value, fromUser ->
            val level = value.roundToInt().coerceIn(ImageEditor.MIN_WIDTH_LEVEL, ImageEditor.MAX_WIDTH_LEVEL)
            currentWidthLevel = level
            binding.cropView.setActiveStrokeWidthFrac(ImageEditor.widthLevelToFrac(level))
            updateStrokePreview()
            if (fromUser) AppPrefs.setPenWidthLevel(this, level)
        }

        var currentAnnotateMode = AppPrefs.getAnnotateMode(this)
        val annotateButtons = listOf(
            R.id.annotateModePen to ImageEditor.AnnotateMode.PEN,
            R.id.annotateModeArrow to ImageEditor.AnnotateMode.ARROW,
            R.id.annotateModeLine to ImageEditor.AnnotateMode.LINE,
            R.id.annotateModeRect to ImageEditor.AnnotateMode.RECT,
            R.id.annotateModeOval to ImageEditor.AnnotateMode.OVAL,
            R.id.annotateModeStep to ImageEditor.AnnotateMode.STEP,
            R.id.annotateModeText to ImageEditor.AnnotateMode.TEXT,
            R.id.annotateModeSpotlight to ImageEditor.AnnotateMode.SPOTLIGHT
        )

        fun updateAnnotateStyleVisibility() {
            val needColorWidth = currentAnnotateMode != ImageEditor.AnnotateMode.SPOTLIGHT
            val vis = if (needColorWidth) View.VISIBLE else View.GONE
            binding.styleColorRow.visibility = vis
            binding.styleWidthRow.visibility = vis
        }

        val initialAnnotateId = annotateButtons.firstOrNull { it.second == currentAnnotateMode }?.first
            ?: R.id.annotateModePen
        binding.annotateModeToggle.check(initialAnnotateId)
        updateAnnotateStyleVisibility()

        binding.annotateModeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val picked = annotateButtons.firstOrNull { it.first == checkedId }?.second ?: return@addOnButtonCheckedListener
            currentAnnotateMode = picked
            AppPrefs.setAnnotateMode(this, picked)
            updateAnnotateStyleVisibility()
            if (binding.toolToggle.checkedButtonId == R.id.toolAnnotate && !splitCtrl.splitLineModeActive) {
                binding.cropView.setTool(picked.toEditorTool())
            }
        }

        setupMosaicControls(density, primaryColor)
        setupBeautifyControls(primaryColor)

        binding.toolToggle.check(R.id.toolCrop)
        binding.toolToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            if (splitCtrl.splitLineModeActive) {
                cancelSplitAdjustment(skipToolReset = true)
            }
            val tool = when (checkedId) {
                R.id.toolMosaic -> ImageEditor.EditorTool.MOSAIC
                R.id.toolAnnotate -> currentAnnotateMode.toEditorTool()
                else -> ImageEditor.EditorTool.CROP
            }
            binding.cropView.setTool(tool)
            TransitionManager.beginDelayedTransition(
                binding.previewRoot,
                AutoTransition().setDuration(140L)
            )
            binding.stylePanel.visibility =
                if (checkedId == R.id.toolAnnotate) View.VISIBLE else View.GONE
            binding.mosaicPanel.visibility =
                if (checkedId == R.id.toolMosaic) View.VISIBLE else View.GONE
            binding.beautifyPanel.visibility =
                if (checkedId == R.id.toolBeautify) View.VISIBLE else View.GONE
        }
    }

    private fun setupBeautifyControls(primaryColor: Int) {
        val density = resources.displayMetrics.density
        val secondaryContainer = MaterialColors.getColor(
            binding.root, com.google.android.material.R.attr.colorPrimaryContainer, primaryColor
        )
        val outline = MaterialColors.getColor(
            binding.root, com.google.android.material.R.attr.colorOutline, Color.GRAY
        )
        beautifyConfig = ImageEditor.BeautifyConfig(
            background = ImageEditor.FrameBackground.NONE,
            monetStartColor = primaryColor,
            monetEndColor = secondaryContainer
        )
        val frameButtons = mapOf(
            R.id.frameNone to ImageEditor.FrameBackground.NONE,
            R.id.frameMonet to ImageEditor.FrameBackground.MONET,
            R.id.frameOcean to ImageEditor.FrameBackground.OCEAN,
            R.id.frameSunset to ImageEditor.FrameBackground.SUNSET,
            R.id.frameForest to ImageEditor.FrameBackground.FOREST,
            R.id.frameSlate to ImageEditor.FrameBackground.SLATE,
            R.id.frameLight to ImageEditor.FrameBackground.LIGHT
        )
        val swatchSizePx = (14 * density).roundToInt()
        val swatchStrokePx = (1 * density).roundToInt().coerceAtLeast(1)
        for ((btnId, bg) in frameButtons) {
            if (bg == ImageEditor.FrameBackground.NONE) continue
            val btn = binding.beautifyToggle.findViewById<MaterialButton>(btnId) ?: continue
            val (startCol, endCol) = ImageEditor.frameGradientColors(beautifyConfig.copy(background = bg))
            val swatch = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(startCol, endCol)
            ).apply {
                shape = GradientDrawable.OVAL
                setSize(swatchSizePx, swatchSizePx)
                setStroke(swatchStrokePx, outline)
            }
            btn.icon = swatch
            btn.iconTint = null
            btn.iconSize = swatchSizePx
            btn.iconPadding = (6 * density).roundToInt()
            btn.iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        }
        binding.beautifyToggle.check(R.id.frameNone)
        binding.beautifyToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val bg = frameButtons[checkedId] ?: return@addOnButtonCheckedListener
            beautifyConfig = beautifyConfig.copy(background = bg)
            binding.cropView.setBeautifyConfig(beautifyConfig)
        }
    }

    private fun setupMosaicControls(density: Float, primaryColor: Int) {
        val primaryContainer = MaterialColors.getColor(
            binding.root, com.google.android.material.R.attr.colorPrimaryContainer, primaryColor
        )
        var currentMode = AppPrefs.getMosaicMode(this)
        var currentIntensity = AppPrefs.getMosaicIntensity(this)
        var currentBrushLevel = AppPrefs.getMosaicBrushLevel(this)

        fun updateBrushDot() {
            val minPx = 6f * density
            val maxPx = 24f * density
            val frac = (currentBrushLevel - ImageEditor.MIN_MOSAIC_BRUSH_LEVEL).toFloat() /
                (ImageEditor.MAX_MOSAIC_BRUSH_LEVEL - ImageEditor.MIN_MOSAIC_BRUSH_LEVEL)
            val dotPx = (minPx + frac * (maxPx - minPx)).roundToInt()
            val lp = binding.mosaicBrushPreviewDot.layoutParams
            lp.width = dotPx
            lp.height = dotPx
            binding.mosaicBrushPreviewDot.layoutParams = lp
            binding.mosaicBrushPreviewDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(primaryContainer)
                setStroke((1.5f * density).roundToInt().coerceAtLeast(1), primaryColor)
            }
            binding.mosaicBrushLabel.text = currentBrushLevel.toString()
        }

        fun applyMode(mode: ImageEditor.MosaicMode, persist: Boolean) {
            currentMode = mode
            binding.cropView.setMosaicMode(mode)
            binding.mosaicBrushRow.visibility =
                if (mode == ImageEditor.MosaicMode.BRUSH) View.VISIBLE else View.GONE
            if (persist) AppPrefs.setMosaicMode(this, mode)
        }

        binding.mosaicModeToggle.check(
            if (currentMode == ImageEditor.MosaicMode.BRUSH) R.id.mosaicModeBrush else R.id.mosaicModeRect
        )
        applyMode(currentMode, persist = false)
        binding.mosaicModeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = if (checkedId == R.id.mosaicModeBrush) {
                ImageEditor.MosaicMode.BRUSH
            } else {
                ImageEditor.MosaicMode.RECT
            }
            applyMode(mode, persist = true)
        }

        binding.mosaicIntensitySlider.value = currentIntensity.toFloat()
        binding.cropView.setMosaicIntensity(currentIntensity)
        binding.mosaicIntensityLabel.text = currentIntensity.toString()
        binding.mosaicIntensitySlider.addOnChangeListener { _, value, fromUser ->
            currentIntensity = value.roundToInt()
                .coerceIn(ImageEditor.MIN_MOSAIC_INTENSITY, ImageEditor.MAX_MOSAIC_INTENSITY)
            binding.cropView.setMosaicIntensity(currentIntensity)
            binding.mosaicIntensityLabel.text = currentIntensity.toString()
            if (fromUser) AppPrefs.setMosaicIntensity(this, currentIntensity)
        }

        binding.mosaicBrushSlider.value = currentBrushLevel.toFloat()
        binding.cropView.setMosaicBrushWidthFrac(ImageEditor.mosaicBrushLevelToFrac(currentBrushLevel))
        updateBrushDot()
        binding.mosaicBrushSlider.addOnChangeListener { _, value, fromUser ->
            currentBrushLevel = value.roundToInt()
                .coerceIn(ImageEditor.MIN_MOSAIC_BRUSH_LEVEL, ImageEditor.MAX_MOSAIC_BRUSH_LEVEL)
            binding.cropView.setMosaicBrushWidthFrac(
                ImageEditor.mosaicBrushLevelToFrac(currentBrushLevel)
            )
            updateBrushDot()
            if (fromUser) AppPrefs.setMosaicBrushLevel(this, currentBrushLevel)
        }
    }

    private fun resolveScreenHeightPx(): Int {
        val wm = getSystemService(WindowManager::class.java)
        return wm?.maximumWindowMetrics?.bounds?.height()
            ?: resources.displayMetrics.heightPixels.coerceAtLeast(1)
    }

    private fun buildMaterialTextInputDialogView(initialText: String = ""): Pair<FrameLayout, TextInputEditText> {
        val density = resources.displayMetrics.density
        val editText = TextInputEditText(this).apply {
            hint = getString(R.string.text_note_hint)
            if (initialText.isNotEmpty()) {
                setText(initialText)
                setSelection(initialText.length)
            }
        }
        val til = TextInputLayout(
            this,
            null,
            com.google.android.material.R.attr.textInputOutlinedStyle
        ).apply {
            addView(editText)
        }
        val wrapper = FrameLayout(this).apply {
            val hPad = (20 * density).toInt()
            val vPad = (8 * density).toInt()
            setPadding(hPad, vPad, hPad, 0)
            addView(til)
        }
        return wrapper to editText
    }

    private fun promptTextNote(anchor: android.graphics.PointF) {
        val (container, input) = buildMaterialTextInputDialogView()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.tool_text)
            .setView(container)
            .setNegativeButton(R.string.region_cancel, null)
            .setPositiveButton(R.string.color_picker_apply) { _, _ ->
                binding.cropView.addTextNote(anchor, input.text?.toString().orEmpty())
            }
            .show()
    }

    private fun promptEditTextNote(index: Int, existing: ImageEditor.EditOp.TextNote) {
        val (container, input) = buildMaterialTextInputDialogView(existing.text)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.text_note_edit)
            .setView(container)
            .setNeutralButton(R.string.action_delete) { _, _ ->
                binding.cropView.updateTextNote(index, "")
            }
            .setNegativeButton(R.string.region_cancel, null)
            .setPositiveButton(R.string.color_picker_apply) { _, _ ->
                binding.cropView.updateTextNote(index, input.text?.toString().orEmpty())
            }
            .show()
    }

    private fun runRecognition() {
        if (saving) return
        val src = splitCtrl.current()?.bitmap ?: sourceBitmap ?: return
        saving = true
        setActionsEnabled(false)
        binding.savingProgress.visibility = View.VISIBLE
        val cropRect = binding.cropView.cropRectPx()
        val ops = binding.cropView.getEditOps()

        ImageSaver.runOnSaveThread {
            val prepared = ImageEditor.applyEditsAndCrop(src, cropRect, ops)
            TextQrRecognizer.analyzeAsync(prepared) { result ->
                if (isDestroyed || isFinishing) return@analyzeAsync
                saving = false
                binding.savingProgress.visibility = View.GONE
                setActionsEnabled(true)
                showRecognitionDialog(result)
            }
        }
    }

    private fun showRecognitionDialog(result: TextQrRecognizer.RecognitionResult) {
        if (result.qrContents.isEmpty() && result.ocrText.isBlank()) {
            Toast.makeText(this, R.string.recognize_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val density = resources.displayMetrics.density
        val pad = (18 * density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (8 * density).toInt(), pad, (4 * density).toInt())
        }
        val combinedText = buildString {
            if (result.qrContents.isNotEmpty()) {
                append(result.qrContents.joinToString("\n"))
                if (result.ocrText.isNotBlank()) append("\n\n")
            }
            append(result.ocrText)
        }.trim()

        if (result.qrContents.isNotEmpty()) {
            val qrHeader = TextView(this).apply {
                text = getString(R.string.recognize_qr_header)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
            }
            container.addView(qrHeader)
            for (qr in result.qrContents) {
                val tv = TextView(this).apply {
                    text = qr
                    setTextIsSelectable(true)
                    setPadding(0, (4 * density).toInt(), 0, (4 * density).toInt())
                }
                container.addView(tv)
                if (qr.startsWith("http://", true) || qr.startsWith("https://", true)) {
                    val openBtn = MaterialButton(this).apply {
                        text = getString(R.string.recognize_open_link)
                        setOnClickListener {
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(qr)))
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    container.addView(openBtn)
                }
            }
        }
        if (result.ocrText.isNotBlank()) {
            val ocrHeader = TextView(this).apply {
                text = getString(R.string.recognize_text_header)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
                setPadding(0, (8 * density).toInt(), 0, (4 * density).toInt())
            }
            val ocrBody = TextView(this).apply {
                text = result.ocrText
                setTextIsSelectable(true)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            }
            container.addView(ocrHeader)
            container.addView(ocrBody)
        }

        val scroll = androidx.core.widget.NestedScrollView(this).apply { addView(container) }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.recognize_title)
            .setView(scroll)
            .setNegativeButton(R.string.region_cancel, null)
            .setNeutralButton(R.string.preview_share) { _, _ ->
                val share = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, combinedText)
                startActivity(Intent.createChooser(share, getString(R.string.preview_share)))
            }
            .setPositiveButton(R.string.action_copy) { _, _ ->
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText(getString(R.string.recognize_title), combinedText))
                Toast.makeText(this, R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun startSplitAdjustment() {
        if (saving || splitCtrl.isActive) return
        val cropRect = binding.cropView.cropRectPx()
        val cuts = CaptureGeometryMath.defaultCutFractions(cropRect.height(), screenHeightPx)
        if (cuts.isEmpty()) {
            commitImage(shareAfterSave = false, splitPages = true)
            return
        }
        splitCtrl.splitLineModeActive = true
        binding.stylePanel.visibility = View.GONE
        binding.mosaicPanel.visibility = View.GONE
        binding.beautifyPanel.visibility = View.GONE
        binding.splitAdjustBar.visibility = View.VISIBLE
        binding.cropView.enterSplitLineMode(cuts)
    }

    private fun cancelSplitAdjustment(skipToolReset: Boolean = false) {
        if (!splitCtrl.splitLineModeActive) return
        splitCtrl.splitLineModeActive = false
        binding.splitAdjustBar.visibility = View.GONE
        if (!skipToolReset) {
            binding.cropView.exitSplitLineMode()
            binding.toolToggle.check(R.id.toolCrop)
        } else {
            binding.cropView.exitSplitLineMode()
        }
    }

    private fun confirmSplitAdjustment() {
        if (!splitCtrl.splitLineModeActive) return
        val cuts = binding.cropView.getSplitCutFractions()
        cancelSplitAdjustment(skipToolReset = false)
        if (binding.cropView.hasEdits() || binding.cropView.isCropped()) {
            commitImageWithCustomCuts(cuts)
        } else {
            enterSplitEditMode(cuts)
        }
    }

    private fun enterSplitEditMode(cuts: List<Float>) {
        if (saving || splitCtrl.isActive) return
        val src = sourceBitmap ?: return
        saving = true
        setActionsEnabled(false)
        binding.savingProgress.visibility = View.VISIBLE

        ImageSaver.runOnSaveThread {
            val slices = CaptureGeometryMath.computeCustomPageSlices(src.height, cuts)
            val createdBitmaps = if (slices.size > 1) {
                slices.map { range ->
                    val h = (range.last - range.first + 1).coerceAtLeast(1)
                    Bitmap.createBitmap(src, 0, range.first, src.width, h)
                }
            } else {
                emptyList()
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) {
                    createdBitmaps.forEach { if (!it.isRecycled) it.recycle() }
                    return@runOnUiThread
                }
                saving = false
                binding.savingProgress.visibility = View.GONE
                if (createdBitmaps.isEmpty()) {
                    setActionsEnabled(true)
                    commitImage(shareAfterSave = false, splitPages = true)
                    return@runOnUiThread
                }
                splitCtrl.enterPages(createdBitmaps)
                sourceBitmap = null
                binding.cropView.releaseTiles()
                if (!src.isRecycled) src.recycle()

                binding.splitPagerBar.visibility = View.VISIBLE
                binding.btnSplit.visibility = View.GONE
                binding.btnSave.text = getString(R.string.preview_save_all_fmt, splitCtrl.count)
                loadCurrentSplitPage()
                setActionsEnabled(true)
                Toast.makeText(
                    this,
                    getString(R.string.split_edit_entered, splitCtrl.count),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun deleteCurrentSplitPage() {
        if (!splitCtrl.deleteCurrentPage()) return
        binding.btnSave.text = getString(R.string.preview_save_all_fmt, splitCtrl.count)
        loadCurrentSplitPage()
    }

    private fun saveSingleCurrentPage() {
        val state = splitCtrl.current() ?: return
        if (saving) return
        saveCurrentPageState()
        val pageNo = splitCtrl.currentIndex + 1
        saving = true
        setActionsEnabled(false)
        binding.savingProgress.visibility = View.VISIBLE
        val cropRect = binding.cropView.cropRectPx()
        val ops = binding.cropView.getEditOps()
        val activeFrame = beautifyConfig
        val appContext = applicationContext
        val format = AppPrefs.getExportFormat(appContext)
        val quality = AppPrefs.getExportQuality(appContext)

        ImageSaver.runOnSaveThread {
            val rendered = ImageEditor.applyEditsAndCrop(state.bitmap, cropRect, ops, activeFrame)
            val uri = ImageSaver.saveScreenshot(
                context = appContext,
                bitmap = rendered,
                prefix = filePrefix,
                format = format,
                quality = quality,
                suffix = "_p$pageNo"
            )
            val outW = rendered.width
            val outH = rendered.height
            if (!rendered.isRecycled) rendered.recycle()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                saving = false
                binding.savingProgress.visibility = View.GONE
                setActionsEnabled(true)
                val msg = if (uri != null) {
                    getString(R.string.saved_to_gallery, outW, outH)
                } else {
                    getString(R.string.save_failed)
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveCurrentPageState() {
        splitCtrl.saveCurrentState(
            binding.cropView.getCropFractions(),
            binding.cropView.getEditOps()
        )
    }

    private fun switchToSplitPage(newIndex: Int) {
        if (!splitCtrl.isActive || newIndex == splitCtrl.currentIndex) return
        saveCurrentPageState()
        if (splitCtrl.switchTo(newIndex)) {
            loadCurrentSplitPage()
        }
    }

    private fun loadCurrentSplitPage() {
        val state = splitCtrl.current() ?: return
        binding.cropView.setBitmap(
            bitmap = state.bitmap,
            cropLeft = state.cropLeftFrac,
            cropTop = state.cropTopFrac,
            cropRight = state.cropRightFrac,
            cropBottom = state.cropBottomFrac,
            initialOps = state.ops
        )
        binding.previewScroll.scrollTo(0, 0)
        binding.splitPageIndicator.text =
            getString(R.string.split_page_fmt, splitCtrl.currentIndex + 1, splitCtrl.count)
        updateSplitNavButtons(enabled = !saving)
    }

    private fun updateSplitNavButtons(enabled: Boolean) {
        binding.btnPrevPage.isEnabled = enabled && splitCtrl.currentIndex > 0
        binding.btnNextPage.isEnabled = enabled && splitCtrl.currentIndex < splitCtrl.count - 1
        binding.btnDeletePage.isEnabled = enabled && splitCtrl.count > 1
        binding.btnSaveCurrentPage.isEnabled = enabled && splitCtrl.isActive
    }

    private fun updateMetrics(cropRect: Rect) {
        val screens = String.format(Locale.US, "%.1f", cropRect.height().toFloat() / screenHeightPx)
        binding.previewMetrics.text =
            getString(R.string.preview_metrics_fmt, cropRect.width(), cropRect.height(), screens)
        binding.btnSplit.visibility = if (!splitCtrl.isActive && cropRect.height() > (screenHeightPx * 1.6f)) {
            View.VISIBLE
        } else {
            View.GONE
        }
        updateToolbarButtons()
    }

    private fun updateToolbarButtons() {
        binding.btnUndo.visibility = if (binding.cropView.hasEdits()) View.VISIBLE else View.GONE
        binding.btnRedo.visibility = if (binding.cropView.canRedo()) View.VISIBLE else View.GONE
        binding.btnReset.visibility = if (binding.cropView.isCropped()) View.VISIBLE else View.GONE
    }

    private fun copyImageToClipboard() {
        if (saving) return
        val src = splitCtrl.current()?.bitmap ?: sourceBitmap ?: return
        saving = true
        setActionsEnabled(false)
        binding.savingProgress.visibility = View.VISIBLE
        val cropRect = binding.cropView.cropRectPx()
        val ops = binding.cropView.getEditOps()
        val activeFrame = beautifyConfig
        val appContext = applicationContext

        ImageSaver.runOnSaveThread {
            val outBmp = ImageEditor.applyEditsAndCrop(src, cropRect, ops, activeFrame)
            val ok = ImageSaver.copyBitmapToClipboard(appContext, outBmp)
            if (!outBmp.isRecycled) outBmp.recycle()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                saving = false
                binding.savingProgress.visibility = View.GONE
                setActionsEnabled(true)
                Toast.makeText(
                    this,
                    if (ok) R.string.copied_to_clipboard else R.string.save_failed,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun commitImageWithCustomCuts(cuts: List<Float>) {
        commitImage(shareAfterSave = false, splitPages = true, customCuts = cuts)
    }

    private fun commitImage(
        shareAfterSave: Boolean,
        splitPages: Boolean,
        customCuts: List<Float>? = null
    ) {
        if (saving) return
        if (splitCtrl.isActive) {
            commitSplitPages(shareAfterSave)
            return
        }
        val src = sourceBitmap ?: return
        saving = true
        setActionsEnabled(false)
        binding.savingProgress.visibility = View.VISIBLE

        val cropRect = binding.cropView.cropRectPx()
        val ops = binding.cropView.getEditOps()
        val activeFrame = beautifyConfig
        val appContext = applicationContext
        val format = AppPrefs.getExportFormat(appContext)
        val quality = AppPrefs.getExportQuality(appContext)

        ImageSaver.runOnSaveThread {
            val rendered = ImageEditor.applyEditsAndCrop(src, cropRect, ops, activeFrame)
            val outW = rendered.width
            val outH = rendered.height
            val uris = if (splitPages && customCuts != null) {
                ImageSaver.saveSplitPages(
                    context = appContext,
                    bitmap = rendered,
                    cutFractions = customCuts,
                    prefix = filePrefix,
                    format = format,
                    quality = quality
                )
            } else if (splitPages) {
                ImageSaver.saveSplitPages(
                    context = appContext,
                    bitmap = rendered,
                    pageHeightPx = screenHeightPx,
                    prefix = filePrefix,
                    format = format,
                    quality = quality
                )
            } else {
                listOfNotNull(
                    ImageSaver.saveScreenshot(
                        context = appContext,
                        bitmap = rendered,
                        prefix = filePrefix,
                        format = format,
                        quality = quality
                    )
                )
            }
            val thumb = if (uris.isNotEmpty()) ImageSaver.buildNotificationThumb(rendered) else null
            if (!rendered.isRecycled) rendered.recycle()

            runOnUiThread {
                if (isDestroyed || isFinishing) {
                    thumb?.first?.recycle()
                    return@runOnUiThread
                }
                saving = false
                binding.savingProgress.visibility = View.GONE
                if (uris.isEmpty()) {
                    thumb?.first?.recycle()
                    setActionsEnabled(true)
                    Toast.makeText(this, R.string.save_failed, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }

                if (!src.isRecycled) src.recycle()
                sourceBitmap = null

                ImageSaver.showSavedNotification(
                    context = appContext,
                    uri = uris.first(),
                    width = outW,
                    height = outH,
                    mimeType = format.mimeType,
                    thumbnail = thumb?.first,
                    pageCount = uris.size
                )
                thumb?.first?.recycle()

                if (shareAfterSave) {
                    val shareIntent = Intent(Intent.ACTION_SEND)
                        .setType(format.mimeType)
                        .putExtra(Intent.EXTRA_STREAM, uris.first())
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    startActivity(Intent.createChooser(shareIntent, getString(R.string.preview_share)))
                } else {
                    val toastMsg = if (uris.size > 1) {
                        getString(R.string.saved_split_pages, uris.size)
                    } else {
                        getString(R.string.saved_to_gallery, outW, outH)
                    }
                    Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
                }
                finish()
            }
        }
    }

    private fun commitSplitPages(shareAfterSave: Boolean) {
        saveCurrentPageState()
        val snapshots = splitCtrl.pages.map { state ->
            Triple(state.bitmap, splitCtrl.computeCropRect(state), state.ops.toList())
        }
        saving = true
        setActionsEnabled(false)
        binding.savingProgress.visibility = View.VISIBLE

        val activeFrame = beautifyConfig
        val appContext = applicationContext
        val format = AppPrefs.getExportFormat(appContext)
        val quality = AppPrefs.getExportQuality(appContext)

        ImageSaver.runOnSaveThread {
            val uris = ArrayList<Uri>(snapshots.size)
            var thumb: Triple<Bitmap, Int, Int>? = null
            for ((index, item) in snapshots.withIndex()) {
                val (bmp, cropRect, ops) = item
                val rendered = ImageEditor.applyEditsAndCrop(bmp, cropRect, ops, activeFrame)
                val suffix = if (snapshots.size > 1) "_p${index + 1}" else ""
                val uri = ImageSaver.saveScreenshot(
                    context = appContext,
                    bitmap = rendered,
                    prefix = filePrefix,
                    format = format,
                    quality = quality,
                    suffix = suffix
                )
                if (uri != null) {
                    uris.add(uri)
                    if (thumb == null) {
                        thumb = ImageSaver.buildNotificationThumb(rendered)
                    }
                }
                if (!rendered.isRecycled) rendered.recycle()
            }

            runOnUiThread {
                if (isDestroyed || isFinishing) {
                    thumb?.first?.recycle()
                    return@runOnUiThread
                }
                saving = false
                binding.savingProgress.visibility = View.GONE
                if (uris.isEmpty()) {
                    thumb?.first?.recycle()
                    setActionsEnabled(true)
                    Toast.makeText(this, R.string.save_failed, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }

                recycleSplitPages()
                val firstW = thumb?.second ?: 0
                val firstH = thumb?.third ?: 0
                ImageSaver.showSavedNotification(
                    context = appContext,
                    uri = uris.first(),
                    width = firstW,
                    height = firstH,
                    mimeType = format.mimeType,
                    thumbnail = thumb?.first,
                    pageCount = uris.size
                )
                thumb?.first?.recycle()

                if (shareAfterSave) {
                    val shareIntent = if (uris.size > 1) {
                        Intent(Intent.ACTION_SEND_MULTIPLE)
                            .setType(format.mimeType)
                            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } else {
                        Intent(Intent.ACTION_SEND)
                            .setType(format.mimeType)
                            .putExtra(Intent.EXTRA_STREAM, uris.first())
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(shareIntent, getString(R.string.preview_share)))
                } else {
                    Toast.makeText(
                        this,
                        getString(R.string.saved_split_pages, uris.size),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                finish()
            }
        }
    }

    private fun setActionsEnabled(enabled: Boolean) {
        binding.btnDiscard.isEnabled = enabled
        binding.btnShare.isEnabled = enabled
        binding.btnSave.isEnabled = enabled
        binding.btnCopy.isEnabled = enabled
        binding.btnSplit.isEnabled = enabled
        binding.btnUndo.isEnabled = enabled
        binding.btnRedo.isEnabled = enabled
        binding.btnReset.isEnabled = enabled
        binding.btnRecognize.isEnabled = enabled
        updateSplitNavButtons(enabled)
    }

    private fun recycleSplitPages() {
        splitCtrl.recycleAll()
    }

    override fun onDestroy() {
        binding.cropView.releaseTiles()
        splitCtrl.recycleAll()
        val src = sourceBitmap
        sourceBitmap = null
        if (src != null && !src.isRecycled) {
            src.recycle()
        }
        super.onDestroy()
    }
}
