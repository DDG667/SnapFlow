package dev.cplusdroid.screenshot

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.cplusdroid.screenshot.databinding.ActivityScrollTestBinding

/** Dedicated Material 3 Monet scroll-stitch sandbox feed. */
class ScrollTestActivity : AppCompatActivity() {

    private lateinit var binding: ActivityScrollTestBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureEdgeToEdge()

        binding = ActivityScrollTestBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.testRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, 0)
            binding.testScrollContent.setPadding(
                binding.testScrollContent.paddingLeft,
                binding.testScrollContent.paddingTop,
                binding.testScrollContent.paddingRight,
                bars.bottom + (28 * resources.displayMetrics.density).toInt()
            )
            insets
        }

        binding.testToolbar.setNavigationOnClickListener { finish() }
        binding.testStartBtn.setOnClickListener {
            if (!CaptureBackendManager.isAnyBackendReady(this)) {
                Toast.makeText(this, R.string.status_off, Toast.LENGTH_SHORT).show()
            } else {
                CaptureRunner.start(this, CaptureAction.SCROLL)
            }
        }
    }
}
