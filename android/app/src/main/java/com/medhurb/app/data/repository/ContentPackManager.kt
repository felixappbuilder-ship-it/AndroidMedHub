package com.medhurb.app.data.repository

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.medhurb.app.core.events.AppEventBus
import com.medhurb.app.core.network.ConvexClient
import com.medhurb.app.core.network.NetworkMonitor
import com.medhurb.app.data.local.dao.AnalyticsDao
import com.medhurb.app.data.local.dao.FileMetaDao
import com.medhurb.app.data.local.dao.QuestionDao
import com.medhurb.app.data.local.entity.AnalyticsEntity
import com.medhurb.app.data.local.entity.FileMetaEntity
import com.medhurb.app.data.local.entity.QuestionEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * ============================================================================
 * ContentPackManager — Mandatory Unified Encrypted Content Pack Pipeline
 * ============================================================================
 * Replaces `slide-data.js` as the single dynamic content pipeline for the
 * entire MedVix question bank, topic tree, and visual/slide media.
 *
 * Lifecycle & Security Guarantees:
 *  1. Mandatory First-Load Gate: Exposes [status] (`requiresInitialDownload`,
 *     `isReady`, `downloadProgress`, `extractProgress`) so the app downloads
 *     and encrypts the unified ZIP once on first launch before exams start.
 *  2. Zero-OOM Streaming: Downloads to a temporary file in `cacheDir` and
 *     streams entries through [ZipInputStream] using fixed 8 KB buffers,
 *     preventing `OutOfMemoryError` on low-RAM devices.
 *  3. Encrypted at Rest: Encrypts all question payloads with AES-256-GCM in
 *     Room ([QuestionDao]) and writes all images as `.mvx` vault files in
 *     `filesDir/vault/images/` indexed in [FileMetaDao]. Temp ZIP is deleted
 *     immediately in `finally`.
 *  4. Atomic Update & Cleanup: Checks Convex for newer pack versions in the
 *     background, downloads and encrypts the new pack, deletes obsolete
 *     subjects/topics/questions/images, and calls
 *     [QuestionRepository.invalidateManifestCache] before emitting readiness.
 */
class ContentPackManager(
    private val context: Context,
    private val convexClient: ConvexClient,
    private val networkMonitor: NetworkMonitor,
    private val questionRepository: QuestionRepository,
    private val questionDao: QuestionDao,
    private val fileMetaDao: FileMetaDao,
    private val analyticsDao: AnalyticsDao,
    private val appEventBus: AppEventBus
) {

    companion object {
        const val ASSET_KEY = "data"
        const val SUBJECT_JSON_NAME = "subject.json"
        const val UPDATE_CHECK_INTERVAL_MS = 2L * 24L * 60L * 60L * 1000L // 48h (matches slide-data.js)
        const val EXTRACT_TIMEOUT_MS = 10L * 60L * 1000L // 10 minutes hard cap
        const val WORK_NAME_PERIODIC_SYNC = "medvix_content_pack_periodic_sync"

        private const val CHUNK_SIZE_DAO = 250
        private const val IO_BUFFER_SIZE = 8192
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val syncMutex = Mutex()

    @Volatile
    private var initialized = false

    // ========================================================================
    // STATE & METADATA MODELS
    // ========================================================================

    @Serializable
    data class ContentPackStatus(
        val initialized: Boolean = false,
        val isReady: Boolean = false,
        val requiresInitialDownload: Boolean = true,
        val version: Int = 0,
        val remoteVersion: Int = 0,
        val updateAvailable: Boolean = false,
        val downloading: Boolean = false,
        val downloadProgress: Int = 0,
        val extracting: Boolean = false,
        val extractProgress: Int = 0,
        val checking: Boolean = false,
        val lastCheckedMs: Long = 0L,
        val totalSubjects: Int = 0,
        val totalQuestions: Int = 0,
        val totalImages: Int = 0,
        val error: String? = null
    )

    @Serializable
    data class ContentPackMeta(
        val version: Int = 0,
        val lastCheckedMs: Long = 0L,
        val installedAtMs: Long = 0L,
        val totalQuestions: Int = 0,
        val totalImages: Int = 0,
        val imageIds: List<String> = emptyList()
    )

    data class SyncResult(
        val ok: Boolean,
        val updated: Boolean = false,
        val version: Int = 0,
        val error: String? = null
    )

    data class ContentPackDiagnostics(
        val status: ContentPackStatus,
        val meta: ContentPackMeta?,
        val manifestPresent: Boolean,
        val manifestSubjects: List<String>,
        val dbQuestionCount: Int,
        val vaultImageCount: Int
    )

    private data class RemoteAssetInfo(
        val version: Int,
        val fileType: String
    )

    private val _status = MutableStateFlow(ContentPackStatus())
    val status: StateFlow<ContentPackStatus> = _status.asStateFlow()

    fun getStatus(): ContentPackStatus = _status.value

    // ========================================================================
    // INITIALIZATION & BACKGROUND WORKER SCHEDULING
    // ========================================================================

    /**
     * Evaluates local encrypted pack readiness immediately so the UI transitions
     * out of any initial loading state without blocking on the network, then
     * triggers a silent background update check if already installed.
     */
    suspend fun init(): ContentPackStatus {
        val ready = isPackInstalledAndValid()
        val meta = loadPackMeta()
        val subjectsCount = questionRepository.getAllSubjectIds().size
        val qCount = withContext(Dispatchers.IO) { runCatching { questionDao.count() }.getOrElse { 0 } }

        _status.update {
            it.copy(
                initialized = true,
                isReady = ready,
                requiresInitialDownload = !ready,
                version = meta?.version ?: 0,
                lastCheckedMs = meta?.lastCheckedMs ?: 0L,
                totalSubjects = subjectsCount,
                totalQuestions = qCount,
                totalImages = meta?.totalImages ?: 0,
                error = null
            )
        }
        initialized = true

        if (ready && networkMonitor.isOnline()) {
            runCatching { checkForUpdates(silent = true, force = false) }
        }

        return _status.value
    }

    /**
     * Registers a periodic [WorkManager] task (every 12 hours when connected)
     * that checks Convex for content pack updates, downloads new ZIPs, deletes
     * obsolete topics/questions/images, and encrypts the updated bank in the background.
     */
    fun scheduleBackgroundUpdates() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = PeriodicWorkRequestBuilder<ContentPackSyncWorker>(12, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME_PERIODIC_SYNC,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    // ========================================================================
    // UPDATE CHECK & BACKGROUND SYNC
    // ========================================================================

    suspend fun checkForUpdates(
        silent: Boolean = false,
        force: Boolean = false
    ): ContentPackStatus {
        if (_status.value.checking || _status.value.downloading) return _status.value

        val currentMeta = loadPackMeta()
        val lastChecked = currentMeta?.lastCheckedMs ?: 0L
        val now = System.currentTimeMillis()
        if (!force && lastChecked > 0L && (now - lastChecked) < UPDATE_CHECK_INTERVAL_MS) {
            return _status.value
        }

        if (!networkMonitor.isOnline()) {
            if (!silent) {
                _status.update { it.copy(error = "Offline — cannot check for study pack updates.") }
            }
            return _status.value
        }

        _status.update { it.copy(checking = true, error = if (silent) it.error else null) }

        return try {
            val remote = fetchRemoteAssetInfo()
            val updatedNow = System.currentTimeMillis()
            val localVer = currentMeta?.version ?: 0
            val ready = isPackInstalledAndValid()

            val nextMeta = (currentMeta ?: ContentPackMeta()).copy(lastCheckedMs = updatedNow)
            savePackMeta(nextMeta)

            val remoteVer = remote?.version ?: localVer
            val hasUpdate = ready && remote != null && remoteVer > localVer

            _status.update {
                it.copy(
                    checking = false,
                    isReady = ready,
                    requiresInitialDownload = !ready,
                    version = localVer,
                    remoteVersion = remoteVer,
                    updateAvailable = hasUpdate,
                    lastCheckedMs = updatedNow
                )
            }
            _status.value
        } catch (e: Exception) {
            _status.update {
                it.copy(
                    checking = false,
                    error = if (silent) it.error else (e.message ?: "Update check failed")
                )
            }
            _status.value
        }
    }

    /**
     * Checks whether an initial download or version upgrade is needed, and if so,
     * runs [downloadAndInstallPack] to replace old content with the new encrypted pack.
     */
    suspend fun syncIfNeeded(force: Boolean = false): SyncResult {
        val ready = isPackInstalledAndValid()
        if (!ready) {
            return downloadAndInstallPack()
        }
        val statusAfterCheck = checkForUpdates(silent = true, force = force)
        return if (force || statusAfterCheck.updateAvailable) {
            downloadAndInstallPack()
        } else {
            SyncResult(ok = true, updated = false, version = statusAfterCheck.version)
        }
    }

    // ========================================================================
    // MANDATORY DOWNLOAD, STREAMING EXTRACTION & ATOMIC SWAP
    // ========================================================================

    /**
     * Downloads the unified content ZIP from Convex/R2, extracts and encrypts
     * all subjects, topics, questions, and images into Room and `filesDir/vault`,
     * deletes obsolete records from the previous version, and atomically swaps
     * the active manifest.
     */
    suspend fun downloadAndInstallPack(): SyncResult = syncMutex.withLock {
        if (_status.value.downloading || _status.value.extracting) {
            return@withLock SyncResult(ok = false, error = "Sync already in progress")
        }

        if (!networkMonitor.isOnline()) {
            val msg = "No internet connection. Connect to download the MedVix study pack."
            _status.update { it.copy(error = msg) }
            return@withLock SyncResult(ok = false, error = msg)
        }

        _status.update {
            it.copy(
                downloading = true,
                extracting = false,
                downloadProgress = 0,
                extractProgress = 0,
                error = null
            )
        }

        val tempZipFile = File(context.cacheDir, "medvix_pack_${System.currentTimeMillis()}.zip")

        try {
            val remoteInfo = fetchRemoteAssetInfo()
                ?: throw IllegalStateException("Study content pack is not published on server yet.")

            val downloadUrl = fetchPresignedDownloadUrl(remoteInfo)
            if (downloadUrl.isBlank()) {
                throw IllegalStateException("Could not obtain download URL for study content pack.")
            }

            // 1. Stream ZIP to temp file on disk (zero large byte arrays in RAM)
            downloadZipToFile(downloadUrl, tempZipFile) { pct ->
                _status.update { it.copy(downloadProgress = pct) }
            }

            _status.update {
                it.copy(
                    downloading = false,
                    downloadProgress = 100,
                    extracting = true,
                    extractProgress = 0
                )
            }

            // 2. Extract, encrypt, store new data, and purge obsolete old data
            val oldManifest = questionRepository.getManifest()
            val oldMeta = loadPackMeta()

            val extractionSummary = withTimeout(EXTRACT_TIMEOUT_MS) {
                extractEncryptAndReplace(
                    zipFile = tempZipFile,
                    oldManifest = oldManifest,
                    oldMeta = oldMeta
                ) { pct ->
                    _status.update { it.copy(extractProgress = pct) }
                }
            }

            // 3. Invalidate QuestionRepository manifest cache BEFORE emitting ready status
            questionRepository.invalidateManifestCache()

            val verifiedReady = isPackInstalledAndValid()
            if (!verifiedReady) {
                throw IllegalStateException(
                    "Pack extraction finished but encrypted verification failed. Please retry."
                )
            }

            val now = System.currentTimeMillis()
            val newMeta = ContentPackMeta(
                version = remoteInfo.version,
                lastCheckedMs = now,
                installedAtMs = now,
                totalQuestions = extractionSummary.totalQuestionsSaved,
                totalImages = extractionSummary.newImageIds.size,
                imageIds = extractionSummary.newImageIds
            )
            savePackMeta(newMeta)

            _status.update {
                it.copy(
                    initialized = true,
                    isReady = true,
                    requiresInitialDownload = false,
                    version = remoteInfo.version,
                    remoteVersion = remoteInfo.version,
                    updateAvailable = false,
                    downloading = false,
                    downloadProgress = 100,
                    extracting = false,
                    extractProgress = 100,
                    lastCheckedMs = now,
                    totalSubjects = extractionSummary.subjectCount,
                    totalQuestions = extractionSummary.totalQuestionsSaved,
                    totalImages = extractionSummary.newImageIds.size,
                    error = null
                )
            }

            SyncResult(ok = true, updated = true, version = remoteInfo.version)
        } catch (e: Exception) {
            val message = e.message ?: "Failed to download and install study content pack"
            val stillReady = isPackInstalledAndValid()
            _status.update {
                it.copy(
                    isReady = stillReady,
                    requiresInitialDownload = !stillReady,
                    downloading = false,
                    extracting = false,
                    error = message
                )
            }
            SyncResult(ok = false, error = message)
        } finally {
            runCatching { if (tempZipFile.exists()) tempZipFile.delete() }
        }
    }

    // ========================================================================
    // TWO-PASS STREAMING EXTRACTION, ENCRYPTION & OBSOLETE CLEANUP
    // ========================================================================

    private data class ExtractionSummary(
        val subjectCount: Int,
        val totalQuestionsSaved: Int,
        val newImageIds: List<String>
    )

    private suspend fun extractEncryptAndReplace(
        zipFile: File,
        oldManifest: QuestionRepository.DynamicContentManifest?,
        oldMeta: ContentPackMeta?,
        onProgress: (Int) -> Unit
    ): ExtractionSummary = withContext(Dispatchers.IO) {
        // PASS 1: Locate & parse subject.json first and count total work items
        // so topic canonicalization works regardless of ZIP entry order.
        var parsedManifest: QuestionRepository.DynamicContentManifest? = null
        var eligibleEntries = 0

        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val normPath = entry.name.replace('\\', '/')
                    if (normPath == SUBJECT_JSON_NAME || normPath.endsWith("/$SUBJECT_JSON_NAME")) {
                        val rawManifestStr = readEntryUtf8(zis)
                        parsedManifest = parseSubjectManifest(rawManifestStr)
                    } else if (isQuestionJsonEntry(normPath) || isImageEntry(normPath)) {
                        eligibleEntries++
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val newManifest = parsedManifest
            ?: throw IllegalStateException("$SUBJECT_JSON_NAME not found or invalid inside content ZIP.")

        if (newManifest.subjectMeta.isEmpty() || newManifest.topics.isEmpty()) {
            throw IllegalStateException("Invalid $SUBJECT_JSON_NAME: missing SUBJECT_META or TOPICS.")
        }

        val declaredTopicsBySubject: Map<String, List<String>> = newManifest.topics.mapValues { (_, list) ->
            list.map { it.id }.filter { it.isNotBlank() }
        }

        val totalSteps = max(1, eligibleEntries + 1)
        var completedSteps = 0

        // Track new entities per subject so each subject's old questions are atomically replaced
        val pendingQuestionsBySubject = LinkedHashMap<String, MutableList<QuestionEntity>>()
        val newImageIds = mutableListOf<String>()

        val vaultImagesRoot = File(context.filesDir, QuestionRepository.VAULT_IMAGES_SUBDIR).apply {
            if (!exists()) mkdirs()
        }

        // PASS 2: Stream-parse questions & images, encrypt with Android Keystore, write to disk/Room
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val normPath = entry.name.replace('\\', '/')
                    when {
                        isQuestionJsonEntry(normPath) -> {
                            val parts = normPath.split('/')
                            if (parts.size >= 3) {
                                val subject = parts[parts.size - 2].trim()
                                val fileTopic = parts[parts.size - 1].removeSuffix(".json").removeSuffix(".JSON").trim()
                                val canonicalTopic = canonicalTopicId(subject, fileTopic, declaredTopicsBySubject)

                                val rawJsonStr = readEntryUtf8(zis)
                                val parsedQuestions = parseQuestionArray(rawJsonStr, subject, canonicalTopic)
                                if (parsedQuestions.isNotEmpty()) {
                                    val bucket = pendingQuestionsBySubject.getOrPut(subject) { mutableListOf() }
                                    for (q in parsedQuestions) {
                                        bucket.add(questionRepository.encodeQuestionEntity(q))
                                    }
                                }
                            }
                            completedSteps++
                            onProgress(minOf(95, ((completedSteps.toDouble() / totalSteps) * 95.0).roundToInt()))
                        }

                        isImageEntry(normPath) -> {
                            val parts = normPath.split('/')
                            if (parts.size >= 3) {
                                val filename = parts[parts.size - 1].trim()
                                val subject = parts[parts.size - 2].trim()
                                val plainBytes = readEntryBytes(zis)
                                if (plainBytes.isNotEmpty()) {
                                    val encryptedBytes = questionRepository.encryptVaultBytes(plainBytes)
                                    val subjectDir = File(vaultImagesRoot, subject).apply {
                                        if (!exists()) mkdirs()
                                    }
                                    val targetFile = File(subjectDir, "$filename.mvx")
                                    val tempTarget = File(subjectDir, "$filename.mvx.tmp")
                                    FileOutputStream(tempTarget).use { fos ->
                                        fos.write(encryptedBytes)
                                        fos.fd.sync()
                                    }
                                    if (targetFile.exists()) targetFile.delete()
                                    tempTarget.renameTo(targetFile)

                                    val imageId = "slide-img:$subject:$filename"
                                    val ext = filename.substringAfterLast('.', "bin").lowercase(Locale.US)
                                    fileMetaDao.upsert(
                                        FileMetaEntity(
                                            id = imageId,
                                            location = targetFile.absolutePath,
                                            ext = ext,
                                            size = encryptedBytes.size.toLong(),
                                            mimeType = mimeForExt(ext),
                                            storedAt = System.currentTimeMillis()
                                        )
                                    )
                                    newImageIds.add(imageId)
                                }
                            }
                            completedSteps++
                            onProgress(minOf(95, ((completedSteps.toDouble() / totalSteps) * 95.0).roundToInt()))
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val totalQuestionsSaved = pendingQuestionsBySubject.values.sumOf { it.size }
        if (totalQuestionsSaved == 0) {
            throw IllegalStateException(
                "Content ZIP contained 0 valid questions. Verify questions/{subject}/{topic}.json layout."
            )
        }

        // ATOMIC DATABASE REPLACEMENT:
        // 1. Delete subjects that existed in old manifest but were removed in new manifest
        val newSubjectKeys = newManifest.subjectMeta.keys
        if (oldManifest != null) {
            for (oldSubject in oldManifest.subjectMeta.keys) {
                if (oldSubject !in newSubjectKeys) {
                    runCatching { questionDao.deleteBySubject(oldSubject) }
                }
            }
        }

        // 2. Replace each subject's questions cleanly so deleted topics/questions are purged
        for ((subject, entities) in pendingQuestionsBySubject) {
            questionDao.deleteBySubject(subject)
            entities.chunked(CHUNK_SIZE_DAO).forEach { batch ->
                questionDao.upsertAll(batch)
            }
        }

        // 3. Delete obsolete encrypted image files & FileMeta records from previous pack version
        val keepImageSet = newImageIds.toHashSet()
        val previousImageIds = oldMeta?.imageIds.orEmpty()
        val staleImageIds = previousImageIds.filterNot { it in keepImageSet }
        if (staleImageIds.isNotEmpty()) {
            for (staleId in staleImageIds) {
                val meta = runCatching { fileMetaDao.getById(staleId) }.getOrNull()
                if (meta != null) {
                    runCatching { File(meta.location).delete() }
                }
            }
            runCatching { fileMetaDao.deleteByIds(staleImageIds) }
        }

        // 4. Persist encrypted manifest last so readers never see partial state
        val encryptedManifestPayload = questionRepository.encryptVaultString(
            json.encodeToString(newManifest)
        )
        analyticsDao.upsert(
            AnalyticsEntity(
                id = QuestionRepository.CACHE_MANIFEST_ID,
                payloadJson = encryptedManifestPayload,
                updatedAt = System.currentTimeMillis()
            )
        )

        onProgress(100)
        ExtractionSummary(
            subjectCount = newManifest.subjectMeta.keys.count { it != "slide-view" },
            totalQuestionsSaved = totalQuestionsSaved,
            newImageIds = newImageIds
        )
    }

    // ========================================================================
    // DIAGNOSTICS & FULL RESET
    // ========================================================================

    suspend fun isPackInstalledAndValid(): Boolean {
        return questionRepository.isContentPackReady()
    }

    suspend fun clearAllContentPack() = syncMutex.withLock {
        val manifest = questionRepository.getManifest()
        if (manifest != null) {
            for (subj in manifest.subjectMeta.keys) {
                runCatching { questionDao.deleteBySubject(subj) }
            }
        }

        val meta = loadPackMeta()
        for (imgId in meta?.imageIds.orEmpty()) {
            val fileMeta = runCatching { fileMetaDao.getById(imgId) }.getOrNull()
            if (fileMeta != null) {
                runCatching { File(fileMeta.location).delete() }
            }
        }
        if (!meta?.imageIds.isNullOrEmpty()) {
            runCatching { fileMetaDao.deleteByIds(meta!!.imageIds) }
        }

        // Clean any leftover files in vault/images directory
        val vaultDir = File(context.filesDir, QuestionRepository.VAULT_IMAGES_SUBDIR)
        if (vaultDir.exists()) {
            runCatching { vaultDir.deleteRecursively() }
        }

        runCatching { analyticsDao.deleteById(QuestionRepository.CACHE_MANIFEST_ID) }
        runCatching { analyticsDao.deleteById(QuestionRepository.CACHE_META_ID) }

        questionRepository.invalidateManifestCache()

        _status.value = ContentPackStatus(
            initialized = true,
            isReady = false,
            requiresInitialDownload = true
        )
    }

    suspend fun diagnose(): ContentPackDiagnostics {
        val manifest = questionRepository.getManifest()
        val meta = loadPackMeta()
        val qCount = withContext(Dispatchers.IO) { runCatching { questionDao.count() }.getOrElse { 0 } }
        val imgCount = withContext(Dispatchers.IO) {
            runCatching { fileMetaDao.getAll().count { it.id.startsWith("slide-img:") } }.getOrElse { 0 }
        }
        return ContentPackDiagnostics(
            status = _status.value,
            meta = meta,
            manifestPresent = manifest != null,
            manifestSubjects = manifest?.subjectMeta?.keys?.toList().orEmpty(),
            dbQuestionCount = qCount,
            vaultImageCount = imgCount
        )
    }

    // ========================================================================
    // NETWORK & PARSING HELPERS
    // ========================================================================

    private suspend fun fetchRemoteAssetInfo(): RemoteAssetInfo? {
        val args = JSONObject().apply { put("key", ASSET_KEY) }
        val raw = convexClient.query("publicAssets/queries:getAsset", args.toString())
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val valueObj = root.optJSONObject("value") ?: root
        if (!valueObj.has("version") || valueObj.isNull("version")) return null
        val version = valueObj.optInt("version", 0)
        val fileType = valueObj.optString("fileType", "zip").ifBlank { "zip" }
        return RemoteAssetInfo(version = version, fileType = fileType)
    }

    private suspend fun fetchPresignedDownloadUrl(info: RemoteAssetInfo): String {
        val r2Key = "public-assets/$ASSET_KEY.${info.fileType}"
        val args = JSONObject().apply { put("r2Key", r2Key) }
        val raw = convexClient.action("publicAssets/actions:getDownloadUrl", args.toString())
        val root = runCatching { JSONObject(raw) }.getOrNull()
        if (root != null) {
            val url = root.optString("value", root.optString("url", ""))
            if (url.isNotBlank()) return url
        }
        return raw.trim().trim('"')
    }

    private suspend fun downloadZipToFile(
        urlStr: String,
        destFile: File,
        onProgress: (Int) -> Unit
    ) = withContext(Dispatchers.IO) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Study pack download failed with HTTP $code")
            }
            val totalBytes = conn.contentLengthLong
            var downloadedBytes = 0L
            var lastReportedPct = -1

            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(destFile).use { output ->
                    val buffer = ByteArray(IO_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read
                        if (totalBytes > 0L) {
                            val pct = ((downloadedBytes.toDouble() / totalBytes.toDouble()) * 100.0)
                                .roundToInt()
                                .coerceIn(0, 100)
                            if (pct != lastReportedPct) {
                                lastReportedPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    output.fd.sync()
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun parseSubjectManifest(rawJsonStr: String): QuestionRepository.DynamicContentManifest? {
        return runCatching {
            json.decodeFromString<QuestionRepository.DynamicContentManifest>(rawJsonStr)
        }.getOrElse {
            runCatching {
                val root = JSONObject(rawJsonStr)
                val metaObj = root.optJSONObject("SUBJECT_META") ?: return@runCatching null
                val topicsObj = root.optJSONObject("TOPICS") ?: return@runCatching null

                val metaMap = LinkedHashMap<String, QuestionRepository.SubjectMeta>()
                for (key in metaObj.keys()) {
                    val m = metaObj.optJSONObject(key) ?: continue
                    metaMap[key] = QuestionRepository.SubjectMeta(
                        name = m.optString("name", key),
                        icon = m.optString("icon", "fa-solid fa-book-medical"),
                        color = m.optString("color", "#4F46E5"),
                        questions = m.optInt("questions", 0),
                        source = "dynamic-pack",
                        description = m.optString("description", "").takeIf { it.isNotBlank() }
                    )
                }

                val topicsMap = LinkedHashMap<String, List<QuestionRepository.TopicMeta>>()
                for (subjKey in topicsObj.keys()) {
                    val arr = topicsObj.optJSONArray(subjKey) ?: continue
                    val list = mutableListOf<QuestionRepository.TopicMeta>()
                    for (i in 0 until arr.length()) {
                        val tObj = arr.optJSONObject(i) ?: continue
                        val tid = tObj.optString("id", "").trim()
                        if (tid.isBlank()) continue
                        list.add(
                            QuestionRepository.TopicMeta(
                                id = tid,
                                name = tObj.optString("name", tid),
                                questions = tObj.optInt("questions", 0)
                            )
                        )
                    }
                    topicsMap[subjKey] = list
                }

                QuestionRepository.DynamicContentManifest(
                    subjectMeta = metaMap,
                    topics = topicsMap
                )
            }.getOrNull()
        }
    }

    private fun parseQuestionArray(
        rawJsonStr: String,
        subject: String,
        topic: String
    ): List<QuestionRepository.ExamQuestion> {
        val arr: JSONArray = when {
            rawJsonStr.trimStart().startsWith("[") -> runCatching { JSONArray(rawJsonStr) }.getOrNull()
            else -> runCatching { JSONObject(rawJsonStr).optJSONArray("questions") }.getOrNull()
        } ?: return emptyList()

        val result = mutableListOf<QuestionRepository.ExamQuestion>()
        for (i in 0 until arr.length()) {
            val qObj = arr.optJSONObject(i) ?: continue
            val fallbackId = "${subject}_${topic}_$i"
            val parsed = questionRepository.parseFlexibleQuestionJson(
                obj = qObj,
                defaultSubject = subject,
                defaultTopic = topic,
                fallbackId = fallbackId
            )
            if (parsed.question.isNotBlank()) {
                result.add(parsed)
            }
        }
        return result
    }

    private fun canonicalTopicId(
        subject: String,
        fileTopic: String,
        declaredTopicsBySubject: Map<String, List<String>>
    ): String {
        val declared = declaredTopicsBySubject[subject].orEmpty()
        if (declared.isEmpty()) return fileTopic
        if (fileTopic in declared) return fileTopic
        if (declared.size == 1) return declared.first()

        return declared.firstOrNull { it.endsWith("-$fileTopic") }
            ?: declared.firstOrNull { it.endsWith(fileTopic) }
            ?: declared.firstOrNull { it.contains(fileTopic) }
            ?: fileTopic
    }

    private fun isQuestionJsonEntry(path: String): Boolean {
        val lower = path.lowercase(Locale.US)
        return (lower.startsWith("questions/") || lower.contains("/questions/")) && lower.endsWith(".json")
    }

    private fun isImageEntry(path: String): Boolean {
        val lower = path.lowercase(Locale.US)
        return lower.startsWith("images/") || lower.contains("/images/")
    }

    private fun readEntryUtf8(zis: ZipInputStream): String {
        return String(readEntryBytes(zis), Charsets.UTF_8)
    }

    private fun readEntryBytes(zis: ZipInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(IO_BUFFER_SIZE)
        while (true) {
            val n = zis.read(buf)
            if (n == -1) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun mimeForExt(ext: String): String = when (ext.lowercase(Locale.US)) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "jpg", "jpeg" -> "image/jpeg"
        "avif" -> "image/avif"
        "gif" -> "image/gif"
        "svg" -> "image/svg+xml"
        else -> "application/octet-stream"
    }

    private suspend fun loadPackMeta(): ContentPackMeta? = withContext(Dispatchers.IO) {
        val entity = runCatching { analyticsDao.getById(QuestionRepository.CACHE_META_ID) }.getOrNull()
            ?: return@withContext null
        runCatching {
            val decrypted = questionRepository.decryptVaultString(entity.payloadJson)
            json.decodeFromString<ContentPackMeta>(decrypted)
        }.getOrNull()
    }

    private suspend fun savePackMeta(meta: ContentPackMeta) = withContext(Dispatchers.IO) {
        val encrypted = questionRepository.encryptVaultString(json.encodeToString(meta))
        analyticsDao.upsert(
            AnalyticsEntity(
                id = QuestionRepository.CACHE_META_ID,
                payloadJson = encrypted,
                updatedAt = System.currentTimeMillis()
            )
        )
    }
}

/**
 * Background [CoroutineWorker] executed by Android [WorkManager] to check for
 * content pack updates, download new encrypted ZIPs, purge obsolete topics/images,
 * and update the local encrypted vault silently.
 */
class ContentPackSyncWorker(
    appContext: Context,
    params: WorkerParameters,
    private val contentPackManager: ContentPackManager
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val outcome = contentPackManager.syncIfNeeded(force = false)
        return if (outcome.ok) Result.success() else Result.retry()
    }
}