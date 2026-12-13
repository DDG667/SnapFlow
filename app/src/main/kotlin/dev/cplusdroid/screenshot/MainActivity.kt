package dev.cplusdroid.screenshot

import android.Manifest
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.TileService
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import dev.cplusdroid.screenshot.databinding.ActivityMainBinding
import rikka.shizuku.Shizuku

/**
 * Material 3 Monet hub screen: quick capture actions (Scroll / Region / Full),
 * recent captures strip, scroll/bar/export settings, language switcher, and tiles.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private var suppressAssistListener = false
    private var suppressBackendListener = false
    private var suppressTileTapListener = false

    private val backendStatusListener: () -> Unit = {
        mainHandler.post {
            if (!isDestroyed) {
                updateStatus()
                requestTileRefresh()
            }
        }
    }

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
        TooltipCompat.setTooltipText(binding.toolbarHistoryBtn, getString(R.string.history_title))
        TooltipCompat.setTooltipText(binding.toolbarLanguageBtn, getString(R.string.language_title))
        CaptureBackendManager.addStatusListener(backendStatusListener)
        maybeRequestNotificationPermission()
    }

    override fun onDestroy() {
        CaptureBackendManager.removeStatusListener(backendStatusListener)
        super.onDestroy()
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
            onEnableActionClicked()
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

        binding.backendToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || suppressBackendListener) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.backendA11y -> AppPrefs.CaptureBackendMode.ACCESSIBILITY
                R.id.backendShizuku -> AppPrefs.CaptureBackendMode.SHIZUKU
                R.id.backendRoot -> AppPrefs.CaptureBackendMode.ROOT
                else -> AppPrefs.CaptureBackendMode.AUTO
            }
            AppPrefs.setBackendMode(this, mode)
            when (mode) {
                AppPrefs.CaptureBackendMode.SHIZUKU -> maybePrepareShizuku(interactive = true)
                AppPrefs.CaptureBackendMode.ROOT -> probeRootAsync(showToastOnFail = true)
                else -> Unit
            }
            updateStatus()
            requestTileRefresh()
        }

        binding.trimBarsRow.setOnClickListener { binding.trimBarsSwitch.toggle() }
        binding.autoFinishRow.setOnClickListener { binding.autoFinishSwitch.toggle() }
        binding.previewRow.setOnClickListener { binding.previewSwitch.toggle() }
        binding.assistRow.setOnClickListener { binding.assistSwitch.toggle() }
        binding.diagnosticsRow.setOnClickListener { binding.diagnosticsSwitch.toggle() }

        binding.statusChipA11y.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        binding.statusChipShizuku.setOnClickListener {
            maybePrepareShizuku(interactive = true)
        }
        binding.statusChipRoot.setOnClickListener {
            probeRootAsync(showToastOnFail = true)
        }
        binding.statusChipOverlay.setOnClickListener {
            when {
                ShizukuCaptureBackend.hasPermission() -> grantOverlayOrOpenSettings(ShizukuCaptureBackend)
                AppPrefs.isRootAuthorized(this) -> grantOverlayOrOpenSettings(RootCaptureBackend)
                else -> openOverlaySettings()
            }
        }

        binding.tileTapToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || suppressTileTapListener) return@addOnButtonCheckedListener
            val action = when (checkedId) {
                R.id.tileTapScroll -> AppPrefs.TileTapAction.SCROLL
                R.id.tileTapRegion -> AppPrefs.TileTapAction.REGION
                R.id.tileTapChooser -> AppPrefs.TileTapAction.CHOOSER
                else -> AppPrefs.TileTapAction.FULL
            }
            AppPrefs.setTileTapAction(this, action)
            requestTileRefresh()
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
        val status = CaptureBackendManager.describeStatus(this)
        if (status.isReady) return true
        val msg = when {
            status.selectedMode == AppPrefs.CaptureBackendMode.ACCESSIBILITY &&
                status.accessibilityServiceEnabled -> R.string.service_connecting
            status.selectedMode == AppPrefs.CaptureBackendMode.SHIZUKU &&
                !status.shizukuBinderAlive -> R.string.status_off_shizuku_not_running
            status.selectedMode == AppPrefs.CaptureBackendMode.SHIZUKU &&
                !status.shizukuPermissionGranted -> R.string.status_off_shizuku_perm
            status.selectedMode == AppPrefs.CaptureBackendMode.ROOT &&
                !status.rootAuthorized -> R.string.status_off_root
            (status.shizukuPermissionGranted || status.rootAuthorized) &&
                !status.overlayPermissionGranted -> R.string.status_off_overlay
            status.selectedMode == AppPrefs.CaptureBackendMode.AUTO &&
                status.accessibilityServiceEnabled -> R.string.service_connecting
            else -> R.string.status_off
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        return false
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

        suppressBackendListener = true
        val backendId = when (AppPrefs.getBackendMode(this)) {
            AppPrefs.CaptureBackendMode.ACCESSIBILITY -> R.id.backendA11y
            AppPrefs.CaptureBackendMode.SHIZUKU -> R.id.backendShizuku
            AppPrefs.CaptureBackendMode.ROOT -> R.id.backendRoot
            AppPrefs.CaptureBackendMode.AUTO -> R.id.backendAuto
        }
        binding.backendToggle.check(backendId)
        suppressBackendListener = false

        suppressTileTapListener = true
        val tileTapId = when (AppPrefs.getTileTapAction(this)) {
            AppPrefs.TileTapAction.SCROLL -> R.id.tileTapScroll
            AppPrefs.TileTapAction.REGION -> R.id.tileTapRegion
            AppPrefs.TileTapAction.CHOOSER -> R.id.tileTapChooser
            AppPrefs.TileTapAction.FULL -> R.id.tileTapFull
        }
        binding.tileTapToggle.check(tileTapId)
        suppressTileTapListener = false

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
        val editText = TextInputEditText(this).apply {
            setText(AppPrefs.getSaveSubdir(this@MainActivity))
            setSelection(text?.length ?: 0)
            hint = "Screenshots"
        }
        val til = TextInputLayout(
            this,
            null,
            com.google.android.material.R.attr.textInputOutlinedStyle
        ).apply {
            addView(editText)
        }
        val container = FrameLayout(this).apply {
            val hPad = (20 * density).toInt()
            val vPad = (8 * density).toInt()
            setPadding(hPad, vPad, hPad, 0)
            addView(til)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.save_dir_title)
            .setMessage(R.string.save_dir_dialog_msg)
            .setView(container)
            .setNeutralButton(R.string.save_dir_reset) { _, _ ->
                AppPrefs.setSaveSubdir(this, "Screenshots")
                updateSaveDirLabel()
            }
            .setNegativeButton(R.string.region_cancel, null)
            .setPositiveButton(R.string.color_picker_apply) { _, _ ->
                AppPrefs.setSaveSubdir(this, editText.text?.toString().orEmpty())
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
        val status = CaptureBackendManager.describeStatus(this)
        val active = status.activeBackend
        val ready = active != null
        val containerColor = MaterialColors.getColor(
            binding.statusCard,
            if (ready) com.google.android.material.R.attr.colorPrimaryContainer
            else com.google.android.material.R.attr.colorErrorContainer
        )
        val onContainerColor = MaterialColors.getColor(
            binding.statusCard,
            if (ready) com.google.android.material.R.attr.colorOnPrimaryContainer
            else com.google.android.material.R.attr.colorOnErrorContainer
        )

        binding.statusCard.setCardBackgroundColor(containerColor)
        binding.statusIconContainer.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ColorUtils.setAlphaComponent(onContainerColor, 34))
        }
        binding.statusIcon.setImageResource(
            if (ready) R.drawable.ic_status_ok else R.drawable.ic_status_warn
        )
        binding.statusIcon.imageTintList = ColorStateList.valueOf(onContainerColor)
        binding.statusTitle.setTextColor(onContainerColor)
        binding.statusDesc.setTextColor(onContainerColor)

        if (active != null) {
            when (active.kind) {
                BackendKind.ACCESSIBILITY -> {
                    binding.statusTitle.setText(R.string.status_on)
                    binding.statusDesc.setText(R.string.status_on_desc)
                }
                BackendKind.SHIZUKU -> {
                    val label = getString(R.string.backend_shizuku)
                    binding.statusTitle.text = getString(R.string.status_on_backend_fmt, label)
                    binding.statusDesc.text = getString(R.string.status_on_privileged_desc, label)
                }
                BackendKind.ROOT -> {
                    val label = getString(R.string.backend_root)
                    binding.statusTitle.text = getString(R.string.status_on_backend_fmt, label)
                    binding.statusDesc.text = getString(R.string.status_on_privileged_desc, label)
                }
            }
            binding.enableButton.setText(R.string.action_enable)
        } else {
            when {
                status.selectedMode == AppPrefs.CaptureBackendMode.SHIZUKU -> {
                    binding.statusTitle.setText(R.string.status_off_privileged_title)
                    when {
                        !status.shizukuBinderAlive -> {
                            binding.statusDesc.setText(R.string.status_off_shizuku_not_running)
                            binding.enableButton.setText(R.string.action_authorize)
                        }
                        !status.shizukuPermissionGranted -> {
                            binding.statusDesc.setText(R.string.status_off_shizuku_perm)
                            binding.enableButton.setText(R.string.action_authorize)
                        }
                        else -> {
                            binding.statusDesc.setText(R.string.status_off_overlay)
                            binding.enableButton.setText(R.string.action_grant_overlay)
                        }
                    }
                }
                status.selectedMode == AppPrefs.CaptureBackendMode.ROOT -> {
                    binding.statusTitle.setText(R.string.status_off_privileged_title)
                    if (!status.rootAuthorized) {
                        binding.statusDesc.setText(R.string.status_off_root)
                        binding.enableButton.setText(R.string.action_authorize)
                    } else {
                        binding.statusDesc.setText(R.string.status_off_overlay)
                        binding.enableButton.setText(R.string.action_grant_overlay)
                    }
                }
                (status.shizukuPermissionGranted || status.rootAuthorized) &&
                    !status.overlayPermissionGranted -> {
                    binding.statusTitle.setText(R.string.status_off_privileged_title)
                    binding.statusDesc.setText(R.string.status_off_overlay)
                    binding.enableButton.setText(R.string.action_grant_overlay)
                }
                else -> {
                    binding.statusTitle.setText(R.string.status_off)
                    binding.statusDesc.setText(R.string.status_off_desc)
                    binding.enableButton.setText(R.string.action_enable)
                }
            }
        }

        val onText = getString(R.string.backend_state_on)
        val offText = getString(R.string.backend_state_off)
        val noPermText = getString(R.string.backend_state_no_perm)
        applyStatusChip(
            chip = binding.statusChipA11y,
            labelRes = R.string.backend_chip_a11y,
            state = if (status.accessibilityConnected) ChipState.READY else ChipState.OFF,
            stateLabel = if (status.accessibilityConnected) onText else offText
        )
        val shizukuChipState = when {
            status.shizukuPermissionGranted -> ChipState.READY
            status.shizukuBinderAlive -> ChipState.PENDING
            else -> ChipState.OFF
        }
        val shizukuStateLabel = when (shizukuChipState) {
            ChipState.READY -> onText
            ChipState.PENDING -> noPermText
            ChipState.OFF -> offText
        }
        applyStatusChip(
            chip = binding.statusChipShizuku,
            labelRes = R.string.backend_chip_shizuku,
            state = shizukuChipState,
            stateLabel = shizukuStateLabel
        )
        applyStatusChip(
            chip = binding.statusChipRoot,
            labelRes = R.string.backend_chip_root,
            state = if (status.rootAuthorized) ChipState.READY else ChipState.OFF,
            stateLabel = if (status.rootAuthorized) onText else offText
        )
        applyStatusChip(
            chip = binding.statusChipOverlay,
            labelRes = R.string.backend_chip_overlay,
            state = if (status.overlayPermissionGranted) ChipState.READY else ChipState.OFF,
            stateLabel = if (status.overlayPermissionGranted) onText else offText
        )
    }

    private enum class ChipState { READY, PENDING, OFF }

    private fun applyStatusChip(
        chip: TextView,
        labelRes: Int,
        state: ChipState,
        stateLabel: String
    ) {
        val (bgAttr, fgAttr, prefix) = when (state) {
            ChipState.READY -> Triple(
                com.google.android.material.R.attr.colorPrimaryContainer,
                com.google.android.material.R.attr.colorOnPrimaryContainer,
                "● "
            )
            ChipState.PENDING -> Triple(
                com.google.android.material.R.attr.colorTertiaryContainer,
                com.google.android.material.R.attr.colorOnTertiaryContainer,
                "◐ "
            )
            ChipState.OFF -> Triple(
                com.google.android.material.R.attr.colorSurfaceContainerHighest,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                "○ "
            )
        }
        val bg = MaterialColors.getColor(chip, bgAttr)
        val fg = MaterialColors.getColor(chip, fgAttr)
        val label = getString(labelRes)
        chip.backgroundTintList = ColorStateList.valueOf(bg)
        chip.setTextColor(fg)
        chip.text = "$prefix$label"
        chip.contentDescription = "$label: $stateLabel"
    }

    private fun onEnableActionClicked() {
        val status = CaptureBackendManager.describeStatus(this)
        when (status.selectedMode) {
            AppPrefs.CaptureBackendMode.SHIZUKU -> maybePrepareShizuku(interactive = true)
            AppPrefs.CaptureBackendMode.ROOT -> {
                if (!status.rootAuthorized) {
                    probeRootAsync(showToastOnFail = true)
                } else if (!status.overlayPermissionGranted) {
                    grantOverlayOrOpenSettings(RootCaptureBackend)
                } else {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
            AppPrefs.CaptureBackendMode.AUTO -> {
                if (status.shizukuPermissionGranted && !status.overlayPermissionGranted) {
                    grantOverlayOrOpenSettings(ShizukuCaptureBackend)
                } else if (status.rootAuthorized && !status.overlayPermissionGranted) {
                    grantOverlayOrOpenSettings(RootCaptureBackend)
                } else if (!status.accessibilityServiceEnabled &&
                    status.shizukuBinderAlive &&
                    !status.shizukuPermissionGranted
                ) {
                    maybePrepareShizuku(interactive = true)
                } else {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
            AppPrefs.CaptureBackendMode.ACCESSIBILITY -> {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
    }

    private fun maybePrepareShizuku(interactive: Boolean) {
        if (!ShizukuCaptureBackend.isBinderAlive()) {
            if (interactive) {
                Toast.makeText(this, R.string.shizuku_not_running, Toast.LENGTH_SHORT).show()
                val launch = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
                if (launch != null) {
                    try {
                        startActivity(launch)
                    } catch (_: Throwable) {
                    }
                }
            }
            return
        }
        if (!ShizukuCaptureBackend.hasPermission()) {
            if (interactive && ShizukuCaptureBackend.canRequestPermission()) {
                try {
                    Shizuku.requestPermission(CaptureBackendManager.SHIZUKU_PERMISSION_REQUEST_CODE)
                } catch (_: Throwable) {
                }
            }
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            grantOverlayOrOpenSettings(ShizukuCaptureBackend)
        }
    }

    private fun probeRootAsync(showToastOnFail: Boolean) {
        val app = applicationContext
        CaptureBackendManager.ioExecutor.execute {
            val granted = RootCaptureBackend.probeAndAuthorize(app)
            mainHandler.post {
                if (isDestroyed) return@post
                if (granted) {
                    Toast.makeText(this, R.string.root_grant_success, Toast.LENGTH_SHORT).show()
                } else if (showToastOnFail) {
                    Toast.makeText(this, R.string.root_grant_failed, Toast.LENGTH_SHORT).show()
                }
                updateStatus()
                requestTileRefresh()
            }
        }
    }

    private fun grantOverlayOrOpenSettings(backend: CaptureBackend) {
        val app = applicationContext
        CaptureBackendManager.ioExecutor.execute {
            val ok = backend.ensureOverlayPermission(app)
            mainHandler.post {
                if (isDestroyed) return@post
                if (ok) {
                    CaptureBackendManager.notifyStatusChanged()
                    updateStatus()
                    requestTileRefresh()
                } else {
                    openOverlaySettings()
                }
            }
        }
    }

    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Throwable) {
            Toast.makeText(this, R.string.status_off_overlay, Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestTileRefresh() {
        try {
            TileService.requestListeningState(
                this,
                ComponentName(this, LongScreenshotTileService::class.java)
            )
            TileService.requestListeningState(
                this,
                ComponentName(this, RegionScreenshotTileService::class.java)
            )
        } catch (_: Throwable) {
        }
    }

    private fun updateModeDescription(auto: Boolean) {
        binding.modeDescription.setText(
            if (auto) R.string.mode_auto_desc else R.string.mode_manual_desc
        )
    }

    companion object {
        const val ACTION_SHORTCUT_SCROLL = "dev.cplusdroid.screenshot.ACTION_SCROLL"
        const val ACTION_SHORTCUT_REGION = "dev.cplusdroid.screenshot.ACTION_REGION"
        const val ACTION_SHORTCUT_FULL = "dev.cplusdroid.screenshot.ACTION_FULL"
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    }
}
