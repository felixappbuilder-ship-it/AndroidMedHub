package com.medhurb.app.pdf

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.medhurb.app.pdf.model.AnswerSheetRequest
import com.medhurb.app.pdf.model.ExamPaperRequest
import com.medhurb.app.pdf.model.MarkingSchemeRequest
import com.medhurb.app.pdf.model.PdfCategory
import com.medhurb.app.pdf.model.PdfDocumentRequest
import com.medhurb.app.pdf.model.RenderedPdfTemplate
import com.medhurb.app.pdf.model.StudyNotesRequest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * Per-export callback passed by the screen that initiated a PDF creation request.
 * All methods are invoked on the Android main thread.
 */
fun interface PdfGenerationCallback {
    fun onSuccess(document: SavedPdfDocument)

    fun onStarted(jobId: String, documentTitle: String) {}

    fun onError(error: String) {}
}

/**
 * Global observer interface used by UI screens (such as [com.medhurb.app.pages.PdfManagerActivity])
 * to display live background export banners and auto-refresh the document list on completion.
 */
interface PdfEngineListener {
    fun onExportStateChanged(activeJobsCount: Int, currentDocumentTitle: String?)
    fun onDocumentSaved(document: SavedPdfDocument)
    fun onExportError(documentTitle: String, error: String)
}

/**
 * Primary native entry point for all MedVix PDF exports.
 * Screens pass a typed [PdfDocumentRequest] or [RenderedPdfTemplate] here and the engine
 * coordinates template hydration, foreground service execution, and completion callbacks.
 */
object MedVixPdfEngine {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val prepExecutor = Executors.newSingleThreadExecutor()

    private val callbacks = ConcurrentHashMap<String, PdfGenerationCallback>()
    private val activeJobTitles = ConcurrentHashMap<String, String>()
    private val listeners = CopyOnWriteArraySet<PdfEngineListener>()

    @Volatile
    private var currentRunningTitle: String? = null

    // ========================================================================
    // Primary Public Entry Points
    // ========================================================================

    /**
     * Hydrates any typed [PdfDocumentRequest] (Exam, Marking Scheme, Study Notes, Answer Sheet)
     * and dispatches it to [MedVixPdfGenerationService] in the background.
     *
     * @return Unique `jobId` tracking this export request.
     */
    @JvmStatic
    @JvmOverloads
    fun createPdf(
        context: Context,
        request: PdfDocumentRequest,
        callback: PdfGenerationCallback? = null
    ): String {
        val appContext = context.applicationContext
        val jobId = UUID.randomUUID().toString()
        val title = request.documentTitle

        if (callback != null) {
            callbacks[jobId] = callback
        }
        activeJobTitles[jobId] = title
        notifyStateChanged()

        prepExecutor.execute {
            try {
                val rendered = MedVixPdfTemplates.render(appContext, request)
                enqueueServiceJob(appContext, jobId, rendered)
            } catch (e: Exception) {
                onJobFailed(
                    jobId = jobId,
                    documentTitle = title,
                    error = e.message ?: "Failed to prepare PDF template."
                )
            }
        }

        return jobId
    }

    /**
     * Enqueues an already-hydrated [RenderedPdfTemplate] for background rendering.
     *
     * @return Unique `jobId` tracking this export request.
     */
    @JvmStatic
    @JvmOverloads
    fun generate(
        context: Context,
        template: RenderedPdfTemplate,
        callback: PdfGenerationCallback? = null
    ): String {
        val appContext = context.applicationContext
        val jobId = UUID.randomUUID().toString()

        if (callback != null) {
            callbacks[jobId] = callback
        }
        activeJobTitles[jobId] = template.documentTitle
        notifyStateChanged()

        prepExecutor.execute {
            try {
                enqueueServiceJob(appContext, jobId, template)
            } catch (e: Exception) {
                onJobFailed(
                    jobId = jobId,
                    documentTitle = template.documentTitle,
                    error = e.message ?: "Failed to start PDF generation service."
                )
            }
        }

        return jobId
    }

    // ========================================================================
    // Typed Convenience Overloads
    // ========================================================================

    @JvmStatic
    @JvmOverloads
    fun generateExam(
        context: Context,
        request: ExamPaperRequest,
        callback: PdfGenerationCallback? = null
    ): String = createPdf(context, request, callback)

    @JvmStatic
    @JvmOverloads
    fun generateMarkingScheme(
        context: Context,
        request: MarkingSchemeRequest,
        callback: PdfGenerationCallback? = null
    ): String = createPdf(context, request, callback)

    @JvmStatic
    @JvmOverloads
    fun generateNotes(
        context: Context,
        request: StudyNotesRequest,
        callback: PdfGenerationCallback? = null
    ): String = createPdf(context, request, callback)

    @JvmStatic
    @JvmOverloads
    fun generateAnswerSheet(
        context: Context,
        request: AnswerSheetRequest,
        callback: PdfGenerationCallback? = null
    ): String = createPdf(context, request, callback)

    @JvmStatic
    @JvmOverloads
    fun generateFromHtml(
        context: Context,
        htmlContent: String,
        documentTitle: String,
        category: PdfCategory = PdfCategory.OTHER,
        callback: PdfGenerationCallback? = null
    ): String {
        val template = RenderedPdfTemplate(
            html = htmlContent,
            documentTitle = documentTitle,
            categoryLabel = category.label
        )
        return generate(context, template, callback)
    }

    // ========================================================================
    // Live State & Listener Registration (Used by PdfManagerActivity)
    // ========================================================================

    @JvmStatic
    fun addListener(listener: PdfEngineListener) {
        listeners.add(listener)
        mainHandler.post {
            listener.onExportStateChanged(activeJobTitles.size, currentRunningTitle)
        }
    }

    @JvmStatic
    fun removeListener(listener: PdfEngineListener) {
        listeners.remove(listener)
    }

    @JvmStatic
    fun isExporting(): Boolean = activeJobTitles.isNotEmpty()

    @JvmStatic
    fun activeJobCount(): Int = activeJobTitles.size

    @JvmStatic
    fun currentExportTitle(): String? = currentRunningTitle

    // ========================================================================
    // Internal Service Lifecycle Hooks (Called by MedVixPdfGenerationService)
    // ========================================================================

    internal fun onJobStarted(jobId: String, documentTitle: String) {
        activeJobTitles[jobId] = documentTitle
        currentRunningTitle = documentTitle
        mainHandler.post {
            callbacks[jobId]?.onStarted(jobId, documentTitle)
            notifyStateChangedOnMain()
        }
    }

    internal fun onJobCompleted(jobId: String, document: SavedPdfDocument) {
        activeJobTitles.remove(jobId)
        if (activeJobTitles.isEmpty()) {
            currentRunningTitle = null
        }
        val callback = callbacks.remove(jobId)

        mainHandler.post {
            callback?.onSuccess(document)
            listeners.forEach { it.onDocumentSaved(document) }
            notifyStateChangedOnMain()
        }
    }

    internal fun onJobFailed(jobId: String, documentTitle: String, error: String) {
        activeJobTitles.remove(jobId)
        if (activeJobTitles.isEmpty()) {
            currentRunningTitle = null
        }
        val callback = callbacks.remove(jobId)

        mainHandler.post {
            callback?.onError(error)
            listeners.forEach { it.onExportError(documentTitle, error) }
            notifyStateChangedOnMain()
        }
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    private fun enqueueServiceJob(
        appContext: Context,
        jobId: String,
        template: RenderedPdfTemplate
    ) {
        val serviceIntent = MedVixPdfGenerationService.buildStartIntent(
            context = appContext,
            template = template,
            jobId = jobId
        )
        ContextCompat.startForegroundService(appContext, serviceIntent)
    }

    private fun notifyStateChanged() {
        mainHandler.post { notifyStateChangedOnMain() }
    }

    private fun notifyStateChangedOnMain() {
        val count = activeJobTitles.size
        val title = currentRunningTitle ?: activeJobTitles.values.firstOrNull()
        listeners.forEach { it.onExportStateChanged(count, title) }
    }
}