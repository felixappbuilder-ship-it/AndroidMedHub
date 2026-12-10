package com.medhurb.app.pdf

import android.content.Context
import com.medhurb.app.pdf.model.AnswerSheetRequest
import com.medhurb.app.pdf.model.ExamPaperRequest
import com.medhurb.app.pdf.model.ExamQuestionItem
import com.medhurb.app.pdf.model.MarkingSchemeItem
import com.medhurb.app.pdf.model.MarkingSchemeRequest
import com.medhurb.app.pdf.model.NoteSectionItem
import com.medhurb.app.pdf.model.PdfDocumentRequest
import com.medhurb.app.pdf.model.RenderedPdfTemplate
import com.medhurb.app.pdf.model.StudyNotesRequest
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Central registry for all MedVix native PDF templates.
 * Reads raw A4 HTML layouts from `assets/pdf_templates/`, applies sensible defaults,
 * and injects `window.__INITIAL_PAYLOAD__` for automatic DOM hydration.
 */
object MedVixPdfTemplates {

    private const val ASSET_DIR = "pdf_templates"

    private const val TEMPLATE_EXAM_PAPER = "mcq_exam_paper.html"
    private const val TEMPLATE_MARKING_SCHEME = "mcq_marking_scheme.html"
    private const val TEMPLATE_STUDY_NOTES = "study_notes.html"
    private const val TEMPLATE_ANSWER_SHEET = "mcq_answer_sheet.html"

    private val templateCache = ConcurrentHashMap<String, String>()

    /**
     * Primary polymorphic entry point: converts any [PdfDocumentRequest] into a ready-to-render
     * [RenderedPdfTemplate] for [MedVixPdfEngine].
     */
    @JvmStatic
    fun render(context: Context, request: PdfDocumentRequest): RenderedPdfTemplate {
        val assetFile = when (request) {
            is ExamPaperRequest -> TEMPLATE_EXAM_PAPER
            is MarkingSchemeRequest -> TEMPLATE_MARKING_SCHEME
            is StudyNotesRequest -> TEMPLATE_STUDY_NOTES
            is AnswerSheetRequest -> TEMPLATE_ANSWER_SHEET
        }

        val payload = request.toPayloadJson().apply {
            applyAutoDefaults(request, this)
        }

        val hydratedHtml = hydrateAssetTemplate(context, assetFile, payload)

        return RenderedPdfTemplate(
            html = hydratedHtml,
            documentTitle = request.documentTitle,
            categoryLabel = request.categoryLabel,
            fileSuffix = request.fileSuffix,
            notificationTitle = request.notificationTitle
        )
    }

    // ========================================================================
    // Convenience Typed Builders
    // ========================================================================

    @JvmStatic
    @JvmOverloads
    fun mcqExamPaper(
        context: Context,
        subject: String,
        series: String,
        examCode: String,
        duration: String,
        questions: List<ExamQuestionItem>,
        subjectSub: String = "",
        candidateName: String = "",
        candidateReg: String = "",
        candidateClass: String = "",
        autoFillDate: Boolean = false
    ): RenderedPdfTemplate {
        val request = ExamPaperRequest(
            subject = subject,
            series = series,
            examCode = examCode.ifBlank { generateExamCode() },
            duration = duration,
            questions = questions,
            subjectSub = subjectSub,
            candidateName = candidateName,
            candidateReg = candidateReg,
            candidateClass = candidateClass,
            autoFillDate = autoFillDate
        )
        return render(context, request)
    }

    @JvmStatic
    @JvmOverloads
    fun mcqMarkingScheme(
        context: Context,
        subject: String,
        examCode: String,
        questions: List<MarkingSchemeItem>,
        date: String? = null
    ): RenderedPdfTemplate {
        val request = MarkingSchemeRequest(
            subject = subject,
            examCode = examCode.ifBlank { generateExamCode() },
            questions = questions,
            date = date ?: formatCurrentDate()
        )
        return render(context, request)
    }

    @JvmStatic
    @JvmOverloads
    fun studyNotes(
        context: Context,
        subject: String,
        topic: String,
        title: String,
        subtitle: String = "",
        author: String = "",
        objectives: List<String> = emptyList(),
        sections: List<NoteSectionItem> = emptyList(),
        contentHtml: String? = null,
        date: String? = null
    ): RenderedPdfTemplate {
        val request = StudyNotesRequest(
            subject = subject,
            topic = topic,
            title = title,
            subtitle = subtitle,
            author = author,
            date = date ?: formatCurrentDate(),
            objectives = objectives,
            sections = sections,
            contentHtml = contentHtml
        )
        return render(context, request)
    }

    @JvmStatic
    @JvmOverloads
    fun mcqAnswerSheet(
        context: Context,
        examCode: String,
        questionCount: Int,
        options: List<String> = listOf("A", "B", "C", "D", "E"),
        studentName: String = "",
        registrationNumber: String = "",
        institution: String = "",
        autoFillDate: Boolean = false
    ): RenderedPdfTemplate {
        val request = AnswerSheetRequest(
            examCode = examCode.ifBlank { generateExamCode() },
            questionCount = questionCount,
            options = options,
            studentName = studentName,
            registrationNumber = registrationNumber,
            institution = institution,
            autoFillDate = autoFillDate
        )
        return render(context, request)
    }

    // ========================================================================
    // Internal Asset Loading & Auto-Defaults
    // ========================================================================

    private fun applyAutoDefaults(request: PdfDocumentRequest, payload: JSONObject) {
        when (request) {
            is ExamPaperRequest -> {
                if (payload.optString("academicYear").isBlank()) {
                    payload.put("academicYear", currentAcademicYear())
                }
                if (payload.optString("examCode").isBlank()) {
                    payload.put("examCode", generateExamCode())
                }
                if (request.autoFillDate && !payload.has("date")) {
                    payload.put("date", formatCurrentDate())
                }
            }
            is MarkingSchemeRequest -> {
                if (payload.optString("date").isBlank()) {
                    payload.put("date", formatCurrentDate())
                }
            }
            is StudyNotesRequest -> {
                if (payload.optString("date").isBlank()) {
                    payload.put("date", formatCurrentDate())
                }
            }
            is AnswerSheetRequest -> {
                if (payload.optString("examCode").isBlank()) {
                    payload.put("examCode", generateExamCode())
                }
                if (request.autoFillDate && !payload.has("date")) {
                    payload.put("date", formatCurrentDate())
                }
            }
        }
    }

    private fun hydrateAssetTemplate(
        context: Context,
        assetFileName: String,
        payload: JSONObject
    ): String {
        val rawHtml = loadRawAssetTemplate(context, assetFileName)

        // Escape "</" so text containing "</script>" never terminates the inline script tag early
        val safeJson = payload.toString().replace("</", "<\\/")
        val bootstrapScript = "<script>window.__INITIAL_PAYLOAD__ = $safeJson;</script>"

        return if (rawHtml.contains("</body>", ignoreCase = true)) {
            rawHtml.replaceFirst(Regex("</body>", RegexOption.IGNORE_CASE), "$bootstrapScript\n</body>")
        } else {
            "$rawHtml\n$bootstrapScript"
        }
    }

    private fun loadRawAssetTemplate(context: Context, assetFileName: String): String {
        return templateCache.getOrPut(assetFileName) {
            context.applicationContext.assets
                .open("$ASSET_DIR/$assetFileName")
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
        }
    }

    @JvmStatic
    fun clearTemplateCache() {
        templateCache.clear()
    }

    @JvmStatic
    fun formatCurrentDate(date: Date = Date()): String {
        return SimpleDateFormat("dd MMM yyyy", Locale.ENGLISH).format(date)
    }

    @JvmStatic
    fun currentAcademicYear(calendar: Calendar = Calendar.getInstance()): String {
        val year = calendar.get(Calendar.YEAR)
        val month = calendar.get(Calendar.MONTH) // 0-indexed: Calendar.AUGUST == 7
        return if (month >= Calendar.AUGUST) {
            "$year/${year + 1}"
        } else {
            "${year - 1}/$year"
        }
    }

    @JvmStatic
    fun generateExamCode(): String {
        val number = (1_000_000..9_999_999).random()
        return number.toString()
    }
}