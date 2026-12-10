package com.medhurb.app.pages

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.medhurb.app.R
import com.medhurb.app.pdf.MedVixPdfEngine
import com.medhurb.app.pdf.MedVixPdfStorage
import com.medhurb.app.pdf.MedVixPdfTemplates
import com.medhurb.app.pdf.PdfEngineListener
import com.medhurb.app.pdf.PdfGenerationCallback
import com.medhurb.app.pdf.SavedPdfDocument
import com.medhurb.app.pdf.model.AnswerSheetRequest
import com.medhurb.app.pdf.model.PdfCategory
import java.util.concurrent.Executors

/**
 * Native PDF Manager screen under `com.medhurb.app.pages`.
 * Displays all exported PDFs from `Documents/MedVix`, supports category filtering and live search,
 * tracks active background exports, opens documents in [com.medhurb.app.pdf.MedVixPdfActivity],
 * and provides a quick Blank Answer Sheet generator.
 */
class PdfManagerActivity : AppCompatActivity(), PdfEngineListener {

    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var allDocuments: List<SavedPdfDocument> = emptyList()
    private var selectedCategory: PdfCategory? = null // null = All
    private var searchQuery: String = ""

    private lateinit var liveBannerContainer: LinearLayout
    private lateinit var liveBannerText: TextView
    private lateinit var searchInput: EditText
    private lateinit var clearSearchBtn: TextView
    private lateinit var chipRow: LinearLayout
    private lateinit var recyclerView: RecyclerView
    private lateinit var emptyStateContainer: LinearLayout
    private lateinit var emptyStateTitle: TextView
    private lateinit var emptyStateSubtitle: TextView
    private lateinit var countBadge: TextView

    private val adapter = PdfDocumentAdapter(
        onOpen = { doc -> openPdfDocument(doc) },
        onShare = { doc -> sharePdfDocument(doc) },
        onDelete = { doc -> confirmDeleteDocument(doc) }
    )

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* Handled silently */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildRootView())
        requestNotificationPermissionIfNeeded()
        reloadDocuments()
    }

    override fun onStart() {
        super.onStart()
        MedVixPdfEngine.addListener(this)
    }

    override fun onResume() {
        super.onResume()
        reloadDocuments()
    }

    override fun onStop() {
        MedVixPdfEngine.removeListener(this)
        super.onStop()
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    // ========================================================================
    // PdfEngineListener (Live Export Progress & Auto-Refresh)
    // ========================================================================

    override fun onExportStateChanged(activeJobsCount: Int, currentDocumentTitle: String?) {
        if (activeJobsCount > 0) {
            liveBannerContainer.visibility = View.VISIBLE
            val label = currentDocumentTitle ?: "MedVix Document"
            liveBannerText.text = if (activeJobsCount == 1) {
                "Creating PDF: $label..."
            } else {
                "Creating PDF: $label (+${activeJobsCount - 1} queued)..."
            }
        } else {
            liveBannerContainer.visibility = View.GONE
        }
    }

    override fun onDocumentSaved(document: SavedPdfDocument) {
        Toast.makeText(this, "Saved: ${document.displayTitle}", Toast.LENGTH_SHORT).show()
        reloadDocuments()
    }

    override fun onExportError(documentTitle: String, error: String) {
        Toast.makeText(this, "Export failed ($documentTitle): $error", Toast.LENGTH_LONG).show()
    }

    // ========================================================================
    // Data Loading & Filtering
    // ========================================================================

    private fun reloadDocuments() {
        ioExecutor.execute {
            val docs = MedVixPdfStorage.listSavedPdfs(applicationContext, category = null)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                allDocuments = docs
                applyFilters()
            }
        }
    }

    private fun applyFilters() {
        val q = searchQuery.trim().lowercase()
        val filtered = allDocuments.filter { doc ->
            val matchesCategory = selectedCategory == null || doc.category == selectedCategory
            val matchesQuery = q.isEmpty() ||
                doc.displayTitle.lowercase().contains(q) ||
                doc.fileName.lowercase().contains(q) ||
                doc.category.label.lowercase().contains(q)
            matchesCategory && matchesQuery
        }

        countBadge.text = "${filtered.size} ${if (filtered.size == 1) "file" else "files"}"
        adapter.submitList(filtered)

        if (filtered.isEmpty()) {
            recyclerView.visibility = View.GONE
            emptyStateContainer.visibility = View.VISIBLE
            if (allDocuments.isEmpty()) {
                emptyStateTitle.text = "No exported PDFs yet"
                emptyStateSubtitle.text =
                    "Exam papers, marking schemes, study notes, and answer sheets you export will appear here."
            } else {
                emptyStateTitle.text = "No matching documents"
                emptyStateSubtitle.text = "Try clearing your search or switching category filters."
            }
        } else {
            emptyStateContainer.visibility = View.GONE
            recyclerView.visibility = View.VISIBLE
        }
    }

    // ========================================================================
    // Document Actions
    // ========================================================================

    private fun openPdfDocument(document: SavedPdfDocument) {
        try {
            startActivity(MedVixPdfStorage.createViewerIntent(this, document))
        } catch (e: Exception) {
            Toast.makeText(this, "Unable to open PDF viewer: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun sharePdfDocument(document: SavedPdfDocument) {
        try {
            startActivity(MedVixPdfStorage.createShareIntent(this, document))
        } catch (e: Exception) {
            Toast.makeText(this, "Unable to share PDF: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDeleteDocument(document: SavedPdfDocument) {
        AlertDialog.Builder(this)
            .setTitle("Delete PDF?")
            .setMessage("Remove \"${document.displayTitle}\" from Documents/MedVix?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                ioExecutor.execute {
                    val deleted = MedVixPdfStorage.deletePdf(applicationContext, document)
                    runOnUiThread {
                        if (deleted) {
                            Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show()
                            reloadDocuments()
                        } else {
                            Toast.makeText(this, "Could not delete file", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .show()
    }

    // ========================================================================
    // Quick Blank Answer Sheet Generator Dialog
    // ========================================================================

    private fun showAnswerSheetDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }

        val codeLabel = TextView(this).apply {
            text = "Exam Code"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(COLOR_INK)
        }
        val codeInput = EditText(this).apply {
            setText(MedVixPdfTemplates.generateExamCode())
            hint = "e.g. 1344484"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedStrokeBg(Color.WHITE, COLOR_LINE, 8)
        }

        val countLabel = TextView(this).apply {
            text = "Number of Questions (1 – 300)"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(COLOR_INK)
            setPadding(0, dp(12), 0, dp(4))
        }
        val countInput = EditText(this).apply {
            setText("60")
            hint = "60"
            inputType = InputType.TYPE_CLASS_NUMBER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedStrokeBg(Color.WHITE, COLOR_LINE, 8)
        }

        // Quick preset buttons (30, 50, 60, 100)
        val presetsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(4))
        }
        listOf(30, 50, 60, 100).forEach { preset ->
            val btn = TextView(this).apply {
                text = "$preset Qs"
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(COLOR_BLUE_DARK)
                background = roundedStrokeBg(COLOR_BLUE_PALE, COLOR_BLUE_BORDER, 6)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                layoutParams = lp
                setOnClickListener { countInput.setText(preset.toString()) }
            }
            presetsRow.addView(btn)
        }

        val instLabel = TextView(this).apply {
            text = "Institution / Class (Optional)"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(COLOR_INK)
            setPadding(0, dp(10), 0, dp(4))
        }
        val instInput = EditText(this).apply {
            hint = "e.g. Egerton University · Clinical Medicine"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedStrokeBg(Color.WHITE, COLOR_LINE, 8)
        }

        container.addView(codeLabel)
        container.addView(codeInput)
        container.addView(countLabel)
        container.addView(countInput)
        container.addView(presetsRow)
        container.addView(instLabel)
        container.addView(instInput)

        AlertDialog.Builder(this)
            .setTitle("Create Blank MCQ Answer Sheet")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Create PDF") { _, _ ->
                val code = codeInput.text.toString().trim().ifEmpty { MedVixPdfTemplates.generateExamCode() }
                val count = (countInput.text.toString().trim().toIntOrNull() ?: 60).coerceIn(1, 300)
                val institution = instInput.text.toString().trim()

                val request = AnswerSheetRequest(
                    examCode = code,
                    questionCount = count,
                    options = listOf("A", "B", "C", "D", "E"),
                    institution = institution,
                    autoFillDate = false
                )

                MedVixPdfEngine.generateAnswerSheet(
                    context = this,
                    request = request,
                    callback = PdfGenerationCallback { saved ->
                        openPdfDocument(saved)
                    }
                )
            }
            .show()
    }

    // ========================================================================
    // Programmatic MedVix UI Construction
    // ========================================================================

    private fun buildRootView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_CANVAS)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 1. Top Header Bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            elevation = dp(2).toFloat()
        }

        val backBtn = TextView(this).apply {
            text = "←"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(COLOR_INK)
            setPadding(dp(6), dp(4), dp(12), dp(4))
            setOnClickListener { finish() }
        }

        val logoView = ImageView(this).apply {
            setImageResource(R.drawable.logo512_512)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                marginEnd = dp(10)
            }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleText = TextView(this).apply {
            text = "My PDFs"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(COLOR_INK)
        }
        countBadge = TextView(this).apply {
            text = "0 files"
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(COLOR_MUTED)
            background = roundedFillBg(COLOR_CANVAS, 12)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
            layoutParams = lp
        }
        titleRow.addView(titleText)
        titleRow.addView(countBadge)

        val subtitleText = TextView(this).apply {
            text = "Documents / MedVix"
            textSize = 11f
            setTextColor(COLOR_MUTED)
        }
        titleCol.addView(titleRow)
        titleCol.addView(subtitleText)

        val newSheetBtn = TextView(this).apply {
            text = "+ Answer Sheet"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedFillBg(COLOR_BLUE, 8)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { showAnswerSheetDialog() }
        }

        header.addView(backBtn)
        header.addView(logoView)
        header.addView(titleCol)
        header.addView(newSheetBtn)
        root.addView(header)

        // Divider
        root.addView(View(this).apply {
            setBackgroundColor(COLOR_LINE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        })

        // 2. Live Background Export Banner
        liveBannerContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(COLOR_BLUE_PALE)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            visibility = View.GONE
        }
        val spinner = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) }
        }
        liveBannerText = TextView(this).apply {
            text = "Creating PDF..."
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(COLOR_BLUE_DARK)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        liveBannerContainer.addView(spinner)
        liveBannerContainer.addView(liveBannerText)
        root.addView(liveBannerContainer)

        // 3. Search Bar
        val searchWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedStrokeBg(Color.WHITE, COLOR_LINE, 10)
            setPadding(dp(12), dp(4), dp(10), dp(4))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(14), dp(12), dp(14), dp(8))
            }
            layoutParams = lp
        }

        searchInput = EditText(this).apply {
            hint = "Search exams, notes, schemes, exam codes..."
            textSize = 13f
            setTextColor(COLOR_INK)
            setHintTextColor(COLOR_MUTED)
            background = null
            maxLines = 1
            isSingleLine = true
            setPadding(dp(4), dp(8), dp(4), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString().orEmpty()
                    clearSearchBtn.visibility = if (searchQuery.isNotEmpty()) View.VISIBLE else View.GONE
                    applyFilters()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }

        clearSearchBtn = TextView(this).apply {
            text = "✕"
            textSize = 14f
            setTextColor(COLOR_MUTED)
            setPadding(dp(8), dp(4), dp(6), dp(4))
            visibility = View.GONE
            setOnClickListener { searchInput.setText("") }
        }

        searchWrapper.addView(searchInput)
        searchWrapper.addView(clearSearchBtn)
        root.addView(searchWrapper)

        // 4. Category Filter Chips
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(14), dp(2), dp(14), dp(10))
        }
        chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        chipScroll.addView(chipRow)
        rebuildCategoryChips()
        root.addView(chipScroll)

        // 5. Content Frame (RecyclerView + Empty State)
        val contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@PdfManagerActivity)
            setPadding(dp(14), dp(2), dp(14), dp(24))
            clipToPadding = false
            adapter = this@PdfManagerActivity.adapter
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        emptyStateContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val emptyIcon = ImageView(this).apply {
            setImageResource(R.drawable.logo512_512)
            alpha = 0.45f
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply { bottomMargin = dp(12) }
        }
        emptyStateTitle = TextView(this).apply {
            text = "No exported PDFs yet"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(COLOR_INK)
            gravity = Gravity.CENTER
        }
        emptyStateSubtitle = TextView(this).apply {
            text = "Exported documents will appear here."
            textSize = 13f
            setTextColor(COLOR_MUTED)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(16))
        }
        val emptyCta = TextView(this).apply {
            text = "+ Create Blank Answer Sheet"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(COLOR_BLUE_DARK)
            background = roundedStrokeBg(COLOR_BLUE_PALE, COLOR_BLUE_BORDER, 8)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            setOnClickListener { showAnswerSheetDialog() }
        }
        emptyStateContainer.addView(emptyIcon)
        emptyStateContainer.addView(emptyStateTitle)
        emptyStateContainer.addView(emptyStateSubtitle)
        emptyStateContainer.addView(emptyCta)

        contentFrame.addView(recyclerView)
        contentFrame.addView(emptyStateContainer)
        root.addView(contentFrame)

        return root
    }

    private fun rebuildCategoryChips() {
        chipRow.removeAllViews()
        val categories: List<PdfCategory?> = listOf(
            null,
            PdfCategory.EXAMS,
            PdfCategory.MARKING_SCHEMES,
            PdfCategory.STUDY_NOTES,
            PdfCategory.ANSWER_SHEETS
        )

        categories.forEach { cat ->
            val isSelected = selectedCategory == cat
            val chip = TextView(this).apply {
                text = cat?.label ?: "All"
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(if (isSelected) Color.WHITE else COLOR_SLATE)
                background = if (isSelected) {
                    roundedFillBg(COLOR_BLUE, 18)
                } else {
                    roundedStrokeBg(Color.WHITE, COLOR_LINE, 18)
                }
                setPadding(dp(14), dp(7), dp(14), dp(7))
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                layoutParams = lp
                setOnClickListener {
                    selectedCategory = cat
                    rebuildCategoryChips()
                    applyFilters()
                }
            }
            chipRow.addView(chip)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    // ========================================================================
    // RecyclerView Adapter & ViewHolder
    // ========================================================================

    private inner class PdfDocumentAdapter(
        private val onOpen: (SavedPdfDocument) -> Unit,
        private val onShare: (SavedPdfDocument) -> Unit,
        private val onDelete: (SavedPdfDocument) -> Unit
    ) : RecyclerView.Adapter<PdfDocumentAdapter.DocViewHolder>() {

        private var items: List<SavedPdfDocument> = emptyList()

        fun submitList(newItems: List<SavedPdfDocument>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DocViewHolder {
            val card = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedStrokeBg(Color.WHITE, COLOR_LINE, 10)
                setPadding(dp(14), dp(12), dp(10), dp(12))
                val lp = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
                layoutParams = lp
            }

            val badgeIcon = TextView(parent.context).apply {
                text = "PDF"
                textSize = 10f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(COLOR_BLUE_DARK)
                gravity = Gravity.CENTER
                background = roundedStrokeBg(COLOR_BLUE_PALE, COLOR_BLUE_BORDER, 8)
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(44)).apply {
                    marginEnd = dp(12)
                }
            }

            val infoCol = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val categoryPill = TextView(parent.context).apply {
                textSize = 10f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(COLOR_BLUE_DARK)
            }

            val titleView = TextView(parent.context).apply {
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(COLOR_INK)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, dp(3))
            }

            val metaView = TextView(parent.context).apply {
                textSize = 11f
                setTextColor(COLOR_MUTED)
            }

            infoCol.addView(categoryPill)
            infoCol.addView(titleView)
            infoCol.addView(metaView)

            val shareBtn = TextView(parent.context).apply {
                text = "Share"
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(COLOR_BLUE_DARK)
                background = roundedFillBg(COLOR_BLUE_PALE, 6)
                setPadding(dp(9), dp(6), dp(9), dp(6))
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(6) }
                layoutParams = lp
            }

            val deleteBtn = TextView(parent.context).apply {
                text = "✕"
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(COLOR_MUTED)
                setPadding(dp(9), dp(6), dp(8), dp(6))
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(2) }
                layoutParams = lp
            }

            card.addView(badgeIcon)
            card.addView(infoCol)
            card.addView(shareBtn)
            card.addView(deleteBtn)

            return DocViewHolder(card, categoryPill, titleView, metaView, shareBtn, deleteBtn)
        }

        override fun onBindViewHolder(holder: DocViewHolder, position: Int) {
            val doc = items[position]
            holder.categoryPill.text = doc.category.label.uppercase()
            holder.titleView.text = doc.displayTitle
            holder.metaView.text = "${doc.formattedDate()}  ·  ${doc.formattedSize(holder.itemView.context)}"

            holder.itemView.setOnClickListener { onOpen(doc) }
            holder.shareBtn.setOnClickListener { onShare(doc) }
            holder.deleteBtn.setOnClickListener { onDelete(doc) }
        }

        inner class DocViewHolder(
            root: View,
            val categoryPill: TextView,
            val titleView: TextView,
            val metaView: TextView,
            val shareBtn: TextView,
            val deleteBtn: TextView
        ) : RecyclerView.ViewHolder(root)
    }

    // ========================================================================
    // Styling Helpers (Matches MedVix Palette)
    // ========================================================================

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun roundedFillBg(fillColor: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fillColor)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun roundedStrokeBg(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
            cornerRadius = dp(radiusDp).toFloat()
        }

    companion object {
        private val COLOR_INK = Color.parseColor("#0F172A")
        private val COLOR_SLATE = Color.parseColor("#334155")
        private val COLOR_MUTED = Color.parseColor("#64748B")
        private val COLOR_LINE = Color.parseColor("#E2E8F0")
        private val COLOR_CANVAS = Color.parseColor("#F8FAFC")
        private val COLOR_BLUE = Color.parseColor("#2563EB")
        private val COLOR_BLUE_DARK = Color.parseColor("#1D4ED8")
        private val COLOR_BLUE_PALE = Color.parseColor("#EFF6FF")
        private val COLOR_BLUE_BORDER = Color.parseColor("#BFDBFE")

        @JvmStatic
        fun createIntent(context: Context): Intent =
            Intent(context, PdfManagerActivity::class.java)
    }
}