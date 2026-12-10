package com.medhurb.app.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.medhurb.app.data.ResourceRepository
import com.medhurb.app.data.ResourceRepository.ResourceDoc
import com.medhurb.app.network.ConvexClient
import com.medhurb.app.service.ResourceDownloadService
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Native Kotlin Resource Browser Activity.
 *
 * Replaces `resource-browser.html`, `resource-browser.js`, and `pages/resource-browser.js`
 * with native Android RecyclerView rendering, live background download attachment via
 * [ResourceDownloadService], offline-first local storage, topic drill-down, shared deep-link
 * spotlighting, and direct zero-copy handoff to `MedvixPdfActivity`.
 */
class MedvixResourceBrowserActivity : AppCompatActivity(), ResourceDownloadService.ProgressObserver {

    // ── Navigation & Query State ─────────────────────────────────────────────

    private var subject: String = "anatomy"
    private var rawTypeOrCategory: String = "study"
    private var category: String = "notes"
    private var currentTopic: String? = null
    private var lockedSingleTopic: Boolean = false
    private var pendingSharedId: String? = null

    private var activeFilter: String = "all"     // "all" | "favorites" | "downloaded" | "recent"
    private var sortMode: String = "alpha"       // "alpha" | "recent"
    private var searchTerm: String = ""

    private var isDark: Boolean = false
    private var hasActiveSubscription: Boolean = false
    private var isLoadingInitial: Boolean = false
    private var isLoadingMore: Boolean = false
    private var nextCursor: String? = null
    private var hasMorePages: Boolean = false
    private var lastLoadError: String? = null

    // Data collections
    private var availableTopics: List<String> = emptyList()
    private var showingTopicDirectory: Boolean = false
    private val loadedDocs = mutableListOf<ResourceDoc>()
    private var displayedDocs: List<ResourceDoc> = emptyList()

    // Tracks docs the user tapped to open immediately once download finishes
    private val autoOpenAfterDownloadIds = ConcurrentHashMap.newKeySet<String>()
    private var activeListRequest: ConvexClient.RequestHandle? = null
    private var activeTopicsRequest: ConvexClient.RequestHandle? = null

    // ── Theme Palette ────────────────────────────────────────────────────────

    private data class Palette(
        val bg: Int,
        val surface: Int,
        val surfaceElevated: Int,
        val border: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val textMuted: Int,
        val accent: Int,
        val accentSoft: Int,
        val accentText: Int,
        val premiumBg: Int,
        val premiumText: Int,
        val downloadedBg: Int,
        val downloadedText: Int,
        val dangerBg: Int,
        val dangerText: Int,
        val offlineBannerBg: Int,
        val offlineBannerText: Int,
        val shimmerBase: Int
    )

    private lateinit var palette: Palette

    // ── Root & Header Views ──────────────────────────────────────────────────

    private lateinit var rootContainer: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var backBtn: TextView
    private lateinit var titleText: TextView
    private lateinit var subtitleText: TextView
    private lateinit var sortBtn: TextView
    private lateinit var themeBtn: TextView

    private lateinit var offlineBanner: TextView
    private lateinit var searchContainer: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchClearBtn: TextView

    private lateinit var filterScroll: HorizontalScrollView
    private lateinit var filterRow: LinearLayout
    private val filterChipViews = LinkedHashMap<String, TextView>()

    private lateinit var contentFrame: FrameLayout
    private lateinit var recyclerView: RecyclerView
    private lateinit var emptyStateBox: LinearLayout
    private lateinit var emptyTitleText: TextView
    private lateinit var emptySubtitleText: TextView
    private lateinit var retryBtn: TextView

    private lateinit var resourceAdapter: ResourceBrowserAdapter
    private lateinit var topicAdapter: TopicDirectoryAdapter

    // ── Debounce, Connectivity & Thumbnail Bitmap Cache ──────────────────────

    private val uiHandler = Handler(Looper.getMainLooper())
    private var searchRunnable: Runnable? = null
    private var connectivityCallback: ConnectivityManager.NetworkCallback? = null

    private val thumbExecutor: ExecutorService = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "Medvix-UiThumb").apply { isDaemon = true }
    }
    private val inFlightThumbs = ConcurrentHashMap.newKeySet<String>()
    private val bitmapCache: LruCache<String, Bitmap> by lazy {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024L / 8L).toInt().coerceIn(4096, 24576)
        object : LruCache<String, Bitmap>(maxKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
    }

    // ── Lifecycle ────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        parseLaunchIntent(intent)
        isDark = ResourceRepository.isDarkTheme(this)
        hasActiveSubscription = ResourceRepository.getCachedSubscriptionActive(this)
        palette = buildPalette(isDark)

        buildViewHierarchy()
        applyPaletteToChrome()
        registerNetworkObserver()

        // Refresh subscription status in background (never blocks UI)
        ResourceRepository.refreshSubscriptionStateAsync(this) { active ->
            uiHandler.post {
                hasActiveSubscription = active
                if (::resourceAdapter.isInitialized) {
                    resourceAdapter.notifyDataSetChanged()
                }
            }
        }

        loadInitialView()

        pendingSharedId?.let { sharedId ->
            handleSharedResourceSpotlight(sharedId)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        parseLaunchIntent(intent)
        loadInitialView()
        pendingSharedId?.let { sharedId ->
            handleSharedResourceSpotlight(sharedId)
        }
    }

    override fun onStart() {
        super.onStart()
        ResourceDownloadService.addObserver(this)
        // Re-sync visible rows with any downloads that progressed or finished while away
        if (::resourceAdapter.isInitialized) {
            resourceAdapter.notifyDataSetChanged()
        }
        updateFilterChipLabels()
    }

    override fun onResume() {
        super.onResume()
        val latestDark = ResourceRepository.isDarkTheme(this)
        if (latestDark != isDark) {
            isDark = latestDark
            palette = buildPalette(isDark)
            applyPaletteToChrome()
        }
        updateOfflineBanner(ResourceRepository.isOnline(this))
        if (::resourceAdapter.isInitialized) {
            resourceAdapter.notifyDataSetChanged()
        }
    }

    override fun onStop() {
        // Unregisters UI observer ONLY; ResourceDownloadService continues downloading in background!
        ResourceDownloadService.removeObserver(this)
        super.onStop()
    }

    override fun onDestroy() {
        activeListRequest?.cancel()
        activeTopicsRequest?.cancel()
        searchRunnable?.let { uiHandler.removeCallbacks(it) }
        unregisterNetworkObserver()
        thumbExecutor.shutdownNow()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!showingTopicDirectory && currentTopic != null && !lockedSingleTopic && availableTopics.isNotEmpty()) {
            // Drill back up from Topic view to Topic Directory Grid
            currentTopic = null
            searchTerm = ""
            searchInput.setText("")
            activeFilter = "all"
            updateFilterChipStyles()
            showTopicDirectory()
            return
        }
        super.onBackPressed()
    }

    // ── Intent & Deep-Link Parsing ───────────────────────────────────────────

    private fun parseLaunchIntent(launchIntent: Intent?) {
        val dataUri: Uri? = launchIntent?.data
        val sharedLink = ResourceRepository.parseShareDeepLink(dataUri)

        if (sharedLink != null) {
            subject = sharedLink.subject.lowercase(Locale.US)
            rawTypeOrCategory = sharedLink.type
            category = ResourceRepository.mapTypeToCategory(sharedLink.type)
            currentTopic = sharedLink.topic
            lockedSingleTopic = false
            pendingSharedId = sharedLink.id
            return
        }

        val extraSubject = launchIntent?.getStringExtra(EXTRA_SUBJECT)
            ?: dataUri?.getQueryParameter("subject")
        val extraType = launchIntent?.getStringExtra(EXTRA_TYPE)
            ?: launchIntent?.getStringExtra(EXTRA_CATEGORY)
            ?: dataUri?.getQueryParameter("type")
            ?: dataUri?.getQueryParameter("category")
        val extraTopic = launchIntent?.getStringExtra(EXTRA_TOPIC)
            ?: dataUri?.getQueryParameter("topic")
        val extraSharedId = launchIntent?.getStringExtra(EXTRA_RESOURCE_ID)
            ?: dataUri?.getQueryParameter("id")

        if (!extraSubject.isNullOrBlank()) {
            subject = extraSubject.trim().lowercase(Locale.US)
        }
        if (!extraType.isNullOrBlank()) {
            rawTypeOrCategory = extraType.trim()
            category = ResourceRepository.mapTypeToCategory(rawTypeOrCategory)
        }
        currentTopic = extraTopic?.trim()?.takeIf { it.isNotEmpty() }
        lockedSingleTopic = launchIntent?.getBooleanExtra(EXTRA_LOCK_TOPIC, false) ?: false
        pendingSharedId = extraSharedId?.trim()?.takeIf { it.isNotEmpty() }
    }

    // ── Initial Load & Topic Directory vs. Resource List Routing ─────────────

    private fun loadInitialView() {
        updateHeaderTitles()
        updateFilterChipLabels()

        if (currentTopic != null) {
            showingTopicDirectory = false
            fetchResourcesPage(reset = true, forceRefresh = false)
            return
        }

        // Check if this (subject, category) uses a Topic Directory Grid
        showSkeletonLoading()
        activeTopicsRequest?.cancel()
        activeTopicsRequest = ResourceRepository.fetchTopicsForCategory(
            this,
            subject,
            category,
            object : ConvexClient.Callback<List<String>> {
                override fun onSuccess(result: List<String>) {
                    availableTopics = result
                    if (result.isNotEmpty() && activeFilter == "all" && searchTerm.isBlank()) {
                        showTopicDirectory()
                    } else {
                        showingTopicDirectory = false
                        fetchResourcesPage(reset = true, forceRefresh = false)
                    }
                }

                override fun onError(error: Throwable) {
                    availableTopics = emptyList()
                    showingTopicDirectory = false
                    fetchResourcesPage(reset = true, forceRefresh = false)
                }
            }
        )
    }

    private fun showTopicDirectory() {
        showingTopicDirectory = true
        isLoadingInitial = false
        lastLoadError = null
        updateHeaderTitles()

        searchContainer.visibility = View.GONE
        filterScroll.visibility = View.GONE
        sortBtn.visibility = View.GONE
        emptyStateBox.visibility = View.GONE
        recyclerView.visibility = View.VISIBLE

        val spanCount = if (resources.configuration.screenWidthDp >= 600) 3 else 2
        if (recyclerView.layoutManager !is GridLayoutManager ||
            (recyclerView.layoutManager as GridLayoutManager).spanCount != spanCount
        ) {
            recyclerView.layoutManager = GridLayoutManager(this, spanCount)
        }
        topicAdapter.submitTopics(availableTopics)
        if (recyclerView.adapter !== topicAdapter) {
            recyclerView.adapter = topicAdapter
        }
    }

    private fun enterTopic(topicSlug: String) {
        currentTopic = topicSlug
        showingTopicDirectory = false
        activeFilter = "all"
        searchTerm = ""
        searchInput.setText("")
        updateFilterChipStyles()
        updateHeaderTitles()
        fetchResourcesPage(reset = true, forceRefresh = false)
    }

    private fun fetchResourcesPage(reset: Boolean, forceRefresh: Boolean) {
        showingTopicDirectory = false
        searchContainer.visibility = View.VISIBLE
        filterScroll.visibility = View.VISIBLE
        sortBtn.visibility = View.VISIBLE

        if (recyclerView.layoutManager !is LinearLayoutManager || recyclerView.layoutManager is GridLayoutManager) {
            recyclerView.layoutManager = LinearLayoutManager(this)
        }
        if (recyclerView.adapter !== resourceAdapter) {
            recyclerView.adapter = resourceAdapter
        }

        if (reset) {
            activeListRequest?.cancel()
            nextCursor = null
            hasMorePages = false
            lastLoadError = null
            isLoadingInitial = true
            isLoadingMore = false
            if (loadedDocs.isEmpty() && activeFilter != "downloaded") {
                showSkeletonLoading()
            }
        } else {
            if (isLoadingMore || !hasMorePages || nextCursor.isNullOrBlank()) return
            isLoadingMore = true
            resourceAdapter.setLoadingMore(true)
        }

        // If offline or user explicitly selected "Downloaded", render local storage immediately
        if (!ResourceRepository.isOnline(this) && reset) {
            isLoadingInitial = false
            if (activeFilter == "all") {
                // Keep any in-memory session docs if available, otherwise fall back to downloaded
                val localDownloaded = ResourceRepository.getDownloadedDocuments(this, subject, category, currentTopic)
                if (loadedDocs.isEmpty() && localDownloaded.isNotEmpty()) {
                    loadedDocs.addAll(localDownloaded)
                }
            }
            applyFilterSortAndRender()
            return
        }

        val cursorToUse = if (reset) null else nextCursor
        activeListRequest = ResourceRepository.fetchResources(
            subject = subject,
            category = category,
            cursor = cursorToUse,
            topic = currentTopic,
            forceRefresh = forceRefresh,
            callback = object : ConvexClient.Callback<ResourceRepository.ResourcePage> {
                override fun onSuccess(result: ResourceRepository.ResourcePage) {
                    isLoadingInitial = false
                    isLoadingMore = false
                    lastLoadError = null
                    resourceAdapter.setLoadingMore(false)

                    if (reset) {
                        loadedDocs.clear()
                    }
                    loadedDocs.addAll(result.documents)
                    val deduped = ResourceRepository.dedupeDocuments(loadedDocs)
                    loadedDocs.clear()
                    loadedDocs.addAll(deduped)

                    nextCursor = result.cursor
                    hasMorePages = result.hasMore

                    updateHeaderTitles()
                    updateFilterChipLabels()
                    applyFilterSortAndRender()
                }

                override fun onError(error: Throwable) {
                    isLoadingInitial = false
                    isLoadingMore = false
                    resourceAdapter.setLoadingMore(false)
                    lastLoadError = error.message ?: "Unable to load resources"

                    updateFilterChipLabels()
                    applyFilterSortAndRender()
                }
            }
        )
    }

    private fun applyFilterSortAndRender() {
        if (showingTopicDirectory) return

        val filtered = ResourceRepository.filterDocuments(
            context = this,
            loadedDocs = loadedDocs,
            filterType = activeFilter,
            searchTerm = searchTerm,
            subject = subject,
            category = category,
            currentTopic = currentTopic
        )

        val effectiveSort = if (activeFilter == "recent") "recent" else sortMode
        displayedDocs = ResourceRepository.sortDocuments(filtered, effectiveSort)

        resourceAdapter.setSkeletonMode(false)
        resourceAdapter.submitDocuments(displayedDocs)

        if (displayedDocs.isEmpty()) {
            recyclerView.visibility = View.GONE
            emptyStateBox.visibility = View.VISIBLE
            bindEmptyStateCopy()
        } else {
            emptyStateBox.visibility = View.GONE
            recyclerView.visibility = View.VISIBLE
        }
    }

    private fun showSkeletonLoading() {
        emptyStateBox.visibility = View.GONE
        recyclerView.visibility = View.VISIBLE
        if (recyclerView.layoutManager !is LinearLayoutManager || recyclerView.layoutManager is GridLayoutManager) {
            recyclerView.layoutManager = LinearLayoutManager(this)
        }
        if (recyclerView.adapter !== resourceAdapter) {
            recyclerView.adapter = resourceAdapter
        }
        resourceAdapter.setSkeletonMode(true)
    }

    private fun bindEmptyStateCopy() {
        when {
            searchTerm.isNotBlank() -> {
                emptyTitleText.text = "No matching resources"
                emptySubtitleText.text = "No items matched \"${searchTerm.trim()}\". Try another keyword."
                retryBtn.visibility = View.GONE
            }
            activeFilter == "downloaded" -> {
                emptyTitleText.text = "No offline downloads yet"
                emptySubtitleText.text = "Tap the download button on any resource to save it for offline study."
                retryBtn.visibility = View.GONE
            }
            activeFilter == "favorites" -> {
                emptyTitleText.text = "No favorites saved here"
                emptySubtitleText.text = "Tap the heart icon on any study resource to bookmark it here."
                retryBtn.visibility = View.GONE
            }
            !ResourceRepository.isOnline(this) -> {
                emptyTitleText.text = "You're currently offline"
                emptySubtitleText.text = "Connect to the internet to browse new resources, or check your Downloaded tab."
                retryBtn.visibility = View.VISIBLE
                retryBtn.text = "Retry Connection"
            }
            lastLoadError != null -> {
                emptyTitleText.text = "Couldn't load resources"
                emptySubtitleText.text = lastLoadError
                retryBtn.visibility = View.VISIBLE
                retryBtn.text = "Try Again"
            }
            else -> {
                emptyTitleText.text = "No resources available yet"
                emptySubtitleText.text = "New materials for this section will appear here once published."
                retryBtn.visibility = View.VISIBLE
                retryBtn.text = "Refresh"
            }
        }
    }

    // ── User Actions: Open, Download, Cancel, Delete, Favorite, Share ────────

    private fun onResourcePrimaryTap(doc: ResourceDoc) {
        val localFile = ResourceRepository.getLocalDocumentFile(this, doc.id, doc.fileType)
        if (localFile != null && localFile.exists()) {
            openDocumentInViewer(doc, localFile)
            return
        }

        // Not downloaded locally yet
        if (!ResourceRepository.isOnline(this)) {
            Toast.makeText(
                this,
                "Connect to the internet to download this resource for offline viewing.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        if (doc.isPremium && !hasActiveSubscription) {
            showSubscriptionRequiredDialog(doc)
            return
        }

        if (ResourceRepository.isDownloading(doc.id)) {
            autoOpenAfterDownloadIds.add(doc.id)
            Toast.makeText(this, "Downloading — will open automatically when ready.", Toast.LENGTH_SHORT).show()
            return
        }

        autoOpenAfterDownloadIds.add(doc.id)
        triggerBackgroundDownload(doc)
    }

    private fun triggerBackgroundDownload(doc: ResourceDoc) {
        if (doc.isPremium && !hasActiveSubscription) {
            showSubscriptionRequiredDialog(doc)
            return
        }

        if (!ResourceRepository.isOnline(this)) {
            Toast.makeText(this, "No internet connection.", Toast.LENGTH_SHORT).show()
            return
        }

        requestNotificationPermissionIfNeeded()

        val started = ResourceRepository.startBackgroundDownload(this, doc)
        if (!started) {
            autoOpenAfterDownloadIds.remove(doc.id)
            Toast.makeText(this, "Please log in to download resources.", Toast.LENGTH_LONG).show()
            return
        }

        resourceAdapter.notifyItemChangedById(doc.id)
    }

    private fun confirmDeleteDownload(doc: ResourceDoc) {
        AlertDialog.Builder(this)
            .setTitle("Remove offline download?")
            .setMessage("Remove \"${doc.title}\" from offline storage? You can re-download it anytime.")
            .setPositiveButton("Remove") { _, _ ->
                ResourceRepository.deleteDownloadedResource(this, doc.id)
                updateFilterChipLabels()
                if (activeFilter == "downloaded") {
                    applyFilterSortAndRender()
                } else {
                    resourceAdapter.notifyItemChangedById(doc.id)
                }
                Toast.makeText(this, "Removed from offline downloads", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun shareResource(doc: ResourceDoc) {
        val url = ResourceRepository.buildShareUrl(doc)
        val message = ResourceRepository.buildShareMessage(doc)
        val shareBody = "$message\n$url"

        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, doc.title)
            putExtra(Intent.EXTRA_TEXT, shareBody)
        }
        startActivity(Intent.createChooser(sendIntent, "Share \"${doc.title}\""))
    }

    private fun openDocumentInViewer(doc: ResourceDoc, localFile: File) {
        val previewMode = doc.isPremium && !hasActiveSubscription

        // Attempt zero-copy launch into native MedvixPdfActivity
        val pdfActivityClass = resolveNativePdfActivityClass()
        if (pdfActivityClass != null) {
            val intent = Intent(this, pdfActivityClass).apply {
                putExtra("filePath", localFile.absolutePath)
                putExtra("pdfPath", localFile.absolutePath)
                putExtra("title", doc.title)
                putExtra("documentTitle", doc.title)
                putExtra("resourceId", doc.id)
                putExtra("subject", doc.subject)
                putExtra("category", doc.category)
                putExtra("topic", doc.topic ?: "")
                putExtra("isPremium", doc.isPremium)
                putExtra("previewMode", previewMode)
                putExtra("isInternalDocument", true)
            }
            startActivity(intent)
            return
        }

        // Fallback to external/system PDF or image viewer via FileProvider
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", localFile)
            val mime = when (doc.fileType.lowercase(Locale.US)) {
                "png" -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "webp" -> "image/webp"
                else -> "application/pdf"
            }
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(viewIntent, doc.title))
        } catch (t: Throwable) {
            Toast.makeText(this, "Unable to open file: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

private fun resolveNativePdfActivityClass(): Class<*>? {
        val candidates = listOf(
            "com.medhurb.app.viewer.ui.MedvixPdfActivity",
            "com.medhurb.app.MedvixPdfActivity",
            "com.medhurb.app.pdf.MedvixPdfActivity",
            "com.medhurb.app.ui.MedvixPdfActivity"
        )
        for (fqcn in candidates) {
            try {
                return Class.forName(fqcn)
            } catch (_: ClassNotFoundException) {
            }
        }
        return null
    }

    private fun showSubscriptionRequiredDialog(doc: ResourceDoc) {
        AlertDialog.Builder(this)
            .setTitle("MedVix Premium Resource")
            .setMessage(
                "\"${doc.title}\" is a Premium resource. Upgrade your MedVix plan to download and unlock full offline access."
            )
            .setPositiveButton("View Plans") { _, _ ->
                // Return to MainActivity / Capacitor host routed to /subscription
                val mainIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra("route", "/subscription")
                    data = Uri.parse("https://app.medvix.co.ke/subscription")
                }
                if (mainIntent != null) {
                    startActivity(mainIntent)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ── Shared Link Spotlight (?share=1&id=...) ──────────────────────────────

    private fun handleSharedResourceSpotlight(resourceId: String) {
        pendingSharedId = null

        // Check local downloaded copy first so shared links work even offline
        val localMeta = ResourceRepository.getDownloadedDocuments(this, subject, category, null)
            .firstOrNull { it.id == resourceId }
        if (localMeta != null) {
            showSharedResourceDialog(localMeta)
            return
        }

        ResourceRepository.fetchResourceById(
            resourceId,
            object : ConvexClient.Callback<ResourceDoc?> {
                override fun onSuccess(result: ResourceDoc?) {
                    if (result != null && !isFinishing) {
                        showSharedResourceDialog(result)
                    }
                }

                override fun onError(error: Throwable) {
                    // Silent fallback if shared ID is invalid or offline
                }
            }
        )
    }

    private fun showSharedResourceDialog(doc: ResourceDoc) {
        val downloaded = ResourceRepository.isDownloaded(this, doc.id)
        val sizeStr = ResourceRepository.formatFileSize(doc.fileSize)
        val metaLine = buildString {
            append(ResourceRepository.formatTopicName(doc.subject))
            append(" • ")
            append(ResourceRepository.getTypeDisplayName(doc.category))
            if (!doc.topic.isNullOrBlank()) {
                append(" • ")
                append(ResourceRepository.formatTopicName(doc.topic))
            }
            if (sizeStr.isNotEmpty()) {
                append(" ($sizeStr)")
            }
        }

        val actionLabel = if (downloaded) "Open Offline" else "Download & Open"
        AlertDialog.Builder(this)
            .setTitle(doc.title)
            .setMessage(
                buildString {
                    append(metaLine)
                    if (doc.description.isNotBlank()) {
                        append("\n\n").append(doc.description)
                    }
                }
            )
            .setPositiveButton(actionLabel) { _, _ ->
                onResourcePrimaryTap(doc)
            }
            .setNeutralButton("Share") { _, _ ->
                shareResource(doc)
            }
            .setNegativeButton("Browse All", null)
            .show()
    }

    // ── ResourceDownloadService.ProgressObserver Callbacks ───────────────────

    override fun onDownloadProgress(progress: ResourceDownloadService.DownloadProgress) {
        if (::resourceAdapter.isInitialized) {
            resourceAdapter.updateProgressForId(progress)
        }
    }

    override fun onDownloadCompleted(
        doc: ResourceDoc,
        file: File,
        thumbnailCached: Boolean
    ) {
        updateFilterChipLabels()
        if (::resourceAdapter.isInitialized) {
            resourceAdapter.notifyItemChangedById(doc.id)
        }

        triggerInAppReviewIfAvailable()

        if (autoOpenAfterDownloadIds.remove(doc.id)) {
            openDocumentInViewer(doc, file)
        } else {
            Toast.makeText(this, "Downloaded \"${doc.title}\"", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDownloadCancelled(resourceId: String) {
        autoOpenAfterDownloadIds.remove(resourceId)
        if (::resourceAdapter.isInitialized) {
            resourceAdapter.notifyItemChangedById(resourceId)
        }
        Toast.makeText(this, "Download cancelled", Toast.LENGTH_SHORT).show()
    }

    override fun onDownloadFailed(
        resourceId: String,
        kind: ResourceRepository.DownloadErrorKind,
        message: String
    ) {
        autoOpenAfterDownloadIds.remove(resourceId)
        if (::resourceAdapter.isInitialized) {
            resourceAdapter.notifyItemChangedById(resourceId)
        }

        when (kind) {
            ResourceRepository.DownloadErrorKind.SUBSCRIPTION_REQUIRED -> {
                val doc = loadedDocs.firstOrNull { it.id == resourceId }
                if (doc != null) {
                    showSubscriptionRequiredDialog(doc)
                } else {
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }
            }
            ResourceRepository.DownloadErrorKind.AUTH_EXPIRED -> {
                ResourceRepository.clearAuthToken(this)
                Toast.makeText(this, "Session expired. Please log in again.", Toast.LENGTH_LONG).show()
            }
            ResourceRepository.DownloadErrorKind.NETWORK_OR_SERVER -> {
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun triggerInAppReviewIfAvailable() {
        try {
            val clazz = Class.forName("com.medhurb.app.MedvixReviewManager")
            val method = clazz.methods.firstOrNull {
                it.name.contains("requestReview", ignoreCase = true) ||
                    it.name.contains("triggerReview", ignoreCase = true) ||
                    it.name.contains("maybeRequestReview", ignoreCase = true)
            }
            if (method != null && method.parameterCount == 1) {
                method.invoke(null, this)
            }
        } catch (_: Throwable) {
            // Optional review manager hook
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQ_POST_NOTIFICATIONS
                )
            }
        }
    }

    // ── Connectivity Observer ────────────────────────────────────────────────

    private fun registerNetworkObserver() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        updateOfflineBanner(ResourceRepository.isOnline(this))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    uiHandler.post {
                        updateOfflineBanner(true)
                        if (!showingTopicDirectory && loadedDocs.isEmpty()) {
                            fetchResourcesPage(reset = true, forceRefresh = false)
                        }
                    }
                }

                override fun onLost(network: Network) {
                    uiHandler.post {
                        updateOfflineBanner(ResourceRepository.isOnline(this@MedvixResourceBrowserActivity))
                    }
                }
            }
            connectivityCallback = cb
            try {
                cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb)
            } catch (_: Throwable) {
            }
        }
    }

    private fun unregisterNetworkObserver() {
        val cb = connectivityCallback ?: return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        try {
            cm.unregisterNetworkCallback(cb)
        } catch (_: Throwable) {
        }
        connectivityCallback = null
    }

    private fun updateOfflineBanner(online: Boolean) {
        if (!::offlineBanner.isInitialized) return
        offlineBanner.visibility = if (online) View.GONE else View.VISIBLE
    }

    // ── Programmatic View Hierarchy Construction ─────────────────────────────

    private fun buildViewHierarchy() {
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            fitsSystemWindows = true
        }

        // 1. Top App Bar
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        backBtn = TextView(this).apply {
            text = "←"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { onBackPressed() }
        }
        topBar.addView(backBtn, LinearLayout.LayoutParams(dp(40), dp(40)))

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
        }
        titleText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        subtitleText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(titleText)
        titleCol.addView(subtitleText)
        topBar.addView(
            titleCol,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        sortBtn = TextView(this).apply {
            text = "A–Z"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(7), dp(10), dp(7))
            setOnClickListener {
                sortMode = if (sortMode == "alpha") "recent" else "alpha"
                text = if (sortMode == "alpha") "A–Z" else "Newest"
                applyFilterSortAndRender()
            }
        }
        val sortLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(8) }
        topBar.addView(sortBtn, sortLp)

        themeBtn = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setOnClickListener {
                isDark = ResourceRepository.toggleTheme(this@MedvixResourceBrowserActivity)
                palette = buildPalette(isDark)
                applyPaletteToChrome()
                if (::resourceAdapter.isInitialized) resourceAdapter.notifyDataSetChanged()
                if (::topicAdapter.isInitialized) topicAdapter.notifyDataSetChanged()
            }
        }
        topBar.addView(themeBtn, LinearLayout.LayoutParams(dp(38), dp(38)))

        rootContainer.addView(topBar)

        // 2. Offline Banner
        offlineBanner = TextView(this).apply {
            text = "Offline mode — showing downloaded resources"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            visibility = View.GONE
        }
        rootContainer.addView(
            offlineBanner,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        // 3. Search Bar
        searchContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), dp(8), dp(4))
        }
        val searchLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(44)
        ).apply {
            setMargins(dp(14), dp(8), dp(14), dp(6))
        }

        val searchIcon = TextView(this).apply {
            text = "🔍"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, dp(8), 0)
        }
        searchContainer.addView(searchIcon)

        searchInput = EditText(this).apply {
            hint = "Search resources..."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = null
            maxLines = 1
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.hideSoftInputFromWindow(v.windowToken, 0)
                    true
                } else {
                    false
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val query = s?.toString().orEmpty()
                    searchClearBtn.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE
                    searchRunnable?.let { uiHandler.removeCallbacks(it) }
                    searchRunnable = Runnable {
                        searchTerm = query
                        applyFilterSortAndRender()
                    }
                    uiHandler.postDelayed(searchRunnable!!, 220L)
                }
            })
        }
        searchContainer.addView(
            searchInput,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        searchClearBtn = TextView(this).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            visibility = View.GONE
            setOnClickListener {
                searchInput.setText("")
            }
        }
        searchContainer.addView(searchClearBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
        rootContainer.addView(searchContainer, searchLp)

        // 4. Filter Chips Strip
        filterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(14), dp(2), dp(14), dp(8))
            clipToPadding = false
        }
        filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val chips = listOf(
            "all" to "All",
            "favorites" to "Favorites",
            "downloaded" to "Downloaded",
            "recent" to "Recent"
        )
        for ((key, label) in chips) {
            val chip = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(14), dp(7), dp(14), dp(7))
                setOnClickListener {
                    if (activeFilter != key) {
                        activeFilter = key
                        updateFilterChipStyles()
                        if (loadedDocs.isEmpty() && key != "downloaded" && ResourceRepository.isOnline(this@MedvixResourceBrowserActivity)) {
                            fetchResourcesPage(reset = true, forceRefresh = false)
                        } else {
                            applyFilterSortAndRender()
                        }
                    }
                }
            }
            val chipLp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            filterRow.addView(chip, chipLp)
            filterChipViews[key] = chip
        }
        filterScroll.addView(filterRow)
        rootContainer.addView(filterScroll)

        // 5. Main Content Frame (RecyclerView + Empty State)
        contentFrame = FrameLayout(this)

        resourceAdapter = ResourceBrowserAdapter()
        topicAdapter = TopicDirectoryAdapter()

        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MedvixResourceBrowserActivity)
            setPadding(dp(14), dp(4), dp(14), dp(24))
            clipToPadding = false
            itemAnimator = null
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0 || showingTopicDirectory || activeFilter != "all" || searchTerm.isNotBlank()) {
                        return
                    }
                    val lm = rv.layoutManager as? LinearLayoutManager ?: return
                    val total = lm.itemCount
                    val lastVisible = lm.findLastVisibleItemPosition()
                    if (total > 0 && lastVisible >= total - 4 && hasMorePages && !isLoadingMore) {
                        fetchResourcesPage(reset = false, forceRefresh = false)
                    }
                }
            })
        }
        contentFrame.addView(
            recyclerView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        emptyStateBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
            visibility = View.GONE
        }
        emptyTitleText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        emptySubtitleText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(18))
        }
        retryBtn = TextView(this).apply {
            text = "Refresh"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(20), dp(10), dp(20), dp(10))
            setOnClickListener {
                fetchResourcesPage(reset = true, forceRefresh = true)
            }
        }
        emptyStateBox.addView(emptyTitleText)
        emptyStateBox.addView(emptySubtitleText)
        emptyStateBox.addView(retryBtn)

        contentFrame.addView(
            emptyStateBox,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        rootContainer.addView(
            contentFrame,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        setContentView(rootContainer)
    }

    private fun updateHeaderTitles() {
        val subjectLabel = ResourceRepository.formatTopicName(subject).ifBlank { "Resources" }
        val categoryLabel = ResourceRepository.getTypeDisplayName(category)

        if (!currentTopic.isNullOrBlank()) {
            titleText.text = ResourceRepository.formatTopicName(currentTopic)
            subtitleText.text = "$subjectLabel • $categoryLabel"
        } else {
            titleText.text = subjectLabel
            subtitleText.text = if (showingTopicDirectory && availableTopics.isNotEmpty()) {
                "$categoryLabel • ${availableTopics.size} Topics"
            } else {
                categoryLabel
            }
        }
    }

    private fun updateFilterChipLabels() {
        val favCount = ResourceRepository.getFavoriteDocuments(
            this, subject, category, currentTopic, loadedDocs
        ).size
        val downCount = ResourceRepository.getDownloadedDocuments(
            this, subject, category, currentTopic
        ).size

        filterChipViews["all"]?.text = if (loadedDocs.isNotEmpty()) "All (${loadedDocs.size})" else "All"
        filterChipViews["favorites"]?.text = if (favCount > 0) "Favorites ($favCount)" else "Favorites"
        filterChipViews["downloaded"]?.text = if (downCount > 0) "Downloaded ($downCount)" else "Downloaded"
        filterChipViews["recent"]?.text = "Recent"
    }

    private fun applyPaletteToChrome() {
        rootContainer.setBackgroundColor(palette.bg)
        topBar.setBackgroundColor(palette.surface)

        backBtn.setTextColor(palette.textPrimary)
        backBtn.background = roundedRect(palette.surfaceElevated, dp(10), palette.border)

        titleText.setTextColor(palette.textPrimary)
        subtitleText.setTextColor(palette.textSecondary)

        sortBtn.setTextColor(palette.textPrimary)
        sortBtn.background = roundedRect(palette.surfaceElevated, dp(10), palette.border)

        themeBtn.text = if (isDark) "☀" else "🌙"
        themeBtn.setTextColor(palette.textPrimary)
        themeBtn.background = roundedRect(palette.surfaceElevated, dp(10), palette.border)

        offlineBanner.setBackgroundColor(palette.offlineBannerBg)
        offlineBanner.setTextColor(palette.offlineBannerText)

        searchContainer.background = roundedRect(palette.surface, dp(12), palette.border)
        searchInput.setTextColor(palette.textPrimary)
        searchInput.setHintTextColor(palette.textMuted)
        searchClearBtn.setTextColor(palette.textSecondary)

        emptyTitleText.setTextColor(palette.textPrimary)
        emptySubtitleText.setTextColor(palette.textSecondary)
        retryBtn.background = roundedRect(palette.accent, dp(10), null)
        retryBtn.setTextColor(Color.WHITE)

        updateFilterChipStyles()
        applySystemBarColors()
    }

    private fun updateFilterChipStyles() {
        for ((key, chip) in filterChipViews) {
            val selected = (key == activeFilter)
            if (selected) {
                chip.background = roundedRect(palette.accent, dp(20), null)
                chip.setTextColor(Color.WHITE)
            } else {
                chip.background = roundedRect(palette.surface, dp(20), palette.border)
                chip.setTextColor(palette.textSecondary)
            }
        }
    }

    private fun applySystemBarColors() {
        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            window.statusBarColor = palette.surface
            window.navigationBarColor = palette.bg
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.isAppearanceLightStatusBars = !isDark
            controller.isAppearanceLightNavigationBars = !isDark
        } catch (_: Throwable) {
        }
    }

    // ── Topic Directory Adapter ──────────────────────────────────────────────

    private inner class TopicDirectoryAdapter : RecyclerView.Adapter<TopicDirectoryAdapter.TopicVH>() {

        private var topics: List<String> = emptyList()

        fun submitTopics(list: List<String>) {
            topics = list
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = topics.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TopicVH {
            val card = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(16), dp(14), dp(16))
            }
            val lp = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(5), dp(5), dp(5), dp(5))
            }
            card.layoutParams = lp

            val badge = TextView(parent.context).apply {
                text = "📂"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                gravity = Gravity.CENTER
            }
            card.addView(badge, LinearLayout.LayoutParams(dp(40), dp(40)))

            val nameView = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(10), 0, dp(4))
            }
            card.addView(nameView)

            val hintView = TextView(parent.context).apply {
                text = "Tap to open topic →"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }
            card.addView(hintView)

            return TopicVH(card, badge, nameView, hintView)
        }

        override fun onBindViewHolder(holder: TopicVH, position: Int) {
            val slug = topics[position]
            holder.card.background = roundedRect(palette.surface, dp(14), palette.border)
            holder.badge.background = roundedRect(palette.accentSoft, dp(10), null)
            holder.nameView.text = ResourceRepository.formatTopicName(slug)
            holder.nameView.setTextColor(palette.textPrimary)
            holder.hintView.setTextColor(palette.accentText)

            holder.card.setOnClickListener {
                enterTopic(slug)
            }
        }

        inner class TopicVH(
            val card: LinearLayout,
            val badge: TextView,
            val nameView: TextView,
            val hintView: TextView
        ) : RecyclerView.ViewHolder(card)
    }

    // ── Resource Cards RecyclerView Adapter ──────────────────────────────────

    private inner class ResourceBrowserAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private val VIEW_TYPE_CARD = 1
        private val VIEW_TYPE_SKELETON = 2
        private val VIEW_TYPE_FOOTER = 3

        private var items: List<ResourceDoc> = emptyList()
        private var skeletonMode: Boolean = false
        private var loadingMore: Boolean = false

        fun submitDocuments(docs: List<ResourceDoc>) {
            items = docs
            notifyDataSetChanged()
        }

        fun setSkeletonMode(enabled: Boolean) {
            if (skeletonMode != enabled) {
                skeletonMode = enabled
                notifyDataSetChanged()
            }
        }

        fun setLoadingMore(loading: Boolean) {
            if (loadingMore != loading) {
                loadingMore = loading
                notifyDataSetChanged()
            }
        }

        fun notifyItemChangedById(resourceId: String) {
            if (skeletonMode) return
            val idx = items.indexOfFirst { it.id == resourceId }
            if (idx >= 0) {
                notifyItemChanged(idx)
            }
        }

        fun updateProgressForId(progress: ResourceDownloadService.DownloadProgress) {
            if (skeletonMode) return
            val idx = items.indexOfFirst { it.id == progress.resourceId }
            if (idx >= 0) {
                notifyItemChanged(idx, progress)
            }
        }

        override fun getItemCount(): Int {
            if (skeletonMode) return 6
            return items.size + if (loadingMore) 1 else 0
        }

        override fun getItemViewType(position: Int): Int {
            if (skeletonMode) return VIEW_TYPE_SKELETON
            if (loadingMore && position == items.size) return VIEW_TYPE_FOOTER
            return VIEW_TYPE_CARD
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return when (viewType) {
                VIEW_TYPE_SKELETON -> createSkeletonVH(parent)
                VIEW_TYPE_FOOTER -> createFooterVH(parent)
                else -> createCardVH(parent)
            }
        }

        override fun onBindViewHolder(
            holder: RecyclerView.ViewHolder,
            position: Int,
            payloads: MutableList<Any>
        ) {
            if (payloads.isNotEmpty() && holder is ResourceCardVH) {
                val prog = payloads.lastOrNull() as? ResourceDownloadService.DownloadProgress
                if (prog != null) {
                    bindDownloadState(holder, items[position], prog)
                    return
                }
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (holder) {
                is SkeletonVH -> {
                    holder.card.background = roundedRect(palette.surface, dp(14), palette.border)
                    holder.thumbBox.background = roundedRect(palette.shimmerBase, dp(10), null)
                    holder.line1.background = roundedRect(palette.shimmerBase, dp(6), null)
                    holder.line2.background = roundedRect(palette.shimmerBase, dp(6), null)
                    holder.line3.background = roundedRect(palette.shimmerBase, dp(6), null)
                }
                is FooterVH -> {
                    holder.spinner.indeterminateTintList = ColorStateList.valueOf(palette.accent)
                }
                is ResourceCardVH -> {
                    bindCard(holder, items[position])
                }
            }
        }

        private fun createSkeletonVH(parent: ViewGroup): SkeletonVH {
            val card = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
            }
            card.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }

            val thumbBox = View(parent.context)
            card.addView(thumbBox, LinearLayout.LayoutParams(dp(64), dp(82)))

            val col = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(2), 0, dp(2))
            }
            val line1 = View(parent.context)
            val line2 = View(parent.context)
            val line3 = View(parent.context)

            col.addView(line1, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(16)))
            col.addView(
                line2,
                LinearLayout.LayoutParams(dp(180), dp(12)).apply { topMargin = dp(10) }
            )
            col.addView(
                line3,
                LinearLayout.LayoutParams(dp(120), dp(12)).apply { topMargin = dp(10) }
            )
            card.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val pulse = ObjectAnimator.ofFloat(card, "alpha", 0.45f, 1.0f).apply {
                duration = 750L
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                start()
            }
            return SkeletonVH(card, thumbBox, line1, line2, line3, pulse)
        }

        private fun createFooterVH(parent: ViewGroup): FooterVH {
            val box = FrameLayout(parent.context).apply {
                setPadding(0, dp(14), 0, dp(14))
            }
            box.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            val spinner = ProgressBar(parent.context)
            box.addView(
                spinner,
                FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)
            )
            return FooterVH(box, spinner)
        }

        private fun createCardVH(parent: ViewGroup): ResourceCardVH {
            val card = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
            }
            card.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }

            // Top horizontal row: Thumbnail + Title/Metadata + Favorite/Share
            val topRow = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }

            val thumbFrame = FrameLayout(parent.context)
            val thumbFallback = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            }
            val thumbImage = ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            thumbFrame.addView(
                thumbFallback,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            thumbFrame.addView(
                thumbImage,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            topRow.addView(thumbFrame, LinearLayout.LayoutParams(dp(64), dp(82)))

            // Middle metadata column
            val infoCol = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(8), 0)
            }

            val badgeRow = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val premiumBadge = TextView(parent.context).apply {
                text = "PREMIUM"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(7), dp(2), dp(7), dp(2))
            }
            val offlineBadge = TextView(parent.context).apply {
                text = "✓ OFFLINE"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(7), dp(2), dp(7), dp(2))
            }
            badgeRow.addView(
                premiumBadge,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
            )
            badgeRow.addView(offlineBadge)
            infoCol.addView(badgeRow)

            val titleView = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, dp(3))
            }
            infoCol.addView(titleView)

            val metaView = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            infoCol.addView(metaView)

            val descView = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            }
            infoCol.addView(descView)

            topRow.addView(
                infoCol,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )

            // Right utility column: Favorite + Share
            val utilCol = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val favBtn = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER
            }
            val shareBtn = TextView(parent.context).apply {
                text = "↗"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            }
            utilCol.addView(favBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
            utilCol.addView(
                shareBtn,
                LinearLayout.LayoutParams(dp(34), dp(34)).apply { topMargin = dp(6) }
            )
            topRow.addView(utilCol)

            card.addView(topRow)

            // Bottom action bar: Open / Download / Progress + Cancel / Delete
            val bottomRow = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, 0)
            }

            val progressBox = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            val progressLabel = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
            }
            val progressBar = ProgressBar(
                parent.context,
                null,
                android.R.attr.progressBarStyleHorizontal
            ).apply {
                max = 100
            }
            progressBox.addView(progressLabel)
            progressBox.addView(
                progressBar,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)).apply {
                    topMargin = dp(4)
                }
            )
            bottomRow.addView(
                progressBox,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(10)
                }
            )

            val spacer = View(parent.context)
            bottomRow.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))

            val deleteBtn = TextView(parent.context).apply {
                text = "🗑"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                visibility = View.GONE
            }
            bottomRow.addView(
                deleteBtn,
                LinearLayout.LayoutParams(dp(36), dp(34)).apply { marginEnd = dp(8) }
            )

            val primaryActionBtn = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(7), dp(14), dp(7))
            }
            bottomRow.addView(primaryActionBtn)

            card.addView(bottomRow)

            return ResourceCardVH(
                card = card,
                thumbFrame = thumbFrame,
                thumbFallback = thumbFallback,
                thumbImage = thumbImage,
                premiumBadge = premiumBadge,
                offlineBadge = offlineBadge,
                titleView = titleView,
                metaView = metaView,
                descView = descView,
                favBtn = favBtn,
                shareBtn = shareBtn,
                progressBox = progressBox,
                progressLabel = progressLabel,
                progressBar = progressBar,
                spacer = spacer,
                deleteBtn = deleteBtn,
                primaryActionBtn = primaryActionBtn
            )
        }

        private fun bindCard(holder: ResourceCardVH, doc: ResourceDoc) {
            holder.boundResourceId = doc.id
            holder.card.background = roundedRect(palette.surface, dp(14), palette.border)

            // Thumbnail
            holder.thumbFrame.background = roundedRect(palette.accentSoft, dp(10), palette.border)
            holder.thumbFallback.text = doc.fileType.uppercase(Locale.US).ifBlank { "PDF" }
            holder.thumbFallback.setTextColor(palette.accentText)
            bindThumbnail(holder, doc)

            // Badges
            holder.premiumBadge.visibility = if (doc.isPremium) View.VISIBLE else View.GONE
            holder.premiumBadge.background = roundedRect(palette.premiumBg, dp(6), null)
            holder.premiumBadge.setTextColor(palette.premiumText)

            // Title & Meta
            holder.titleView.text = doc.title.ifBlank { "Untitled Resource" }
            holder.titleView.setTextColor(palette.textPrimary)

            val metaParts = mutableListOf<String>()
            metaParts.add(doc.fileType.uppercase(Locale.US).ifBlank { "PDF" })
            val sizeStr = ResourceRepository.formatFileSize(doc.fileSize)
            if (sizeStr.isNotEmpty()) metaParts.add(sizeStr)
            if (doc.year.isNotBlank()) metaParts.add(doc.year)
            if (doc.author.isNotBlank()) metaParts.add(doc.author)
            holder.metaView.text = metaParts.joinToString(" • ")
            holder.metaView.setTextColor(palette.textSecondary)

            if (doc.description.isNotBlank()) {
                holder.descView.visibility = View.VISIBLE
                holder.descView.text = doc.description
                holder.descView.setTextColor(palette.textMuted)
            } else {
                holder.descView.visibility = View.GONE
            }

            // Favorite & Share buttons
            val fav = ResourceRepository.isFavorite(this@MedvixResourceBrowserActivity, doc.id)
            holder.favBtn.text = if (fav) "♥" else "♡"
            holder.favBtn.setTextColor(if (fav) Color.parseColor("#EF4444") else palette.textSecondary)
            holder.favBtn.background = roundedRect(palette.surfaceElevated, dp(9), palette.border)
            holder.favBtn.setOnClickListener {
                ResourceRepository.toggleFavorite(this@MedvixResourceBrowserActivity, doc.id)
                updateFilterChipLabels()
                if (activeFilter == "favorites") {
                    applyFilterSortAndRender()
                } else {
                    notifyItemChangedById(doc.id)
                }
            }

            holder.shareBtn.setTextColor(palette.textSecondary)
            holder.shareBtn.background = roundedRect(palette.surfaceElevated, dp(9), palette.border)
            holder.shareBtn.setOnClickListener { shareResource(doc) }

            // Card tap opens document (or queues download + auto-open)
            holder.card.setOnClickListener { onResourcePrimaryTap(doc) }

            // Download / Progress / Open state
            val activeProgress = ResourceRepository.getDownloadProgress(doc.id)
            bindDownloadState(holder, doc, activeProgress)
        }

        private fun bindDownloadState(
            holder: ResourceCardVH,
            doc: ResourceDoc,
            activeProgress: ResourceDownloadService.DownloadProgress?
        ) {
            val isDownloadingNow = ResourceRepository.isDownloading(doc.id) || activeProgress != null
            val isDownloaded = !isDownloadingNow &&
                ResourceRepository.isDownloaded(this@MedvixResourceBrowserActivity, doc.id)

            holder.offlineBadge.visibility = if (isDownloaded) View.VISIBLE else View.GONE
            holder.offlineBadge.background = roundedRect(palette.downloadedBg, dp(6), null)
            holder.offlineBadge.setTextColor(palette.downloadedText)

            when {
                isDownloadingNow -> {
                    val pct = activeProgress?.percent ?: -1
                    holder.progressBox.visibility = View.VISIBLE
                    holder.spacer.visibility = View.GONE
                    holder.deleteBtn.visibility = View.GONE

                    holder.progressLabel.setTextColor(palette.accentText)
                    holder.progressLabel.text = if (pct in 0..100) {
                        "Downloading… $pct%"
                    } else {
                        "Downloading…"
                    }
                    holder.progressBar.progressTintList = ColorStateList.valueOf(palette.accent)
                    if (pct in 0..100) {
                        holder.progressBar.isIndeterminate = false
                        holder.progressBar.progress = pct
                    } else {
                        holder.progressBar.isIndeterminate = true
                    }

                    holder.primaryActionBtn.text = "Cancel"
                    holder.primaryActionBtn.background = roundedRect(palette.dangerBg, dp(9), null)
                    holder.primaryActionBtn.setTextColor(palette.dangerText)
                    holder.primaryActionBtn.setOnClickListener {
                        ResourceRepository.cancelBackgroundDownload(this@MedvixResourceBrowserActivity, doc.id)
                    }
                }

                isDownloaded -> {
                    holder.progressBox.visibility = View.GONE
                    holder.spacer.visibility = View.VISIBLE

                    holder.deleteBtn.visibility = View.VISIBLE
                    holder.deleteBtn.background = roundedRect(palette.dangerBg, dp(9), null)
                    holder.deleteBtn.setTextColor(palette.dangerText)
                    holder.deleteBtn.setOnClickListener { confirmDeleteDownload(doc) }

                    holder.primaryActionBtn.text = "Open"
                    holder.primaryActionBtn.background = roundedRect(palette.accent, dp(9), null)
                    holder.primaryActionBtn.setTextColor(Color.WHITE)
                    holder.primaryActionBtn.setOnClickListener { onResourcePrimaryTap(doc) }
                }

                else -> {
                    holder.progressBox.visibility = View.GONE
                    holder.spacer.visibility = View.VISIBLE
                    holder.deleteBtn.visibility = View.GONE

                    val locked = doc.isPremium && !hasActiveSubscription
                    holder.primaryActionBtn.text = if (locked) "Unlock" else "Download"
                    holder.primaryActionBtn.background = if (locked) {
                        roundedRect(palette.premiumBg, dp(9), null)
                    } else {
                        roundedRect(palette.accentSoft, dp(9), null)
                    }
                    holder.primaryActionBtn.setTextColor(if (locked) palette.premiumText else palette.accentText)
                    holder.primaryActionBtn.setOnClickListener {
                        triggerBackgroundDownload(doc)
                    }
                }
            }
        }

        private fun bindThumbnail(holder: ResourceCardVH, doc: ResourceDoc) {
            val cached = bitmapCache.get(doc.id)
            if (cached != null && !cached.isRecycled) {
                holder.thumbImage.setImageBitmap(cached)
                holder.thumbImage.visibility = View.VISIBLE
                return
            }

            holder.thumbImage.setImageDrawable(null)
            holder.thumbImage.visibility = View.GONE

            val localThumb = ResourceRepository.getLocalThumbnailFile(this@MedvixResourceBrowserActivity, doc.id)
            val remoteUrl = doc.thumbnailUrl
            if (localThumb == null && remoteUrl.isNullOrBlank()) return
            if (!inFlightThumbs.add(doc.id)) return

            thumbExecutor.execute {
                try {
                    val bmp: Bitmap? = when {
                        localThumb != null && localThumb.exists() ->
                            decodeSampledBitmap(localThumb, dp(64), dp(82))
                        !remoteUrl.isNullOrBlank() && ResourceRepository.isOnline(this@MedvixResourceBrowserActivity) -> {
                            val savedFile = ResourceRepository.cacheThumbnailSync(
                                this@MedvixResourceBrowserActivity,
                                doc.id,
                                remoteUrl
                            )
                            if (savedFile != null) {
                                decodeSampledBitmap(savedFile, dp(64), dp(82))
                            } else {
                                fetchBitmapDirect(remoteUrl)
                            }
                        }
                        else -> null
                    }

                    if (bmp != null) {
                        bitmapCache.put(doc.id, bmp)
                        uiHandler.post {
                            if (holder.boundResourceId == doc.id) {
                                holder.thumbImage.setImageBitmap(bmp)
                                holder.thumbImage.visibility = View.VISIBLE
                            }
                        }
                    }
                } finally {
                    inFlightThumbs.remove(doc.id)
                }
            }
        }

        inner class SkeletonVH(
            val card: LinearLayout,
            val thumbBox: View,
            val line1: View,
            val line2: View,
            val line3: View,
            val animator: ObjectAnimator
        ) : RecyclerView.ViewHolder(card)

        inner class FooterVH(
            val box: FrameLayout,
            val spinner: ProgressBar
        ) : RecyclerView.ViewHolder(box)

        inner class ResourceCardVH(
            val card: LinearLayout,
            val thumbFrame: FrameLayout,
            val thumbFallback: TextView,
            val thumbImage: ImageView,
            val premiumBadge: TextView,
            val offlineBadge: TextView,
            val titleView: TextView,
            val metaView: TextView,
            val descView: TextView,
            val favBtn: TextView,
            val shareBtn: TextView,
            val progressBox: LinearLayout,
            val progressLabel: TextView,
            val progressBar: ProgressBar,
            val spacer: View,
            val deleteBtn: TextView,
            val primaryActionBtn: TextView,
            var boundResourceId: String = ""
        ) : RecyclerView.ViewHolder(card)
    }

    // ── Graphics, Bitmap & Palette Utilities ─────────────────────────────────

    private fun decodeSampledBitmap(file: File, reqWidth: Int, reqHeight: Int): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            var inSample = 1
            if (opts.outHeight > reqHeight || opts.outWidth > reqWidth) {
                val halfH = opts.outHeight / 2
                val halfW = opts.outWidth / 2
                while (halfH / inSample >= reqHeight && halfW / inSample >= reqWidth) {
                    inSample *= 2
                }
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = inSample }
            BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
        } catch (_: Throwable) {
            null
        }
    }

    private fun fetchBitmapDirect(urlString: String): Bitmap? {
        return try {
            val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = true
            }
            try {
                if (conn.responseCode !in 200..299) return null
                conn.inputStream.use { BitmapFactory.decodeStream(it) }
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun roundedRect(fillColor: Int, radiusPx: Int, strokeColor: Int?): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fillColor)
            if (strokeColor != null) {
                setStroke(dp(1), strokeColor)
            }
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun buildPalette(dark: Boolean): Palette {
        return if (dark) {
            Palette(
                bg = Color.parseColor("#0B1120"),
                surface = Color.parseColor("#162033"),
                surfaceElevated = Color.parseColor("#1E293B"),
                border = Color.parseColor("#2A3950"),
                textPrimary = Color.parseColor("#F1F5F9"),
                textSecondary = Color.parseColor("#94A3B8"),
                textMuted = Color.parseColor("#64748B"),
                accent = Color.parseColor("#0D9488"),
                accentSoft = Color.parseColor("#13363A"),
                accentText = Color.parseColor("#2DD4BF"),
                premiumBg = Color.parseColor("#3B2B0B"),
                premiumText = Color.parseColor("#FBBF24"),
                downloadedBg = Color.parseColor("#0F3325"),
                downloadedText = Color.parseColor("#34D399"),
                dangerBg = Color.parseColor("#3B1419"),
                dangerText = Color.parseColor("#F87171"),
                offlineBannerBg = Color.parseColor("#332308"),
                offlineBannerText = Color.parseColor("#FCD34D"),
                shimmerBase = Color.parseColor("#1E293B")
            )
        } else {
            Palette(
                bg = Color.parseColor("#F8FAFC"),
                surface = Color.parseColor("#FFFFFF"),
                surfaceElevated = Color.parseColor("#F1F5F9"),
                border = Color.parseColor("#E2E8F0"),
                textPrimary = Color.parseColor("#0F172A"),
                textSecondary = Color.parseColor("#475569"),
                textMuted = Color.parseColor("#94A3B8"),
                accent = Color.parseColor("#0D9488"),
                accentSoft = Color.parseColor("#CCFBF1"),
                accentText = Color.parseColor("#0F766E"),
                premiumBg = Color.parseColor("#FEF3C7"),
                premiumText = Color.parseColor("#B45309"),
                downloadedBg = Color.parseColor("#DCFCE7"),
                downloadedText = Color.parseColor("#15803D"),
                dangerBg = Color.parseColor("#FEE2E2"),
                dangerText = Color.parseColor("#B91C1C"),
                offlineBannerBg = Color.parseColor("#FEF3C7"),
                offlineBannerText = Color.parseColor("#92400E"),
                shimmerBase = Color.parseColor("#E2E8F0")
            )
        }
    }

    // ── Launch Helpers for Java & Kotlin Callers ─────────────────────────────

    companion object {
        const val EXTRA_SUBJECT = "subject"
        const val EXTRA_TYPE = "type"
        const val EXTRA_CATEGORY = "category"
        const val EXTRA_TOPIC = "topic"
        const val EXTRA_LOCK_TOPIC = "lockTopic"
        const val EXTRA_RESOURCE_ID = "resourceId"

        private const val REQ_POST_NOTIFICATIONS = 4108

        @JvmStatic
        @JvmOverloads
        fun createIntent(
            context: Context,
            subject: String,
            typeOrCategory: String,
            topic: String? = null,
            lockTopic: Boolean = false
        ): Intent {
            return Intent(context, MedvixResourceBrowserActivity::class.java).apply {
                putExtra(EXTRA_SUBJECT, subject)
                putExtra(EXTRA_TYPE, typeOrCategory)
                if (!topic.isNullOrBlank()) {
                    putExtra(EXTRA_TOPIC, topic)
                }
                putExtra(EXTRA_LOCK_TOPIC, lockTopic)
            }
        }

        @JvmStatic
        @JvmOverloads
        fun open(
            context: Context,
            subject: String,
            typeOrCategory: String,
            topic: String? = null,
            lockTopic: Boolean = false
        ) {
            context.startActivity(createIntent(context, subject, typeOrCategory, topic, lockTopic))
        }
    }
}