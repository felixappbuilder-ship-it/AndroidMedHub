package com.medhurb.app.data

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import com.medhurb.app.network.ConvexArgs
import com.medhurb.app.network.ConvexClient
import com.medhurb.app.service.ResourceDownloadService
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow

/**
 * Native Kotlin data, cache, offline persistence, and domain repository for
 * the Resource Browser.
 *
 * Mirrors every invariant of:
 *   - `scripts/content.js`
 *   - `scripts/resource-browser.js`
 *   - `scripts/pages/resource-browser.js`
 *   - `scripts/viewer.js`
 *
 * Bridges Capacitor's `"CapacitorStorage"` SharedPreferences so existing
 * favorites, auth tokens, dark theme, subscription state, and downloaded
 * metadata stay synchronized between WebView and Native Kotlin, and delegates
 * downloads to [ResourceDownloadService] so transfers continue even if the
 * user leaves the screen or closes the app.
 */
object ResourceRepository {

    // ── Constants (Exact parity with resource-browser.js & content.js) ───────

    const val SHARE_PARAM = "share"
    const val SHARE_ORIGIN = "https://app.medvix.co.ke"
    const val SHARE_PATH = "/resource-browser"
    const val TOPICS_URL = "https://app.medvix.co.ke/topics.json"

    private const val CAPACITOR_PREFS_NAME = "CapacitorStorage"
    private const val FAVORITES_KEY = "favorite_resources"
    private const val DOWNLOADED_META_KEY = "downloaded_resource_meta"
    private const val DOWNLOAD_MANIFEST_KEY = "download_manifest_v2"

    private val CATEGORY_MAP = mapOf(
        "study" to "notes",
        "pastpaper" to "pastpapers",
        "textbook" to "textbooks",
        "visual" to "visual"
    )

    private val TYPE_NAMES = mapOf(
        "study" to "Study Resources",
        "pastpaper" to "Past Papers",
        "textbook" to "Textbooks",
        "visual" to "Visual Concepts"
    )

    // Synchronizes read-modify-write JSON operations when multiple background
    // download threads complete concurrently.
    private val storageLock = Any()

    // ── Session-Only In-Memory Catalogue Cache (Lost on process exit) ────────
    // Undownloaded catalogue items are NEVER persisted to disk.

    private data class SessionCacheEntry(
        val version: String?,
        val documents: List<ResourceDoc>,
        val cursor: String?,
        val hasMore: Boolean,
        val lastFetchedMs: Long
    )

    private val sessionCatalogueCache = ConcurrentHashMap<String, SessionCacheEntry>()
    private val thumbIoExecutor: ExecutorService = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "Medvix-ThumbCache").apply { isDaemon = true }
    }

    // ── Canonical Document Model (Matches _toPublicDoc in content.js) ────────

    data class ResourceDoc(
        val id: String,
        val title: String,
        val subject: String,
        val category: String,
        val topic: String?,
        val author: String,
        val year: String,
        val isPremium: Boolean,
        val fileType: String,
        val fileSize: Long,
        val description: String,
        val tags: List<String>,
        val thumbnailUrl: String?,
        val r2ThumbnailKey: String?,
        val downloadCount: Long,
        val viewCount: Long,
        val version: Int,
        val uploadedAt: Long,
        val updatedAt: Long
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("_id", id)
            put("title", title)
            put("subject", subject)
            put("category", category)
            put("topic", topic ?: JSONObject.NULL)
            put("author", author)
            put("year", year)
            put("isPremium", isPremium)
            put("fileType", fileType)
            put("fileSize", fileSize)
            put("description", description)
            put("tags", JSONArray(tags))
            put("thumbnailUrl", thumbnailUrl ?: JSONObject.NULL)
            put("r2ThumbnailKey", r2ThumbnailKey ?: JSONObject.NULL)
            put("downloadCount", downloadCount)
            put("viewCount", viewCount)
            put("version", version)
            put("uploadedAt", uploadedAt)
            put("updatedAt", updatedAt)
        }

        companion object {
            @JvmStatic
            fun fromJson(obj: JSONObject): ResourceDoc {
                val rawTopic = if (obj.isNull("topic")) "" else obj.optString("topic", "").trim()
                val tagsList = mutableListOf<String>()
                val tagsArr = obj.optJSONArray("tags")
                if (tagsArr != null) {
                    for (i in 0 until tagsArr.length()) {
                        val t = tagsArr.optString(i, "").trim()
                        if (t.isNotEmpty()) tagsList.add(t)
                    }
                }
                val rawThumb = if (obj.isNull("thumbnailUrl")) "" else obj.optString("thumbnailUrl", "").trim()
                val rawR2Key = if (obj.isNull("r2ThumbnailKey")) "" else obj.optString("r2ThumbnailKey", "").trim()
                val rawYear = when {
                    obj.isNull("year") -> ""
                    else -> obj.opt("year")?.toString()?.takeIf { it != "null" }?.trim() ?: ""
                }

                return ResourceDoc(
                    id = obj.optString("_id", ""),
                    title = obj.optString("title", ""),
                    subject = obj.optString("subject", ""),
                    category = obj.optString("category", ""),
                    topic = rawTopic.takeIf { it.isNotEmpty() },
                    author = if (obj.isNull("author")) "" else obj.optString("author", ""),
                    year = rawYear,
                    isPremium = obj.optBoolean("isPremium", false),
                    fileType = if (obj.isNull("fileType")) "pdf" else obj.optString("fileType", "pdf").ifBlank { "pdf" },
                    fileSize = obj.optLong("fileSize", 0L),
                    description = if (obj.isNull("description")) "" else obj.optString("description", ""),
                    tags = tagsList,
                    thumbnailUrl = rawThumb.takeIf { it.isNotEmpty() },
                    r2ThumbnailKey = rawR2Key.takeIf { it.isNotEmpty() },
                    downloadCount = obj.optLong("downloadCount", 0L),
                    viewCount = obj.optLong("viewCount", 0L),
                    version = obj.optInt("version", 1),
                    uploadedAt = obj.optLong("uploadedAt", 0L),
                    updatedAt = obj.optLong("updatedAt", 0L)
                )
            }
        }
    }

    data class ResourcePage(
        val documents: List<ResourceDoc>,
        val cursor: String?,
        val hasMore: Boolean,
        val source: String // "network" | "cache" | "cache-fallback"
    )

    data class SharedDeepLink(
        val subject: String,
        val type: String,
        val topic: String?,
        val id: String
    )

    enum class DownloadErrorKind {
        AUTH_EXPIRED,
        SUBSCRIPTION_REQUIRED,
        NETWORK_OR_SERVER
    }

    interface ResourceDownloadListener {
        fun onProgress(percent: Int, bytesLoaded: Long, totalBytes: Long)
        fun onComplete(doc: ResourceDoc, localFile: File, thumbnailCached: Boolean)
        fun onError(kind: DownloadErrorKind, message: String)
    }

    // ── Route, Category & Topic Formatting Helpers ───────────────────────────

    @JvmStatic
    fun mapTypeToCategory(typeOrCategory: String): String {
        val key = typeOrCategory.trim().lowercase(Locale.US)
        return CATEGORY_MAP[key] ?: typeOrCategory.trim()
    }

    @JvmStatic
    fun mapCategoryToType(category: String): String {
        val norm = category.trim().lowercase(Locale.US)
        for ((type, cat) in CATEGORY_MAP) {
            if (cat == norm) return type
        }
        return category.trim()
    }

    @JvmStatic
    fun getTypeDisplayName(typeOrCategory: String): String {
        val key = typeOrCategory.trim().lowercase(Locale.US)
        return TYPE_NAMES[key]
            ?: TYPE_NAMES[mapCategoryToType(key)]
            ?: "Resources"
    }

    /**
     * Exact port of `_formatTopicName(slug)`:
     *   "abdomen&pelvis"          -> "Abdomen & Pelvis"
     *   "intro-anatomy"           -> "Intro Anatomy"
     *   "carbohydrate-metabolism" -> "Carbohydrate Metabolism"
     */
    @JvmStatic
    fun formatTopicName(slug: String?): String {
        if (slug.isNullOrBlank()) return ""
        return slug
            .replace("&", " & ")
            .split(Regex("[-\\s]+"))
            .filter { it.isNotEmpty() }
            .joinToString(" ") { word ->
                word.replaceFirstChar { ch ->
                    if (ch.isLowerCase()) ch.titlecase(Locale.US) else ch.toString()
                }
            }
    }

    @JvmStatic
    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val sizes = arrayOf("B", "KB", "MB", "GB")
        val i = floor(ln(bytes.toDouble()) / ln(1024.0)).toInt().coerceIn(0, sizes.lastIndex)
        val value = bytes.toDouble() / 1024.0.pow(i.toDouble())
        return String.format(Locale.US, "%.1f %s", value, sizes[i])
    }

    private fun pathKey(subject: String?, category: String?): String {
        val s = (subject ?: "").trim().lowercase(Locale.US)
        val c = (category ?: "").trim().lowercase(Locale.US)
        return "$s::$c"
    }

    private fun cacheKey(subject: String, category: String, topic: String?): String {
        return if (!topic.isNullOrBlank()) "${subject}_${category}_$topic" else "${subject}_$category"
    }

    // ── SharedPreferences (CapacitorStorage) Bridge ──────────────────────────

    private fun prefs(context: Context): SharedPreferences {
        return context.applicationContext.getSharedPreferences(CAPACITOR_PREFS_NAME, Context.MODE_PRIVATE)
    }

    @JvmStatic
    fun getAuthToken(context: Context): String? {
        val p = prefs(context)
        val candidateKeys = listOf("auth_token", "token", "medvix_token", "session_token", "jwt")
        for (k in candidateKeys) {
            val raw = p.getString(k, null)?.trim()
            if (!raw.isNullOrEmpty() && raw != "null" && raw != "undefined") {
                return raw.removeSurrounding("\"")
            }
        }
        return null
    }

    @JvmStatic
    fun clearAuthToken(context: Context) {
        prefs(context).edit()
            .remove("auth_token")
            .remove("token")
            .remove("medvix_token")
            .remove("session_token")
            .apply()
    }

    @JvmStatic
    fun isDarkTheme(context: Context): Boolean {
        val p = prefs(context)
        val themeStr = p.getString("theme", null)?.trim()?.lowercase(Locale.US)?.removeSurrounding("\"")
        if (themeStr == "dark") return true
        if (themeStr == "light") return false
        return p.getBoolean("dark_theme", false)
    }

    @JvmStatic
    fun toggleTheme(context: Context): Boolean {
        val nextDark = !isDarkTheme(context)
        prefs(context).edit()
            .putString("theme", if (nextDark) "dark" else "light")
            .putBoolean("dark_theme", nextDark)
            .apply()
        return nextDark
    }

    @JvmStatic
    fun isOnline(context: Context): Boolean {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            @Suppress("DEPRECATION")
            cm.activeNetworkInfo?.isConnected == true
        }
    }

    // ── Subscription State (Cached + Background Refresh) ─────────────────────

    @JvmStatic
    fun getCachedSubscriptionActive(context: Context): Boolean {
        val p = prefs(context)
        if (p.getBoolean("has_active_subscription", false)) return true

        val rawSub = p.getString("subscription_state", null)
            ?: p.getString("subscription_cache", null)
            ?: p.getString("medvix_subscription", null)
        if (!rawSub.isNullOrBlank()) {
            try {
                val json = JSONObject(rawSub)
                if (json.optBoolean("hasAccess", false) || json.optBoolean("isActive", false)) {
                    val expiresAt = json.optLong("expiresAt", 0L)
                    if (expiresAt == 0L || expiresAt > System.currentTimeMillis()) {
                        return true
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return false
    }

    @JvmStatic
    fun refreshSubscriptionStateAsync(
        context: Context,
        onUpdated: ((Boolean) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        val token = getAuthToken(appCtx)
        if (token.isNullOrBlank()) {
            onUpdated?.invoke(getCachedSubscriptionActive(appCtx))
            return
        }

        val args = ConvexArgs.create().put("token", token).build()
        ConvexClient.queryObject(
            "subscriptions/queries:getSubscriptionStatus",
            args,
            object : ConvexClient.Callback<JSONObject?> {
                override fun onSuccess(result: JSONObject?) {
                    if (result != null) {
                        val active = result.optBoolean("hasAccess", false) ||
                            result.optBoolean("isActive", false) ||
                            result.optString("status", "").equals("active", ignoreCase = true) ||
                            result.optString("status", "").equals("trialing", ignoreCase = true)
                        prefs(appCtx).edit()
                            .putBoolean("has_active_subscription", active)
                            .putString("subscription_state", result.toString())
                            .apply()
                        onUpdated?.invoke(active)
                    } else {
                        onUpdated?.invoke(getCachedSubscriptionActive(appCtx))
                    }
                }

                override fun onError(error: Throwable) {
                    // Swallow error & preserve last known value (mirrors refreshSubscriptionState)
                    onUpdated?.invoke(getCachedSubscriptionActive(appCtx))
                }
            }
        )
    }

    // ── Favorites Persistence ────────────────────────────────────────────────

    @JvmStatic
    fun getFavorites(context: Context): MutableList<String> {
        synchronized(storageLock) {
            val raw = prefs(context).getString(FAVORITES_KEY, null) ?: return mutableListOf()
            return try {
                val arr = JSONArray(raw)
                val list = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val id = arr.optString(i, "").trim()
                    if (id.isNotEmpty()) list.add(id)
                }
                list
            } catch (_: Throwable) {
                mutableListOf()
            }
        }
    }

    @JvmStatic
    fun isFavorite(context: Context, resourceId: String): Boolean {
        return getFavorites(context).contains(resourceId)
    }

    @JvmStatic
    fun toggleFavorite(context: Context, resourceId: String): Boolean {
        synchronized(storageLock) {
            val list = getFavorites(context)
            val idx = list.indexOf(resourceId)
            val nowFav = if (idx >= 0) {
                list.removeAt(idx)
                false
            } else {
                list.add(resourceId)
                true
            }
            prefs(context).edit()
                .putString(FAVORITES_KEY, JSONArray(list).toString())
                .commit()
            return nowFav
        }
    }

    // ── Downloaded Files, Manifest & Full Public Metadata Persistence ────────

    @JvmStatic
    fun getResourcesDirectory(context: Context): File {
        return File(context.applicationContext.filesDir, "medvix_resources").apply { mkdirs() }
    }

    @JvmStatic
    fun getThumbnailsDirectory(context: Context): File {
        return File(context.applicationContext.filesDir, "medvix_thumbs").apply { mkdirs() }
    }

    @JvmStatic
    fun getLocalDocumentFile(context: Context, resourceId: String, fileTypeHint: String? = null): File? {
        val dir = getResourcesDirectory(context)
        if (!fileTypeHint.isNullOrBlank()) {
            val ext = fileTypeHint.trim().lowercase(Locale.US).removePrefix(".")
            val exact = File(dir, "$resourceId.$ext")
            if (exact.exists() && exact.length() > 0L) return exact
        }
        val matches = dir.listFiles { f ->
            f.isFile && !f.name.endsWith(".part") && f.nameWithoutExtension == resourceId && f.length() > 0L
        }
        if (!matches.isNullOrEmpty()) {
            return matches.first()
        }
        // Fallback check against recorded localPath in manifest
        val manifestEntry = synchronized(storageLock) {
            getDownloadManifestJson(context).optJSONObject(resourceId)
        }
        val recordedPath = manifestEntry?.optString("localPath", "")?.takeIf { it.isNotBlank() }
        if (recordedPath != null) {
            val f = File(recordedPath)
            if (f.exists() && !f.name.endsWith(".part") && f.length() > 0L) return f
        }
        return null
    }

    @JvmStatic
    fun getLocalThumbnailFile(context: Context, resourceId: String): File? {
        val file = File(getThumbnailsDirectory(context), "$resourceId.img")
        return if (file.exists() && file.length() > 0L) file else null
    }

    private fun getDownloadManifestJson(context: Context): JSONObject {
        val raw = prefs(context).getString(DOWNLOAD_MANIFEST_KEY, null) ?: return JSONObject()
        return try {
            JSONObject(raw)
        } catch (_: Throwable) {
            JSONObject()
        }
    }

    private fun setDownloadManifestJson(context: Context, manifest: JSONObject) {
        prefs(context).edit().putString(DOWNLOAD_MANIFEST_KEY, manifest.toString()).commit()
    }

    private fun getDownloadedMetaJson(context: Context): JSONObject {
        val raw = prefs(context).getString(DOWNLOADED_META_KEY, null) ?: return JSONObject()
        return try {
            JSONObject(raw)
        } catch (_: Throwable) {
            JSONObject()
        }
    }

    private fun setDownloadedMetaJson(context: Context, meta: JSONObject) {
        prefs(context).edit().putString(DOWNLOADED_META_KEY, meta.toString()).commit()
    }

    @JvmStatic
    fun isDownloaded(context: Context, resourceId: String): Boolean {
        if (isDownloading(resourceId)) return false
        val localFile = getLocalDocumentFile(context, resourceId)
        if (localFile != null) return true

        // Self-heal stale manifest entry if file was removed externally
        synchronized(storageLock) {
            val manifest = getDownloadManifestJson(context)
            if (manifest.has(resourceId)) {
                manifest.remove(resourceId)
                setDownloadManifestJson(context, manifest)
                val meta = getDownloadedMetaJson(context)
                meta.remove(resourceId)
                setDownloadedMetaJson(context, meta)
            }
        }
        return false
    }

    @JvmStatic
    fun saveDownloadedMeta(context: Context, doc: ResourceDoc) {
        synchronized(storageLock) {
            val metaMap = getDownloadedMetaJson(context)
            metaMap.put(doc.id, doc.toJson())
            setDownloadedMetaJson(context, metaMap)
        }
    }

    /**
     * Canonical atomic commit point called by [ResourceDownloadService] (and direct
     * download helpers) once a document and its thumbnail have finished writing to disk.
     */
    @JvmStatic
    fun recordCompletedDownload(
        context: Context,
        doc: ResourceDoc,
        localFile: File,
        byteSize: Long,
        mimeType: String,
        thumbnailCached: Boolean
    ) {
        synchronized(storageLock) {
            val manifest = getDownloadManifestJson(context)
            manifest.put(doc.id, JSONObject().apply {
                put("downloadedAt", System.currentTimeMillis())
                put("size", byteSize)
                put("mime", mimeType)
                put("thumbnailDownloaded", thumbnailCached)
                put("localPath", localFile.absolutePath)
            })
            setDownloadManifestJson(context, manifest)

            val metaMap = getDownloadedMetaJson(context)
            metaMap.put(doc.id, doc.toJson())
            setDownloadedMetaJson(context, metaMap)
        }
    }

    @JvmStatic
    fun deleteDownloadedResource(context: Context, resourceId: String) {
        cancelBackgroundDownload(context, resourceId)
        getLocalDocumentFile(context, resourceId)?.delete()
        File(getResourcesDirectory(context), "$resourceId.part").delete()
        getLocalThumbnailFile(context, resourceId)?.delete()

        synchronized(storageLock) {
            val manifest = getDownloadManifestJson(context)
            manifest.remove(resourceId)
            setDownloadManifestJson(context, manifest)

            val metaMap = getDownloadedMetaJson(context)
            metaMap.remove(resourceId)
            setDownloadedMetaJson(context, metaMap)
        }
    }

    /**
     * Returns downloaded documents strictly scoped to [subject] + [category]
     * and (when [currentTopic] != null) matching [currentTopic].
     */
    @JvmStatic
    fun getDownloadedDocuments(
        context: Context,
        subject: String,
        category: String,
        currentTopic: String?
    ): List<ResourceDoc> {
        val metaSnapshot: JSONObject
        val manifestSnapshot: JSONObject
        synchronized(storageLock) {
            metaSnapshot = JSONObject(getDownloadedMetaJson(context).toString())
            manifestSnapshot = JSONObject(getDownloadManifestJson(context).toString())
        }

        val targetPath = pathKey(subject, category)
        val normFilterTopic = currentTopic?.trim()?.takeIf { it.isNotEmpty() }

        val results = mutableListOf<ResourceDoc>()
        val keys = metaSnapshot.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val obj = metaSnapshot.optJSONObject(id) ?: continue
            val doc = ResourceDoc.fromJson(obj)
            if (doc.id.isBlank()) continue
            if (!manifestSnapshot.has(doc.id) && getLocalDocumentFile(context, doc.id, doc.fileType) == null) {
                continue
            }
            if (pathKey(doc.subject, doc.category) != targetPath) continue
            if (normFilterTopic != null && (doc.topic?.trim() ?: "") != normFilterTopic) continue
            results.add(doc)
        }
        return results
    }

    /**
     * Returns favorite documents scoped to [subject] + [category] + [currentTopic],
     * reading both from currently loaded [loadedDocs] and persisted downloaded metadata
     * so favorites from later pages are visible even when only page 1 is loaded.
     */
    @JvmStatic
    fun getFavoriteDocuments(
        context: Context,
        subject: String,
        category: String,
        currentTopic: String?,
        loadedDocs: List<ResourceDoc>
    ): List<ResourceDoc> {
        val favs = getFavorites(context)
        if (favs.isEmpty()) return emptyList()
        val favSet = favs.toSet()
        val targetPath = pathKey(subject, category)
        val normFilterTopic = currentTopic?.trim()?.takeIf { it.isNotEmpty() }

        val merged = LinkedHashMap<String, ResourceDoc>()

        // Source 1: currently loaded catalogue docs (already path & topic scoped)
        for (doc in loadedDocs) {
            if (doc.id in favSet) {
                merged[doc.id] = doc
            }
        }

        // Source 2: persisted downloaded metadata (path & topic scoped)
        val metaSnapshot: JSONObject
        val manifestSnapshot: JSONObject
        synchronized(storageLock) {
            metaSnapshot = JSONObject(getDownloadedMetaJson(context).toString())
            manifestSnapshot = JSONObject(getDownloadManifestJson(context).toString())
        }

        val keys = metaSnapshot.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            if (id !in favSet || merged.containsKey(id)) continue
            if (!manifestSnapshot.has(id) && getLocalDocumentFile(context, id) == null) continue
            val obj = metaSnapshot.optJSONObject(id) ?: continue
            val doc = ResourceDoc.fromJson(obj)
            if (pathKey(doc.subject, doc.category) != targetPath) continue
            if (normFilterTopic != null && (doc.topic?.trim() ?: "") != normFilterTopic) continue
            merged[doc.id] = doc
        }

        return merged.values.toList()
    }

    // ── Filtering, Deduplication & Natural Title Sorting ─────────────────────

    @JvmStatic
    fun filterDocuments(
        context: Context,
        loadedDocs: List<ResourceDoc>,
        filterType: String,
        searchTerm: String,
        subject: String,
        category: String,
        currentTopic: String?
    ): List<ResourceDoc> {
        val base: List<ResourceDoc> = when (filterType) {
            "favorites" -> getFavoriteDocuments(context, subject, category, currentTopic, loadedDocs)
            "downloaded" -> getDownloadedDocuments(context, subject, category, currentTopic)
            "recent" -> loadedDocs.toList()
            else -> loadedDocs
        }

        val trimmed = searchTerm.trim()
        if (trimmed.isEmpty()) return base

        val needle = trimmed.lowercase(Locale.US)
        return base.filter { it.title.lowercase(Locale.US).contains(needle) }
    }

    @JvmStatic
    fun dedupeDocuments(docs: List<ResourceDoc>): List<ResourceDoc> {
        if (docs.isEmpty()) return emptyList()
        val seen = HashSet<String>(docs.size)
        val out = ArrayList<ResourceDoc>(docs.size)
        for (doc in docs) {
            if (doc.id.isBlank()) continue
            if (seen.add(doc.id)) {
                out.add(doc)
            }
        }
        return out
    }

    @JvmStatic
    fun sortDocuments(docs: List<ResourceDoc>, sortMode: String): List<ResourceDoc> {
        if (docs.size <= 1) return docs.toList()
        return if (sortMode == "recent") {
            docs.sortedWith { a, b ->
                val ta = if (a.updatedAt > 0L) a.updatedAt else a.uploadedAt
                val tb = if (b.updatedAt > 0L) b.updatedAt else b.uploadedAt
                val timeCmp = tb.compareTo(ta)
                if (timeCmp != 0) timeCmp else compareNaturalTitles(a.title, b.title)
            }
        } else {
            docs.sortedWith { a, b -> compareNaturalTitles(a.title, b.title) }
        }
    }

    /**
     * Natural numeric + case-insensitive title comparator so "Chapter 2" precedes "Chapter 10",
     * and blank titles sort last.
     */
    @JvmStatic
    fun compareNaturalTitles(rawA: String?, rawB: String?): Int {
        val a = (rawA ?: "").trim()
        val b = (rawB ?: "").trim()
        if (a.isEmpty() && b.isEmpty()) return 0
        if (a.isEmpty()) return 1
        if (b.isEmpty()) return -1

        var i = 0
        var j = 0
        val lenA = a.length
        val lenB = b.length

        while (i < lenA && j < lenB) {
            val cA = a[i]
            val cB = b[j]

            if (cA.isDigit() && cB.isDigit()) {
                var endA = i
                while (endA < lenA && a[endA].isDigit()) endA++
                var endB = j
                while (endB < lenB && b[endB].isDigit()) endB++

                val numStrA = a.substring(i, endA).trimStart('0')
                val numStrB = b.substring(j, endB).trimStart('0')

                if (numStrA.length != numStrB.length) {
                    return numStrA.length.compareTo(numStrB.length)
                }
                val numCmp = numStrA.compareTo(numStrB)
                if (numCmp != 0) return numCmp

                i = endA
                j = endB
            } else {
                val lowerA = cA.lowercaseChar()
                val lowerB = cB.lowercaseChar()
                if (lowerA != lowerB) {
                    return lowerA.compareTo(lowerB)
                }
                i++
                j++
            }
        }
        return lenA.compareTo(lenB)
    }

    // ── Network & Session-Cache Queries (via ConvexClient) ───────────────────

    @JvmStatic
    fun fetchResources(
        subject: String,
        category: String,
        cursor: String?,
        topic: String?,
        forceRefresh: Boolean,
        callback: ConvexClient.Callback<ResourcePage>
    ): ConvexClient.RequestHandle {
        val normTopic = topic?.trim()?.takeIf { it.isNotEmpty() }
        val isFirstPage = cursor.isNullOrBlank()
        val key = cacheKey(subject, category, normTopic)

        // 1. Validate session cache against manifest version on first page
        if (isFirstPage && !forceRefresh) {
            val cached = sessionCatalogueCache[key]
            if (cached != null && cached.documents.isNotEmpty()) {
                val manifestArgs = ConvexArgs.create()
                    .put("subject", subject)
                    .put("category", category)
                    .putIfNotNull("topic", normTopic)
                    .build()

                return ConvexClient.queryObject(
                    "resources/queries:getManifest",
                    manifestArgs,
                    object : ConvexClient.Callback<JSONObject?> {
                        override fun onSuccess(result: JSONObject?) {
                            val remoteVer = result?.opt("version")?.toString()
                            if (remoteVer != null && remoteVer == cached.version) {
                                callback.onSuccess(
                                    ResourcePage(
                                        documents = cached.documents,
                                        cursor = cached.cursor,
                                        hasMore = cached.hasMore,
                                        source = "cache"
                                    )
                                )
                            } else {
                                fetchResourcesFromNetwork(
                                    subject, category, cursor, normTopic, isFirstPage, key, callback
                                )
                            }
                        }

                        override fun onError(error: Throwable) {
                            fetchResourcesFromNetwork(
                                subject, category, cursor, normTopic, isFirstPage, key, callback
                            )
                        }
                    }
                )
            }
        }

        return fetchResourcesFromNetwork(subject, category, cursor, normTopic, isFirstPage, key, callback)
    }

    private fun fetchResourcesFromNetwork(
        subject: String,
        category: String,
        cursor: String?,
        normTopic: String?,
        isFirstPage: Boolean,
        key: String,
        callback: ConvexClient.Callback<ResourcePage>
    ): ConvexClient.RequestHandle {
        val args = ConvexArgs.create()
            .put("subject", subject)
            .put("category", category)
            .put("limit", 20)
            .putIfNotNull("topic", normTopic)
            .putIfNotNull("cursor", cursor)
            .build()

        return ConvexClient.queryObject(
            "resources/queries:getResources",
            args,
            object : ConvexClient.Callback<JSONObject?> {
                override fun onSuccess(result: JSONObject?) {
                    if (result == null) {
                        callback.onError(IllegalStateException("Empty response from getResources"))
                        return
                    }
                    val arr = result.optJSONArray("documents") ?: JSONArray()
                    val docs = ArrayList<ResourceDoc>(arr.length())
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        docs.add(ResourceDoc.fromJson(obj))
                    }

                    val nextCursor = if (result.isNull("cursor")) null
                    else result.optString("cursor", "").takeIf { it.isNotEmpty() }
                    val hasMore = result.optBoolean("hasMore", false)
                    val manifestVersion = result.opt("manifestVersion")?.toString()

                    if (isFirstPage) {
                        sessionCatalogueCache[key] = SessionCacheEntry(
                            version = manifestVersion,
                            documents = docs,
                            cursor = nextCursor,
                            hasMore = hasMore,
                            lastFetchedMs = System.currentTimeMillis()
                        )
                    }

                    callback.onSuccess(
                        ResourcePage(
                            documents = docs,
                            cursor = nextCursor,
                            hasMore = hasMore,
                            source = "network"
                        )
                    )
                }

                override fun onError(error: Throwable) {
                    val cached = sessionCatalogueCache[key]
                    if (isFirstPage && cached != null && cached.documents.isNotEmpty()) {
                        callback.onSuccess(
                            ResourcePage(
                                documents = cached.documents,
                                cursor = cached.cursor,
                                hasMore = cached.hasMore,
                                source = "cache-fallback"
                            )
                        )
                    } else {
                        callback.onError(error)
                    }
                }
            }
        )
    }

    @JvmStatic
    fun fetchResourceById(
        resourceId: String,
        callback: ConvexClient.Callback<ResourceDoc?>
    ): ConvexClient.RequestHandle {
        val args = ConvexArgs.create().put("resourceId", resourceId).build()
        return ConvexClient.queryObject(
            "resources/queries:getResource",
            args,
            object : ConvexClient.Callback<JSONObject?> {
                override fun onSuccess(result: JSONObject?) {
                    callback.onSuccess(result?.let { ResourceDoc.fromJson(it) })
                }

                override fun onError(error: Throwable) {
                    callback.onError(error)
                }
            }
        )
    }

    /**
     * Loads `topics.json` (with local disk fallback for offline topic browsing)
     * and returns the topic slugs for [subject] + [category].
     */
    @JvmStatic
    fun fetchTopicsForCategory(
        context: Context,
        subject: String,
        category: String,
        callback: ConvexClient.Callback<List<String>>
    ): ConvexClient.RequestHandle {
        val appCtx = context.applicationContext
        val diskCache = File(appCtx.filesDir, "medvix_cache/topics.json")

        return ConvexClient.httpGetText(
            TOPICS_URL,
            object : ConvexClient.Callback<String> {
                override fun onSuccess(result: String) {
                    try {
                        diskCache.parentFile?.mkdirs()
                        diskCache.writeText(result, StandardCharsets.UTF_8)
                    } catch (_: Throwable) {
                    }
                    callback.onSuccess(parseTopicsFromJson(result, subject, category))
                }

                override fun onError(error: Throwable) {
                    if (diskCache.exists()) {
                        try {
                            val cachedText = diskCache.readText(StandardCharsets.UTF_8)
                            callback.onSuccess(parseTopicsFromJson(cachedText, subject, category))
                            return
                        } catch (_: Throwable) {
                        }
                    }
                    callback.onSuccess(emptyList())
                }
            }
        )
    }

    private fun parseTopicsFromJson(jsonText: String, subject: String, category: String): List<String> {
        return try {
            val root = JSONObject(jsonText)
            val arr = root.optJSONObject("subjects")
                ?.optJSONObject(subject)
                ?.optJSONArray(category)
                ?: return emptyList()

            val list = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val slug = arr.optString(i, "").trim()
                if (slug.isNotEmpty()) list.add(slug)
            }
            list
        } catch (_: Throwable) {
            emptyList()
        }
    }

    // ── Background Download Orchestration (Survives Page Exit & App Close) ───

    /**
     * Enqueues [doc] into [ResourceDownloadService] so it continues downloading
     * even if the user navigates away or closes the app.
     *
     * @return `true` if queued with a valid auth token; `false` if auth token is missing.
     */
    @JvmStatic
    fun startBackgroundDownload(context: Context, doc: ResourceDoc): Boolean {
        val appCtx = context.applicationContext
        val token = getAuthToken(appCtx) ?: return false
        if (token.isBlank()) return false
        ResourceDownloadService.enqueue(appCtx, doc, token)
        return true
    }

    @JvmStatic
    fun cancelBackgroundDownload(context: Context, resourceId: String) {
        ResourceDownloadService.cancel(context.applicationContext, resourceId)
    }

    @JvmStatic
    fun isDownloading(resourceId: String): Boolean {
        return ResourceDownloadService.isDownloading(resourceId)
    }

    @JvmStatic
    fun getDownloadProgress(resourceId: String): ResourceDownloadService.DownloadProgress? {
        return ResourceDownloadService.getProgress(resourceId)
    }

    /**
     * Direct in-process download helper (kept for callers needing an isolated
     * [ConvexClient.RequestHandle] rather than the foreground notification service).
     */
    @JvmStatic
    fun downloadResource(
        context: Context,
        doc: ResourceDoc,
        listener: ResourceDownloadListener
    ): ConvexClient.RequestHandle {
        val appCtx = context.applicationContext
        val token = getAuthToken(appCtx)
        if (token.isNullOrBlank()) {
            listener.onError(DownloadErrorKind.AUTH_EXPIRED, "Please log in again.")
            return ConvexClient.RequestHandle()
        }

        val masterHandle = ConvexClient.RequestHandle()
        val actionArgs = ConvexArgs.create()
            .put("token", token)
            .put("resourceId", doc.id)
            .build()

        ConvexClient.actionObject(
            "resources/actions:getDownloadUrl",
            actionArgs,
            object : ConvexClient.Callback<JSONObject?> {
                override fun onSuccess(result: JSONObject?) {
                    if (masterHandle.isCancelled()) return
                    if (result == null) {
                        listener.onError(DownloadErrorKind.NETWORK_OR_SERVER, "Empty download response")
                        return
                    }

                    if (!result.optBoolean("success", false)) {
                        val errCode = result.optString("error", "")
                        val msg = result.optString("message", "Download failed")
                        when {
                            errCode == "subscription_required" ->
                                listener.onError(DownloadErrorKind.SUBSCRIPTION_REQUIRED, msg)
                            msg.contains("token", ignoreCase = true) || msg.contains("JWT", ignoreCase = true) ->
                                listener.onError(DownloadErrorKind.AUTH_EXPIRED, "Session expired. Please log in again.")
                            else ->
                                listener.onError(DownloadErrorKind.NETWORK_OR_SERVER, msg)
                        }
                        return
                    }

                    val data = result.optJSONObject("data")
                    val downloadUrl = data?.optString("downloadUrl", "") ?: ""
                    if (downloadUrl.isBlank()) {
                        listener.onError(DownloadErrorKind.NETWORK_OR_SERVER, "Missing signed download URL")
                        return
                    }

                    val signedThumbUrl = data?.let {
                        if (it.isNull("thumbnailUrl")) null
                        else it.optString("thumbnailUrl", "").takeIf { u -> u.isNotBlank() }
                    } ?: doc.thumbnailUrl

                    val ext = doc.fileType.trim().lowercase(Locale.US).removePrefix(".").ifEmpty { "pdf" }
                    val targetFile = File(getResourcesDirectory(appCtx), "${doc.id}.$ext")

                    val fileHandle = ConvexClient.downloadFile(
                        downloadUrl,
                        targetFile,
                        object : ConvexClient.FileDownloadCallback {
                            override fun onProgress(percent: Int, bytesLoaded: Long, totalBytes: Long) {
                                if (!masterHandle.isCancelled()) {
                                    listener.onProgress(percent, bytesLoaded, totalBytes)
                                }
                            }

                            override fun onSuccess(file: File, byteSize: Long, mimeType: String) {
                                if (masterHandle.isCancelled()) return
                                thumbIoExecutor.execute {
                                    val thumbCached = if (!signedThumbUrl.isNullOrBlank()) {
                                        cacheThumbnailSync(appCtx, doc.id, signedThumbUrl) != null
                                    } else {
                                        getLocalThumbnailFile(appCtx, doc.id) != null
                                    }

                                    recordCompletedDownload(
                                        context = appCtx,
                                        doc = doc,
                                        localFile = file,
                                        byteSize = byteSize,
                                        mimeType = mimeType,
                                        thumbnailCached = thumbCached
                                    )

                                    listener.onComplete(doc, file, thumbCached)
                                }
                            }

                            override fun onError(error: Throwable) {
                                if (!masterHandle.isCancelled()) {
                                    listener.onError(
                                        DownloadErrorKind.NETWORK_OR_SERVER,
                                        error.message ?: "Download failed"
                                    )
                                }
                            }
                        }
                    )

                    if (masterHandle.isCancelled()) {
                        fileHandle.cancel()
                    }
                }

                override fun onError(error: Throwable) {
                    if (masterHandle.isCancelled()) return
                    val msg = error.message ?: "Download failed"
                    val kind = if (msg.contains("token", ignoreCase = true) || msg.contains("JWT", ignoreCase = true)) {
                        DownloadErrorKind.AUTH_EXPIRED
                    } else {
                        DownloadErrorKind.NETWORK_OR_SERVER
                    }
                    listener.onError(kind, msg)
                }
            }
        )

        return masterHandle
    }

    @JvmStatic
    fun cacheThumbnailSync(context: Context, resourceId: String, thumbnailUrl: String): File? {
        return try {
            val dest = File(getThumbnailsDirectory(context), "$resourceId.img")
            if (dest.exists() && dest.length() > 0L) return dest

            val conn = (URL(thumbnailUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = true
            }
            try {
                if (conn.responseCode !in 200..299) return null
                conn.inputStream.use { input ->
                    FileOutputStream(dest).use { output -> input.copyTo(output) }
                }
                if (dest.length() > 0L) dest else {
                    dest.delete()
                    null
                }
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
            null
        }
    }

    // ── Share Link & Message Formatting (Exact parity with resource-browser.js) ─

    @JvmStatic
    fun buildShareUrl(doc: ResourceDoc): String {
        val sb = StringBuilder(SHARE_ORIGIN).append(SHARE_PATH)
        sb.append("?subject=").append(urlEncode(doc.subject))
        sb.append("&type=").append(urlEncode(mapCategoryToType(doc.category)))
        if (!doc.topic.isNullOrBlank()) {
            sb.append("&topic=").append(urlEncode(doc.topic))
        }
        sb.append("&").append(SHARE_PARAM).append("=1")
        sb.append("&id=").append(urlEncode(doc.id))
        return sb.toString()
    }

    @JvmStatic
    fun buildShareMessage(doc: ResourceDoc): String {
        val title = doc.title.trim().ifEmpty { "this resource" }
        val subject = doc.subject.trim()
        val typeKey = mapCategoryToType(doc.category)
        val categoryLabel = TYPE_NAMES[typeKey] ?: doc.category.trim()
        val topicName = if (!doc.topic.isNullOrBlank()) formatTopicName(doc.topic) else ""
        val author = doc.author.trim()
        val year = doc.year.trim()

        val sb = StringBuilder("Check out \"").append(title).append("\" on Medvix")
        val categoryBit = if (categoryLabel.isNotEmpty()) "a $categoryLabel document" else "a document"
        val subjectBit = if (subject.isNotEmpty()) " for $subject" else ""
        val topicBit = if (topicName.isNotEmpty()) " under the $topicName topic" else ""
        sb.append(" — ").append(categoryBit).append(subjectBit).append(topicBit)

        when {
            author.isNotEmpty() && year.isNotEmpty() -> sb.append(", by ").append(author).append(" (").append(year).append(")")
            author.isNotEmpty() -> sb.append(", by ").append(author)
            year.isNotEmpty() -> sb.append(" (").append(year).append(")")
        }
        sb.append(".")
        return sb.toString()
    }

    @JvmStatic
    fun parseShareDeepLink(uri: Uri?): SharedDeepLink? {
        if (uri == null) return null
        if (uri.getQueryParameter(SHARE_PARAM) != "1") return null
        val id = uri.getQueryParameter("id")?.trim().orEmpty()
        val subject = uri.getQueryParameter("subject")?.trim().orEmpty()
        val type = uri.getQueryParameter("type")?.trim().orEmpty()
        if (id.isEmpty() || subject.isEmpty() || type.isEmpty()) return null
        val topic = uri.getQueryParameter("topic")?.trim()?.takeIf { it.isNotEmpty() }
        return SharedDeepLink(subject = subject, type = type, topic = topic, id = id)
    }

    private fun urlEncode(value: String): String {
        return try {
            URLEncoder.encode(value, StandardCharsets.UTF_8.name())
        } catch (_: Throwable) {
            value
        }
    }
}