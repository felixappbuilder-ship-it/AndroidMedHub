package com.medhurb.app.pdf.model

import android.os.Bundle
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Standardized document categories used across template builders,
 * MediaStore subfolder organization (Documents/MedVix/<folderName>),
 * and PdfManagerActivity filter tabs.
 */
enum class PdfCategory(
    val label: String,
    val folderName: String
) {
    EXAMS("Exams", "Exams"),
    MARKING_SCHEMES("Marking Schemes", "Marking Schemes"),
    STUDY_NOTES("Study Notes", "Study Notes"),
    ANSWER_SHEETS("Answer Sheets", "Answer Sheets"),
    OTHER("Other", "Other");

    companion object {
        @JvmStatic
        fun fromLabel(label: String?): PdfCategory {
            if (label.isNullOrBlank()) return OTHER
            return entries.firstOrNull {
                it.label.equals(label.trim(), ignoreCase = true) ||
                    it.folderName.equals(label.trim(), ignoreCase = true)
            } ?: OTHER
        }
    }
}

/**
 * Immutable output contract produced by [com.medhurb.app.pdf.MedVixPdfTemplates]
 * and consumed by [com.medhurb.app.pdf.MedVixPdfEngine].
 */
data class RenderedPdfTemplate @JvmOverloads constructor(
    val html: String,
    val documentTitle: String,
    val categoryLabel: String = PdfCategory.OTHER.label,
    val fileSuffix: String = "",
    val notificationTitle: String = "PDF Document Ready",
    val explicitFileName: String? = null,
    val route: String? = null
) {
    val category: PdfCategory
        get() = PdfCategory.fromLabel(categoryLabel)

    /**
     * Produces a safe, collision-resistant `.pdf` filename (unless [explicitFileName] is supplied).
     */
    fun resolveOutputFileName(now: Date = Date()): String {
        if (!explicitFileName.isNullOrBlank()) {
            val cleaned = sanitizeSegment(explicitFileName.removeSuffix(".pdf"))
            return "$cleaned.pdf"
        }

        val safeTitle = sanitizeSegment(documentTitle).take(48).trimEnd('_')
        val safeSuffix = sanitizeSegment(fileSuffix).take(24).trimEnd('_')
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now)

        return buildString {
            append("MedVix_")
            if (safeTitle.isNotEmpty()) {
                append(safeTitle)
                append('_')
            }
            if (safeSuffix.isNotEmpty() && !safeTitle.endsWith(safeSuffix, ignoreCase = true)) {
                append(safeSuffix)
                append('_')
            }
            append(timestamp)
            append(".pdf")
        }
    }

    /**
     * Writes [html] to a temporary staging file in [stagingDir] so [MedVixPdfGenerationService]
     * can load large exams (100+ questions / embedded diagrams) without exceeding Binder IPC limits.
     */
    fun writeHtmlToStagingFile(stagingDir: File, jobId: String): File {
        if (!stagingDir.exists()) {
            stagingDir.mkdirs()
        }
        val stagedFile = File(stagingDir, "stage_$jobId.html")
        stagedFile.writeText(html, Charsets.UTF_8)
        return stagedFile
    }

    /**
     * Serializes lightweight metadata + staged HTML file path for Intent / Service handoff.
     */
    fun toServiceExtras(stagedHtmlPath: String, jobId: String): Bundle = Bundle().apply {
        putString(EXTRA_JOB_ID, jobId)
        putString(EXTRA_STAGED_HTML_PATH, stagedHtmlPath)
        putString(EXTRA_DOCUMENT_TITLE, documentTitle)
        putString(EXTRA_CATEGORY_LABEL, categoryLabel)
        putString(EXTRA_FILE_SUFFIX, fileSuffix)
        putString(EXTRA_NOTIFICATION_TITLE, notificationTitle)
        putString(EXTRA_EXPLICIT_FILE_NAME, explicitFileName)
        putString(EXTRA_ROUTE, route)
    }

    companion object {
        const val EXTRA_JOB_ID = "medvix.pdf.extra.JOB_ID"
        const val EXTRA_STAGED_HTML_PATH = "medvix.pdf.extra.STAGED_HTML_PATH"
        const val EXTRA_DOCUMENT_TITLE = "medvix.pdf.extra.DOCUMENT_TITLE"
        const val EXTRA_CATEGORY_LABEL = "medvix.pdf.extra.CATEGORY_LABEL"
        const val EXTRA_FILE_SUFFIX = "medvix.pdf.extra.FILE_SUFFIX"
        const val EXTRA_NOTIFICATION_TITLE = "medvix.pdf.extra.NOTIFICATION_TITLE"
        const val EXTRA_EXPLICIT_FILE_NAME = "medvix.pdf.extra.EXPLICIT_FILE_NAME"
        const val EXTRA_ROUTE = "medvix.pdf.extra.ROUTE"

        private val INVALID_FILENAME_CHARS = Regex("[^a-zA-Z0-9._-]+")
        private val MULTIPLE_UNDERSCORES = Regex("_+")

        @JvmStatic
        fun sanitizeSegment(raw: String): String {
            return raw.trim()
                .replace(INVALID_FILENAME_CHARS, "_")
                .replace(MULTIPLE_UNDERSCORES, "_")
                .trim('_')
        }

        /**
         * Reconstructs a [RenderedPdfTemplate] inside [MedVixPdfGenerationService] from its staged HTML file.
         */
        @JvmStatic
        fun fromServiceExtras(extras: Bundle): RenderedPdfTemplate? {
            val stagedPath = extras.getString(EXTRA_STAGED_HTML_PATH) ?: return null
            val stagedFile = File(stagedPath)
            if (!stagedFile.exists()) return null

            val htmlContent = stagedFile.readText(Charsets.UTF_8)
            return RenderedPdfTemplate(
                html = htmlContent,
                documentTitle = extras.getString(EXTRA_DOCUMENT_TITLE) ?: "MedVix Document",
                categoryLabel = extras.getString(EXTRA_CATEGORY_LABEL) ?: PdfCategory.OTHER.label,
                fileSuffix = extras.getString(EXTRA_FILE_SUFFIX) ?: "",
                notificationTitle = extras.getString(EXTRA_NOTIFICATION_TITLE) ?: "PDF Document Ready",
                explicitFileName = extras.getString(EXTRA_EXPLICIT_FILE_NAME),
                route = extras.getString(EXTRA_ROUTE)
            )
        }
    }
}