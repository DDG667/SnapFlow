package dev.cplusdroid.screenshot

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.cplusdroid.screenshot.databinding.ActivityMainBinding

/**
 * Material 3 Monet hub screen: quick capture actions (Scroll / Region / Full),
 * recent captures strip, scroll/bar/export settings, language switcher, and tiles.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private var suppressAssistListener = false

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional notification permission */ }

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        suppressAssistListener = true
        binding.assistSwitch.isChecked = granted
        suppressAssistListener = false
        AppPrefs.setScreenshotAssistEnabled(this, granted)
        ScrollCaptureService.instance?.refreshScreenshotObserver()
        if (!granted) {
            Toast.makeText(this, R.string.assist_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureEdgeToEdge()

        if (handleShortcutIntent(intent)) return

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.mainRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, 0)
            binding.mainScrollContent.setPadding(
                binding.mainScrollContent.paddingLeft,
                binding.mainScrollContent.paddingTop,
                binding.mainScrollContent.paddingRight,
                bars.bottom + (28 * resources.displayMetrics.density).toInt()
            )
            insets
        }

        setupQuickActions()
        setupSettingsControls()
        maybeRequestNotificationPermission()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShortcutIntent(intent)
    }

    private fun handleShortcutIntent(intent: Intent?): Boolean {
        val action = when (intent?.action) {
            ACTION_SHORTCUT_SCROLL -> CaptureAction.SCROLL
            ACTION_SHORTCUT_REGION -> CaptureAction.REGION
            ACTION_SHORTCUT_FULL -> CaptureAction.FULL
            else -> return false
        }
        intent.action = null
        if (!checkServiceReady()) return false
        val appContext = applicationContext
        finish()
        mainHandler.postDelayed({ CaptureRunner.start(appContext, action) }, 380L)
        return true
    }

    private fun setupQuickActions() {
        binding.enableButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnQuickScroll.setOnClickListener {
            if (checkServiceReady()) {
                CaptureRunner.start(this, CaptureAction.SCROLL)
            }
        }
        binding.btnQuickRegion.setOnClickListener {
            triggerBackgroundCapture(CaptureAction.REGION)
        }
        binding.btnQuickFull.setOnClickListener {
            triggerBackgroundCapture(CaptureAction.FULL)
        }
        binding.btnQuickDelay.setOnClickListener {
            triggerBackgroundCapture(CaptureAction.FULL, delaySeconds = 3)
        }
        binding.btnQuickStitch.setOnClickListener {
            startActivity(Intent(this, PhotoStitchActivity::class.java))
        }
        binding.toolbarHistoryBtn.setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }
        binding.btnOpenHistory.setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }
        binding.toolbarLanguageBtn.setOnClickListener { showLanguageDialog() }
        binding.languageRow.setOnClickListener { showLanguageDialog() }
        binding.languageChangeBtn.setOnClickListener { showLanguageDialog() }
        binding.saveDirRow.setOnClickListener { showSaveDirDialog() }
        binding.saveDirChangeBtn.setOnClickListener { showSaveDirDialog() }

        binding.openTestPageBtn.setOnClickListener {
            startActivity(Intent(this, ScrollTestActivity::class.java))
        }

        binding.shareReportBtn.setOnClickListener {
            val uri = StitchDiagnostics.getReportShareUri(this) ?: return@setOnClickListener
            val share = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(share, getString(R.string.share_diagnostics)))
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            binding.tilesRow.visibility = View.VISIBLE
            binding.addTileButton.setOnClickListener {
                requestAddTile(LongScreenshotTileService::class.java, R.string.tile_label, R.drawable.ic_full_shot)
            }
            binding.addRegionTileButton.setOnClickListener {
                requestAddTile(
                    RegionScreenshotTileService::class.java,
                    R.string.tile_region_label,
                    R.drawable.ic_region_shot
                )
            }
        } else {
            binding.tilesRow.visibility = View.GONE
        }
    }

    private fun setupSettingsControls() {
        binding.modeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val auto = checkedId == R.id.modeAuto
            AppPrefs.setAuto(this, auto)
            updateModeDescription(auto)
        }

        binding.speedToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val speed = when (checkedId) {
                R.id.speedSlow -> AppPrefs.ScrollSpeed.SLOW
                R.id.speedFast -> AppPrefs.ScrollSpeed.FAST
                else -> AppPrefs.ScrollSpeed.BALANCED
            }
            AppPrefs.setScrollSpeed(this, speed)
        }

        binding.trimBarsSwitch.setOnCheckedChangeListener { _, isChecked ->
            AppPrefs.setTrimSystemBars(this, isChecked)
        }

        binding.autoFinishSwitch.setOnCheckedChangeListener { _, isChecked ->
            AppPrefs.setAutoFinishOnBottom(this, isChecked)
        }

        binding.previewSwitch.setOnCheckedChangeListener { _, isChecked ->
            AppPrefs.setDirectSave(this, !isChecked)
        }

        binding.assistSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressAssistListener) return@setOnCheckedChangeListener
            if (isChecked && !ScreenshotObserver.hasMediaPermission(this)) {
                mediaPermissionLauncher.launch(ScreenshotObserver.requiredPermission())
            } else {
                AppPrefs.setScreenshotAssistEnabled(this, isChecked)
                ScrollCaptureService.instance?.refreshScreenshotObserver()
            }
        }

        binding.formatToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val format = when (checkedId) {
                R.id.formatWebp -> AppPrefs.ExportFormat.WEBP
                R.id.formatJpeg -> AppPrefs.ExportFormat.JPEG
                else -> AppPrefs.ExportFormat.PNG
            }
            AppPrefs.setExportFormat(this, format)
            updateQualityVisibility(format)
        }

        binding.qualitySlider.addOnChangeListener { _, value, fromUser ->
            val q = value.toInt()
            if (fromUser) AppPrefs.setExportQuality(this, q)
            binding.qualityLabel.text = getString(R.string.export_quality_fmt, q)
        }

        binding.diagnosticsSwitch.setOnCheckedChangeListener { _, isChecked ->
            AppPrefs.setDiagnosticsEnabled(this, isChecked)
            updateDiagnosticsButton()
        }
    }

    private fun triggerBackgroundCapture(action: CaptureAction, delaySeconds: Int = 0) {
        if (!checkServiceReady()) return
        val appContext = applicationContext
        moveTaskToBack(true)
        mainHandler.postDelayed({
            CaptureRunner.startDelayed(appContext, action, delaySeconds)
        }, 450L)
    }

    private fun checkServiceReady(): Boolean {
        if (!isAccessibilityServiceEnabled()) {
            Toast.makeText(this, R.string.status_off, Toast.LENGTH_SHORT).show()
            return false
        }
        if (ScrollCaptureService.instance == null) {
            Toast.makeText(this, R.string.service_connecting, Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    override fun onResume() {
        super.onResume()
        val auto = AppPrefs.isAuto(this)
        binding.modeToggle.check(if (auto) R.id.modeAuto else R.id.modeManual)
        updateModeDescription(auto)

        val speedId = when (AppPrefs.getScrollSpeed(this)) {
            AppPrefs.ScrollSpeed.SLOW -> R.id.speedSlow
            AppPrefs.ScrollSpeed.BALANCED -> R.id.speedBalanced
            AppPrefs.ScrollSpeed.FAST -> R.id.speedFast
        }
        binding.speedToggle.check(speedId)

        binding.trimBarsSwitch.isChecked = AppPrefs.isTrimSystemBars(this)
        binding.autoFinishSwitch.isChecked = AppPrefs.isAutoFinishOnBottom(this)
        binding.previewSwitch.isChecked = !AppPrefs.isDirectSave(this)

        suppressAssistListener = true
        binding.assistSwitch.isChecked =
            AppPrefs.isScreenshotAssistEnabled(this) && ScreenshotObserver.hasMediaPermission(this)
        suppressAssistListener = false

        val format = AppPrefs.getExportFormat(this)
        val formatId = when (format) {
            AppPrefs.ExportFormat.PNG -> R.id.formatPng
            AppPrefs.ExportFormat.WEBP -> R.id.formatWebp
            AppPrefs.ExportFormat.JPEG -> R.id.formatJpeg
        }
        binding.formatToggle.check(formatId)
        val q = AppPrefs.getExportQuality(this)
        binding.qualitySlider.value = q.toFloat()
        binding.qualityLabel.text = getString(R.string.export_quality_fmt, q)
        updateQualityVisibility(format)

        binding.diagnosticsSwitch.isChecked = AppPrefs.isDiagnosticsEnabled(this)
        updateDiagnosticsButton()
        updateSaveDirLabel()
        updateLanguageLabel()
        updateStatus()
        loadRecentCaptures()
    }

    private fun updateSaveDirLabel() {
        binding.saveDirValue.text = ImageSaver.relativeSavePath(this)
    }

    private fun showSaveDirDialog() {
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val input = android.widget.EditText(this).apply {
            setText(AppPrefs.getSaveSubdir(this@MainActivity))
            hint = "Screenshots"
            setPadding(pad, (12 * density).toInt(), pad, (12 * density).toInt())
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.save_dir_title)
            .setMessage(R.string.save_dir_dialog_msg)
            .setView(input)
            .setNeutralButton(R.string.save_dir_reset) { _, _ ->
                AppPrefs.setSaveSubdir(this, "Screenshots")
                updateSaveDirLabel()
            }
            .setNegativeButton(R.string.region_cancel, null)
            .setPositiveButton(R.string.color_picker_apply) { _, _ ->
                AppPrefs.setSaveSubdir(this, input.text.toString())
                updateSaveDirLabel()
            }
            .show()
    }

    private fun updateQualityVisibility(format: AppPrefs.ExportFormat) {
        binding.qualityRow.visibility =
            if (format == AppPrefs.ExportFormat.PNG) View.GONE else View.VISIBLE
    }

    private fun updateDiagnosticsButton() {
        val visible = AppPrefs.isDiagnosticsEnabled(this) && StitchDiagnostics.hasReport(this)
        binding.shareReportBtn.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun updateLanguageLabel() {
        val tag = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        val label = when {
            tag.startsWith("zh") -> getString(R.string.language_zh)
            tag.startsWith("en") -> getString(R.string.language_en)
            else -> getString(R.string.language_system)
        }
        binding.languageValue.text = label
    }

    private fun showLanguageDialog() {
        val tags = arrayOf("", "en", "zh")
        val labels = arrayOf(
            getString(R.string.language_system),
            getString(R.string.language_en),
            getString(R.string.language_zh)
        )
        val currentTag = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        val checked = when {
            currentTag.startsWith("en") -> 1
            currentTag.startsWith("zh") -> 2
            else -> 0
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.language_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tags[which]))
            }
            .setNegativeButton(R.string.region_cancel, null)
            .show()
    }

    private fun loadRecentCaptures() {
        RecentCapturesStore.loadRecentAsync(this) { items ->
            if (isDestroyed) return@loadRecentAsync
            binding.recentContainer.removeAllViews()
            if (items.isEmpty()) {
                binding.recentSection.visibility = View.GONE
                return@loadRecentAsync
            }
            binding.recentSection.visibility = View.VISIBLE
            val density = resources.displayMetrics.density
            val cardW = (72 * density).toInt()
            val cardH = (96 * density).toInt()
            val gap = (10 * density).toInt()
            val radius = 14f * density

            for (item in items) {
                val card = MaterialCardView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(cardW, cardH).apply {
                        marginEnd = gap
                    }
                    this.radius = radius
                    cardElevation = 0f
                    strokeWidth = (1 * density).toInt()
                    strokeColor = MaterialColors.getColor(
                        this,
                        com.google.android.material.R.attr.colorOutlineVariant,
                        0x33888888
                    )
                    setOnClickListener {
                        CaptureRunner.openUriInPreview(this@MainActivity, item.uri)
                    }
                }
                val img = ImageView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.MATCH_PARENT
                    )
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    item.thumbnail?.let { setImageBitmap(it) }
                    contentDescription = item.displayName
                }
                card.addView(img)
                binding.recentContainer.addView(card)
            }
        }
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun requestAddTile(serviceClass: Class<*>, labelRes: Int, iconRes: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val sbm = getSystemService(StatusBarManager::class.java) ?: return
        sbm.requestAddTileService(
            ComponentName(this, serviceClass),
            getString(labelRes),
            Icon.createWithResource(this, iconRes),
            mainExecutor
        ) { result ->
            val msg = when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> R.string.tile_added
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> R.string.tile_already_added
                else -> 0
            }
            if (msg != 0) {
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun updateStatus() {
        val enabled = isAccessibilityServiceEnabled()
        val containerColor = MaterialColors.getColor(
            binding.statusCard,
            if (enabled) com.google.android.material.R.attr.colorPrimaryContainer
            else com.google.android.material.R.attr.colorErrorContainer
        )
        val onContainerColor = MaterialColors.getColor(
            binding.statusCard,
            if (enabled) com.google.android.material.R.attr.colorOnPrimaryContainer
            else com.google.android.material.R.attr.colorOnErrorContainer
        )

        binding.statusCard.setCardBackgroundColor(containerColor)
        binding.statusIcon.setImageResource(
            if (enabled) R.drawable.ic_status_ok else R.drawable.ic_status_warn
        )
        binding.statusIcon.imageTintList = ColorStateList.valueOf(onContainerColor)
        binding.statusTitle.setText(if (enabled) R.string.status_on else R.string.status_off)
        binding.statusTitle.setTextColor(onContainerColor)
        binding.statusDesc.setText(if (enabled) R.string.status_on_desc else R.string.status_off_desc)
        binding.statusDesc.setTextColor(onContainerColor)
    }

    private fun updateModeDescription(auto: Boolean) {
        binding.modeDescription.setText(
            if (auto) R.string.mode_auto_desc else R.string.mode_manual_desc
        )
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val manager = getSystemService(AccessibilityManager::class.java) ?: return false
        val component = ComponentName(this, ScrollCaptureService::class.java)
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { info ->
                val serviceInfo = info.resolveInfo.serviceInfo
                serviceInfo.packageName == component.packageName &&
                    serviceInfo.name == component.className
            }
    }

    companion object {
        const val ACTION_SHORTCUT_SCROLL = "dev.cplusdroid.screenshot.ACTION_SCROLL"
        const val ACTION_SHORTCUT_REGION = "dev.cplusdroid.screenshot.ACTION_REGION"
        const val ACTION_SHORTCUT_FULL = "dev.cplusdroid.screenshot.ACTION_FULL"
    }
}
