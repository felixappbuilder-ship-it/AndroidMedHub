package com.medhurb.app.data.repository

import com.medhurb.app.core.network.ConvexClient
import com.medhurb.app.core.network.NetworkMonitor
import com.medhurb.app.data.local.dao.AnalyticsDao
import com.medhurb.app.data.local.dao.ExamDao
import com.medhurb.app.data.local.dao.UserDao
import com.medhurb.app.data.local.entity.AnalyticsEntity
import com.medhurb.app.data.local.entity.ExamEntity
import com.medhurb.app.data.local.prefs.AppPreferences
import com.medhurb.app.data.sync.SyncManager
import com.medhurb.app.domain.intelligence.ConceptSnapshot
import com.medhurb.app.domain.intelligence.EngineMonitorReport
import com.medhurb.app.domain.intelligence.ExamResultInput
import com.medhurb.app.domain.intelligence.IngestSummary
import com.medhurb.app.domain.intelligence.LearnerSummary
import com.medhurb.app.domain.intelligence.MedVixEngine
import com.medhurb.app.domain.intelligence.MedVixNarrator
import com.medhurb.app.domain.intelligence.ModeContext
import com.medhurb.app.domain.intelligence.ModeRecommendation
import com.medhurb.app.domain.intelligence.NarrativeContext
import com.medhurb.app.domain.intelligence.ProperScoreResult
import com.medhurb.app.domain.intelligence.QuestionCandidate
import com.medhurb.app.domain.intelligence.QuestionSelectionResult
import com.medhurb.app.domain.intelligence.RawEventInput
import com.medhurb.app.domain.intelligence.ReviewPlan
import com.medhurb.app.domain.intelligence.SessionSummaryInput
import com.medhurb.app.domain.intelligence.prettifyConcept
import com.medhurb.app.domain.rating.PerformanceRatingConstants
import com.medhurb.app.domain.rating.PerformanceRatingEngine
import com.medhurb.app.domain.rating.RankInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * ============================================================================
 * MedVix Analytics, Intelligence & Study Planner Repository
 * ============================================================================
 * Consolidates:
 *  - `medvix.js` (non-throwing singleton facade wiring MedVixEngine + MedVixNarrator
 *    + Room exam replay)
 *  - `analytics.js` (offline exam aggregation, weak-area detection, engine-backed
 *    learning digests, competitive rating summary, and cached-first leaderboard)
 *  - `performance-ai.js` (local Room-persisted adaptive study timetable planner)
 */
object AnalyticsConstants {
    const val CACHE_KEY_FULL_ANALYTICS = "full_analytics"
    const val CACHE_KEY_LEADERBOARD = "leaderboard"
    const val CACHE_KEY_STUDY_PLANNER = "study_planner_state"
    const val LEADERBOARD_TTL_MS = 5 * 60 * 1000L

    const val MASTERY_EXPERT = 90.0
    const val MASTERY_ADVANCED = 80.0
    const val MASTERY_INTERMEDIATE = 70.0
    const val MASTERY_BEGINNER = 60.0
}

// ============================================================================
// DATA MODELS — ENGINE DIGEST & ANALYTICS
// ============================================================================

@Serializable
data class ReviewTargetItem(
    val conceptId: String,
    val subject: String,
    val topic: String,
    val urgency: Double,
    val mastery: Double,
    val pRetrieval: Double,
    val ci90: List<Double>,
    val evidenceCount: Int
)

@Serializable
data class NarratedConceptCard(
    val conceptId: String,
    val subject: String,
    val topic: String,
    val mastery: Double,
    val pRetrieval: Double,
    val narration: String
)

@Serializable
data class LearningDigest(
    val digest: String,
    val weakest: List<NarratedConceptCard>,
    val retentionRisks: List<NarratedConceptCard>,
    val topReviewTargets: List<NarratedConceptCard>,
    val brier: ProperScoreResult,
    val conceptCount: Int,
    val register: String
)

@Serializable
data class LocalAIInsights(
    val source: String = "medvix-local",
    val insights: List<String>,
    val recommendations: List<String>,
    val focusTopics: List<String>,
    val digest: String,
    val brier: ProperScoreResult
)

@Serializable
data class WeakAreaItem(
    val subject: String,
    val topic: String,
    val conceptId: String,
    val averageScore: Double,
    val attempts: Int,
    val priority: String,
    val engineMastery: Double? = null,
    val engineRetrieval: Double? = null,
    val engineConceptCount: Int = 0
)

@Serializable
data class AnalyticsSummary(
    val totalExams: Int,
    val totalQuestions: Int,
    val totalCorrect: Int,
    val averageScore: Double,
    val bestScore: Double,
    val worstScore: Double,
    val totalTimeSpentSec: Long,
    val averageTimePerQuestionSec: Double,
    val streakDays: Int
)

@Serializable
data class DailyTrendPoint(
    val date: String,
    val averageScore: Double,
    val examCount: Int
)

@Serializable
data class AnalyticsTrends(
    val scoreTrend: Double,
    val recentAverage: Double,
    val previousAverage: Double,
    val dailyPoints: List<DailyTrendPoint>
)

@Serializable
data class SubjectAnalyticsItem(
    val subject: String,
    val examCount: Int,
    val totalQuestions: Int,
    val totalCorrect: Int,
    val accuracy: Double,
    val masteryLevel: String,
    val engineMastery: Double? = null,
    val engineRetrieval: Double? = null,
    val recentTopics: List<String> = emptyList()
)

@Serializable
data class StudyPatterns(
    val mostActiveHour: Int?,
    val averageSessionDurationSec: Double,
    val sessionsLast7Days: Int,
    val consistencyScore: Double
)

@Serializable
data class UserRatingSummary(
    val userId: String,
    val rating: Double,
    val rankInfo: RankInfo,
    val ewma: Double,
    val completedExams: Int,
    val reliability: Double,
    val integrityScore: Double
)

@Serializable
data class LeaderboardEntry(
    val rank: Int,
    val userId: String,
    val name: String,
    val rating: Double,
    val rankLabel: String,
    val examsCompleted: Int,
    val avatarUrl: String? = null
)

@Serializable
data class RatingHistoryPoint(
    val examId: String,
    val dateIso: String,
    val ratingAfter: Double,
    val delta: Double,
    val performanceRatio: Double,
    val rankLabel: String
)

@Serializable
data class FullAnalyticsReport(
    val generatedAtMs: Long,
    val summary: AnalyticsSummary,
    val trends: AnalyticsTrends,
    val subjectAnalysis: List<SubjectAnalyticsItem>,
    val studyPatterns: StudyPatterns,
    val weakAreas: List<WeakAreaItem>,
    val recommendations: List<String>,
    val rating: UserRatingSummary,
    val aiInsights: LocalAIInsights
)

// ============================================================================
// DATA MODELS — STUDY PLANNER (`performance-ai.js` PARITY)
// ============================================================================

@Serializable
data class PlannerSlot(
    val time: String,
    val subject: String,
    val activity: String,
    val durationMinutes: Int,
    val colorHex: String
)

@Serializable
data class PlannerDaySchedule(
    val dayIndex: Int,
    val dateIso: String,
    val dateShort: String,
    val slots: List<PlannerSlot>
)

@Serializable
data class PlannerParams(
    val examDateIso: String,
    val subjects: List<String>,
    val hoursPerDay: Double,
    val weakSubjects: List<String>,
    val preferredTimes: List<String>
)

@Serializable
data class GeneratedStudyPlan(
    val examDateIso: String,
    val daysLeft: Int,
    val hoursPerDay: Double,
    val subjects: List<String>,
    val weakSubjects: List<String>,
    val preferredTimes: List<String>,
    val schedule: List<PlannerDaySchedule>,
    val summaryText: String,
    val generatedAtMs: Long
)

@Serializable
data class PlannerChecklistItem(
    val id: String,
    val dateIso: String,
    val title: String,
    val subject: String,
    val completed: Boolean = false
)

@Serializable
data class StudyPlannerState(
    val adoptedPlan: GeneratedStudyPlan,
    val topics: List<String>,
    val checklist: List<PlannerChecklistItem>,
    val lastParams: PlannerParams
)

// ============================================================================
// REPOSITORY IMPLEMENTATION
// ============================================================================

class AnalyticsRepository(
    private val examDao: ExamDao,
    private val userDao: UserDao,
    private val analyticsDao: AnalyticsDao,
    private val appPreferences: AppPreferences,
    private val syncManager: SyncManager,
    private val networkMonitor: NetworkMonitor,
    private val ratingEngine: PerformanceRatingEngine
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val initMutex = Mutex()
    private var initialized = false
    private var engineInstance: MedVixEngine? = null
    private var narratorInstance: MedVixNarrator? = null

    private var lastDraftPlan: GeneratedStudyPlan? = null
    private var lastPlannerParams: PlannerParams? = null
    private var regenerationCount: Int = 0

    private val _plannerState = MutableStateFlow<StudyPlannerState?>(null)
    val plannerState: StateFlow<StudyPlannerState?> = _plannerState.asStateFlow()

    // ========================================================================
    // SECTION 1 — `medvix.js` INTEGRATION FACADE
    // ========================================================================

    /**
     * Thread-safe singleton bootstrap that replays all completed Room exams
     * chronologically through [MedVixEngine] so every Bayesian/ACT-R/IRT state
     * is deterministically reconstructed from local persistence.
     */
    suspend fun bootstrap(): Boolean = initMutex.withLock {
        if (initialized && engineInstance != null && narratorInstance != null) {
            return@withLock true
        }
        return@withLock try {
            val eng = MedVixEngine()
            val nar = MedVixNarrator(defaultRegister = "friendly")
            val currentUser = userDao.getCurrentUser()
            val learnerId = currentUser?.serverId ?: currentUser?.id ?: "local"

            val completedExams = examDao.getAllCompleted()
                .map { it to extractExamTimestampSec(it) }
                .sortedBy { it.second }

            for ((exam, tsSec) in completedExams) {
                val input = examEntityToEngineInput(exam, tsSec)
                if (input.questions.isNotEmpty()) {
                    eng.ingestExam(input, learnerId)
                }
            }

            // Pull read-only competitive rating metadata (never feeds into mastery)
            val userJson = currentUser?.rawJson?.let { runCatching { JSONObject(it) }.getOrNull() }
            val rating = userJson?.optDouble("rating", PerformanceRatingConstants.BASE_RATING)
                ?.takeIf { it.isFinite() } ?: PerformanceRatingConstants.BASE_RATING
            val rankInfo = ratingEngine.getRank(rating)
            eng.competitivePull(
                rating = rating,
                rankNumber = rankInfo.rankNumber,
                rankLabel = rankInfo.rankLabel
            )

            engineInstance = eng
            narratorInstance = nar
            initialized = true
            true
        } catch (_: Exception) {
            if (engineInstance == null) engineInstance = MedVixEngine()
            if (narratorInstance == null) narratorInstance = MedVixNarrator(defaultRegister = "friendly")
            false
        }
    }

    suspend fun ensureReady(): Boolean = bootstrap()

    fun _getEngine(): MedVixEngine? = engineInstance
    fun _getNarrator(): MedVixNarrator? = narratorInstance

    /**
     * Full reset for logout or account switching (clears engine + in-memory planner).
     */
    suspend fun reset() = initMutex.withLock {
        engineInstance = null
        narratorInstance = null
        initialized = false
        lastDraftPlan = null
        lastPlannerParams = null
        regenerationCount = 0
        _plannerState.value = null
    }

    private suspend fun resetEngineOnly() = initMutex.withLock {
        engineInstance = null
        narratorInstance = null
        initialized = false
    }

    suspend fun ingestExam(examResult: ExamResultInput, learnerId: String = "local"): IngestSummary {
        return try {
            ensureReady()
            engineInstance?.ingestExam(examResult, learnerId) ?: IngestSummary(0, 0, emptyList())
        } catch (_: Exception) {
            IngestSummary(0, 0, emptyList())
        }
    }

    suspend fun ingestExamEntity(exam: ExamEntity, learnerId: String = "local"): IngestSummary {
        return try {
            ensureReady()
            val tsSec = extractExamTimestampSec(exam)
            val input = examEntityToEngineInput(exam, tsSec)
            val summary = engineInstance?.ingestExam(input, learnerId) ?: IngestSummary(0, 0, emptyList())

            // Update read-only competitive snapshot after ingestion
            val perf = ratingEngine.computeFullPerformance(exam.examId, learnerId)
            if (perf != null) {
                engineInstance?.competitivePull(
                    rating = perf.ratingUpdate.newRating,
                    rankNumber = perf.ratingUpdate.rankAfter.rankNumber,
                    rankLabel = perf.ratingUpdate.rankAfter.rankLabel,
                    reliability = perf.reliability,
                    integrityScore = perf.integrity.score
                )
            }
            summary
        } catch (_: Exception) {
            IngestSummary(0, 0, emptyList())
        }
    }

    suspend fun getConceptState(conceptId: String): ConceptSnapshot? {
        return try {
            ensureReady()
            engineInstance?.getConceptState(conceptId)
        } catch (_: Exception) {
            null
        }
    }

    suspend fun getAllConceptStates(): List<ConceptSnapshot> {
        return try {
            ensureReady()
            engineInstance?.getAllConceptStates().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun getLearnerSummary(): LearnerSummary {
        return try {
            ensureReady()
            engineInstance?.getLearnerSummary() ?: MedVixEngine().getLearnerSummary()
        } catch (_: Exception) {
            MedVixEngine().getLearnerSummary()
        }
    }

    suspend fun getDiagnose(conceptId: String): ConceptSnapshot? {
        return try {
            ensureReady()
            engineInstance?.diagnose(conceptId)
        } catch (_: Exception) {
            null
        }
    }

    suspend fun getReviewPlan(conceptId: String): ReviewPlan? {
        return try {
            ensureReady()
            engineInstance?.getReviewPlan(conceptId)
        } catch (_: Exception) {
            null
        }
    }

    suspend fun selectNextQuestions(
        pool: List<QuestionCandidate>,
        budgetSec: Int = 600,
        mode: String? = null,
        subject: String? = null
    ): QuestionSelectionResult {
        return try {
            ensureReady()
            engineInstance?.selectNextQuestions(pool, budgetSec, mode, subject)
                ?: MedVixEngine().selectNextQuestions(pool, budgetSec, mode, subject)
        } catch (_: Exception) {
            MedVixEngine().selectNextQuestions(emptyList(), budgetSec, mode, subject)
        }
    }

    suspend fun getModeRecommendation(context: ModeContext = ModeContext()): ModeRecommendation {
        return try {
            ensureReady()
            engineInstance?.getModeRecommendation(context)
                ?: ModeRecommendation("initial_diagnostic", "fallback", 0.5)
        } catch (_: Exception) {
            ModeRecommendation("initial_diagnostic", "fallback", 0.5)
        }
    }

    suspend fun monitor(): EngineMonitorReport {
        ensureReady()
        return (engineInstance ?: MedVixEngine()).monitor()
    }

    suspend fun narrateSnapshot(
        snapshot: ConceptSnapshot,
        intent: String? = null,
        register: String = "friendly",
        ctx: NarrativeContext = NarrativeContext()
    ): String {
        return try {
            ensureReady()
            narratorInstance?.explain(snapshot, intent, register, ctx)
                ?: "${prettifyConcept(snapshot.conceptId)}: ${(snapshot.mastery.p * 100).toInt()}% mastery."
        } catch (_: Exception) {
            "${prettifyConcept(snapshot.conceptId)}: ${(snapshot.mastery.p * 100).toInt()}% mastery."
        }
    }

    suspend fun narrateConcept(conceptId: String, register: String = "friendly"): String {
        return try {
            ensureReady()
            val snap = engineInstance?.diagnose(conceptId) ?: engineInstance?.getConceptState(conceptId)
                ?: return "No recorded observations for ${prettifyConcept(conceptId)} yet."
            val plan = engineInstance?.getReviewPlan(conceptId)
            narratorInstance?.explain(
                snapshot = snap,
                intent = null,
                register = register,
                context = NarrativeContext(reviewInDays = plan?.nextReviewInDays)
            ) ?: "${prettifyConcept(conceptId)}: ${(snap.mastery.p * 100).toInt()}% mastery."
        } catch (_: Exception) {
            "Unable to generate explanation for ${prettifyConcept(conceptId)}."
        }
    }

    suspend fun narrateSession(summary: SessionSummaryInput, register: String = "friendly"): String {
        return try {
            ensureReady()
            narratorInstance?.describeSession(summary, register)
                ?: "Completed ${summary.questionsAnswered} questions."
        } catch (_: Exception) {
            "Completed ${summary.questionsAnswered} questions."
        }
    }

    /**
     * Ranks concepts with `evidenceCount >= 2` by composite urgency:
     * urgency = 0.6*(1 - P_ret) + 0.4*(1 - m) + 0.2*(ci90_high - ci90_low)
     */
    suspend fun getTopReviewTargets(limit: Int = 3): List<ReviewTargetItem> {
        return try {
            ensureReady()
            val snaps = engineInstance?.getAllConceptStates().orEmpty()
            snaps.filter { it.mastery.evidenceCount >= 2 }
                .map { s ->
                    val pRet = s.retrieval.pNow
                    val m = s.mastery.p
                    val ciWidth = if (s.mastery.ci90.size >= 2) {
                        (s.mastery.ci90[1] - s.mastery.ci90[0]).coerceAtLeast(0.0)
                    } else {
                        0.0
                    }
                    val urgency = 0.6 * (1.0 - pRet) + 0.4 * (1.0 - m) + 0.2 * ciWidth
                    ReviewTargetItem(
                        conceptId = s.conceptId,
                        subject = s.subject,
                        topic = s.topic,
                        urgency = round(urgency * 10_000.0) / 10_000.0,
                        mastery = m,
                        pRetrieval = pRet,
                        ci90 = s.mastery.ci90,
                        evidenceCount = s.mastery.evidenceCount
                    )
                }
                .sortedByDescending { it.urgency }
                .take(max(1, limit))
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Builds a comprehensive narrated digest highlighting weakest concepts (`m < 0.55`),
     * retention risks (`0 < pRet < 0.65`), and top urgent spaced-retrieval targets.
     */
    suspend fun narrateLearningDigest(register: String = "friendly"): LearningDigest {
        ensureReady()
        val eng = engineInstance ?: MedVixEngine()
        val nar = narratorInstance ?: MedVixNarrator(defaultRegister = register)
        val snaps = eng.getAllConceptStates()
        val brier = eng.metacog.brierScore()

        val eligible = snaps.filter { it.mastery.evidenceCount >= 2 }
        if (eligible.isEmpty()) {
            val emptyDigest = nar.describeSession(SessionSummaryInput(questionsAnswered = 0), register)
            return LearningDigest(
                digest = emptyDigest,
                weakest = emptyList(),
                retentionRisks = emptyList(),
                topReviewTargets = emptyList(),
                brier = brier,
                conceptCount = snaps.size,
                register = register
            )
        }

        val weakestSnaps = eligible
            .filter { it.mastery.p < 0.55 }
            .sortedBy { it.mastery.p }
            .take(3)

        val retentionSnaps = eligible
            .filter { it.retrieval.pNow > 0.0 && it.retrieval.pNow < 0.65 }
            .sortedBy { it.retrieval.pNow }
            .take(3)

        val urgentTargets = getTopReviewTargets(3)

        fun toCard(s: ConceptSnapshot, forcedIntent: String? = null): NarratedConceptCard {
            val plan = eng.getReviewPlan(s.conceptId)
            val text = nar.explain(
                snapshot = s,
                intent = forcedIntent,
                register = register,
                context = NarrativeContext(reviewInDays = plan?.nextReviewInDays)
            )
            return NarratedConceptCard(
                conceptId = s.conceptId,
                subject = s.subject,
                topic = s.topic,
                mastery = s.mastery.p,
                pRetrieval = s.retrieval.pNow,
                narration = text
            )
        }

        val weakestCards = weakestSnaps.map { toCard(it) }
        val retentionCards = retentionSnaps.map { toCard(it, "forgetting_risk") }
        val snapById = snaps.associateBy { it.conceptId }
        val urgentCards = urgentTargets.mapNotNull { target ->
            snapById[target.conceptId]?.let { toCard(it, "review_scheduled") }
        }

        val summaryLines = mutableListOf<String>()
        if (weakestCards.isNotEmpty()) {
            summaryLines.add("Priority remediation: ${weakestCards.joinToString("; ") { it.narration }}")
        }
        if (retentionCards.isNotEmpty()) {
            summaryLines.add("Retention watch: ${retentionCards.joinToString("; ") { it.narration }}")
        }
        if (summaryLines.isEmpty() && urgentCards.isNotEmpty()) {
            summaryLines.add(urgentCards.first().narration)
        }
        if (summaryLines.isEmpty()) {
            summaryLines.add(nar.describeState(eligible.first(), register))
        }

        return LearningDigest(
            digest = summaryLines.joinToString(" "),
            weakest = weakestCards,
            retentionRisks = retentionCards,
            topReviewTargets = urgentCards,
            brier = brier,
            conceptCount = snaps.size,
            register = register
        )
    }

    // ========================================================================
    // SECTION 2 — `analytics.js` OFFLINE ENGINE-BACKED ANALYTICS & LEADERBOARD
    // ========================================================================

    fun filterValidExams(exams: List<ExamEntity>): List<ExamEntity> {
        return exams.filter { exam ->
            exam.examId.isNotBlank() && exam.totalQuestions > 0 && exam.score >= 0
        }
    }

    suspend fun getSubjectProgress(): Map<String, Double> {
        val valid = filterValidExams(examDao.getAllCompleted())
        if (valid.isEmpty()) return emptyMap()

        val grouped = LinkedHashMap<String, Pair<Int, Int>>() // subject -> (correct, total)
        for (exam in valid) {
            val subject = extractSubject(exam)
            val prev = grouped[subject] ?: (0 to 0)
            val clampedCorrect = exam.score.coerceIn(0, exam.totalQuestions)
            grouped[subject] = (prev.first + clampedCorrect) to (prev.second + exam.totalQuestions)
        }
        return grouped.mapValues { (_, counts) ->
            val pct = if (counts.second > 0) (counts.first.toDouble() / counts.second) * 100.0 else 0.0
            round1(pct)
        }
    }

    suspend fun getRecentTopics(subjectId: String, limit: Int = 3): List<String> {
        val valid = filterValidExams(examDao.getAllCompleted())
            .map { it to extractExamTimestampSec(it) }
            .sortedByDescending { it.second }

        val topics = LinkedHashSet<String>()
        for ((exam, _) in valid) {
            val subj = extractSubject(exam)
            if (!subj.equals(subjectId, ignoreCase = true)) continue
            for (t in extractTopicsFromExam(exam)) {
                if (t.isNotBlank()) topics.add(t)
                if (topics.size >= limit) return topics.toList()
            }
        }
        return topics.toList()
    }

    suspend fun identifyWeakAreas(): List<WeakAreaItem> {
        val valid = filterValidExams(examDao.getAllCompleted())
        val rawWeak = identifyWeakAreasSync(valid)
        return enrichWeakAreasWithEngine(rawWeak)
    }

    suspend fun enrichWeakAreasWithEngine(weakAreas: List<WeakAreaItem>): List<WeakAreaItem> {
        val snaps = getAllConceptStates()
        if (snaps.isEmpty()) return weakAreas
        val byConcept = snaps.associateBy { it.conceptId.lowercase(Locale.US) }

        return weakAreas.map { area ->
            val exact = byConcept[area.conceptId.lowercase(Locale.US)]
            val subjectMatches = snaps.filter { it.subject.equals(area.subject, ignoreCase = true) }
            when {
                exact != null -> area.copy(
                    engineMastery = round1(exact.mastery.p * 100.0),
                    engineRetrieval = round1(exact.retrieval.pNow * 100.0),
                    engineConceptCount = 1
                )
                subjectMatches.isNotEmpty() -> area.copy(
                    engineMastery = round1((subjectMatches.sumOf { it.mastery.p } / subjectMatches.size) * 100.0),
                    engineRetrieval = round1((subjectMatches.sumOf { it.retrieval.pNow } / subjectMatches.size) * 100.0),
                    engineConceptCount = subjectMatches.size
                )
                else -> area
            }
        }
    }

    /**
     * Replaces removed cloud LLM insights with deterministic local engine narration.
     */
    suspend fun generateAIInsights(register: String = "friendly"): LocalAIInsights {
        val digestObj = narrateLearningDigest(register)
        val insights = mutableListOf<String>()
        val recommendations = mutableListOf<String>()
        val focusTopics = LinkedHashSet<String>()

        for (w in digestObj.weakest) {
            insights.add(w.narration)
            focusTopics.add("${w.subject}::${w.topic}")
            recommendations.add("Target remediation on ${prettifyConcept(w.conceptId)} (${(w.mastery * 100).toInt()}% mastery).")
        }
        for (r in digestObj.retentionRisks) {
            insights.add(r.narration)
            focusTopics.add("${r.subject}::${r.topic}")
            recommendations.add("Schedule spaced retrieval for ${prettifyConcept(r.conceptId)} (${(r.pRetrieval * 100).toInt()}% retrieval).")
        }
        for (u in digestObj.topReviewTargets) {
            focusTopics.add("${u.subject}::${u.topic}")
        }

        if (insights.isEmpty()) {
            insights.add(digestObj.digest)
        }
        if (recommendations.isEmpty()) {
            recommendations.add("Continue mixed retrieval practice across your active medical subjects.")
        }

        return LocalAIInsights(
            source = "medvix-local",
            insights = insights,
            recommendations = recommendations,
            focusTopics = focusTopics.toList(),
            digest = digestObj.digest,
            brier = digestObj.brier
        )
    }

    // Direct engine pass-through aliases (`analytics.js` compatibility)
    suspend fun getLearningDigest(register: String = "friendly"): LearningDigest = narrateLearningDigest(register)
    suspend fun getLearnerModel(): LearnerSummary = getLearnerSummary()
    suspend fun getConceptSnapshot(conceptId: String): ConceptSnapshot? = getConceptState(conceptId)
    suspend fun getConceptDiagnostic(conceptId: String): ConceptSnapshot? = getDiagnose(conceptId)
    suspend fun getConceptReviewPlan(conceptId: String): ReviewPlan? = getReviewPlan(conceptId)
    suspend fun getReviewTargets(limit: Int = 3): List<ReviewTargetItem> = getTopReviewTargets(limit)
    suspend fun getAdaptiveQuestionPool(
        pool: List<QuestionCandidate>,
        budgetSec: Int = 600,
        mode: String? = null,
        subject: String? = null
    ): QuestionSelectionResult = selectNextQuestions(pool, budgetSec, mode, subject)

    suspend fun getRecommendedMode(context: ModeContext = ModeContext()): ModeRecommendation =
        getModeRecommendation(context)

    /**
     * Computes full performance analytics across Room exam records, enriches
     * subjects and weak areas with [MedVixEngine], attaches [PerformanceRatingEngine]
     * summary, and persists the report in [AnalyticsDao].
     */
    suspend fun calculateAllAnalytics(results: List<ExamEntity>? = null): FullAnalyticsReport {
        ensureReady()
        val rawExams = results ?: examDao.getAllCompleted()
        val valid = filterValidExams(rawExams)

        val summary = calculateSummary(valid)
        val trends = calculateTrends(valid)
        val baseSubjects = analyzeSubjects(valid)
        val enrichedSubjects = enrichSubjectAnalysisWithEngine(baseSubjects)
        val patterns = analyzeStudyPatterns(valid)
        val weakAreas = enrichWeakAreasWithEngine(identifyWeakAreasSync(valid))
        val rating = getUserRatingInfo()
        val aiInsights = generateAIInsights("friendly")
        val recommendations = generateRecommendations(summary, trends, weakAreas, patterns)

        val report = FullAnalyticsReport(
            generatedAtMs = System.currentTimeMillis(),
            summary = summary,
            trends = trends,
            subjectAnalysis = enrichedSubjects,
            studyPatterns = patterns,
            weakAreas = weakAreas,
            recommendations = recommendations,
            rating = rating,
            aiInsights = aiInsights
        )

        runCatching {
            analyticsDao.upsert(
                AnalyticsEntity(
                    id = AnalyticsConstants.CACHE_KEY_FULL_ANALYTICS,
                    updatedAt = report.generatedAtMs,
                    payloadJson = json.encodeToString(report)
                )
            )
        }

        return report
    }

    fun observeCachedAnalytics(): Flow<FullAnalyticsReport?> {
        return analyticsDao.observeById(AnalyticsConstants.CACHE_KEY_FULL_ANALYTICS).map { entity ->
            entity?.payloadJson?.let { payload ->
                runCatching { json.decodeFromString<FullAnalyticsReport>(payload) }.getOrNull()
            }
        }
    }

    suspend fun refreshAnalytics(forceSync: Boolean = false): FullAnalyticsReport {
        if (isNetworkOnline()) {
            runCatching {
                if (forceSync) {
                    syncManager.processSyncQueue()
                } else {
                    syncManager.syncIfNeeded()
                }
            }
        }
        // Rebuild intelligence engine only if new exams may have synced; preserve planner state
        if (forceSync) {
            resetEngineOnly()
        }
        return calculateAllAnalytics()
    }

    suspend fun getUserRatingInfo(): UserRatingSummary {
        val currentUser = userDao.getCurrentUser()
        val userId = currentUser?.serverId ?: currentUser?.id ?: "local"
        val userJson = currentUser?.rawJson?.let { runCatching { JSONObject(it) }.getOrNull() }
        val storedRating = userJson?.optDouble("rating", PerformanceRatingConstants.BASE_RATING)
            ?.takeIf { it.isFinite() && it >= PerformanceRatingConstants.BASE_RATING }
            ?: PerformanceRatingConstants.BASE_RATING

        val completed = filterValidExams(examDao.getAllCompleted())
        val latest = completed.maxByOrNull { extractExamTimestampSec(it) }
        if (latest != null) {
            val fullPerf = ratingEngine.computeFullPerformance(latest.examId, userId)
            if (fullPerf != null) {
                engineInstance?.competitivePull(
                    rating = fullPerf.ratingUpdate.newRating,
                    rankNumber = fullPerf.ratingUpdate.rankAfter.rankNumber,
                    rankLabel = fullPerf.ratingUpdate.rankAfter.rankLabel,
                    reliability = fullPerf.reliability,
                    integrityScore = fullPerf.integrity.score
                )
                return UserRatingSummary(
                    userId = userId,
                    rating = fullPerf.ratingUpdate.newRating,
                    rankInfo = fullPerf.ratingUpdate.rankAfter,
                    ewma = fullPerf.updatedEWMA,
                    completedExams = completed.size,
                    reliability = fullPerf.reliability,
                    integrityScore = fullPerf.integrity.score
                )
            }
        }

        val rankInfo = ratingEngine.getRank(storedRating)
        return UserRatingSummary(
            userId = userId,
            rating = storedRating,
            rankInfo = rankInfo,
            ewma = 0.5,
            completedExams = completed.size,
            reliability = if (completed.isEmpty()) 0.0 else 1.0,
            integrityScore = 1.0
        )
    }

    /**
     * Cached-first competitive leaderboard:
     * 1. Returns fresh Room cache (`AnalyticsDao`) if within TTL.
     * 2. Fetches from Convex `"users/queries:getLeaderboard"` when online and updates cache.
     * 3. Falls back to stale cache or local [UserDao] profile.
     */
    suspend fun getLeaderboard(limit: Int = 100): List<LeaderboardEntry> {
        if (limit <= 0) return emptyList()

        val now = System.currentTimeMillis()
        val cachedEntity = analyticsDao.getById(AnalyticsConstants.CACHE_KEY_LEADERBOARD)
        val cachedList = cachedEntity?.payloadJson?.let { payload ->
            runCatching { json.decodeFromString<List<LeaderboardEntry>>(payload) }.getOrNull()
        }

        if (cachedList != null && cachedEntity != null &&
            (now - cachedEntity.updatedAt) < AnalyticsConstants.LEADERBOARD_TTL_MS
        ) {
            return cachedList.take(limit)
        }

        if (isNetworkOnline()) {
            val remote = fetchRemoteLeaderboard(limit)
            if (remote.isNotEmpty()) {
                runCatching {
                    analyticsDao.upsert(
                        AnalyticsEntity(
                            id = AnalyticsConstants.CACHE_KEY_LEADERBOARD,
                            updatedAt = now,
                            payloadJson = json.encodeToString(remote)
                        )
                    )
                }
                return remote.take(limit)
            }
        }

        if (!cachedList.isNullOrEmpty()) {
            return cachedList.take(limit)
        }

        // Local user fallback
        val currentUser = userDao.getCurrentUser() ?: return emptyList()
        val ratingInfo = getUserRatingInfo()
        val uJson = currentUser.rawJson?.let { runCatching { JSONObject(it) }.getOrNull() }
        val displayName = uJson?.optString("name", "")?.ifBlank {
            currentUser.email?.substringBefore("@") ?: "Student"
        } ?: "Student"

        return listOf(
            LeaderboardEntry(
                rank = 1,
                userId = ratingInfo.userId,
                name = displayName,
                rating = ratingInfo.rating,
                rankLabel = ratingInfo.rankInfo.rankLabel,
                examsCompleted = ratingInfo.completedExams,
                avatarUrl = uJson?.optString("avatarUrl")?.takeIf { it.isNotBlank() }
            )
        )
    }

    /**
     * Replays all completed exams chronologically so rating, EWMA, and priors reflect
     * true historical progression, then returns the most recent [limit] points.
     */
    suspend fun getRatingHistory(userId: String? = null, limit: Int = 30): List<RatingHistoryPoint> {
        if (limit <= 0) return emptyList()

        val currentUser = userDao.getCurrentUser()
        val effectiveUserId = userId ?: currentUser?.serverId ?: currentUser?.id ?: "local"
        val ordered = filterValidExams(examDao.getAllCompleted())
            .map { it to extractExamTimestampSec(it) }
            .sortedBy { it.second }

        var runningRating = PerformanceRatingConstants.BASE_RATING
        var runningEwma: Double? = null
        val priorPrs = mutableListOf<Double>()
        val history = mutableListOf<RatingHistoryPoint>()

        for ((idx, pair) in ordered.withIndex()) {
            val (exam, tsSec) = pair
            val extracted = ratingEngine.getPerformanceData(exam.examId, effectiveUserId)
            val input = extracted?.input?.copy(
                currentRating = runningRating,
                historyEWMA = runningEwma,
                completedExams = idx + 1,
                previousPRs = priorPrs.toList()
            ) ?: continue

            val breakdown = ratingEngine.computePerformanceRatio(input)
            val update = ratingEngine.updateRatingRelative(runningRating, breakdown.pr)
            runningRating = update.newRating
            runningEwma = ratingEngine.updateHistoryEWMA(runningEwma, breakdown.pr)
            priorPrs.add(breakdown.pr)

            history.add(
                RatingHistoryPoint(
                    examId = exam.examId,
                    dateIso = formatEpochIso(tsSec),
                    ratingAfter = update.newRating,
                    delta = update.delta,
                    performanceRatio = breakdown.pr,
                    rankLabel = update.rankAfter.rankLabel
                )
            )
        }
        return history.takeLast(limit)
    }

    // ========================================================================
    // SECTION 3 — `performance-ai.js` LOCAL STUDY TIMETABLE PLANNER
    // ========================================================================

    fun observePlannerState(): Flow<StudyPlannerState?> {
        return analyticsDao.observeById(AnalyticsConstants.CACHE_KEY_STUDY_PLANNER).map { entity ->
            entity?.payloadJson?.let { payload ->
                runCatching { json.decodeFromString<StudyPlannerState>(payload) }.getOrNull()
            }
        }
    }

    suspend fun loadSavedPlannerState(): StudyPlannerState? {
        val entity = analyticsDao.getById(AnalyticsConstants.CACHE_KEY_STUDY_PLANNER) ?: return null
        val decoded = runCatching {
            json.decodeFromString<StudyPlannerState>(entity.payloadJson)
        }.getOrNull()
        _plannerState.value = decoded
        return decoded
    }

    fun generatePlan(
        examDateIso: String,
        subjects: List<String>,
        hoursPerDay: Double,
        weakSubjects: List<String> = emptyList(),
        preferredTimes: List<String> = listOf("08:00", "11:00", "15:00", "19:00")
    ): GeneratedStudyPlan {
        val cleanSubjects = subjects.map { it.trim() }.filter { it.isNotBlank() }.ifEmpty {
            listOf("Anatomy", "Physiology", "Pathology", "Pharmacology")
        }
        val cleanWeak = weakSubjects.map { it.trim() }.filter { it.isNotBlank() }
        val safeHours = hoursPerDay.coerceIn(1.0, 14.0)
        val times = preferredTimes.take(4).ifEmpty { listOf("08:00", "11:00", "15:00", "19:00") }

        val params = PlannerParams(
            examDateIso = examDateIso,
            subjects = cleanSubjects,
            hoursPerDay = safeHours,
            weakSubjects = cleanWeak,
            preferredTimes = times
        )
        lastPlannerParams = params

        val plan = buildPlanData(params, variationOffset = regenerationCount)
        lastDraftPlan = plan
        return plan
    }

    suspend fun adoptPlan(planData: GeneratedStudyPlan? = lastDraftPlan): StudyPlannerState? {
        val plan = planData ?: return null
        val checklist = mutableListOf<PlannerChecklistItem>()
        for (day in plan.schedule) {
            for ((idx, slot) in day.slots.withIndex()) {
                checklist.add(
                    PlannerChecklistItem(
                        id = "${day.dateIso}_slot_$idx",
                        dateIso = day.dateIso,
                        title = "${slot.time} • ${slot.subject}: ${slot.activity} (${slot.durationMinutes}m)",
                        subject = slot.subject,
                        completed = false
                    )
                )
            }
        }

        val state = StudyPlannerState(
            adoptedPlan = plan,
            topics = plan.subjects,
            checklist = checklist,
            lastParams = lastPlannerParams ?: PlannerParams(
                examDateIso = plan.examDateIso,
                subjects = plan.subjects,
                hoursPerDay = plan.hoursPerDay,
                weakSubjects = plan.weakSubjects,
                preferredTimes = plan.preferredTimes
            )
        )

        savePlannerToRoom(state)
        _plannerState.value = state
        return state
    }

    fun regeneratePlan(): GeneratedStudyPlan? {
        val params = lastPlannerParams ?: _plannerState.value?.lastParams ?: return null
        regenerationCount++
        val regenerated = buildPlanData(params, variationOffset = regenerationCount)
        lastDraftPlan = regenerated
        return regenerated
    }

    fun amendPlan(description: String): GeneratedStudyPlan? {
        val base = lastDraftPlan ?: _plannerState.value?.adoptedPlan ?: return null
        val (amended, updatedParams) = applyAmendments(base, description)
        lastPlannerParams = updatedParams
        lastDraftPlan = amended
        return amended
    }

    suspend fun toggleChecklistItem(itemId: String, completed: Boolean): StudyPlannerState? {
        val current = _plannerState.value ?: loadSavedPlannerState() ?: return null
        val updatedChecklist = current.checklist.map { item ->
            if (item.id == itemId) item.copy(completed = completed) else item
        }
        val updated = current.copy(checklist = updatedChecklist)
        savePlannerToRoom(updated)
        _plannerState.value = updated
        return updated
    }

    suspend fun cancelPlan() {
        lastDraftPlan = null
        lastPlannerParams = null
        regenerationCount = 0
        _plannerState.value = null
        runCatching {
            analyticsDao.deleteById(AnalyticsConstants.CACHE_KEY_STUDY_PLANNER)
        }
    }

    // ========================================================================
    // INTERNAL HELPERS — ANALYTICS, CONVEX & PLANNER
    // ========================================================================

    private fun isNetworkOnline(): Boolean {
        return runCatching { networkMonitor.isOnline.value }.getOrNull()
            ?: runCatching { syncManager.isOnline.value }.getOrDefault(false)
    }

    private suspend fun fetchRemoteLeaderboard(limit: Int): List<LeaderboardEntry> {
        return try {
            val args = JSONObject().apply { put("limit", limit) }
            val rawResponse = ConvexClient.action("users/queries:getLeaderboard", args)
            val payload = rawResponse?.toString()?.trim().orEmpty()
            if (payload.isEmpty()) return emptyList()

            val arr = if (payload.startsWith("[")) {
                JSONArray(payload)
            } else {
                val root = JSONObject(payload)
                root.optJSONArray("value") ?: root.optJSONArray("leaderboard") ?: JSONArray()
            }

            val list = mutableListOf<LeaderboardEntry>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val rating = obj.optDouble("rating", PerformanceRatingConstants.BASE_RATING)
                    .takeIf { it.isFinite() } ?: PerformanceRatingConstants.BASE_RATING
                val rankInfo = ratingEngine.getRank(rating)
                list.add(
                    LeaderboardEntry(
                        rank = i + 1,
                        userId = obj.optString("userId", obj.optString("_id", "user_$i")),
                        name = obj.optString("name", "Student"),
                        rating = rating,
                        rankLabel = obj.optString("rankLabel", rankInfo.rankLabel),
                        examsCompleted = obj.optInt("examsCompleted", 0),
                        avatarUrl = obj.optString("avatarUrl").takeIf { it.isNotBlank() }
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun calculateSummary(exams: List<ExamEntity>): AnalyticsSummary {
        if (exams.isEmpty()) {
            return AnalyticsSummary(0, 0, 0, 0.0, 0.0, 0.0, 0L, 0.0, 0)
        }
        val totalExams = exams.size
        val totalQuestions = exams.sumOf { it.totalQuestions }
        val totalCorrect = exams.sumOf { it.score.coerceIn(0, it.totalQuestions) }
        val percentages = exams.map { exam ->
            if (exam.totalQuestions > 0) {
                ((exam.score.coerceIn(0, exam.totalQuestions).toDouble() / exam.totalQuestions.toDouble()) * 100.0)
                    .coerceIn(0.0, 100.0)
            } else {
                0.0
            }
        }
        val averageScore = round1(percentages.average())
        val bestScore = round1(percentages.maxOrNull() ?: 0.0)
        val worstScore = round1(percentages.minOrNull() ?: 0.0)
        val totalTimeSpentSec = exams.sumOf { extractDurationSec(it) }
        val averageTimePerQuestionSec = if (totalQuestions > 0) {
            round1(totalTimeSpentSec.toDouble() / totalQuestions.toDouble())
        } else {
            0.0
        }
        val streakDays = calculateStreakDays(exams)

        return AnalyticsSummary(
            totalExams = totalExams,
            totalQuestions = totalQuestions,
            totalCorrect = totalCorrect,
            averageScore = averageScore,
            bestScore = bestScore,
            worstScore = worstScore,
            totalTimeSpentSec = totalTimeSpentSec,
            averageTimePerQuestionSec = averageTimePerQuestionSec,
            streakDays = streakDays
        )
    }

    private fun calculateStreakDays(exams: List<ExamEntity>): Int {
        val activeDays = exams
            .map { extractExamTimestampSec(it) }
            .filter { it > 0L }
            .map { formatDayKey(it) }
            .toSet()
        if (activeDays.isEmpty()) return 0

        val cal = Calendar.getInstance()
        val todayKey = formatDayKey(cal.timeInMillis / 1000L)
        if (todayKey !in activeDays) {
            cal.add(Calendar.DAY_OF_YEAR, -1)
            val yesterdayKey = formatDayKey(cal.timeInMillis / 1000L)
            if (yesterdayKey !in activeDays) return 0
        }

        var streak = 0
        while (formatDayKey(cal.timeInMillis / 1000L) in activeDays) {
            streak++
            cal.add(Calendar.DAY_OF_YEAR, -1)
        }
        return streak
    }

    private fun calculateTrends(exams: List<ExamEntity>): AnalyticsTrends {
        if (exams.isEmpty()) {
            return AnalyticsTrends(0.0, 0.0, 0.0, emptyList())
        }

        val ordered = exams
            .map { it to extractExamTimestampSec(it) }
            .sortedBy { it.second }

        fun pct(exam: ExamEntity): Double =
            if (exam.totalQuestions > 0) {
                ((exam.score.coerceIn(0, exam.totalQuestions).toDouble() / exam.totalQuestions.toDouble()) * 100.0)
                    .coerceIn(0.0, 100.0)
            } else {
                0.0
            }

        val (recentAvg, previousAvg) = when {
            ordered.size == 1 -> {
                val single = round1(pct(ordered[0].first))
                single to single
            }
            ordered.size >= 6 -> {
                val recent = ordered.takeLast(5).map { pct(it.first) }.average()
                val previous = ordered.dropLast(5).takeLast(5).map { pct(it.first) }.average()
                round1(recent) to round1(previous)
            }
            else -> {
                val mid = ordered.size / 2
                val previous = ordered.take(mid).map { pct(it.first) }.average()
                val recent = ordered.drop(mid).map { pct(it.first) }.average()
                round1(recent) to round1(previous)
            }
        }

        val dailyGroups = LinkedHashMap<String, MutableList<Double>>()
        for ((exam, tsSec) in ordered) {
            if (tsSec <= 0L) continue
            val key = formatDayKey(tsSec)
            dailyGroups.getOrPut(key) { mutableListOf() }.add(pct(exam))
        }

        val dailyPoints = dailyGroups.entries
            .sortedBy { it.key }
            .takeLast(30)
            .map { (date, scores) ->
                DailyTrendPoint(
                    date = date,
                    averageScore = round1(scores.average()),
                    examCount = scores.size
                )
            }

        return AnalyticsTrends(
            scoreTrend = round1(recentAvg - previousAvg),
            recentAverage = recentAvg,
            previousAverage = previousAvg,
            dailyPoints = dailyPoints
        )
    }

    private fun analyzeSubjects(exams: List<ExamEntity>): List<SubjectAnalyticsItem> {
        if (exams.isEmpty()) return emptyList()

        data class Bucket(
            val displayName: String,
            var examCount: Int = 0,
            var totalQuestions: Int = 0,
            var totalCorrect: Int = 0,
            val topics: LinkedHashSet<String> = LinkedHashSet()
        )

        val buckets = LinkedHashMap<String, Bucket>()
        val orderedNewestFirst = exams
            .map { it to extractExamTimestampSec(it) }
            .sortedByDescending { it.second }

        for ((exam, _) in orderedNewestFirst) {
            val subject = extractSubject(exam)
            val key = subject.lowercase(Locale.US)
            val bucket = buckets.getOrPut(key) { Bucket(displayName = subject) }
            bucket.examCount++
            bucket.totalQuestions += exam.totalQuestions
            bucket.totalCorrect += exam.score.coerceIn(0, exam.totalQuestions)
            for (topic in extractTopicsFromExam(exam)) {
                if (bucket.topics.size < 3 && topic.isNotBlank()) {
                    bucket.topics.add(topic)
                }
            }
        }

        return buckets.values
            .map { b ->
                val accuracy = if (b.totalQuestions > 0) {
                    round1((b.totalCorrect.toDouble() / b.totalQuestions.toDouble()) * 100.0)
                } else {
                    0.0
                }
                val masteryLevel = when {
                    accuracy >= AnalyticsConstants.MASTERY_EXPERT -> "Expert"
                    accuracy >= AnalyticsConstants.MASTERY_ADVANCED -> "Advanced"
                    accuracy >= AnalyticsConstants.MASTERY_INTERMEDIATE -> "Intermediate"
                    accuracy >= AnalyticsConstants.MASTERY_BEGINNER -> "Beginner"
                    else -> "Novice"
                }
                SubjectAnalyticsItem(
                    subject = b.displayName,
                    examCount = b.examCount,
                    totalQuestions = b.totalQuestions,
                    totalCorrect = b.totalCorrect,
                    accuracy = accuracy,
                    masteryLevel = masteryLevel,
                    recentTopics = b.topics.toList()
                )
            }
            .sortedWith(
                compareByDescending<SubjectAnalyticsItem> { it.accuracy }
                    .thenByDescending { it.examCount }
            )
    }

    private suspend fun enrichSubjectAnalysisWithEngine(
        subjects: List<SubjectAnalyticsItem>
    ): List<SubjectAnalyticsItem> {
        val snaps = getAllConceptStates()
        if (snaps.isEmpty()) return subjects
        val bySubject = snaps.groupBy { it.subject.lowercase(Locale.US) }

        return subjects.map { item ->
            val matches = bySubject[item.subject.lowercase(Locale.US)]
            if (matches.isNullOrEmpty()) {
                item
            } else {
                item.copy(
                    engineMastery = round1((matches.sumOf { it.mastery.p } / matches.size) * 100.0),
                    engineRetrieval = round1((matches.sumOf { it.retrieval.pNow } / matches.size) * 100.0)
                )
            }
        }
    }

    private fun analyzeStudyPatterns(exams: List<ExamEntity>): StudyPatterns {
        if (exams.isEmpty()) {
            return StudyPatterns(null, 0.0, 0, 0.0)
        }

        val hourCounts = HashMap<Int, Int>()
        val activeDaysLast7 = HashSet<String>()
        var sessionsLast7Days = 0
        val sevenDaysAgoSec = (System.currentTimeMillis() / 1000L) - (7L * 86_400L)
        val cal = Calendar.getInstance()

        for (exam in exams) {
            val tsSec = extractExamTimestampSec(exam)
            if (tsSec <= 0L) continue
            cal.timeInMillis = tsSec * 1000L
            val hour = cal.get(Calendar.HOUR_OF_DAY)
            hourCounts[hour] = (hourCounts[hour] ?: 0) + 1
            if (tsSec >= sevenDaysAgoSec) {
                sessionsLast7Days++
                activeDaysLast7.add(formatDayKey(tsSec))
            }
        }

        val mostActiveHour = hourCounts.maxByOrNull { it.value }?.key
        val averageSessionDurationSec = round1(exams.map { extractDurationSec(it).toDouble() }.average())
        val consistencyScore = round1(((activeDaysLast7.size.toDouble() / 7.0) * 100.0).coerceIn(0.0, 100.0))

        return StudyPatterns(
            mostActiveHour = mostActiveHour,
            averageSessionDurationSec = averageSessionDurationSec,
            sessionsLast7Days = sessionsLast7Days,
            consistencyScore = consistencyScore
        )
    }

    private fun identifyWeakAreasSync(exams: List<ExamEntity>): List<WeakAreaItem> {
        if (exams.isEmpty()) return emptyList()

        data class TopicAccumulator(
            val subject: String,
            val topic: String,
            val conceptId: String,
            var correct: Int = 0,
            var total: Int = 0
        )

        val buckets = LinkedHashMap<String, TopicAccumulator>()

        fun record(subject: String, topic: String, conceptId: String, isCorrect: Boolean) {
            val cleanSubject = subject.ifBlank { "General" }
            val cleanTopic = topic.ifBlank { "Core Concepts" }
            val cid = conceptId.ifBlank { normalizeConceptId(cleanSubject, cleanTopic) }
            val key = "${cleanSubject.lowercase(Locale.US)}::${cleanTopic.lowercase(Locale.US)}"
            val acc = buckets.getOrPut(key) {
                TopicAccumulator(cleanSubject, cleanTopic, cid)
            }
            acc.total++
            if (isCorrect) acc.correct++
        }

        for (exam in exams) {
            val fallbackSubject = extractSubject(exam)
            val root = parseRawJson(exam)
            val arr = root?.optJSONArray("questions")
                ?: root?.optJSONArray("results")
                ?: root?.optJSONArray("answers")

            if (arr != null && arr.length() > 0) {
                for (i in 0 until arr.length()) {
                    val q = arr.optJSONObject(i) ?: continue
                    val subj = q.optString("subject").ifBlank { fallbackSubject }
                    val topic = q.optString("topic")
                        .ifBlank { q.optString("subtopic") }
                        .ifBlank { extractTopicsFromExam(exam).firstOrNull().orEmpty() }
                    val cid = q.optString("conceptId")
                    val isCorrect = when {
                        q.has("isCorrect") -> q.optBoolean("isCorrect", false)
                        q.has("correct") -> q.optBoolean("correct", false)
                        else -> false
                    }
                    record(subj, topic, cid, isCorrect)
                }
            } else if (exam.totalQuestions > 0) {
                val topic = extractTopicsFromExam(exam).firstOrNull().orEmpty().ifBlank { "General Review" }
                val key = "${fallbackSubject.lowercase(Locale.US)}::${topic.lowercase(Locale.US)}"
                val acc = buckets.getOrPut(key) {
                    TopicAccumulator(fallbackSubject, topic, normalizeConceptId(fallbackSubject, topic))
                }
                acc.total += exam.totalQuestions
                acc.correct += exam.score.coerceIn(0, exam.totalQuestions)
            }
        }

        return buckets.values
            .filter { it.total > 0 }
            .map { acc ->
                val avgPct = round1((acc.correct.toDouble() / acc.total.toDouble()) * 100.0)
                val priority = when {
                    avgPct < 50.0 -> "high"
                    avgPct < 60.0 -> "medium"
                    else -> "low"
                }
                WeakAreaItem(
                    subject = acc.subject,
                    topic = acc.topic,
                    conceptId = acc.conceptId,
                    averageScore = avgPct,
                    attempts = acc.total,
                    priority = priority
                )
            }
            .filter { it.averageScore < AnalyticsConstants.MASTERY_INTERMEDIATE }
            .sortedWith(compareBy<WeakAreaItem> { it.averageScore }.thenByDescending { it.attempts })
            .take(10)
    }

    private fun generateRecommendations(
        summary: AnalyticsSummary,
        trends: AnalyticsTrends,
        weakAreas: List<WeakAreaItem>,
        patterns: StudyPatterns
    ): List<String> {
        if (summary.totalExams == 0) {
            return listOf("Complete your first diagnostic exam to unlock mastery tracking and targeted revision.")
        }

        val recs = mutableListOf<String>()

        val highPriority = weakAreas.filter { it.priority == "high" }.take(2)
        if (highPriority.isNotEmpty()) {
            val label = highPriority.joinToString(" and ") { "${it.subject} — ${it.topic} (${it.averageScore}%)" }
            recs.add("Prioritize short remediation blocks on $label before starting new topics.")
        } else if (weakAreas.isNotEmpty()) {
            val top = weakAreas.first()
            recs.add("Bring ${top.subject} — ${top.topic} above 70% with a focused 15-question drill.")
        }

        when {
            trends.scoreTrend <= -5.0 ->
                recs.add("Recent average dropped by ${round1(-trends.scoreTrend)} pts; review missed explanations before your next timed run.")
            trends.scoreTrend >= 5.0 ->
                recs.add("Scores climbed by +${trends.scoreTrend} pts recently — lock gains with mixed spaced retrieval.")
        }

        if (patterns.consistencyScore < 45.0) {
            recs.add("Aim for at least 4 short active-recall sessions this week to push consistency above 55%.")
        }

        when {
            summary.averageTimePerQuestionSec > 90.0 ->
                recs.add("Average pace is ${summary.averageTimePerQuestionSec}s/question; practice 60s timed clinical stems.")
            summary.averageTimePerQuestionSec in 1.0..19.9 && summary.averageScore < 70.0 ->
                recs.add("Pacing is fast (${summary.averageTimePerQuestionSec}s/question) — slow down to eliminate stem-reading errors.")
        }

        if (summary.streakDays >= 3) {
            recs.add("Protect your ${summary.streakDays}-day streak with at least one 10-question quick session today.")
        }

        if (recs.isEmpty()) {
            recs.add("Strong balance across accuracy and consistency — increase question difficulty or add timed mock exams.")
        }

        return recs
    }

    private fun buildPlanData(params: PlannerParams, variationOffset: Int): GeneratedStudyPlan {
        val nowMs = System.currentTimeMillis()
        val todayStart = startOfDayMs(nowMs)
        val examMs = parseDateToEpochMs(params.examDateIso) ?: (todayStart + 14L * 86_400_000L)
        val diffDays = ceil((startOfDayMs(examMs) - todayStart).toDouble() / 86_400_000.0).toInt()
        val daysLeft = max(1, diffDays)
        val scheduleDays = min(daysLeft, 30)

        val palette = listOf(
            "#2563EB", "#0D9488", "#7C3AED", "#D97706",
            "#DC2626", "#0891B2", "#4F46E5", "#059669"
        )
        val colorBySubject = params.subjects.mapIndexed { idx, subj ->
            subj.lowercase(Locale.US) to palette[idx % palette.size]
        }.toMap()

        // Weight weak subjects 2x in the rotation pool
        val weightedQueue = mutableListOf<String>()
        val weakSet = params.weakSubjects.map { it.lowercase(Locale.US) }.toSet()
        for (subj in params.subjects) {
            weightedQueue.add(subj)
            if (subj.lowercase(Locale.US) in weakSet) {
                weightedQueue.add(subj)
            }
        }
        if (weightedQueue.isEmpty()) {
            weightedQueue.add("General Revision")
        }

        val activities = listOf(
            "Active Recall MCQs",
            "Concept Review & Notes",
            "Timed Clinical Drill",
            "Error Log & Spaced Retrieval",
            "High-Yield Flash Review"
        )

        val totalMinutesPerDay = (params.hoursPerDay * 60.0).toInt().coerceAtLeast(30)
        val slotTimes = params.preferredTimes.ifEmpty { listOf("08:00", "11:00", "15:00", "19:00") }
        val slotCount = max(1, min(slotTimes.size, max(1, totalMinutesPerDay / 30)))
        val baseDuration = max(15, ((totalMinutesPerDay / slotCount) / 5) * 5)

        val schedule = mutableListOf<PlannerDaySchedule>()
        val cal = Calendar.getInstance().apply { timeInMillis = todayStart }

        var rotationIdx = variationOffset % weightedQueue.size
        for (dayIdx in 0 until scheduleDays) {
            val dayMs = cal.timeInMillis
            val dateIso = formatDayKey(dayMs / 1000L)
            val dateShort = formatDateShort(dayMs)
            val slots = mutableListOf<PlannerSlot>()

            var remainingMinutes = totalMinutesPerDay
            for (slotIdx in 0 until slotCount) {
                val subject = weightedQueue[(rotationIdx + slotIdx) % weightedQueue.size]
                val isLast = slotIdx == slotCount - 1
                val duration = if (isLast) {
                    max(15, (remainingMinutes / 5) * 5)
                } else {
                    baseDuration
                }
                remainingMinutes = max(0, remainingMinutes - duration)

                val activity = if (dayIdx >= scheduleDays - 3 && scheduleDays >= 5) {
                    if (slotIdx % 2 == 0) "Full Timed Mock Exam" else "Error Log & Spaced Retrieval"
                } else {
                    activities[(dayIdx + slotIdx + variationOffset) % activities.size]
                }

                slots.add(
                    PlannerSlot(
                        time = slotTimes[slotIdx % slotTimes.size],
                        subject = subject,
                        activity = activity,
                        durationMinutes = duration,
                        colorHex = colorBySubject[subject.lowercase(Locale.US)] ?: "#2563EB"
                    )
                )
            }

            rotationIdx = (rotationIdx + slotCount) % weightedQueue.size
            schedule.add(
                PlannerDaySchedule(
                    dayIndex = dayIdx + 1,
                    dateIso = dateIso,
                    dateShort = dateShort,
                    slots = slots
                )
            )
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }

        val weakNote = if (params.weakSubjects.isNotEmpty()) {
            " Double-weighted weak areas: ${params.weakSubjects.joinToString(", ")}."
        } else {
            ""
        }
        val windowNote = if (daysLeft > scheduleDays) {
            " Showing the first $scheduleDays days of your $daysLeft-day countdown."
        } else {
            ""
        }

        return GeneratedStudyPlan(
            examDateIso = params.examDateIso,
            daysLeft = daysLeft,
            hoursPerDay = params.hoursPerDay,
            subjects = params.subjects,
            weakSubjects = params.weakSubjects,
            preferredTimes = slotTimes,
            schedule = schedule,
            summaryText = "$daysLeft-day plan across ${params.subjects.size} subject(s) at ${params.hoursPerDay}h/day.$weakNote$windowNote",
            generatedAtMs = nowMs
        )
    }

    private fun applyAmendments(
        base: GeneratedStudyPlan,
        description: String
    ): Pair<GeneratedStudyPlan, PlannerParams> {
        val currentParams = PlannerParams(
            examDateIso = base.examDateIso,
            subjects = base.subjects,
            hoursPerDay = base.hoursPerDay,
            weakSubjects = base.weakSubjects,
            preferredTimes = base.preferredTimes
        )
        val cleanDesc = description.trim()
        if (cleanDesc.isEmpty()) return base to currentParams
        val lower = cleanDesc.lowercase(Locale.US)

        var hours = base.hoursPerDay
        var subjects = base.subjects.toMutableList()
        var weakSubjects = base.weakSubjects.toMutableList()
        var times = base.preferredTimes

        // Hours adjustment (e.g., "3.5 hours", "4 hrs")
        val hoursMatch = Regex("""(\d+(?:\.\d+)?)\s*(?:h|hr|hrs|hour|hours)\b""").find(lower)
        hoursMatch?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { parsed ->
            hours = parsed.coerceIn(1.0, 14.0)
        }

        // Time-of-day shift
        when {
            "morning" in lower && "evening" !in lower ->
                times = listOf("06:30", "08:30", "11:00", "14:00")
            "evening" in lower || "night" in lower ->
                times = listOf("16:00", "18:00", "20:00", "21:30")
        }

        // Focus / prioritize existing subjects
        if ("focus" in lower || "prioritize" in lower || "more " in lower || "weak" in lower) {
            for (subj in base.subjects) {
                if (subj.lowercase(Locale.US) in lower &&
                    weakSubjects.none { it.equals(subj, ignoreCase = true) }
                ) {
                    weakSubjects.add(subj)
                }
            }
        }

        // Remove / skip subjects while preserving at least one
        if ("remove" in lower || "skip" in lower || "drop" in lower) {
            val remaining = subjects.filterNot { subj -> subj.lowercase(Locale.US) in lower }
            if (remaining.isNotEmpty()) {
                subjects = remaining.toMutableList()
                weakSubjects = weakSubjects.filter { w ->
                    subjects.any { it.equals(w, ignoreCase = true) }
                }.toMutableList()
            }
        }

        val updatedParams = PlannerParams(
            examDateIso = base.examDateIso,
            subjects = subjects,
            hoursPerDay = hours,
            weakSubjects = weakSubjects,
            preferredTimes = times
        )
        val rebuilt = buildPlanData(
            params = updatedParams,
            variationOffset = regenerationCount
        )

        val finalSchedule = if ("no sunday" in lower || "rest sunday" in lower || "light weekend" in lower) {
            rebuilt.schedule.mapNotNull { day ->
                val ms = parseDateToEpochMs(day.dateIso) ?: return@mapNotNull day
                val dow = Calendar.getInstance().apply { timeInMillis = ms }.get(Calendar.DAY_OF_WEEK)
                when {
                    dow == Calendar.SUNDAY && ("no sunday" in lower || "rest sunday" in lower) -> null
                    (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) && "light weekend" in lower ->
                        day.copy(slots = day.slots.take(1))
                    else -> day
                }
            }.mapIndexed { idx, day -> day.copy(dayIndex = idx + 1) }
        } else {
            rebuilt.schedule
        }

        return rebuilt.copy(
            schedule = finalSchedule,
            summaryText = "${rebuilt.summaryText} (Amended: $cleanDesc)",
            generatedAtMs = System.currentTimeMillis()
        ) to updatedParams
    }

    private suspend fun savePlannerToRoom(state: StudyPlannerState) {
        runCatching {
            analyticsDao.upsert(
                AnalyticsEntity(
                    id = AnalyticsConstants.CACHE_KEY_STUDY_PLANNER,
                    updatedAt = System.currentTimeMillis(),
                    payloadJson = json.encodeToString(state)
                )
            )
        }
    }

    private fun examEntityToEngineInput(exam: ExamEntity, tsSec: Long): ExamResultInput {
        val root = parseRawJson(exam)
        val fallbackSubject = extractSubject(exam)
        val fallbackTopic = extractTopicsFromExam(exam).firstOrNull().orEmpty().ifBlank { "General" }
        val arr = root?.optJSONArray("questions")
            ?: root?.optJSONArray("results")
            ?: root?.optJSONArray("answers")

        val rawEvents = mutableListOf<RawEventInput>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val q = arr.optJSONObject(i) ?: continue
                val subj = q.optString("subject").ifBlank { fallbackSubject }
                val topic = q.optString("topic")
                    .ifBlank { q.optString("subtopic") }
                    .ifBlank { fallbackTopic }
                val conceptId = q.optString("conceptId")
                    .ifBlank { normalizeConceptId(subj, topic) }
                val isCorrect = when {
                    q.has("isCorrect") -> q.optBoolean("isCorrect", false)
                    q.has("correct") -> q.optBoolean("correct", false)
                    else -> false
                }
                val responseTimeSec = q.optDouble("responseTimeSec", Double.NaN)
                    .takeIf { it.isFinite() && it >= 0.0 }
                    ?: (q.optDouble("timeSpent", Double.NaN).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0)
                val difficulty = q.optDouble("difficulty", 0.0).takeIf { it.isFinite() } ?: 0.0
                val confidence = q.optDouble("confidence", Double.NaN).takeIf { it.isFinite() }

                rawEvents.add(
                    RawEventInput(
                        questionId = q.optString("questionId", q.optString("id", "${exam.examId}_q_$i")),
                        conceptId = conceptId,
                        subject = subj,
                        topic = topic,
                        correct = isCorrect,
                        responseTimeSec = responseTimeSec,
                        difficulty = difficulty,
                        confidence = confidence,
                        timestamp = tsSec
                    )
                )
            }
        }

        return ExamResultInput(
            examId = exam.examId,
            questions = rawEvents,
            completedAt = tsSec
        )
    }

    private fun extractExamTimestampSec(exam: ExamEntity): Long {
        val root = parseRawJson(exam) ?: return 0L
        val candidateKeys = listOf("completedAt", "submittedAt", "endedAt", "timestamp", "createdAt", "date")
        for (key in candidateKeys) {
            if (!root.has(key) || root.isNull(key)) continue
            when (val raw = root.opt(key)) {
                is Number -> {
                    val v = raw.toDouble()
                    if (v.isFinite() && v > 0.0) {
                        return if (v > 1_000_000_000_000.0) (v / 1000.0).toLong() else v.toLong()
                    }
                }
                is String -> {
                    val trimmed = raw.trim()
                    val num = trimmed.toDoubleOrNull()
                    if (num != null && num.isFinite() && num > 0.0) {
                        return if (num > 1_000_000_000_000.0) (num / 1000.0).toLong() else num.toLong()
                    }
                    val parsedMs = parseDateToEpochMs(trimmed)
                    if (parsedMs != null && parsedMs > 0L) return parsedMs / 1000L
                }
            }
        }
        return 0L
    }

    private fun extractDurationSec(exam: ExamEntity): Long {
        val root = parseRawJson(exam)
        val msVal = root?.optDouble("timeSpentMs", Double.NaN)
        if (msVal != null && msVal.isFinite() && msVal > 0.0) {
            return (msVal / 1000.0).toLong()
        }
        val secVal = root?.optDouble("timeSpentSec", Double.NaN)
        if (secVal != null && secVal.isFinite() && secVal > 0.0) {
            return secVal.toLong()
        }
        val direct = exam.timeSpent.toLong()
        return if (direct > 0L) direct else 0L
    }

    private fun extractSubject(exam: ExamEntity): String {
        val root = parseRawJson(exam)
        if (root != null) {
            for (key in listOf("subject", "subjectName", "subjectId", "category")) {
                val value = root.optString(key).trim()
                if (value.isNotBlank()) return value
            }
            val arr = root.optJSONArray("questions") ?: root.optJSONArray("results")
            val firstSubj = arr?.optJSONObject(0)?.optString("subject")?.trim().orEmpty()
            if (firstSubj.isNotBlank()) return firstSubj
        }
        return "General"
    }

    private fun extractTopicsFromExam(exam: ExamEntity): List<String> {
        val root = parseRawJson(exam) ?: return emptyList()
        val found = LinkedHashSet<String>()

        root.optString("topic").trim().takeIf { it.isNotBlank() }?.let { found.add(it) }

        root.optJSONArray("topics")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optString(i).trim().takeIf { it.isNotBlank() }?.let { found.add(it) }
            }
        }

        val qArr = root.optJSONArray("questions")
            ?: root.optJSONArray("results")
            ?: root.optJSONArray("answers")
        if (qArr != null) {
            for (i in 0 until qArr.length()) {
                val q = qArr.optJSONObject(i) ?: continue
                q.optString("topic").trim().takeIf { it.isNotBlank() }?.let { found.add(it) }
                q.optString("subtopic").trim().takeIf { it.isNotBlank() }?.let { found.add(it) }
            }
        }

        return found.toList()
    }

    private fun parseRawJson(exam: ExamEntity): JSONObject? {
        val raw: String? = exam.rawJson
        if (raw.isNullOrBlank()) return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    private fun parseDateToEpochMs(dateIso: String): Long? {
        val trimmed = dateIso.trim()
        if (trimmed.isEmpty()) return null

        val utcFormats = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )
        for (pattern in utcFormats) {
            val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val parsed = runCatching { sdf.parse(trimmed)?.time }.getOrNull()
            if (parsed != null) return parsed
        }

        val dayPart = trimmed.take(10)
        val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            isLenient = false
        }
        return runCatching { dayFormat.parse(dayPart)?.time }.getOrNull()
    }

    private fun startOfDayMs(epochMs: Long): Long {
        return Calendar.getInstance().apply {
            timeInMillis = epochMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun formatEpochIso(tsSec: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return sdf.format(Date(tsSec * 1000L))
    }

    private fun formatDayKey(tsSec: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        return sdf.format(Date(tsSec * 1000L))
    }

    private fun formatDateShort(epochMs: Long): String {
        val sdf = SimpleDateFormat("EEE, MMM d", Locale.US)
        return sdf.format(Date(epochMs))
    }

    private fun normalizeConceptId(subject: String, topic: String): String {
        fun slug(s: String): String =
            s.lowercase(Locale.US).replace(Regex("""[^a-z0-9]+"""), "_").trim('_')
        return "${slug(subject)}::${slug(topic)}"
    }

    private fun round1(value: Double): Double {
        if (!value.isFinite()) return 0.0
        return round(value * 10.0) / 10.0
    }
}