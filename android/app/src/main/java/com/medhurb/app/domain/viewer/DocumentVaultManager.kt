package com.medhurb.app.domain.viewer

import android.app.Activity

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.ErrnoException
import android.system.OsConstants
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.medhurb.app.core.events.AppEvent
import com.medhurb.app.core.events.AppEventBus
import com.medhurb.app.data.local.dao.AnalyticsDao
import com.medhurb.app.data.local.dao.FileMetaDao
import com.medhurb.app.data.local.entity.AnalyticsEntity
import com.medhurb.app.data.local.entity.FileMetaEntity
import com.medhurb.app.data.repository.BillingRepository
import com.medhurb.app.data.repository.QuestionRepository
import com.medhurb.app.data.repository.ResourceRepository
import com.medhurb.app.data.repository.ResourceRepository.ResourceItem
import com.medhurb.app.viewer.ui.MedvixPdfActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.math.BigInteger
import java.security.KeyStore
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.IvParameterSpec
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * ============================================================================
 * DocumentVaultManager — Universal Encrypted File & Viewer Bridge
 * ============================================================================
 * Replaces `viewer.js` and `MedvixStorageResolver` on native Android.
 *
 * Supported File Families:
 *  1. PDF (`application/pdf`): Opened via zero-RAM seekable
 *     [ParcelFileDescriptor] (`StorageManager.openProxyFileDescriptor`) backed
 *     by block-offset AES-256-CTR decryption so multi-hundred-MB textbooks
 *     render in `MedvixPdfActivity` without plaintext disk writes or OOM.
 *  2. Images (`png`, `jpg`, `jpeg`, `webp`, `gif`, `bmp`, `heic`, `heif`, `svg`):
 *     Opened in `MedvixPdfActivity` or decoded directly into memory for zoomable
 *     native image views.
 *  3. Text / Markdown / CSV / HTML (`txt`, `md`, `csv`, `html`, `json`):
 *     Decoded UTF-8 in memory or opened via native viewer intent.
 *  4. Office & E-Books (`docx`, `doc`, `pptx`, `ppt`, `xlsx`, `xls`, `epub`,
 *     and arbitrary file extensions): Routed to `MedvixPdfActivity` or, when
 *     permitted (non-preview / active subscription), handed off safely via
 *     `FileProvider` (`cacheDir/viewer_handoff/`, auto-cleaned).
 *  5. External Android Intents (`content://` URIs and `file://` paths from
 *     `ACTION_VIEW` or file pickers): Opened directly in `MedvixPdfActivity`
 *     with `previewMode = false` and zero byte copying.
 */
class DocumentVaultManager(
    private val context: Context,
    private val resourceRepository: ResourceRepository,
    private val billingRepository: BillingRepository,
    private val questionRepository: QuestionRepository,
    private val fileMetaDao: FileMetaDao,
    private val analyticsDao: AnalyticsDao,
    private val appEventBus: AppEventBus
) {

    companion object {
        // Intent extras and result keys are defined authoritatively in MedvixPdfActivity.

        const val DEFAULT_PREVIEW_FRACTION = 0.10f

        private const val PROGRESS_PREFIX = "viewer_progress:"
        private const val ANNOTATIONS_PREFIX = "viewer_annotations:"
        private const val HANDOFF_CACHE_SUBDIR = "viewer_handoff"

        // Seekable AES-256-CTR vault format for large random-access documents (PDFs)
        private val CTR_MAGIC = "MVX_CTR1".toByteArray(Charsets.US_ASCII) // 8 bytes
        private const val CTR_IV_LEN = 16
        private const val CTR_HEADER_LEN = 24 // 8 magic + 16 IV
        private const val CTR_KEY_ALIAS = "medvix_seekable_vault_ctr_v1"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val GCM_TO_CTR_UPGRADE_THRESHOLD_BYTES = 16L * 1024L * 1024L // 16 MB

        val EXTENSION_MIME_MAP: Map<String, String> = mapOf(
            "pdf" to "application/pdf",
            "png" to "image/png",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "webp" to "image/webp",
            "gif" to "image/gif",
            "svg" to "image/svg+xml",
            "bmp" to "image/bmp",
            "heic" to "image/heic",
            "heif" to "image/heif",
            "txt" to "text/plain",
            "md" to "text/markdown",
            "csv" to "text/csv",
            "html" to "text/html",
            "htm" to "text/html",
            "json" to "application/json",
            "doc" to "application/msword",
            "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "ppt" to "application/vnd.ms-powerpoint",
            "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "xls" to "application/vnd.ms-excel",
            "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "epub" to "application/epub+zip"
        )

        fun resolveMimeType(fileTypeOrExt: String?, fallbackMime: String? = null): String {
            if (!fileTypeOrExt.isNullOrBlank()) {
                val clean = fileTypeOrExt.trim().lowercase(Locale.US)
                if (clean.contains('/')) return clean
                val ext = clean.removePrefix(".")
                EXTENSION_MIME_MAP[ext]?.let { return it }
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
            }
            if (!fallbackMime.isNullOrBlank() && fallbackMime.contains('/')) {
                return fallbackMime.trim().lowercase(Locale.US)
            }
            return "application/octet-stream"
        }

        fun classifyDocument(mimeType: String, fileTypeOrExt: String? = null): DocumentCategory {
            val mime = resolveMimeType(fileTypeOrExt, mimeType)
            return when {
                mime == "application/pdf" -> DocumentCategory.PDF
                mime.startsWith("image/") -> DocumentCategory.IMAGE
                mime.startsWith("text/") || mime == "application/json" -> DocumentCategory.TEXT
                mime.contains("wordprocessingml") || mime == "application/msword" ||
                    mime.contains("presentationml") || mime == "application/vnd.ms-powerpoint" ||
                    mime.contains("spreadsheetml") || mime == "application/vnd.ms-excel" ||
                    mime == "application/epub+zip" -> DocumentCategory.OFFICE_OR_BOOK
                else -> DocumentCategory.OTHER
            }
        }
    }

    enum class DocumentCategory {
        PDF,
        IMAGE,
        TEXT,
        OFFICE_OR_BOOK,
        OTHER
    }

    @Serializable
    data class ReadingProgress(
        val resourceId: String,
        val lastPageIndex: Int = 0,
        val totalPages: Int = 0,
        val updatedAtMs: Long = 0L
    )

    data class DocumentInfo(
        val exists: Boolean,
        val resourceId: String? = null,
        val displayName: String = "Document",
        val mimeType: String = "application/octet-stream",
        val category: DocumentCategory = DocumentCategory.OTHER,
        val sizeBytes: Long = 0L,
        val lastPageIndex: Int = 0,
        val totalPages: Int = 0,
        val bookmarksCount: Int = 0,
        val annotationsCount: Int = 0
    )

    data class OpenOptions(
        val previewMode: Boolean? = null,
        val initialPage: Int? = null,
        val autoDownloadIfMissing: Boolean = true
    )

    sealed class OpenOutcome {
        /** Launch intent ready for `MedvixPdfActivity` (supports PDF, images, and native viewer docs). */
        data class LaunchInternalViewer(
            val intent: Intent,
            val resourceId: String?,
            val title: String,
            val mimeType: String,
            val category: DocumentCategory,
            val previewMode: Boolean
        ) : OpenOutcome()

        /** External chooser intent via `FileProvider` for Office/EPUB/other files when user has full access. */
        data class LaunchExternalAppChooser(
            val chooserIntent: Intent,
            val resourceId: String,
            val title: String,
            val mimeType: String
        ) : OpenOutcome()

        data class SubscriptionRequired(
            val resourceId: String,
            val message: String = "Active subscription required to open this document."
        ) : OpenOutcome()

        data class Failed(
            val message: String
        ) : OpenOutcome()
    }

    data class ViewerCloseOutcome(
        val docId: String?,
        val lastPageIndex: Int,
        val totalPages: Int,
        val unlockRequested: Boolean
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val proxyThread by lazy {
        HandlerThread("MedvixVaultProxyThread").apply { start() }
    }
    private val proxyHandler by lazy { Handler(proxyThread.looper) }

    // ========================================================================
    // 1. CATALOGUE DOCUMENT OPEN PIPELINE (PDF + IMAGES + OFFICE + ALL FILES)
    // ========================================================================

    /**
     * Prepares and resolves a catalogue resource for opening:
     *  1. Checks local encrypted vault; downloads automatically if missing and online.
     *  2. Enforces subscription / 10% preview policy (`previewMode`).
     *  3. Upgrades large GCM `.mvx` files (>16 MB) to seekable AES-256-CTR `.mvx`
     *     on disk without ever writing plaintext.
     *  4. Builds the appropriate [OpenOutcome] (`MedvixPdfActivity` intent for
     *     PDFs/images/native formats, or `FileProvider` chooser for external
     *     Office/EPUB/generic documents).
     */
    suspend fun prepareCatalogueDocumentOpen(
        resourceId: String,
        titleHint: String? = null,
        fileTypeHint: String? = null,
        opts: OpenOptions = OpenOptions()
    ): OpenOutcome = withContext(Dispatchers.IO) {
        if (resourceId.isBlank()) {
            return@withContext OpenOutcome.Failed("Invalid document ID")
        }

        val allMeta = resourceRepository.getAllDownloadedMeta()
        var docMeta: ResourceItem? = allMeta[resourceId] ?: resourceRepository.fetchResourceById(resourceId)

        var vaultFile = resourceRepository.getVaultResourceFile(resourceId)
        if (vaultFile == null) {
            if (!opts.autoDownloadIfMissing || !resourceRepository.isOnline()) {
                return@withContext OpenOutcome.Failed(
                    "File missing from device storage. Please delete and re-download when online."
                )
            }

            var downloadError: String? = null
            var subRequired = false
            resourceRepository.downloadResource(resourceId, docMeta)
                .first { event ->
                    when (event) {
                        is ResourceRepository.DownloadProgress.Completed -> true
                        is ResourceRepository.DownloadProgress.Failed -> {
                            downloadError = event.reason
                            subRequired = event.requiresSubscription
                            true
                        }
                        else -> false
                    }
                }

            if (subRequired) {
                return@withContext OpenOutcome.SubscriptionRequired(
                    resourceId = resourceId,
                    message = downloadError ?: "Subscription required to download this resource."
                )
            }
            if (downloadError != null) {
                return@withContext OpenOutcome.Failed(downloadError!!)
            }

            vaultFile = resourceRepository.getVaultResourceFile(resourceId)
            if (vaultFile == null) {
                return@withContext OpenOutcome.Failed("File not found after download.")
            }
            if (docMeta == null) {
                docMeta = resourceRepository.getAllDownloadedMeta()[resourceId]
            }
        }

        // Determine preview mode (`opts.previewMode` overrides if explicitly passed)
        val previewMode = opts.previewMode ?: resourceRepository.shouldOpenInPreviewMode(docMeta)

        val fileMetaRow = runCatching { fileMetaDao.getById("res-file:$resourceId") }.getOrNull()
        val resolvedTitle = titleHint?.takeIf { it.isNotBlank() && it != "Document" }
            ?: docMeta?.title?.takeIf { it.isNotBlank() }
            ?: "Document"
        val resolvedMime = resolveMimeType(
            fileTypeOrExt = fileTypeHint ?: docMeta?.fileType ?: fileMetaRow?.ext,
            fallbackMime = fileMetaRow?.mimeType
        )
        val category = classifyDocument(resolvedMime, fileTypeHint ?: docMeta?.fileType)

        // Upgrade large GCM vault files to seekable AES-256-CTR so PdfRenderer streams with zero RAM
        if (category == DocumentCategory.PDF && vaultFile.length() > GCM_TO_CTR_UPGRADE_THRESHOLD_BYTES) {
            ensureSeekableCtrFormat(vaultFile)
        }

        val savedProgress = getReadingProgress(resourceId)
        val initialPage = opts.initialPage ?: savedProgress?.lastPageIndex ?: 0

        // PDF, Images, and Text/Markdown open directly inside native MedvixPdfActivity
        if (category == DocumentCategory.PDF ||
            category == DocumentCategory.IMAGE ||
            category == DocumentCategory.TEXT
        ) {
            val intent = buildMedvixPdfActivityIntent().apply {
                putExtra(MedvixPdfActivity.EXTRA_RESOURCE_ID, resourceId)
                putExtra(MedvixPdfActivity.EXTRA_TITLE, resolvedTitle)
                putExtra(MedvixPdfActivity.EXTRA_MIME_TYPE, resolvedMime)
                putExtra(MedvixPdfActivity.EXTRA_DOC_CATEGORY, category.name)
                putExtra(MedvixPdfActivity.EXTRA_PREVIEW_MODE, previewMode)
                putExtra(MedvixPdfActivity.EXTRA_PREVIEW_FRACTION, DEFAULT_PREVIEW_FRACTION)
                putExtra(MedvixPdfActivity.EXTRA_INITIAL_PAGE, initialPage)
                putExtra(MedvixPdfActivity.EXTRA_IS_EXTERNAL, false)
                putExtra(MedvixPdfActivity.EXTRA_VAULT_PATH, vaultFile.absolutePath)
            }
            return@withContext OpenOutcome.LaunchInternalViewer(
                intent = intent,
                resourceId = resourceId,
                title = resolvedTitle,
                mimeType = resolvedMime,
                category = category,
                previewMode = previewMode
            )
        }

        // Office / EPUB / Other file types:
        // Block external app handoff if the document is in 10% preview mode
        if (previewMode) {
            return@withContext OpenOutcome.SubscriptionRequired(
                resourceId = resourceId,
                message = "Subscribe to open full ${docMeta?.fileType?.uppercase(Locale.US) ?: "document"} files."
            )
        }

        val handoffIntent = buildExternalFileProviderChooser(
            resourceId = resourceId,
            title = resolvedTitle,
            mimeType = resolvedMime,
            ext = fileTypeHint ?: docMeta?.fileType ?: fileMetaRow?.ext ?: "bin"
        ) ?: return@withContext OpenOutcome.Failed("Could not decrypt document for viewing.")

        OpenOutcome.LaunchExternalAppChooser(
            chooserIntent = handoffIntent,
            resourceId = resourceId,
            title = resolvedTitle,
            mimeType = resolvedMime
        )
    }

    /**
     * Dedicated standalone page open (`loadDocumentInPage` parity from `viewer.js`):
     * requires an active subscription and never enters 10% preview mode.
     */
    suspend fun prepareAuthenticatedDocumentOpen(
        resourceId: String,
        titleHint: String? = null,
        fileTypeHint: String? = null
    ): OpenOutcome {
        val hasActive = runCatching { billingRepository.hasActiveSubscription() }.getOrDefault(false)
        if (!hasActive) {
            return OpenOutcome.SubscriptionRequired(resourceId)
        }
        return prepareCatalogueDocumentOpen(
            resourceId = resourceId,
            titleHint = titleHint,
            fileTypeHint = fileTypeHint,
            opts = OpenOptions(previewMode = false, autoDownloadIfMissing = true)
        )
    }

    // ========================================================================
    // 2. EXTERNAL ANDROID INTENT / URI OPEN (`ACTION_VIEW` & FILE PICKER)
    // ========================================================================

    /**
     * Builds an [Intent] to open an external `content://` or `file://` URI
     * directly in `MedvixPdfActivity` with zero byte copying and `previewMode = false`.
     */
    fun buildExternalUriOpenIntent(
        uri: Uri,
        titleHint: String? = null,
        mimeTypeHint: String? = null
    ): Intent {
        val resolvedName = titleHint?.takeIf { it.isNotBlank() }
            ?: queryDisplayNameFromUri(uri)
            ?: uri.lastPathSegment
            ?: "Document"

        val extFromName = resolvedName.substringAfterLast('.', "")
        val resolvedMime = resolveMimeType(
            fileTypeOrExt = extFromName.ifBlank { null },
            fallbackMime = mimeTypeHint ?: runCatching { context.contentResolver.getType(uri) }.getOrNull()
        )
        val category = classifyDocument(resolvedMime, extFromName)

        return buildMedvixPdfActivityIntent().apply {
            action = Intent.ACTION_VIEW
            setDataAndType(uri, resolvedMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(MedvixPdfActivity.EXTRA_TITLE, resolvedName)
            putExtra(MedvixPdfActivity.EXTRA_MIME_TYPE, resolvedMime)
            putExtra(MedvixPdfActivity.EXTRA_DOC_CATEGORY, category.name)
            putExtra(MedvixPdfActivity.EXTRA_PREVIEW_MODE, false)
            putExtra(MedvixPdfActivity.EXTRA_IS_EXTERNAL, true)
            putExtra(MedvixPdfActivity.EXTRA_EXTERNAL_URI, uri.toString())
        }
    }

    // ========================================================================
    // 3. ZERO-RAM SEEKABLE PARCEL FILE DESCRIPTOR FOR `MedvixPdfActivity`
    // ========================================================================

    /**
     * Opens a seekable [ParcelFileDescriptor] for an encrypted `.mvx` file in
     * `filesDir/vault/resources/`. `MedvixPdfActivity` passes this descriptor
     * directly to Android's `PdfRenderer` without ever writing plaintext to disk.
     *
     * Supports both:
     *  - `MVX_CTR1` seekable AES-256-CTR vault files (zero-RAM random seek for 1GB+ files)
     *  - Legacy/standard AES-256-GCM vault files (decrypted in-memory and served via proxy)
     */
    suspend fun openSeekableVaultDescriptor(resourceId: String): ParcelFileDescriptor? =
        withContext(Dispatchers.IO) {
            val vaultFile = resourceRepository.getVaultResourceFile(resourceId) ?: return@withContext null
            openSeekableVaultFile(vaultFile)
        }

    /**
     * Validates that an Intent-supplied vault path resolves to the exact
     * app-private vault file owned by [resourceId] before decryption.
     * Call on a background thread.
     */
    fun resolveValidatedVaultFile(resourceId: String?, vaultPath: String?): File? {
        if (resourceId.isNullOrBlank() || vaultPath.isNullOrBlank()) return null
        val expectedFile = runCatching {
            resourceRepository.getVaultResourceFile(resourceId)?.canonicalFile
        }.getOrNull() ?: return null
        val candidateFile = runCatching {
            File(vaultPath).canonicalFile
        }.getOrNull() ?: return null
        if (!candidateFile.isFile || !candidateFile.canRead() || candidateFile.length() <= 0L) {
            return null
        }
        val isAppPrivate = runCatching {
            val roots = buildList {
                add(context.filesDir)
                context.getExternalFilesDirs(null)?.filterNotNull()?.let(::addAll)
            }
            roots.any { root ->
                val canonicalRoot = root.canonicalFile.path
                val prefix = if (canonicalRoot.endsWith(File.separator)) {
                    canonicalRoot
                } else {
                    canonicalRoot + File.separator
                }
                candidateFile.path.startsWith(prefix)
            }
        }.getOrDefault(false)
        if (!isAppPrivate) return null
        if (candidateFile.path != expectedFile.path) return null
        return candidateFile
    }

    fun openSeekableVaultFile(vaultFile: File): ParcelFileDescriptor? {
        if (!vaultFile.exists() || !vaultFile.isFile) return null
        val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            ?: return null

        return if (isSeekableCtrFile(vaultFile)) {
            val callback = SeekableCtrProxyCallback(vaultFile, getOrCreateCtrKey())
            runCatching {
                storageManager.openProxyFileDescriptor(
                    ParcelFileDescriptor.MODE_READ_ONLY,
                    callback,
                    proxyHandler
                )
            }.getOrNull()
        } else {
            val plainBytes = runCatching {
                questionRepository.decryptVaultBytes(vaultFile.readBytes())
            }.getOrNull() ?: return null

            val callback = InMemoryByteProxyCallback(plainBytes)
            runCatching {
                storageManager.openProxyFileDescriptor(
                    ParcelFileDescriptor.MODE_READ_ONLY,
                    callback,
                    proxyHandler
                )
            }.getOrNull()
        }
    }

    /**
     * Convenience helper for non-PDF text/markdown/CSV vault documents.
     */
    suspend fun readDecryptedTextContent(resourceId: String): String? = withContext(Dispatchers.IO) {
        val bytes = readAllDecryptedBytes(resourceId) ?: return@withContext null
        String(bytes, Charsets.UTF_8)
    }

    /**
     * Reads all decrypted bytes for small/medium vault items (images, text,
     * Office handoff) regardless of whether the `.mvx` file uses GCM or CTR.
     */
    suspend fun readAllDecryptedBytes(resourceId: String): ByteArray? = withContext(Dispatchers.IO) {
        val vaultFile = resourceRepository.getVaultResourceFile(resourceId) ?: return@withContext null
        if (isSeekableCtrFile(vaultFile)) {
            readAllCtrBytes(vaultFile)
        } else {
            runCatching { questionRepository.decryptVaultBytes(vaultFile.readBytes()) }.getOrNull()
        }
    }

    // ========================================================================
    // 4. DOCUMENT INFO, COVER THUMBNAILS, PROGRESS & ANNOTATIONS
    // ========================================================================

    suspend fun getDocumentInfo(resourceId: String): DocumentInfo = withContext(Dispatchers.IO) {
        val vaultFile = resourceRepository.getVaultResourceFile(resourceId)
        if (vaultFile == null || !vaultFile.exists()) {
            return@withContext DocumentInfo(exists = false, resourceId = resourceId)
        }

        val docMeta = resourceRepository.getAllDownloadedMeta()[resourceId]
        val fileMeta = runCatching { fileMetaDao.getById("res-file:$resourceId") }.getOrNull()
        val progress = getReadingProgress(resourceId)
        val annotationsJson = exportAnnotations(resourceId)

        var bookmarksCount = 0
        var annotationsCount = 0
        if (!annotationsJson.isNullOrBlank()) {
            runCatching {
                val obj = JSONObject(annotationsJson)
                bookmarksCount = obj.optJSONArray("bookmarks")?.length() ?: 0
                annotationsCount = (obj.optJSONArray("highlights")?.length() ?: 0) +
                    (obj.optJSONArray("notes")?.length() ?: 0) +
                    (obj.optJSONArray("strokes")?.length() ?: 0)
            }
        }

        val mime = resolveMimeType(docMeta?.fileType ?: fileMeta?.ext, fileMeta?.mimeType)
        val plainSize = if (isSeekableCtrFile(vaultFile)) {
            max(0L, vaultFile.length() - CTR_HEADER_LEN)
        } else {
            docMeta?.fileSize ?: max(0L, vaultFile.length() - 28L)
        }

        DocumentInfo(
            exists = true,
            resourceId = resourceId,
            displayName = docMeta?.title ?: "Document",
            mimeType = mime,
            category = classifyDocument(mime, docMeta?.fileType),
            sizeBytes = plainSize,
            lastPageIndex = progress?.lastPageIndex ?: 0,
            totalPages = progress?.totalPages ?: 0,
            bookmarksCount = bookmarksCount,
            annotationsCount = annotationsCount
        )
    }

    /**
     * Generates or loads a cached cover thumbnail (`filesDir/vault/thumbnails/<id>.mvx`)
     * for PDFs (via `PdfRenderer` on page 0) or image documents, returning decrypted
     * WebP bytes ready for Compose `Image` or `BitmapFactory`.
     */
    suspend fun getOrGenerateCoverThumbnailBytes(
        resourceId: String,
        maxDimension: Int = 360
    ): ByteArray? = withContext(Dispatchers.IO) {
        // 1. Check encrypted thumbnail vault first
        resourceRepository.getDecryptedThumbnailBytes(resourceId)?.let { return@withContext it }

        val info = getDocumentInfo(resourceId)
        if (!info.exists) return@withContext null

        val bitmap: Bitmap? = when (info.category) {
            DocumentCategory.PDF -> {
                val pfd = openSeekableVaultDescriptor(resourceId) ?: return@withContext null
                pfd.use { descriptor ->
                    runCatching {
                        PdfRenderer(descriptor).use { renderer ->
                            if (renderer.pageCount <= 0) return@runCatching null
                            renderer.openPage(0).use { page ->
                                val scale = maxDimension.toFloat() / max(page.width, page.height).toFloat()
                                val targetW = max(1, (page.width * scale).roundToInt())
                                val targetH = max(1, (page.height * scale).roundToInt())
                                val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                                Canvas(bmp).drawColor(Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                bmp
                            }
                        }
                    }.getOrNull()
                }
            }

            DocumentCategory.IMAGE -> {
                val rawBytes = readAllDecryptedBytes(resourceId) ?: return@withContext null
                decodeScaledBitmap(rawBytes, maxDimension)
            }

            else -> null
        }

        if (bitmap == null) return@withContext null

        val webpBytes = ByteArrayOutputStream().use { out ->
            val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            bitmap.compress(fmt, 82, out)
            bitmap.recycle()
            out.toByteArray()
        }

        if (webpBytes.isEmpty()) return@withContext null

        // Persist encrypted thumbnail in vault/thumbnails/
        runCatching {
            val encrypted = questionRepository.encryptVaultBytes(webpBytes)
            val thumbDir = File(context.filesDir, ResourceRepository.VAULT_THUMBNAILS_SUBDIR).apply {
                if (!exists()) mkdirs()
            }
            val target = File(thumbDir, "$resourceId.mvx")
            target.writeBytes(encrypted)
            fileMetaDao.upsert(
                FileMetaEntity(
                    id = "res-thumb:$resourceId",
                    location = target.absolutePath,
                    ext = "webp",
                    size = encrypted.size.toLong(),
                    mimeType = "image/webp",
                    storedAt = System.currentTimeMillis()
                )
            )
        }

        webpBytes
    }

    suspend fun saveReadingProgress(
        resourceId: String,
        lastPageIndex: Int,
        totalPages: Int
    ) = withContext(Dispatchers.IO) {
        if (resourceId.isBlank()) return@withContext
        val progress = ReadingProgress(
            resourceId = resourceId,
            lastPageIndex = max(0, lastPageIndex),
            totalPages = max(0, totalPages),
            updatedAtMs = System.currentTimeMillis()
        )
        val encrypted = questionRepository.encryptVaultString(json.encodeToString(progress))
        analyticsDao.upsert(
            AnalyticsEntity(
                id = "$PROGRESS_PREFIX$resourceId",
                payloadJson = encrypted,
                updatedAt = progress.updatedAtMs
            )
        )
    }

    suspend fun getReadingProgress(resourceId: String): ReadingProgress? = withContext(Dispatchers.IO) {
        val row = runCatching { analyticsDao.getById("$PROGRESS_PREFIX$resourceId") }.getOrNull()
            ?: return@withContext null
        runCatching {
            val decrypted = questionRepository.decryptVaultString(row.payloadJson)
            json.decodeFromString<ReadingProgress>(decrypted)
        }.getOrNull()
    }

    suspend fun saveAnnotations(resourceId: String, annotationsJson: String) = withContext(Dispatchers.IO) {
        if (resourceId.isBlank()) return@withContext
        val encrypted = questionRepository.encryptVaultString(annotationsJson)
        analyticsDao.upsert(
            AnalyticsEntity(
                id = "$ANNOTATIONS_PREFIX$resourceId",
                payloadJson = encrypted,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun exportAnnotations(resourceId: String): String? = withContext(Dispatchers.IO) {
        val row = runCatching { analyticsDao.getById("$ANNOTATIONS_PREFIX$resourceId") }.getOrNull()
            ?: return@withContext null
        runCatching { questionRepository.decryptVaultString(row.payloadJson) }.getOrNull()
    }

    /**
     * Handles the `ActivityResult` returned when `MedvixPdfActivity` closes,
     * persisting reading progress and reporting whether the user tapped
     * "Unlock Full" inside 10% preview mode (`_handleNativeViewerResult` parity).
     */
    suspend fun handleViewerActivityResult(
        fallbackDocId: String?,
        resultCode: Int,
        data: Intent?
    ): ViewerCloseOutcome {
        val docId = data
            ?.getStringExtra(MedvixPdfActivity.EXTRA_RESULT_RESOURCE_ID)
            ?.takeIf { it.isNotBlank() }
            ?: fallbackDocId
        val lastPage = data?.getIntExtra(MedvixPdfActivity.EXTRA_RESULT_LAST_PAGE, 0) ?: 0
        val totalPages = data?.getIntExtra(MedvixPdfActivity.EXTRA_RESULT_TOTAL_PAGES, 0) ?: 0
        val action = data?.getStringExtra(MedvixPdfActivity.EXTRA_RESULT_ACTION)
        val unlockRequested = action == MedvixPdfActivity.RESULT_ACTION_UNLOCK_PREMIUM

        if (!docId.isNullOrBlank() && totalPages > 0) {
            saveReadingProgress(docId, lastPage, totalPages)
        }

        if (resultCode == Activity.RESULT_OK && !docId.isNullOrBlank()) {
            runCatching {
                appEventBus.emit(
                    AppEvent.ExamCompleted(
                        examId = "viewer_session_$docId",
                        subject = "viewer",
                        scorePercentage = 100.0
                    )
                )
            }
        }

        return ViewerCloseOutcome(
            docId = docId,
            lastPageIndex = lastPage,
            totalPages = totalPages,
            unlockRequested = unlockRequested
        )
    }

    /**
     * Purges any temporary `FileProvider` handoff files from `cacheDir/viewer_handoff`.
     */
    fun cleanupTemporaryHandoffFiles() {
        val dir = File(context.cacheDir, HANDOFF_CACHE_SUBDIR)
        if (dir.exists()) {
            runCatching { dir.deleteRecursively() }
        }
    }

    // ========================================================================
    // PRIVATE HELPERS: INTENT CONSTRUCTION, FILEPROVIDER & SEEKABLE AES-CTR
    // ========================================================================

    private fun buildMedvixPdfActivityIntent(): Intent =
        Intent(context, MedvixPdfActivity::class.java)

    private suspend fun buildExternalFileProviderChooser(
        resourceId: String,
        title: String,
        mimeType: String,
        ext: String
    ): Intent? = withContext(Dispatchers.IO) {
        val plainBytes = readAllDecryptedBytes(resourceId) ?: return@withContext null
        val safeTitle = title.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(60).ifBlank { resourceId }
        val cleanExt = ext.trim().removePrefix(".").ifBlank { "bin" }

        val handoffDir = File(context.cacheDir, HANDOFF_CACHE_SUBDIR).apply { if (!exists()) mkdirs() }
        val outFile = File(handoffDir, "${safeTitle}.$cleanExt")
        outFile.writeBytes(plainBytes)

        val contentUri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
        }.getOrNull() ?: return@withContext null

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        Intent.createChooser(viewIntent, "Open $title")
    }

    private fun queryDisplayNameFromUri(uri: Uri): String? {
        if (uri.scheme != "content") return null
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()
    }

    private fun decodeScaledBitmap(bytes: ByteArray, maxDimension: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (bounds.outWidth / sample > maxDimension * 2 || bounds.outHeight / sample > maxDimension * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val scale = min(
            1f,
            maxDimension.toFloat() / max(decoded.width, decoded.height).toFloat()
        )
        return if (scale < 1f) {
            val scaled = Bitmap.createScaledBitmap(
                decoded,
                max(1, (decoded.width * scale).roundToInt()),
                max(1, (decoded.height * scale).roundToInt()),
                true
            )
            if (scaled != decoded) decoded.recycle()
            scaled
        } else {
            decoded
        }
    }

    private fun isSeekableCtrFile(file: File): Boolean {
        if (!file.exists() || file.length() < CTR_HEADER_LEN) return false
        return runCatching {
            FileInputStream(file).use { fis ->
                val header = ByteArray(CTR_MAGIC.size)
                val read = fis.read(header)
                read == CTR_MAGIC.size && header.contentEquals(CTR_MAGIC)
            }
        }.getOrDefault(false)
    }

    private fun ensureSeekableCtrFormat(vaultFile: File) {
        if (isSeekableCtrFile(vaultFile)) return
        runCatching {
            val plainBytes = questionRepository.decryptVaultBytes(vaultFile.readBytes())
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateCtrKey())
            val iv = cipher.iv
            val encrypted = cipher.doFinal(plainBytes)

            val tempFile = File(vaultFile.parentFile, "${vaultFile.name}.ctr.tmp")
            FileOutputStream(tempFile).use { fos ->
                fos.write(CTR_MAGIC)
                fos.write(iv)
                fos.write(encrypted)
                fos.fd.sync()
            }
            if (vaultFile.exists()) vaultFile.delete()
            tempFile.renameTo(vaultFile)
        }
    }

    private fun readAllCtrBytes(vaultFile: File): ByteArray? {
        return runCatching {
            FileInputStream(vaultFile).use { fis ->
                val header = ByteArray(CTR_HEADER_LEN)
                if (fis.read(header) != CTR_HEADER_LEN) return@runCatching null
                val iv = header.copyOfRange(CTR_MAGIC.size, CTR_HEADER_LEN)
                val cipherBytes = fis.readBytes()
                val cipher = Cipher.getInstance("AES/CTR/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateCtrKey(), IvParameterSpec(iv))
                cipher.doFinal(cipherBytes)
            }
        }.getOrNull()
    }

    private fun getOrCreateCtrKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(CTR_KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val spec = KeyGenParameterSpec.Builder(
            CTR_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_CTR)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()

        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            .apply { init(spec) }
            .generateKey()
    }

    // ========================================================================
    // SEEKABLE PROXY FILE DESCRIPTOR CALLBACKS (ZERO-RAM RANDOM ACCESS)
    // ========================================================================

    private class SeekableCtrProxyCallback(
        private val file: File,
        private val secretKey: SecretKey
    ) : ProxyFileDescriptorCallback() {

        private val raf = RandomAccessFile(file, "r")
        private val baseIv: ByteArray = ByteArray(CTR_IV_LEN).also { iv ->
            raf.seek(CTR_MAGIC.size.toLong())
            raf.readFully(iv)
        }
        private val plainSize: Long = max(0L, file.length() - CTR_HEADER_LEN)

        override fun onGetSize(): Long = plainSize

        @Synchronized
        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
            if (offset < 0L || offset >= plainSize || size <= 0) return 0
            val toRead = min(size.toLong(), plainSize - offset).toInt()
            val blockIndex = offset / 16L
            val blockOffset = (offset % 16L).toInt()

            val alignedCipherPos = CTR_HEADER_LEN + (blockIndex * 16L)
            val alignedLen = blockOffset + toRead
            val cipherBuf = ByteArray(alignedLen)

            raf.seek(alignedCipherPos)
            raf.readFully(cipherBuf)

            val counterIv = incrementIv(baseIv, blockIndex)
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, IvParameterSpec(counterIv))
            val plainBuf = cipher.doFinal(cipherBuf)

            System.arraycopy(plainBuf, blockOffset, data, 0, toRead)
            return toRead
        }

        @Synchronized
        override fun onRelease() {
            runCatching { raf.close() }
        }

        private fun incrementIv(iv: ByteArray, blockOffset: Long): ByteArray {
            val ivInt = BigInteger(1, iv).add(BigInteger.valueOf(blockOffset))
            val raw = ivInt.toByteArray()
            val out = ByteArray(16)
            val srcStart = max(0, raw.size - 16)
            val len = min(16, raw.size)
            System.arraycopy(raw, srcStart, out, 16 - len, len)
            return out
        }
    }

    private class InMemoryByteProxyCallback(
        private val plainBytes: ByteArray
    ) : ProxyFileDescriptorCallback() {

        override fun onGetSize(): Long = plainBytes.size.toLong()

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
            if (offset < 0L || offset >= plainBytes.size || size <= 0) return 0
            val toRead = min(size, plainBytes.size - offset.toInt())
            System.arraycopy(plainBytes, offset.toInt(), data, 0, toRead)
            return toRead
        }

        override fun onRelease() {
            // GC collects plainBytes once descriptor is closed
        }
    }
}