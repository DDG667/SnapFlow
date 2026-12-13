package dev.cplusdroid.screenshot

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.cplusdroid.screenshot.databinding.ActivityCaptureChooserBinding

/**
 * Floating Material 3 Monet chooser shown when long-pressing the Quick Settings tile
 * (`android.service.quicksettings.action.QS_TILE_PREFERENCES`).
 *
 * Offers instant selection between Scrolling, Full-Screen, and Region capture, a quick
 * Auto/Manual scroll mode switch, and a link to full settings.
 */
class CaptureChooserActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCaptureChooserBinding
    private var launched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureEdgeToEdge()

        binding = ActivityCaptureChooserBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.chooserCard.alpha = 0f
        binding.chooserCard.translationY = 28f * resources.displayMetrics.density
        binding.chooserCard.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .start()

        val baseSide = (16 * resources.displayMetrics.density).toInt()
        val baseBottom = (24 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.chooserScrim) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(
                bars.left + baseSide,
                bars.top + baseSide,
                bars.right + baseSide,
                bars.bottom + baseBottom
            )
            insets
        }

        binding.chooserScrim.setOnClickListener {
            if (!launched) finishWithoutTransition()
        }
        binding.chooserCard.setOnClickListener {
            // Consume clicks inside the card so tapping non-button space doesn't dismiss.
        }

        val serviceReady = CaptureBackendManager.isAnyBackendReady(this)
        binding.chooserStatusWarn.visibility = if (serviceReady) View.GONE else View.VISIBLE

        val initialAuto = AppPrefs.isAuto(this)
        binding.chooserModeToggle.check(
            if (initialAuto) R.id.chooserModeAuto else R.id.chooserModeManual
        )
        binding.chooserModeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            AppPrefs.setAuto(this, checkedId == R.id.chooserModeAuto)
        }

        val initialDelayId = when (AppPrefs.getDelaySeconds(this)) {
            3 -> R.id.chooserDelay3
            5 -> R.id.chooserDelay5
            else -> R.id.chooserDelay0
        }
        binding.chooserDelayToggle.check(initialDelayId)
        binding.chooserDelayToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val sec = when (checkedId) {
                R.id.chooserDelay3 -> 3
                R.id.chooserDelay5 -> 5
                else -> 0
            }
            AppPrefs.setDelaySeconds(this, sec)
        }

        binding.btnChooserSettings.setOnClickListener {
            if (launched) return@setOnClickListener
            launched = true
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
            finishWithoutTransition()
        }

        binding.btnChooseScroll.setOnClickListener { launchAction(CaptureAction.SCROLL) }
        binding.btnChooseFull.setOnClickListener { launchAction(CaptureAction.FULL) }
        binding.btnChooseRegion.setOnClickListener { launchAction(CaptureAction.REGION) }
    }

    private fun launchAction(action: CaptureAction) {
        if (launched) return
        val appContext = applicationContext
        if (!CaptureBackendManager.isAnyBackendReady(appContext)) {
            launched = true
            Toast.makeText(this, R.string.status_off, Toast.LENGTH_LONG).show()
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
            finishWithoutTransition()
            return
        }

        val delaySec = AppPrefs.getDelaySeconds(this)
        launched = true
        binding.root.visibility = View.INVISIBLE
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        finishWithoutTransition()
        Handler(Looper.getMainLooper()).postDelayed({
            CaptureRunner.startDelayed(appContext, action, delaySec)
        }, CAPTURE_LAUNCH_DELAY_MS)
    }

    @Suppress("DEPRECATION")
    private fun finishWithoutTransition() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private const val CAPTURE_LAUNCH_DELAY_MS = 320L
    }
}
