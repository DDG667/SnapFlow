package dev.cplusdroid.screenshot

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.cplusdroid.screenshot.databinding.ActivityHistoryBinding

/**
 * Searchable, filterable screenshot history browser supporting quick re-edit,
 * multi-select share, and batch delete.
 */
class HistoryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHistoryBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private val items = ArrayList<RecentCapturesStore.RecentItem>()
    private val selectedUris = LinkedHashSet<Uri>()
    private var activePrefix: String? = null
    private var searchQuery = ""
    private var reloadGeneration = 0
    private val searchDebounceRunnable = Runnable { reload() }
    private lateinit var adapter: HistoryAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureEdgeToEdge()

        binding = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.historyRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.historyToolbar.setNavigationOnClickListener {
            if (selectedUris.isNotEmpty()) {
                selectedUris.clear()
                updateSelectionUi()
                adapter.notifyDataSetChanged()
            } else {
                finish()
            }
        }

        adapter = HistoryAdapter()
        binding.historyRecycler.layoutManager = GridLayoutManager(this, 2)
        binding.historyRecycler.adapter = adapter

        binding.historyFilterToggle.check(R.id.filterAll)
        binding.historyFilterToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            activePrefix = when (checkedId) {
                R.id.filterLong -> ImageSaver.PREFIX_LONG
                R.id.filterRegion -> ImageSaver.PREFIX_REGION
                R.id.filterFull -> ImageSaver.PREFIX_FULL
                R.id.filterStitch -> ImageSaver.PREFIX_STITCH
                else -> null
            }
            reload()
        }

        binding.historySearchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                mainHandler.removeCallbacks(searchDebounceRunnable)
                mainHandler.postDelayed(searchDebounceRunnable, SEARCH_DEBOUNCE_MS)
            }
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (selectedUris.isNotEmpty()) {
                    selectedUris.clear()
                    updateSelectionUi()
                    adapter.notifyDataSetChanged()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        binding.btnHistoryShare.setOnClickListener { shareSelected() }
        binding.btnHistoryDelete.setOnClickListener { confirmDeleteSelected() }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(searchDebounceRunnable)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        mainHandler.removeCallbacks(searchDebounceRunnable)
        val gen = ++reloadGeneration
        RecentCapturesStore.loadAllAsync(
            context = this,
            filterPrefix = activePrefix,
            query = searchQuery,
            limit = 120,
            loadThumbnails = false
        ) { loaded ->
            if (gen != reloadGeneration || isDestroyed || isFinishing) return@loadAllAsync
            items.clear()
            items.addAll(loaded)
            val validSet = loaded.map { it.uri }.toHashSet()
            selectedUris.retainAll(validSet)
            binding.historyEmptyText.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            updateSelectionUi()
            adapter.notifyDataSetChanged()
        }
    }

    companion object {
        private const val SEARCH_DEBOUNCE_MS = 180L
    }

    private fun updateSelectionUi() {
        val count = selectedUris.size
        binding.historySelectActions.visibility = if (count > 0) View.VISIBLE else View.GONE
        binding.historyToolbar.title = if (count > 0) {
            getString(R.string.history_selected_fmt, count)
        } else {
            getString(R.string.history_title)
        }
    }

    private fun shareSelected() {
        if (selectedUris.isEmpty()) return
        val list = ArrayList(selectedUris)
        val intent = if (list.size > 1) {
            Intent(Intent.ACTION_SEND_MULTIPLE)
                .setType("image/*")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, list)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            Intent(Intent.ACTION_SEND)
                .setType("image/*")
                .putExtra(Intent.EXTRA_STREAM, list.first())
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.preview_share)))
    }

    private fun confirmDeleteSelected() {
        if (selectedUris.isEmpty()) return
        val targets = selectedUris.toList()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.action_delete)
            .setMessage(getString(R.string.history_delete_confirm, targets.size))
            .setNegativeButton(R.string.region_cancel, null)
            .setPositiveButton(R.string.action_delete) { _, _ ->
                ImageSaver.runOnSaveThread {
                    var deleted = 0
                    for (uri in targets) {
                        try {
                            deleted += contentResolver.delete(uri, null, null)
                            ThumbnailCache.evict(uri)
                        } catch (_: Throwable) {
                        }
                    }
                    runOnUiThread {
                        selectedUris.clear()
                        Toast.makeText(
                            this,
                            getString(R.string.history_deleted_fmt, deleted),
                            Toast.LENGTH_SHORT
                        ).show()
                        reload()
                    }
                }
            }
            .show()
    }

    private inner class HistoryAdapter : RecyclerView.Adapter<HistoryVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HistoryVH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_history_card, parent, false)
            return HistoryVH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: HistoryVH, position: Int) {
            val item = items[position]
            val selected = selectedUris.contains(item.uri)
            ThumbnailCache.loadInto(this@HistoryActivity, item.uri, holder.thumb)
            holder.name.text = item.displayName
            holder.badge.visibility = if (selected) View.VISIBLE else View.GONE
            val strokeColor = if (selected) {
                MaterialColors.getColor(holder.card, com.google.android.material.R.attr.colorPrimary)
            } else {
                MaterialColors.getColor(holder.card, com.google.android.material.R.attr.colorOutlineVariant)
            }
            holder.card.strokeColor = strokeColor
            holder.card.strokeWidth = if (selected) {
                (2.5f * resources.displayMetrics.density).toInt()
            } else {
                1
            }

            holder.card.setOnClickListener {
                if (selectedUris.isNotEmpty()) {
                    if (!selectedUris.add(item.uri)) selectedUris.remove(item.uri)
                    updateSelectionUi()
                    notifyItemChanged(holder.bindingAdapterPosition)
                } else {
                    CaptureRunner.openUriInPreview(this@HistoryActivity, item.uri)
                }
            }
            holder.card.setOnLongClickListener {
                if (!selectedUris.add(item.uri)) selectedUris.remove(item.uri)
                updateSelectionUi()
                notifyItemChanged(holder.bindingAdapterPosition)
                true
            }
        }
    }

    private class HistoryVH(view: View) : RecyclerView.ViewHolder(view) {
        val card: MaterialCardView = view.findViewById(R.id.historyCard)
        val thumb: ImageView = view.findViewById(R.id.historyThumb)
        val name: TextView = view.findViewById(R.id.historyName)
        val badge: TextView = view.findViewById(R.id.historyCheckBadge)
    }
}
