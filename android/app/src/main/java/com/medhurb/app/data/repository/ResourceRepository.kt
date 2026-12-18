package com.medhurb.app.data.repository

import android.content.Context
import com.medhurb.app.core.events.AppEvent
import com.medhurb.app.core.events.AppEventBus
import com.medhurb.app.core.network.ConvexClient
import com.medhurb.app.core.network.NetworkMonitor
import com.medhurb.app.data.local.dao.AnalyticsDao
import com.medhurb.app.data.local.dao.FileMetaDao
import com.medhurb.app.data.local.entity.AnalyticsEntity
import com.medhurb.app.data.local.entity.FileMetaEntity
import com.medhurb.app.data.local.prefs.AppPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Collator
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * ============================================================================
 * ResourceRepository — Native Catalogue, Institution/Topic Hierarchy & Vault
 * ============================================================================
 * Replaces `content.js` and the data/persistence/share layer of
 * `resource-browser.js` in the 100% native Android architecture.
 *
 * Connected Dependencies (Batches 1–5):
 *  - [ConvexClient]: Public catalogue, manifest, filter, and signed R2 URL RPCs.
 *  - [NetworkMonitor]: Online/offline checks and offline-fallback signaling.
 *  - [BillingRepository]: Active subscription / free-trial entitlement checks
 *    for premium downloads, 10% preview gating, and display-only badges.
 *  - [AppPreferences]: Encrypted auth token retrieval for signed R2 URLs.
 *  - [QuestionRepository]: Android Keystore AES-256-GCM encryption for `.mvx`
 *    resource/thumbnail files and encrypted Room metadata records.
 *  - [FileMetaDao] & [AnalyticsDao]: Persistent Room index for offline vault
 *    files, thumbnails, downloaded document metadata, and favorites.
 *  - [AppEventBus]: Emits completion signals for cooldown-respecting review prompts.
 */
class ResourceRepository(
    private val context: Context,
    private val convexClient: ConvexClient,
    private val networkMonitor: NetworkMonitor,
    private val billingRepository: BillingRepository,
    private val appPreferences: AppPreferences,
    private val questionRepository: QuestionRepository,
    private val fileMetaDao: FileMetaDao,
    private val analyticsDao: AnalyticsDao,
    private val appEventBus: AppEventBus
) {

    companion object {
        const val VAULT_RESOURCES_SUBDIR = "vault/resources"
        const val VAULT_THUMBNAILS_SUBDIR = "vault/thumbnails"

        const val CACHE_HIERARCHY_MANIFEST_ID = "resource_hierarchy_manifest_v1"
        const val CACHE_DOWNLOADED_META_ID = "downloaded_resource_meta_v1"
        const val CACHE_FAVORITES_ID = "favorite_resources_v1"

        const val SHARE_ORIGIN = "https://app.medvix.co.ke"
        const val SHARE_PATH = "/resource-browser"
        const val SHARE_PARAM = "share"

        private const val PAGE_LIMIT = 20
        private const val IO_BUFFER_SIZE = 8192

        val CATEGORY_MAP: Map<String, String> = mapOf(
            "study" to "notes",
            "pastpaper" to "pastpapers",
            "textbook" to "textbooks",
            "visual" to "visual"
        )

        val TYPE_NAMES: Map<String, String> = mapOf(
            "study" to "Study Resources",
            "pastpaper" to "Past Papers",
            "textbook" to "Textbooks",
            "visual" to "Visual Concepts"
        )

        fun normalizeCategory(typeOrCategory: String): String {
            val clean = typeOrCategory.trim().lowercase(Locale.US)
            return CATEGORY_MAP[clean] ?: clean
        }

        fun categoryToType(category: String): String {
            val clean = category.trim().lowercase(Locale.US)
            return CATEGORY_MAP.entries.firstOrNull { it.value == clean }?.key ?: clean
        }

        fun formatFileSize(bytes: Long?): String {
            if (bytes == null || bytes <= 0L) return ""
            val units = arrayOf("B", "KB", "MB", "GB")
            val digitGroups = (ln(bytes.toDouble()) / ln(1024.0)).toInt().coerceIn(0, units.lastIndex)
            val value = bytes.toDouble() / 1024.0.pow(digitGroups.toDouble())
            return String.format(Locale.US, "%.1f %s", value, units[digitGroups])
        }

        fun formatSlugLabel(slug: String): String {
            return slug.trim()
                .replace("&", " & ")
                .split(Regex("[-\\s]+"))
                .filter { it.isNotBlank() }
                .joinToString(" ") { word ->
                    word.replaceFirstChar { ch ->
                        if (ch.isLowerCase()) ch.titlecase(Locale.US) else ch.toString()
                    }
                }
        }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val persistenceMutex = Mutex()

    /**
     * Session-scoped in-memory catalogue cache (`content.js` persistence contract).
     * Never written to disk so undownloaded browsing history disappears on exit.
     */
    private val catalogueCache = ConcurrentHashMap<String, CachedCataloguePage>()

    @Volatile
    private var cachedHierarchyManifest: ResourceHierarchyManifest? = null

    // ========================================================================
    // DATA MODELS
    // ========================================================================

    @Serializable
    data class ResourceItem(
        @SerialName("_id")
        val id: String,
        val title: String,
        val subject: String,
        val category: String,
        val topic: String? = null,
        val institution: String? = null,
        val author: String? = null,
        val year: Int? = null,
        val isPremium: Boolean = false,
        val fileType: String = "pdf",
        val fileSize: Long? = null,
        val description: String? = null,
        val tags: List<String> = emptyList(),
        val thumbnailUrl: String? = null,
        val r2ThumbnailKey: String? = null,
        val downloadCount: Int = 0,
        val viewCount: Int = 0,
        val version: Int = 1,
        val uploadedAt: Long? = null,
        val updatedAt: Long? = null
    )

    data class ResourceQueryFilters(
        val institution: String? = null,
        val year: Int? = null
    )

    data class ResourcePageResult(
        val documents: List<ResourceItem>,
        val cursor: String?,
        val hasMore: Boolean,
        val source: String // "network" | "cache" | "cache-fallback"
    )

    data class AvailableFiltersResult(
        val institutions: List<String> = emptyList(),
        val years: List<Int> = emptyList()
    )

    /**
     * Dynamic JSON hierarchy manifest delivered inside the content pack ZIP
     * (`subject.json` / `topics.json`), supporting both Institutions and Topics
     * per `(subject, category)` path.
     */
    @Serializable
    data class ResourceHierarchyManifest(
        // subject -> category -> list of institution names
        val institutions: Map<String, Map<String, List<String>>> = emptyMap(),
        // global fallback institutions list if declared at root of JSON
        val globalInstitutions: List<String> = emptyList(),
        // subject -> category -> list of topic slugs
        val topics: Map<String, Map<String, List<String>>> = emptyMap()
    )

    private data class CachedCataloguePage(
        val version: String?,
        val documents: List<ResourceItem>,
        val cursor: String?,
        val hasMore: Boolean,
        val filters: AvailableFiltersResult?,
        val lastFetchedMs: Long
    )

    sealed class DownloadProgress {
        data class Started(val resourceId: String) : DownloadProgress()
        data class Progress(
            val resourceId: String,
            val percent: Int,
            val bytesLoaded: Long,
            val totalBytes: Long
        ) : DownloadProgress()

        data class Completed(
            val resourceId: String,
            val vaultFilePath: String,
            val thumbnailCached: Boolean
        ) : DownloadProgress()

        data class Failed(
            val resourceId: String,
            val reason: String,
            val requiresSubscription: Boolean = false,
            val requiresLogin: Boolean = false
        ) : DownloadProgress()
    }

    data class SharePayload(
        val title: String,
        val message: String,
        val url: String,
        val clipboardText: String
    )

    // ========================================================================
    // SUBSCRIPTION & NETWORK INTEGRATION HELPERS
    // ========================================================================

    fun isOnline(): Boolean = networkMonitor.isOnline()

    suspend fun hasActiveSubscription(): Boolean {
        return runCatching { billingRepository.hasActiveSubscription() }.getOrDefault(false)
    }

    /**
     * Determines whether opening [doc] must be restricted to 10% Preview Mode.
     * Mirrors `resource-browser.js` Open handler policy (`doc.isPremium && !hasActive`).
     */
    suspend fun shouldOpenInPreviewMode(doc: ResourceItem?): Boolean {
        if (doc == null || !doc.isPremium) return false
        return !hasActiveSubscription()
    }

    // ========================================================================
    // DYNAMIC INSTITUTION & TOPIC JSON HIERARCHY (FROM CONTENT PACK JSON)
    // ========================================================================

    /**
     * Saves parsed `INSTITUTIONS` and `TOPICS` JSON extracted from the content
     * pack ZIP (`ContentPackManager`), encrypted in Room so institution and
     * topic grids work offline immediately after the first-launch sync.
     */
    suspend fun saveHierarchyManifestFromJson(rawJsonStr: String) = withContext(Dispatchers.IO) {
        val parsed = parseHierarchyManifestJson(rawJsonStr) ?: return@withContext
        cachedHierarchyManifest = parsed
        val encrypted = questionRepository.encryptVaultString(json.encodeToString(parsed))
        analyticsDao.upsert(
            AnalyticsEntity(
                id = CACHE_HIERARCHY_MANIFEST_ID,
                payloadJson = encrypted,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    fun invalidateHierarchyManifestCache() {
        cachedHierarchyManifest = null
    }

    suspend fun getHierarchyManifest(): ResourceHierarchyManifest = withContext(Dispatchers.IO) {
        cachedHierarchyManifest?.let { return@withContext it }

        val stored = runCatching { analyticsDao.getById(CACHE_HIERARCHY_MANIFEST_ID) }.getOrNull()
        val fromRoom = stored?.payloadJson?.let { raw ->
            runCatching {
                val decrypted = questionRepository.decryptVaultString(raw)
                json.decodeFromString<ResourceHierarchyManifest>(decrypted)
            }.getOrNull()
        }
        if (fromRoom != null) {
            cachedHierarchyManifest = fromRoom
            return@withContext fromRoom
        }

        // Fallback: derive topic slugs from QuestionRepository's dynamic manifest
        val qManifest = questionRepository.getManifest()
        val derivedTopics = LinkedHashMap<String, Map<String, List<String>>>()
        if (qManifest != null) {
            for ((subj, topicList) in qManifest.topics) {
                val slugs = topicList.map { it.id }.filter { it.isNotBlank() }
                if (slugs.isNotEmpty()) {
                    derivedTopics[subj] = mapOf(
                        "notes" to slugs,
                        "pastpapers" to slugs,
                        "textbooks" to slugs,
                        "visual" to slugs
                    )
                }
            }
        }
        val fallback = ResourceHierarchyManifest(topics = derivedTopics)
        cachedHierarchyManifest = fallback
        fallback
    }

    /**
     * Returns available institutions for `(subject, typeOrCategory)` from the
     * dynamic JSON manifest, optionally merged with live backend `getFilters`
     * institutions when online.
     */
    suspend fun getInstitutionsForPath(
        subject: String,
        typeOrCategory: String,
        includeRemoteFilters: Boolean = true
    ): List<String> {
        val normSubject = subject.trim().lowercase(Locale.US)
        val normCategory = normalizeCategory(typeOrCategory)
        val manifest = getHierarchyManifest()

        val fromJson = manifest.institutions[normSubject]?.get(normCategory)
            ?: manifest.institutions[subject.trim()]?.get(normCategory)
            ?: manifest.globalInstitutions

        val merged = LinkedHashSet<String>()
        fromJson.map { it.trim() }.filter { it.isNotBlank() }.forEach { merged.add(it) }

        if (includeRemoteFilters && networkMonitor.isOnline()) {
            val remote = getAvailableFilters(subject.trim(), normCategory)
            remote.institutions.map { it.trim() }.filter { it.isNotBlank() }.forEach { merged.add(it) }
        }

        return merged.toList()
    }

    /**
     * Returns available topic slugs for `(subject, typeOrCategory)` from the
     * dynamic JSON manifest (`topics.json` / `subject.json`).
     */
    suspend fun getTopicsForPath(subject: String, typeOrCategory: String): List<String> {
        val normSubject = subject.trim().lowercase(Locale.US)
        val normCategory = normalizeCategory(typeOrCategory)
        val manifest = getHierarchyManifest()

        return manifest.topics[normSubject]?.get(normCategory)
            ?: manifest.topics[subject.trim()]?.get(normCategory)
            ?: emptyList()
    }

    private fun parseHierarchyManifestJson(rawJsonStr: String): ResourceHierarchyManifest? {
        return runCatching {
            val root = JSONObject(rawJsonStr)

            // 1. Parse INSTITUTIONS (supports nested { subject: { category: [...] } }
            //    or subject-level { subject: [...] } or root array "INSTITUTIONS": [...])
            val instMap = LinkedHashMap<String, MutableMap<String, List<String>>>()
            val globalInst = mutableListOf<String>()

            val instNode = root.opt("INSTITUTIONS") ?: root.opt("institutions")
            when (instNode) {
                is JSONArray -> {
                    for (i in 0 until instNode.length()) {
                        instNode.optString(i).trim().takeIf { it.isNotBlank() }?.let { globalInst.add(it) }
                    }
                }
                is JSONObject -> {
                    for (subjKey in instNode.keys()) {
                        val normSubj = subjKey.trim().lowercase(Locale.US)
                        val subVal = instNode.opt(subjKey)
                        if (subVal is JSONArray) {
                            val list = jsonArrayToStrings(subVal)
                            val catBucket = instMap.getOrPut(normSubj) { LinkedHashMap() }
                            for (cat in listOf("notes", "pastpapers", "textbooks", "visual")) {
                                catBucket[cat] = list
                            }
                        } else if (subVal is JSONObject) {
                            val catBucket = instMap.getOrPut(normSubj) { LinkedHashMap() }
                            for (catKey in subVal.keys()) {
                                val arr = subVal.optJSONArray(catKey) ?: continue
                                catBucket[normalizeCategory(catKey)] = jsonArrayToStrings(arr)
                            }
                        }
                    }
                }
            }

            // 2. Parse TOPICS (supports `subjects[subj][cat]` from topics.json
            //    and `TOPICS[subj]` array of topic objects/strings from subject.json)
            val topicsMap = LinkedHashMap<String, MutableMap<String, List<String>>>()
            val subjectsNode = root.optJSONObject("subjects")
            if (subjectsNode != null) {
                for (subjKey in subjectsNode.keys()) {
                    val normSubj = subjKey.trim().lowercase(Locale.US)
                    val catObj = subjectsNode.optJSONObject(subjKey) ?: continue
                    val catBucket = topicsMap.getOrPut(normSubj) { LinkedHashMap() }
                    for (catKey in catObj.keys()) {
                        val arr = catObj.optJSONArray(catKey) ?: continue
                        catBucket[normalizeCategory(catKey)] = jsonArrayToStrings(arr)
                    }
                }
            } else {
                val topLevelTopics = root.optJSONObject("TOPICS") ?: root.optJSONObject("topics")
                if (topLevelTopics != null) {
                    for (subjKey in topLevelTopics.keys()) {
                        val normSubj = subjKey.trim().lowercase(Locale.US)
                        val arr = topLevelTopics.optJSONArray(subjKey) ?: continue
                        val slugs = mutableListOf<String>()
                        for (i in 0 until arr.length()) {
                            val item = arr.opt(i)
                            when (item) {
                                is String -> item.trim().takeIf { it.isNotBlank() }?.let { slugs.add(it) }
                                is JSONObject -> item.optString("id", "").trim()
                                    .takeIf { it.isNotBlank() }?.let { slugs.add(it) }
                            }
                        }
                        val catBucket = topicsMap.getOrPut(normSubj) { LinkedHashMap() }
                        for (cat in listOf("notes", "pastpapers", "textbooks", "visual")) {
                            catBucket[cat] = slugs
                        }
                    }
                }
            }

            ResourceHierarchyManifest(
                institutions = instMap,
                globalInstitutions = globalInst,
                topics = topicsMap
            )
        }.getOrNull()
    }

    private fun jsonArrayToStrings(arr: JSONArray): List<String> {
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotBlank()) out.add(s)
        }
        return out
    }

    // ========================================================================
    // CONVEX CATALOGUE QUERIES (WITH INSTITUTION, YEAR & TOPIC FILTERS)
    // ========================================================================

    /**
     * Fetches paginated resources from `resources/queries:getResources`,
     * passing [topic], [filters.institution], and [filters.year] to Convex.
     *
     * Failure Semantics (`content.js` parity):
     *  - Returns cached page if manifest version matches on first-page load.
     *  - On network error, serves `cache-fallback` if cached items exist for
     *    this exact `(subject, category, topic, institution, year)` scope;
     *    otherwise **re-throws** so the caller switches to offline vault view.
     */
    suspend fun fetchResources(
        subject: String,
        typeOrCategory: String,
        cursor: String? = null,
        filters: ResourceQueryFilters = ResourceQueryFilters(),
        topic: String? = null
    ): ResourcePageResult = withContext(Dispatchers.IO) {
        val category = normalizeCategory(typeOrCategory)
        val normTopic = topic?.trim()?.takeIf { it.isNotBlank() }
        val normInstitution = filters.institution?.trim()?.takeIf { it.isNotBlank() }
        val normYear = filters.year?.takeIf { it > 0 }
        val key = buildCacheKey(subject, category, normTopic, normInstitution, normYear)

        val isFirstPage = cursor.isNullOrBlank()

        // 1. Session cache fast-path with manifest version verification
        if (isFirstPage) {
            val cached = catalogueCache[key]
            if (cached != null && cached.documents.isNotEmpty() && networkMonitor.isOnline()) {
                val manifestVerified = runCatching {
                    val mArgs = JSONObject().apply {
                        put("subject", subject)
                        put("category", category)
                        if (normTopic != null) put("topic", normTopic)
                        if (normInstitution != null) put("institution", normInstitution)
                    }
                    val rawManifest = convexClient.query("resources/queries:getManifest", mArgs.toString())
                    val root = JSONObject(rawManifest)
                    val valObj = root.optJSONObject("value") ?: root
                    val remoteVer = valObj.opt("version")?.toString()
                    remoteVer != null && remoteVer == cached.version
                }.getOrDefault(false)

                if (manifestVerified) {
                    return@withContext ResourcePageResult(
                        documents = cached.documents,
                        cursor = cached.cursor,
                        hasMore = cached.hasMore,
                        source = "cache"
                    )
                }
            }
        }

        // 2. Network fetch with topic + institution + year filter params
        try {
            if (!networkMonitor.isOnline()) {
                throw IllegalStateException("Device is offline")
            }

            val queryArgs = JSONObject().apply {
                put("subject", subject)
                put("category", category)
                put("limit", PAGE_LIMIT)
                if (normTopic != null) put("topic", normTopic)
                if (normInstitution != null) put("institution", normInstitution)
                if (normYear != null) put("year", normYear)
                if (!cursor.isNullOrBlank()) put("cursor", cursor)
            }

            val rawResponse = convexClient.query("resources/queries:getResources", queryArgs.toString())
            val root = JSONObject(rawResponse)
            val payload = root.optJSONObject("value") ?: root

            val docsArr = payload.optJSONArray("documents") ?: JSONArray()
            val documents = ArrayList<ResourceItem>(docsArr.length())
            for (i in 0 until docsArr.length()) {
                val itemObj = docsArr.optJSONObject(i) ?: continue
                documents.add(parsePublicDoc(itemObj))
            }

            val nextCursor = payload.optString("cursor", "").takeIf { it.isNotBlank() && it != "null" }
            val hasMore = payload.optBoolean("hasMore", false)
            val manifestVersion = payload.opt("manifestVersion")?.toString()

            if (isFirstPage) {
                val prev = catalogueCache[key]
                catalogueCache[key] = CachedCataloguePage(
                    version = manifestVersion ?: prev?.version,
                    documents = documents,
                    cursor = nextCursor,
                    hasMore = hasMore,
                    filters = prev?.filters,
                    lastFetchedMs = System.currentTimeMillis()
                )
            }

            ResourcePageResult(
                documents = documents,
                cursor = nextCursor,
                hasMore = hasMore,
                source = "network"
            )
        } catch (e: Exception) {
            val cached = catalogueCache[key]
            if (cached != null && cached.documents.isNotEmpty()) {
                return@withContext ResourcePageResult(
                    documents = cached.documents,
                    cursor = cached.cursor,
                    hasMore = cached.hasMore,
                    source = "cache-fallback"
                )
            }
            throw e
        }
    }

    /**
     * Resolves a single resource by ID via public `resources/queries:getResource`
     * (used when landing from a share deep link).
     */
    suspend fun fetchResourceById(resourceId: String): ResourceItem? = withContext(Dispatchers.IO) {
        if (resourceId.isBlank() || !networkMonitor.isOnline()) return@withContext null
        runCatching {
            val args = JSONObject().apply { put("resourceId", resourceId.trim()) }
            val raw = convexClient.query("resources/queries:getResource", args.toString())
            val root = JSONObject(raw)
            val docObj = if (root.has("value") && !root.isNull("value")) {
                root.optJSONObject("value")
            } else if (root.has("_id")) {
                root
            } else {
                null
            }
            docObj?.let { parsePublicDoc(it) }
        }.getOrNull()
    }

    /**
     * Fetches category-wide available filter options (`institutions`, `years`)
     * from `resources/queries:getFilters`.
     */
    suspend fun getAvailableFilters(
        subject: String,
        typeOrCategory: String
    ): AvailableFiltersResult = withContext(Dispatchers.IO) {
        val category = normalizeCategory(typeOrCategory)
        val key = buildCacheKey(subject, category, null, null, null)
        catalogueCache[key]?.filters?.let { return@withContext it }

        if (!networkMonitor.isOnline()) {
            return@withContext AvailableFiltersResult()
        }

        runCatching {
            val args = JSONObject().apply {
                put("subject", subject)
                put("category", category)
            }
            val raw = convexClient.query("resources/queries:getFilters", args.toString())
            val root = JSONObject(raw)
            val payload = root.optJSONObject("value") ?: root

            val instArr = payload.optJSONArray("institutions") ?: JSONArray()
            val institutions = jsonArrayToStrings(instArr)

            val yearsArr = payload.optJSONArray("years") ?: JSONArray()
            val years = mutableListOf<Int>()
            for (i in 0 until yearsArr.length()) {
                val y = yearsArr.optInt(i, 0)
                if (y > 0) years.add(y)
            }

            val result = AvailableFiltersResult(institutions = institutions, years = years)
            val prev = catalogueCache[key]
            catalogueCache[key] = CachedCataloguePage(
                version = prev?.version,
                documents = prev?.documents.orEmpty(),
                cursor = prev?.cursor,
                hasMore = prev?.hasMore ?: false,
                filters = result,
                lastFetchedMs = System.currentTimeMillis()
            )
            result
        }.getOrElse { AvailableFiltersResult() }
    }

    // ========================================================================
    // STREAMING ENCRYPTED DOWNLOAD TO PRIVATE VAULT (.mvx)
    // ========================================================================

    /**
     * Downloads [doc] (or fetches metadata by [resourceId] if [doc] is null),
     * enforces subscription/trial rules for premium items, streams bytes into
     * an AES-256-GCM encrypted `.mvx` file in `filesDir/vault/resources/`,
     * caches its encrypted thumbnail, indexes in Room [FileMetaDao], persists
     * path-scoped metadata, and emits an in-app review event on completion.
     */
    fun downloadResource(
        resourceId: String,
        doc: ResourceItem? = null
    ): Flow<DownloadProgress> = flow {
        emit(DownloadProgress.Started(resourceId))

        if (!networkMonitor.isOnline()) {
            emit(DownloadProgress.Failed(resourceId, "Cannot download while offline"))
            return@flow
        }

        val resolvedDoc = doc ?: fetchResourceById(resourceId)
        if (resolvedDoc != null && resolvedDoc.isPremium && !hasActiveSubscription()) {
            emit(
                DownloadProgress.Failed(
                    resourceId = resourceId,
                    reason = "Subscription required to download this premium resource",
                    requiresSubscription = true
                )
            )
            return@flow
        }

        val token = appPreferences.getAccessToken()
        if (token.isNullOrBlank()) {
            emit(
                DownloadProgress.Failed(
                    resourceId = resourceId,
                    reason = "Please log in to download.",
                    requiresLogin = true
                )
            )
            return@flow
        }

        val resourcesDir = File(context.filesDir, VAULT_RESOURCES_SUBDIR).apply { if (!exists()) mkdirs() }
        val targetFile = File(resourcesDir, "$resourceId.mvx")
        val tempFile = File(resourcesDir, "$resourceId.mvx.tmp")

        try {
            val actionArgs = JSONObject().apply {
                put("token", token)
                put("resourceId", resourceId)
            }
            val rawAction = convexClient.action("resources/actions:getDownloadUrl", actionArgs.toString())
            val root = JSONObject(rawAction)
            val payload = root.optJSONObject("value") ?: root

            if (!payload.optBoolean("success", false)) {
                val errCode = payload.optString("error", "")
                val msg = payload.optString("message", "Download failed")
                emit(
                    DownloadProgress.Failed(
                        resourceId = resourceId,
                        reason = msg,
                        requiresSubscription = errCode == "subscription_required",
                        requiresLogin = msg.contains("token", ignoreCase = true) ||
                            msg.contains("JWT", ignoreCase = true)
                    )
                )
                return@flow
            }

            val data = payload.optJSONObject("data") ?: JSONObject()
            val downloadUrl = data.optString("downloadUrl", "")
            val thumbnailUrl = data.optString("thumbnailUrl", "")
                .ifBlank { resolvedDoc?.thumbnailUrl.orEmpty() }

            if (downloadUrl.isBlank()) {
                emit(DownloadProgress.Failed(resourceId, "Missing download URL from server"))
                return@flow
            }

            // Stream download into temp buffer/file, then encrypt to vault .mvx
            val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = true
            }

            val contentType: String
            val plainBuffer = ByteArrayOutputStream()

            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("Download failed (HTTP $code)")
                }
                contentType = conn.contentType ?: "application/octet-stream"
                val totalBytes = conn.contentLengthLong
                var loadedBytes = 0L
                var lastPct = -1

                BufferedInputStream(conn.inputStream).use { input ->
                    val chunk = ByteArray(IO_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(chunk)
                        if (read == -1) break
                        plainBuffer.write(chunk, 0, read)
                        loadedBytes += read

                        val pct = if (totalBytes > 0L) {
                            ((loadedBytes.toDouble() / totalBytes.toDouble()) * 100.0)
                                .roundToInt()
                                .coerceIn(0, 100)
                        } else {
                            -1
                        }
                        if (pct != lastPct || totalBytes <= 0L) {
                            lastPct = pct
                            emit(
                                DownloadProgress.Progress(
                                    resourceId = resourceId,
                                    percent = pct.coerceAtLeast(0),
                                    bytesLoaded = loadedBytes,
                                    totalBytes = totalBytes
                                )
                            )
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }

            val plainBytes = plainBuffer.toByteArray()
            val encryptedBytes = questionRepository.encryptVaultBytes(plainBytes)

            FileOutputStream(tempFile).use { fos ->
                fos.write(encryptedBytes)
                fos.fd.sync()
            }
            if (targetFile.exists()) targetFile.delete()
            tempFile.renameTo(targetFile)

            val ext = resolvedDoc?.fileType?.lowercase(Locale.US)?.ifBlank { "pdf" } ?: "pdf"
            fileMetaDao.upsert(
                FileMetaEntity(
                    id = "res-file:$resourceId",
                    location = targetFile.absolutePath,
                    ext = ext,
                    size = encryptedBytes.size.toLong(),
                    mimeType = contentType,
                    storedAt = System.currentTimeMillis()
                )
            )

            // Cache encrypted thumbnail if available
            val thumbCached = if (thumbnailUrl.isNotBlank()) {
                cacheEncryptedThumbnail(resourceId, thumbnailUrl)
            } else {
                false
            }

            // Persist full path-scoped metadata for offline cards & 10% preview checks
            if (resolvedDoc != null) {
                saveDownloadedMeta(resolvedDoc.copy(fileSize = plainBytes.size.toLong()))
            }

            // Signal cooldown-respecting in-app review prompt
            runCatching {
                appEventBus.emit(
                    AppEvent.ExamCompleted(
                        examId = "resource_download_$resourceId",
                        subject = resolvedDoc?.subject ?: "resource",
                        scorePercentage = 100.0
                    )
                )
            }

            emit(
                DownloadProgress.Completed(
                    resourceId = resourceId,
                    vaultFilePath = targetFile.absolutePath,
                    thumbnailCached = thumbCached
                )
            )
        } catch (ce: CancellationException) {
            runCatching { if (tempFile.exists()) tempFile.delete() }
            throw ce
        } catch (e: Exception) {
            runCatching { if (tempFile.exists()) tempFile.delete() }
            emit(DownloadProgress.Failed(resourceId, e.message ?: "Download failed"))
        }
    }.flowOn(Dispatchers.IO)

    // ========================================================================
    // ENCRYPTED VAULT FILE & THUMBNAIL ACCESS + DELETION
    // ========================================================================

    suspend fun isDownloaded(resourceId: String): Boolean = withContext(Dispatchers.IO) {
        val meta = runCatching { fileMetaDao.getById("res-file:$resourceId") }.getOrNull()
        if (meta != null && File(meta.location).exists()) return@withContext true
        File(File(context.filesDir, VAULT_RESOURCES_SUBDIR), "$resourceId.mvx").exists()
    }

    suspend fun getVaultResourceFile(resourceId: String): File? = withContext(Dispatchers.IO) {
        val meta = runCatching { fileMetaDao.getById("res-file:$resourceId") }.getOrNull()
        if (meta != null) {
            val f = File(meta.location)
            if (f.exists() && f.isFile) return@withContext f
        }
        val direct = File(File(context.filesDir, VAULT_RESOURCES_SUBDIR), "$resourceId.mvx")
        if (direct.exists() && direct.isFile) direct else null
    }

    /**
     * Decrypts a downloaded resource's `.mvx` bytes into memory (used for small
     * files/images; large PDFs stream seekably via [DocumentVaultManager]).
     */
    suspend fun readDecryptedResourceBytes(resourceId: String): ByteArray? = withContext(Dispatchers.IO) {
        val file = getVaultResourceFile(resourceId) ?: return@withContext null
        runCatching { questionRepository.decryptVaultBytes(file.readBytes()) }.getOrNull()
    }

    /**
     * Downloads and encrypts a cover thumbnail into `filesDir/vault/thumbnails/<id>.mvx`.
     */
    suspend fun cacheEncryptedThumbnail(resourceId: String, thumbnailUrl: String): Boolean =
        withContext(Dispatchers.IO) {
            if (thumbnailUrl.isBlank()) return@withContext false
            val existing = getDecryptedThumbnailBytes(resourceId)
            if (existing != null) return@withContext true
            if (!networkMonitor.isOnline()) return@withContext false

            runCatching {
                val conn = (URL(thumbnailUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15_000
                    readTimeout = 20_000
                    instanceFollowRedirects = true
                }
                val plainBytes = try {
                    if (conn.responseCode !in 200..299) return@runCatching false
                    conn.inputStream.use { it.readBytes() }
                } finally {
                    conn.disconnect()
                }
                if (plainBytes.isEmpty()) return@runCatching false

                val encrypted = questionRepository.encryptVaultBytes(plainBytes)
                val thumbDir = File(context.filesDir, VAULT_THUMBNAILS_SUBDIR).apply { if (!exists()) mkdirs() }
                val target = File(thumbDir, "$resourceId.mvx")
                target.writeBytes(encrypted)

                fileMetaDao.upsert(
                    FileMetaEntity(
                        id = "res-thumb:$resourceId",
                        location = target.absolutePath,
                        ext = "img",
                        size = encrypted.size.toLong(),
                        mimeType = "image/webp",
                        storedAt = System.currentTimeMillis()
                    )
                )
                true
            }.getOrDefault(false)
        }

    suspend fun getDecryptedThumbnailBytes(resourceId: String): ByteArray? = withContext(Dispatchers.IO) {
        val meta = runCatching { fileMetaDao.getById("res-thumb:$resourceId") }.getOrNull()
        val file = if (meta != null) {
            File(meta.location)
        } else {
            File(File(context.filesDir, VAULT_THUMBNAILS_SUBDIR), "$resourceId.mvx")
        }
        if (!file.exists() || !file.isFile) return@withContext null
        runCatching { questionRepository.decryptVaultBytes(file.readBytes()) }.getOrNull()
    }

    /**
     * Deletes the encrypted `.mvx` file, encrypted thumbnail, Room [FileMetaDao]
     * entries, and persisted downloaded metadata for [resourceId].
     */
    suspend fun deleteDownloadedResource(resourceId: String) = withContext(Dispatchers.IO) {
        val fileMeta = runCatching { fileMetaDao.getById("res-file:$resourceId") }.getOrNull()
        if (fileMeta != null) runCatching { File(fileMeta.location).delete() }
        runCatching { File(File(context.filesDir, VAULT_RESOURCES_SUBDIR), "$resourceId.mvx").delete() }
        runCatching { fileMetaDao.deleteById("res-file:$resourceId") }

        val thumbMeta = runCatching { fileMetaDao.getById("res-thumb:$resourceId") }.getOrNull()
        if (thumbMeta != null) runCatching { File(thumbMeta.location).delete() }
        runCatching { File(File(context.filesDir, VAULT_THUMBNAILS_SUBDIR), "$resourceId.mvx").delete() }
        runCatching { fileMetaDao.deleteById("res-thumb:$resourceId") }

        removeDownloadedMeta(resourceId)
    }

    // ========================================================================
    // PATH-SCOPED OFFLINE METADATA & FAVORITES (ROOM ENCRYPTED)
    // ========================================================================

    suspend fun getAllDownloadedMeta(): Map<String, ResourceItem> = withContext(Dispatchers.IO) {
        val row = runCatching { analyticsDao.getById(CACHE_DOWNLOADED_META_ID) }.getOrNull()
            ?: return@withContext emptyMap()
        runCatching {
            val decrypted = questionRepository.decryptVaultString(row.payloadJson)
            json.decodeFromString>(decrypted)
        }.getOrElse { emptyMap() }
    }

    suspend fun saveDownloadedMeta(doc: ResourceItem) = persistenceMutex.withLock {
        withContext(Dispatchers.IO) {
            val current = getAllDownloadedMeta().toMutableMap()
            current[doc.id] = doc.copy(
                topic = doc.topic?.trim()?.takeIf { it.isNotBlank() },
                institution = doc.institution?.trim()?.takeIf { it.isNotBlank() },
                updatedAt = doc.updatedAt ?: System.currentTimeMillis()
            )
            val encrypted = questionRepository.encryptVaultString(json.encodeToString(current))
            analyticsDao.upsert(
                AnalyticsEntity(
                    id = CACHE_DOWNLOADED_META_ID,
                    payloadJson = encrypted,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    suspend fun removeDownloadedMeta(resourceId: String) = persistenceMutex.withLock {
        withContext(Dispatchers.IO) {
            val current = getAllDownloadedMeta().toMutableMap()
            if (current.remove(resourceId) != null) {
                val encrypted = questionRepository.encryptVaultString(json.encodeToString(current))
                analyticsDao.upsert(
                    AnalyticsEntity(
                        id = CACHE_DOWNLOADED_META_ID,
                        payloadJson = encrypted,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    /**
     * Returns downloaded resources strictly scoped to `(subject, category)`
     * and, when non-null, [topic] and [institution].
     */
    suspend fun getDownloadedDocumentsForPath(
        subject: String,
        typeOrCategory: String,
        topic: String? = null,
        institution: String? = null
    ): List<ResourceItem> {
        val targetPath = pathKey(subject, normalizeCategory(typeOrCategory))
        val normTopic = topic?.trim()?.takeIf { it.isNotBlank() }
        val normInst = institution?.trim()?.takeIf { it.isNotBlank() }

        return getAllDownloadedMeta().values.filter { doc ->
            pathKey(doc.subject, normalizeCategory(doc.category)) == targetPath &&
                (normTopic == null || doc.topic.equals(normTopic, ignoreCase = true)) &&
                (normInst == null || doc.institution.equals(normInst, ignoreCase = true)) &&
                isDownloaded(doc.id)
        }
    }

    suspend fun getFavoriteIds(): Set<String> = withContext(Dispatchers.IO) {
        val row = runCatching { analyticsDao.getById(CACHE_FAVORITES_ID) }.getOrNull()
            ?: return@withContext emptySet()
        runCatching {
            val decrypted = questionRepository.decryptVaultString(row.payloadJson)
            json.decodeFromString<List<String>>(decrypted).toSet()
        }.getOrElse { emptySet() }
    }

    suspend fun isFavorite(resourceId: String): Boolean = resourceId in getFavoriteIds()

    suspend fun toggleFavorite(resourceId: String): Boolean = persistenceMutex.withLock {
        withContext(Dispatchers.IO) {
            val current = getFavoriteIds().toMutableSet()
            val added = if (resourceId in current) {
                current.remove(resourceId)
                false
            } else {
                current.add(resourceId)
                true
            }
            val encrypted = questionRepository.encryptVaultString(json.encodeToString(current.toList()))
            analyticsDao.upsert(
                AnalyticsEntity(
                    id = CACHE_FAVORITES_ID,
                    payloadJson = encrypted,
                    updatedAt = System.currentTimeMillis()
                )
            )
            added
        }
    }

    /**
     * Returns favorited resources scoped to `(subject, category, topic, institution)`,
     * merging currently loaded catalogue items with persisted downloaded items.
     */
    suspend fun getFavoriteDocumentsForPath(
        subject: String,
        typeOrCategory: String,
        topic: String? = null,
        institution: String? = null,
        loadedDocuments: List<ResourceItem> = emptyList()
    ): List<ResourceItem> {
        val favIds = getFavoriteIds()
        if (favIds.isEmpty()) return emptyList()

        val targetPath = pathKey(subject, normalizeCategory(typeOrCategory))
        val normTopic = topic?.trim()?.takeIf { it.isNotBlank() }
        val normInst = institution?.trim()?.takeIf { it.isNotBlank() }

        val merged = LinkedHashMap<String, ResourceItem>()
        for (doc in loadedDocuments) {
            if (doc.id in favIds) merged[doc.id] = doc
        }
        for (doc in getAllDownloadedMeta().values) {
            if (doc.id !in favIds || doc.id in merged) continue
            if (pathKey(doc.subject, normalizeCategory(doc.category)) != targetPath) continue
            if (normTopic != null && !doc.topic.equals(normTopic, ignoreCase = true)) continue
            if (normInst != null && !doc.institution.equals(normInst, ignoreCase = true)) continue
            if (isDownloaded(doc.id)) {
                merged[doc.id] = doc
            }
        }
        return merged.values.toList()
    }

    // ========================================================================
    // NATURAL NUMERIC SORTING & DEDUPLICATION (`resource-browser.js` PARITY)
    // ========================================================================

    fun dedupeDocuments(docs: List<ResourceItem>): List<ResourceItem> {
        if (docs.isEmpty()) return emptyList()
        val seen = HashSet<String>(docs.size)
        val out = ArrayList<ResourceItem>(docs.size)
        for (doc in docs) {
            if (doc.id.isNotBlank() && seen.add(doc.id)) {
                out.add(doc)
            }
        }
        return out
    }

    fun sortDocuments(docs: List<ResourceItem>, sortMode: String): List<ResourceItem> {
        if (docs.size <= 1) return docs
        return if (sortMode.equals("recent", ignoreCase = true)) {
            docs.sortedWith { a, b ->
                val ta = a.updatedAt ?: a.uploadedAt ?: 0L
                val tb = b.updatedAt ?: b.uploadedAt ?: 0L
                if (tb != ta) tb.compareTo(ta) else compareNaturalTitles(a.title, b.title)
            }
        } else {
            docs.sortedWith { a, b -> compareNaturalTitles(a.title, b.title) }
        }
    }

    /**
     * Natural numeric, locale-aware title comparison so `"Chapter 2"` sorts
     * before `"Chapter 10"`, and blank titles sort last.
     */
    fun compareNaturalTitles(a: String?, b: String?): Int {
        val ta = a?.trim().orEmpty()
        val tb = b?.trim().orEmpty()
        if (ta.isEmpty() && tb.isEmpty()) return 0
        if (ta.isEmpty()) return 1
        if (tb.isEmpty()) return -1

        val collator = Collator.getInstance(Locale.getDefault()).apply {
            strength = Collator.SECONDARY
        }
        val chunksA = splitAlphaNumericChunks(ta)
        val chunksB = splitAlphaNumericChunks(tb)
        val limit = minOf(chunksA.size, chunksB.size)

        for (i in 0 until limit) {
            val ca = chunksA[i]
            val cb = chunksB[i]
            val cmp = if (ca.first().isDigit() && cb.first().isDigit()) {
                val na = ca.toBigIntegerOrNull()
                val nb = cb.toBigIntegerOrNull()
                if (na != null && nb != null) {
                    val numCmp = na.compareTo(nb)
                    if (numCmp != 0) numCmp else ca.length.compareTo(cb.length)
                } else {
                    collator.compare(ca, cb)
                }
            } else {
                collator.compare(ca, cb)
            }
            if (cmp != 0) return cmp
        }
        return chunksA.size.compareTo(chunksB.size)
    }

    private fun splitAlphaNumericChunks(text: String): List<String> {
        val chunks = mutableListOf<String>()
        var i = 0
        while (i < text.length) {
            val start = i
            val isDigit = text[i].isDigit()
            while (i < text.length && text[i].isDigit() == isDigit) {
                i++
            }
            chunks.add(text.substring(start, i))
        }
        return chunks
    }

    // ========================================================================
    // DEEP-LINK SHARE URL & MESSAGE BUILDER (`resource-browser.js` PARITY)
    // ========================================================================

    fun buildShareUrl(doc: ResourceItem): String {
        val enc = { v: String -> URLEncoder.encode(v, "UTF-8") }
        val sb = StringBuilder("$SHARE_ORIGIN$SHARE_PATH?")
        sb.append("subject=").append(enc(doc.subject))
        sb.append("&type=").append(enc(categoryToType(doc.category)))
        if (!doc.topic.isNullOrBlank()) {
            sb.append("&topic=").append(enc(doc.topic))
        }
        if (!doc.institution.isNullOrBlank()) {
            sb.append("&institution=").append(enc(doc.institution))
        }
        sb.append("&$SHARE_PARAM=1&id=").append(enc(doc.id))
        return sb.toString()
    }

    fun buildShareMessage(doc: ResourceItem): String {
        val title = doc.title.trim().ifBlank { "this resource" }
        val subject = doc.subject.trim()
        val typeKey = categoryToType(doc.category)
        val categoryLabel = TYPE_NAMES[typeKey] ?: doc.category.trim()
        val topicName = doc.topic?.takeIf { it.isNotBlank() }?.let { formatSlugLabel(it) }.orEmpty()
        val institutionName = doc.institution?.trim().orEmpty()
        val author = doc.author?.trim().orEmpty()
        val yearStr = doc.year?.takeIf { it > 0 }?.toString().orEmpty()

        val sb = StringBuilder("Check out \"$title\" on Medvix")
        val catBit = if (categoryLabel.isNotBlank()) "a $categoryLabel document" else "a document"
        val subjBit = if (subject.isNotBlank()) " for $subject" else ""
        val instBit = if (institutionName.isNotBlank()) " ($institutionName)" else ""
        val topicBit = if (topicName.isNotBlank()) " under the $topicName topic" else ""
        sb.append(" — ").append(catBit).append(subjBit).append(instBit).append(topicBit)

        if (author.isNotBlank() && yearStr.isNotBlank()) {
            sb.append(", by ").append(author).append(" (").append(yearStr).append(")")
        } else if (author.isNotBlank()) {
            sb.append(", by ").append(author)
        } else if (yearStr.isNotBlank()) {
            sb.append(" (").append(yearStr).append(")")
        }
        sb.append(".")
        return sb.toString()
    }

    fun buildSharePayload(doc: ResourceItem): SharePayload {
        val url = buildShareUrl(doc)
        val msg = buildShareMessage(doc)
        return SharePayload(
            title = doc.title.ifBlank { "Shared document" },
            message = msg,
            url = url,
            clipboardText = "$msg\n\n$url"
        )
    }

    // ========================================================================
    // INTERNAL HELPERS
    // ========================================================================

    private fun buildCacheKey(
        subject: String,
        category: String,
        topic: String?,
        institution: String?,
        year: Int?
    ): String {
        return listOf(
            subject.trim().lowercase(Locale.US),
            category.trim().lowercase(Locale.US),
            topic?.trim()?.lowercase(Locale.US).orEmpty(),
            institution?.trim()?.lowercase(Locale.US).orEmpty(),
            year?.toString().orEmpty()
        ).joinToString("::")
    }

    private fun pathKey(subject: String, category: String): String {
        return "${subject.trim().lowercase(Locale.US)}::${category.trim().lowercase(Locale.US)}"
    }

    private fun parsePublicDoc(obj: JSONObject): ResourceItem {
        val tagsArr = obj.optJSONArray("tags") ?: JSONArray()
        val tags = jsonArrayToStrings(tagsArr)

        val yearVal = if (obj.has("year") && !obj.isNull("year")) {
            obj.optInt("year", 0).takeIf { it > 0 }
        } else {
            null
        }
        val fileSizeVal = if (obj.has("fileSize") && !obj.isNull("fileSize")) {
            obj.optLong("fileSize", 0L).takeIf { it > 0L }
        } else {
            null
        }
        val uploadedVal = if (obj.has("uploadedAt") && !obj.isNull("uploadedAt")) {
            obj.optLong("uploadedAt", 0L).takeIf { it > 0L }
        } else {
            null
        }
        val updatedVal = if (obj.has("updatedAt") && !obj.isNull("updatedAt")) {
            obj.optLong("updatedAt", 0L).takeIf { it > 0L }
        } else {
            null
        }

        return ResourceItem(
            id = obj.optString("_id", obj.optString("id", "")),
            title = obj.optString("title", "Untitled"),
            subject = obj.optString("subject", ""),
            category = obj.optString("category", ""),
            topic = obj.optString("topic", "").takeIf { it.isNotBlank() && it != "null" },
            institution = obj.optString("institution", "").takeIf { it.isNotBlank() && it != "null" },
            author = obj.optString("author", "").takeIf { it.isNotBlank() && it != "null" },
            year = yearVal,
            isPremium = obj.optBoolean("isPremium", false),
            fileType = obj.optString("fileType", "pdf").ifBlank { "pdf" },
            fileSize = fileSizeVal,
            description = obj.optString("description", "").takeIf { it.isNotBlank() && it != "null" },
            tags = tags,
            thumbnailUrl = obj.optString("thumbnailUrl", "").takeIf { it.isNotBlank() && it != "null" },
            r2ThumbnailKey = obj.optString("r2ThumbnailKey", "").takeIf { it.isNotBlank() && it != "null" },
            downloadCount = obj.optInt("downloadCount", 0),
            viewCount = obj.optInt("viewCount", 0),
            version = obj.optInt("version", 1),
            uploadedAt = uploadedVal,
            updatedAt = updatedVal
        )
    }
}