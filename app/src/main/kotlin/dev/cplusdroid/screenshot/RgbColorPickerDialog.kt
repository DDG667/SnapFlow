package dev.cplusdroid.screenshot

import android.content.Context
import android.graphics.Color
import android.view.LayoutInflater
import androidx.core.graphics.ColorUtils
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.cplusdroid.screenshot.databinding.DialogRgbColorPickerBinding
import java.util.Locale

/**
 * Material 3 dialog combining an interactive 2D HSV color wheel with synchronized
 * R / G / B sliders and hex preview for picking custom annotation colors.
 */
object RgbColorPickerDialog {

    fun show(context: Context, initialColor: Int, onColorSelected: (Int) -> Unit) {
        val binding = DialogRgbColorPickerBinding.inflate(LayoutInflater.from(context))
        var currentColor = (0xFF000000.toInt()) or (initialColor and 0x00FFFFFF)
        var updating = false

        fun updatePreview(rgb: Int) {
            currentColor = (0xFF000000.toInt()) or (rgb and 0x00FFFFFF)
            binding.colorPreviewCard.setCardBackgroundColor(currentColor)
            val luminance = ColorUtils.calculateLuminance(currentColor)
            binding.colorHexText.setTextColor(if (luminance > 0.55) Color.BLACK else Color.WHITE)
            binding.colorHexText.text = String.format(Locale.US, "#%06X", currentColor and 0x00FFFFFF)
        }

        fun syncSliders(rgb: Int) {
            val r = Color.red(rgb)
            val g = Color.green(rgb)
            val b = Color.blue(rgb)
            binding.sliderRed.value = r.toFloat()
            binding.sliderGreen.value = g.toFloat()
            binding.sliderBlue.value = b.toFloat()
            binding.valueRed.text = r.toString()
            binding.valueGreen.text = g.toString()
            binding.valueBlue.text = b.toString()
        }

        updating = true
        binding.colorWheel.setColor(currentColor)
        syncSliders(currentColor)
        updatePreview(currentColor)
        updating = false

        binding.colorWheel.onColorChanged = { rgb ->
            if (!updating) {
                updating = true
                syncSliders(rgb)
                updatePreview(rgb)
                updating = false
            }
        }

        val onSliderChanged = com.google.android.material.slider.Slider.OnChangeListener { _, _, fromUser ->
            if (!fromUser || updating) return@OnChangeListener
            updating = true
            val r = binding.sliderRed.value.toInt().coerceIn(0, 255)
            val g = binding.sliderGreen.value.toInt().coerceIn(0, 255)
            val b = binding.sliderBlue.value.toInt().coerceIn(0, 255)
            binding.valueRed.text = r.toString()
            binding.valueGreen.text = g.toString()
            binding.valueBlue.text = b.toString()
            val rgb = Color.rgb(r, g, b)
            binding.colorWheel.setColor(rgb)
            updatePreview(rgb)
            updating = false
        }
        binding.sliderRed.addOnChangeListener(onSliderChanged)
        binding.sliderGreen.addOnChangeListener(onSliderChanged)
        binding.sliderBlue.addOnChangeListener(onSliderChanged)

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.color_picker_title)
            .setView(binding.root)
            .setNegativeButton(R.string.region_cancel, null)
            .setPositiveButton(R.string.color_picker_apply) { _, _ ->
                onColorSelected(currentColor)
            }
            .show()
    }
}
