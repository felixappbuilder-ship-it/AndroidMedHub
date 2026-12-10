package com.medhurb.app.pdf.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * Sealed hierarchy representing any supported native PDF export request in MedVix.
 * Each request self-serializes into the exact JSON schema expected by its HTML asset template.
 */
sealed interface PdfDocumentRequest {
    val documentTitle: String
    val categoryLabel: String
    val fileSuffix: String
    val notificationTitle: String

    fun toPayloadJson(): JSONObject
}

// ============================================================================
// 1. MCQ EXAMINATION PAPER (assets/pdf_templates/mcq_exam_paper.html)
// ============================================================================

data class ExamQuestionItem(
    val stem: String,
    val options: List<String>,
    val number: Int? = null,
    val marks: Int = 1,
    val image: String? = null,
    val imageLabel: String? = null,
    val imageAlt: String? = null,
    val imageCaption: String? = null
) {
    fun toJson(fallbackNumber: Int): JSONObject = JSONObject().apply {
        put("number", number ?: fallbackNumber)
        put("question", stem)
        put("marks", marks)
        put("options", JSONArray(options))
        if (!image.isNullOrBlank()) {
            put("image", image)
            if (!imageLabel.isNullOrBlank()) put("imageLabel", imageLabel)
            if (!imageAlt.isNullOrBlank()) put("imageAlt", imageAlt)
            if (!imageCaption.isNullOrBlank()) put("imageCaption", imageCaption)
        }
    }
}

data class ExamPaperRequest(
    val subject: String,
    val series: String,
    val examCode: String,
    val duration: String,
    val questions: List<ExamQuestionItem>,
    val subjectSub: String = "",
    val durationSub: String = "Time allowed",
    val title: String? = null,
    val subtitle: String? = null,
    val eyebrow: String? = null,
    val docTag: String = "EXAMINATION PAPER",
    val academicYear: String? = null,
    val optionLetters: List<String> = listOf("A", "B", "C", "D", "E"),
    val totalMarks: Int? = null,
    val marksSub: String = "1 mark per question",
    val candidateName: String = "",
    val candidateReg: String = "",
    val candidateClass: String = "",
    val date: String? = null,
    val autoFillDate: Boolean = false,
    val answerSheetUrl: String? = null,
    val markingSchemeUrl: String? = null
) : PdfDocumentRequest {

    override val documentTitle: String
        get() = "$subject - $series"

    override val categoryLabel: String
        get() = "Exams"

    override val fileSuffix: String
        get() = "Exam_$examCode"

    override val notificationTitle: String
        get() = "Exam Paper Ready"

    override fun toPayloadJson(): JSONObject = JSONObject().apply {
        val computedMarks = totalMarks ?: questions.sumOf { it.marks }.takeIf { it > 0 } ?: questions.size

        put("docTag", docTag)
        put("subject", subject)
        put("subjectSub", subjectSub)
        put("series", series)
        put("examCode", examCode)
        put("duration", duration)
        put("durationSub", durationSub)
        put("questionCount", questions.size)
        put("totalMarks", computedMarks)
        put("marksSub", marksSub)
        put("optionLetters", JSONArray(optionLetters))
        put("autoFillDate", autoFillDate)

        if (!title.isNullOrBlank()) put("title", title)
        if (!subtitle.isNullOrBlank()) put("subtitle", subtitle)
        if (!eyebrow.isNullOrBlank()) put("eyebrow", eyebrow)
        if (!academicYear.isNullOrBlank()) put("academicYear", academicYear)
        if (candidateName.isNotBlank()) put("candidateName", candidateName)
        if (candidateReg.isNotBlank()) put("candidateReg", candidateReg)
        if (candidateClass.isNotBlank()) put("candidateClass", candidateClass)
        if (date != null) put("date", date)
        if (!answerSheetUrl.isNullOrBlank()) put("answerSheetUrl", answerSheetUrl)
        if (!markingSchemeUrl.isNullOrBlank()) put("markingSchemeUrl", markingSchemeUrl)

        val questionsArray = JSONArray()
        questions.forEachIndexed { index, item ->
            questionsArray.put(item.toJson(index + 1))
        }
        put("questions", questionsArray)
    }
}

// ============================================================================
// 2. MCQ MARKING SCHEME (assets/pdf_templates/mcq_marking_scheme.html)
// ============================================================================

data class MarkingSchemeItem(
    val stem: String,
    val answerLetter: String,
    val answerText: String,
    val explanation: String = "",
    val highYield: List<String> = emptyList(),
    val clinicalOverview: String? = null,
    val image: String? = null,
    val imageAlt: String? = null,
    val imageCaption: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("question", stem)
        put("answerLetter", answerLetter)
        put("answerText", answerText)
        if (explanation.isNotBlank()) put("explanation", explanation)
        if (highYield.isNotEmpty()) put("highYield", JSONArray(highYield))
        if (!clinicalOverview.isNullOrBlank()) put("clinicalOverview", clinicalOverview)
        if (!image.isNullOrBlank()) {
            put("image", image)
            if (!imageAlt.isNullOrBlank()) put("imageAlt", imageAlt)
            if (!imageCaption.isNullOrBlank()) put("imageCaption", imageCaption)
        }
    }
}

data class MarkingSchemeRequest(
    val subject: String,
    val examCode: String,
    val questions: List<MarkingSchemeItem>,
    val date: String? = null
) : PdfDocumentRequest {

    override val documentTitle: String
        get() = "$subject - Marking Scheme"

    override val categoryLabel: String
        get() = "Marking Schemes"

    override val fileSuffix: String
        get() = "Scheme_$examCode"

    override val notificationTitle: String
        get() = "Marking Scheme Ready"

    override fun toPayloadJson(): JSONObject = JSONObject().apply {
        put("subject", subject)
        put("examCode", examCode)
        if (!date.isNullOrBlank()) put("date", date)

        val itemsArray = JSONArray()
        questions.forEach { itemsArray.put(it.toJson()) }
        put("questions", itemsArray)
    }
}

// ============================================================================
// 3. STUDY NOTES (assets/pdf_templates/study_notes.html)
// ============================================================================

data class NoteCallout(
    val title: String,
    val text: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("title", title)
        put("text", text)
    }
}

data class NoteSectionItem(
    val heading: String? = null,
    val subheading: String? = null,
    val body: String? = null,
    val bodyHtml: String? = null,
    val paragraphs: List<String> = emptyList(),
    val bullets: List<String> = emptyList(),
    val callout: NoteCallout? = null,
    val highYield: List<String> = emptyList(),
    val image: String? = null,
    val imageAlt: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        if (!heading.isNullOrBlank()) put("heading", heading)
        if (!subheading.isNullOrBlank()) put("subheading", subheading)
        if (!body.isNullOrBlank()) put("body", body)
        if (!bodyHtml.isNullOrBlank()) put("bodyHtml", bodyHtml)
        if (paragraphs.isNotEmpty()) put("paragraphs", JSONArray(paragraphs))
        if (bullets.isNotEmpty()) put("bullets", JSONArray(bullets))
        if (callout != null) put("callout", callout.toJson())
        if (highYield.isNotEmpty()) put("highYield", JSONArray(highYield))
        if (!image.isNullOrBlank()) {
            put("image", image)
            if (!imageAlt.isNullOrBlank()) put("imageAlt", imageAlt)
        }
    }
}

data class StudyNotesRequest(
    val subject: String,
    val topic: String,
    val title: String,
    val subtitle: String = "",
    val author: String = "",
    val date: String? = null,
    val eyebrow: String? = null,
    val docTag: String = "STUDY NOTES",
    val objectives: List<String> = emptyList(),
    val sections: List<NoteSectionItem> = emptyList(),
    val contentHtml: String? = null
) : PdfDocumentRequest {

    override val documentTitle: String
        get() = title

    override val categoryLabel: String
        get() = "Study Notes"

    override val fileSuffix: String
        get() = "Notes"

    override val notificationTitle: String
        get() = "Study Notes Ready"

    override fun toPayloadJson(): JSONObject = JSONObject().apply {
        put("docTag", docTag)
        put("subject", subject)
        put("topic", topic)
        put("title", title)
        put("subtitle", subtitle)
        put("author", author)
        if (!eyebrow.isNullOrBlank()) put("eyebrow", eyebrow)
        if (!date.isNullOrBlank()) put("date", date)
        if (objectives.isNotEmpty()) put("objectives", JSONArray(objectives))

        if (contentHtml != null) {
            put("contentHtml", contentHtml)
        } else if (sections.isNotEmpty()) {
            val sectionsArray = JSONArray()
            sections.forEach { sectionsArray.put(it.toJson()) }
            put("sections", sectionsArray)
        }
    }
}

// ============================================================================
// 4. MCQ ANSWER SHEET (assets/pdf_templates/mcq_answer_sheet.html)
// ============================================================================

data class AnswerSheetRequest(
    val examCode: String,
    val questionCount: Int,
    val options: List<String> = listOf("A", "B", "C", "D", "E"),
    val markedAnswers: Map<Int, String> = emptyMap(),
    val studentName: String = "",
    val registrationNumber: String = "",
    val institution: String = "",
    val date: String? = null,
    val autoFillDate: Boolean = false
) : PdfDocumentRequest {

    override val documentTitle: String
        get() = "MCQ Answer Sheet ($examCode)"

    override val categoryLabel: String
        get() = "Answer Sheets"

    override val fileSuffix: String
        get() = "AnswerSheet_$examCode"

    override val notificationTitle: String
        get() = "Answer Sheet Ready"

    override fun toPayloadJson(): JSONObject = JSONObject().apply {
        put("examCode", examCode)
        put("questionCount", questionCount)
        put("options", JSONArray(options))
        put("studentName", studentName)
        put("registrationNumber", registrationNumber)
        put("institution", institution)
        put("autoFillDate", autoFillDate)
        if (date != null) put("date", date)

        if (markedAnswers.isNotEmpty()) {
            val marksObj = JSONObject()
            markedAnswers.forEach { (qNum, letter) ->
                marksObj.put(qNum.toString(), letter)
            }
            put("markedAnswers", marksObj)
        }
    }
}