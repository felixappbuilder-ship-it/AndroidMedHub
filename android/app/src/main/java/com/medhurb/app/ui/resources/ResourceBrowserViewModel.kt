package com.medhurb.app.ui.resources

import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.medhurb.app.core.events.AppEventBus
import com.medhurb.app.core.network.NetworkMonitor
import com.medhurb.app.data.repository.ResourceRepository
import com.medhurb.app.data.repository.ResourceRepository.DownloadProgress
import com.medhurb.app.data.repository.ResourceRepository.ResourceItem
import com.medhurb.app.data.repository.ResourceRepository.ResourceQueryFilters
import com.medhurb.app.data.repository.ResourceRepository.SharePayload
import com.medhurb.app.domain.viewer.DocumentVaultManager
import com.medhurb.app.domain.viewer.DocumentVaultManager.OpenOptions
import com.medhurb.app.domain.viewer.DocumentVaultManager.OpenOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * ============================================================================
 * ResourceBrowserViewModel — Native Resource Browser & Viewer Coordinator
 * ============================================================================
 * Replaces `resource-browser.js` and the viewer-launch/result orchestration
 * of `viewer.js` in the 100% native Android architecture.
 *
 * Connected Batch 1–6 Components:
 *  - [ResourceRepository]: Convex catalogue with institution/year/topic filters,
 *    dynamic JSON hierarchy (Institutions + Topics), encrypted `.mvx` vault
 *    downloads, path-scoped offline metadata, favorites, natural sort, and
 *    deep-link share builders.
 *  - [DocumentVaultManager]: Zero-RAM seekable `ProxyFileDescriptor` decryption,
 *    10% subscription preview gating, cover thumbnail generation, reading
 *    progress, and `MedvixPdfActivity` / external `FileProvider` intent builder.
 *  - [NetworkMonitor]: Reactive online/offline state switching.
 *  - [AppEventBus]: Refreshes subscription badge/entitlement state when
 *    subscription or billing updates occur elsewhere in the app.
 */
class ResourceBrowserViewModel(
    private val resourceRepository: ResourceRepository,
    private val documentVaultManager: DocumentVaultManager,
    private val networkMonitor: NetworkMonitor,
    private val appEventBus: AppEventBus
) : ViewModel() {

    // ========================================================================
    // UI STATE, MODELS & ONE-SHOT EFFECTS
    // ========================================================================

    enum class ResourceFilterTab {
        ALL,
        RECENT,
        DOWNLOADED,
        FAVORITES
    }

    enum class EmptyStateType {
        NO_DOWNLOADED,
        NO_FAVORITES,
        OFFLINE_EMPTY,
        SEARCH_NO_MATCH,
        FILTER_NO_MATCH,
        EMPTY_CATALOGUE
    }

    data class TopicOption(
        val slug: String,
        val label: String
    )

    sealed class ItemDownloadState {
        data object Idle : ItemDownloadState()
        data class Downloading(
            val percent: Int,
            val bytesLoaded: Long = 0L,
            val totalBytes: Long = -1L
        ) : ItemDownloadState()
    }

    data class ResourceCardUiModel(
        val doc: ResourceItem,
        val isDownloaded: Boolean,
        val isFavorite: Boolean,
        val showPremiumBadge: Boolean,
        val formattedSize: String,
        val downloadState: ItemDownloadState,
        val isOpening: Boolean,
        val thumbnailBytes: ByteArray?,
        val isHighlighted: Boolean
    )

    data class ResourceBrowserUiState(
        val subject: String = "",
        val type: String = "study",
        val category: String = "notes",
        val pageTitle: String = "Resources",
        val isOnline: Boolean = true,
        val hasActiveSubscription: Boolean = false,

        // Hierarchy: Topics & Institutions (from pack JSON + remote getFilters)
        val availableTopics: List<TopicOption> = emptyList(),
        val selectedTopic: String? = null,
        val isTopicGridVisible: Boolean = false,
        val availableInstitutions: List<String> = emptyList(),
        val selectedInstitution: String? = null,
        val availableYears: List<Int> = emptyList(),
        val selectedYear: Int? = null,

        // Filter tabs & search
        val filterTab: ResourceFilterTab = ResourceFilterTab.ALL,
        val searchQuery: String = "",

        // Rendered cards & pagination state
        val displayedResources: List<ResourceCardUiModel> = emptyList(),
        val isLoadingInitial: Boolean = false,
        val isLoadingMore: Boolean = false,
        val hasMore: Boolean = false,
        val errorMessage: String? = null,
        val emptyStateType: EmptyStateType? = null
    )

    sealed class ResourceBrowserEffect {
        data class LaunchViewerActivity(
            val intent: Intent,
            val docId: String?
        ) : ResourceBrowserEffect()

        data class LaunchExternalChooser(
            val chooserIntent: Intent,
            val title: String
        ) : ResourceBrowserEffect()

        data class ShareResourceSheet(
            val payload: SharePayload
        ) : ResourceBrowserEffect()

        data class NavigateToSubscription(
            val reason: String,
            val resourceId: String? = null
        ) : ResourceBrowserEffect()

        data class NavigateToLogin(
            val reason: String
        ) : ResourceBrowserEffect()

        data object NavigateBackToSubjects : ResourceBrowserEffect()

        data class ScrollToResource(
            val resourceId: String,
            val index: Int
        ) : ResourceBrowserEffect()

        data class ShowToast(
            val message: String,
            val isError: Boolean = false
        ) : ResourceBrowserEffect()
    }

    private val _uiState = MutableStateFlow(
        ResourceBrowserUiState(isOnline = networkMonitor.isOnline())
    )
    val uiState: StateFlow<ResourceBrowserUiState> = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<ResourceBrowserEffect>(extraBufferCapacity = 16)
    val effects: SharedFlow<ResourceBrowserEffect> = _effects.asSharedFlow()

    // ========================================================================
    // INTERNAL STATE & CONCURRENCY GUARDS
    // ========================================================================

    private val loadGeneration = AtomicLong(0L)
    private var activeLoadJob: Job? = null
    private var searchDebounceJob: Job? = null
    private var highlightClearJob: Job? = null

    private val activeDownloadJobs = ConcurrentHashMap<String, Job>()
    private val activeDownloadStates = ConcurrentHashMap<String, ItemDownloadState>()
    private val thumbnailByteCache = ConcurrentHashMap<String, ByteArray>()

    private var loadedNetworkDocs: List<ResourceItem> = emptyList()
    private var nextCursor: String? = null
    private var downloadedIdsCache: Set<String> = emptySet()
    private var favoriteIdsCache: Set<String> = emptySet()
    private var openingDocId: String? = null
    private var highlightedDocId: String? = null
    private var lastLaunchedViewerDocId: String? = null
    private var wasOfflineMode: Boolean = !networkMonitor.isOnline()

    init {
        observeConnectivity()
        observeAppEvents()
    }

    // ========================================================================
    // 1. INITIALIZATION & HIERARCHY SETUP (TOPICS + INSTITUTIONS FROM JSON)
    // ========================================================================

    /**
     * Initializes the browser for a `(subject, typeOrCategory)` screen,
     * optionally jumping straight into [initialTopic], [initialInstitution],
     * or an inbound deep-link [sharedDocId].
     */
    fun initialize(
        subject: String,
        typeOrCategory: String,
        initialTopic: String? = null,
        initialInstitution: String? = null,
        sharedDocId: String? = null,
        forceRefresh: Boolean = false
    ) {
        val cleanSubject = subject.trim()
        val category = ResourceRepository.normalizeCategory(typeOrCategory)
        val type = ResourceRepository.categoryToType(category)
        val normTopic = initialTopic?.trim()?.takeIf { it.isNotBlank() }
        val normInst = initialInstitution?.trim()?.takeIf { it.isNotBlank() }

        val current = _uiState.value
        val sameContext = !forceRefresh &&
            current.subject.equals(cleanSubject, ignoreCase = true) &&
            current.category == category &&
            current.selectedTopic == normTopic &&
            current.selectedInstitution == normInst &&
            (loadedNetworkDocs.isNotEmpty() || current.isTopicGridVisible)

        if (sameContext) {
            if (!sharedDocId.isNullOrBlank()) {
                consumeSharedLink(sharedDocId)
            }
            return
        }

        // Cancel superseded loads and reset list buffers
        activeLoadJob?.cancel()
        loadedNetworkDocs = emptyList()
        nextCursor = null
        openingDocId = null
        highlightedDocId = null
        wasOfflineMode = !networkMonitor.isOnline()

        _uiState.update {
            it.copy(
                subject = cleanSubject,
                type = type,
                category = category,
                pageTitle = buildPageTitle(cleanSubject, type, normTopic),
                isOnline = networkMonitor.isOnline(),
                availableTopics = emptyList(),
                selectedTopic = normTopic,
                isTopicGridVisible = false,
                availableInstitutions = emptyList(),
                selectedInstitution = normInst,
                availableYears = emptyList(),
                selectedYear = null,
                filterTab = ResourceFilterTab.ALL,
                searchQuery = "",
                displayedResources = emptyList(),
                isLoadingInitial = true,
                isLoadingMore = false,
                hasMore = false,
                errorMessage = null,
                emptyStateType = null
            )
        }

        // Refresh subscription badge state asynchronously (non-blocking)
        refreshSubscriptionState()

        viewModelScope.launch {
            // Hydrate local downloaded & favorite ID sets first
            refreshLocalPersistedSets()

            // Load dynamic Topics & Institutions from content pack JSON (+ remote getFilters)
            val topicSlugs = resourceRepository.getTopicsForPath(cleanSubject, category)
            val topicOptions = topicSlugs.map { slug ->
                TopicOption(slug = slug, label = ResourceRepository.formatSlugLabel(slug))
            }
            val institutions = resourceRepository.getInstitutionsForPath(
                subject = cleanSubject,
                typeOrCategory = category,
                includeRemoteFilters = true
            )
            val remoteFilters = resourceRepository.getAvailableFilters(cleanSubject, category)

            val showGrid = topicOptions.isNotEmpty() &&
                normTopic == null &&
                sharedDocId.isNullOrBlank()

            _uiState.update {
                it.copy(
                    availableTopics = topicOptions,
                    isTopicGridVisible = showGrid,
                    availableInstitutions = institutions,
                    availableYears = remoteFilters.years.sortedDescending(),
                    isLoadingInitial = !showGrid
                )
            }

            if (!showGrid) {
                loadResources(reset = true)
            }

            if (!sharedDocId.isNullOrBlank()) {
                consumeSharedLink(sharedDocId)
            }
        }
    }

    // ========================================================================
    // 2. TOPIC GRID NAVIGATION & SYSTEM BACK HANDLING
    // ========================================================================

    fun selectTopic(topicSlug: String) {
        val cleanSlug = topicSlug.trim().takeIf { it.isNotBlank() } ?: return
        val state = _uiState.value
        loadedNetworkDocs = emptyList()
        nextCursor = null

        _uiState.update {
            it.copy(
                selectedTopic = cleanSlug,
                isTopicGridVisible = false,
                pageTitle = buildPageTitle(state.subject, state.type, cleanSlug),
                filterTab = ResourceFilterTab.ALL,
                searchQuery = "",
                displayedResources = emptyList(),
                isLoadingInitial = true,
                errorMessage = null,
                emptyStateType = null
            )
        }
        loadResources(reset = true)
    }

    /**
     * Returns from a topic-scoped resource list back to the Topic Grid if
     * topics exist for the current `(subject, category)`.
     *
     * @return `true` if handled internally (returned to Topic Grid), or `false`
     *         if already at root and caller should pop back to Subjects.
     */
    fun backToTopics(): Boolean {
        val state = _uiState.value
        if (state.availableTopics.isNotEmpty() && state.selectedTopic != null) {
            activeLoadJob?.cancel()
            loadGeneration.incrementAndGet()
            loadedNetworkDocs = emptyList()
            nextCursor = null

            _uiState.update {
                it.copy(
                    selectedTopic = null,
                    isTopicGridVisible = true,
                    pageTitle = buildPageTitle(state.subject, state.type, null),
                    displayedResources = emptyList(),
                    isLoadingInitial = false,
                    isLoadingMore = false,
                    hasMore = false,
                    errorMessage = null,
                    emptyStateType = null
                )
            }
            return true
        }
        return false
    }

    fun onBackPressed() {
        if (!backToTopics()) {
            _effects.tryEmit(ResourceBrowserEffect.NavigateBackToSubjects)
        }
    }

    // ========================================================================
    // 3. INSTITUTION, YEAR, FILTER TAB & SEARCH CONTROLS
    // ========================================================================

    fun selectInstitution(institution: String?) {
        val norm = institution?.trim()?.takeIf { it.isNotBlank() }
        if (_uiState.value.selectedInstitution == norm) return

        loadedNetworkDocs = emptyList()
        nextCursor = null
        _uiState.update {
            it.copy(
                selectedInstitution = norm,
                isTopicGridVisible = false,
                displayedResources = emptyList(),
                isLoadingInitial = true,
                errorMessage = null,
                emptyStateType = null
            )
        }
        loadResources(reset = true)
    }

    fun selectYear(year: Int?) {
        val norm = year?.takeIf { it > 0 }
        if (_uiState.value.selectedYear == norm) return

        loadedNetworkDocs = emptyList()
        nextCursor = null
        _uiState.update {
            it.copy(
                selectedYear = norm,
                isTopicGridVisible = false,
                displayedResources = emptyList(),
                isLoadingInitial = true,
                errorMessage = null,
                emptyStateType = null
            )
        }
        loadResources(reset = true)
    }

    fun clearMetadataFilters() {
        if (_uiState.value.selectedInstitution == null && _uiState.value.selectedYear == null) return
        loadedNetworkDocs = emptyList()
        nextCursor = null
        _uiState.update {
            it.copy(
                selectedInstitution = null,
                selectedYear = null,
                displayedResources = emptyList(),
                isLoadingInitial = true,
                errorMessage = null,
                emptyStateType = null
            )
        }
        loadResources(reset = true)
    }

    fun setFilterTab(tab: ResourceFilterTab) {
        if (_uiState.value.filterTab == tab) return
        _uiState.update { it.copy(filterTab = tab) }
        viewModelScope.launch {
            refreshLocalPersistedSets()
            recomputeDisplayedResources()
        }
    }

    fun onSearchQueryChanged(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
        searchDebounceJob?.cancel()
        searchDebounceJob = viewModelScope.launch {
            delay(220L)
            recomputeDisplayedResources()
        }
    }

    // ========================================================================
    // 4. PAGINATED LOADING, OFFLINE VAULT FALLBACK & THUMBNAIL HYDRATION
    // ========================================================================

    fun refresh() {
        refreshSubscriptionState()
        loadResources(reset = true)
    }

    fun loadNextPage() {
        val state = _uiState.value
        if (state.isLoadingInitial || state.isLoadingMore || !state.hasMore || nextCursor.isNullOrBlank()) {
            return
        }
        if (state.filterTab == ResourceFilterTab.DOWNLOADED || state.filterTab == ResourceFilterTab.FAVORITES) {
            return
        }
        loadResources(reset = false)
    }

    private fun loadResources(reset: Boolean) {
        val state = _uiState.value
        if (state.subject.isBlank() || state.isTopicGridVisible) return

        val gen = loadGeneration.incrementAndGet()
        activeLoadJob?.cancel()

        if (reset) {
            nextCursor = null
            _uiState.update {
                it.copy(
                    isLoadingInitial = true,
                    isLoadingMore = false,
                    errorMessage = null,
                    emptyStateType = null
                )
            }
        } else {
            _uiState.update { it.copy(isLoadingMore = true, errorMessage = null) }
        }

        activeLoadJob = viewModelScope.launch {
            refreshLocalPersistedSets()

            // Offline fast-path: render path-scoped downloaded items directly from Room vault
            if (!networkMonitor.isOnline()) {
                wasOfflineMode = true
                if (gen != loadGeneration.get()) return@launch
                loadedNetworkDocs = emptyList()
                nextCursor = null
                _uiState.update {
                    it.copy(
                        isOnline = false,
                        isLoadingInitial = false,
                        isLoadingMore = false,
                        hasMore = false,
                        errorMessage = null
                    )
                }
                recomputeDisplayedResources()
                return@launch
            }

            try {
                val page = resourceRepository.fetchResources(
                    subject = state.subject,
                    typeOrCategory = state.category,
                    cursor = if (reset) null else nextCursor,
                    filters = ResourceQueryFilters(
                        institution = state.selectedInstitution,
                        year = state.selectedYear
                    ),
                    topic = state.selectedTopic
                )

                if (gen != loadGeneration.get()) return@launch

                wasOfflineMode = false
                val combined = if (reset) {
                    page.documents
                } else {
                    loadedNetworkDocs + page.documents
                }
                loadedNetworkDocs = resourceRepository.dedupeDocuments(combined)
                nextCursor = page.cursor

                _uiState.update {
                    it.copy(
                        isOnline = true,
                        isLoadingInitial = false,
                        isLoadingMore = false,
                        hasMore = page.hasMore,
                        errorMessage = null
                    )
                }

                // Pass 1: Immediate paint with cached/vault thumbnails
                recomputeDisplayedResources()

                // Pass 2: Asynchronous encrypted thumbnail hydration
                hydrateThumbnails(page.documents)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (gen != loadGeneration.get()) return@launch
                wasOfflineMode = true
                loadedNetworkDocs = emptyList()
                nextCursor = null
                _uiState.update {
                    it.copy(
                        isLoadingInitial = false,
                        isLoadingMore = false,
                        hasMore = false,
                        errorMessage = e.message
                    )
                }
                recomputeDisplayedResources()
            }
        }
    }

    private fun hydrateThumbnails(docs: List<ResourceItem>) {
        if (docs.isEmpty()) return
        viewModelScope.launch {
            var anyUpdated = false
            for (doc in docs) {
                if (thumbnailByteCache.containsKey(doc.id)) continue

                // 1. Check already-encrypted vault thumbnail
                val existingVaultThumb = resourceRepository.getDecryptedThumbnailBytes(doc.id)
                if (existingVaultThumb != null) {
                    thumbnailByteCache[doc.id] = existingVaultThumb
                    anyUpdated = true
                    continue
                }

                // 2. If remote thumbnail URL exists and online, download & encrypt into vault
                val remoteUrl = doc.thumbnailUrl
                if (!remoteUrl.isNullOrBlank() && networkMonitor.isOnline()) {
                    if (resourceRepository.cacheEncryptedThumbnail(doc.id, remoteUrl)) {
                        resourceRepository.getDecryptedThumbnailBytes(doc.id)?.let { bytes ->
                            thumbnailByteCache[doc.id] = bytes
                            anyUpdated = true
                        }
                        continue
                    }
                }

                // 3. For downloaded local PDFs/images without a remote cover, render page-0 thumbnail
                if (doc.id in downloadedIdsCache) {
                    documentVaultManager.getOrGenerateCoverThumbnailBytes(doc.id)?.let { bytes ->
                        thumbnailByteCache[doc.id] = bytes
                        anyUpdated = true
                    }
                }
            }

            if (anyUpdated) {
                recomputeDisplayedResources()
            }
        }
    }

    // ========================================================================
    // 5. FILTERING, DEDUPLICATION & NATURAL NUMERIC SORTING PIPELINE
    // ========================================================================

    private suspend fun recomputeDisplayedResources() {
        val state = _uiState.value
        val sourceDocs: List<ResourceItem> = when {
            wasOfflineMode || !state.isOnline || state.filterTab == ResourceFilterTab.DOWNLOADED -> {
                resourceRepository.getDownloadedDocumentsForPath(
                    subject = state.subject,
                    typeOrCategory = state.category,
                    topic = state.selectedTopic,
                    institution = state.selectedInstitution
                ).let { list ->
                    val y = state.selectedYear
                    if (y != null) list.filter { it.year == y } else list
                }
            }

            state.filterTab == ResourceFilterTab.FAVORITES -> {
                resourceRepository.getFavoriteDocumentsForPath(
                    subject = state.subject,
                    typeOrCategory = state.category,
                    topic = state.selectedTopic,
                    institution = state.selectedInstitution,
                    loadedDocuments = loadedNetworkDocs
                ).let { list ->
                    val y = state.selectedYear
                    if (y != null) list.filter { it.year == y } else list
                }
            }

            else -> loadedNetworkDocs
        }

        // Case-insensitive search across title, author, institution, and tags
        val query = state.searchQuery.trim().lowercase(Locale.US)
        val searched = if (query.isEmpty()) {
            sourceDocs
        } else {
            sourceDocs.filter { doc ->
                doc.title.lowercase(Locale.US).contains(query) ||
                    (doc.author?.lowercase(Locale.US)?.contains(query) == true) ||
                    (doc.institution?.lowercase(Locale.US)?.contains(query) == true) ||
                    doc.tags.any { it.lowercase(Locale.US).contains(query) }
            }
        }

        val deduped = resourceRepository.dedupeDocuments(searched)
        val sortMode = if (state.filterTab == ResourceFilterTab.RECENT) "recent" else "alphabetical"
        val sorted = resourceRepository.sortDocuments(deduped, sortMode)

        val models = sorted.map { doc ->
            val isDownloaded = doc.id in downloadedIdsCache
            val isFav = doc.id in favoriteIdsCache
            val dlState = activeDownloadStates[doc.id] ?: ItemDownloadState.Idle
            ResourceCardUiModel(
                doc = doc,
                isDownloaded = isDownloaded,
                isFavorite = isFav,
                showPremiumBadge = doc.isPremium && !state.hasActiveSubscription,
                formattedSize = ResourceRepository.formatFileSize(doc.fileSize),
                downloadState = dlState,
                isOpening = openingDocId == doc.id,
                thumbnailBytes = thumbnailByteCache[doc.id],
                isHighlighted = highlightedDocId == doc.id
            )
        }

        val emptyType = if (models.isEmpty() && !state.isLoadingInitial) {
            when {
                query.isNotEmpty() -> EmptyStateType.SEARCH_NO_MATCH
                state.filterTab == ResourceFilterTab.DOWNLOADED -> EmptyStateType.NO_DOWNLOADED
                state.filterTab == ResourceFilterTab.FAVORITES -> EmptyStateType.NO_FAVORITES
                wasOfflineMode || !state.isOnline -> EmptyStateType.OFFLINE_EMPTY
                state.selectedInstitution != null || state.selectedYear != null -> EmptyStateType.FILTER_NO_MATCH
                else -> EmptyStateType.EMPTY_CATALOGUE
            }
        } else {
            null
        }

        _uiState.update {
            it.copy(
                displayedResources = models,
                emptyStateType = emptyType
            )
        }
    }

    // ========================================================================
    // 6. STREAMING ENCRYPTED DOWNLOAD & CANCELLATION
    // ========================================================================

    fun startDownload(doc: ResourceItem) {
        val resourceId = doc.id
        if (resourceId.isBlank() || activeDownloadJobs.containsKey(resourceId)) return

        val job = viewModelScope.launch {
            try {
                resourceRepository.downloadResource(resourceId, doc).collect { event ->
                    when (event) {
                        is DownloadProgress.Started -> {
                            activeDownloadStates[resourceId] = ItemDownloadState.Downloading(percent = 0)
                            recomputeDisplayedResources()
                        }

                        is DownloadProgress.Progress -> {
                            activeDownloadStates[resourceId] = ItemDownloadState.Downloading(
                                percent = event.percent,
                                bytesLoaded = event.bytesLoaded,
                                totalBytes = event.totalBytes
                            )
                            recomputeDisplayedResources()
                        }

                        is DownloadProgress.Completed -> {
                            activeDownloadStates.remove(resourceId)
                            activeDownloadJobs.remove(resourceId)
                            downloadedIdsCache = downloadedIdsCache + resourceId
                            resourceRepository.getDecryptedThumbnailBytes(resourceId)?.let { bytes ->
                                thumbnailByteCache[resourceId] = bytes
                            } ?: documentVaultManager.getOrGenerateCoverThumbnailBytes(resourceId)?.let { bytes ->
                                thumbnailByteCache[resourceId] = bytes
                            }
                            _effects.tryEmit(ResourceBrowserEffect.ShowToast("Downloaded \"${doc.title}\""))
                            recomputeDisplayedResources()
                        }

                        is DownloadProgress.Failed -> {
                            activeDownloadStates.remove(resourceId)
                            activeDownloadJobs.remove(resourceId)
                            recomputeDisplayedResources()
                            when {
                                event.requiresSubscription -> _effects.tryEmit(
                                    ResourceBrowserEffect.NavigateToSubscription(
                                        reason = event.reason,
                                        resourceId = resourceId
                                    )
                                )
                                event.requiresLogin -> _effects.tryEmit(
                                    ResourceBrowserEffect.NavigateToLogin(reason = event.reason)
                                )
                                else -> _effects.tryEmit(
                                    ResourceBrowserEffect.ShowToast(event.reason, isError = true)
                                )
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                activeDownloadStates.remove(resourceId)
                activeDownloadJobs.remove(resourceId)
                recomputeDisplayedResources()
                throw ce
            }
        }
        activeDownloadJobs[resourceId] = job
    }

    fun cancelDownload(resourceId: String) {
        activeDownloadJobs.remove(resourceId)?.cancel()
        activeDownloadStates.remove(resourceId)
        viewModelScope.launch {
            recomputeDisplayedResources()
            _effects.tryEmit(ResourceBrowserEffect.ShowToast("Download cancelled"))
        }
    }

    // ========================================================================
    // 7. OPEN DOCUMENT (PDF, IMAGES, OFFICE, EXTERNAL URIs & 10% PREVIEW)
    // ========================================================================

    fun openResource(doc: ResourceItem) {
        if (doc.id.isBlank() || openingDocId == doc.id) return

        viewModelScope.launch {
            openingDocId = doc.id
            recomputeDisplayedResources()

            try {
                val outcome = documentVaultManager.prepareCatalogueDocumentOpen(
                    resourceId = doc.id,
                    titleHint = doc.title,
                    fileTypeHint = doc.fileType,
                    opts = OpenOptions(autoDownloadIfMissing = true)
                )

                // If auto-downloaded on open, update downloaded IDs & cover thumbnail
                if (resourceRepository.isDownloaded(doc.id)) {
                    downloadedIdsCache = downloadedIdsCache + doc.id
                }

                when (outcome) {
                    is OpenOutcome.LaunchInternalViewer -> {
                        lastLaunchedViewerDocId = outcome.resourceId
                        _effects.tryEmit(
                            ResourceBrowserEffect.LaunchViewerActivity(
                                intent = outcome.intent,
                                docId = outcome.resourceId
                            )
                        )
                    }

                    is OpenOutcome.LaunchExternalAppChooser -> {
                        _effects.tryEmit(
                            ResourceBrowserEffect.LaunchExternalChooser(
                                chooserIntent = outcome.chooserIntent,
                                title = outcome.title
                            )
                        )
                    }

                    is OpenOutcome.SubscriptionRequired -> {
                        _effects.tryEmit(
                            ResourceBrowserEffect.NavigateToSubscription(
                                reason = outcome.message,
                                resourceId = outcome.resourceId
                            )
                        )
                    }

                    is OpenOutcome.Failed -> {
                        _effects.tryEmit(
                            ResourceBrowserEffect.ShowToast(outcome.message, isError = true)
                        )
                    }
                }
            } finally {
                openingDocId = null
                recomputeDisplayedResources()
            }
        }
    }

    /**
     * Opens an external `content://` or `file://` URI picked by the user or
     * received via Android `ACTION_VIEW` directly inside `MedvixPdfActivity`.
     */
    fun openExternalUri(uri: Uri, titleHint: String? = null, mimeTypeHint: String? = null) {
        val intent = documentVaultManager.buildExternalUriOpenIntent(
            uri = uri,
            titleHint = titleHint,
            mimeTypeHint = mimeTypeHint
        )
        lastLaunchedViewerDocId = null
        _effects.tryEmit(
            ResourceBrowserEffect.LaunchViewerActivity(intent = intent, docId = null)
        )
    }

    /**
     * Handles the `ActivityResult` returned when `MedvixPdfActivity` closes,
     * saving reading progress and routing to subscription if the user tapped
     * "Unlock Full" inside 10% preview mode.
     */
    fun onViewerActivityResult(resultCode: Int, data: Intent?) {
        viewModelScope.launch {
            val outcome = documentVaultManager.handleViewerActivityResult(
                fallbackDocId = lastLaunchedViewerDocId,
                resultCode = resultCode,
                data = data
            )
            lastLaunchedViewerDocId = null
            refreshSubscriptionState()

            if (outcome.unlockRequested) {
                _effects.tryEmit(
                    ResourceBrowserEffect.NavigateToSubscription(
                        reason = "Unlock full access to continue reading.",
                        resourceId = outcome.docId
                    )
                )
            }
        }
    }

    // ========================================================================
    // 8. FAVORITE, SHARE & DELETE CARD ACTIONS
    // ========================================================================

    fun toggleFavorite(doc: ResourceItem) {
        viewModelScope.launch {
            val added = resourceRepository.toggleFavorite(doc.id)
            favoriteIdsCache = if (added) {
                favoriteIdsCache + doc.id
            } else {
                favoriteIdsCache - doc.id
            }
            recomputeDisplayedResources()
            _effects.tryEmit(
                ResourceBrowserEffect.ShowToast(
                    if (added) "Added to favorites" else "Removed from favorites"
                )
            )
        }
    }

    fun shareResource(doc: ResourceItem) {
        val payload = resourceRepository.buildSharePayload(doc)
        _effects.tryEmit(ResourceBrowserEffect.ShareResourceSheet(payload))
    }

    fun deleteDownloadedResource(doc: ResourceItem) {
        activeDownloadJobs.remove(doc.id)?.cancel()
        activeDownloadStates.remove(doc.id)
        thumbnailByteCache.remove(doc.id)

        viewModelScope.launch {
            resourceRepository.deleteDownloadedResource(doc.id)
            downloadedIdsCache = downloadedIdsCache - doc.id
            recomputeDisplayedResources()
            _effects.tryEmit(ResourceBrowserEffect.ShowToast("Deleted from device"))
        }
    }

    // ========================================================================
    // 9. INBOUND DEEP-LINK SHARE LANDING (`?share=1&id=...`)
    // ========================================================================

    /**
     * Resolves a shared resource deep link (`https://app.medvix.co.ke/resource-browser?...&share=1&id=...`),
     * prepends it to the active catalogue, clears restrictive filters so it is
     * guaranteed visible, scrolls to it, and highlights it for 4 seconds.
     */
    fun consumeSharedLink(sharedResourceId: String) {
        val cleanId = sharedResourceId.trim()
        if (cleanId.isBlank()) return

        viewModelScope.launch {
            val sharedDoc = loadedNetworkDocs.firstOrNull { it.id == cleanId }
                ?: resourceRepository.getAllDownloadedMeta()[cleanId]
                ?: resourceRepository.fetchResourceById(cleanId)

            if (sharedDoc == null) {
                _effects.tryEmit(
                    ResourceBrowserEffect.ShowToast(
                        "Shared document could not be loaded.",
                        isError = true
                    )
                )
                return@launch
            }

            // Ensure topic grid is dismissed and filters don't hide the shared card
            val targetTopic = sharedDoc.topic ?: _uiState.value.selectedTopic
            loadedNetworkDocs = resourceRepository.dedupeDocuments(
                listOf(sharedDoc) + loadedNetworkDocs
            )
            highlightedDocId = sharedDoc.id

            _uiState.update {
                it.copy(
                    selectedTopic = targetTopic,
                    isTopicGridVisible = false,
                    pageTitle = buildPageTitle(it.subject, it.type, targetTopic),
                    filterTab = ResourceFilterTab.ALL,
                    searchQuery = "",
                    selectedInstitution = null,
                    selectedYear = null
                )
            }

            recomputeDisplayedResources()
            hydrateThumbnails(listOf(sharedDoc))

            val idx = _uiState.value.displayedResources.indexOfFirst { it.doc.id == sharedDoc.id }
            if (idx >= 0) {
                _effects.tryEmit(ResourceBrowserEffect.ScrollToResource(sharedDoc.id, idx))
            }
            _effects.tryEmit(ResourceBrowserEffect.ShowToast("Opened shared document"))

            highlightClearJob?.cancel()
            highlightClearJob = viewModelScope.launch {
                delay(4_000L)
                if (highlightedDocId == sharedDoc.id) {
                    highlightedDocId = null
                    recomputeDisplayedResources()
                }
            }
        }
    }

    // ========================================================================
    // 10. CONNECTIVITY, SUBSCRIPTION & CLEANUP HELPERS
    // ========================================================================

    private fun observeConnectivity() {
        viewModelScope.launch {
            networkMonitor.isOnlineFlow
                .distinctUntilChanged()
                .collect { online ->
                    val previouslyOnline = _uiState.value.isOnline
                    _uiState.update { it.copy(isOnline = online) }

                    if (!online && previouslyOnline) {
                        wasOfflineMode = true
                        refreshLocalPersistedSets()
                        recomputeDisplayedResources()
                    } else if (online && !previouslyOnline) {
                        wasOfflineMode = false
                        refreshSubscriptionState()
                        val st = _uiState.value
                        if (!st.isTopicGridVisible && st.subject.isNotBlank()) {
                            loadResources(reset = true)
                        }
                    }
                }
        }
    }

    private fun observeAppEvents() {
        viewModelScope.launch {
            appEventBus.events.collect { event ->
                val name = event::class.simpleName.orEmpty()
                if (name.contains("Subscription", ignoreCase = true) ||
                    name.contains("Billing", ignoreCase = true) ||
                    name.contains("Auth", ignoreCase = true)
                ) {
                    refreshSubscriptionState()
                }
            }
        }
    }

    fun refreshSubscriptionState() {
        viewModelScope.launch {
            val active = resourceRepository.hasActiveSubscription()
            if (_uiState.value.hasActiveSubscription != active) {
                _uiState.update { it.copy(hasActiveSubscription = active) }
                recomputeDisplayedResources()
            }
        }
    }

    private suspend fun refreshLocalPersistedSets() {
        downloadedIdsCache = resourceRepository.getAllDownloadedMeta().keys
        favoriteIdsCache = resourceRepository.getFavoriteIds()
    }

    private fun buildPageTitle(subject: String, type: String, topicSlug: String?): String {
        val typeLabel = ResourceRepository.TYPE_NAMES[type] ?: "Resources"
        val subjLabel = subject.replaceFirstChar {
            if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString()
        }
        return if (!topicSlug.isNullOrBlank()) {
            "$subjLabel — ${ResourceRepository.formatSlugLabel(topicSlug)}"
        } else if (subjLabel.isNotBlank()) {
            "$subjLabel $typeLabel"
        } else {
            typeLabel
        }
    }

    override fun onCleared() {
        activeLoadJob?.cancel()
        searchDebounceJob?.cancel()
        highlightClearJob?.cancel()
        activeDownloadJobs.values.forEach { it.cancel() }
        activeDownloadJobs.clear()
        documentVaultManager.cleanupTemporaryHandoffFiles()
        super.onCleared()
    }
}