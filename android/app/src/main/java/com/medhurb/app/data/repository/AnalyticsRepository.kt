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
        if (initialized && engineInstance != null && narratorInstance != null) return true
        return try {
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

    suspend fun reset() = initMutex.withLock {
        engineInstance = null
        narratorInstance = null
        initialized = false
        lastDraftPlan = null
        lastPlannerParams = null
        regenerationCount = 0
        _plannerState.value = null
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
                ?: "${prettifyConcept(snapshot.conceptId)}:${(snapshot.mastery.p * 100).toInt()}% mastery."
        } catch (_: Exception) {
            "${prettifyConcept(snapshot.conceptId)}:${(snapshot.mastery.p * 100).toInt()}% mastery."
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
            ) ?: "${prettifyConcept(conceptId)}:${(snap.mastery.p * 100).toInt()}% mastery."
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
                    val ciWidth = s.mastery.ci90[1] - s.mastery.ci90[0]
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
            grouped[subject] = (prev.first + exam.score) to (prev.second + exam.totalQuestions)
        }
        return grouped.mapValues { (_, counts) ->
            val pct = if (counts.second > 0) (counts.first.toDouble() / counts.second) * 100.0 else 0.0
            round(pct * 10.0) / 10.0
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
            val examTopics = extractTopicsFromExam(exam)
            for (t in examTopics) {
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
                    engineMastery = round(exact.mastery.p * 1000.0) / 10.0,
                    engineRetrieval = round(exact.retrieval.pNow * 1000.0) / 10.0,
                    engineConceptCount = 1
                )
                subjectMatches.isNotEmpty() -> area.copy(
                    engineMastery = round((subjectMatches.sumOf { it.mastery.p } / subjectMatches.size) * 1000.0) / 10.0,
                    engineRetrieval = round((subjectMatches.sumOf { it.retrieval.pNow } / subjectMatches.size) * 1000.0) / 10.0,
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
        val online = runCatching { syncManager.isOnline.value }.getOrDefault(false)
        if (online) {
            runCatching {
                if (forceSync) {
                    syncManager.processSyncQueue()
                } else {
                    syncManager.syncIfNeeded()
                }
            }
        }
        // Re-bootstrap if new exams arrived during sync
        if (forceSync) {
            reset()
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

        val online = runCatching { syncManager.isOnline.value }.getOrDefault(false)
        if (online) {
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
        val uJson = currentUser.rawJson.let { runCatching { JSONObject(it) }.getOrNull() }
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

    suspend fun getRatingHistory(userId: String? = null, limit: Int = 30): List<RatingHistoryPoint> {
        val currentUser = userDao.getCurrentUser()
        val effectiveUserId = userId ?: currentUser?.serverId ?: currentUser?.id ?: "local"
        val ordered = filterValidExams(examDao.getAllCompleted())
            .map { it to extractExamTimestampSec(it) }
            .sortedBy { it.second }
            .takeLast(limit)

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
        return history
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
        val amended = applyAmendments(base, description)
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
        _plannerState.value = null
        runCatching {
            analyticsDao.deleteById(AnalyticsConstants.CACHE_KEY_STUDY_PLANNER)
        }
    }

    // ========================================================================
    // INTERNAL HELPERS — ANALYTICS, CONVEX & PLANNER
    // ========================================================================

    private suspend fun fetchRemoteLeaderboard(limit: Int): List<LeaderboardEntry> {
        return try {
            val args = JSONObject().apply { put("limit", limit) }
            val rawResponse = ConvexClient.action("users/queries:getLeaderboard", args)
            val root = JSONObject(rawResponse.toString())
            val arr = root.optJSONArray("value") ?: root.optJSONArray("leaderboard") ?: JSONArray()
            val list = mutableListOf<LeaderboardEntry>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val rating = obj.optDouble("rating", PerformanceRatingConstants.BASE_RATING)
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
        val totalCorrect = exams.sumOf { it.score }
        val percentages = exams.map { (it.score\n        val percentages = exams.map { exam ->
            when {
                exam.scorePercentage > 0.0 -> exam.scorePercentage
                exam.totalQuestions > 0 -> (exam.score / exam.totalQuestions.toDouble()) * 100.0
                else -> 0.0
            }.coerceIn(0.0, 100.0)
        }
        val averageScore = percentages.average()
        val bestScore = percentages.maxOrNull() ?: 0.0
        val worstScore = percentages.minOrNull() ?: 0.0
        val totalTimeSpentSec = exams.sumOf { it.timeSpent.coerceAtLeast(0L) }
        val averageTimePerQuestionSec =
            if (totalQuestions > 0) totalTimeSpentSec.toDouble() / totalQuestions else 0.0

        // Count consecutive calendar days with at least one completed exam.
        // A streak remains active if the latest exam was today or yesterday.
        val examDates = exams.mapNotNull { exam ->
            runCatching { java.time.LocalDate.parse(exam.date.take(10)) }.getOrNull()
        }.toSet()
        var streakCursor = java.time.LocalDate.now()
        if (streakCursor !in examDates) streakCursor = streakCursor.minusDays(1)
        var streakDays = 0
        while (streakCursor in examDates) {
            streakDays++
            streakCursor = streakCursor.minusDays(1)
        }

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
}
