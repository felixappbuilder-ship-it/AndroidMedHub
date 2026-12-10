package com.medhurb.app.pdf

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.medhurb.app.R
import com.medhurb.app.pdf.model.PdfCategory
import com.medhurb.app.pdf.model.RenderedPdfTemplate
import com.medhurb.app.viewer.ui.MedvixPdfActivity
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Represents a persisted PDF file stored under Documents/MedVix.
 */
data class SavedPdfDocument(
    val uri: Uri,
    val fileName: String,
    val displayTitle: String,
    val category: PdfCategory,
    val sizeBytes: Long,
    val lastModifiedMillis: Long,
    val filePath: String? = null
) {
    fun formattedSize(context: Context): String =
        Formatter.formatShortFileSize(context, sizeBytes)

    fun formattedDate(): String =
        SimpleDateFormat("dd MMM yyyy · HH:mm", Locale.ENGLISH).format(Date(lastModifiedMillis))
}

/**
 * Handles persisting rendered cache PDFs to `Documents/MedVix/<Category>/`,
 * querying and deleting saved documents for [com.medhurb.app.pages.PdfManagerActivity],
 * and posting completion notifications that deep-link into [MedVixPdfActivity].
 */
object MedVixPdfStorage {

    private const val ROOT_FOLDER = "MedVix"
    private const val MIME_PDF = "application/pdf"

    const val NOTIFICATION_CHANNEL_ID = "medvix_pdf_exports"
    private const val NOTIFICATION_CHANNEL_NAME = "PDF Exports"

    const val EXTRA_PDF_URI = "medvix.pdf.extra.PDF_URI"
    const val EXTRA_PDF_TITLE = "medvix.pdf.extra.PDF_TITLE"

    /**
     * Moves a completed temporary cache PDF into `Documents/MedVix/<Category>/`
     * and removes the temporary cache file.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun saveCachePdfToPublicDocuments(
        context: Context,
        cachePdfFile: File,
        template: RenderedPdfTemplate
    ): SavedPdfDocument {
        if (!cachePdfFile.exists() || cachePdfFile.length() == 0L) {
            throw IOException("Rendered cache PDF is missing or empty.")
        }

        val appContext = context.applicationContext
        val outputFileName = template.resolveOutputFileName()
        val category = template.category

        val savedDoc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStoreQ(appContext, cachePdfFile, outputFileName, template.documentTitle, category)
        } else {
            saveViaLegacyExternalStorage(appContext, cachePdfFile, outputFileName, template.documentTitle, category)
        }

        // Clean up temporary cache PDF once committed to public storage
        runCatching { cachePdfFile.delete() }
        return savedDoc
    }

    /**
     * Lists all PDFs saved under `Documents/MedVix`, optionally filtered by [category],
     * sorted from newest to oldest.
     */
    @JvmStatic
    @JvmOverloads
    fun listSavedPdfs(
        context: Context,
        category: PdfCategory? = null
    ): List<SavedPdfDocument> {
        val appContext = context.applicationContext
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            queryMediaStoreQ(appContext, category)
        } else {
            queryLegacyExternalStorage(appContext, category)
        }
    }

    /**
     * Deletes a saved PDF document from device storage and MediaStore.
     */
    @JvmStatic
    fun deletePdf(context: Context, document: SavedPdfDocument): Boolean {
        val appContext = context.applicationContext
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && document.uri.scheme == "content") {
                appContext.contentResolver.delete(document.uri, null, null) > 0
            } else {
                val targetFile = document.filePath?.let { File(it) }
                val deleted = targetFile?.delete() == true
                if (deleted && targetFile != null) {
                    MediaScannerConnection.scanFile(appContext, arrayOf(targetFile.absolutePath), null, null)
                }
                deleted
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Builds an Intent to open [document] directly in native [MedVixPdfActivity].
     */
    @JvmStatic
    fun createViewerIntent(context: Context, document: SavedPdfDocument): Intent {
        return Intent(context, MedvixPdfActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            setDataAndType(document.uri, MIME_PDF)
            putExtra(EXTRA_PDF_URI, document.uri.toString())
            putExtra(EXTRA_PDF_TITLE, document.displayTitle)
            putExtra(Intent.EXTRA_TITLE, document.displayTitle)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /**
     * Builds a native Android share sheet Intent for [document].
     */
    @JvmStatic
    fun createShareIntent(context: Context, document: SavedPdfDocument): Intent {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = MIME_PDF
            putExtra(Intent.EXTRA_STREAM, document.uri)
            putExtra(Intent.EXTRA_SUBJECT, document.displayTitle)
            putExtra(Intent.EXTRA_TITLE, document.fileName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(sendIntent, "Share ${document.displayTitle}")
    }

    /**
     * Ensures the export notification channel exists and posts a completion notification
     * that opens [MedVixPdfActivity] when tapped.
     */
    @JvmStatic
    fun postCompletionNotification(
        context: Context,
        document: SavedPdfDocument,
        notificationTitle: String,
        notificationId: Int = (System.currentTimeMillis() and 0x7FFFFFFF).toInt()
    ) {
        val appContext = context.applicationContext
        ensureNotificationChannel(appContext)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val viewerIntent = createViewerIntent(appContext, document).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getActivity(
            appContext,
            notificationId,
            viewerIntent,
            pendingFlags
        )

        val notification = NotificationCompat.Builder(appContext, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.logo512_512)
            .setContentTitle(notificationTitle)
            .setContentText("${document.displayTitle} · Tap to view PDF")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("${document.displayTitle} (${document.formattedSize(appContext)}) saved to Documents/MedVix/${document.category.folderName}.")
            )
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        NotificationManagerCompat.from(appContext).notify(notificationId, notification)
    }

    @JvmStatic
    fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (manager.getNotificationChannel(NOTIFICATION_CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    NOTIFICATION_CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Notifications when MedVix exam papers, marking schemes, and study notes finish exporting."
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    // ========================================================================
    // API 29+ MediaStore Implementation
    // ========================================================================

    private fun saveViaMediaStoreQ(
        context: Context,
        sourceFile: File,
        fileName: String,
        displayTitle: String,
        category: PdfCategory
    ): SavedPdfDocument {
        val resolver = context.contentResolver
        val relativePath = "${Environment.DIRECTORY_DOCUMENTS}/$ROOT_FOLDER/${category.folderName}"

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, MIME_PDF)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val itemUri = resolver.insert(collection, values)
            ?: throw IOException("MediaStore failed to allocate entry for $fileName")

        try {
            resolver.openOutputStream(itemUri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out)
                }
            } ?: throw IOException("Unable to open MediaStore output stream for $itemUri")

            val publishValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(itemUri, publishValues, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(itemUri, null, null) }
            throw e
        }

        return SavedPdfDocument(
            uri = itemUri,
            fileName = fileName,
            displayTitle = displayTitle,
            category = category,
            sizeBytes = sourceFile.length(),
            lastModifiedMillis = System.currentTimeMillis()
        )
    }

    private fun queryMediaStoreQ(
        context: Context,
        filterCategory: PdfCategory?
    ): List<SavedPdfDocument> {
        val results = mutableListOf<SavedPdfDocument>()
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.RELATIVE_PATH
        )

        val basePath = "${Environment.DIRECTORY_DOCUMENTS}/$ROOT_FOLDER/"
        val selection = "${MediaStore.MediaColumns.MIME_TYPE} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val selectionArgs = arrayOf(MIME_PDF, "$basePath%")
        val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"

        context.contentResolver.query(
            collection,
            projection,
            selection,
            selectionArgs,
            sortOrder
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val dateCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val pathCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val name = cursor.getString(nameCol) ?: continue
                val size = cursor.getLong(sizeCol)
                val modifiedMillis = cursor.getLong(dateCol) * 1000L
                val relPath = cursor.getString(pathCol) ?: ""

                val detectedCategory = extractCategoryFromRelativePath(relPath)
                if (filterCategory != null && detectedCategory != filterCategory) continue

                val contentUri = ContentUris.withAppendedId(collection, id)
                results.add(
                    SavedPdfDocument(
                        uri = contentUri,
                        fileName = name,
                        displayTitle = prettifyTitleFromFileName(name),
                        category = detectedCategory,
                        sizeBytes = size,
                        lastModifiedMillis = modifiedMillis
                    )
                )
            }
        }
        return results
    }

    // ========================================================================
    // Pre-Android 10 (API < 29) Legacy Storage Implementation
    // ========================================================================

    @Suppress("DEPRECATION")
    private fun saveViaLegacyExternalStorage(
        context: Context,
        sourceFile: File,
        fileName: String,
        displayTitle: String,
        category: PdfCategory
    ): SavedPdfDocument {
        val docsRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        val targetDir = File(docsRoot, "$ROOT_FOLDER/${category.folderName}")
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("Unable to create directory: ${targetDir.absolutePath}")
        }

        val destFile = File(targetDir, fileName)
        FileInputStream(sourceFile).use { input ->
            FileOutputStream(destFile).use { output ->
                input.copyTo(output)
            }
        }

        MediaScannerConnection.scanFile(context, arrayOf(destFile.absolutePath), arrayOf(MIME_PDF), null)

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            destFile
        )

        return SavedPdfDocument(
            uri = uri,
            fileName = fileName,
            displayTitle = displayTitle,
            category = category,
            sizeBytes = destFile.length(),
            lastModifiedMillis = destFile.lastModified(),
            filePath = destFile.absolutePath
        )
    }

    @Suppress("DEPRECATION")
    private fun queryLegacyExternalStorage(
        context: Context,
        filterCategory: PdfCategory?
    ): List<SavedPdfDocument> {
        val docsRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        val medvixDir = File(docsRoot, ROOT_FOLDER)
        if (!medvixDir.exists() || !medvixDir.isDirectory) return emptyList()

        val categoriesToScan = if (filterCategory != null) listOf(filterCategory) else PdfCategory.entries
        val results = mutableListOf<SavedPdfDocument>()

        for (cat in categoriesToScan) {
            val subDir = File(medvixDir, cat.folderName)
            val pdfFiles = subDir.listFiles { file ->
                file.isFile && file.extension.equals("pdf", ignoreCase = true)
            } ?: continue

            for (file in pdfFiles) {
                val uri = runCatching {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                }.getOrElse { Uri.fromFile(file) }

                results.add(
                    SavedPdfDocument(
                        uri = uri,
                        fileName = file.name,
                        displayTitle = prettifyTitleFromFileName(file.name),
                        category = cat,
                        sizeBytes = file.length(),
                        lastModifiedMillis = file.lastModified(),
                        filePath = file.absolutePath
                    )
                )
            }
        }

        return results.sortedByDescending { it.lastModifiedMillis }
    }

    // ========================================================================
    // Path & Title Helpers
    // ========================================================================

    private fun extractCategoryFromRelativePath(relativePath: String): PdfCategory {
        // Expected format: "Documents/MedVix/<CategoryFolder>/"
        val trimmed = relativePath.trimEnd('/')
        val folder = trimmed.substringAfterLast('/', "")
        return PdfCategory.fromLabel(folder)
    }

    private fun prettifyTitleFromFileName(fileName: String): String {
        return fileName
            .removeSuffix(".pdf")
            .removePrefix("MedVix_")
            .replace(Regex("_\\d{8}_\\d{6}$"), "")
            .replace('_', ' ')
            .trim()
            .ifBlank { fileName.removeSuffix(".pdf") }
    }
}